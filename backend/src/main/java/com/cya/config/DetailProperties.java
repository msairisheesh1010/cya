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
public record DetailProperties(int backlogPerPoll, Duration fullSyncInterval) {
    public DetailProperties {
        if (backlogPerPoll <= 0) backlogPerPoll = 200;
        if (fullSyncInterval == null) fullSyncInterval = Duration.ofHours(24);
    }
}
