package com.cya.adapters.oracle;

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

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.cya.adapters.JsonNodes.isoInstant;
import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * Oracle Recruiting Cloud (Oracle HCM "Candidate Experience" sites on {@code *.fa.*.oraclecloud.com}).
 * Config: {@code {"host": "jpmc.fa.oraclecloud.com", "siteNumber": "CX_1001"}}.
 *
 * <ul>
 *   <li>List: {@code GET /hcmRestApi/resources/latest/recruitingCEJobRequisitions?finder=findReqs;...}, 200
 *       per page, restricted to the "United States" location facet when the site has one.</li>
 *   <li><b>Ordering:</b> {@code sortBy=POSTING_DATES_DESC} forces newest first (the response echoes
 *       {@code SortBy}; verified 2026-12-03). So a regular poll stops paging once a page holds only jobs we
 *       already have that were posted well before the last successful poll, and reports an incomplete list.
 *       A full sync (first poll, then every {@code cya.polling.details.full-sync-interval}) reads every page,
 *       which is what closed-job detection needs.</li>
 *   <li>Detail: {@code recruitingCEJobRequisitionDetails?finder=ById;Id="..."}: description, qualifications,
 *       exact posting time, schedule, workplace type.</li>
 * </ul>
 */
@Component
public class OracleAdapter implements JobSourceAdapter {

    static final int PAGE_SIZE = 200;
    static final int MAX_PAGES = 200;
    /** Jobs posted this long before the last successful poll can't be news; a page of only those ends paging. */
    static final Duration EARLY_STOP_MARGIN = Duration.ofDays(2);
    private static final String API = "/hcmRestApi/resources/latest/";
    /** Most requisitions one search returns: offset + limit may not pass 10,000 (verified on Kroger, 2026-12-03). */
    static final int CAP = 10_000;

    private final ObjectMapper json;

    public OracleAdapter(ObjectMapper json) {
        this.json = json;
    }

    @Override
    public SourceType type() {
        return SourceType.ORACLE;
    }

    @Override
    public String apiHost(JsonNode config) {
        return config == null ? null : text(config, "host");
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String host = requiredConfig(source.config(), "host");
        String site = requiredConfig(source.config(), "siteNumber");
        Instant stopBefore = source.lastSuccessAt() == null ? null : source.lastSuccessAt().minus(EARLY_STOP_MARGIN);
        return AdapterIo.guard(() -> {
            JsonNode first = page(ctx, host, site, null, "", 0);
            String us = usFacetId(first);
            if (us != null) first = page(ctx, host, site, us, "", 0);
            int total = first.path("TotalJobsCount").asInt(0);

            var listed = new LinkedHashMap<String, JsonNode>();
            boolean complete;
            List<String> slices = total > CAP && ctx.fullSync() ? dateSlices(first) : List.of();
            if (!slices.isEmpty()) {
                // A search returns at most 10,000 requisitions: read a full list > 10k as posting-date slices
                // ("less than 30 days" + "more than 30 days"), which partition it.
                complete = true;
                for (String slice : slices) {
                    String extra = ",selectedPostingDatesFacet=" + slice;
                    JsonNode sliceFirst = tryPage(ctx, host, site, us, extra, 0);
                    if (sliceFirst == null) {
                        complete = false;
                        break;
                    }
                    complete &= read(ctx, host, site, us, extra, sliceFirst, listed, null) == Read.COMPLETE;
                }
            } else {
                complete = read(ctx, host, site, us, "", first, listed, stopBefore) == Read.COMPLETE;
            }

            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(listed.size());
            for (JsonNode r : listed.values()) {
                String id = text(r, "Id");
                String signature = signature(r);
                String body = ctx.details().want(id, text(r, "Title"), signature)
                        ? gate.fetch(() -> ctx.http().get(detailUri(host, site, id), Map.of()))
                        : null;
                JsonNode detail = body == null ? null : json.readTree(body).path("items").path(0);
                jobs.add(toRaw(host, site, r, signature, detail == null || detail.isMissingNode() ? null : detail));
            }
            return new FetchResult.Success(jobs, complete, null, null, 200);
        });
    }

    enum Read { COMPLETE, EARLY_STOP, CAPPED, ABORTED }

    /**
     * Reads one search's pages into {@code listed}, newest first.
     * @param stopBefore regular polls: stop at a page of known jobs older than this (null = read everything)
     */
    private Read read(FetchContext ctx, String host, String site, String us, String extra, JsonNode first,
                      Map<String, JsonNode> listed, Instant stopBefore) throws InterruptedException {
        int total = first.path("TotalJobsCount").asInt(0);
        JsonNode page = first;
        for (int p = 0; p < MAX_PAGES; p++) {
            int before = listed.size();
            boolean anyUnknown = false;
            LocalDate oldest = null;
            for (JsonNode r : page.path("requisitionList")) {
                String id = text(r, "Id");
                if (id == null) continue;
                listed.putIfAbsent(id, r);
                if (!ctx.details().known(id)) anyUnknown = true;
                LocalDate d = date(text(r, "PostedDate"));
                if (d != null && (oldest == null || d.isBefore(oldest))) oldest = d;
            }
            int offset = (p + 1) * PAGE_SIZE;
            if (offset >= total || listed.size() == before) return total > CAP ? Read.CAPPED : Read.COMPLETE;
            if (offset >= CAP) return Read.CAPPED;
            if (!ctx.fullSync() && stopBefore != null && !anyUnknown && oldest != null
                    && oldest.atStartOfDay(ZoneOffset.UTC).toInstant().isBefore(stopBefore)) {
                return Read.EARLY_STOP; // everything older is already stored; skip the rest of the list
            }
            page = tryPage(ctx, host, site, us, extra, offset);
            if (page == null) return Read.ABORTED;
        }
        return Read.CAPPED;
    }

