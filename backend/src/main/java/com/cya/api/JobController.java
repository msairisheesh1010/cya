package com.cya.api;

import com.cya.search.JobIndex;
import com.cya.search.SearchService;
import com.cya.search.SearchSync;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Locale;
import java.util.Set;

@RestController
@RequestMapping("/api/jobs")
public class JobController {

    /** Body of PUT /api/jobs/{id}/status; status null (or "NONE") clears it. */
    public record StatusRequest(String status) {}

    private static final Set<String> STATUSES = Set.of("SAVED", "APPLIED", "HIDDEN");

    private final SearchService search;
    private final JobRepository jobs;
    private final SearchSync sync;

    public JobController(SearchService search, JobRepository jobs, SearchSync sync) {
        this.search = search;
        this.jobs = jobs;
        this.sync = sync;
    }

    /**
     * Search IT jobs. Parameters: q, category, subcategory, level (NOT_SPECIFIED = no level detected), workMode,
     * state, company, employmentType, sponsorship, locationConfidence, tags, since (1h|24h|7d; by freshAt),
     * fresh (true = only jobs detected after baseline), salaryMin
     * (yearly), status (SAVED|APPLIED|HIDDEN; hidden jobs are left out otherwise), page, size, sort
     * (newest|posted|salary|relevance).
     */
    @GetMapping
    public SearchService.Result search(@RequestParam MultiValueMap<String, String> params) {
        return search.search(JobQueryParser.parse(params));
    }

    /**
     * Facet values matching {@code facetQuery} (company, state), counted under the same parameters as the search.
     */
    @GetMapping("/facets/{facet}")
    public List<SearchService.FacetValue> facetSearch(@PathVariable String facet,
                                                      @RequestParam(required = false) String facetQuery,
                                                      @RequestParam MultiValueMap<String, String> params) {
        if (!JobIndex.SEARCHABLE_FACETS.contains(facet)) {
            throw ApiException.badRequest("Facet search is available for: " + String.join(", ", JobIndex.SEARCHABLE_FACETS));
        }
        return search.facetSearch(facet, facetQuery, JobQueryParser.parse(params));
    }

    @GetMapping("/{id}")
    public JobRepository.JobDetail detail(@PathVariable long id) {
        return jobs.find(id).orElseThrow(() -> ApiException.notFound("Job " + id + " not found"));
    }

    @PutMapping("/{id}/status")
    public JobRepository.StatusChange setStatus(@PathVariable long id, @RequestBody StatusRequest body) {
        String status = body == null || body.status() == null ? null : body.status().toUpperCase(Locale.ROOT);
        if ("NONE".equals(status)) status = null;
        if (status != null && !STATUSES.contains(status)) {
            throw ApiException.badRequest("status must be SAVED, APPLIED, HIDDEN or null");
        }
        var change = jobs.setStatus(id, status).orElseThrow(() -> ApiException.notFound("Job " + id + " not found"));
        // Apply to the index now so the next search already reflects it; if Meilisearch is down the row stays
        // dirty and the periodic flush applies it later.
        sync.flushQuietly();
        return change;
    }
}
