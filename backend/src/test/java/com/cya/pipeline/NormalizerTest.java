package com.cya.pipeline;

import com.cya.adapters.RawJob;
import com.cya.pipeline.NormalizedJob.WorkMode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class NormalizerTest {

    private final Normalizer normalizer = new Normalizer(new LocationParser());

    private static RawJob raw(String id, String title, String url, String location, String html,
                              Map<String, String> extra) {
        return new RawJob(id, title, url, location, html, null, null, extra);
    }

    @Test
    void htmlBecomesReadableText() {
        String text = Normalizer.htmlToText(
                "<h2>About</h2><p>We&nbsp;build &amp; ship.</p><ul><li>Java</li><li>Go</li></ul><p>Line<br>break</p>");
        assertThat(text).isEqualTo("About\n\nWe build & ship.\n\n• Java\n• Go\n\nLine\nbreak");
    }

    @Test
    void blankHtmlIsNull() {
        assertThat(Normalizer.htmlToText("  ")).isNull();
        assertThat(Normalizer.htmlToText("<p> </p>")).isNull();
    }

    @Test
    void canonicalUrlDropsTrackingAndFragmentButKeepsJobId() {
        assertThat(Normalizer.canonicalUrl("HTTPS://Stripe.com/jobs/search?gh_jid=123&utm_source=x&gh_src=abc#apply"))
                .isEqualTo("https://stripe.com/jobs/search?gh_jid=123");
        assertThat(Normalizer.canonicalUrl("https://jobs.lever.co/x/1?lever-source=linkedin"))
                .isEqualTo("https://jobs.lever.co/x/1");
    }

    @Test
    void normalizesAJob() {
        var j = normalizer.normalize(raw(" 42 ", "  Senior   Backend Engineer ", "https://x.com/jobs/42?utm_medium=a",
                "Austin, TX", "<p>Hello</p>", Map.of(RawJob.Extra.WORK_MODE, "HYBRID")));
        assertThat(j.externalId()).isEqualTo("42");
        assertThat(j.title()).isEqualTo("Senior Backend Engineer");
        assertThat(j.url()).isEqualTo("https://x.com/jobs/42");
        assertThat(j.us()).isTrue();
        assertThat(j.city()).isEqualTo("Austin");
        assertThat(j.state()).isEqualTo("TX");
        assertThat(j.workMode()).isEqualTo(WorkMode.HYBRID);
        assertThat(j.descriptionText()).isEqualTo("Hello");
    }

    @Test
    void missingIdFallsBackToUrlHash() {
        var j = normalizer.normalize(raw(null, "Engineer", "https://x.com/jobs/1", "Remote", null, Map.of()));
        assertThat(j.externalId()).isEqualTo("url:" + j.urlHash());
        assertThat(j.workMode()).isEqualTo(WorkMode.REMOTE);
    }

    @Test
    void yearlyStructuredSalaryIsKept() {
        var j = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "New York, NY", null, Map.of(
                RawJob.Extra.SALARY_MIN, "211400", RawJob.Extra.SALARY_MAX, "290600",
                RawJob.Extra.SALARY_CURRENCY, "USD", RawJob.Extra.SALARY_INTERVAL, "YEAR")));
        assertThat(j.salaryMin()).isEqualByComparingTo(new BigDecimal("211400"));
        assertThat(j.salaryMax()).isEqualByComparingTo(new BigDecimal("290600"));
        assertThat(j.salaryCurrency()).isEqualTo("USD");
    }

    @Test
    void hourlySalaryIsIgnoredForNow() {
        var j = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "New York, NY", null, Map.of(
                RawJob.Extra.SALARY_MIN, "50", RawJob.Extra.SALARY_INTERVAL, "HOUR")));
        assertThat(j.salaryMin()).isNull();
        assertThat(j.salaryCurrency()).isNull();
    }

    @Test
    void contentHashIsStableAndSensitiveToChanges() {
        var a = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        var b = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        var c = normalizer.normalize(raw("1", "Engineer II", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        assertThat(a.contentHash()).isEqualTo(b.contentHash()).isNotEqualTo(c.contentHash());
    }
}
