package com.cya.search;

import com.cya.config.CyaProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Thin JSON-over-HTTP Meilisearch client. We use our own instead of the Java SDK because the SDK's
 * models lag behind the server (v1.59): here every request and response is plain JSON, so new server
 * features need no library upgrade.
 */
@Component
public class MeiliHttp {

    /** A Meilisearch error response or an unreachable server. */
    public static class MeiliException extends RuntimeException {
        private final int status;
        private final String code;

        public MeiliException(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }

        public int status() { return status; }

        public String code() { return code; }
    }

    private static final Duration TASK_TIMEOUT = Duration.ofMinutes(10);

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final String base;
    private final String key;
    private final ObjectMapper json;

    public MeiliHttp(CyaProperties props, ObjectMapper json) {
        this.base = props.meili().url().replaceAll("/+$", "");
        this.key = props.meili().masterKey();
        this.json = json;
    }

    public JsonNode get(String path) {
        return send("GET", path, null);
    }

    public JsonNode post(String path, Object body) {
        return send("POST", path, body);
    }

    public JsonNode put(String path, Object body) {
        return send("PUT", path, body);
    }

    public JsonNode patch(String path, Object body) {
        return send("PATCH", path, body);
    }

    public JsonNode delete(String path) {
        return send("DELETE", path, null);
    }

    public boolean healthy() {
        try {
            return "available".equals(get("/health").path("status").asText());
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** @return true if the index exists */
    public boolean indexExists(String uid) {
        try {
            get("/indexes/" + uid);
            return true;
        } catch (MeiliException e) {
            if (e.status() == 404) return false;
            throw e;
        }
    }

    // ------------------------------------------------------------------ write helpers (wait for the task)

    public void createIndex(String uid, String primaryKey) {
        await(post("/indexes", Map.of("uid", uid, "primaryKey", primaryKey)));
    }

    public void deleteIndexIfExists(String uid) {
        try {
            await(delete("/indexes/" + uid));
        } catch (MeiliException e) {
            // A missing index fails inside the enqueued task (index_not_found), not as an HTTP 404.
            if (e.status() != 404 && !"index_not_found".equals(e.code())) throw e;
        }
    }

    public void updateSettings(String uid, Object settings) {
        await(patch("/indexes/" + uid + "/settings", settings));
    }

    public void addDocuments(String uid, List<?> docs) {
        if (!docs.isEmpty()) await(post("/indexes/" + uid + "/documents", docs));
    }

    public void deleteDocuments(String uid, List<?> ids) {
        if (!ids.isEmpty()) await(post("/indexes/" + uid + "/documents/delete-batch", ids));
    }

    public void deleteDocumentsByFilter(String uid, String filter) {
        await(post("/indexes/" + uid + "/documents/delete", Map.of("filter", filter)));
    }

    public void swapIndexes(String a, String b) {
        await(post("/swap-indexes", List.of(Map.of("indexes", List.of(a, b)))));
    }

    /** Waits for an enqueued task and fails if it failed. */
    public JsonNode await(JsonNode enqueued) {
        long uid = enqueued.path("taskUid").asLong(-1);
        if (uid < 0) return enqueued;
        Instant deadline = Instant.now().plus(TASK_TIMEOUT);
        long sleepMs = 20;
        while (true) {
            JsonNode task = get("/tasks/" + uid);
            String status = task.path("status").asText();
            switch (status) {
                case "succeeded" -> {
                    return task;
                }
                case "failed", "canceled" -> {
                    JsonNode err = task.path("error");
                    throw new MeiliException(0, err.path("code").asText(status),
                            "task " + uid + " " + status + ": " + err.path("message").asText());
                }
                default -> {
                    if (Instant.now().isAfter(deadline)) {
                        throw new MeiliException(0, "timeout", "task " + uid + " still " + status);
                    }
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new MeiliException(0, "interrupted", "interrupted waiting for task " + uid);
                    }
                    sleepMs = Math.min(500, sleepMs * 2);
                }
            }
        }
    }

    // ------------------------------------------------------------------ transport

    private JsonNode send(String method, String path, Object body) {
        try {
            var req = HttpRequest.newBuilder(URI.create(base + path)).timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json");
            if (key != null && !key.isBlank()) req.header("Authorization", "Bearer " + key);
            req.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(json.writeValueAsBytes(body)));
            HttpResponse<byte[]> res = http.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
            JsonNode node = res.body().length == 0 ? json.createObjectNode() : json.readTree(res.body());
            if (res.statusCode() >= 400) {
                throw new MeiliException(res.statusCode(), node.path("code").asText("http_" + res.statusCode()),
                        method + " " + path + " -> " + res.statusCode() + ": " + node.path("message").asText());
            }
            return node;
        } catch (IOException e) {
            throw new MeiliException(0, "unreachable", method + " " + path + ": " + e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MeiliException(0, "interrupted", method + " " + path);
        }
    }
}
