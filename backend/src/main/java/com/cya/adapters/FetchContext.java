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
 */
public record FetchContext(HttpFetcher http, boolean conditional, boolean withDescriptions) {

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
