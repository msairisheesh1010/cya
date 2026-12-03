package com.cya.pipeline;

import java.math.BigDecimal;
import java.time.Instant;

/** A job in canonical form, ready to store. Classification fields (category, level, tags) arrive in Phase 2. */
public record NormalizedJob(
        String externalId,
        String title,
        String url,
        String urlHash,
        String descriptionText,
        String locationRaw,
        String city,
        String state,
        String country,
        boolean us,
        LocationConfidence locationConfidence,
        WorkMode workMode,
        BigDecimal salaryMin,
        BigDecimal salaryMax,
        String salaryCurrency,
        Instant postedAt,
        String contentHash) {

    public enum WorkMode { REMOTE, HYBRID, ONSITE, UNKNOWN }
}
