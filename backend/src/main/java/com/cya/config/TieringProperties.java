package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code cya.polling.tiering.*}: how TierManager picks HOT / WARM / COLD.
 *
 * @param hotOpenUsJobs     open US jobs that make a board HOT (big boards change often)
 * @param warmOpenUsJobs    open US jobs that make a board at least WARM
 * @param hotNewPerWeek     new (non-baseline) jobs in the last 7 days that make a board HOT
 * @param warmNewPerWeek    new jobs per week that make a board at least WARM
 * @param frequencyMinAge   a source needs this much history before posting frequency counts
 */
@ConfigurationProperties(prefix = "cya.polling.tiering")
public record TieringProperties(int hotOpenUsJobs, int warmOpenUsJobs, int hotNewPerWeek, int warmNewPerWeek,
                                Duration frequencyMinAge) {
    public TieringProperties {
        if (hotOpenUsJobs <= 0) hotOpenUsJobs = 150;
        if (warmOpenUsJobs <= 0) warmOpenUsJobs = 10;
        if (hotNewPerWeek <= 0) hotNewPerWeek = 5;
        if (warmNewPerWeek <= 0) warmNewPerWeek = 1;
        if (frequencyMinAge == null) frequencyMinAge = Duration.ofDays(7);
    }
}
