package io.jenkins.plugins.dockerservice;

import hudson.model.Run;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.stream.Stream;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;

/** A container that has been removed, and its log in the directory of the build. */
@Restricted(NoExternalUse.class)
public class ContainerLog {
    private static final String DIRECTORY = "docker-service";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    private final String name;
    private final String service;
    private final String image;
    private final String state;
    private final boolean failed;
    private final String file;

    ContainerLog(Container container, String file) {
        name = container.name();
        service = container.service();
        image = container.image();
        state = container.describe();
        failed = container.isFailed();
        this.file = file;
    }

    public String getName() {
        return name;
    }

    public String getService() {
        return service;
    }

    public String getImage() {
        return image;
    }

    /** Without the registry, and with the short form of the digest that Docker shows, too. */
    public String getShortImage() {
        int slash = image.indexOf('/');
        String host = slash < 0 ? "" : image.substring(0, slash);
        boolean registry = host.contains(".") || host.contains(":");
        return (registry ? image.substring(slash + 1) : image).replaceFirst("(@sha256:[0-9a-f]{12})[0-9a-f]+", "$1");
    }

    /** When the block was over. */
    public String getState() {
        return state;
    }

    public boolean isFailed() {
        return failed;
    }

    File fileIn(Run<?, ?> run) {
        return new File(new File(run.getRootDir(), DIRECTORY), file);
    }

    List<Line> lastLines(Run<?, ?> run, int count) throws IOException {
        File log = fileIn(run);
        if (!log.exists()) {
            return List.of();
        }
        Deque<Line> last = new ArrayDeque<>();
        try (Stream<String> lines = new String(Files.readAllBytes(log.toPath()), StandardCharsets.UTF_8).lines()) {
            lines.forEach(line -> {
                if (last.size() == count) {
                    last.removeFirst();
                }
                last.addLast(Line.parse(line));
            });
        }
        return List.copyOf(last);
    }

    /** @param time null if Docker has not written one */
    record Line(Instant time, String text) {
        static Line parse(String line) {
            int space = line.indexOf(' ');
            try {
                return new Line(
                        Instant.parse(space < 0 ? line : line.substring(0, space)),
                        space < 0 ? "" : line.substring(space + 1));
            } catch (DateTimeParseException e) {
                return new Line(null, line);
            }
        }

        @Override
        public String toString() {
            return time == null ? text : TIME.format(time.atZone(ZoneId.systemDefault())) + "  " + text;
        }
    }
}
