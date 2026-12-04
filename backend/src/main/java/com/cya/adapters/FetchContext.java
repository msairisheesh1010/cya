package com.cya.adapters;

import com.cya.registry.CompanySource;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Per-fetch environment handed to an adapter.
 *
 * @param http             rate-limited HTTP access; adapters must not create their own clients
 * @param conditional      send If-None-Match / If-Modified-Since from the source's stored validators
 * @param withDescriptions false for a light fetch (e.g. validating a discovered board): adapters may skip
 *                         description bodies when their API allows it
 * @param details          which per-job detail requests to make (platforms without descriptions in the list)
 * @param fullSync         read the complete list even if the adapter could stop early (newest-first sources)
 * @param scope            the source's learned IT job families, or null. On a regular poll it restricts the poll to
 *                         them (a scoped result is never complete: only full syncs close jobs). On a full sync,
 *                         which reads every family, it is only a hint of which families matter (see Workday).
 */
public record FetchContext(HttpFetcher http, boolean conditional, boolean withDescriptions, Details details,
                           boolean fullSync, Scope scope) {

    /** Facet values to restrict a poll to, e.g. {@code jobFamilyGroup in [id1, id2]}. */
    public record Scope(String facet, java.util.List<String> ids) {}

    public FetchContext {
        if (details == null) details = withDescriptions ? Details.ALL : Details.NONE;
    }

    public FetchContext(HttpFetcher http, boolean conditional, boolean withDescriptions, Details details,
                        boolean fullSync) {
        this(http, conditional, withDescriptions, details, fullSync, null);
    }

    public FetchContext(HttpFetcher http, boolean conditional, boolean withDescriptions) {
        this(http, conditional, withDescriptions, null, true);
    }

    public FetchContext(HttpFetcher http, boolean conditional) {
        this(http, conditional, true);
    }

    /** Conditional request headers for this source, empty when disabled or nothing stored yet. */
    public Map<String, String> conditionalHeaders(CompanySource source) {
        var headers = new LinkedHashMap<String, String>();
        if (conditional) {
            if (source.etag() != null) headers.put("If-None-Match", source.etag());
            if (source.lastModified() != null) headers.put("If-Modified-Since", source.lastModified());
        }
        return headers;
    }
}
