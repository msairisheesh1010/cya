package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.SourceType;
import com.cya.config.PollingProperties;
import com.cya.polling.HostRateLimiter;
import com.cya.registry.PollTier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Discovery report: boards found and validated, registry by tier, jobs, and request rates per host —
 * both measured in this process and the steady-state rate the current tiers will need.
 */
@Component
public class DiscoveryReport {

    private final JdbcClient jdbc;
    private final HostRateLimiter rateLimiter;
    private final AdapterRegistry adapters;
    private final PollingProperties polling;

    public DiscoveryReport(JdbcClient jdbc, HostRateLimiter rateLimiter, AdapterRegistry adapters,
                           PollingProperties polling) {
        this.jdbc = jdbc;
        this.rateLimiter = rateLimiter;
        this.adapters = adapters;
        this.polling = polling;
    }

    public void print(PrintStream out) {
        out.println();
        out.println("==================== DISCOVERY REPORT ====================");

        out.println();
        out.println("Common Crawl index pages (per domain: done / pending / failed)");
        jdbc.sql("""
                        SELECT domain, count(*) FILTER (WHERE status = 'DONE'), count(*) FILTER (WHERE status = 'PENDING'),
                               count(*) FILTER (WHERE status = 'FAILED'), count(DISTINCT crawl)
                        FROM discovery_pages GROUP BY domain ORDER BY domain
                        """)
                .query((rs, n) -> String.format("  %-26s %4d / %4d / %3d   (%d crawls)", rs.getString(1), rs.getInt(2),
                        rs.getInt(3), rs.getInt(4), rs.getInt(5)))
                .list().forEach(out::println);

        out.println();
        out.println("Boards discovered (unique tokens) and validation results");
        String fmt = "  %-11s %8s %8s %8s %10s %8s %8s %12s%n";
        out.printf(fmt, "ATS", "FOUND", "VALID", "EMPTY", "NOT_FOUND", "ERROR", "PENDING", "VALID+US");
        int[] tot = new int[7];
        jdbc.sql("""
                        SELECT ats, count(*), count(*) FILTER (WHERE status = 'VALID'), count(*) FILTER (WHERE status = 'EMPTY'),
                               count(*) FILTER (WHERE status = 'NOT_FOUND'), count(*) FILTER (WHERE status = 'ERROR'),
                               count(*) FILTER (WHERE status = 'PENDING'),
                               count(*) FILTER (WHERE status = 'VALID' AND us_job_count > 0)
                        FROM discovered_boards GROUP BY ats ORDER BY ats
                        """)
                .query(rs -> {
                    int[] v = new int[7];
                    for (int i = 0; i < 7; i++) {
                        v[i] = rs.getInt(i + 2);
                        tot[i] += v[i];
                    }
                    out.printf(fmt, rs.getString(1), v[0], v[1], v[2], v[3], v[4], v[5], v[6]);
                });
        out.printf(fmt, "TOTAL", tot[0], tot[1], tot[2], tot[3], tot[4], tot[5], tot[6]);

        out.println();
        out.println("Registry: pollable sources by tier (origin: seed / discovered)");
        Map<String, int[]> tiers = new TreeMap<>();
        jdbc.sql("""
                        SELECT source_type, poll_tier, origin, count(*),
                               count(*) FILTER (WHERE last_success_at IS NULL)
                        FROM company_sources WHERE status IN ('ACTIVE', 'DEGRADED')
                        GROUP BY 1, 2, 3
                        """)
                .query(rs -> {
                    int[] row = tiers.computeIfAbsent(rs.getString(1), k -> new int[4]);
                    row[PollTier.valueOf(rs.getString(2)).ordinal()] += rs.getInt(4);
                    row[3] += rs.getInt(5);
                });
        String tf = "  %-11s %6s %6s %6s %8s %12s%n";
        out.printf(tf, "ATS", "HOT", "WARM", "COLD", "TOTAL", "NOT SYNCED");
        int[] tt = new int[4];
        tiers.forEach((type, r) -> {
            out.printf(tf, type, r[0], r[1], r[2], r[0] + r[1] + r[2], r[3]);
            for (int i = 0; i < 4; i++) tt[i] += r[i];
        });
        out.printf(tf, "TOTAL", tt[0], tt[1], tt[2], tt[0] + tt[1] + tt[2], tt[3]);
        jdbc.sql("""
                        SELECT origin, count(*) FROM company_sources WHERE status IN ('ACTIVE', 'DEGRADED')
                        GROUP BY origin ORDER BY origin
                        """)
                .query((rs, n) -> "  origin " + rs.getString(1) + ": " + rs.getInt(2)).list().forEach(out::println);
        int brokenOrDisabled = jdbc.sql("SELECT count(*) FROM company_sources WHERE status IN ('BROKEN', 'DISABLED')")
                .query(Integer.class).single();
        if (brokenOrDisabled > 0) out.println("  not polled (BROKEN/DISABLED): " + brokenOrDisabled);

        out.println();
        out.println("Jobs (US only; open = not closed)");
        jdbc.sql("""
                        SELECT s.source_type, count(*) FILTER (WHERE j.closed_at IS NULL),
                               count(*) FILTER (WHERE j.baseline), count(*) FILTER (WHERE NOT j.baseline),
                               count(DISTINCT j.company_id) FILTER (WHERE j.closed_at IS NULL)
                        FROM jobs j JOIN company_sources s ON s.id = j.source_id
                        GROUP BY ROLLUP (s.source_type) ORDER BY s.source_type NULLS LAST
                        """)
                .query((rs, n) -> String.format("  %-11s open=%-7d baseline=%-7d new=%-6d companies=%d",
                        rs.getString(1) == null ? "TOTAL" : rs.getString(1), rs.getInt(2), rs.getInt(3), rs.getInt(4),
                        rs.getInt(5)))
                .list().forEach(out::println);

        out.println();
        out.println("Requests/sec per host");
        out.println("  measured in this run (rate-limiter grants):");
        var stats = rateLimiter.stats();
        if (stats.isEmpty()) out.println("    (no requests made)");
        stats.forEach((host, s) -> out.printf("    %-28s requests=%-6d avg=%.2f/s  limit=%.2f/s%n", host, s.requests(),
                s.perSecond(), s.limitPerSecond()));
        out.println("  projected steady state from current tiers (1/interval per pollable source):");
        projectedLoad().forEach((host, rps) -> {
            double limit = rateLimiter.limitFor(host).perSecond();
            out.printf("    %-28s need=%.2f/s  limit=%.2f/s  utilization=%.0f%%%s%n", host, rps, limit,
                    100 * rps / limit, rps > limit ? "  <-- OVER LIMIT: polls will lag behind schedule"
                            : rps > 0.8 * limit ? "  <-- above 80%: little headroom for retries and bursts" : "");
        });
        out.println("==========================================================");
    }

    /** host -> requests/sec needed to poll every pollable source at its tier interval. */
    Map<String, Double> projectedLoad() {
        Map<String, Double> load = new LinkedHashMap<>();
        List<Object[]> rows = jdbc.sql("""
                        SELECT source_type, poll_tier, count(*) FROM company_sources
                        WHERE status IN ('ACTIVE', 'DEGRADED') GROUP BY 1, 2 ORDER BY 1
                        """)
                .query((rs, n) -> new Object[]{rs.getString(1), rs.getString(2), rs.getInt(3)}).list();
        for (Object[] r : rows) {
            SourceType type = SourceType.valueOf((String) r[0]);
            String host = adapters.find(type).map(a -> a.apiHost()).orElse(type.name());
            if (host == null) host = type.name();
            double secs = polling.tiers().of(PollTier.valueOf((String) r[1])).toSeconds();
            load.merge(host, (Integer) r[2] / secs, Double::sum);
        }
        return load;
    }
}
