package com.cya.discovery;

import com.cya.adapters.AdapterRegistry;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpFetcher;
import com.cya.adapters.HttpResponses;
import com.cya.adapters.RawJob;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.pipeline.Normalizer;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.RateLimitedHttp;
import com.cya.registry.CompanySource;
import com.cya.registry.PollTier;
import com.cya.registry.SourceStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks that a detected source is live and has jobs, cheaply: paged platforms (Workday, Oracle, iCIMS) get one
 * small list request; platforms whose list is one response anyway (Greenhouse, Lever, Ashby, SmartRecruiters,
 * Jobvite, Workable, BambooHR, SuccessFactors sitemap) run the real adapter without details. Everything goes
 * through the per-host and per-platform rate limits.
 */
@Component
public class SourceProbe {

    public enum Status { VALID, EMPTY, NOT_FOUND, ERROR }

    /**
     * @param jobCount    jobs the platform reports (all countries)
     * @param usJobCount  US jobs, when the probe can tell (null = unknown)
     * @param partial     true if jobCount is a lower bound (first page only)
     * @param usEstimated true if usJobCount is extrapolated from a sample page (no country facet)
     * @param companyName the company name the platform gives with its jobs (SmartRecruiters, Workable), or null
     * @param samplePaths up to 3 jobs' paths (Workday: their details name the hiring organization), or empty
     */
    public record Result(Status status, Integer jobCount, Integer usJobCount, boolean partial, String error,
                         long requests, boolean usEstimated, String companyName, List<String> samplePaths) {

        public Result(Status status, Integer jobCount, Integer usJobCount, boolean partial, String error, long requests) {
            this(status, jobCount, usJobCount, partial, error, requests, false, null, List.of());
        }

        static Result error(Status s, String error, long requests) {
            return new Result(s, null, null, false, error, requests);
        }

        Result with(String companyName, List<String> samplePaths) {
            return new Result(status, jobCount, usJobCount, partial, error, requests, usEstimated, companyName,
                    samplePaths == null ? List.of() : samplePaths);
        }
    }

    /** Jobs read to estimate the US share of a Workday tenant without a country facet. */
    static final int US_SAMPLE = 20;

    private static final Pattern ICIMS_JOB = Pattern.compile("/jobs/(\\d+)/");

    private final AdapterRegistry adapters;
    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final Normalizer normalizer;
    private final ObjectMapper json;
    private final Robots robots;

    public SourceProbe(AdapterRegistry adapters, HttpFetcher http, HostRateLimiter rateLimiter, Normalizer normalizer,
                       ObjectMapper json, Robots robots) {
        this.adapters = adapters;
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.normalizer = normalizer;
        this.json = json;
        this.robots = robots;
    }

    public Result probe(SourceType type, Map<String, String> config) {
        return probe(type, config, null);
    }

    /** @param pacer shared by concurrent probes so their combined rate stays under its share (null = host bucket only) */
    public Result probe(SourceType type, Map<String, String> config, com.cya.polling.HostPacer pacer) {
        var limited = new RateLimitedHttp(http, rateLimiter, pacer);
        try {
            return switch (type) {
                case WORKDAY -> workday(limited, config);
                case ORACLE -> oracle(limited, config);
                case ICIMS -> icims(limited, config);
                default -> viaAdapter(limited, type, config);
            };
        } catch (Exception e) {
            return Result.error(Status.ERROR, e.getClass().getSimpleName() + ": " + e.getMessage(), limited.requests());
        }
    }

    private Result workday(RateLimitedHttp h, Map<String, String> c) throws Exception {
        URI uri = URI.create("https://" + c.get("host") + "/wday/cxs/" + c.get("tenant") + "/" + c.get("site") + "/jobs");
        var res = h.post(uri, Map.of("Accept", "application/json"),
                "{\"appliedFacets\":{},\"limit\":3,\"offset\":0,\"searchText\":\"\"}");
        Result bad = failure(res, h);
        if (bad != null) return bad;
        JsonNode root = json.readTree(res.body());
        int total = root.path("total").asInt(0);
        // three jobs (same single request): the company name is the part of their hiring organizations they share
        List<String> sample = new java.util.ArrayList<>();
        for (JsonNode j : root.path("jobPostings")) {
            String path = j.path("externalPath").asText(null);
            if (path != null && sample.size() < 3) sample.add(path);
        }
        Integer us = usFromCountryFacet(root.path("facets"));
        boolean estimated = false;
        if (us == null && total > 0) {
            // No country facet (CVS, Capital One): extrapolate from the locations of the first jobs.
            var page = h.post(uri, Map.of("Accept", "application/json"),
                    "{\"appliedFacets\":{},\"limit\":" + US_SAMPLE + ",\"offset\":0,\"searchText\":\"\"}");
            if (failure(page, h) == null) {
                int seen = 0, inUs = 0;
                for (JsonNode j : json.readTree(page.body()).path("jobPostings")) {
                    String loc = j.path("locationsText").asText("");
                    String path = j.path("externalPath").asText("");
                    // "2 Locations" says nothing; the path starts with the primary location ("/job/Austin-TX/...")
                    if (loc.matches("\\d+ Locations?")) loc = path.replaceAll("^/job/([^/]+)/.*$", "$1").replace('-', ' ');
                    seen++;
                    if (isUs(loc)) inUs++;
                }
                if (seen > 0) {
                    us = (int) Math.round((double) total * inUs / seen);
                    if (inUs > 0 && us == 0) us = 1;
                    estimated = true;
                }
            }
        }
        // Workday caps a search at 2,000: the real count is at least that
        Result r = counted(total, us, total >= 2000, h);
        return new Result(r.status(), r.jobCount(), r.usJobCount(), r.partial(), null, h.requests(), estimated, null, sample);
    }

