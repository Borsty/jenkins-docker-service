package io.jenkins.plugins.dockerservice;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.List;

/** A {@code docker} on the path that notes its calls, and a service that it seems to have started. */
class FakeDocker implements AutoCloseable {
    private static final String SCRIPT = """
            #!/bin/sh
            cd '%s'
            echo "$*" >> calls
            [ -n "$REGISTRY_PASSWORD" ] && case "$*" in *password-stdin*) echo "password on stdin: $(cat)" >> calls;; esac
            case "$*" in
              *' config --services') cat services;;
              *' config --images') cat images;;
              *' up '*) for f in "$@"; do case "$f" in *jenkins.json) cat "$f" >> calls; echo >> calls;; esac; done
                echo "GREETING=$GREETING" >> calls; echo 'Container app Started'; [ ! -e hang ] || sleep 60;;
              *' ps '*) cat ps;;
              logs*) cat logs;;
            esac
            """;

    private final Path directory;
    private final HttpServer server;
    volatile int status = 200;

    FakeDocker(Path directory) throws IOException {
        this.directory = directory;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        Path docker = directory.resolve("docker");
        Files.writeString(docker, SCRIPT.formatted(directory));
        if (!docker.toFile().setExecutable(true)) {
            throw new IOException("Cannot make it executable: " + docker);
        }
        write("services", "app\ndb\n");
        write("images", "registry.example.com/shop:1\npostgres:18\n");
        containers(container("app", "running", "", 0), container("db", "running", "healthy", 0));
        write(
                "logs",
                Instant.now().minusSeconds(60) + " \u001B[32mstarting\u001B[0m with hunter22\n"
                        + Instant.now().plusSeconds(600) + " GET /orders\n");
    }

    int port() {
        return server.getAddress().getPort();
    }

    Path directory() {
        return directory;
    }

    void write(String file, String content) throws IOException {
        Files.writeString(directory.resolve(file), content);
    }

    void containers(String... containers) throws IOException {
        // replaced at once, because the step may just be reading it
        Path next = directory.resolve("ps.next");
        Files.writeString(next, String.join("\n", containers) + "\n");
        Files.move(next, directory.resolve("ps"), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    String container(String service, String state, String health, int exitCode) {
        return """
                {"ID":"id-%1$s","Name":"%1$s-1","Service":"%1$s","Image":"%1$s:1","State":"%2$s","Health":"%3$s",\
                "ExitCode":%4$d,"Publishers":[{"URL":"127.0.0.1","TargetPort":8080,"PublishedPort":%5$d}]}""".formatted(service, state, health, exitCode, port());
    }

    List<String> calls() throws IOException {
        Path calls = directory.resolve("calls");
        return Files.exists(calls) ? Files.readAllLines(calls) : List.of();
    }

    void forgetCalls() throws IOException {
        Files.writeString(directory.resolve("calls"), "", StandardOpenOption.CREATE);
    }

    long count(String part) throws IOException {
        return calls().stream().filter(call -> call.contains(part)).count();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
