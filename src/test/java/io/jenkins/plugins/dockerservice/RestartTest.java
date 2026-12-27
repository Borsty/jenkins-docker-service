package io.jenkins.plugins.dockerservice;

import static org.junit.jupiter.api.Assertions.assertEquals;

import hudson.Functions;
import java.nio.file.Files;
import java.nio.file.Path;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.jenkinsci.plugins.workflow.test.steps.SemaphoreStep;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.JenkinsSessionExtension;

class RestartTest {
    @RegisterExtension
    private final JenkinsSessionExtension sessions = new JenkinsSessionExtension();

    @TempDir
    private Path directory;

    private static WorkflowRun build(JenkinsRule j) {
        return j.jenkins.getItemByFullName("p", WorkflowJob.class).getBuildByNumber(1);
    }

    @Test
    void theServiceSurvivesARestart() throws Throwable {
        Assumptions.assumeFalse(Functions.isWindows(), "the fake docker is a shell script");
        try (FakeDocker docker = new FakeDocker(directory)) {
            docker.write("hang", "");
            sessions.then(j -> {
                WorkflowJob job = j.createProject(WorkflowJob.class, "p");
                job.setDefinition(WithServiceStepTest.script(
                        docker, "withService(image: 'shop:1', port: 8080) { semaphore 'tests' }\necho 'end'"));
                j.waitForMessage("Container app Started", job.scheduleBuild2(0).waitForStart());
            });
            assertEquals(0, docker.count(" down "));
            Files.delete(directory.resolve("hang"));
            sessions.then(j -> SemaphoreStep.waitForStart("tests/1", build(j)));
            assertEquals(2, docker.count(" up "));
            assertEquals(0, docker.count(" down "));
            sessions.then(j -> {
                SemaphoreStep.success("tests/1", null);
                WorkflowRun b = j.assertBuildStatusSuccess(j.waitForCompletion(build(j)));
                j.assertLogContains("end", b);
            });
            assertEquals(2, docker.count(" up "));
            assertEquals(1, docker.count(" down "));
        }
    }
}
