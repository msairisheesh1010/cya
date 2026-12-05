package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code cya.polling.details.*}: per-job detail requests and full syncs for enterprise platforms.
 *
 * @param backlogPerPoll   detail requests one poll may spend on the baseline backlog (new postings are never
 *                         limited); spreads a large employer's first sync over several polls
 * @param fullSyncInterval how often a source whose adapter stops paging early reads its whole list anyway,
 *                         so closed jobs are detected
 */
@ConfigurationProperties(prefix = "cya.polling.details")
public record DetailProperties(int backlogPerPoll, Duration fullSyncInterval, Duration fullSyncIntervalCold) {
    public DetailProperties {
        if (backlogPerPoll <= 0) backlogPerPoll = 200;
        if (fullSyncInterval == null) fullSyncInterval = Duration.ofHours(24);
        if (fullSyncIntervalCold == null) fullSyncIntervalCold = Duration.ofDays(7);
    }

    /**
     * How often a source of this tier reads its complete list: daily for HOT/WARM, weekly for COLD (thousands of
     * discovered COLD tenants would otherwise spend most of a platform's budget on full syncs). Closed jobs are
     * only detected by full syncs, so a COLD source's closures show up within ~3 weeks.
     */
    public Duration fullSyncInterval(com.cya.registry.PollTier tier) {
        return tier == com.cya.registry.PollTier.COLD ? fullSyncIntervalCold : fullSyncInterval;
    }
}
