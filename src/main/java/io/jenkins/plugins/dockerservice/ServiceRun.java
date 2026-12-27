package io.jenkins.plugins.dockerservice;

import hudson.Util;
import hudson.model.Run;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** The containers of one {@code withService}. */
@Restricted(NoExternalUse.class)
public class ServiceRun {
    static final int LINES_ON_PAGE = 2000;

    private final String service;
    private final long started;
    /** 0 if they never were. */
    private final long ready;

    private final List<ContainerLog> containers = new CopyOnWriteArrayList<>();

    ServiceRun(String service, long started, long ready) {
        this.service = service;
        this.started = started;
        this.ready = ready;
    }

    /** The service under test comes first. */
    void add(ContainerLog container) {
        containers.add(container.getService().equals(service) ? 0 : containers.size(), container);
    }

    public List<ContainerLog> getContainers() {
        return containers;
    }

    public boolean isReady() {
        return ready > 0;
    }

    public String getStartDuration() {
        return Util.getTimeSpanString(Math.max(0, ready - started));
    }

    /** Whether the log is worth to be seen at once. */
    public boolean isImportant(ContainerLog container) {
        return container.isFailed() || container.getService().equals(service);
    }

    /** The log until the block began. */
    public String startLog(ContainerLog container, Run<?, ?> run) throws IOException {
        return text(container, run, true);
    }

    public String blockLog(ContainerLog container, Run<?, ?> run) throws IOException {
        return text(container, run, false);
    }

    private String text(ContainerLog container, Run<?, ?> run, boolean start) throws IOException {
        // lines without a time belong to the start only if there is no block
        return container.lastLines(run, LINES_ON_PAGE).stream()
                .filter(line -> start == isStart(line.time()))
                .map(ContainerLog.Line::toString)
                .collect(Collectors.joining("\n"));
    }

    private boolean isStart(Instant time) {
        return !isReady() || time != null && time.toEpochMilli() < ready;
    }
}
