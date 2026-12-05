package com.cya.polling;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.SourceType;
import com.cya.config.DetailProperties;
import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What polling each source costs in requests, for the load projection and cost-aware tiering.
 * <ul>
 *   <li><b>steady</b>: requests of one HOT/WARM/COLD poll: the median of its SCOPED/REGULAR polls over the last
 *       7 days. Without any yet, an estimate: the learned IT scope's list pages, or the whole list's pages.</li>
 *   <li><b>full</b>: requests of a full sync (median of FULL polls, else the baseline: an upper bound,
 *       it includes the detail backlog), amortized over the tier's full-sync interval (daily, weekly for COLD).</li>
 * </ul>
 * Baseline polls never count as steady state.
 */
@Component
public class PollCost {

    /** @param platform the rate-limit platform suffix (".myworkdayjobs.com") or null */
    public record SourceCost(long id, SourceType type, String host, String platform, PollTier tier,
                             double steadyRequests, double fullRequests, boolean scoped, boolean measured) {

        /** Requests per second this source needs at a given tier. */
        public double need(PollTier t, PollingProperties polling, DetailProperties details) {
            return steadyNeed(t, polling) + fullRequests / details.fullSyncInterval(t).toSeconds();
        }

        /** Requests per second of the regular (non-full) polls alone. */
        public double steadyNeed(PollTier t, PollingProperties polling) {
            return steadyRequests / polling.tiers().of(t).toSeconds();
        }
    }

    private final JdbcClient jdbc;
    private final AdapterRegistry adapters;
    private final HostRateLimiter rateLimiter;
    private final ObjectMapper json;

    private final DetailProperties details;

    @org.springframework.beans.factory.annotation.Autowired
    public PollCost(JdbcClient jdbc, AdapterRegistry adapters, HostRateLimiter rateLimiter, ObjectMapper json,
                    DetailProperties details) {
        this.jdbc = jdbc;
        this.adapters = adapters;
        this.rateLimiter = rateLimiter;
        this.json = json;
        this.details = details;
    }

    public PollCost(JdbcClient jdbc, AdapterRegistry adapters, HostRateLimiter rateLimiter, ObjectMapper json) {
        this(jdbc, adapters, rateLimiter, json, new DetailProperties(200, null, null));
    }

    public DetailProperties details() {
        return details;
    }

    private volatile List<SourceCost> cached;
    private volatile long cachedAt;

    /**
     * Every pollable source's cost. Memoized for 30 s: discovery re-tiers after each of thousands of first syncs,
     * and the numbers barely move within a few seconds.
     */
    public List<SourceCost> all() {
        long now = System.nanoTime();
        List<SourceCost> c = cached;
        if (c != null && now - cachedAt < 30_000_000_000L) return c;
        c = List.copyOf(compute());
        cached = c;
        cachedAt = now;
        return c;
    }

    /** Forget the memoized costs (after a re-tier: each cost carries the source's tier). */
    public void invalidate() {
        cached = null;
    }

    private List<SourceCost> compute() {
        Map<Long, Double> steady = medians("('SCOPED', 'REGULAR')", "7 days");
        Map<Long, Double> full = medians("('FULL')", "7 days");
        // Baselines (and polls recorded before poll kinds existed) only stand in for a missing FULL.
        Map<Long, Double> baseline = jdbc.sql("""
                        SELECT source_id, percentile_cont(0.5) WITHIN GROUP (ORDER BY requests) FROM poll_runs
                        WHERE requests IS NOT NULL AND outcome = 'SUCCESS' AND (poll_kind = 'BASELINE' OR poll_kind IS NULL)
                        GROUP BY 1
                        """).query((rs, n) -> Map.entry(rs.getLong(1), rs.getDouble(2))).list().stream()
                .collect(HashMap::new, (m, e) -> m.put(e.getKey(), e.getValue()), HashMap::putAll);

        List<SourceCost> out = new ArrayList<>();
        jdbc.sql("""
                        SELECT id, source_type, poll_tier, config::text, it_scope::text, last_job_count
                        FROM company_sources WHERE status IN ('ACTIVE', 'DEGRADED')
                        """)
                .query((rs, n) -> {
                    long id = rs.getLong(1);
                    SourceType type = SourceType.valueOf(rs.getString(2));
                    JsonNode config = read(rs.getString(4));
                    JsonNode scope = read(rs.getString(5));
                    Integer listed = (Integer) rs.getObject(6);
                    String host = host(type, config);
                    boolean scoped = scope != null && !scope.path("itIds").isEmpty();
                    Double measured = steady.get(id);
                    double s = measured != null ? measured : estimate(type, scoped ? Integer.valueOf(scope.path("scopedListed").asInt()) : listed, scoped);
                    double f = full.getOrDefault(id, baseline.getOrDefault(id, estimate(type, listed, false)));
                    out.add(new SourceCost(id, type, host, rateLimiter.platformFor(host),
                            PollTier.valueOf(rs.getString(3)), Math.max(1, s), Math.max(1, f), scoped, measured != null));
                    return null;
                }).list();
        return out;
    }

    /** List requests of one poll, from the number of jobs it reads. */
    static double estimate(SourceType type, Integer jobs, boolean scoped) {
        int n = jobs == null ? 0 : jobs;
        return switch (type) {
            // first page, US-facet page, then 20 per page (a scoped poll is one search)
            case WORKDAY -> 2 + Math.ceil(n / 20.0);
            // newest first with early stop: the facet lookup, then a page or two
            case ORACLE -> 3;
            case ICIMS -> Math.max(1, Math.ceil(n / 50.0));
            case SMARTRECRUITERS -> Math.max(1, Math.ceil(n / 100.0));
            default -> 1;
        };
    }

    private Map<Long, Double> medians(String kinds, String window) {
        Map<Long, Double> m = new HashMap<>();
        jdbc.sql("SELECT source_id, percentile_cont(0.5) WITHIN GROUP (ORDER BY requests) FROM poll_runs "
                        + "WHERE requests IS NOT NULL AND outcome IN ('SUCCESS', 'NOT_MODIFIED') AND poll_kind IN " + kinds
                        + " AND started_at > now() - interval '" + window + "' GROUP BY 1")
                .query((rs, n) -> m.put(rs.getLong(1), rs.getDouble(2))).list();
        return m;
    }

    private String host(SourceType type, JsonNode config) {
        String h = adapters.find(type).map(a -> a.apiHost(config)).orElse(null);
        return h == null ? type.name() : h.toLowerCase(Locale.ROOT);
    }

    private JsonNode read(String s) {
        try {
            return s == null ? null : json.readTree(s);
        } catch (Exception e) {
            return null;
        }
    }
}
