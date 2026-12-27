package io.jenkins.plugins.dockerservice;

import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Launcher;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

/** {@code withService}: runs a block while a service and what it needs are up. */
public class WithServiceStep extends Step implements Serializable {
    private static final long serialVersionUID = 1L;
    static final int DEFAULT_TIMEOUT = 120;
    static final String DEFAULT_SERVICE = "app";

    private String compose;
    private String image;
    private String service = DEFAULT_SERVICE;
    private Integer port;
    private String health;
    private int timeout = DEFAULT_TIMEOUT;
    private LinkedHashMap<String, String> env = new LinkedHashMap<>();

    @DataBoundConstructor
    public WithServiceStep() {
        // either compose or image is needed, see validate()
    }

    public String getCompose() {
        return compose;
    }

    /** Path of a Compose file in the workspace. */
    @DataBoundSetter
    public void setCompose(String compose) {
        this.compose = Util.fixEmptyAndTrim(compose);
    }

    public String getImage() {
        return image;
    }

    /** Instead of a Compose file, for a service that needs nothing else. */
    @DataBoundSetter
    public void setImage(String image) {
        this.image = Util.fixEmptyAndTrim(image);
    }

    public String getService() {
        return service;
    }

    /** The service under test, as it is called in the Compose file. */
    @DataBoundSetter
    public void setService(String service) {
        this.service = Util.fixNull(Util.fixEmptyAndTrim(service), DEFAULT_SERVICE);
    }

    public Integer getPort() {
        return port;
    }

    /** Port in the container. On the node, it gets a free one. */
    @DataBoundSetter
    public void setPort(Integer port) {
        this.port = port;
    }

    public String getHealth() {
        return health;
    }

    /** Path that answers with a status below 400 once the service is ready. */
    @DataBoundSetter
    public void setHealth(String health) {
        this.health = Util.fixEmptyAndTrim(health);
    }

    public int getTimeout() {
        return timeout;
    }

    /** Seconds from the start of the containers until they have to be ready. */
    @DataBoundSetter
    public void setTimeout(int timeout) {
        this.timeout = timeout;
    }

    public Map<String, String> getEnv() {
        return env;
    }

    /** Variables for the Compose file, or for the container of {@link #getImage()}. */
    @DataBoundSetter
    public void setEnv(Map<String, ?> env) {
        this.env = new LinkedHashMap<>();
        if (env != null) {
            env.forEach((name, value) -> {
                if (value != null) {
                    this.env.put(name, value.toString());
                }
            });
        }
    }

    private void validate() throws ServiceNotStartedException {
        if ((compose == null) == (image == null)) {
            throw new ServiceNotStartedException("withService needs either compose or image");
        }
        if (health != null && port == null) {
            throw new ServiceNotStartedException("withService needs the port for health: " + health);
        }
    }

    @Override
    public StepExecution start(StepContext context) throws ServiceNotStartedException {
        validate();
        return new WithServiceExecution(this, context);
    }

    @Extension
    public static class DescriptorImpl extends StepDescriptor {
        @Override
        public String getFunctionName() {
            return "withService";
        }

        @Override
        public String getDisplayName() {
            return "Docker: run a service during the block";
        }

        @Override
        public boolean takesImplicitBlockArgument() {
            return true;
        }

        /** Shown next to the step name, for example in the Pipeline Graph View. */
        @Override
        public String argumentsToString(Map<String, Object> arguments) {
            Object what = arguments.getOrDefault("compose", arguments.get("image"));
            return what == null ? null : what.toString();
        }

        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return Set.of(Run.class, TaskListener.class, FilePath.class, Launcher.class, EnvVars.class, FlowNode.class);
        }
    }
}
