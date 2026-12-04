package com.cya.polling;

import com.cya.pipeline.DetailPlanner;
import com.cya.pipeline.JobPipeline;
import com.cya.registry.CompanySource;

/** What one poll of one source did; printed by the CLI and logged by the scheduler. */
public record PollOutcome(CompanySource source, Kind kind, Integer httpStatus, long durationMs,
                          JobPipeline.Result pipeline, String error, DetailPlanner.Counts details) {

    public enum Kind { SUCCESS, NOT_MODIFIED, FAILURE }

    public PollOutcome(CompanySource source, Kind kind, Integer httpStatus, long durationMs,
                       JobPipeline.Result pipeline, String error) {
        this(source, kind, httpStatus, durationMs, pipeline, error, null);
    }

    /** The same outcome with what the detail planner asked for (null for adapters that never ask). */
    public PollOutcome withDetails(DetailPlanner.Counts counts) {
        return new PollOutcome(source, kind, httpStatus, durationMs, pipeline, error, counts);
    }

    public int newJobs() {
        return pipeline == null ? 0 : pipeline.newJobs();
    }
}
