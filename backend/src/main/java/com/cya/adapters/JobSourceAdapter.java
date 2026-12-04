package com.cya.adapters;

import com.cya.registry.CompanySource;

/**
 * Fetches the current job list of one source. Implementations must be fast and side-effect free:
 * no DB writes, no retries/sleeps (the poller owns backoff), all HTTP through {@link FetchContext#http()}
 * so requests are rate-limited per host. Register an implementation as a Spring bean and it is picked
 * up automatically; polling and pipeline code never change for a new adapter.
 */
public interface JobSourceAdapter {

    SourceType type();

    FetchResult fetch(CompanySource source, FetchContext ctx);

    /** Host the adapter calls, for load reporting (requests/sec per host); null if it varies per source. */
    default String apiHost() {
        return null;
    }

    /**
     * Host one source calls. Per-tenant platforms (Workday, Oracle, iCIMS, ...) override this to read the
     * tenant host from the source config; the rest share {@link #apiHost()}.
     */
    default String apiHost(com.fasterxml.jackson.databind.JsonNode config) {
        return apiHost();
    }
}
