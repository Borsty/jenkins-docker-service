package io.jenkins.plugins.dockerservice;

import hudson.model.Item;
import hudson.model.Run;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import jenkins.model.RunAction2;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerResponse2;

/** The <i>Services</i> page of a build. */
@Restricted(NoExternalUse.class)
public class ServiceAction implements RunAction2 {
    static final String URL = "docker-services";

    private final List<ServiceRun> services = new CopyOnWriteArrayList<>();
    private transient Run<?, ?> run;

    /** Steps of parallel branches share one action. */
    static void add(Run<?, ?> run, ServiceRun services) throws IOException {
        synchronized (run) {
            ServiceAction action = run.getAction(ServiceAction.class);
            if (action == null) {
                action = new ServiceAction();
                action.services.add(services);
                run.addAction(action);
            } else {
                action.services.add(services);
            }
        }
        run.save();
    }

    public List<ServiceRun> getServices() {
        return services;
    }

    public Run<?, ?> getRun() {
        return run;
    }

    /** The whole log; the positions instead of a file name, so that no other file can be asked for. */
    @SuppressWarnings("lgtm[jenkins/csrf]") // only reads
    public void doLog(StaplerResponse2 response, @QueryParameter int run, @QueryParameter int container)
            throws IOException {
        this.run.checkPermission(Item.READ);
        File file = run < 0
                        || run >= services.size()
                        || container < 0
                        || container >= services.get(run).getContainers().size()
                ? null
                : services.get(run).getContainers().get(container).fileIn(this.run);
        if (file == null || !file.exists()) {
            response.sendError(404);
            return;
        }
        response.setContentType("text/plain;charset=UTF-8");
        response.setHeader("X-Content-Type-Options", "nosniff");
        Files.copy(file.toPath(), response.getOutputStream());
    }

    @Override
    public void onAttached(Run<?, ?> r) {
        run = r;
    }

    @Override
    public void onLoad(Run<?, ?> r) {
        run = r;
    }

    @Override
    public String getIconFileName() {
        return "symbol-docker-service-containers plugin-docker-service";
    }

    @Override
    public String getDisplayName() {
        return "Services";
    }

    @Override
    public String getUrlName() {
        return URL;
    }
}
