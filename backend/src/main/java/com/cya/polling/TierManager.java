package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.config.TieringProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import com.cya.registry.PollTier;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Picks each synced source's poll tier as the higher of two signals:
 * <ul>
 *   <li><b>size</b> — open US IT jobs: >= hotOpenItJobs -> HOT, >= warmOpenItJobs -> WARM, else COLD.
 *       Known right after the first (baseline) sync, so discovered COLD boards are promoted at once.</li>
 *   <li><b>frequency</b> — new (non-baseline) IT jobs in the last 7 days: >= hotNewPerWeek -> HOT,
 *       >= warmNewPerWeek -> WARM (CLAUDE.md §7). Only counted once a source has a week of history.</li>
 * </ul>
 * Only IT jobs count: they are all we show. A board with 0 open IT jobs is always COLD, whatever its frequency: there is nothing for us to watch
 * closely, and those polls would spend rate-limit budget that active boards need.
 * <p><b>Cost-aware:</b> the activity tier is a wish. A poll of a large enterprise tenant is hundreds of requests,
 * so the tier is then lowered (most expensive sources first) until every host and every platform stays under
 * {@value #MAX_UTILIZATION_PCT}% of its rate limit ({@link PollCost}: scoped poll + amortized daily full sync).
 * Runs for one source after its first sync (PollWorker, discover) and daily for all sources. When a tier
 * changes, next_poll_at is pulled in so a promotion takes effect now, not after the old, longer interval.
 * The daily run only does anything in continuous (polling) mode.
 */
@Component
public class TierManager {

    private static final Logger log = LoggerFactory.getLogger(TierManager.class);

    static final int MAX_UTILIZATION_PCT = 80;

    private final JdbcClient jdbc;
    private final TieringProperties tiering;
    private final PollingProperties polling;
    private final PollCost cost;
    private final HostRateLimiter rateLimiter;
    private final com.cya.config.DetailProperties details;

    public TierManager(JdbcClient jdbc, TieringProperties tiering, PollingProperties polling, PollCost cost,
                       HostRateLimiter rateLimiter, com.cya.config.DetailProperties details) {
        this.jdbc = jdbc;
        this.tiering = tiering;
        this.polling = polling;
        this.cost = cost;
        this.rateLimiter = rateLimiter;
        this.details = details;
    }

    @Scheduled(cron = "${cya.polling.retier-cron:0 15 4 * * *}")
    public void retierAll() {
        if (!polling.enabled()) return;
        int changed = retier(null);
        log.info("retier done changedSources={}", changed);
    }

    /** Re-tiers one source (after its first sync). Returns 1 if its tier changed. */
    public int retierSource(long sourceId) {
        return retier(sourceId);
    }

    /** @param sourceId one source, or null for every synced source */
    public int retier(Long sourceId) {
        Map<Long, PollTier[]> activity = activityTiers(sourceId); // id -> {current, wanted}
        List<PollCost.SourceCost> costs = cost == null ? List.of() : cost.all();
        Map<Long, PollTier> desired = new HashMap<>();
        Map<Long, PollTier> current = new HashMap<>();
        for (var c : costs) {
            current.put(c.id(), c.tier());
            PollTier[] a = activity.get(c.id());
            desired.put(c.id(), a != null ? a[1] : c.tier());
        }
        activity.forEach((id, a) -> {
            current.putIfAbsent(id, a[0]);
            desired.putIfAbsent(id, a[1]);
        });
        capByCost(costs, desired);

        int changed = 0;
        for (var e : desired.entrySet()) {
            if (e.getValue() == current.get(e.getKey())) continue;
            changed += jdbc.sql("""
                            UPDATE company_sources SET poll_tier = :tier,
                                next_poll_at = LEAST(next_poll_at, now() + make_interval(secs => :secs))
                            WHERE id = :id
                            """)
                    .param("tier", e.getValue().name()).param("secs", polling.tiers().of(e.getValue()).toSeconds())
                    .param("id", e.getKey()).update();
        }
        // The cached costs carry each source's tier: drop them, or the next projection prices the old tiers.
        if (changed > 0 && cost != null) cost.invalidate();
        return changed;
    }

    /**
     * Lowers tiers until every host and platform projects under {@value #MAX_UTILIZATION_PCT}% of its limit.
     * Each step demotes, by one tier, the source with the most requests per poll among those still above COLD.
     */
    void capByCost(List<PollCost.SourceCost> costs, Map<Long, PollTier> desired) {
        Map<String, List<PollCost.SourceCost>> byHost = new HashMap<>();
        Map<String, List<PollCost.SourceCost>> byPlatform = new HashMap<>();
        for (var c : costs) {
            byHost.computeIfAbsent(c.host(), h -> new ArrayList<>()).add(c);
            if (c.platform() != null) byPlatform.computeIfAbsent(c.platform(), p -> new ArrayList<>()).add(c);
        }
        byHost.forEach((host, list) -> fit(list, desired, rateLimiter.limitFor(host).perSecond(), host));
        byPlatform.forEach((p, list) -> fit(list, desired, rateLimiter.platformLimit(p).perSecond(), "*" + p));
    }

    private void fit(List<PollCost.SourceCost> list, Map<Long, PollTier> desired, double limit, String name) {
        double budget = limit * MAX_UTILIZATION_PCT / 100.0;
        // shared hosts with many 1-request sources (Greenhouse) are not what this is for: skip cheap groups fast
        if (need(list, desired) <= budget) return;
        List<PollCost.SourceCost> byCost = new ArrayList<>(list);
        byCost.sort(Comparator.comparingDouble(PollCost.SourceCost::steadyRequests).reversed());
        while (need(list, desired) > budget) {
            PollCost.SourceCost victim = null;
            for (var c : byCost) {
                if (desired.get(c.id()) != PollTier.COLD) {
                    victim = c;
                    break;
                }
            }
            if (victim == null) {
                log.warn("cost-aware tiering: {} is over {}% even with every source COLD", name, MAX_UTILIZATION_PCT);
                return;
            }
            PollTier from = desired.get(victim.id());
            PollTier to = from == PollTier.HOT ? PollTier.WARM : PollTier.COLD;
            desired.put(victim.id(), to);
            log.info("cost-aware tiering: source={} {} -> {} (steady {} requests/poll; {} over budget)", victim.id(),
                    from, to, Math.round(victim.steadyRequests()), name);
        }
    }

    private double need(List<PollCost.SourceCost> list, Map<Long, PollTier> desired) {
        double n = 0;
        for (var c : list) n += c.need(desired.getOrDefault(c.id(), c.tier()), polling, details);
        return n;
    }

    /** The activity tier (size and posting frequency) of synced sources: id -> {current tier, wanted tier}. */
    private Map<Long, PollTier[]> activityTiers(Long sourceId) {
        Map<Long, PollTier[]> out = new HashMap<>();
        jdbc.sql("""
                        WITH stats AS (
                            SELECT s.id, s.poll_tier,
                                   count(j.id) FILTER (WHERE j.closed_at IS NULL AND j.is_it) AS open_it,
                                   count(j.id) FILTER (WHERE j.is_it AND NOT j.baseline
                                                       AND j.first_seen_at > now() - interval '7 days') AS new_week,
                                   s.created_at < now() - make_interval(secs => :minAgeSecs) AS has_history
                            FROM company_sources s
                            LEFT JOIN jobs j ON j.source_id = s.id
                            WHERE s.last_success_at IS NOT NULL AND s.status <> 'DISABLED'
                              AND (CAST(:sourceId AS BIGINT) IS NULL OR s.id = :sourceId)
                            GROUP BY s.id, s.poll_tier, s.created_at
                        )
                        SELECT id, poll_tier, CASE WHEN open_it = 0 THEN 0 ELSE GREATEST(
                            CASE WHEN open_it >= :hotOpen THEN 2 WHEN open_it >= :warmOpen THEN 1 ELSE 0 END,
                            CASE WHEN NOT has_history THEN 0
                                 WHEN new_week >= :hotNew THEN 2 WHEN new_week >= :warmNew THEN 1 ELSE 0 END
                        ) END AS rank
                        FROM stats
                        """)
                .param("sourceId", sourceId)
                .param("minAgeSecs", tiering.frequencyMinAge().toSeconds())
                .param("hotOpen", tiering.hotOpenItJobs())
                .param("warmOpen", tiering.warmOpenItJobs())
                .param("hotNew", tiering.hotNewPerWeek())
                .param("warmNew", tiering.warmNewPerWeek())
                .query((rs, n) -> {
                    int rank = rs.getInt(3);
                    out.put(rs.getLong(1), new PollTier[]{PollTier.valueOf(rs.getString(2)),
                            rank == 2 ? PollTier.HOT : rank == 1 ? PollTier.WARM : PollTier.COLD});
                    return null;
                }).list();
        return out;
    }
}
