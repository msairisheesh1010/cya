package com.cya.discovery;

import com.cya.discovery.PlatformSignals.Signal;
import com.cya.discovery.PlatformSignals.Where;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static com.cya.adapters.AdapterTestSupport.fixture;
import static org.assertj.core.api.Assertions.assertThat;

class PlatformSignalsTest {

    private static Signal only(String url) {
        List<Signal> s = PlatformSignals.fromUrl(url, Where.INPUT_URL);
        assertThat(s).as(url).hasSize(1);
        return s.getFirst();
    }

    @Test
    void workdayUrlsGiveHostTenantAndSite() {
        assertThat(only("https://capitalone.wd12.myworkdayjobs.com/Capital_One/job/Richmond-VA/X_R1").config())
                .isEqualTo(Map.of("host", "capitalone.wd12.myworkdayjobs.com", "tenant", "capitalone", "site", "Capital_One"));
        // a locale segment before the site
        assertThat(only("https://Walmart.wd5.myworkdayjobs.com/en-US/WalmartExternal").config())
                .containsEntry("tenant", "walmart").containsEntry("site", "WalmartExternal");
        // the JSON API, as seen in a browser's network requests
        assertThat(only("https://att.wd1.myworkdayjobs.com/wday/cxs/att/ATTGeneral/jobs").config())
                .containsEntry("site", "ATTGeneral");
        assertThat(only("https://wd1.myworkdaysite.com/recruiting/acme/External").config())
                .isEqualTo(Map.of("host", "wd1.myworkdaysite.com", "tenant", "acme", "site", "External"));
        // the bare host names the platform but not the site
        Signal bare = only("https://acme.wd5.myworkdayjobs.com/");
        assertThat(bare.platform()).isEqualTo(Platform.WORKDAY);
        assertThat(bare.config()).isNull();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001/jobs | ORACLE | siteNumber=CX_1001",
            "https://uscareers-acuren.icims.com/jobs/search?ss=1 | ICIMS | host=uscareers-acuren.icims.com",
            "https://jobs.smartrecruiters.com/Equinox/744000 | SMARTRECRUITERS | companyId=Equinox",
            "https://api.smartrecruiters.com/v1/companies/Visa/postings | SMARTRECRUITERS | companyId=Visa",
            "https://jobs.jobvite.com/nutanix/jobs | JOBVITE | company=nutanix",
            "https://apply.workable.com/huggingface/ | WORKABLE | account=huggingface",
            "https://zendesk.bamboohr.com/careers | BAMBOOHR | subdomain=zendesk",
            "https://boards.greenhouse.io/embed/job_board?for=stripe | GREENHOUSE | boardToken=stripe",
            "https://job-boards.greenhouse.io/anthropic/jobs/1 | GREENHOUSE | boardToken=anthropic",
            "https://jobs.lever.co/palantir/abc | LEVER | site=palantir",
            "https://jobs.ashbyhq.com/ramp | ASHBY | boardName=ramp",
    })
    void urlsOfPollablePlatformsCarryTheirIdentifiers(String url, Platform platform, String kv) {
        Signal s = only(url);
        assertThat(s.platform()).isEqualTo(platform);
        String[] p = kv.split("=");
        assertThat(s.config()).containsEntry(p[0], p[1]);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "https://chp.tbe.taleo.net/chp04/ats/careers/v2/searchResults?org=ACME | TALEO",
            "https://cdn.phenompeople.com/CareerConnectResources/x.js | PHENOM",
            "https://acme.eightfold.ai/careers | EIGHTFOLD",
            "https://acme.avature.net/careers | AVATURE",
            "https://recruiting.ultipro.com/ACM1000ACME/JobBoard/abc | UKG",
            "https://workforcenow.adp.com/mascsr/default/mdf/recruitment/recruitment.html?cid=x | ADP",
            "https://jobs.dayforcehcm.com/en-US/acme/CANDIDATEPORTAL | DAYFORCE",
            "https://recruiting.paylocity.com/recruiting/jobs/All/abc | PAYLOCITY",
            "https://career4.successfactors.com/career?company=acme | SUCCESSFACTORS",
    })
    void detectOnlyPlatforms(String url, Platform platform) {
        Signal s = only(url);
        assertThat(s.platform()).isEqualTo(platform);
        assertThat(s.config()).isNull();
    }

    @Test
    void platformInfrastructureIsNotATenant() {
        assertThat(PlatformSignals.fromUrl("https://cdn02.icims.com/a/images.icims.com/x.png", Where.LINK))
                .allMatch(s -> s.config() == null);
        assertThat(PlatformSignals.fromUrl("https://www.bamboohr.com/pricing", Where.LINK)).allMatch(s -> s.config() == null);
        assertThat(PlatformSignals.fromUrl("https://www.jobvite.com/support/", Where.LINK)).isEmpty();
        // a platform URL inside a tracking link's query string is not where the link goes
        assertThat(PlatformSignals.fromUrl("https://t.co/r?u=https://acme.wd5.myworkdayjobs.com/Ext", Where.LINK)).isEmpty();
    }

    @Test
    void successFactorsRmkIsRecognizedFromItsBundlesOnTheCompanyDomain() {
        var s = PlatformSignals.fromPage(URI.create("https://careers.underarmour.com/job/Baltimore-SWE/1/"),
                fixture("successfactors/underarmour_job.html"));
        assertThat(s).anySatisfy(sig -> {
            assertThat(sig.platform()).isEqualTo(Platform.SUCCESSFACTORS);
            assertThat(sig.config()).isEqualTo(Map.of("baseUrl", "https://careers.underarmour.com"));
        });
    }

    @Test
    void icimsPageNamesItsTenant() {
        var s = PlatformSignals.fromPage(URI.create("https://uscareers-acuren.icims.com/jobs/search?ss=1&in_iframe=1"),
                fixture("icims/acuren_search.html"));
        var c = PlatformFingerprinter.choose(s);
        assertThat(c.platform()).isEqualTo(Platform.ICIMS);
        assertThat(c.config()).isEqualTo(Map.of("host", "uscareers-acuren.icims.com"));
    }

    @Test
    void jobvitePageNamesItsCompany() {
        var c = PlatformFingerprinter.choose(PlatformSignals.fromPage(URI.create("https://jobs.jobvite.com/nutanix/jobs"),
                fixture("jobvite/nutanix_jobs.html")));
        assertThat(c.platform()).isEqualTo(Platform.JOBVITE);
        assertThat(c.config()).isEqualTo(Map.of("company", "nutanix"));
    }

    @Test
    void corporatePageSignals() {
        String html = """
                <html><head>
                  <script src="https://cdn.phenompeople.com/CareerConnectResources/pcs/common/phApp.min.js"></script>
                  <script>window.cfg = {"applyUrl":"https:\\/\\/acme.wd5.myworkdayjobs.com\\/en-US\\/AcmeCareers\\/job\\/x"}</script>
                </head><body>
                  <iframe src="https://acme.icims.com/jobs/intro?in_iframe=1"></iframe>
                  <a href="https://boards.greenhouse.io/acme">Jobs</a>
                  <form action="https://jobs.jobvite.com/acme/search"></form>
                </body></html>""";
        var s = PlatformSignals.fromPage(URI.create("https://careers.acme.com/"), html);
        assertThat(s).extracting(Signal::platform).contains(Platform.PHENOM, Platform.WORKDAY, Platform.ICIMS,
                Platform.GREENHOUSE, Platform.JOBVITE);
        assertThat(s).filteredOn(x -> x.platform() == Platform.WORKDAY).first()
                .satisfies(x -> assertThat(x.config()).containsEntry("site", "AcmeCareers"));
        assertThat(s).filteredOn(x -> x.platform() == Platform.ICIMS).extracting(Signal::where).contains(Where.IFRAME);
    }

    @Test
    void oracleOnAVanityDomainNamesItsApiHost() {
        // recorded markup of www.krogerfamilycareers.com/en/sites/CX_2001 (trimmed)
        String html = """
                <html><body><div id="app" data-base-href="/en/sites/CX_2001"
                  data-apibaseurl="https://eluq.fa.us2.oraclecloud.com:443"
                  data-fahosturl="https://eluq.fa.us2.oraclecloud.com:443"></div>
                <link rel="icon" href="https://eluq.fa.us2.oraclecloud.com:443/hcmRestApi/CandidateExperience/siteFavicon/f.png?siteNumber=CX_2001">
                </body></html>""";
        var c = PlatformFingerprinter.choose(PlatformSignals.fromPage(
                URI.create("https://www.krogerfamilycareers.com/en/sites/CX_2001"), html));
        assertThat(c.platform()).isEqualTo(Platform.ORACLE);
        assertThat(c.config()).isEqualTo(Map.of("host", "eluq.fa.us2.oraclecloud.com", "siteNumber", "CX_2001"));
    }

    @Test
    void jobSearchLinksAreFoundByTheirText() {
        String html = """
                <a href="/about">About us</a><a href="https://careers.acme.com/search">Search all jobs</a>
                <a href="/students" aria-label="Explore opportunities">Students</a>
                <a href="/jobs" title="View open positions">Go</a>""";
        assertThat(PlatformSignals.jobSearchLinks(URI.create("https://www.acme.com/careers"), html, 5))
                .containsExactly("https://careers.acme.com/search", "https://www.acme.com/students", "https://www.acme.com/jobs");
    }

    @Test
    void aWorkdaySiteNamedCareersIsASite() {
        var sig = PlatformSignals.fromUrl("https://pru.wd5.myworkdayjobs.com/Careers", Where.FINAL_URL).getFirst();
        assertThat(sig.config()).containsEntry("tenant", "pru").containsEntry("site", "Careers")
                .containsEntry("host", "pru.wd5.myworkdayjobs.com");
        assertThat(PlatformSignals.fromUrl("https://pru.wd5.myworkdayjobs.com/cdn-cgi/l/email-protection", Where.LINK))
                .allMatch(s -> s.config() == null);
    }
}
