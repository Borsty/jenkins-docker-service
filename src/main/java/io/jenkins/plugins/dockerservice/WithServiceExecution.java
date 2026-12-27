package io.jenkins.plugins.dockerservice;

import hudson.AbortException;
import hudson.console.HyperlinkNote;
import hudson.init.Terminator;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.DaemonThreadFactory;
import hudson.util.NamingThreadFactory;
import java.io.IOException;
import java.io.PrintStream;
import java.io.Serializable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.BodyExecutionCallback;
import org.jenkinsci.plugins.workflow.steps.EnvironmentExpander;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.support.actions.PauseAction;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/**
 * Starts the containers, runs the block and removes the containers. Starting and removing run in a background thread
 * and are repeated after a restart of Jenkins, both do nothing twice. Public because Jenkins calls the terminator by
 * reflection.
 */
@Restricted(NoExternalUse.class)
public class WithServiceExecution extends StepExecution {
    private static final long serialVersionUID = 1L;
    private static final Logger LOGGER = Logger.getLogger(WithServiceExecution.class.getName());
    private static final int LOG_LINES_IN_CONSOLE = 40;
    private static final Set<WithServiceExecution> ACTIVE = ConcurrentHashMap.newKeySet();
    private static final ExecutorService POOL = Executors.newCachedThreadPool(
            new NamingThreadFactory(new DaemonThreadFactory(), WithServiceExecution.class.getName()));

    private enum Phase {
        STARTING,
        BLOCK,
        REMOVING
    }

    private final WithServiceStep step;
    private volatile Phase phase = Phase.STARTING;
    private String project;
    private long started;
    private long ready;
    private Serializable result;
    private Throwable failure;

    private transient volatile boolean jenkinsStops;
    private transient volatile Throwable stopCause;
    private transient volatile Thread worker;

    WithServiceExecution(WithServiceStep step, StepContext context) {
        super(context);
        this.step = step;
    }

    @Override
    public boolean start() {
        submit(this::startServices);
        return false;
    }

    @Override
    public void onResume() {
        if (phase == Phase.STARTING) {
            submit(this::startServices);
        } else if (phase == Phase.REMOVING) {
            submit(this::removeServices);
        }
    }

    /** While the block runs, Jenkins stops the steps in it, which ends the block. */
    @Override
    public void stop(Throwable cause) throws Exception {
        switch (phase) {
            case STARTING -> {
                stopCause = cause;
                interruptWorker();
            }
            case BLOCK -> super.stop(cause);
            case REMOVING -> LOGGER.fine("Already removing the containers");
        }
    }

    /** The step goes on with the next Jenkins; a thread that outlives this one must not end it. */
    @Terminator
    public static void stopAllWorkers() {
        ACTIVE.forEach(execution -> {
            execution.jenkinsStops = true;
            execution.interruptWorker();
        });
    }

    private void interruptWorker() {
        Thread thread = worker;
        if (thread != null) {
            thread.interrupt();
        }
    }

    private void submit(Runnable work) {
        ACTIVE.add(this);
        POOL.execute(() -> {
            worker = Thread.currentThread();
            try {
                work.run();
            } finally {
                worker = null;
                ACTIVE.remove(this);
            }
        });
    }

    private void startServices() {
        try {
            if (project == null) {
                project = ComposeProject.nameFor(getContext());
                started = System.currentTimeMillis();
                getContext().saveState();
            }
            showAsWaiting();
            ComposeProject compose = ComposeProject.open(step, project, getContext());
            failIfStopped();
            compose.up();
            Readiness.Service service = new Readiness(compose, step, log()).await();
            ready = service.since();
            Map<String, String> variables = new HashMap<>(compose.variablesForBlock());
            if (service.port() != null) {
                variables.put("SERVICE_PORT", String.valueOf(service.port()));
                variables.put("SERVICE_URL", "http://127.0.0.1:" + service.port());
            }
            failIfStopped();
            endWaiting();
            phase = Phase.BLOCK;
            getContext()
                    .newBodyInvoker()
                    .withContext(EnvironmentExpander.merge(
                            getContext().get(EnvironmentExpander.class), EnvironmentExpander.constant(variables)))
                    .withCallback(new Callback())
                    .start();
        } catch (Exception e) {
            if (jenkinsStops) {
                LOGGER.log(Level.FINE, "Starts again with Jenkins", e);
                return;
            }
            failure = stopCause == null ? visible(e) : stopCause;
            phase = Phase.REMOVING;
            endWaiting();
            removeServices();
        }
    }

