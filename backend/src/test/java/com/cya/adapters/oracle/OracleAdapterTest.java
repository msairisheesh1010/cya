package com.cya.adapters.oracle;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static com.cya.adapters.AdapterTestSupport.syncedSource;
import static org.assertj.core.api.Assertions.assertThat;

class OracleAdapterTest {

    private static final String CONFIG = "{\"host\":\"jpmc.fa.oraclecloud.com\",\"siteNumber\":\"CX_1001\"}";
    private static final String US_FACET = "selectedLocationsFacet=300000000289738";
    private final OracleAdapter adapter = new OracleAdapter(JSON);

    /** The recorded search, with `TotalJobsCount` and requisitions replaced: ids from..from+count-1. */
    private static String page(int total, int from, int count, LocalDate posted) throws Exception {
        ObjectNode root = (ObjectNode) JSON.readTree(fixture("oracle/jpmc_requisitions.json"));
        ObjectNode search = (ObjectNode) root.path("items").get(0);
        search.put("TotalJobsCount", total);
        ArrayNode list = search.putArray("requisitionList");
        for (int i = from; i < from + count; i++) {
            list.addObject().put("Id", String.valueOf(1000 + i)).put("Title", "Software Engineer " + i)
                    .put("PostedDate", posted.toString()).put("PrimaryLocation", "Plano, TX, United States")
                    .put("PrimaryLocationCountry", "US").putArray("secondaryLocations");
        }
        return root.toString();
    }

    @Test
    void parsesTheRecordedSearchAndAlwaysSortsNewestFirst() {
        var http = new RoutedHttp().on("recruitingCEJobRequisitions", 200, fixture("oracle/jpmc_requisitions.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ORACLE, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(http.requests).allMatch(q -> q.uri().toString().contains("sortBy=POSTING_DATES_DESC"));
        // first request finds the "United States" facet, second one applies it
        assertThat(http.requests.get(0).uri().toString()).doesNotContain(US_FACET);
        assertThat(http.requests.get(1).uri().toString()).contains(US_FACET);
        assertThat(r.jobs()).hasSize(4);
        RawJob boca = r.jobs().getFirst();
        assertThat(boca.externalId()).isEqualTo("210707083");
        assertThat(boca.title()).isEqualTo("Senior Home Lending Advisor, Boca Raton, Florida");
        assertThat(boca.url()).isEqualTo(
                "https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001/job/210707083");
        assertThat(boca.locationRaw()).isEqualTo("Boca Raton, FL, United States; Deerfield Beach, FL, United States");
        assertThat(boca.postedAt()).isEqualTo(Instant.parse("2026-12-03T00:00:00Z"));
        assertThat(boca.extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
        assertThat(r.jobs().get(1).extra(RawJob.Extra.COUNTRY)).isEqualTo("FR"); // Paris internship
    }

    @Test
    void aRegularPollStopsAtAPageOfOldKnownJobs() throws Exception {
        LocalDate old = LocalDate.parse("2026-11-01");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("offset=0,"), 200, page(600, 0, 200, old), null)
                .on((u, b) -> u.toString().contains("offset=200,"), 200, page(600, 200, 200, old), null);
        var known = new HashSet<String>();
        for (int i = 0; i < 600; i++) known.add(String.valueOf(1000 + i));
        var src = syncedSource(SourceType.ORACLE, CONFIG, Instant.parse("2026-12-03T12:00:00Z"));

        var r = (FetchResult.Success) adapter.fetch(src, new FetchContext(http, true, true, details(known, Set.of()), false));

        assertThat(r.complete()).isFalse();
        assertThat(r.jobs()).hasSize(200);
        assertThat(http.count("GET", "offset=200,")).isZero();
    }

    @Test
    void aRegularPollKeepsPagingWhileItFindsNewJobs() throws Exception {
        LocalDate old = LocalDate.parse("2026-11-01");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("offset=0,"), 200, page(400, 0, 200, old), null)
                .on((u, b) -> u.toString().contains("offset=200,"), 200, page(400, 200, 200, old), null);
        var src = syncedSource(SourceType.ORACLE, CONFIG, Instant.parse("2026-12-03T12:00:00Z"));
        // job 1005 is not stored yet: the first page is not "all known"
        var known = new HashSet<String>();
        for (int i = 0; i < 400; i++) if (i != 5) known.add(String.valueOf(1000 + i));

        var r = (FetchResult.Success) adapter.fetch(src, new FetchContext(http, true, true, details(known, Set.of()), false));

        assertThat(r.jobs()).hasSize(400);
        assertThat(r.complete()).isTrue();
    }

    @Test
    void aFullSyncReadsEveryPage() throws Exception {
        LocalDate old = LocalDate.parse("2026-11-01");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("offset=0,"), 200, page(400, 0, 200, old), null)
                .on((u, b) -> u.toString().contains("offset=200,"), 200, page(400, 200, 200, old), null);
        var known = new HashSet<String>();
        for (int i = 0; i < 400; i++) known.add(String.valueOf(1000 + i));
        var src = syncedSource(SourceType.ORACLE, CONFIG, Instant.parse("2026-12-03T12:00:00Z"));

        var r = (FetchResult.Success) adapter.fetch(src, new FetchContext(http, true, true, details(known, Set.of()), true));

        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(400);
    }

