package com.cya.adapters.ashby;

import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.HttpResponses;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.registry.CompanySource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

import static com.cya.adapters.JsonNodes.isoInstant;
import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * Ashby public Job Board API:
 * {@code GET api.ashbyhq.com/posting-api/job-board/{boardName}?includeCompensation=true}.
 * Whole board in one response; supports ETag/304. Config: {@code {"boardName": "ramp"}}.
 */
@Component
public class AshbyAdapter implements JobSourceAdapter {

    static final String BASE = "https://api.ashbyhq.com/posting-api/job-board/";

    private final ObjectMapper json;

    public AshbyAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.ASHBY;
    }

    @Override
    public String apiHost() {
        return "api.ashbyhq.com";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String board = requiredConfig(source.config(), "boardName");
        URI uri = URI.create(BASE + URLEncoder.encode(board, StandardCharsets.UTF_8) + "?includeCompensation=true");
        try {
            var res = ctx.http().get(uri, ctx.conditionalHeaders(source));
            var early = HttpResponses.nonSuccess(res);
            return early.orElseGet(() -> HttpResponses.success(parse(res.body()), res));
        } catch (IOException e) {
            return FetchResult.Failure.of(e.getClass().getSimpleName() + ": " + e.getMessage(), true);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return FetchResult.Failure.of("interrupted", true);
        }
    }

    List<RawJob> parse(String body) {
        try {
            JsonNode root = json.readTree(body);
            var out = new ArrayList<RawJob>();
            for (JsonNode j : root.path("jobs")) {
                if (j.has("isListed") && !j.get("isListed").asBoolean(true)) continue; // unlisted = hidden posting

                var extra = new HashMap<String, String>();
                JsonNode address = j.path("address").path("postalAddress");
                putIfPresent(extra, RawJob.Extra.COUNTRY, text(address, "addressCountry"));
                putIfPresent(extra, RawJob.Extra.REGION, text(address, "addressRegion"));
                putIfPresent(extra, RawJob.Extra.CITY, text(address, "addressLocality"));
                putIfPresent(extra, RawJob.Extra.DEPARTMENT, text(j, "department"));
                putIfPresent(extra, RawJob.Extra.EMPLOYMENT_TYPE, text(j, "employmentType"));
                putIfPresent(extra, RawJob.Extra.WORK_MODE, workMode(text(j, "workplaceType"), j.path("isRemote").asBoolean(false)));
                addSalary(j.path("compensation"), extra);

                // Primary location first, then secondary ones; the parser keeps the job if any is in the US.
                var locations = new LinkedHashSet<String>();
                String primary = text(j, "location");
                if (primary != null) locations.add(primary);
                for (JsonNode s : j.path("secondaryLocations")) {
                    String loc = text(s, "location");
                    if (loc != null) locations.add(loc);
                }

                String url = text(j, "jobUrl");
                out.add(new RawJob(
                        text(j, "id"),
                        text(j, "title"),
                        url != null ? url : text(j, "applyUrl"),
                        locations.isEmpty() ? null : String.join("; ", locations),
                        text(j, "descriptionHtml"),
                        isoInstant(text(j, "publishedAt")),
                        text(j, "compensation", "compensationTierSummary"),
                        extra));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Unparseable Ashby response", e);
        }
    }

    /** Uses the first Salary component; Ashby intervals look like "1 YEAR", "1 HOUR". */
    private static void addSalary(JsonNode compensation, HashMap<String, String> extra) {
        for (JsonNode c : compensation.path("summaryComponents")) {
            if (!"Salary".equalsIgnoreCase(text(c, "compensationType"))) continue;
            putIfPresent(extra, RawJob.Extra.SALARY_MIN, text(c, "minValue"));
            putIfPresent(extra, RawJob.Extra.SALARY_MAX, text(c, "maxValue"));
            putIfPresent(extra, RawJob.Extra.SALARY_CURRENCY, text(c, "currencyCode"));
            String interval = text(c, "interval");
            if (interval != null) {
                String i = interval.toUpperCase(Locale.ROOT);
                if (i.contains("YEAR")) extra.put(RawJob.Extra.SALARY_INTERVAL, "YEAR");
                else if (i.contains("MONTH")) extra.put(RawJob.Extra.SALARY_INTERVAL, "MONTH");
                else if (i.contains("HOUR")) extra.put(RawJob.Extra.SALARY_INTERVAL, "HOUR");
            }
            return;
        }
    }

    private static String workMode(String workplaceType, boolean isRemote) {
        if (workplaceType != null) {
            switch (workplaceType.toLowerCase(Locale.ROOT)) {
                case "remote": return "REMOTE";
                case "hybrid": return "HYBRID";
                case "onsite", "on-site": return "ONSITE";
                default: break;
            }
        }
        return isRemote ? "REMOTE" : null;
    }

    private static void putIfPresent(HashMap<String, String> map, String key, String value) {
        if (value != null) map.put(key, value);
    }
}