    private static Throwable visible(Exception e) {
        return e instanceof AbortException ? new ServiceNotStartedException(e.getMessage()) : e;
    }

    /** The Pipeline Graph View shows a step with a block only while it waits. */
    private void showAsWaiting() throws IOException, InterruptedException {
        FlowNode node = getContext().get(FlowNode.class);
        PauseAction current = PauseAction.getCurrentPause(node);
        if (current == null) { // otherwise from before a restart
            node.addAction(new PauseAction("Service"));
        }
    }

    private void endWaiting() {
        try {
            PauseAction.endCurrentPause(getContext().get(FlowNode.class));
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Cannot end the pause of " + project, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void failIfStopped() throws InterruptedException {
        if (stopCause != null) {
            throw new InterruptedException();
        }
    }

    private void afterBlock(Object value, Throwable error) {
        result = value instanceof Serializable serializable ? serializable : null;
        failure = error;
        phase = Phase.REMOVING;
        getContext().saveState();
        submit(this::removeServices);
    }

    /** What goes wrong here must not hide the result of the block. */
    private void removeServices() {
        Thread.interrupted(); // from stop(), but the containers have to go
        try {
            if (project != null) {
                ComposeProject compose = ComposeProject.open(step, project, getContext());
                try {
                    saveLogs(compose);
                } finally {
                    compose.down();
                }
            }
        } catch (Exception e) {
            if (jenkinsStops) {
                LOGGER.log(Level.FINE, "Removes them again with the next Jenkins", e);
                return;
            }
            LOGGER.log(Level.FINE, "Cannot remove " + project, e);
            // on a node that is gone, the containers are gone, too
            print("Could not remove the containers of " + project + ": " + e.getMessage());
        }
        if (jenkinsStops) {
            return;
        }
        if (failure == null) {
            getContext().onSuccess(result);
        } else {
            getContext().onFailure(failure);
        }
    }

    private void saveLogs(ComposeProject compose) throws IOException, InterruptedException {
        List<Container> containers = compose.containers();
        if (containers.isEmpty()) {
            return;
        }
        Run<?, ?> run = getContext().get(Run.class);
        ServiceRun services = new ServiceRun(step.getService(), started, ready);
        for (Container container : containers) {
            ContainerLog saved = new ContainerLog(container, project + "-" + container.name() + ".log");
            compose.saveLog(container, saved.fileIn(run));
            services.add(saved);
        }
        ServiceAction.add(run, services);

        PrintStream log = log().getLogger();
        for (ContainerLog container : services.getContainers()) {
            if (container.isFailed()) {
                print(container.getName() + " " + container.getState());
            }
        }
        if (failure != null) {
            for (ContainerLog container : services.getContainers()) {
                if (container.isFailed() || container.getService().equals(step.getService())) {
                    print("Last lines of " + container.getName() + ":");
                    container.lastLines(run, LOG_LINES_IN_CONSOLE).forEach(line -> log.println("  " + line));
                }
            }
        }
        log.println("[Service] "
                + HyperlinkNote.encodeTo("/" + run.getUrl() + ServiceAction.URL, "Logs of the containers"));
    }

    private TaskListener log() throws IOException, InterruptedException {
        TaskListener listener = getContext().get(TaskListener.class);
        if (listener == null) {
            throw new AbortException("The build has no log");
        }
        return listener;
    }

    private void print(String message) {
        try {
            log().getLogger().println("[Service] " + message);
        } catch (IOException e) {
            LOGGER.log(Level.FINE, message, e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private class Callback extends BodyExecutionCallback {
        private static final long serialVersionUID = 1L;

        @Override
        public void onSuccess(StepContext context, Object value) {
            afterBlock(value, null);
        }

        @Override
        public void onFailure(StepContext context, Throwable error) {
            afterBlock(null, error);
        }
    }
}
