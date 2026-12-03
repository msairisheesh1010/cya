package com.cya.pipeline;

import com.cya.pipeline.classify.Classification;

import java.time.Instant;
import java.util.Map;

/**
 * A job in canonical form, ready to store.
 *
 * @param locationRemote the location parser saw "Remote" (an input to work-mode detection)
 * @param sourceHints    structured fields the ATS gave (RawJob.Extra keys: work mode, salary, employment
 *                       type, country...). Stored with the job so classification can be re-run from the DB.
 * @param classification set by the pipeline after normalizing; null until then
 */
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
        boolean locationRemote,
        Map<String, String> sourceHints,
        Instant postedAt,
        String contentHash,
        Classification classification) {

    public enum WorkMode { REMOTE, HYBRID, ONSITE, UNKNOWN }

    public NormalizedJob {
        sourceHints = sourceHints == null ? Map.of() : Map.copyOf(sourceHints);
    }

    public NormalizedJob withClassification(Classification c) {
        return new NormalizedJob(externalId, title, url, urlHash, descriptionText, locationRaw, city, state, country, us,
                locationConfidence, locationRemote, sourceHints, postedAt, contentHash, c);
    }

    /** UNKNOWN until classified. */
    public WorkMode workMode() {
        return classification == null ? WorkMode.UNKNOWN : classification.workMode();
    }
}
