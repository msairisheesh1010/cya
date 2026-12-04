package com.cya.adapters.bamboohr;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class BambooHrAdapterTest {

    private final BambooHrAdapter adapter = new BambooHrAdapter(JSON);
    private final String config = "{\"subdomain\":\"zendesk\"}";

    @Test
    void listsEveryOpeningAndFetchesWantedDetails() {
        var http = new RoutedHttp()
                .on("/careers/list", 200, fixture("bamboohr/zendesk_list.json"))
                .on("/careers/15/detail", 200, fixture("bamboohr/zendesk_detail.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.BAMBOOHR, config, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("15")), false));

        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(4);
        RawJob it = r.jobs().getFirst();
        assertThat(it.title()).isEqualTo("IT Security Engineer");
        assertThat(it.url()).isEqualTo("https://zendesk.bamboohr.com/careers/15");
        assertThat(it.descriptionHtml()).contains("Security Engineer");
        // the list has no country; the detail does
        assertThat(it.extra(RawJob.Extra.COUNTRY)).isEqualTo("United Kingdom");
        assertThat(it.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("Full-Time");
        assertThat(r.jobs().get(1).extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
        assertThat(http.count("GET", "/detail")).isEqualTo(1);
    }

    @Test
    void unknownSubdomainRedirectsToBambooHrAndIsAPermanentFailure() {
        var http = new RoutedHttp().on((u, b) -> true, 200, "<html>BambooHR</html>", URI.create("https://www.bamboohr.com/"));
        var r = adapter.fetch(source(SourceType.BAMBOOHR, "{\"subdomain\":\"nobody\"}", null),
                new FetchContext(http, true, true, Details.NONE, false));
        assertThat(r).isInstanceOfSatisfying(FetchResult.Failure.class, f -> assertThat(f.retryable()).isFalse());
    }
}
