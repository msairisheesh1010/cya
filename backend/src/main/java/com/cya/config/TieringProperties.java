package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * {@code cya.polling.tiering.*}: how TierManager picks HOT / WARM / COLD.
 *
 * @param hotOpenItJobs     open US IT jobs that make a board HOT (big boards change often)
 * @param warmOpenItJobs    open US IT jobs that make a board at least WARM
 * @param hotNewPerWeek     new (non-baseline) IT jobs in the last 7 days that make a board HOT
 * @param warmNewPerWeek    new IT jobs per week that make a board at least WARM
 * @param frequencyMinAge   a source needs this much history before posting frequency counts
 */
@ConfigurationProperties(prefix = "cya.polling.tiering")
public record TieringProperties(int hotOpenItJobs, int warmOpenItJobs, int hotNewPerWeek, int warmNewPerWeek,
                                Duration frequencyMinAge) {
    public TieringProperties {
        if (hotOpenItJobs <= 0) hotOpenItJobs = 30;
        if (warmOpenItJobs <= 0) warmOpenItJobs = 3;
        if (hotNewPerWeek <= 0) hotNewPerWeek = 5;
        if (warmNewPerWeek <= 0) warmNewPerWeek = 1;
        if (frequencyMinAge == null) frequencyMinAge = Duration.ofDays(7);
    }
}
