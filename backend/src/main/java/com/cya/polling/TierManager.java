package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.config.TieringProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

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
 * Runs for one source after its first sync (PollWorker, discover) and daily for all sources. When a tier
 * changes, next_poll_at is pulled in so a promotion takes effect now, not after the old, longer interval.
 * The daily run only does anything in continuous (polling) mode.
 */
@Component
public class TierManager {

    private static final Logger log = LoggerFactory.getLogger(TierManager.class);

    private final JdbcClient jdbc;
    private final TieringProperties tiering;
    private final PollingProperties polling;

    public TierManager(JdbcClient jdbc, TieringProperties tiering, PollingProperties polling) {
        this.jdbc = jdbc;
        this.tiering = tiering;
        this.polling = polling;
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
        return jdbc.sql("""
                        WITH stats AS (
                            SELECT s.id,
                                   count(j.id) FILTER (WHERE j.closed_at IS NULL AND j.is_it) AS open_it,
                                   count(j.id) FILTER (WHERE j.is_it AND NOT j.baseline
                                                       AND j.first_seen_at > now() - interval '7 days') AS new_week,
                                   s.created_at < now() - make_interval(secs => :minAgeSecs) AS has_history
                            FROM company_sources s
                            LEFT JOIN jobs j ON j.source_id = s.id
                            WHERE s.last_success_at IS NOT NULL AND s.status <> 'DISABLED'
                              AND (CAST(:sourceId AS BIGINT) IS NULL OR s.id = :sourceId)
                            GROUP BY s.id, s.created_at
                        ), ranked AS (
                            SELECT id, CASE WHEN open_it = 0 THEN 0 ELSE GREATEST(
                                CASE WHEN open_it >= :hotOpen THEN 2 WHEN open_it >= :warmOpen THEN 1 ELSE 0 END,
                                CASE WHEN NOT has_history THEN 0
                                     WHEN new_week >= :hotNew THEN 2 WHEN new_week >= :warmNew THEN 1 ELSE 0 END
                            ) END AS rank
                            FROM stats
                        ), target AS (
                            SELECT id,
                                   CASE rank WHEN 2 THEN 'HOT' WHEN 1 THEN 'WARM' ELSE 'COLD' END AS tier,
                                   CASE rank WHEN 2 THEN :hotSecs WHEN 1 THEN :warmSecs ELSE :coldSecs END AS secs
                            FROM ranked
                        )
                        UPDATE company_sources s
                        SET poll_tier = t.tier,
                            next_poll_at = LEAST(s.next_poll_at, now() + make_interval(secs => t.secs))
                        FROM target t
                        WHERE t.id = s.id AND s.poll_tier <> t.tier
                        """)
                .param("sourceId", sourceId)
                .param("minAgeSecs", tiering.frequencyMinAge().toSeconds())
                .param("hotOpen", tiering.hotOpenItJobs())
                .param("warmOpen", tiering.warmOpenItJobs())
                .param("hotNew", tiering.hotNewPerWeek())
                .param("warmNew", tiering.warmNewPerWeek())
                .param("hotSecs", polling.tiers().hot().toSeconds())
                .param("warmSecs", polling.tiers().warm().toSeconds())
                .param("coldSecs", polling.tiers().cold().toSeconds())
                .update();
    }
}
