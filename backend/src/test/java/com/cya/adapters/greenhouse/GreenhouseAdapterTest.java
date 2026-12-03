package com.cya.adapters.greenhouse;

import com.cya.adapters.AdapterTestSupport.FakeHttp;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class GreenhouseAdapterTest {

    private final GreenhouseAdapter adapter = new GreenhouseAdapter(JSON);
    private final String body = fixture("greenhouse/stripe_jobs.json");

    @Test
    void parsesEveryJobWithCoreFields() {
        var jobs = adapter.parse(body);

        assertThat(jobs).hasSize(5);
        RawJob first = jobs.getFirst();
        assertThat(first.externalId()).isEqualTo("8279850");
        assertThat(first.title()).isEqualTo("Head of Commercial Solutions");
        assertThat(first.url()).isEqualTo("https://stripe.com/jobs/search?gh_jid=8279850");
        assertThat(first.locationRaw()).isEqualTo("South San Francisco, CA");
        assertThat(first.postedAt()).isEqualTo(Instant.parse("2026-11-04T01:37:53Z")); // first_published
        assertThat(first.extra(RawJob.Extra.DEPARTMENT)).isEqualTo("1510 Global Business Services");
    }

    @Test
    void unescapesDoubleEncodedContentToHtml() {
        String html = adapter.parse(body).getFirst().descriptionHtml();
        assertThat(html).startsWith("<").doesNotContain("&lt;");
    }

    @Test
    void exposesOfficesAsLocationFallback() {
        RawJob na = adapter.parse(body).get(1);
        assertThat(na.locationRaw()).isEqualTo("N/A");
        assertThat(na.extra(RawJob.Extra.LOCATION_FALLBACK)).isEqualTo("US");
    }

    @Test
    void fetchBuildsBoardUrlAndReturnsValidators() {
        var http = new FakeHttp(200, body, Map.of("etag", "W/\"abc\""));
        var result = adapter.fetch(source(SourceType.GREENHOUSE, "{\"boardToken\":\"stripe\"}", null),
                new FetchContext(http, true));

        assertThat(http.requests.getFirst().uri().toString())
                .isEqualTo("https://boards-api.greenhouse.io/v1/boards/stripe/jobs?content=true");
        assertThat(http.requests.getFirst().headers()).doesNotContainKey("If-None-Match");
        var success = (FetchResult.Success) result;
        assertThat(success.jobs()).hasSize(5);
        assertThat(success.complete()).isTrue();
        assertThat(success.etag()).isEqualTo("W/\"abc\"");
    }

    @Test
    void sendsIfNoneMatchAndMaps304ToNotModified() {
        var http = new FakeHttp(304, "", Map.of());
        var result = adapter.fetch(source(SourceType.GREENHOUSE, "{\"boardToken\":\"stripe\"}", "W/\"abc\""),
                new FetchContext(http, true));

        assertThat(http.requests.getFirst().headers()).containsEntry("If-None-Match", "W/\"abc\"");
        assertThat(result).isInstanceOf(FetchResult.NotModified.class);
    }

    @Test
    void unconditionalContextOmitsValidators() {
        var http = new FakeHttp(200, body, Map.of());
        adapter.fetch(source(SourceType.GREENHOUSE, "{\"boardToken\":\"stripe\"}", "W/\"abc\""),
                new FetchContext(http, false));
        assertThat(http.requests.getFirst().headers()).isEmpty();
    }

    @Test
    void unknownBoardIsPermanentFailure() {
        var result = adapter.fetch(source(SourceType.GREENHOUSE, "{\"boardToken\":\"nope\"}", null),
                new FetchContext(new FakeHttp(404, "{}", Map.of()), true));
        assertThat(result).isInstanceOfSatisfying(FetchResult.Failure.class, f -> assertThat(f.retryable()).isFalse());
    }

    @Test
    void networkErrorIsRetryableFailure() {
        var result = adapter.fetch(source(SourceType.GREENHOUSE, "{\"boardToken\":\"stripe\"}", null),
                new FetchContext(new FakeHttp(new IOException("connection reset")), true));
        assertThat(result).isInstanceOfSatisfying(FetchResult.Failure.class, f -> assertThat(f.retryable()).isTrue());
    }
}
