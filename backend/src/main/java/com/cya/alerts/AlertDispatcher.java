package com.cya.alerts;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends matches through every enabled channel, with per-user grouping: in any window (1 minute) the first matches up
 * to the threshold (5) go out at once, one notification each, so a single new job is never delayed. Matches beyond
 * that are held, and sent as one grouped notification when the window ends ({@link #tick}).
 */
@Component
public class AlertDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AlertDispatcher.class);

    private final List<AlertChannel> channels;
    private final AlertsProperties props;
    private final JdbcClient jdbc;
    private final Clock clock;
    private final Map<Long, Window> windows = new HashMap<>();

    private static final class Window {
        final Instant start;
        int sent;
        final List<AlertMatch> held = new ArrayList<>();

        Window(Instant start) {
            this.start = start;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AlertDispatcher(List<AlertChannel> channels, AlertsProperties props, JdbcClient jdbc) {
        this(channels, props, jdbc, Clock.systemUTC());
    }

    AlertDispatcher(List<AlertChannel> channels, AlertsProperties props, JdbcClient jdbc, Clock clock) {
        this.channels = channels;
        this.props = props;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    public boolean anyChannelEnabled() {
        return channels.stream().anyMatch(AlertChannel::enabled);
    }

    /** A new match: sent now, or held for the window's grouped notification. */
    public void offer(AlertMatch m) {
        List<AlertMatch> group = null;
        boolean now;
        synchronized (windows) {
            Instant t = clock.instant();
            Window w = windows.get(m.userId());
            if (w != null && !t.isBefore(w.start.plus(props.groupWindow()))) {
                group = w.held.isEmpty() ? null : List.copyOf(w.held);
                w = null;
            }
            if (w == null) {
                w = new Window(t);
                windows.put(m.userId(), w);
            }
            now = w.sent < props.groupThreshold();
            if (now) w.sent++;
            else w.held.add(m);
        }
        // send outside the lock: a slow push service must not hold up other users' matches
        if (group != null) sendGroup(m.userId(), group);
        if (now) {
            mark(m, "IMMEDIATE");
            for (var c : channels) if (c.enabled()) log(c, "job", c.sendJob(m.userId(), m), 1);
        } else {
            mark(m, "GROUPED");
        }
    }

    /** Ends windows that are over: their held matches go out as one grouped notification. Called every few seconds. */
    public void tick() {
        Map<Long, List<AlertMatch>> due = new HashMap<>();
        synchronized (windows) {
            Instant t = clock.instant();
            var it = windows.entrySet().iterator();
            while (it.hasNext()) {
                var e = it.next();
                if (t.isBefore(e.getValue().start.plus(props.groupWindow()))) continue;
                if (!e.getValue().held.isEmpty()) due.put(e.getKey(), List.copyOf(e.getValue().held));
                it.remove();
            }
        }
        due.forEach(this::sendGroup);
    }

    private void sendGroup(long userId, List<AlertMatch> group) {
        for (var c : channels) if (c.enabled()) log(c, "group", c.sendGroup(userId, group), group.size());
    }

    private void mark(AlertMatch m, String delivery) {
        if (jdbc == null) return;
        jdbc.sql("UPDATE alert_deliveries SET delivery = ? WHERE saved_search_id = ? AND job_id = ?")
                .params(delivery, m.searchId(), m.job().id()).update();
    }

    private static void log(AlertChannel c, String kind, AlertChannel.Result r, int matches) {
        log.info("alert sent channel={} kind={} matches={} sent={} failed={} removed={}", c.name(), kind, matches,
                r.sent(), r.failed(), r.removed());
    }
}
