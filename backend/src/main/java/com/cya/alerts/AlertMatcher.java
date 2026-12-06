package com.cya.alerts;

import com.cya.api.JobQueryParser;
import com.cya.events.NewJobEvent;
import com.cya.search.JobQuery;
import com.cya.search.JobSummary;
import com.cya.search.SearchService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Matches each new job against every saved search with alerts on, and hands the matches to {@link AlertDispatcher}.
 *
 * <p>Only jobs a person would want to hear about: new (found after its board's first sync, not baseline), open, IT
 * (the event is published for indexed IT jobs only), with a real id. New jobs are collected for {@code batch-delay}
 * (2 s) and then matched in one Meilisearch multi-search, one query per saved search restricted to those job ids, so
 * a match means exactly "this job is in the saved search's results" (same text matching and filters as the search
 * API, minus since / fresh / sort / paging / status). A (search, job) pair is recorded in alert_deliveries and never
 * alerts twice; a job matching several of a user's searches alerts once.
 */
@Component
public class AlertMatcher {

    private static final Logger log = LoggerFactory.getLogger(AlertMatcher.class);

    private final SearchService search;
    private final JdbcClient jdbc;
    private final AlertDispatcher dispatcher;
    private final ObjectMapper json;
    private final ConcurrentLinkedQueue<JobSummary> pending = new ConcurrentLinkedQueue<>();
    private final ScheduledExecutorService timer;

    private record SavedSearch(long id, long userId, String name, String query, JsonNode filters) {}

    public AlertMatcher(SearchService search, JdbcClient jdbc, AlertDispatcher dispatcher, ObjectMapper json,
                        AlertsProperties props, @Value("${cya.polling.enabled:false}") boolean polling) {
        this.search = search;
        this.jdbc = jdbc;
        this.dispatcher = dispatcher;
        this.json = json;
        // Only a polling process finds new jobs. Its own timer (not @Scheduled): alerts must not depend on
        // cya.scheduling.enabled, and tests call flush() and dispatcher.tick() themselves.
        if (polling) {
            timer = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "alerts");
                t.setDaemon(true);
                return t;
            });
            long batch = Math.max(200, props.batchDelay().toMillis());
            timer.scheduleWithFixedDelay(this::flushQuietly, batch, batch, TimeUnit.MILLISECONDS);
            timer.scheduleWithFixedDelay(dispatcher::tick, 5, 5, TimeUnit.SECONDS);
        } else {
            timer = null;
        }
    }

    @EventListener
    public void onNewJob(NewJobEvent e) {
        JobSummary j = e.job();
        if (j == null || j.isBaseline() || j.closed() || j.id() <= 0) return;
        pending.add(j);
    }

    private void flushQuietly() {
        try {
            flush();
        } catch (RuntimeException e) {
            // Meilisearch or the DB is down: these jobs are not matched (the feed still shows them)
            log.warn("alert matching failed error={}", e.toString());
        }
    }

    /** Matches the collected new jobs; returns the matches handed to the dispatcher. Package-visible for tests. */
    public int flush() {
        Map<Long, JobSummary> jobs = new LinkedHashMap<>();
        for (JobSummary j; (j = pending.poll()) != null; ) jobs.put(j.id(), j);
        if (jobs.isEmpty() || !dispatcher.anyChannelEnabled()) return 0;

        List<SavedSearch> searches = new ArrayList<>();
        List<JobQuery> queries = new ArrayList<>();
        for (SavedSearch s : alertSearches()) {
            try {
                queries.add(JobQueryParser.forAlerts(s.query(), s.filters()));
                searches.add(s);
            } catch (RuntimeException e) {
                log.warn("saved search {} skipped for alerts: {}", s.id(), e.getMessage());
            }
        }
        if (searches.isEmpty()) return 0;

        List<Set<Long>> hits = search.matchingIds(queries, jobs.keySet());
        int offered = 0;
        Set<String> alerted = new HashSet<>(); // userId:jobId already offered in this batch
        for (int i = 0; i < searches.size(); i++) {
            SavedSearch s = searches.get(i);
            for (long jobId : hits.get(i)) {
                if (!recordNew(s, jobId)) continue; // this search already alerted for this job
                if (!alerted.add(s.userId() + ":" + jobId) || alertedBefore(s.userId(), jobId, s.id())) {
                    mark(s.id(), jobId, "DUPLICATE"); // another of the user's searches covers it
                    continue;
                }
                dispatcher.offer(new AlertMatch(s.userId(), s.id(), s.name(),
                        JobQueryParser.toQueryString(s.query(), s.filters()), jobs.get(jobId)));
                offered++;
            }
        }
        if (offered > 0) log.info("alert matches jobs={} searches={} matches={}", jobs.size(), searches.size(), offered);
        return offered;
    }

    private List<SavedSearch> alertSearches() {
        return jdbc.sql("SELECT id, user_id, name, query, filters::text FROM saved_searches WHERE alerts_enabled ORDER BY id")
                .query((rs, n) -> new SavedSearch(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getString(4),
                        readJson(rs.getString(5))))
                .list();
    }

    private JsonNode readJson(String s) {
        try {
            return s == null ? json.createObjectNode() : json.readTree(s);
        } catch (Exception e) {
            return json.createObjectNode();
        }
    }

    private boolean recordNew(SavedSearch s, long jobId) {
        return jdbc.sql("""
                        INSERT INTO alert_deliveries (user_id, saved_search_id, job_id) VALUES (?, ?, ?)
                        ON CONFLICT (saved_search_id, job_id) DO NOTHING
                        """).params(s.userId(), s.id(), jobId).update() > 0;
    }

    /** The job already alerted this user through another search (in an earlier batch). */
    private boolean alertedBefore(long userId, long jobId, long searchId) {
        return jdbc.sql("""
                        SELECT EXISTS (SELECT 1 FROM alert_deliveries WHERE user_id = ? AND job_id = ?
                                       AND saved_search_id <> ? AND delivery IN ('IMMEDIATE', 'GROUPED'))
                        """).params(userId, jobId, searchId).query(Boolean.class).single();
    }

    private void mark(long searchId, long jobId, String delivery) {
        jdbc.sql("UPDATE alert_deliveries SET delivery = ? WHERE saved_search_id = ? AND job_id = ?")
                .params(delivery, searchId, jobId).update();
    }

    @PreDestroy
    void stop() {
        if (timer != null) timer.shutdownNow();
    }
}
