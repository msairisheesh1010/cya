package com.cya.adapters.workable;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class WorkableAdapterTest {

    private final WorkableAdapter adapter = new WorkableAdapter(JSON);

    @Test
    void oneRequestReturnsEveryJobWithItsDescription() {
        var http = new RoutedHttp().on("/widget/accounts/huggingface", 200, fixture("workable/huggingface_widget.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.WORKABLE, "{\"account\":\"huggingface\"}", null),
                new FetchContext(http, true));

        assertThat(http.requests).hasSize(1);
        assertThat(http.requests.getFirst().uri().toString()).endsWith("/huggingface?details=true");
        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(4);
        RawJob us = r.jobs().get(1);
        assertThat(us.externalId()).isEqualTo("19A136F8E2");
        assertThat(us.title()).isEqualTo("Open-Source Machine Learning Engineer - US Remote");
        assertThat(us.url()).isEqualTo("https://apply.workable.com/j/19A136F8E2");
        assertThat(us.extra(RawJob.Extra.COUNTRY)).isEqualTo("US");
        assertThat(us.extra(RawJob.Extra.WORK_MODE)).isEqualTo("REMOTE");
        assertThat(us.locationRaw()).startsWith("Remote; ");
        assertThat(us.descriptionHtml()).contains("Hugging Face");
        assertThat(us.extra(RawJob.Extra.COMPANY_NAME)).isEqualTo("Hugging Face");
        assertThat(r.jobs().getFirst().extra(RawJob.Extra.COUNTRY)).isEqualTo("FR");
        assertThat(r.jobs().getFirst().postedAt()).isEqualTo(Instant.parse("2026-05-29T00:00:00Z"));
    }

    @Test
    void lightFetchSkipsDescriptions() {
        var http = new RoutedHttp().on("/widget/accounts/", 200, fixture("workable/huggingface_widget.json"));
        adapter.fetch(source(SourceType.WORKABLE, "{\"account\":\"huggingface\"}", null), new FetchContext(http, false, false));
        assertThat(http.requests.getFirst().uri().toString()).doesNotContain("details=true");
    }

    @Test
    void unknownAccountIsAPermanentFailure() {
        var http = new RoutedHttp().on("/widget/accounts/", 404, "{}");
        var r = adapter.fetch(source(SourceType.WORKABLE, "{\"account\":\"nope\"}", null), new FetchContext(http, true));
        assertThat(r).isInstanceOfSatisfying(FetchResult.Failure.class, f -> assertThat(f.retryable()).isFalse());
    }
}
