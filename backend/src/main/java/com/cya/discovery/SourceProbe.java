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
     * @param jobCount   jobs the platform reports (all countries)
     * @param usJobCount US jobs, when the probe can tell (null = unknown)
     * @param partial    true if jobCount is a lower bound (first page only)
     */
    public record Result(Status status, Integer jobCount, Integer usJobCount, boolean partial, String error,
                         long requests) {
        static Result error(Status s, String error, long requests) {
            return new Result(s, null, null, false, error, requests);
        }
    }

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
        var limited = new RateLimitedHttp(http, rateLimiter);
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
                "{\"appliedFacets\":{},\"limit\":1,\"offset\":0,\"searchText\":\"\"}");
        Result bad = failure(res, h);
        if (bad != null) return bad;
        JsonNode root = json.readTree(res.body());
        int total = root.path("total").asInt(0);
        Integer us = null;
        for (JsonNode f : root.path("facets")) {
            if (!"locationCountry".equals(f.path("facetParameter").asText())) continue;
            us = 0;
            for (JsonNode v : f.path("values")) {
                if (v.path("descriptor").asText("").startsWith("United States")) us += v.path("count").asInt(0);
            }
        }
        // Workday caps a search at 2,000: the real count is at least that
        return counted(total, us, total >= 2000, h);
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
                for (RawJob raw : s.jobs()) {
                    try {
                        if (normalizer.normalize(raw).us()) us++;
                    } catch (RuntimeException ignored) {
                        // one malformed posting doesn't invalidate the source
                    }
                }
                yield counted(s.jobs().size(), us, !s.complete(), h);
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
