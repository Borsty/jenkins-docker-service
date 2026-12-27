package io.jenkins.plugins.dockerservice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import hudson.Functions;
import hudson.model.Result;
import hudson.util.Secret;
import java.nio.file.Path;
import org.jenkinsci.plugins.plaincredentials.impl.StringCredentialsImpl;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.cps.SnippetizerTester;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.support.actions.PauseAction;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class WithServiceStepTest {
    private static final String STEP =
            "withService(compose: 'test.yml', port: 8080, health: '/health', env: [GREETING: 'hello'])";

    @TempDir
    private Path directory;

    private JenkinsRule j;
    private FakeDocker docker;

    @BeforeEach
    void setUp(JenkinsRule rule) throws Exception {
        Assumptions.assumeFalse(Functions.isWindows(), "the fake docker is a shell script");
        j = rule;
        docker = new FakeDocker(directory);
    }

    @AfterEach
    void tearDown() {
        if (docker != null) {
            docker.close();
        }
    }

    static CpsFlowDefinition script(FakeDocker docker, String steps) throws Exception {
        return new CpsFlowDefinition(
                "node {\nwriteFile file: 'test.yml', text: 'services: {}'\nwithEnv(['PATH+FAKE=" + docker.directory()
                        + "']) {\n" + steps + "\n}\n}",
                true);
    }

    private WorkflowJob job(String steps) throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(script(docker, steps));
        return job;
    }

    private WorkflowRun run(Result expected, String steps) throws Exception {
        return j.buildAndAssertStatus(expected, job(steps));
    }

    @Test
    void runsTheBlockWithTheService() throws Exception {
        WorkflowRun b = run(
                Result.SUCCESS,
                "def r = " + STEP + " { echo \"at ${env.SERVICE_URL} ${env.SERVICE_PORT} ${env.GREETING}"
                        + " ${env.COMPOSE_FILE}\"\n'value' }\necho \"returned ${r}, after: ${env.SERVICE_URL}\"");
        j.assertLogContains("at http://127.0.0.1:" + docker.port() + " " + docker.port() + " hello ", b);
        j.assertLogContains("returned value, after: null", b);
        j.assertLogContains("Container app Started", b);
        j.assertLogNotContains("has no health check", b);
        assertEquals(1, docker.count("{\"services\":{\"app\":{\"ports\":[\"127.0.0.1::8080\"]}}}"));
        assertEquals(1, docker.count("GREETING=hello"));
        assertEquals(1, docker.count(" down --volumes --remove-orphans --rmi local"));
        assertEquals(0, docker.count("login"));

        ServiceRun services = b.getAction(ServiceAction.class).getServices().get(0);
        ContainerLog app = services.getContainers().get(0);
        assertEquals("app-1", app.getName());
        assertTrue(services.startLog(app, b).endsWith("  starting with hunter22"), services.startLog(app, b));
        assertTrue(services.blockLog(app, b).endsWith("  GET /orders"), services.blockLog(app, b));
        JenkinsRule.WebClient client = j.createWebClient();
        String page = client.getPage(b, "docker-services").asNormalizedText();
        assertTrue(page.contains("GET /orders") && page.contains("Ready after"), page);
        assertTrue(client.goTo(b.getUrl() + "docker-services/log?run=0&container=1", "text/plain")
                .getWebResponse()
                .getContentAsString()
                .contains("GET /orders"));
        client.assertFails(b.getUrl() + "docker-services/log?run=0&container=2", 404);
    }

    @Test
    void failedTestsShowTheLogAndRemoveTheService() throws Exception {
        WorkflowRun b = run(Result.FAILURE, STEP + " { error 'tests failed' }");
        j.assertLogContains("ERROR: tests failed", b);
        j.assertLogContains("Last lines of app-1:", b);
        j.assertLogContains("  GET /orders", b);
        j.assertLogNotContains("Last lines of db-1:", b);
        assertEquals(1, docker.count(" down "));
    }

    @Test
    void aServiceThatEndsIsAnErrorAtOnce() throws Exception {
        docker.containers(docker.container("app", "exited", "", 1));
        WorkflowRun b = run(Result.FAILURE, STEP + " { echo 'never' }");
        j.assertLogContains("ERROR: app-1 exited with code 1 before it was ready", b);
        j.assertLogContains("starting with hunter22", b);
        j.assertLogNotContains("never", b);
        assertEquals(1, docker.count(" down "));
        // the Pipeline Graph View leaves out an AbortException of a step with a block
        assertInstanceOf(ServiceNotStartedException.class, b.getExecution().getCauseOfFailure());
        j.assertLogNotContains("\tat ", b);
        assertFalse(b.getAction(ServiceAction.class).getServices().get(0).isReady());
        assertTrue(j.createWebClient()
                .getPage(b, "docker-services")
                .asNormalizedText()
                .contains("Not ready"));
    }

    @Test
    void waitsUntilEverythingIsReady() throws Exception {
        docker.status = 503;
        docker.containers(
                docker.container("app", "running", "", 0),
                docker.container("db", "running", "starting", 0),
                docker.container("init", "exited", "", 0));
        WorkflowRun b = run(Result.FAILURE, STEP.replace("health:", "timeout: 1, health:") + " { echo 'never' }");
        j.assertLogContains("ERROR: Not ready after 1 s: db-1 is starting", b);

        docker.containers(docker.container("app", "running", "", 0), docker.container("init", "exited", "", 0));
        b = run(Result.FAILURE, STEP.replace("health:", "timeout: 1, health:") + " { echo 'never' }");
        j.assertLogContains("ERROR: Not ready after 1 s: /health: HTTP 503", b);

        WorkflowRun waiting =
                job(STEP + " { echo 'ready now' }").scheduleBuild2(0).waitForStart();
        j.waitForMessage("Container app Started", waiting);
        FlowNode step = waiting.getExecution().getCurrentHeads().get(0);
        assertTrue(PauseAction.isPaused(step));
        docker.status = 200;
        j.assertLogContains("ready now", j.assertBuildStatusSuccess(j.waitForCompletion(waiting)));
        assertFalse(PauseAction.isPaused(waiting.getExecution().getNode(step.getId())));
    }

    @Test
    void abortedWhileStarting() throws Exception {
        docker.write("hang", "");
        WorkflowRun b = job(STEP + " { echo 'never' }").scheduleBuild2(0).waitForStart();
        j.waitForMessage("Container app Started", b);
        b.doStop();
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b));
        assertEquals(1, docker.count(" down "));
    }

    @Test
    void abortedInTheBlock() throws Exception {
        WorkflowRun b = job(STEP + " { echo 'in the block'\nsleep 600 }")
                .scheduleBuild2(0)
                .waitForStart();
        j.waitForMessage("in the block", b);
        b.doStop();
        j.assertBuildStatus(Result.ABORTED, j.waitForCompletion(b));
        assertEquals(1, docker.count(" down "));
    }

    @Test
    void pullsWithALoginOfItsOwn() throws Exception {
        SystemCredentialsProvider.getInstance()
                .getCredentials()
                .add(new StringCredentialsImpl(CredentialsScope.GLOBAL, "token", "", Secret.fromString("hunter22")));
        WorkflowRun b = run(
                Result.SUCCESS,
                "withCredentials([string(credentialsId: 'token', variable: 'REGISTRY_PASSWORD')]) {\n"
                        + "withEnv(['REGISTRY_HOST=registry.example.com', 'REGISTRY_USERNAME=AWS']) {\n" + STEP
                        + " { echo 'ok' }\n} }");
        assertEquals(1, docker.count("password on stdin: hunter22"));
        assertEquals(1, docker.count("login --username AWS --password-stdin registry.example.com"));
        assertEquals(1, docker.count("pull --quiet registry.example.com/shop:1"));
        assertEquals(0, docker.count("pull --quiet postgres"));
        // the service has logged the password
        ServiceRun services = b.getAction(ServiceAction.class).getServices().get(0);
        String log = services.startLog(services.getContainers().get(0), b);
        assertTrue(log.endsWith("starting with ****"), log);
    }

    @Test
    void thePathReplacesTheHealthCheckOfTheImage() throws Exception {
        docker.containers(docker.container("app", "running", "unhealthy", 0));
        run(Result.SUCCESS, STEP + " { }");
        WorkflowRun b =
                run(Result.FAILURE, "withService(compose: 'test.yml', port: 8080, timeout: 1) { echo 'never' }");
        j.assertLogContains("ERROR: Not ready after 1 s: app-1 is unhealthy", b);
    }

    @Test
    void needsOnlyAnImage() throws Exception {
        WorkflowRun b =
                run(Result.SUCCESS, "withService(image: 'shop:1', port: 8080, env: [GREETING: 'hello']) { echo 'ok' }");
        assertEquals(
                1,
                docker.count("{\"services\":{\"app\":{\"image\":\"shop:1\",\"environment\":[\"GREETING\"],"
                        + "\"ports\":[\"127.0.0.1::8080\"]}}}"));
        j.assertLogContains("app has no health check", b);
    }

    @Test
    void theBlockMayDeleteTheWorkspace() throws Exception {
        WorkflowRun b = run(Result.SUCCESS, STEP + " { deleteDir() }");
        j.assertLogNotContains("Could not remove", b);
        String down = docker.calls().stream()
                .filter(call -> call.contains(" down "))
                .findFirst()
                .orElseThrow();
        assertFalse(down.contains("--file"), down);
    }

    @Test
    void firstStepOnANewNode() throws Exception {
        WorkflowJob job = j.createProject(WorkflowJob.class);
        job.setDefinition(new CpsFlowDefinition(
                "node { withEnv(['PATH+FAKE=" + docker.directory()
                        + "']) { withService(image: 'shop:1', port: 8080, health: '/health') { echo 'ok' } } }",
                true));
        j.assertLogContains("ok", j.buildAndAssertSuccess(job));
        assertEquals(1, docker.count(" down "));
    }

    @Test
    void mistakesAreShortMessages() throws Exception {
        WorkflowRun b = run(Result.FAILURE, "withService { }");
        j.assertLogContains("ERROR: withService needs either compose or image", b);
        b = run(Result.FAILURE, "withService(image: 'a', health: '/h') { }");
        j.assertLogContains("ERROR: withService needs the port for health: /h", b);
        b = run(Result.FAILURE, "withService(compose: 'missing.yml') { }");
        j.assertLogContains("ERROR: No Compose file at ", b);
        b = run(Result.FAILURE, "withService(compose: 'test.yml', service: 'shop', port: 80) { }");
        j.assertLogContains("ERROR: test.yml has no service shop, there is: app, db", b);
        j.assertLogNotContains("\tat ", b);
    }

    @Test
    void snippets() throws Exception {
        WithServiceStep step = new WithServiceStep();
        step.setCompose("test.yml");
        step.setPort(8080);
        step.setHealth("/health");
        new SnippetizerTester(j)
                .assertRoundTrip(
                        step,
                        "withService(compose: 'test.yml', health: '/health', port: 8080) {\n    // some block\n}");
    }
}
