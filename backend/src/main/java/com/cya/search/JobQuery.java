package com.cya.search;

import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * A validated search request.
 *
 * @param facetFilters facet name -> accepted values (OR within a facet, AND across facets)
 * @param since        only jobs whose freshAt is within this window (posted, or detected after baseline);
 *                     null = any time
 * @param freshOnly    only jobs detected after their source's baseline sync
 * @param salaryMin    yearly pay floor, compared with the top of the posted range (hourly x 2080)
 * @param status       SAVED / APPLIED / HIDDEN, or null for every job except hidden ones
 * @param page         1-based
 */
public record JobQuery(String q, Map<String, List<String>> facetFilters, Duration since, boolean freshOnly,
                       Integer salaryMin, String status, int page, int size, Sort sort) {

    public enum Sort {
        NEWEST("freshAt:desc"), POSTED("postedAt:desc"), SALARY("salaryMaxAnnual:desc"), RELEVANCE(null);

        final String meili;

        Sort(String meili) {
            this.meili = meili;
        }
    }
}
