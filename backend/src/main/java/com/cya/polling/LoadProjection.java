package com.cya.polling;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.SourceType;
import com.cya.config.PollingProperties;
import com.cya.registry.PollTier;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Steady-state request rate per API host: every pollable source polled once per its tier interval, compared
 * with the host's rate limit. Used by the discover report and the admin stats endpoint.
 */
@Component
public class LoadProjection {

    /** @param utilization need / limit (1.0 = exactly at the limit) */
    public record HostLoad(String host, double needPerSecond, double limitPerSecond, double utilization) {}

    private final JdbcClient jdbc;
    private final HostRateLimiter rateLimiter;
    private final AdapterRegistry adapters;
    private final PollingProperties polling;

    public LoadProjection(JdbcClient jdbc, HostRateLimiter rateLimiter, AdapterRegistry adapters,
                          PollingProperties polling) {
        this.jdbc = jdbc;
        this.rateLimiter = rateLimiter;
        this.adapters = adapters;
        this.polling = polling;
    }

    public List<HostLoad> project() {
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
        List<HostLoad> out = new ArrayList<>();
        load.forEach((host, need) -> {
            double limit = rateLimiter.limitFor(host).perSecond();
            out.add(new HostLoad(host, need, limit, need / limit));
        });
        return out;
    }
}
