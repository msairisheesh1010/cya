package com.cya.api;

import com.cya.events.SseHub;
import com.cya.pipeline.classify.JobClassifier;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.LoadProjection;
import com.cya.search.JobIndex;
import com.cya.search.MeiliHttp;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Operator views: the source registry and system stats.  */
@RestController
@RequestMapping("/api/admin")
public class AdminController {

    public record SourceRow(long id, String sourceKey, String company, String type, String tier, String status,
                            String origin, Instant lastSuccessAt, Instant nextPollAt, Integer lastJobCount,
                            long openJobs, long openItJobs, int consecutiveErrors, String lastError) {}

    public record Page<T>(List<T> items, long total, int page, int size) {}

    public record Stats(Instant time, int classifierVersion, Map<String, Long> companies,
                        Map<String, Map<String, Long>> sourcesByTypeAndStatus, Map<String, Long> sourcesByTier,
                        Map<String, Long> jobs, Map<String, Long> newItJobs, Map<String, Object> pollsLastHour,
                        Map<String, Object> search, List<LoadProjection.HostLoad> projectedLoad,
                        List<LoadProjection.HostLoad> projectedPlatformLoad,
                        Map<String, HostRateLimiter.HostStats> measuredLoad,
                        Map<String, HostRateLimiter.HostStats> measuredPlatformLoad) {}

    private final JdbcClient jdbc;
    private final LoadProjection load;
    private final MeiliHttp meili;
    private final SseHub sse;
    private final JobClassifier classifier;
    private final HostRateLimiter rateLimiter;

    public AdminController(JdbcClient jdbc, LoadProjection load, MeiliHttp meili, SseHub sse,
                           JobClassifier classifier, HostRateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
        this.jdbc = jdbc;
        this.load = load;
        this.meili = meili;
        this.sse = sse;
        this.classifier = classifier;
    }

    /** Sources, worst first (errors, then oldest success). Filters: type, status, tier, q (company or key). */
    @GetMapping("/sources")
    public Page<SourceRow> sources(@RequestParam(required = false) String type,
                                   @RequestParam(required = false) String status,
                                   @RequestParam(required = false) String tier,
                                   @RequestParam(required = false) String q,
                                   @RequestParam(defaultValue = "1") int page,
                                   @RequestParam(defaultValue = "50") int size) {
        if (page < 1 || size < 1 || size > 200) throw ApiException.badRequest("page >= 1 and 1 <= size <= 200");
        String where = """
                WHERE (CAST(:type AS TEXT) IS NULL OR s.source_type = :type)
                  AND (CAST(:status AS TEXT) IS NULL OR s.status = :status)
                  AND (CAST(:tier AS TEXT) IS NULL OR s.poll_tier = :tier)
                  AND (CAST(:q AS TEXT) IS NULL OR c.name ILIKE :q OR s.source_key ILIKE :q)
                """;
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", upper(type));
        params.put("status", upper(status));
        params.put("tier", upper(tier));
        params.put("q", q == null || q.isBlank() ? null : "%" + q.trim() + "%");
        long total = jdbc.sql("SELECT count(*) FROM company_sources s JOIN companies c ON c.id = s.company_id "
                + where).params(params).query(Long.class).single();
        params.put("limit", size);
        params.put("offset", (page - 1) * size);
        List<SourceRow> items = jdbc.sql("""
                        SELECT s.*, c.name AS company,
                               (SELECT count(*) FROM jobs j WHERE j.source_id = s.id AND j.closed_at IS NULL) AS open_jobs,
                               (SELECT count(*) FROM jobs j
                                WHERE j.source_id = s.id AND j.closed_at IS NULL AND j.is_it) AS open_it_jobs
                        FROM company_sources s JOIN companies c ON c.id = s.company_id
                        """ + where + """
                        ORDER BY s.consecutive_errors DESC, s.last_success_at NULLS FIRST, s.id
                        LIMIT :limit OFFSET :offset
                        """)
                .params(params)
                .query((rs, n) -> new SourceRow(rs.getLong("id"), rs.getString("source_key"), rs.getString("company"),
                        rs.getString("source_type"), rs.getString("poll_tier"), rs.getString("status"),
                        rs.getString("origin"), instant(rs.getTimestamp("last_success_at")),
                        instant(rs.getTimestamp("next_poll_at")), (Integer) rs.getObject("last_job_count"),
                        rs.getLong("open_jobs"), rs.getLong("open_it_jobs"), rs.getInt("consecutive_errors"),
                        rs.getString("last_error")))
                .list();
        return new Page<>(items, total, page, size);
    }

