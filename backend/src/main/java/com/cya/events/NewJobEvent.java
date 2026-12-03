package com.cya.events;

import com.cya.search.JobSummary;

/**
 * A new (non-baseline), open IT job was detected and indexed. Published in-process through Spring's
 * ApplicationEventPublisher; listeners: the SSE stream, and (Phase 3) the alert matcher.
 */
public record NewJobEvent(JobSummary job) {}
