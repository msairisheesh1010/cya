package com.cya.adapters.workday;

import com.cya.adapters.AdapterIo;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.cya.polling.ItFamilies;
import com.cya.registry.CompanySource;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * Workday career sites (the "cxs" JSON API behind {@code {tenant}.wdN.myworkdayjobs.com/{site}}).
 * Config: {@code {"host": "capitalone.wd12.myworkdayjobs.com", "tenant": "capitalone", "site": "Capital_One"}}.
 *
 * <ul>
 *   <li>List: {@code POST /wday/cxs/{tenant}/{site}/jobs}, 20 postings per page (larger pages are rejected
 *       with 400). If the tenant has a country facet, only United States postings are requested.</li>
 *   <li><b>Ordering:</b> the default order is newest first (verified 2026-12-03: page 1 "Posted Today", deep
 *       pages "Posted 30+ Days Ago"), but there is no sort parameter: unknown fields such as {@code sortBy} are
 *       accepted and ignored. Newest-first can't be forced, so every poll reads all pages and the result is
 *       complete. List pages are cheap; details are what the planner limits.</li>
 *   <li><b>2,000 cap:</b> one search returns at most 2,000 postings: {@code total} is capped at 2,000 and pages
 *       past offset 2,000 repeat the last page (verified 2026-12-03 on target.wd5). A search at the cap is split
 *       by a facet (job family, then state/region, then location) into slices under the cap, recursively; the
 *       slices are merged by id. If a slice can't be brought under the cap the result is marked incomplete, so
 *       the pipeline never closes jobs it simply could not see.</li>
 *   <li>Detail: {@code GET /wday/cxs/{tenant}/{site}{externalPath}}: description, all locations, country,
 *       start date, time type. Only requested when {@link com.cya.adapters.Details#want} says so.</li>
 * </ul>
 */
@Component
public class WorkdayAdapter implements JobSourceAdapter {

    private static final Logger log = LoggerFactory.getLogger(WorkdayAdapter.class);

    static final int PAGE_SIZE = 20;

    /** Tenants with more (US) jobs than this are read one job family at a time on full syncs. Tests lower it. */
    int familyReadMin = 200;
    /** Safety stop: 1,000 pages = 20,000 postings, more than any tenant we know. */
    static final int MAX_PAGES = 1_000;
    /** Most postings one Workday search returns. */
    static final int CAP = 2_000;
    /** Facets to split a capped search by, most useful first (matched case-insensitively as substrings). */
    private static final List<String> SPLIT_PREFERENCE = List.of("jobfamily", "state", "region", "location",
            "timetype", "workersubtype");
    private static final Pattern N_LOCATIONS = Pattern.compile("^\\d+ Locations?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DAYS_AGO = Pattern.compile("Posted (\\d+) Days? Ago", Pattern.CASE_INSENSITIVE);
    private static final Pattern CITY_STATE = Pattern.compile("^(.+)-([A-Z]{2})$");

    private final ObjectMapper json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public WorkdayAdapter(ObjectMapper json) {
        this(json, Clock.systemUTC());
    }

    WorkdayAdapter(ObjectMapper json, Clock clock) {
        this.json = json;
        this.clock = clock;
    }

    @Override
    public SourceType type() {
        return SourceType.WORKDAY;
    }

    @Override
    public String apiHost(JsonNode config) {
        return config == null ? null : text(config, "host");
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String host = requiredConfig(source.config(), "host");
        String tenant = requiredConfig(source.config(), "tenant");
        String site = requiredConfig(source.config(), "site");
        String base = "https://" + host + "/wday/cxs/" + tenant + "/" + site;
        return AdapterIo.guard(() -> {
            URI listUri = URI.create(base + "/jobs");
            // The first page must work: if it fails, the whole poll fails.
            JsonNode first = page(ctx, listUri, null, 0);
            ObjectNode usFacet = usCountryFacet(first.path("facets"));
            ObjectNode baseFacets = usFacet == null ? json.createObjectNode() : usFacet;
            if (usFacet != null) first = page(ctx, listUri, baseFacets, 0);

            var reader = new Reader(ctx, listUri, host, site);
            boolean complete;
            var scope = ctx.scope();
            if (!ctx.fullSync() && scope != null && !scope.ids().isEmpty()) {
                // HOT/WARM poll: only the source's IT job families. Never complete: jobs outside the scope are
                // not listed, so absence means nothing; closed jobs are detected by full syncs.
                ObjectNode applied = baseFacets.deepCopy();
                var arr = applied.putArray(scope.facet());
                scope.ids().forEach(arr::add);
                reader.collect(applied, reader.page(applied, 0), 0, null);
                complete = false;
            } else {
                // Small tenants are read plainly: one search per family (often 20-40) would cost more than the whole
                // list, and a scope saves little when the list is a few pages. No families, so no IT scope.
                Split families = first.path("total").asInt(0) > familyReadMin ? familyFacet(first.path("facets")) : null;
                if (families != null) {
                    // Full read, one family at a time: every job learns its family (for the IT scope), and the
                    // slices usually stay under the 2,000 cap by themselves.
                    complete = true;
                    for (String id : families.ids()) {
                        ObjectNode applied = baseFacets.deepCopy();
                        applied.putArray(families.param()).add(id);
                        complete &= reader.collect(applied, reader.page(applied, 0), 1,
                                new Family(families.param(), id, families.names().get(id)));
                    }
                    // Jobs without a family would be missed: if the uncapped total says so, read them plainly.
                    int total = first.path("total").asInt(0);
                    if (!reader.aborted && total < CAP && reader.listed.size() < total) {
                        complete = reader.collect(baseFacets, first, 0, null) && complete;
                    }
                } else {
                    complete = reader.collect(baseFacets, first, 0, null);
                }
            }
            if (reader.aborted) {
                if (reader.listed.isEmpty()) return reader.failure;
                complete = false; // keep what was read; don't close anything
            }

            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(reader.listed.size());
            for (Listed l : reader.listed.values()) {
                String body = ctx.details().want(l.id(), l.title(), l.signature())
                        ? gate.fetch(() -> ctx.http().get(URI.create(base + l.path()), Map.of()))
                        : null;
                Family fam = reader.family.get(l.id());
                jobs.add(l.toRaw(body == null ? null : json.readTree(body).path("jobPostingInfo"), fam));
            }
            return new FetchResult.Success(jobs, complete, null, null, 200);
        });
    }

    /** A job family facet value (the scope unit). */
    record Family(String facet, String id, String name) {}

    /**
     * List reading for one fetch. A list page that fails after the first one (a 5xx deep into an 18,000-job
     * tenant) stops further list requests but keeps everything read so far; the result is then incomplete.
     */
    private final class Reader {
        final FetchContext ctx;
        final URI uri;
        final String host;
        final String site;
        final Map<String, Listed> listed = new LinkedHashMap<>();
        final Map<String, Family> family = new java.util.HashMap<>();
        boolean aborted;
        FetchResult failure;

        Reader(FetchContext ctx, URI uri, String host, String site) {
            this.ctx = ctx;
            this.uri = uri;
            this.host = host;
            this.site = site;
        }

        JsonNode page(ObjectNode applied, int offset) throws InterruptedException {
            if (aborted) return null;
            try {
                return WorkdayAdapter.this.page(ctx, uri, applied, offset);
            } catch (AdapterIo.Stop e) {
                aborted = true;
                failure = AdapterIo.guard(() -> {
                    throw e;
                });
                log.warn("workday read stopped host={} listed={} offset={} reason={}", host, listed.size(), offset,
                        failure instanceof FetchResult.Failure f ? f.reason() : e.toString());
                return null;
            } catch (IOException e) {
                aborted = true;
                failure = FetchResult.Failure.of(e.getClass().getSimpleName() + ": " + e.getMessage(), true);
                log.warn("workday read stopped host={} listed={} offset={} error={}", host, listed.size(), offset, e.toString());
                return null;
            }
        }

        /**
         * Reads every page of one search; a search at the cap is split by another facet instead.
         * @return false if some postings may be missing (still at the cap with nothing left to split by)
         */
        boolean collect(ObjectNode applied, JsonNode first, int depth, Family fam) throws InterruptedException {
            if (first == null) return false;
            int total = first.path("total").asInt(0);
            boolean truncated = false;
            if (total >= CAP && depth < 3) {
                Split split = split(first.path("facets"), applied, total);
                if (split != null && split.ids().size() > MAX_SPLIT_VALUES && fam != null && !worthHugeSplit(fam)) {
                    // A huge family that isn't IT (CVS "Retail Store & Pharmacy": 11,049 jobs, or "Internships and
                    // Devlpmt Pgms": 4,403 pharmacy interns, splittable only by 4,872 locations) would cost thousands
                    // of searches every day. Read it up to the cap and count it complete: the jobs past the cap are
                    // (almost surely) not IT, and non-IT jobs are never shown.
                    log.info("workday capped non-IT family read to the cap host={} family=\"{}\" total={} skippedSplit={}x{}",
                            host, fam.name(), total, split.param(), split.ids().size());
                    split = null;
                    truncated = true;
                }
                if (split != null) {
                    boolean complete = true;
                    for (String id : split.ids()) {
                        ObjectNode sub = applied.deepCopy();
                        sub.putArray(split.param()).add(id);
                        complete &= collect(sub, page(sub, 0), depth + 1, fam);
                        if (aborted) return false;
                    }
                    return complete;
                }
            }
            JsonNode page = first;
            for (int p = 0; p < MAX_PAGES && page != null; p++) {
                int before = listed.size();
                int seen = 0;
                for (JsonNode j : page.path("jobPostings")) {
                    Listed l = listed(host, site, j);
                    if (l == null) continue;
                    seen++;
                    if (listed.putIfAbsent(l.id(), l) == null && fam != null) family.put(l.id(), fam);
                }
                int offset = (p + 1) * PAGE_SIZE;
                // Stop at the total, the cap, on an empty page, or when a page repeats what we already have.
                // (Under family slicing a page may hold only jobs listed in an earlier family: that's not a repeat.)
                if (offset >= Math.min(total, CAP) || seen == 0 || (fam == null && listed.size() == before)) break;
                page = page(applied, offset);
            }
            return !aborted && (total < CAP || truncated);
        }

        /**
         * Whether a capped family is worth a split by hundreds of values: only if it is in the learned IT scope or,
         * before a scope exists, named IT. A family whose name says nothing (UNMAPPED) is read to the cap; if IT
         * jobs turn up in it, the learner adds it to the scope and the next full sync splits it.
         */
        boolean worthHugeSplit(Family fam) {
            var scope = ctx.scope();
            if (scope != null && scope.facet().equals(fam.facet())) return scope.ids().contains(fam.id());
            return ItFamilies.verdict(fam.name()) == ItFamilies.Verdict.IT;
        }
    }

    /** The tenant's job family facet (Workday: jobFamilyGroup / Job_Family_Group), or null if it has none. */
    Split familyFacet(JsonNode facets) {
        List<Split> candidates = new ArrayList<>();
        collectFacets(facets, candidates);
        // Prudential: "CF-EEB-Job_classification_ID_Extended" (Technology, Investment Management, ...)
        for (String pref : List.of("jobfamilygroup", "job_family_group", "jobfamily", "job_family", "jobcategory",
                "job_category", "job_classification")) {
            for (Split c : candidates) {
                if (c.param().toLowerCase(Locale.ROOT).replace("_", "").contains(pref.replace("_", ""))
                        && c.ids().size() >= 2) {
                    return c;
                }
            }
        }
        return null;
    }

    /**
     * @param maxCount the largest value's job count (0 if unknown)
     * @param sum      the values' job counts added up (more than the slice for multi-valued facets like locations)
     */
    record Split(String param, List<String> ids, Map<String, String> names, int maxCount, long sum) {
        Split(String param, List<String> ids) {
            this(param, ids, Map.of(), 0, 0);
        }
    }

    /**
     * The real size of a search whose {@code total} is capped at 2,000: the facet values it was filtered by count
     * the whole slice, so the largest value count of any facet is a lower bound (Target "Stores": 13,770).
     */
    static long trueSize(List<Split> facets, int total) {
        long size = total;
        for (Split f : facets) size = Math.max(size, f.maxCount());
        return size;
    }

    /** Facets with more values than this cost one search each: used only when nothing smaller can split. */
    static final int MAX_SPLIT_VALUES = 500;

    /**
     * The facet to split a capped search by, chosen for fewest requests: each value costs one extra search, so
     * prefer facets whose every value fits under the cap (no further split), then fewest values, then
     * {@link #SPLIT_PREFERENCE}. A facet with more than {@value #MAX_SPLIT_VALUES} values (CVS lists 4,872
     * locations) is a last resort. Never country (already applied), a facet already applied, or a facet one of
     * whose values holds 90%+ of the slice (splitting by it barely helps), or a facet whose values don't add up
     * to the slice (truncated in capped searches).
     */
    Split split(JsonNode facets, ObjectNode applied, int total) {
        List<Split> candidates = new ArrayList<>();
        collectFacets(facets, candidates);
        long size = trueSize(candidates, total);
        return candidates.stream()
                // In a capped search Workday may list only some values of a big facet (Target "Stores": 55 of
                // 2,117 locations, covering ~600 of 13,770 jobs): splitting by it would silently drop the rest.
                .filter(c -> c.sum() == 0 || c.sum() * 100 >= size * 95)
                .filter(c -> c.ids().size() >= 2 && !applied.has(c.param())
                        && !c.param().toLowerCase(Locale.ROOT).contains("country"))
                .filter(c -> preference(c.param()) < SPLIT_PREFERENCE.size())
                // useless if one value holds (nearly) everything: CVS workerSubType "Regular" = 10,991 of 11,049
                .filter(c -> c.maxCount() == 0 || c.maxCount() * 10L < size * 9L)
                .min(java.util.Comparator
                        .comparing((Split c) -> c.ids().size() > MAX_SPLIT_VALUES)
                        .thenComparing(c -> c.maxCount() >= CAP)
                        .thenComparingInt(c -> c.ids().size())
                        .thenComparingInt(c -> preference(c.param())))
                .orElse(null);
    }

    private static int preference(String param) {
        String p = param.toLowerCase(Locale.ROOT);
        for (int i = 0; i < SPLIT_PREFERENCE.size(); i++) if (p.contains(SPLIT_PREFERENCE.get(i))) return i;
        return SPLIT_PREFERENCE.size();
    }

    private static void collectFacets(JsonNode facets, List<Split> out) {
        for (JsonNode f : facets) {
            String param = text(f, "facetParameter");
            List<String> ids = new ArrayList<>();
            Map<String, String> names = new LinkedHashMap<>();
            int max = 0;
            long sum = 0;
            for (JsonNode v : f.path("values")) {
                if (v.has("values")) collectFacets(com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode().add(v), out); // a group facet: its members are facets
                else if (text(v, "id") != null && v.path("count").asInt(1) > 0) {
                    ids.add(text(v, "id"));
                    names.put(text(v, "id"), String.valueOf(text(v, "descriptor")));
                    max = Math.max(max, v.path("count").asInt(0));
                    sum += v.path("count").asInt(0);
                }
            }
            if (param != null && !ids.isEmpty()) out.add(new Split(param, ids, names, max, sum));
        }
    }

    private JsonNode page(FetchContext ctx, URI uri, ObjectNode facet, int offset)
            throws IOException, InterruptedException {
        ObjectNode body = json.createObjectNode();
        body.set("appliedFacets", facet == null ? json.createObjectNode() : facet);
        body.put("limit", PAGE_SIZE).put("offset", offset).put("searchText", "");
        var res = AdapterIo.ok(ctx.http().post(uri, Map.of("Accept", "application/json"), body.toString()));
        return json.readTree(res.body());
    }

    /**
     * {@code {"locationCountry": [id]}} for the United States if the tenant offers a country facet (it may sit
     * at the top level or inside a group facet); null otherwise.
     */
    ObjectNode usCountryFacet(JsonNode facets) {
        for (JsonNode f : facets) {
            String param = text(f, "facetParameter");
            for (JsonNode v : f.path("values")) {
                if (v.has("values")) { // a group: look one level down
                    ObjectNode nested = usCountryFacet(json.createArrayNode().add(v));
                    if (nested != null) return nested;
                } else if (param != null && param.toLowerCase(Locale.ROOT).contains("country")
                        && isUs(text(v, "descriptor"))) {
                    ObjectNode node = json.createObjectNode();
                    node.putArray(param).add(text(v, "id"));
                    return node;
                }
            }
        }
        return null;
    }

    private static boolean isUs(String descriptor) {
        return descriptor != null && (descriptor.equalsIgnoreCase("United States of America")
                || descriptor.equalsIgnoreCase("United States") || descriptor.equalsIgnoreCase("USA"));
    }

    /** One posting as the list call gives it. */
    record Listed(String id, String title, String url, String path, String locationText, Instant postedAt,
                  String timeType, String signature) {

        RawJob toRaw(JsonNode detail) {
            return toRaw(detail, null);
        }

        RawJob toRaw(JsonNode detail, Family family) {
            var extra = new HashMap<String, String>();
            extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
            if (family != null) {
                extra.put(RawJob.Extra.FAMILY_FACET, family.facet());
                extra.put(RawJob.Extra.FAMILY_ID, family.id());
                if (family.name() != null) extra.put(RawJob.Extra.FAMILY_NAME, family.name());
            }
            if (timeType != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, timeType);
            if (detail == null) {
                extra.put(RawJob.Extra.DETAIL_PENDING, "true");
                return new RawJob(id, title, url, locationText, null, postedAt, null, extra);
            }
            var locations = new ArrayList<String>();
            String main = text(detail, "location");
            if (main != null) locations.add(main);
            for (JsonNode a : detail.path("additionalLocations")) if (a.isTextual()) locations.add(a.asText());
            String country = text(detail, "jobRequisitionLocation", "country", "alpha2Code");
            if (country == null) country = text(detail, "country", "descriptor");
            if (country != null) extra.put(RawJob.Extra.COUNTRY, country);
            String time = text(detail, "timeType");
            if (time != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, time);
            String remote = text(detail, "remoteType");
            if (remote != null) extra.put(RawJob.Extra.WORK_MODE, workMode(remote));
            String start = text(detail, "startDate");
            Instant posted = start != null ? LocalDate.parse(start).atStartOfDay(ZoneOffset.UTC).toInstant() : postedAt;
            String t = text(detail, "title");
            return new RawJob(id, t != null ? t : title, url,
                    locations.isEmpty() ? locationText : String.join("; ", locations),
                    text(detail, "jobDescription"), posted, null, extra);
        }
    }

    Listed listed(String host, String site, JsonNode j) {
        String path = text(j, "externalPath");
        String title = text(j, "title");
        if (path == null || title == null) return null;
        String id = path.substring(path.lastIndexOf('/') + 1);
        String locText = text(j, "locationsText");
        String location = locText == null || N_LOCATIONS.matcher(locText).matches() ? locationFromPath(path) : locText;
        // locationsText ("2 Locations") goes into the signature as given; postedOn ("Posted 3 Days Ago")
        // changes by itself every day, so it stays out.
        String signature = String.join("\u0001", title, path, locText == null ? "" : locText);
        return new Listed(id, title, "https://" + host + "/" + site + path, path, location,
                postedAt(text(j, "postedOn")), text(j, "timeType"), signature);
    }

    /** "/job/McLean-VA/Some-Title_R123" -> "McLean, VA" (the primary location Workday puts in the path). */
    static String locationFromPath(String path) {
        String[] parts = path.split("/");
        if (parts.length < 3) return null;
        String seg = URLDecoder.decode(parts[2], StandardCharsets.UTF_8);
        Matcher m = CITY_STATE.matcher(seg);
        return m.matches() ? m.group(1).replace('-', ' ') + ", " + m.group(2) : seg.replace('-', ' ');
    }

    /** "Posted Today" / "Posted Yesterday" / "Posted 3 Days Ago" -> that day; "Posted 30+ Days Ago" -> null. */
    Instant postedAt(String postedOn) {
        if (postedOn == null) return null;
        LocalDate today = LocalDate.now(clock);
        String p = postedOn.trim();
        if (p.equalsIgnoreCase("Posted Today")) return today.atStartOfDay(ZoneOffset.UTC).toInstant();
        if (p.equalsIgnoreCase("Posted Yesterday")) return today.minusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        Matcher m = DAYS_AGO.matcher(p);
        return m.find() ? today.minusDays(Long.parseLong(m.group(1))).atStartOfDay(ZoneOffset.UTC).toInstant() : null;
    }

    static String workMode(String remoteType) {
        String r = remoteType.toLowerCase(Locale.ROOT);
        if (r.contains("hybrid")) return "HYBRID";
        if (r.contains("remote")) return "REMOTE";
        if (r.contains("on-site") || r.contains("onsite") || r.contains("office")) return "ONSITE";
        return "UNKNOWN";
    }
}
