package io.jenkins.plugins.dockerservice;

/**
 * Says why the block did not run. Not an {@link hudson.AbortException}: the Pipeline Graph View leaves that out for steps
 * with a block, so that the stage would be red without a reason. Without a stack trace, because the message says it all.
 */
class ServiceNotStartedException extends Exception {
    private static final long serialVersionUID = 1L;

    ServiceNotStartedException(String message) {
        super(message, null, false, false);
    }

    /** What the console shows, there it looks like any other error of a step. */
    @Override
    public String toString() {
        return "ERROR: " + getMessage();
    }
}
