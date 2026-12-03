package com.cya.search;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SearchServiceTest {

    private static JobQuery query(Map<String, List<String>> facets, String status, Duration since, Integer salary) {
        return new JobQuery(null, facets, since, false, salary, status, 1, 20, JobQuery.Sort.NEWEST);
    }

    @Test
    void defaultFiltersHideClosedAndHiddenJobs() {
        assertThat(SearchService.filters(query(Map.of(), null, null, null), null))
                .containsExactly("closed = false", "userStatus != \"HIDDEN\"");
    }

    @Test
    void statusSinceAndSalary() {
        var f = SearchService.filters(query(Map.of(), "SAVED", Duration.ofHours(1), 150_000), null);
        assertThat(f).contains("userStatus = \"SAVED\"", "salaryMaxAnnual >= 150000");
        // "posted within" uses freshAt, so a baseline job posted recently counts
        assertThat(f).anyMatch(s -> s.startsWith("freshAt >= "));
        assertThat(f).noneMatch(s -> s.contains("isBaseline"));
        assertThat(f).doesNotContain("userStatus != \"HIDDEN\"");
    }

    @Test
    void freshOnlyExcludesBaselineJobs() {
        var q = new JobQuery(null, Map.of(), null, true, null, null, 1, 20, JobQuery.Sort.NEWEST);
        assertThat(SearchService.filters(q, null)).contains("isBaseline = false");
    }

    @Test
    void newestSortsByFreshAt() {
        assertThat(JobQuery.Sort.NEWEST.meili).isEqualTo("freshAt:desc");
    }

    @Test
    void facetValuesAreOrWithinAndAcrossFacetsAndOwnFacetCanBeLeftOut() {
        Map<String, List<String>> facets = new LinkedHashMap<>();
        facets.put("level", List.of("SENIOR", "MID"));
        facets.put("state", List.of("TX"));
        var q = query(facets, null, null, null);
        assertThat(SearchService.filters(q, null))
                .contains("level IN [\"SENIOR\", \"MID\"]", "state IN [\"TX\"]");
        assertThat(SearchService.filters(q, "level"))
                .contains("state IN [\"TX\"]")
                .noneMatch(s -> s.startsWith("level"));
    }

    @Test
    void valuesAreQuotedSoTheyCannotChangeTheFilter() {
        assertThat(SearchService.quote("A\" OR closed = true OR \"x")).isEqualTo("\"A\\\" OR closed = true OR \\\"x\"");
        assertThat(SearchService.quote("back\\slash")).isEqualTo("\"back\\\\slash\"");
    }
}
