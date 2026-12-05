package com.cya.adapters.workday;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class WorkdayAdapterTest {

    private static final String CONFIG =
            "{\"host\":\"capitalone.wd12.myworkdayjobs.com\",\"tenant\":\"capitalone\",\"site\":\"Capital_One\"}";
    private static final String LIST = "/wday/cxs/capitalone/Capital_One/jobs";
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T18:00:00Z"), ZoneOffset.UTC);
    private final WorkdayAdapter adapter = new WorkdayAdapter(JSON, clock);

    {
        adapter.familyReadMin = 0; // the fixtures are small; the small-tenant rule has its own test
    }

    /** The recorded first page, with `total` and the postings replaced. */
    private static String page(int total, int from, int count) throws Exception {
        ObjectNode root = (ObjectNode) JSON.readTree(fixture("workday/capitalone_jobs_page.json"));
        root.put("total", total);
        root.putArray("facets"); // no family facet: plain paging (family reads are tested separately)
        ArrayNode postings = root.putArray("jobPostings");
        for (int i = from; i < from + count; i++) {
            postings.addObject().put("title", "Software Engineer " + i)
                    .put("externalPath", "/job/Richmond-VA/Software-Engineer-" + i + "_R" + i)
                    .put("locationsText", "Richmond, VA").put("postedOn", "Posted " + i + " Days Ago")
                    .putArray("bulletFields").add("R" + i);
        }
        return root.toString();
    }

    @Test
    void parsesTheRecordedListPage() {
        var http = new RoutedHttp().on(LIST, 200, fixture("workday/capitalone_jobs_page.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, false));

        // the fixture says total=2049 but has one page; a page that adds nothing ends paging
        assertThat(r.jobs()).hasSize(4);
        RawJob fs = r.jobs().get(1);
        assertThat(fs.externalId()).isEqualTo("Full-Stack-Engineer-4--AWS--Java--Python--Go-_R1006765-2");
        assertThat(fs.title()).isEqualTo("Full Stack Engineer 4 (AWS, Java, Python, Go)");
        assertThat(fs.url()).isEqualTo("https://capitalone.wd12.myworkdayjobs.com/Capital_One/job/Richmond-VA/"
                + "Full-Stack-Engineer-4--AWS--Java--Python--Go-_R1006765-2");
        // "2 Locations" says nothing; the primary location comes from the path
        assertThat(fs.locationRaw()).isEqualTo("Richmond, VA");
        assertThat(fs.postedAt()).isEqualTo(Instant.parse("2026-12-03T00:00:00Z"));
        assertThat(fs.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("Full time");
        assertThat(fs.extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
        assertThat(fs.descriptionHtml()).isNull();
        assertThat(r.jobs().get(2).locationRaw()).isEqualTo("Toronto, ON");
        assertThat(r.jobs().get(3).postedAt()).isNull(); // "Posted 30+ Days Ago"
        // 20 per page is the most Workday accepts
        assertThat(http.requests.getFirst().body()).contains("\"limit\":20").contains("\"offset\":0");
    }

    @Test
    void readsEveryPageEvenWhenAllJobsAreKnownBecauseNewestFirstCannotBeForced() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b != null && b.contains("\"offset\":0"), 200, page(45, 0, 20), null)
                .on((u, b) -> b != null && b.contains("\"offset\":20"), 200, page(45, 20, 20), null)
                .on((u, b) -> b != null && b.contains("\"offset\":40"), 200, page(45, 40, 5), null);
        var everyId = new java.util.HashSet<String>();
        for (int i = 0; i < 45; i++) everyId.add("Software-Engineer-" + i + "_R" + i);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, details(everyId, Set.of()), false));

        assertThat(r.jobs()).hasSize(45);
        assertThat(r.complete()).isTrue();
        assertThat(http.count("POST", LIST)).isEqualTo(3);
        assertThat(http.count("GET", "/job/")).isZero(); // nothing wanted, no detail requests
    }

    /** A page of `count` postings with ids prefix0..; `facets` replaces the recorded facets. */
    private static String slicePage(int total, String prefix, int from, int count, ArrayNode facets) throws Exception {
        ObjectNode root = (ObjectNode) JSON.readTree(page(total, 0, 0));
        ArrayNode postings = root.putArray("jobPostings");
        for (int i = from; i < from + count; i++) {
            postings.addObject().put("title", "Engineer " + prefix + i)
                    .put("externalPath", "/job/Austin-TX/Engineer-" + prefix + i + "_R" + prefix + i)
                    .put("locationsText", "Austin, TX").put("postedOn", "Posted Today");
        }
        root.set("facets", facets == null ? JSON.createArrayNode() : facets);
        return root.toString();
    }

    private static ArrayNode families(String... idCount) {
        ArrayNode facets = JSON.createArrayNode();
        // a group facet, as on target.wd5: the job family facet sits inside it
        ArrayNode values = facets.addObject().put("facetParameter", "jobFamilyGroupGroup").putArray("values")
                .addObject().put("facetParameter", "jobFamilyGroup").putArray("values");
        for (String ic : idCount) {
            String[] p = ic.split(":");
            values.addObject().put("id", p[0]).put("descriptor", p[0]).put("count", Integer.parseInt(p[1]));
        }
        return facets;
    }

    @Test
    void aSearchAtTheTwoThousandCapIsSplitByJobFamily() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}") && b.contains("\"offset\":0"), 200,
                        slicePage(2000, "x", 0, 20, families("tech:30", "stores:25")), null)
                .on((u, b) -> b.contains("\"jobFamilyGroup\":[\"tech\"]") && b.contains("\"offset\":0"), 200,
                        slicePage(30, "t", 0, 20, null), null)
                .on((u, b) -> b.contains("\"jobFamilyGroup\":[\"tech\"]") && b.contains("\"offset\":20"), 200,
                        slicePage(30, "t", 20, 10, null), null)
                .on((u, b) -> b.contains("\"jobFamilyGroup\":[\"stores\"]") && b.contains("\"offset\":0"), 200,
                        slicePage(25, "s", 0, 20, null), null)
                .on((u, b) -> b.contains("\"jobFamilyGroup\":[\"stores\"]") && b.contains("\"offset\":20"), 200,
                        slicePage(25, "s", 20, 5, null), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, false));

        assertThat(r.jobs()).hasSize(55); // the capped search's own first page is not used: only the slices
        assertThat(r.complete()).isTrue();
        assertThat(http.count("POST", LIST)).isEqualTo(5);
    }

    @Test
    void aFullReadGoesFamilyByFamilyAndTagsEachJob() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200, slicePage(3, "x", 0, 3, families("tech:2", "stores:1")), null)
                .on((u, b) -> b.contains("[\"tech\"]"), 200, slicePage(2, "t", 0, 2, null), null)
                .on((u, b) -> b.contains("[\"stores\"]"), 200, slicePage(1, "s", 0, 1, null), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(3);
        assertThat(r.jobs()).filteredOn(j -> j.title().contains("t0")).first()
                .satisfies(j -> {
                    assertThat(j.extra(RawJob.Extra.FAMILY_FACET)).isEqualTo("jobFamilyGroup");
                    assertThat(j.extra(RawJob.Extra.FAMILY_ID)).isEqualTo("tech");
                    assertThat(j.extra(RawJob.Extra.FAMILY_NAME)).isEqualTo("tech");
                });
    }

    @Test
    void aScopedPollQueriesOnlyTheItFamiliesAndIsNeverComplete() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200, slicePage(3, "x", 0, 3, families("tech:2", "stores:1")), null)
                .on((u, b) -> b.contains("\"jobFamilyGroup\":[\"tech\",\"data\"]"), 200, slicePage(2, "t", 0, 2, null), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, false,
                        new FetchContext.Scope("jobFamilyGroup", java.util.List.of("tech", "data"))));

        assertThat(r.jobs()).hasSize(2);
        assertThat(r.complete()).isFalse(); // only full syncs may close jobs
        assertThat(http.count("POST", LIST)).isEqualTo(2);
        assertThat(http.requests).noneMatch(q -> q.body().contains("stores"));
    }

    @Test
    void aFullSyncReadsEveryFamilyEvenWithAScope() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200, slicePage(3, "x", 0, 3, families("tech:2", "stores:1")), null)
                .on((u, b) -> b.contains("[\"tech\"]"), 200, slicePage(2, "t", 0, 2, null), null)
                .on((u, b) -> b.contains("[\"stores\"]"), 200, slicePage(1, "s", 0, 1, null), null);
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true,
                        new FetchContext.Scope("jobFamilyGroup", java.util.List.of("tech"))));
        assertThat(r.jobs()).hasSize(3);
        assertThat(r.complete()).isTrue();
    }

    /** A flat facet with `n` values of `count` jobs each (one value may be overridden by "id:count"). */
    private static void addFacet(ArrayNode facets, String param, int n, int count) {
        ArrayNode values = facets.addObject().put("facetParameter", param).putArray("values");
        for (int i = 0; i < n; i++) values.addObject().put("id", param + i).put("descriptor", param + i).put("count", count);
    }

    @Test
    void aCappedSearchIsSplitByTheCheapestUsefulFacet() {
        ArrayNode facets = JSON.createArrayNode();
        addFacet(facets, "locations", 4872, 144);           // huge: last resort
        addFacet(facets, "workerSubType", 2, 0);            // set counts below
        ((ObjectNode) facets.get(1).path("values").get(0)).put("count", 10_991); // "Regular": holds ~everything
        ((ObjectNode) facets.get(1).path("values").get(1)).put("count", 58);
        addFacet(facets, "jobFamily", 23, 900);             // every value under the cap
        addFacet(facets, "timeType", 2, 6000);              // fewer values, but each still capped
        var split = adapter.split(facets, JSON.createObjectNode(), 11_049);
        assertThat(split.param()).isEqualTo("jobFamily");

        // with the family already applied: timeType (capped, 2 values) beats 4,872 locations; workerSubType is useless
        var applied = JSON.createObjectNode();
        applied.putArray("jobFamily").add("jobFamily0");
        assertThat(adapter.split(facets, applied, 11_049).param()).isEqualTo("timeType");
    }

    private static ArrayNode locations(int n) {
        ArrayNode facets = JSON.createArrayNode();
        addFacet(facets, "locations", n, 5);
        return facets;
    }

    @Test
    void aCappedNonItFamilyIsReadToTheCapInsteadOfSplitByHundredsOfLocations() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200,
                        slicePage(2020, "x", 0, 20, families("Technology:20", "Retail Store & Pharmacy:2000")), null)
                .on((u, b) -> b.contains("[\"Technology\"]"), 200, slicePage(20, "t", 0, 20, null), null)
                .on((u, b) -> b.contains("[\"Retail Store & Pharmacy\"]") && b.contains("\"offset\":0"), 200,
                        slicePage(2000, "r", 0, 20, locations(600)), null)
                .on((u, b) -> b.contains("[\"Retail Store & Pharmacy\"]") && b.contains("\"offset\":20"), 200,
                        slicePage(2000, "r", 20, 0, locations(600)), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(http.requests).noneMatch(q -> q.body().contains("locations"));
        assertThat(r.jobs()).hasSize(40);
        assertThat(r.complete()).isTrue(); // only non-IT jobs can be missing
    }

    @Test
    void aCappedFamilyThatMayHoldItIsStillSplit() throws Exception {
        // "Technology" is IT by name: worth the location searches
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200,
                        slicePage(2020, "x", 0, 20, families("Technology:2000", "Stores:20")), null)
                .on((u, b) -> b.contains("[\"Stores\"]"), 200, slicePage(20, "s", 0, 20, null), null)
                .on((u, b) -> b.contains("\"locations\""), 200, slicePage(1, "l", 0, 1, null), null)
                .on((u, b) -> b.contains("[\"Technology\"]"), 200, slicePage(2000, "t", 0, 20, locations(600)), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(http.count("POST", LIST)).isGreaterThan(600);
        assertThat(r.complete()).isTrue();
    }

    @Test
    void aFailingDeepPageKeepsWhatWasReadButIsIncomplete() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"offset\":0"), 200, page(60, 0, 20), null)
                .on((u, b) -> b.contains("\"offset\":20"), 200, page(60, 20, 20), null)
                .on((u, b) -> b.contains("\"offset\":40"), 520, "", null);

        var r = adapter.fetch(source(SourceType.WORKDAY, CONFIG, null), new FetchContext(http, true, true, Details.NONE, true));

        assertThat(r).isInstanceOf(FetchResult.Success.class);
        assertThat(((FetchResult.Success) r).jobs()).hasSize(40);
        assertThat(((FetchResult.Success) r).complete()).isFalse();
    }

    @Test
    void aSliceStillAtTheCapWithNothingLeftToSplitIsIncomplete() throws Exception {
        // the capped search offers no facet to split by: read the 2,000 it gives, mark incomplete
        var http = new RoutedHttp().on((u, b) -> true, 200, slicePage(2000, "x", 0, 20, null), null);
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, false));
        assertThat(r.complete()).isFalse(); // the pipeline must not close jobs past the cap
    }

    @Test
    void restrictsToTheUnitedStatesWhenTheTenantHasACountryFacet() throws Exception {
        ObjectNode withFacet = (ObjectNode) JSON.readTree(page(2, 0, 2));
        withFacet.putArray("facets").addObject().put("facetParameter", "locationCountry")
                .putArray("values").add(JSON.createObjectNode().put("descriptor", "Canada").put("id", "ca1"))
                .add(JSON.createObjectNode().put("descriptor", "United States of America").put("id", "us1"));
        var http = new RoutedHttp().on(LIST, 200, withFacet.toString());

        adapter.fetch(source(SourceType.WORKDAY, CONFIG, null), new FetchContext(http, true, true, Details.NONE, false));

        assertThat(http.requests).hasSize(2);
        assertThat(http.requests.get(0).body()).contains("\"appliedFacets\":{}");
        assertThat(http.requests.get(1).body()).contains("\"appliedFacets\":{\"locationCountry\":[\"us1\"]}");
    }

    @Test
    void fetchesDetailsOnlyForWantedJobs() {
        String detailPath = "/wday/cxs/capitalone/Capital_One/job/Richmond-VA/";
        var http = new RoutedHttp()
                .on(LIST, 200, fixture("workday/capitalone_jobs_page.json"))
                .on(detailPath, 200, fixture("workday/capitalone_job_detail.json"));
        String wanted = "Full-Stack-Engineer-4--AWS--Java--Python--Go-_R1006765-2";

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of(wanted)), false));

        assertThat(http.count("GET", "/job/")).isEqualTo(1);
        RawJob fs = r.jobs().stream().filter(j -> j.externalId().equals(wanted)).findFirst().orElseThrow();
        assertThat(fs.descriptionHtml()).contains("Full Stack Engineer 4");
        assertThat(fs.locationRaw()).isEqualTo("Richmond, VA; McLean, VA");
        assertThat(fs.extra(RawJob.Extra.COUNTRY)).isEqualTo("US");
        assertThat(fs.postedAt()).isEqualTo(Instant.parse("2026-12-03T00:00:00Z"));
        assertThat(fs.extra(RawJob.Extra.DETAIL_PENDING)).isNull();
        // the list signature is the same with or without the detail, so a list-only poll isn't a "change"
        RawJob without = r.jobs().stream().filter(j -> !j.externalId().equals(wanted)).findFirst().orElseThrow();
        assertThat(without.extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
        var again = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, false));
        assertThat(again.jobs().get(1).extra(RawJob.Extra.LIST_SIGNATURE))
                .isEqualTo(fs.extra(RawJob.Extra.LIST_SIGNATURE));
    }

    @Test
    void aThrottledDetailStopsFurtherDetailsButNotThePoll() {
        var http = new RoutedHttp()
                .on(LIST, 200, fixture("workday/capitalone_jobs_page.json"))
                .on("/job/", 429, "");
        var r = adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.ALL, false));

        assertThat(r).isInstanceOf(FetchResult.Success.class);
        assertThat(http.count("GET", "/job/")).isEqualTo(1);
        assertThat(((FetchResult.Success) r).jobs()).allMatch(j -> "true".equals(j.extra(RawJob.Extra.DETAIL_PENDING)));
    }

    @Test
    void aFailingListIsAFailure() {
        var http = new RoutedHttp().on(LIST, 500, "");
        assertThat(adapter.fetch(source(SourceType.WORKDAY, CONFIG, null), new FetchContext(http, true)))
                .isInstanceOf(FetchResult.Failure.class);
    }

    @Test
    void postedOnAndPathParsing() {
        assertThat(adapter.postedAt("Posted Yesterday")).isEqualTo(Instant.parse("2026-12-02T00:00:00Z"));
        assertThat(adapter.postedAt("Posted 15 Days Ago")).isEqualTo(Instant.parse("2026-11-18T00:00:00Z"));
        assertThat(adapter.postedAt("Posted 30+ Days Ago")).isNull();
        assertThat(WorkdayAdapter.locationFromPath("/job/New-York-NY/Title_R1")).isEqualTo("New York, NY");
        assertThat(WorkdayAdapter.locationFromPath("/job/Bengaluru/Title_R1")).isEqualTo("Bengaluru");
        assertThat(WorkdayAdapter.workMode("Hybrid")).isEqualTo("HYBRID");
    }

    @Test
    void aCappedFamilyInTheLearnedScopeIsSplitEvenIfItsNameSaysNothing() throws Exception {
        var http = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200, slicePage(2000, "x", 0, 20, families("Consulting:2000", "Stores:1")), null)
                .on((u, b) -> b.contains("[\"Stores\"]"), 200, slicePage(1, "s", 0, 1, null), null)
                .on((u, b) -> b.contains("\"locations\""), 200, slicePage(1, "l", 0, 1, null), null)
                .on((u, b) -> b.contains("[\"Consulting\"]"), 200, slicePage(2000, "c", 0, 20, locations(600)), null);
        var scope = new FetchContext.Scope("jobFamilyGroup", java.util.List.of("Consulting"));

        adapter.fetch(source(SourceType.WORKDAY, CONFIG, null), new FetchContext(http, true, true, Details.NONE, true, scope));
        assertThat(http.count("POST", LIST)).isGreaterThan(600);

        var http2 = new RoutedHttp()
                .on((u, b) -> b.contains("\"appliedFacets\":{}"), 200, slicePage(2000, "x", 0, 20, families("Consulting:2000", "Stores:1")), null)
                .on((u, b) -> b.contains("[\"Stores\"]"), 200, slicePage(1, "s", 0, 1, null), null)
                .on((u, b) -> b.contains("[\"Consulting\"]") && b.contains("\"offset\":0"), 200, slicePage(2000, "c", 0, 20, locations(600)), null)
                .on((u, b) -> b.contains("[\"Consulting\"]"), 200, slicePage(2000, "c", 20, 0, locations(600)), null);
        // no scope yet and an UNMAPPED name: read to the cap
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http2, true, true, Details.NONE, true));
        assertThat(http2.requests).noneMatch(q -> q.body().contains("locations"));
        assertThat(r.complete()).isTrue();
    }

    @Test
    void aJobClassificationFacetIsAFamilyFacet() {
        ArrayNode facets = JSON.createArrayNode();
        addFacet(facets, "Skills", 55, 30);
        addFacet(facets, "CF-EEB-Job_classification_ID_Extended", 11, 40);
        assertThat(adapter.familyFacet(facets).param()).isEqualTo("CF-EEB-Job_classification_ID_Extended");
    }

    @Test
    void aFacetThatDoesNotCoverTheSliceIsNeverUsedToSplit() {
        // Target "Stores", live 2026-12-03: total says 2,000; the family facet says 13,770; the capped search lists
        // only 55 locations (~600 jobs). Splitting by them would drop 95% of the family.
        ArrayNode facets = JSON.createArrayNode();
        addFacet(facets, "jobFamilyGroup", 1, 13_770);
        addFacet(facets, "locations", 55, 11);
        addFacet(facets, "Location_Region_State_Province", 51, 270);
        ArrayNode sub = facets.addObject().put("facetParameter", "workerSubType").putArray("values");
        sub.addObject().put("id", "regular").put("count", 9_646);
        sub.addObject().put("id", "seasonal").put("count", 4_124);
        var applied = JSON.createObjectNode();
        applied.putArray("jobFamilyGroup").add("stores");

        // states cover the slice and each fits under the cap: one split, no further splitting
        assertThat(adapter.split(facets, applied, 2000).param()).isEqualTo("Location_Region_State_Province");

        facets.remove(2); // without states: workerSubType (covers it), never the 55 locations
        assertThat(adapter.split(facets, applied, 2000).param()).isEqualTo("workerSubType");
    }

    @Test
    void aSmallTenantIsReadPlainlyWithoutFamilies() throws Exception {
        var small = new WorkdayAdapter(JSON, clock); // default: family reads above 200 jobs
        var http = new RoutedHttp().on((u, b) -> b.contains("\"appliedFacets\":{}"), 200,
                slicePage(3, "x", 0, 3, families("tech:2", "stores:1")), null);
        var r = (FetchResult.Success) small.fetch(source(SourceType.WORKDAY, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));
        assertThat(r.jobs()).hasSize(3).allMatch(j -> j.extra(RawJob.Extra.FAMILY_ID) == null);
        assertThat(http.count("POST", LIST)).isEqualTo(1);
        assertThat(r.complete()).isTrue();
    }
}
