package com.cya.adapters.smartrecruiters;

import com.cya.adapters.AdapterTestSupport.RoutedHttp;
import com.cya.adapters.Details;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.RawJob;
import com.cya.adapters.SourceType;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static com.cya.adapters.AdapterTestSupport.JSON;
import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class SmartRecruitersAdapterTest {

    private final SmartRecruitersAdapter adapter = new SmartRecruitersAdapter(JSON);
    private final String config = "{\"companyId\":\"Equinox\"}";

    @Test
    void asksForUsPostingsAndReadsEveryPage() {
        String list = fixture("smartrecruiters/equinox_postings.json"); // totalFound 750, 3 postings recorded
        var http = new RoutedHttp().on("/postings?", 200, list);
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.SMARTRECRUITERS, config, null),
                new FetchContext(http, true, true, Details.NONE, false));

        assertThat(http.requests.getFirst().uri().toString())
                .isEqualTo("https://api.smartrecruiters.com/v1/companies/Equinox/postings?limit=100&offset=0&country=us");
        // order can't be forced, so paging continues past page 1; it stops once a page adds nothing new
        assertThat(http.count("GET", "offset=100")).isEqualTo(1);
        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(3);
        RawJob j = r.jobs().getFirst();
        assertThat(j.externalId()).isEqualTo("744000165120059");
        assertThat(j.title()).isEqualTo("Dual-Licensed Spa Therapists, Anthem Row");
        assertThat(j.url()).isEqualTo("https://jobs.smartrecruiters.com/Equinox/744000165120059");
        assertThat(j.locationRaw()).isEqualTo("Washington, DC, United States");
        assertThat(j.extra(RawJob.Extra.COUNTRY)).isEqualTo("us");
        assertThat(j.extra(RawJob.Extra.REGION)).isEqualTo("DC");
        assertThat(j.extra(RawJob.Extra.EMPLOYMENT_TYPE)).isEqualTo("Full-time");
        assertThat(j.postedAt()).isEqualTo(Instant.parse("2026-12-03T19:53:30.001Z"));
        assertThat(j.extra(RawJob.Extra.DETAIL_PENDING)).isEqualTo("true");
    }

    @Test
    void detailAddsTheJobAd() {
        var http = new RoutedHttp()
                .on("/postings?", 200, fixture("smartrecruiters/equinox_postings.json"))
                .on("/postings/744000165120059", 200, fixture("smartrecruiters/equinox_posting_detail.json"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.SMARTRECRUITERS, config, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("744000165120059")), false));

        RawJob j = r.jobs().getFirst();
        assertThat(j.descriptionHtml()).contains("Equinox");
        assertThat(j.url()).startsWith("https://jobs.smartrecruiters.com/Equinox/744000165120059-");
        assertThat(http.count("GET", "/postings/")).isEqualTo(1);
    }
}
