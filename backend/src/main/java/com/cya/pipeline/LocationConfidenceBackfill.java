package com.cya.pipeline;

import com.cya.adapters.SourceType;

/**
 * Infers {@link LocationConfidence} for a job stored before the column existed. Stored rows keep only
 * {@code location_raw}; the hints the live parser also used (Greenhouse offices, Lever/Ashby country
 * fields) were never stored. Every stored job passed the US filter, so if its text alone is not US,
 * a hint must have made it US — and which hint follows from the source type:
 * <ul>
 *   <li>Greenhouse has no country field, only offices -> US_FROM_OFFICE</li>
 *   <li>Lever/Ashby have a structured country/address -> US_EXPLICIT</li>
 * </ul>
 * One case can be wrong: a Lever/Ashby job whose text is a bare "Remote" but whose country field says US
 * gets REMOTE_UNSPECIFIED here, while the live parser says US_EXPLICIT. JobStore rewrites a confidence
 * that differs from a fresh parse, so such rows are corrected on the source's next full (non-304) fetch.
 */
public final class LocationConfidenceBackfill {

    private final LocationParser parser = new LocationParser();

    public LocationConfidence infer(String locationRaw, SourceType sourceType) {
        var parsed = parser.parse(locationRaw);
        if (parsed.us()) return parsed.confidence();
        return sourceType == SourceType.GREENHOUSE ? LocationConfidence.US_FROM_OFFICE : LocationConfidence.US_EXPLICIT;
    }
}