    /** US jobs from a Workday country facet, wherever it sits (Location_Country, locationCountry, in a group). */
    static Integer usFromCountryFacet(JsonNode facets) {
        Integer us = null;
        for (JsonNode f : facets) {
            String param = f.path("facetParameter").asText("").toLowerCase(java.util.Locale.ROOT);
            for (JsonNode v : f.path("values")) {
                if (v.has("values")) {
                    Integer nested = usFromCountryFacet(json(v));
                    if (nested != null) us = (us == null ? 0 : us) + nested;
                } else if (param.contains("country")) {
                    if (us == null) us = 0;
                    if (v.path("descriptor").asText("").startsWith("United States")) us += v.path("count").asInt(0);
                }
            }
        }
        return us;
    }

    private static JsonNode json(JsonNode single) {
        return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode().add(single);
    }

    private boolean isUs(String location) {
        try {
            return normalizer.normalize(new RawJob("x", "x", "https://x", location, null, null, null, Map.of())).us();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private Result oracle(RateLimitedHttp h, Map<String, String> c) throws Exception {
        URI uri = URI.create("https://" + c.get("host") + "/hcmRestApi/resources/latest/recruitingCEJobRequisitions"
                + "?onlyData=true&finder=findReqs;siteNumber=" + c.get("siteNumber") + ",limit=1");
        var res = h.get(uri, Map.of("Accept", "application/json"));
        Result bad = failure(res, h);
        if (bad != null) return bad;
        JsonNode search = json.readTree(res.body()).path("items").path(0);
        if (search.isMissingNode()) return Result.error(Status.NOT_FOUND, "no requisition search for this site", h.requests());
        Integer us = null;
        for (JsonNode l : search.path("locationsFacet")) {
            if ("United States".equalsIgnoreCase(l.path("Name").asText())) us = l.path("TotalCount").asInt(0);
        }
        return counted(search.path("TotalJobsCount").asInt(0), us, false, h);
    }

    private Result icims(RateLimitedHttp h, Map<String, String> c) throws Exception {
        URI uri = URI.create("https://" + c.get("host") + "/jobs/search?ss=1&in_iframe=1&pr=0");
        if (!robots.allowed(h, uri)) return Result.error(Status.ERROR, "robots.txt disallows " + uri.getPath(), h.requests());
        var res = h.get(uri, Map.of());
        Result bad = failure(res, h);
        if (bad != null) return bad;
        Set<String> ids = new HashSet<>();
        Matcher m = ICIMS_JOB.matcher(res.body());
        while (m.find()) ids.add(m.group(1));
        return counted(ids.size(), null, true, h);
    }

    private Result viaAdapter(RateLimitedHttp h, SourceType type, Map<String, String> c) throws Exception {
        var adapter = adapters.find(type).orElseThrow(() -> new IllegalArgumentException("no adapter for " + type));
        var source = new CompanySource(0, 0, "probe", "probe", type, json.valueToTree(c), PollTier.COLD, null, null,
                null, null, null, null, 0, SourceStatus.ACTIVE);
        FetchResult r = adapter.fetch(source, new FetchContext(h, false, false, Details.NONE, true));
        return switch (r) {
            case FetchResult.Success s -> {
                int us = 0;
                String company = null;
                for (RawJob raw : s.jobs()) {
                    if (company == null) company = raw.extra(RawJob.Extra.COMPANY_NAME);
                    try {
                        if (normalizer.normalize(raw).us()) us++;
                    } catch (RuntimeException ignored) {
                        // one malformed posting doesn't invalidate the source
                    }
                }
                yield counted(s.jobs().size(), us, !s.complete(), h).with(company, List.of());
            }
            case FetchResult.Failure f -> Result.error(f.retryable() ? Status.ERROR : Status.NOT_FOUND, f.reason(), h.requests());
            case FetchResult.NotModified nm -> Result.error(Status.ERROR, "unexpected 304", h.requests());
        };
    }

    private static Result failure(HttpFetcher.HttpResult res, RateLimitedHttp h) {
        var early = HttpResponses.nonSuccess(res);
        if (early.isEmpty()) return null;
        if (!(early.get() instanceof FetchResult.Failure f)) return Result.error(Status.ERROR, "unexpected 304", h.requests());
        return Result.error(f.retryable() ? Status.ERROR : Status.NOT_FOUND, f.reason(), h.requests());
    }

    private static Result counted(int total, Integer us, boolean partial, RateLimitedHttp h) {
        return new Result(total > 0 ? Status.VALID : Status.EMPTY, total, us, partial, null, h.requests());
    }
}
