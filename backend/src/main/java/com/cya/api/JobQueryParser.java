package com.cya.api;

import com.cya.pipeline.LocationConfidence;
import com.cya.pipeline.NormalizedJob.WorkMode;
import com.cya.pipeline.classify.Classification;
import com.cya.search.JobIndex;
import com.cya.search.JobQuery;
import org.springframework.util.MultiValueMap;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Query parameters -> JobQuery. Multi-valued filters accept repeated parameters or commas
 * ({@code level=SENIOR&level=STAFF_PLUS} or {@code level=SENIOR,STAFF_PLUS}).
 * Enum-valued filters are checked, so a typo gives a 400 instead of silently empty results.
 */
public final class JobQueryParser {

    static final int MAX_SIZE = 100;
    static final int MAX_RESULTS = 10_000;   // Meilisearch pagination.maxTotalHits

    /** API parameter -> index facet. */
    private static final Map<String, String> FACET_PARAMS = new LinkedHashMap<>();

    static {
        for (String f : JobIndex.FACETS) FACET_PARAMS.put(f, f);
        FACET_PARAMS.put("tags", "techTags");
        FACET_PARAMS.remove("techTags");
    }

    private static final Map<String, Set<String>> ALLOWED = Map.of(
            "level", names(Stream.concat(Arrays.stream(Classification.Level.values()).map(Enum::name),
                    Stream.of(JobIndex.LEVEL_NOT_SPECIFIED))),
            "workMode", names(Arrays.stream(WorkMode.values()).map(Enum::name)),
            "employmentType", names(Arrays.stream(Classification.EmploymentType.values()).map(Enum::name)),
            "sponsorship", names(Arrays.stream(Classification.Sponsorship.values()).map(Enum::name)),
            "locationConfidence", names(Arrays.stream(LocationConfidence.values()).map(Enum::name)));

    private static final Map<String, Duration> SINCE = Map.of(
            "1h", Duration.ofHours(1), "24h", Duration.ofHours(24), "7d", Duration.ofDays(7));

    private JobQueryParser() {}

