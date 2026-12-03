package com.cya.adapters.ashby;

import com.cya.adapters.AdapterTestSupport.FakeHttp;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class AshbyAdapterTest {

    private final AshbyAdapter adapter = new AshbyAdapter(JSON);
    private final String body = fixture("ashby/ramp_job_board.json");

    @Test
    void parsesJobsWithAddressAndSalary() {
        var jobs = adapter.parse(body);

        assertThat(jobs).hasSize(4);
        RawJob ny = jobs.getFirst();
        assertThat(ny.externalId()).isEqualTo("34413f8d-26bf-4bbc-8ade-eb309a0e2245");
        assertThat(ny.title()).isEqualTo("Software Engineer, Security, Cloud");
        assertThat(ny.url()).isEqualTo("https://jobs.ashbyhq.com/ramp/34413f8d-26bf-4bbc-8ade-eb309a0e2245");
        assertThat(ny.locationRaw()).startsWith("New York, NY (HQ)");
        assertThat(ny.postedAt()).isEqualTo(Instant.parse("2026-04-07T17:12:35.753Z"));
        assertThat(ny.extra(RawJob.Extra.COUNTRY)).isEqualTo("USA");
        assertThat(ny.extra(RawJob.Extra.REGION)).isEqualTo("NY");
        assertThat(ny.extra(RawJob.Extra.WORK_MODE)).isEqualTo("HYBRID");
        assertThat(ny.extra(RawJob.Extra.SALARY_MIN)).isEqualTo("211400");
        assertThat(ny.extra(RawJob.Extra.SALARY_MAX)).isEqualTo("290600");
        assertThat(ny.extra(RawJob.Extra.SALARY_CURRENCY)).isEqualTo("USD");
        assertThat(ny.extra(RawJob.Extra.SALARY_INTERVAL)).isEqualTo("YEAR");
        assertThat(ny.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("FullTime");
    }

    @Test
    void includesSecondaryLocations() {
        // The NY job is also open in other places; all are kept so the US filter can see them.
        assertThat(adapter.parse(body).getFirst().locationRaw()).contains("; ");
    }

    @Test
    void remoteWorkplace() {
        RawJob remote = adapter.parse(body).get(1);
        assertThat(remote.locationRaw()).startsWith("Remote (US)");
        assertThat(remote.extra(RawJob.Extra.WORK_MODE)).isEqualTo("REMOTE");
    }

    @Test
    void skipsUnlistedPostings() {
        String unlisted = body.replaceFirst("\"isListed\": true", "\"isListed\": false");
        assertThat(adapter.parse(unlisted)).hasSize(3);
    }

    @Test
    void fetchUsesBoardNameWithCompensation() {
        var http = new FakeHttp(200, body, Map.of());
        var result = adapter.fetch(source(SourceType.ASHBY, "{\"boardName\":\"ramp\"}", null),
                new FetchContext(http, true));
        assertThat(http.requests.getFirst().uri().toString())
                .isEqualTo("https://api.ashbyhq.com/posting-api/job-board/ramp?includeCompensation=true");
        assertThat(result).isInstanceOf(FetchResult.Success.class);
    }

    @Test
    void missingConfigThrowsSoWorkerMarksPermanentFailure() {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> adapter.fetch(
                        source(SourceType.ASHBY, "{}", null), new FetchContext(new FakeHttp(200, body, Map.of()), true)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