    @GetMapping("/stats")
    public Stats stats() {
        Map<String, Long> companies = Map.of("total", count("SELECT count(*) FROM companies"));

        Map<String, Map<String, Long>> byTypeStatus = new LinkedHashMap<>();
        jdbc.sql("SELECT source_type, status, count(*) FROM company_sources GROUP BY 1, 2 ORDER BY 1, 2")
                .query((rs, n) -> {
                    byTypeStatus.computeIfAbsent(rs.getString(1), k -> new LinkedHashMap<>())
                            .put(rs.getString(2), rs.getLong(3));
                    return null;
                }).list();
        Map<String, Long> byTier = pairs("""
                SELECT poll_tier, count(*) FROM company_sources WHERE status IN ('ACTIVE', 'DEGRADED')
                GROUP BY 1 ORDER BY 1""");

        Map<String, Long> jobs = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT count(*) FILTER (WHERE closed_at IS NULL),
                               count(*) FILTER (WHERE closed_at IS NULL AND is_it),
                               count(*) FILTER (WHERE closed_at IS NULL AND is_it = false),
                               count(*) FILTER (WHERE closed_at IS NULL AND is_it IS NULL),
                               count(*) FILTER (WHERE closed_at > now() - interval '24 hours'),
                               count(*) FILTER (WHERE index_dirty_at IS NOT NULL)
                        FROM jobs
                        """)
                .query((rs, n) -> {
                    jobs.put("open", rs.getLong(1));
                    jobs.put("openIt", rs.getLong(2));
                    jobs.put("openNonIt", rs.getLong(3));
                    jobs.put("unclassified", rs.getLong(4));
                    jobs.put("closedLast24h", rs.getLong(5));
                    jobs.put("awaitingIndex", rs.getLong(6));
                    return null;
                }).list();

        Map<String, Long> newIt = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT count(*) FILTER (WHERE first_seen_at > now() - interval '1 hour'),
                               count(*) FILTER (WHERE first_seen_at > now() - interval '24 hours'),
                               count(*)
                        FROM jobs WHERE is_it AND NOT baseline AND first_seen_at > now() - interval '7 days'
                        """)
                .query((rs, n) -> {
                    newIt.put("1h", rs.getLong(1));
                    newIt.put("24h", rs.getLong(2));
                    newIt.put("7d", rs.getLong(3));
                    return null;
                }).list();

        Map<String, Object> polls = new LinkedHashMap<>();
        jdbc.sql("""
                        SELECT outcome, count(*), round(avg(duration_ms)) FROM poll_runs
                        WHERE started_at > now() - interval '1 hour' GROUP BY 1 ORDER BY 1
                        """)
                .query((rs, n) -> {
                    polls.put(rs.getString(1), Map.of("count", rs.getLong(2), "avgDurationMs", rs.getLong(3)));
                    return null;
                }).list();

        Map<String, Object> search = new LinkedHashMap<>();
        search.put("index", JobIndex.NAME);
        search.put("sseClients", sse.clientCount());
        try {
            var st = meili.get("/indexes/" + JobIndex.NAME + "/stats");
            search.put("available", true);
            search.put("documents", st.path("numberOfDocuments").asLong());
            search.put("indexing", st.path("isIndexing").asBoolean());
        } catch (RuntimeException e) {
            search.put("available", false);
        }

        var projection = load.projectAll();
        return new Stats(Instant.now(), classifier.version(), companies, byTypeStatus, byTier, jobs, newIt, polls,
                search, new ArrayList<>(projection.hosts()), new ArrayList<>(projection.platforms()),
                rateLimiter.stats(), rateLimiter.platformStats());
    }

    private long count(String sql) {
        return jdbc.sql(sql).query(Long.class).single();
    }

    private Map<String, Long> pairs(String sql) {
        Map<String, Long> m = new LinkedHashMap<>();
        jdbc.sql(sql).query((rs, n) -> {
            m.put(rs.getString(1), rs.getLong(2));
            return null;
        }).list();
        return m;
    }

    private static String upper(String s) {
        return s == null || s.isBlank() ? null : s.trim().toUpperCase(Locale.ROOT);
    }

    private static Instant instant(java.sql.Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
