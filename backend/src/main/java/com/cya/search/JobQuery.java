package com.cya.search;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * A validated search request.
 *
 * @param facetFilters facet name -> accepted values (OR within a facet, AND across facets)
 * @param since        only jobs first seen within this window (baseline jobs excluded); null = any time
 * @param salaryMin    yearly pay floor, compared with the top of the posted range (hourly x 2080)
 * @param status       SAVED / APPLIED / HIDDEN, or null for every job except hidden ones
 * @param page         1-based
 */
public record JobQuery(String q, Map<String, List<String>> facetFilters, Duration since, Integer salaryMin,
                       String status, int page, int size, Sort sort) {

    public enum Sort {
        NEWEST("firstSeenAt:desc"), POSTED("postedAt:desc"), SALARY("salaryMaxAnnual:desc"), RELEVANCE(null);

        final String meili;

        Sort(String meili) {
            this.meili = meili;
        }
    }
}
