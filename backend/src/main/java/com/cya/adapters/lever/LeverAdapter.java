package com.cya.adapters.lever;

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
import java.util.List;
import java.util.Locale;

import static com.cya.adapters.JsonNodes.epochMillis;
import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;
import static com.cya.adapters.JsonNodes.texts;

/**
 * Lever Postings API: {@code GET api.lever.co/v0/postings/{site}?mode=json} returns every published posting
 * as a JSON array; supports ETag/304. Config: {@code {"site": "palantir"}}.
 */
@Component
public class LeverAdapter implements JobSourceAdapter {

    static final String BASE = "https://api.lever.co/v0/postings/";

    private final ObjectMapper json;

    public LeverAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.LEVER;
    }

    @Override
    public String apiHost() {
        return "api.lever.co";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String site = requiredConfig(source.config(), "site");
        URI uri = URI.create(BASE + URLEncoder.encode(site, StandardCharsets.UTF_8) + "?mode=json");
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
            if (!root.isArray()) throw new IllegalStateException("Lever response is not an array");
            var out = new ArrayList<RawJob>();
            for (JsonNode j : root) {
                var extra = new HashMap<String, String>();
                putIfPresent(extra, RawJob.Extra.COUNTRY, text(j, "country"));
                putIfPresent(extra, RawJob.Extra.DEPARTMENT, text(j, "categories", "team"));
                putIfPresent(extra, RawJob.Extra.EMPLOYMENT_TYPE, text(j, "categories", "commitment"));
                putIfPresent(extra, RawJob.Extra.WORK_MODE, workMode(text(j, "workplaceType")));
                JsonNode salary = j.get("salaryRange");
                if (salary != null && salary.isObject()) {
                    putIfPresent(extra, RawJob.Extra.SALARY_MIN, text(salary, "min"));
                    putIfPresent(extra, RawJob.Extra.SALARY_MAX, text(salary, "max"));
                    putIfPresent(extra, RawJob.Extra.SALARY_CURRENCY, text(salary, "currency"));
                    putIfPresent(extra, RawJob.Extra.SALARY_INTERVAL, interval(text(salary, "interval")));
                }

                var all = texts(j.path("categories").get("allLocations"), null);
                String location = all.isEmpty() ? text(j, "categories", "location") : String.join("; ", all);

                out.add(new RawJob(
                        text(j, "id"),
                        text(j, "text"),
                        text(j, "hostedUrl"),
                        location,
                        descriptionHtml(j),
                        epochMillis(j, "createdAt"),
                        null,
                        extra));
            }
            return out;
        } catch (IOException e) {
            throw new IllegalStateException("Unparseable Lever response", e);
        }
    }

    /** Lever splits the posting into an opening, bullet lists and a closing section. */
    private static String descriptionHtml(JsonNode j) {
        var sb = new StringBuilder();
        String description = text(j, "description");
        if (description != null) sb.append(description);
        for (JsonNode list : j.path("lists")) {
            String heading = text(list, "text");
            String content = text(list, "content");
            if (heading != null) sb.append("<h3>").append(heading).append("</h3>");
            if (content != null) sb.append("<ul>").append(content).append("</ul>");
        }
        String additional = text(j, "additional");
        if (additional != null) sb.append(additional);
        return sb.isEmpty() ? null : sb.toString();
    }

    private static String workMode(String workplaceType) {
        if (workplaceType == null) return null;
        return switch (workplaceType.toLowerCase(Locale.ROOT)) {
            case "remote" -> "REMOTE";
            case "hybrid" -> "HYBRID";
            case "onsite", "on-site" -> "ONSITE";
            default -> null; // "unspecified"
        };
    }

    private static String interval(String leverInterval) {
        if (leverInterval == null) return null;
        String i = leverInterval.toLowerCase(Locale.ROOT);
        if (i.contains("year") || i.contains("annual")) return "YEAR";
        if (i.contains("month")) return "MONTH";
        if (i.contains("hour")) return "HOUR";
        return null;
    }

    private static void putIfPresent(HashMap<String, String> map, String key, String value) {
        if (value != null) map.put(key, value);
    }
}
