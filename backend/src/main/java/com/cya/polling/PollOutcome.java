package com.cya.polling;

import com.cya.pipeline.JobPipeline;
import com.cya.registry.CompanySource;

/** What one poll of one source did; printed by the CLI and logged by the scheduler. */
public record PollOutcome(CompanySource source, Kind kind, Integer httpStatus, long durationMs,
                          JobPipeline.Result pipeline, String error) {

    public enum Kind { SUCCESS, NOT_MODIFIED, FAILURE }

    public int newJobs() {
        return pipeline == null ? 0 : pipeline.newJobs();
    }
}
