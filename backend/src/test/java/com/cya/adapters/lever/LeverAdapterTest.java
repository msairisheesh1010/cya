package com.cya.adapters.lever;

import com.cya.adapters.AdapterTestSupport.FakeHttp;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class LeverAdapterTest {

    private final LeverAdapter adapter = new LeverAdapter(JSON);
    private final String body = fixture("lever/palantir_postings.json");

    @Test
    void parsesPostings() {
        var jobs = adapter.parse(body);

        assertThat(jobs).hasSize(4);
        RawJob ny = jobs.getFirst();
        assertThat(ny.externalId()).isEqualTo("ab7e3425-81d5-4705-a7b5-cd60c8a45cdb");
        assertThat(ny.title()).isEqualTo("Backend Software Engineer - Application Development");
        assertThat(ny.url()).isEqualTo("https://jobs.lever.co/palantir/ab7e3425-81d5-4705-a7b5-cd60c8a45cdb");
        assertThat(ny.locationRaw()).isEqualTo("New York, NY");
        assertThat(ny.postedAt()).isEqualTo(Instant.ofEpochMilli(1710191082166L));
        assertThat(ny.extra(RawJob.Extra.COUNTRY)).isEqualTo("US");
        assertThat(ny.extra(RawJob.Extra.WORK_MODE)).isEqualTo("HYBRID");
        assertThat(ny.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isNotBlank();
        assertThat(ny.extra(RawJob.Extra.DEPARTMENT)).isEqualTo("Dev");
        assertThat(ny.descriptionHtml()).isNotBlank();
    }

    @Test
    void mapsWorkplaceTypeAndCountry() {
        var jobs = adapter.parse(body);
        assertThat(jobs.get(1).extra(RawJob.Extra.WORK_MODE)).isEqualTo("ONSITE");
        assertThat(jobs.get(2).extra(RawJob.Extra.COUNTRY)).isEqualTo("GB");
    }

    @Test
    void fetchUsesSiteAndHonorsRetryAfter() {
        var http = new FakeHttp(429, "", Map.of("retry-after", "30"));
        var result = adapter.fetch(source(SourceType.LEVER, "{\"site\":\"palantir\"}", null),
                new FetchContext(http, true));

        assertThat(http.requests.getFirst().uri().toString())
                .isEqualTo("https://api.lever.co/v0/postings/palantir?mode=json");
        assertThat(result).isInstanceOfSatisfying(FetchResult.Failure.class, f -> {
            assertThat(f.retryable()).isTrue();
            assertThat(f.retryAfter()).isEqualTo(Duration.ofSeconds(30));
        });
    }

    @Test
    void fetchSuccess() {
        var result = adapter.fetch(source(SourceType.LEVER, "{\"site\":\"palantir\"}", null),
                new FetchContext(new FakeHttp(200, body, Map.of("etag", "W/\"x\"")), true));
        assertThat(result).isInstanceOfSatisfying(FetchResult.Success.class, s -> {
            assertThat(s.jobs()).hasSize(4);
            assertThat(s.etag()).isEqualTo("W/\"x\"");
        });
    }
}
