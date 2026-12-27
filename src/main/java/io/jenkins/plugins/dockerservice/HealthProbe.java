package io.jenkins.plugins.dockerservice;

import java.io.IOException;
import java.io.Serializable;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import jenkins.security.MasterToSlaveCallable;

/** Asks the service on the node of the build whether it is ready. */
class HealthProbe extends MasterToSlaveCallable<HealthProbe.Answer, IOException> {
    private static final long serialVersionUID = 1L;
    private static final int TIMEOUT_MILLIS = 5000;

    private final String url;

    /** @param url null to get only the time */
    HealthProbe(String url) {
        this.url = url;
    }

    /** @param time of the node, which is also the time in the logs of the containers */
    record Answer(boolean ready, String description, long time) implements Serializable {}

    @Override
    public Answer call() throws IOException {
        if (url == null) {
            return answer(true, "");
        }
        HttpURLConnection connection =
                (HttpURLConnection) URI.create(url).toURL().openConnection(Proxy.NO_PROXY);
        connection.setConnectTimeout(TIMEOUT_MILLIS);
        connection.setReadTimeout(TIMEOUT_MILLIS);
        connection.setInstanceFollowRedirects(false);
        try {
            int status = connection.getResponseCode();
            return answer(status > 0 && status < HttpURLConnection.HTTP_BAD_REQUEST, "HTTP " + status);
        } catch (IOException e) {
            return answer(false, "no answer");
        } finally {
            connection.disconnect();
        }
    }

    private static Answer answer(boolean ready, String description) {
        return new Answer(ready, description, System.currentTimeMillis());
    }
}
