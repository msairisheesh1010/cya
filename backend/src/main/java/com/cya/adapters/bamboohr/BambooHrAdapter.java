package com.cya.adapters.bamboohr;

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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * BambooHR career pages: {@code {subdomain}.bamboohr.com/careers/list} (JSON). Config: {@code {"subdomain": "acme"}}.
 *
 * <ul>
 *   <li>List: one response with every opening (complete, so ordering doesn't matter): title, department,
 *       employment status, city/state, remote flag. An unknown subdomain redirects to www.bamboohr.com:
 *       reported as a permanent failure.</li>
 *   <li>Detail: {@code /careers/{id}/detail}: description, country, date posted, compensation.</li>
 * </ul>
 */
@Component
public class BambooHrAdapter implements JobSourceAdapter {

    private final ObjectMapper json;

    public BambooHrAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.BAMBOOHR;
    }

    @Override
    public String apiHost(JsonNode config) {
        String sub = config == null ? null : text(config, "subdomain");
        return sub == null ? null : sub + ".bamboohr.com";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String sub = requiredConfig(source.config(), "subdomain");
        if (!sub.matches("[A-Za-z0-9-]+")) throw new IllegalArgumentException("bad subdomain " + sub);
        String base = "https://" + sub + ".bamboohr.com/careers";
        return AdapterIo.guard(() -> {
            var res = AdapterIo.ok(ctx.http().get(URI.create(base + "/list"), Map.of("Accept", "application/json")));
            if (res.uri() != null && !res.uri().getHost().equalsIgnoreCase(sub + ".bamboohr.com")) {
                return new FetchResult.Failure("no BambooHR site '" + sub + "'", false, 404, null);
            }
            JsonNode root = json.readTree(res.body());
            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>();
            for (JsonNode j : root.path("result")) {
                String id = text(j, "id");
                if (id == null) continue;
                String signature = signature(j);
                String body = ctx.details().want(id, text(j, "jobOpeningName"), signature)
                        ? gate.fetch(() -> ctx.http().get(URI.create(base + "/" + id + "/detail"),
                                Map.of("Accept", "application/json")))
                        : null;
                JsonNode detail = body == null ? null : json.readTree(body).path("result").path("jobOpening");
                jobs.add(toRaw(base, j, signature, detail == null || detail.isMissingNode() ? null : detail));
            }
            return new FetchResult.Success(jobs, true, null, null, 200);
        });
    }

    static String signature(JsonNode j) {
        return String.join("\u0001", String.valueOf(text(j, "jobOpeningName")), String.valueOf(text(j, "location", "city")),
                String.valueOf(text(j, "location", "state")), String.valueOf(text(j, "atsLocation", "country")),
                String.valueOf(text(j, "isRemote")), String.valueOf(text(j, "locationType")));
    }

    static RawJob toRaw(String base, JsonNode j, String signature, JsonNode detail) {
        String id = text(j, "id");
        var extra = new HashMap<String, String>();
        extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
        String city = first(text(j, "atsLocation", "city"), text(j, "location", "city"));
        String state = first(text(j, "atsLocation", "state"), text(j, "location", "state"));
        String country = text(j, "atsLocation", "country");
        if (detail != null) country = first(country, text(detail, "location", "addressCountry"));
        if (country != null) extra.put(RawJob.Extra.COUNTRY, country);
        if (state != null) extra.put(RawJob.Extra.REGION, state);
        if (city != null) extra.put(RawJob.Extra.CITY, city);
        // locationType: "0" on-site, "1" remote, "2" hybrid
        String type = text(j, "locationType");
        if (j.path("isRemote").asBoolean(false) || "1".equals(type)) extra.put(RawJob.Extra.WORK_MODE, "REMOTE");
        else if ("2".equals(type)) extra.put(RawJob.Extra.WORK_MODE, "HYBRID");
        String status = text(j, "employmentStatusLabel");
        if (status != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, status);
        String dept = text(j, "departmentLabel");
        if (dept != null) extra.put(RawJob.Extra.DEPARTMENT, dept);
        var parts = new ArrayList<String>();
        for (String s : new String[]{city, state, country}) if (s != null && !s.isBlank()) parts.add(s);
        String location = parts.isEmpty() ? null : String.join(", ", parts);
        if ("REMOTE".equals(extra.get(RawJob.Extra.WORK_MODE))) location = location == null ? "Remote" : "Remote; " + location;
        String url = base + "/" + id;
        if (detail == null) {
            extra.put(RawJob.Extra.DETAIL_PENDING, "true");
            return new RawJob(id, text(j, "jobOpeningName"), url, location, null, null, null, extra);
        }
        String compensation = text(detail, "compensation");
        if (compensation != null && !compensation.isBlank()) extra.put(RawJob.Extra.SALARY_TEXT, compensation);
        String posted = text(detail, "datePosted");
        return new RawJob(id, text(j, "jobOpeningName"), url, location, text(detail, "description"),
                posted == null || posted.length() < 10 ? null
                        : LocalDate.parse(posted.substring(0, 10)).atStartOfDay(ZoneOffset.UTC).toInstant(),
                compensation, extra);
    }

    private static String first(String a, String b) {
        return a != null && !a.isBlank() ? a : (b != null && !b.isBlank() ? b : null);
    }
}
