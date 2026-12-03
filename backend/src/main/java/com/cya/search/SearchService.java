package com.cya.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Job search on Meilisearch with disjunctive facet counts: the count next to each facet value is what you
 * would get by adding that value to your current selection. For a facet with selected values, the counts come
 * from the same search without that facet's own filter (otherwise every unselected value would show 0).
 * All queries go in one multi-search request.
 */
@Service
public class SearchService {

    /** Document fields returned in hits (no description: cards don't show it). */
    private static final List<String> RETRIEVE = List.of("id", "title", "company", "companyId", "companyDomain",
            "url", "locationRaw", "city", "state", "country", "workMode", "locationConfidence", "category",
            "subcategory", "level", "employmentType", "sponsorship", "techTags", "salaryMin", "salaryMax",
            "salaryCurrency", "salaryPeriod", "salaryMinAnnual", "salaryMaxAnnual", "postedAt", "firstSeenAt",
            "baseline", "closed", "closedAt", "userStatus");

    public record Result(List<JobSummary> hits, int page, int size, long totalHits, int totalPages,
                         Map<String, Map<String, Long>> facets, long processingTimeMs) {}

    private final MeiliHttp meili;
    private final ObjectMapper json;

    public SearchService(MeiliHttp meili, ObjectMapper json) {
        this.meili = meili;
        this.json = json;
    }

    public Result search(JobQuery q) {
        List<Map<String, Object>> queries = new ArrayList<>();
        List<String> otherFacets = JobIndex.FACETS.stream().filter(f -> !q.facetFilters().containsKey(f)).toList();

        Map<String, Object> main = base(q, filters(q, null));
        main.put("facets", otherFacets);
        main.put("page", q.page());
        main.put("hitsPerPage", q.size());
        main.put("attributesToRetrieve", RETRIEVE);
        if (q.sort().meili != null) main.put("sort", List.of(q.sort().meili));
        queries.add(main);

        List<String> selected = new ArrayList<>(q.facetFilters().keySet());
        for (String facet : selected) {
            Map<String, Object> fq = base(q, filters(q, facet));
            fq.put("facets", List.of(facet));
            fq.put("limit", 0);
            queries.add(fq);
        }

        JsonNode res = meili.post("/multi-search", Map.of("queries", queries)).path("results");
        JsonNode first = res.get(0);

        Map<String, Map<String, Long>> facets = new LinkedHashMap<>();
        Map<String, JsonNode> distributions = new HashMap<>();
        first.path("facetDistribution").properties().forEach(e -> distributions.put(e.getKey(), e.getValue()));
        for (int i = 0; i < selected.size(); i++) {
            distributions.put(selected.get(i), res.get(i + 1).path("facetDistribution").path(selected.get(i)));
        }
        for (String f : JobIndex.FACETS) facets.put(f, sorted(distributions.get(f)));

        List<JobSummary> hits = new ArrayList<>();
        for (JsonNode h : first.path("hits")) hits.add(JobSummary.from(json.convertValue(h, JobDocument.class)));
        return new Result(hits, q.page(), q.size(), first.path("totalHits").asLong(),
                first.path("totalPages").asInt(), facets, first.path("processingTimeMs").asLong());
    }

    private static Map<String, Object> base(JobQuery q, List<String> filters) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("indexUid", JobIndex.NAME);
        m.put("q", q.q() == null ? "" : q.q());
        m.put("filter", String.join(" AND ", filters));
        return m;
    }

    /** @param exceptFacet leave this facet's own filter out (for its disjunctive counts) */
    static List<String> filters(JobQuery q, String exceptFacet) {
        List<String> f = new ArrayList<>();
        f.add("closed = false");
        if (q.status() == null) f.add("userStatus != \"HIDDEN\"");
        else f.add("userStatus = " + quote(q.status()));
        if (q.since() != null) {
            f.add("baseline = false");
            f.add("firstSeenAt >= " + Instant.now().minus(q.since()).getEpochSecond());
        }
        if (q.salaryMin() != null) f.add("salaryMaxAnnual >= " + q.salaryMin());
        q.facetFilters().forEach((facet, values) -> {
            if (facet.equals(exceptFacet) || values.isEmpty()) return;
            f.add(facet + " IN [" + values.stream().map(SearchService::quote).collect(Collectors.joining(", ")) + "]");
        });
        return f;
    }

    /** Meilisearch filter string literal. */
    static String quote(String v) {
        return "\"" + v.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static Map<String, Long> sorted(JsonNode dist) {
        Map<String, Long> out = new LinkedHashMap<>();
        if (dist == null || dist.isMissingNode()) return out;
        List<Map.Entry<String, Long>> entries = new ArrayList<>();
        dist.properties().forEach(e -> entries.add(Map.entry(e.getKey(), e.getValue().asLong())));
        entries.sort((a, b) -> b.getValue().compareTo(a.getValue()));
        entries.forEach(e -> out.put(e.getKey(), e.getValue()));
        return out;
    }
}
