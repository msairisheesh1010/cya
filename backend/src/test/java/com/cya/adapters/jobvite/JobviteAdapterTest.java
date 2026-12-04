package com.cya.adapters.jobvite;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class JobviteAdapterTest {

    private final JobviteAdapter adapter = new JobviteAdapter(new Robots());
    private final String config = "{\"company\":\"nutanix\"}";

    @Test
    void listsEveryJobWithItsLocation() {
        var http = new RoutedHttp().robotsAllowAll().on("/nutanix/jobs", 200, fixture("jobvite/nutanix_jobs.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.JOBVITE, config, null),
                new FetchContext(http, true, true, Details.NONE, false));

        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSizeGreaterThanOrEqualTo(4);
        // the "Featured Jobs" box repeats a few openings; only the table counts
        assertThat(r.jobs()).extracting(RawJob::externalId).doesNotHaveDuplicates();
        RawJob fm = r.jobs().stream().filter(j -> j.externalId().equals("oUQKAfwO")).findFirst().orElseThrow();
        assertThat(fm.title()).isEqualTo("Finance Manager");
        assertThat(fm.url()).isEqualTo("https://jobs.jobvite.com/nutanix/job/oUQKAfwO");
        assertThat(fm.locationRaw()).isEqualTo("San Jose, California");
    }

    @Test
    void detailDescription() {
        var http = new RoutedHttp().robotsAllowAll()
                .on("/nutanix/jobs", 200, fixture("jobvite/nutanix_jobs.html"))
                .on("/nutanix/job/oUQKAfwO", 200, fixture("jobvite/nutanix_job.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.JOBVITE, config, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("oUQKAfwO")), false));
        RawJob j = r.jobs().stream().filter(x -> x.externalId().equals("oUQKAfwO")).findFirst().orElseThrow();
        assertThat(j.descriptionHtml()).isNotBlank();
        assertThat(http.count("GET", "/nutanix/job/")).isEqualTo(1);
    }

    @Test
    void unknownCompanyRedirectsToSupportAndIsAPermanentFailure() {
        var http = new RoutedHttp().robotsAllowAll().on((u, b) -> u.getPath().endsWith("/jobs"), 200, "<html></html>",
                URI.create("https://www.jobvite.com/support/job-seeker-support?invalid=1"));
        var r = adapter.fetch(source(SourceType.JOBVITE, "{\"company\":\"zuora\"}", null), new FetchContext(http, true));
        assertThat(r).isInstanceOfSatisfying(FetchResult.Failure.class, f -> assertThat(f.retryable()).isFalse());
    }
}
