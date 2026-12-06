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
            "freshAt", "isBaseline", "closed", "closedAt", "userStatus");

    public record Result(List<JobSummary> hits, int page, int size, long totalHits, int totalPages,
                         Map<String, Map<String, Long>> facets, long processingTimeMs) {}

    public record FacetValue(String value, long count) {}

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

    /**
     * Which of these jobs each query matches, in one multi-search: query i, restricted to {@code id IN ids}, the same
     * text matching and filters as {@link #search}. Alert matching uses it, so an alert means "this job would be in
     * your saved search's results".
     *
     * @return per query (same order), the matching ids
     */
    public List<java.util.Set<Long>> matchingIds(List<JobQuery> queries, java.util.Collection<Long> ids) {
        if (queries.isEmpty() || ids.isEmpty()) return queries.stream().map(q -> java.util.Set.<Long>of()).toList();
        String idFilter = "id IN [" + ids.stream().map(String::valueOf).collect(Collectors.joining(", ")) + "]";
        List<Map<String, Object>> body = new ArrayList<>();
        for (JobQuery q : queries) {
            List<String> f = new ArrayList<>(filters(q, null));
            f.add(idFilter);
            Map<String, Object> m = base(q, f);
            m.put("limit", ids.size());
            m.put("attributesToRetrieve", List.of("id"));
            body.add(m);
        }
        JsonNode res = meili.post("/multi-search", Map.of("queries", body)).path("results");
        List<java.util.Set<Long>> out = new ArrayList<>();
        for (int i = 0; i < queries.size(); i++) {
            var set = new java.util.LinkedHashSet<Long>();
            for (JsonNode h : res.get(i).path("hits")) set.add(h.path("id").asLong());
            out.add(set);
        }
        return out;
    }

    /**
     * Values of one facet that contain {@code facetQuery}, with counts under the current search and filters
     * (other than this facet's own, like the disjunctive counts). For facets with thousands of values.
     */
    public List<FacetValue> facetSearch(String facet, String facetQuery, JobQuery q) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("facetName", facet);
        body.put("facetQuery", facetQuery == null ? "" : facetQuery);
        body.put("q", q.q() == null ? "" : q.q());
        body.put("filter", String.join(" AND ", filters(q, facet)));
        JsonNode res = meili.post("/indexes/" + JobIndex.NAME + "/facet-search", body);
        List<FacetValue> out = new ArrayList<>();
        for (JsonNode h : res.path("facetHits")) out.add(new FacetValue(h.path("value").asText(), h.path("count").asLong()));
        out.sort((a, b) -> Long.compare(b.count(), a.count()));
        return out;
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
        if (q.since() != null) f.add("freshAt >= " + Instant.now().minus(q.since()).getEpochSecond());
        if (q.freshOnly()) f.add("isBaseline = false");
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
