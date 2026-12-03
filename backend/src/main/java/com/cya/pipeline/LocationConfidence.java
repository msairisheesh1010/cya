package com.cya.pipeline;

/** Why a job was judged to be in the US. Stored in jobs.location_confidence (CLAUDE.md §8 US filter). */
public enum LocationConfidence {
    /**
     * The location names a US city, state or the country ("San Francisco, CA", "Remote - US"), or the
     * source's structured address/country field says US (Lever {@code country}, Ashby {@code postalAddress}).
     */
    US_EXPLICIT,
    /** The location text was unusable (e.g. "N/A") and Greenhouse office data says US. */
    US_FROM_OFFICE,
    /** Only a bare or open-region remote: "Remote", "Remote, Global", "Remote, AMER". Assumed US-eligible. */
    REMOTE_UNSPECIFIED
}
