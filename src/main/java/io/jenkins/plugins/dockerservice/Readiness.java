package io.jenkins.plugins.dockerservice;

import hudson.AbortException;
import hudson.model.TaskListener;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/** Waits until all containers are ready, or one of them has failed. */
class Readiness {
    private static final long INTERVAL_MILLIS = 1000;

    private final ComposeProject compose;
    private final WithServiceStep step;
    private final TaskListener listener;

    Readiness(ComposeProject compose, WithServiceStep step, TaskListener listener) {
        this.compose = compose;
        this.step = step;
        this.listener = listener;
    }

    /** @param port on the node, null if the step has none */
    record Service(Integer port, long since) {}

    Service await() throws IOException, InterruptedException {
        long start = System.nanoTime();
        long limit = TimeUnit.SECONDS.toNanos(step.getTimeout());
        while (true) {
            List<Container> containers = compose.containers();
            failIfStopped(containers);
            String missing = containers.stream()
                    .filter(container -> !container.isReady())
                    .map(container -> container.name() + " is " + container.describe())
                    .collect(Collectors.joining(", "));
            if (missing.isEmpty()) {
                Integer port = step.getPort() == null ? null : portOnNode(containers);
                HealthProbe.Answer answer = compose.ask(
                        step.getHealth() == null
                                ? null
                                : "http://127.0.0.1:" + port + (step.getHealth().startsWith("/") ? "" : "/")
                                        + step.getHealth());
                if (answer.ready()) {
                    report(containers, port, System.nanoTime() - start);
                    return new Service(port, answer.time());
                }
                missing = step.getHealth() + ": " + answer.description();
            }
            if (System.nanoTime() - start > limit) {
                throw new AbortException("Not ready after " + step.getTimeout() + " s: " + missing);
            }
            Thread.sleep(INTERVAL_MILLIS);
        }
    }

    private void failIfStopped(List<Container> containers) throws AbortException {
        for (Container container : containers) {
            boolean underTest = container.service().equals(step.getService());
            if (container.isStopped() && (container.exitCode() != 0 || underTest)) {
                throw new AbortException(container.name() + " " + container.describe() + " before it was ready");
            }
        }
    }

    private int portOnNode(List<Container> containers) throws AbortException {
        return containers.stream()
                .filter(container -> container.service().equals(step.getService()))
                .flatMap(container -> container.ports().stream())
                .filter(port -> port.inContainer() == step.getPort())
                .map(Container.Port::onNode)
                .findFirst()
                .orElseThrow(() -> new AbortException(
                        "Docker does not publish port " + step.getPort() + " of " + step.getService()));
    }

    private void report(List<Container> containers, Integer port, long nanos) {
        String names = containers.stream().map(Container::name).collect(Collectors.joining(", "));
        listener.getLogger()
                .println("[Service] Ready after " + TimeUnit.NANOSECONDS.toSeconds(nanos) + " s: " + names
                        + (port == null ? "" : ", " + step.getService() + " at http://127.0.0.1:" + port));
        boolean checked = step.getHealth() != null
                || containers.stream()
                        .anyMatch(container -> container.service().equals(step.getService())
                                && !container.health().isEmpty());
        if (port != null && !checked) {
            listener.getLogger()
                    .println("[Service] " + step.getService()
                            + " has no health check, so it may still be starting. Set health to a path that tells.");
        }
    }
}