    /** A list page after the first one: a failure ends reading but keeps what was read (null). */
    private JsonNode tryPage(FetchContext ctx, String host, String site, String us, String extra, int offset)
            throws InterruptedException {
        try {
            return page(ctx, host, site, us, extra, offset);
        } catch (AdapterIo.Stop | IOException e) {
            return null;
        }
    }

    /** Posting-date facet values that partition the list: "less than 30 days" and "more than 30 days". */
    static List<String> dateSlices(JsonNode search) {
        var ids = new ArrayList<String>();
        for (JsonNode f : search.path("postingDatesFacet")) ids.add(f.path("Id").asText());
        return ids.contains("30") && ids.contains("31") ? List.of("30", "31") : List.of();
    }

    private JsonNode page(FetchContext ctx, String host, String site, String usFacet, String extra, int offset)
            throws IOException, InterruptedException {
        String finder = "findReqs;siteNumber=" + site + ",limit=" + PAGE_SIZE + ",offset=" + offset
                + ",sortBy=POSTING_DATES_DESC" + (usFacet == null ? "" : ",selectedLocationsFacet=" + usFacet) + extra;
        URI uri = URI.create("https://" + host + API + "recruitingCEJobRequisitions?onlyData=true"
                + "&expand=requisitionList.secondaryLocations&finder=" + finder);
        var res = AdapterIo.ok(ctx.http().get(uri, Map.of("Accept", "application/json")));
        return json.readTree(res.body()).path("items").path(0);
    }

    static URI detailUri(String host, String site, String id) {
        return URI.create("https://" + host + API + "recruitingCEJobRequisitionDetails?expand=all&onlyData=true"
                + "&finder=ById;Id=%22" + id + "%22,siteNumber=" + site);
    }

    /** Id of the "United States" country entry of the locations facet, or null. */
    static String usFacetId(JsonNode search) {
        for (JsonNode f : search.path("locationsFacet")) {
            if ("United States".equalsIgnoreCase(text(f, "Name"))) return text(f, "Id");
        }
        return null;
    }

    static String signature(JsonNode r) {
        var parts = new ArrayList<String>();
        parts.add(String.valueOf(text(r, "Title")));
        parts.add(String.valueOf(text(r, "PrimaryLocation")));
        for (JsonNode s : r.path("secondaryLocations")) parts.add(String.valueOf(text(s, "Name")));
        parts.add(String.valueOf(text(r, "WorkplaceTypeCode")));
        return String.join("\u0001", parts);
    }

    RawJob toRaw(String host, String site, JsonNode r, String signature, JsonNode detail) {
        String id = text(r, "Id");
        var extra = new HashMap<String, String>();
        extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
        String country = text(r, "PrimaryLocationCountry");
        var locations = new ArrayList<String>();
        String primary = text(r, "PrimaryLocation");
        if (primary != null) locations.add(primary);
        for (JsonNode s : r.path("secondaryLocations")) {
            String n = text(s, "Name");
            if (n != null && !locations.contains(n)) locations.add(n);
        }
        // The country code belongs to the primary location; with US secondary locations it would hide them.
        if (country != null && locations.size() <= 1) extra.put(RawJob.Extra.COUNTRY, country);
        String workplace = detail != null ? text(detail, "WorkplaceTypeCode") : text(r, "WorkplaceTypeCode");
        if (workplace != null) extra.put(RawJob.Extra.WORK_MODE, workMode(workplace));
        String url = "https://" + host + "/hcmUI/CandidateExperience/en/sites/" + site + "/job/" + id;
        Instant posted = date(text(r, "PostedDate")) == null ? null
                : date(text(r, "PostedDate")).atStartOfDay(ZoneOffset.UTC).toInstant();
        String title = text(r, "Title");
        String location = locations.isEmpty() ? null : String.join("; ", locations);
        if (detail == null) {
            extra.put(RawJob.Extra.DETAIL_PENDING, "true");
            return new RawJob(id, title, url, location, null, posted, null, extra);
        }
        String schedule = text(detail, "JobSchedule");
        if (schedule != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, schedule);
        String category = text(detail, "Category");
        if (category != null) extra.put(RawJob.Extra.DEPARTMENT, category);
        Instant exact = isoInstant(text(detail, "ExternalPostedStartDate"));
        return new RawJob(id, title, url, location, description(detail), exact != null ? exact : posted, null, extra);
    }

    static String description(JsonNode d) {
        var sb = new StringBuilder();
        for (String field : List.of("ExternalDescriptionStr", "ExternalResponsibilitiesStr",
                "ExternalQualificationsStr")) {
            String s = text(d, field);
            if (s != null && !s.isBlank()) sb.append(s).append('\n');
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    static String workMode(String code) {
        String c = code.toUpperCase(Locale.ROOT);
        if (c.contains("REMOTE")) return "REMOTE";
        if (c.contains("HYBRID")) return "HYBRID";
        if (c.contains("ON_SITE") || c.contains("ONSITE")) return "ONSITE";
        return "UNKNOWN";
    }

    private static LocalDate date(String s) {
        if (s == null || s.length() < 10) return null;
        try {
            return LocalDate.parse(s.substring(0, 10));
        } catch (RuntimeException e) {
            return null;
        }
    }
}
