package com.cya.adapters.smartrecruiters;

import com.cya.adapters.AdapterIo;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.registry.CompanySource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.cya.adapters.JsonNodes.isoInstant;
import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * SmartRecruiters Posting API (public): {@code api.smartrecruiters.com/v1/companies/{id}/postings}.
 * Config: {@code {"companyId": "Equinox"}}.
 *
 * <ul>
 *   <li>List: 100 per page, {@code country=us} so only US postings come back.</li>
 *   <li><b>Ordering:</b> responses come newest {@code releasedDate} first, but the API documents no sort
 *       parameter, so the order can't be forced: every poll reads all pages (complete list).</li>
 *   <li>Detail: {@code /postings/{postingId}}: the job ad sections (description, qualifications...).</li>
 * </ul>
 */
@Component
public class SmartRecruitersAdapter implements JobSourceAdapter {

    static final String API = "https://api.smartrecruiters.com/v1/companies/";
    static final int PAGE_SIZE = 100;
    static final int MAX_PAGES = 200;

    private final ObjectMapper json;

    public SmartRecruitersAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.SMARTRECRUITERS;
    }

    @Override
    public String apiHost() {
        return "api.smartrecruiters.com";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String company = URLEncoder.encode(requiredConfig(source.config(), "companyId"), StandardCharsets.UTF_8);
        return AdapterIo.guard(() -> {
            var listed = new LinkedHashMap<String, JsonNode>();
            for (int p = 0, total = Integer.MAX_VALUE; p < MAX_PAGES && p * PAGE_SIZE < total; p++) {
                URI uri = URI.create(API + company + "/postings?limit=" + PAGE_SIZE + "&offset=" + p * PAGE_SIZE
                        + "&country=us");
                JsonNode page = json.readTree(AdapterIo.ok(ctx.http().get(uri, Map.of())).body());
                total = page.path("totalFound").asInt(0);
                int before = listed.size();
                for (JsonNode j : page.path("content")) {
                    String id = text(j, "id");
                    if (id != null) listed.putIfAbsent(id, j);
                }
                if (listed.size() == before) break;
            }
            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(listed.size());
            for (JsonNode j : listed.values()) {
                String id = text(j, "id");
                String signature = signature(j);
                String body = ctx.details().want(id, text(j, "name"), signature)
                        ? gate.fetch(() -> ctx.http().get(URI.create(API + company + "/postings/" + id), Map.of()))
                        : null;
                jobs.add(toRaw(j, signature, body == null ? null : json.readTree(body)));
            }
            return new FetchResult.Success(jobs, true, null, null, 200);
        });
    }

    static String signature(JsonNode j) {
        return String.join("\u0001", String.valueOf(text(j, "name")), String.valueOf(text(j, "location", "fullLocation")),
                String.valueOf(text(j, "location", "remote")), String.valueOf(text(j, "location", "hybrid")),
                String.valueOf(text(j, "typeOfEmployment", "label")));
    }

    static RawJob toRaw(JsonNode j, String signature, JsonNode detail) {
        var extra = new HashMap<String, String>();
        extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
        JsonNode loc = j.path("location");
        putIf(extra, RawJob.Extra.COUNTRY, text(loc, "country"));
        putIf(extra, RawJob.Extra.REGION, text(loc, "region"));
        putIf(extra, RawJob.Extra.CITY, text(loc, "city"));
        if (loc.path("remote").asBoolean(false)) extra.put(RawJob.Extra.WORK_MODE, "REMOTE");
        else if (loc.path("hybrid").asBoolean(false)) extra.put(RawJob.Extra.WORK_MODE, "HYBRID");
        putIf(extra, RawJob.Extra.EMPLOYMENT_TYPE, text(j, "typeOfEmployment", "label"));
        putIf(extra, RawJob.Extra.DEPARTMENT, text(j, "department", "label"));
        putIf(extra, RawJob.Extra.COMPANY_NAME, text(j, "company", "name"));
        String company = text(j, "company", "identifier");
        String url = "https://jobs.smartrecruiters.com/" + company + "/" + text(j, "id");
        String location = text(loc, "fullLocation");
        if (loc.path("remote").asBoolean(false) && location != null) location = "Remote; " + location;
        String description = null;
        if (detail == null) {
            extra.put(RawJob.Extra.DETAIL_PENDING, "true");
        } else {
            String postingUrl = text(detail, "postingUrl");
            if (postingUrl != null) url = postingUrl;
            var sb = new StringBuilder();
            for (String s : List.of("jobDescription", "qualifications", "additionalInformation", "companyDescription")) {
                String t = text(detail, "jobAd", "sections", s, "text");
                if (t != null && !t.isBlank()) sb.append(t).append('\n');
            }
            description = sb.isEmpty() ? null : sb.toString();
        }
        return new RawJob(text(j, "id"), text(j, "name"), url, location, description,
                isoInstant(text(j, "releasedDate")), null, extra);
    }

    private static void putIf(Map<String, String> m, String k, String v) {
        if (v != null && !v.isBlank()) m.put(k, v);
    }
}
