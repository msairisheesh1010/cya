package com.cya.adapters.workable;

import com.cya.adapters.AdapterIo;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * Workable: the public jobs widget API {@code apply.workable.com/api/v1/widget/accounts/{account}?details=true},
 * which returns every published job with its description in one response (complete list, so ordering doesn't
 * matter and no detail requests are needed). Config: {@code {"account": "huggingface"}}.
 */
@Component
public class WorkableAdapter implements JobSourceAdapter {

    static final String BASE = "https://apply.workable.com/api/v1/widget/accounts/";

    private final ObjectMapper json;

    public WorkableAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.WORKABLE;
    }

    @Override
    public String apiHost() {
        return "apply.workable.com";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String account = URLEncoder.encode(requiredConfig(source.config(), "account"), StandardCharsets.UTF_8);
        URI uri = URI.create(BASE + account + (ctx.withDescriptions() ? "?details=true" : ""));
        return AdapterIo.guard(() -> {
            var res = AdapterIo.ok(ctx.http().get(uri, ctx.conditionalHeaders(source)));
            return HttpResponses.success(parse(res.body()), res);
        });
    }

    List<RawJob> parse(String body) throws IOException {
        JsonNode root = json.readTree(body);
        String company = text(root, "name");
        var out = new ArrayList<RawJob>();
        for (JsonNode j : root.path("jobs")) {
            var extra = new HashMap<String, String>();
            var locations = new ArrayList<String>();
            String firstCountry = null, firstRegion = null, firstCity = null;
            for (JsonNode l : j.path("locations")) {
                if (l.path("hidden").asBoolean(false)) continue;
                var parts = new ArrayList<String>();
                for (String f : new String[]{"city", "region", "country"}) {
                    String v = text(l, f);
                    if (v != null && !v.isBlank()) parts.add(v);
                }
                if (!parts.isEmpty()) locations.add(String.join(", ", parts));
                if (firstCountry == null) {
                    firstCountry = text(l, "countryCode");
                    firstRegion = text(l, "region");
                    firstCity = text(l, "city");
                }
            }
            if (locations.isEmpty()) { // older accounts: flat fields only
                var parts = new ArrayList<String>();
                for (String f : new String[]{"city", "state", "country"}) {
                    String v = text(j, f);
                    if (v != null && !v.isBlank()) parts.add(v);
                }
                if (!parts.isEmpty()) locations.add(String.join(", ", parts));
                firstCountry = text(j, "country");
                firstRegion = text(j, "state");
                firstCity = text(j, "city");
            }
            if (locations.size() <= 1) {
                if (firstCountry != null) extra.put(RawJob.Extra.COUNTRY, firstCountry);
                if (firstRegion != null) extra.put(RawJob.Extra.REGION, firstRegion);
                if (firstCity != null) extra.put(RawJob.Extra.CITY, firstCity);
            }
            boolean remote = j.path("telecommuting").asBoolean(false);
            if (remote) extra.put(RawJob.Extra.WORK_MODE, "REMOTE");
            String type = text(j, "employment_type");
            if (type != null && !type.isBlank()) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, type);
            String dept = text(j, "department");
            if (dept != null && !dept.isBlank()) extra.put(RawJob.Extra.DEPARTMENT, dept);
            if (company != null) extra.put(RawJob.Extra.COMPANY_NAME, company);
            String location = locations.isEmpty() ? null : String.join("; ", locations);
            if (remote && location != null) location = "Remote; " + location;
            String published = text(j, "published_on");
            out.add(new RawJob(text(j, "shortcode"), text(j, "title"), text(j, "url"), location,
                    text(j, "description"),
                    published == null ? null : LocalDate.parse(published).atStartOfDay(ZoneOffset.UTC).toInstant(),
                    null, extra));
        }
        return out;
    }
}
