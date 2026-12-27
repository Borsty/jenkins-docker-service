package io.jenkins.plugins.dockerservice;

import hudson.AbortException;
import hudson.EnvVars;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.console.ConsoleLogFilter;
import hudson.model.AbstractBuild;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.slaves.WorkspaceList;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import net.sf.json.JSONObject;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.StepContext;

/** The containers of one step. Everything goes through the Docker CLI of the node. */
class ComposeProject {
    private static final int MAX_JOB_NAME = 30;
    private static final int MAX_LOG_LINES = 50_000;
    private static final int HASH_LENGTH = 6;

    private final WithServiceStep step;
    private final String name;
    private final StepContext context;
    private final Launcher launcher;
    private final FilePath workspace;
    private final TaskListener listener;
    private final EnvVars environment;
    private final FilePath files;

    private ComposeProject(WithServiceStep step, String name, StepContext context)
            throws IOException, InterruptedException {
        this.step = step;
        this.name = name;
        this.context = context;
        launcher = context.get(Launcher.class);
        workspace = context.get(FilePath.class);
        listener = context.get(TaskListener.class);
        environment = new EnvVars(context.get(EnvVars.class));
        environment.putAll(step.getEnv());
        environment.put("COMPOSE_ANSI", "never");
        environment.put("COMPOSE_PROGRESS", "plain");
        FilePath temp = WorkspaceList.tempDir(workspace);
        if (temp == null) {
            throw new AbortException("No temporary directory next to the workspace " + workspace);
        }
        files = temp.child(name);
    }

    /** Unique for the step, because the builds of all jobs of a node share one Docker. */
    static String nameFor(StepContext context) throws IOException, InterruptedException {
        Run<?, ?> run = context.get(Run.class);
        String job = run.getParent().getFullName();
        String readable = job.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        return "ci-"
                + Util.getDigestOf(job).substring(0, HASH_LENGTH)
                + "-" + readable.substring(Math.max(0, readable.length() - MAX_JOB_NAME))
                + "-" + run.getNumber()
                + "-" + context.get(FlowNode.class).getId();
    }

    static ComposeProject open(WithServiceStep step, String name, StepContext context)
            throws IOException, InterruptedException {
        ComposeProject project = new ComposeProject(step, name, context);
        project.workspace.mkdirs(); // nothing creates it before the first step that needs it
        project.generated().write(project.additions().toString(), "UTF-8");
        return project;
    }

    private FilePath generated() {
        return files.child("jenkins.json");
    }

    /** A Compose file (JSON is YAML, too) that publishes the port, and that has the only service without a file. */
    private JSONObject additions() {
        JSONObject service = new JSONObject();
        if (step.getImage() != null) {
            service.put("image", step.getImage().replace("$", "$$"));
            // only the names: Compose takes the values from the environment, so that they are not in a file
            service.put("environment", new ArrayList<>(step.getEnv().keySet()));
        }
        if (step.getPort() != null) {
            service.put("ports", List.of("127.0.0.1::" + step.getPort()));
        }
        JSONObject services = new JSONObject();
        if (!service.isEmpty()) {
            services.put(step.getService(), service);
        }
        return new JSONObject().element("services", services);
    }

    /** The files in the order of Compose, whose first one decides what relative paths mean. */
    private List<String> composeFiles() {
        List<String> all = new ArrayList<>();
        if (step.getCompose() != null) {
            all.add(workspace.child(step.getCompose()).getRemote());
        }
        if (step.getImage() != null || step.getPort() != null) {
            all.add(generated().getRemote());
        }
        return all;
    }

    /** With them, {@code docker compose} in the block means these containers. */
    Map<String, String> variablesForBlock() {
        Map<String, String> variables = new TreeMap<>();
        if (step.getCompose() != null) {
            variables.putAll(step.getEnv());
        }
        variables.put("COMPOSE_PROJECT_NAME", name);
        variables.put("COMPOSE_FILE", String.join(launcher.isUnix() ? ":" : ";", composeFiles()));
        return variables;
    }

    void up() throws IOException, InterruptedException {
        if (step.getCompose() != null && !workspace.child(step.getCompose()).exists()) {
            throw new AbortException("No Compose file at " + workspace.child(step.getCompose()));
        }
        requireCompose();
        if (step.getCompose() != null && step.getPort() != null) {
            List<String> services =
                    output(compose("config", "--services")).lines().toList();
            // otherwise the port alone would look like a new service without an image
            if (!services.contains(step.getService())) {
                throw new AbortException(step.getCompose() + " has no service " + step.getService() + ", there is: "
                        + String.join(", ", services));
            }
        }
        pullWithLogin();
        run(compose("up", "--detach", "--quiet-pull"));
    }

