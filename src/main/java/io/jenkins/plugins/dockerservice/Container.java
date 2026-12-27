package io.jenkins.plugins.dockerservice;

import java.util.ArrayList;
import java.util.List;
import net.sf.json.JSONArray;
import net.sf.json.JSONObject;

/** A container as {@code docker compose ps} describes it. */
record Container(
        String id,
        String name,
        String service,
        String image,
        String state,
        String health,
        int exitCode,
        List<Port> ports) {
    /** 128 + SIGKILL */
    private static final int KILLED = 137;

    record Port(int inContainer, int onNode) {}

    /** One object per line, or one array before Compose 2.21. */
    static List<Container> parse(String json, String project) {
        List<Container> containers = new ArrayList<>();
        for (String line : json.split("\\R")) {
            if (line.startsWith("[")) {
                for (Object item : JSONArray.fromObject(line)) {
                    containers.add(of((JSONObject) item, project));
                }
            } else if (line.startsWith("{")) {
                containers.add(of(JSONObject.fromObject(line), project));
            }
        }
        return containers;
    }

    private static Container of(JSONObject json, String project) {
        List<Port> ports = new ArrayList<>();
        JSONArray publishers = json.optJSONArray("Publishers");
        if (publishers != null) {
            for (Object item : publishers) {
                JSONObject port = (JSONObject) item;
                if (port.optInt("PublishedPort") > 0) {
                    ports.add(new Port(port.getInt("TargetPort"), port.getInt("PublishedPort")));
                }
            }
        }
        String name = json.getString("Name");
        return new Container(
                json.getString("ID"),
                name.startsWith(project + "-") ? name.substring(project.length() + 1) : name,
                json.getString("Service"),
                json.optString("Image"),
                json.getString("State"),
                json.optString("Health"),
                json.optInt("ExitCode"),
                ports);
    }

    Container withoutHealthCheck() {
        return new Container(id, name, service, image, state, "", exitCode, ports);
    }

    boolean isRunning() {
        return state.equals("running");
    }

    boolean isStopped() {
        return state.equals("exited") || state.equals("dead");
    }

    /** Containers that only prepare something end with 0. */
    boolean isFailed() {
        return isStopped() && exitCode != 0 || health.equals("unhealthy");
    }

    /** Without a health check, running is all that Docker knows. */
    boolean isReady() {
        return isRunning() ? health.isEmpty() || health.equals("healthy") : isStopped() && exitCode == 0;
    }

    String describe() {
        if (isStopped()) {
            return "exited with code " + exitCode + (exitCode == KILLED ? " (killed, often for lack of memory)" : "");
        }
        return health.isEmpty() ? state : health;
    }
}
