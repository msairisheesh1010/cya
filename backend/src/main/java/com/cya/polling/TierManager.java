package com.cya.polling;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Re-tiers sources daily by how often they post (CLAUDE.md §7): >= 5 new jobs/week -> HOT, >= 1 -> WARM,
 * else COLD. Baseline jobs (first sync) don't count, and sources younger than a week keep their seed tier
 * because a partial week would under-count them.
 */
@Component
@ConditionalOnProperty(name = "cya.polling.enabled", havingValue = "true")
public class TierManager {

    private static final Logger log = LoggerFactory.getLogger(TierManager.class);

    static final int HOT_PER_WEEK = 5;
    static final int WARM_PER_WEEK = 1;

    private final JdbcClient jdbc;

    public TierManager(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(cron = "${cya.polling.retier-cron:0 15 4 * * *}")
    public void retier() {
        int changed = jdbc.sql("""
                        UPDATE company_sources s SET poll_tier = x.tier
                        FROM (
                            SELECT s2.id,
                                   CASE WHEN count(j.id) >= :hot THEN 'HOT'
                                        WHEN count(j.id) >= :warm THEN 'WARM'
                                        ELSE 'COLD' END AS tier
                            FROM company_sources s2
                            LEFT JOIN jobs j ON j.source_id = s2.id AND NOT j.baseline
                                             AND j.first_seen_at > now() - interval '7 days'
                            WHERE s2.created_at < now() - interval '7 days'
                            GROUP BY s2.id
                        ) x
                        WHERE x.id = s.id AND s.poll_tier <> x.tier
                        """)
                .param("hot", HOT_PER_WEEK).param("warm", WARM_PER_WEEK)
                .update();
        log.info("retier done changedSources={}", changed);
    }
}
