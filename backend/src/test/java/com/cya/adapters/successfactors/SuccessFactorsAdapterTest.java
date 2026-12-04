package com.cya.adapters.successfactors;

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

import static com.cya.adapters.AdapterTestSupport.details;
import static com.cya.adapters.AdapterTestSupport.fixture;
import static com.cya.adapters.AdapterTestSupport.source;
import static org.assertj.core.api.Assertions.assertThat;

class SuccessFactorsAdapterTest {

    private final SuccessFactorsAdapter adapter = new SuccessFactorsAdapter(new Robots());
    private final String config = "{\"baseUrl\":\"https://careers.underarmour.com/\"}";

    @Test
    void theSitemapIsTheCompleteListInOneRequest() {
        var http = new RoutedHttp().robotsAllowAll().on("/sitemap.xml", 200, fixture("successfactors/underarmour_sitemap.xml"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.SUCCESSFACTORS, config, null),
                new FetchContext(http, true, true, Details.NONE, false));

        assertThat(http.count("GET", "/sitemap.xml")).isEqualTo(1);
        assertThat(r.complete()).isTrue();
        assertThat(r.jobs()).hasSize(4);
        RawJob pooler = r.jobs().getFirst();
        assertThat(pooler.externalId()).isEqualTo("1439865400");
        assertThat(pooler.url()).isEqualTo(
                "https://careers.underarmour.com/job/Pooler-Stock-Keyholder%2C-PT-%289pm-3am%29-GA-31322/1439865400/");
        // state + ZIP at the end of the slug: US, Georgia
        assertThat(pooler.extra(RawJob.Extra.COUNTRY)).isEqualTo("US");
        assertThat(pooler.extra(RawJob.Extra.REGION)).isEqualTo("GA");
        assertThat(pooler.title()).isEqualTo("Pooler Stock Keyholder, PT (9pm 3am)");
        // "León-Sales-Associate,-PT-GUA-37295": not a US state + ZIP
        assertThat(r.jobs().get(1).extra(RawJob.Extra.COUNTRY)).isEqualTo("GUA");
        assertThat(pooler.extra(RawJob.Extra.LIST_SIGNATURE)).endsWith("2026-11-28");
    }

    @Test
    void detailPageMicrodata() {
        var http = new RoutedHttp().robotsAllowAll()
                .on("/sitemap.xml", 200, fixture("successfactors/underarmour_sitemap.xml"))
                .on("/1439865400/", 200, fixture("successfactors/underarmour_job.html"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.SUCCESSFACTORS, config, null),
                new FetchContext(http, true, true, details(Set.of(), Set.of("1439865400")), false));

        RawJob j = r.jobs().getFirst();
        assertThat(j.title()).isEqualTo("Stock Keyholder, PT (9pm-3am)");
        assertThat(j.locationRaw()).isEqualTo("Pooler, GA, US");
        assertThat(j.extra(RawJob.Extra.CITY)).isEqualTo("Pooler");
        assertThat(j.postedAt()).isEqualTo(Instant.parse("2026-11-12T08:00:00Z"));
        assertThat(j.descriptionHtml()).contains("Under Armour");
    }

    @Test
    void followsASitemapIndex() {
        String index = "<?xml version=\"1.0\"?><sitemapindex xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">"
                + "<sitemap><loc>https://careers.underarmour.com/sitemap_jobs_1.xml</loc></sitemap></sitemapindex>";
        var http = new RoutedHttp().robotsAllowAll()
                .on("/sitemap.xml", 200, index)
                .on("/sitemap_jobs_1.xml", 200, fixture("successfactors/underarmour_sitemap.xml"));
        var r = (FetchResult.Success) adapter.fetch(source(SourceType.SUCCESSFACTORS, config, null),
                new FetchContext(http, true, true, Details.NONE, false));
        assertThat(r.jobs()).hasSize(4);
    }
}
