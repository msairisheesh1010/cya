package com.cya.alerts;

import com.cya.search.JobSummary;

/**
 * A new job that matched a saved search.
 *
 * @param searchParams the saved search as a URL query string (q and filters), to open it in the app
 */
public record AlertMatch(long userId, long searchId, String searchName, String searchParams, JobSummary job) {}
