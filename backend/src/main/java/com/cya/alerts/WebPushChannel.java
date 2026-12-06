package com.cya.alerts;

import com.cya.polling.HostRateLimiter;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Browser push: one message to every browser the user enabled notifications in. The payload is small JSON that the
 * service worker (web/public/sw.js) turns into a notification; a click opens {@code url} in Cya.
 */
@Component
public class WebPushChannel implements AlertChannel {

    private static final Logger log = LoggerFactory.getLogger(WebPushChannel.class);

    private final PushSubscriptions subscriptions;
    private final AlertsProperties props;
    private final ObjectMapper json;
    /** Null when VAPID keys are missing or invalid: push is off. */
    private final WebPushSender sender;
    private final String disabledReason;

    public WebPushChannel(PushSubscriptions subscriptions, AlertsProperties props, ObjectMapper json,
                          HostRateLimiter rateLimiter, PushTransport transport) {
        this.subscriptions = subscriptions;
        this.props = props;
        this.json = json;
        WebPushSender s = null;
        String reason = null;
        if (!props.vapid().configured()) {
            reason = "VAPID keys are not set: run ./cya vapid-keys and add the three lines to .env";
        } else {
            try {
                var vapid = new Vapid(props.vapid().publicKey(), props.vapid().privateKey(), props.vapid().subject(),
                        Clock.systemUTC());
                s = new WebPushSender(vapid, transport, subscriptions, rateLimiter, props);
            } catch (IllegalArgumentException e) {
                reason = e.getMessage();
            }
        }
        if (reason != null) log.info("browser push off: {}", reason);
        this.sender = s;
        this.disabledReason = reason;
    }

    @Override
    public String name() {
        return "push";
    }

    @Override
    public boolean enabled() {
        return sender != null;
    }

    public String disabledReason() {
        return disabledReason;
    }

    /** The key browsers subscribe with, or null when push is off. */
    public String publicKey() {
        return enabled() ? WebPushCrypto.b64(WebPushCrypto.b64(props.vapid().publicKey())) : null;
    }

    @Override
    public Result sendJob(long userId, AlertMatch m) {
        var j = m.job();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "job");
        p.put("title", j.title());
        p.put("body", NotificationText.jobLine(j));
        p.put("url", props.appUrl() + "/?job=" + j.id());
        p.put("tag", "cya-job-" + j.id());
        p.put("search", m.searchName());
        p.put("jobId", j.id());
        return send(userId, p, "job-" + j.id());
    }

    @Override
    public Result sendGroup(long userId, List<AlertMatch> ms) {
        if (ms.isEmpty()) return Result.NONE;
        boolean oneSearch = ms.stream().map(AlertMatch::searchId).distinct().count() == 1;
        String params = ms.getFirst().searchParams();
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "group");
        p.put("title", NotificationText.groupTitle(ms));
        p.put("body", NotificationText.groupBody(ms));
        p.put("url", props.appUrl() + (oneSearch && params != null && !params.isEmpty() ? "/?" + params : "/"));
        p.put("tag", oneSearch ? "cya-search-" + ms.getFirst().searchId() : "cya-group");
        p.put("count", ms.size());
        return send(userId, p, null);
    }

    @Override
    public Result sendTest(long userId) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("kind", "test");
        p.put("title", "Cya notifications are on");
        p.put("body", "New jobs that match your saved searches with alerts on will show up like this.");
        p.put("url", props.appUrl() + "/");
        p.put("tag", "cya-test");
        return send(userId, p, null);
    }

    private Result send(long userId, Map<String, Object> payload, String topic) {
        if (sender == null) return Result.NONE;
        String body;
        try {
            body = json.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        Result r = Result.NONE;
        for (var s : subscriptions.forUser(userId)) {
            r = r.plus(switch (sender.send(s, body, topic)) {
                case SENT -> new Result(1, 0, 0);
                case EXPIRED -> new Result(0, 0, 1);
                case FAILED -> new Result(0, 1, 0);
            });
        }
        return r;
    }
}