    public static JobQuery parse(MultiValueMap<String, String> p) {
        Map<String, List<String>> facets = new LinkedHashMap<>();
        FACET_PARAMS.forEach((param, facet) -> {
            List<String> values = values(p, param);
            if (values.isEmpty()) return;
            Set<String> allowed = ALLOWED.get(facet);
            if (allowed != null) {
                values = values.stream().map(v -> v.toUpperCase(Locale.ROOT)).toList();
                for (String v : values) {
                    if (!allowed.contains(v)) throw ApiException.badRequest("Unknown " + param + " '" + v
                            + "'. Allowed: " + String.join(", ", allowed));
                }
            }
            facets.put(facet, values);
        });

        Duration since = null;
        String s = p.getFirst("since");
        if (s != null && !s.isBlank()) {
            since = SINCE.get(s);
            if (since == null) throw ApiException.badRequest("since must be 1h, 24h or 7d");
        }

        boolean freshOnly = "true".equalsIgnoreCase(p.getFirst("fresh"));
        Integer salaryMin = intParam(p, "salaryMin", 0, 10_000_000, null);

        String status = p.getFirst("status");
        if (status != null && !status.isBlank()) {
            status = status.toUpperCase(Locale.ROOT);
            if (!Set.of("SAVED", "APPLIED", "HIDDEN").contains(status)) {
                throw ApiException.badRequest("status must be SAVED, APPLIED or HIDDEN");
            }
        } else status = null;

        int size = intParam(p, "size", 1, MAX_SIZE, 20);
        int page = intParam(p, "page", 1, MAX_RESULTS, 1);
        if ((long) page * size > MAX_RESULTS) {
            throw ApiException.badRequest("Only the first " + MAX_RESULTS + " results can be paged through; "
                    + "narrow the search");
        }

        String q = p.getFirst("q");
        q = q == null || q.isBlank() ? null : q.trim();
        JobQuery.Sort sort;
        String sortParam = p.getFirst("sort");
        if (sortParam == null || sortParam.isBlank()) {
            // Recency is the default (CLAUDE.md §10). With a text query too: the user sees new matches first.
            sort = JobQuery.Sort.NEWEST;
        } else {
            try {
                sort = JobQuery.Sort.valueOf(sortParam.toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException e) {
                throw ApiException.badRequest("sort must be newest, posted, salary or relevance");
            }
        }
        return new JobQuery(q, facets, since, freshOnly, salaryMin, status, page, size, sort);
    }

    /**
     * Parameters a saved search ignores when matching alerts: they shape a results page (sort, paging), are relative
     * to "now" (since), or can't apply to a job that was just found (fresh: it is; status: it has none yet).
     */
    public static final Set<String> NOT_FOR_ALERTS = Set.of("since", "fresh", "sort", "page", "size", "status");

    /**
     * A saved search as the query its alerts match with: its text query and filters, parsed like GET /api/jobs
     * (unknown values are a 400), minus {@link #NOT_FOR_ALERTS}.
     *
     * @param filters the saved filters: API parameter -> a string (commas allowed), an array, a number or a boolean
     */
    public static JobQuery forAlerts(String query, com.fasterxml.jackson.databind.JsonNode filters) {
        var p = savedParams(query, filters);
        NOT_FOR_ALERTS.forEach(p::remove);
        JobQuery q = parse(p);
        return new JobQuery(q.q(), q.facetFilters(), null, false, q.salaryMin(), null, 1, MAX_SIZE, JobQuery.Sort.NEWEST);
    }

    /** The saved search as a URL query string (q first, then its filters): opens it in the app. */
    public static String toQueryString(String query, com.fasterxml.jackson.databind.JsonNode filters) {
        var p = savedParams(query, filters);
        var b = org.springframework.web.util.UriComponentsBuilder.newInstance();
        p.forEach((k, vs) -> b.queryParam(k, String.join(",", vs)));
        String s = b.encode().build().getQuery();
        return s == null ? "" : s;
    }

    private static org.springframework.util.LinkedMultiValueMap<String, String> savedParams(
            String query, com.fasterxml.jackson.databind.JsonNode filters) {
        var p = new org.springframework.util.LinkedMultiValueMap<String, String>();
        if (query != null && !query.isBlank()) p.add("q", query.trim());
        if (filters != null && filters.isObject()) {
            filters.properties().forEach(e -> {
                if (e.getKey().equals("q") && p.containsKey("q")) return;
                var v = e.getValue();
                if (v.isArray()) v.forEach(x -> { if (!x.isNull()) p.add(e.getKey(), x.asText()); });
                else if (!v.isNull() && !v.asText().isBlank()) p.add(e.getKey(), v.asText());
            });
        }
        return p;
    }

    private static List<String> values(MultiValueMap<String, String> p, String name) {
        List<String> raw = p.get(name);
        if (raw == null) return List.of();
        List<String> out = new ArrayList<>();
        for (String r : raw) {
            for (String v : r.split(",")) {
                String t = v.trim();
                if (!t.isEmpty() && !out.contains(t)) out.add(t);
            }
        }
        return out;
    }

    private static Integer intParam(MultiValueMap<String, String> p, String name, int min, int max, Integer dflt) {
        String v = p.getFirst(name);
        if (v == null || v.isBlank()) return dflt;
        try {
            int n = Integer.parseInt(v.trim());
            if (n < min || n > max) throw ApiException.badRequest(name + " must be between " + min + " and " + max);
            return n;
        } catch (NumberFormatException e) {
            throw ApiException.badRequest(name + " must be a whole number");
        }
    }

    private static Set<String> names(Stream<String> s) {
        return s.collect(Collectors.toCollection(java.util.TreeSet::new));
    }
}
