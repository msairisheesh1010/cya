package com.cya.search;

import java.util.List;
import java.util.Map;

/**
 * The Meilisearch {@code jobs} index: name and settings (CLAUDE.md §10). Only IT jobs are indexed.
 * Closed jobs stay (closed = true, filtered out by default) until 30 days after closing.
 */
public final class JobIndex {

    public static final String NAME = "jobs";
    public static final String TMP = "jobs_tmp";
    public static final String PRIMARY_KEY = "id";
    /** Search documents use this value for jobs without a detected level ("Not specified" in the UI). */
    public static final String LEVEL_NOT_SPECIFIED = "NOT_SPECIFIED";
    public static final int DESCRIPTION_CHARS = 2000;
    public static final int CLOSED_RETENTION_DAYS = 30;

    /** Facets with too many values to list in full: the UI searches them (facet search). */
    public static final List<String> SEARCHABLE_FACETS = List.of("company", "state");

    /** Facets the API returns counts for. */
    public static final List<String> FACETS = List.of("category", "subcategory", "level", "workMode", "state",
            "company", "employmentType", "sponsorship", "locationConfidence", "techTags");

    private JobIndex() {}

    public static Map<String, Object> settings() {
        return Map.of(
                "searchableAttributes", List.of("title", "company", "techTags", "category", "subcategory", "city",
                        "state", "description"),
                // id: alert matching runs each saved search restricted to the newly found jobs (id IN [...])
                "filterableAttributes", List.of("id", "category", "subcategory", "level", "workMode", "state", "company",
                        "firstSeenAt", "freshAt", "salaryMin", "salaryMaxAnnual", "closed", "closedAt", "userStatus",
                        "employmentType", "sponsorship", "locationConfidence", "techTags", "isBaseline"),
                "sortableAttributes", List.of("freshAt", "firstSeenAt", "postedAt", "salaryMax", "salaryMaxAnnual"),
                // Recency first is applied by the default sort; these keep relevance sane for text queries.
                "rankingRules", List.of("words", "typo", "proximity", "attribute", "sort", "exactness"),
                // "Go" must not match "Git", "C" must not match "C#": no typos on tags.
                "typoTolerance", Map.of("disableOnAttributes", List.of("techTags")),
                "faceting", Map.of("maxValuesPerFacet", 200),
                "pagination", Map.of("maxTotalHits", 200_000),   // exact totals; the API still pages only the first 10,000
                "displayedAttributes", List.of("*"));
    }
}