    private void requireCompose() throws IOException, InterruptedException {
        try {
            output(List.of("docker", "compose", "version"));
        } catch (IOException e) {
            throw new AbortException(
                    "withService needs Docker with the Compose plugin (docker compose) on the node: " + e.getMessage());
        }
    }

    /**
     * Uses the login from the environment, no matter what sets these variables. It is in a configuration of its own, so
     * that the node does not stay logged in.
     */
    private void pullWithLogin() throws IOException, InterruptedException {
        String host = environment.get("REGISTRY_HOST");
        String user = environment.get("REGISTRY_USERNAME");
        String password = environment.get("REGISTRY_PASSWORD");
        if (host == null || user == null || password == null) {
            return;
        }
        List<String> images = output(compose("config", "--images"))
                .lines()
                .filter(image -> image.startsWith(host + "/"))
                .distinct()
                .toList();
        if (images.isEmpty()) {
            return;
        }
        FilePath configuration = files.child("login");
        try {
            configuration.mkdirs();
            configuration.chmod(0700);
            List<String> docker = List.of("docker", "--config", configuration.getRemote());
            output(
                    join(docker, "login", "--username", user, "--password-stdin", host),
                    new ByteArrayInputStream(password.getBytes(StandardCharsets.UTF_8)));
            for (String image : images) {
                listener.getLogger().println("[Service] Pulling " + image);
                output(join(docker, "pull", "--quiet", image));
            }
        } finally {
            configuration.deleteRecursive();
        }
    }

    /**
     * Also those that have ended. The path in the step replaces the health check of the image, which may come from a base
     * image and not fit to this service.
     */
    List<Container> containers() throws IOException, InterruptedException {
        return Container.parse(output(compose("ps", "--all", "--format", "json")), name).stream()
                .map(container ->
                        step.getHealth() != null && container.service().equals(step.getService())
                                ? container.withoutHealthCheck()
                                : container)
                .toList();
    }

    HealthProbe.Answer ask(String url) throws IOException, InterruptedException {
        return workspace.act(new HealthProbe(url));
    }

    void saveLog(Container container, File file) throws IOException, InterruptedException {
        Files.createDirectories(file.getParentFile().toPath());
        try (OutputStream out = new PlainText(masked(Files.newOutputStream(file.toPath())))) {
            // Compose cannot show a single one of several containers of a service
            process(List.of("docker", "logs", "--timestamps", "--tail", String.valueOf(MAX_LOG_LINES), container.id()))
                    .stdout(out)
                    .stderr(out)
                    .join();
        }
    }

    /** Services like to log their configuration, with the passwords that the build has given them. */
    @SuppressWarnings("deprecation")
    private OutputStream masked(OutputStream out) throws IOException, InterruptedException {
        ConsoleLogFilter filter = context.get(ConsoleLogFilter.class);
        // like Pipeline itself: withCredentials only has this variant, and it calls the one for Run if there is no
        // other
        return filter == null ? out : filter.decorateLogger((AbstractBuild<?, ?>) null, out);
    }

    /** With volumes, and with images that Compose has built for this project only. */
    void down() throws IOException, InterruptedException {
        output(compose("down", "--volumes", "--remove-orphans", "--rmi", "local", "--timeout", "5"));
        files.deleteRecursive();
    }

    /** If the block has deleted the Compose file, Docker still knows the containers by the name of the project. */
    private List<String> compose(String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("docker", "compose", "--project-name", name));
        if (step.getCompose() == null || workspace.child(step.getCompose()).exists()) {
            composeFiles().forEach(file -> command.addAll(List.of("--file", file)));
        }
        return join(command, arguments);
    }

    private static List<String> join(List<String> command, String... arguments) {
        List<String> all = new ArrayList<>(command);
        all.addAll(List.of(arguments));
        return all;
    }

    private Launcher.ProcStarter process(List<String> command) {
        List<String> all = new ArrayList<>();
        if (launcher.isUnix()) {
            all.add("env"); // looks on the PATH of the build, Java only on that of the agent
        }
        all.addAll(command);
        return launcher.launch().cmds(all).envs(environment).pwd(workspace).quiet(true);
    }

    private void run(List<String> command) throws IOException, InterruptedException {
        int code = process(command).stdout(listener).join();
        if (code != 0) {
            throw new AbortException("docker compose up ended with code " + code);
        }
    }

    private String output(List<String> command) throws IOException, InterruptedException {
        return output(command, InputStream.nullInputStream());
    }

    private String output(List<String> command, InputStream input) throws IOException, InterruptedException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream errors = new ByteArrayOutputStream();
        int code = process(command).stdin(input).stdout(out).stderr(errors).join();
        if (code != 0) {
            String message = errors.toString(StandardCharsets.UTF_8).trim();
            throw new AbortException(
                    message.isEmpty() ? String.join(" ", command) + " ended with code " + code : message);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