    @Test
    void recentJobsNeverStopPagingEvenIfKnown() throws Exception {
        // posted on the day of the last poll: within the 2-day margin, so keep reading
        LocalDate recent = LocalDate.parse("2026-12-03");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("offset=0,"), 200, page(400, 0, 200, recent), null)
                .on((u, b) -> u.toString().contains("offset=200,"), 200, page(400, 200, 200, recent), null);
        var known = new HashSet<String>();
        for (int i = 0; i < 400; i++) known.add(String.valueOf(1000 + i));
        var src = syncedSource(SourceType.ORACLE, CONFIG, Instant.parse("2026-12-03T12:00:00Z"));

        var r = (FetchResult.Success) adapter.fetch(src, new FetchContext(http, true, true, details(known, Set.of()), false));

        assertThat(r.jobs()).hasSize(400);
    }

    /** A page whose search reports the posting-date facet, as Kroger's does. */
    private static String withDateFacet(String page) throws Exception {
        ObjectNode root = (ObjectNode) JSON.readTree(page);
        ArrayNode f = ((ObjectNode) root.path("items").get(0)).putArray("postingDatesFacet");
        f.addObject().put("Id", "7").put("Name", "Less than 7 days").put("TotalCount", 2276);
        f.addObject().put("Id", "30").put("Name", "Less than 30 days").put("TotalCount", 7430);
        f.addObject().put("Id", "31").put("Name", "Greater than 30 days").put("TotalCount", 3235);
        return root.toString();
    }

    @Test
    void aFullSyncPastTheTenThousandCapIsReadAsPostingDateSlices() throws Exception {
        LocalDate d = LocalDate.parse("2026-11-01");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("selectedPostingDatesFacet=30"), 200, page(150, 0, 150, d), null)
                .on((u, b) -> u.toString().contains("selectedPostingDatesFacet=31"), 200, page(120, 500, 120, d), null)
                .on((u, b) -> u.toString().contains("offset=0,"), 200, withDateFacet(page(10_665, 0, 200, d)), null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ORACLE, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(r.jobs()).hasSize(270);
        assertThat(r.complete()).isTrue();
        assertThat(http.count("GET", "selectedPostingDatesFacet=")).isEqualTo(2);
    }

    @Test
    void aFailingDeepPageKeepsWhatWasRead() throws Exception {
        LocalDate d = LocalDate.parse("2026-11-01");
        var http = new RoutedHttp()
                .on((u, b) -> u.toString().contains("offset=0,"), 200, page(600, 0, 200, d), null)
                .on((u, b) -> u.toString().contains("offset=200,"), 503, "", null);

        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ORACLE, CONFIG, null),
                new FetchContext(http, true, true, Details.NONE, true));

        assertThat(r.jobs()).hasSize(200);
        assertThat(r.complete()).isFalse();
    }

    @Test
    void detailAddsDescriptionScheduleAndExactPostingTime() {
        var http = new RoutedHttp()
                .on("recruitingCEJobRequisitions?", 200, fixture("oracle/jpmc_requisitions.json"))
                .on("recruitingCEJobRequisitionDetails", 200, fixture("oracle/jpmc_requisition_detail.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ORACLE, CONFIG, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("210707083")), true));

        assertThat(http.count("GET", "recruitingCEJobRequisitionDetails")).isEqualTo(1);
        assertThat(http.requests.getLast().uri().toString()).contains("finder=ById;Id=%22210707083%22,siteNumber=CX_1001");
        RawJob boca = r.jobs().getFirst();
        assertThat(boca.descriptionHtml()).contains("Senior Home Lending Advisor");
        assertThat(boca.postedAt()).isEqualTo(Instant.parse("2026-12-03T15:50:30Z"));
        assertThat(boca.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("Full time");
        assertThat(boca.extra(RawJob.Extra.DETAIL_PENDING)).isNull();
    }
}
