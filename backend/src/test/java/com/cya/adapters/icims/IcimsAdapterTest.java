package com.cya.adapters.icims;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class IcimsAdapterTest {

    private final IcimsAdapter adapter = new IcimsAdapter(JSON, new Robots());
    private final String config = "{\"host\":\"uscareers-acuren.icims.com\"}";

    @Test
    void readsJobCardsPageByPageUntilAPageRepeats() {
        // iCIMS answers a page past the end with the last page again
        var http = new RoutedHttp().robotsAllowAll().on("/jobs/search", 200, fixture("icims/acuren_search.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ICIMS, config, null),
                new FetchContext(http, true, true, Details.NONE, false));

        assertThat(http.count("GET", "/jobs/search")).isEqualTo(2);
        assertThat(http.requests.get(1).uri().toString()).endsWith("/jobs/search?ss=1&in_iframe=1&pr=0");
        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(3);
        RawJob j = r.jobs().get(1);
        assertThat(j.externalId()).isEqualTo("26706");
        assertThat(j.title()).isEqualTo("PAUT Technician");
        assertThat(j.url()).isEqualTo("https://uscareers-acuren.icims.com/jobs/26706/paut-technician/job");
        assertThat(j.locationRaw()).isEqualTo("Washington, PA, US");
        assertThat(j.extra(RawJob.Extra.COUNTRY)).isEqualTo("US");
        assertThat(j.extra(RawJob.Extra.REGION)).isEqualTo("PA");
        assertThat(j.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("Regular Full-Time");
        assertThat(j.extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
    }

    @Test
    void anEmptySearchMeansNoJobs() {
        var http = new RoutedHttp().robotsAllowAll().on("/jobs/search", 200, fixture("icims/acuren_search_empty.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ICIMS, config, null), new FetchContext(http, true));
        assertThat(r.jobs()).isEmpty();
    }

    @Test
    void detailComesFromJsonLd() {
        var http = new RoutedHttp().robotsAllowAll()
                .on("/jobs/search", 200, fixture("icims/acuren_search.html"))
                .on("/jobs/26706/paut-technician/job?in_iframe=1", 200, fixture("icims/acuren_job.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.ICIMS, config, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("26706")), false));

        RawJob j = r.jobs().get(1);
        assertThat(j.descriptionHtml()).contains("PAUT Technician");
        assertThat(j.postedAt()).isEqualTo(Instant.parse("2026-12-03T05:00:00Z"));
        assertThat(j.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("FULL_TIME");
        assertThat(j.locationRaw()).contains("Washington").contains("US");
        assertThat(j.extra(RawJob.Extra.DETAIL_PENDING)).isNull();
    }

    @Test
    void robotsTxtCanForbidTheSearch() {
        var http = new RoutedHttp().on("/robots.txt", 200, "User-agent: *\nDisallow: /jobs/search\n")
                .on("/jobs/search", 200, fixture("icims/acuren_search.html"));
        var r = adapter.fetch(source(SourceType.ICIMS, config, null), new FetchContext(http, true));
        assertThat(r).isInstanceOfSatisfying(FetchResult.Failure.class, f -> {
            assertThat(f.retryable()).isFalse();
            assertThat(f.reason()).contains("robots.txt");
        });
        assertThat(http.count("GET", "/jobs/search")).isZero();
    }
}
