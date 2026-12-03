package com.cya.pipeline;

import com.cya.adapters.RawJob;
import org.junit.jupiter.api.Test;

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
        assertThat(j.sourceHints()).containsEntry(RawJob.Extra.WORK_MODE, "HYBRID");
        assertThat(j.descriptionText()).isEqualTo("Hello");
        assertThat(j.classification()).isNull(); // the pipeline classifies
    }

    @Test
    void missingIdFallsBackToUrlHash() {
        var j = normalizer.normalize(raw(null, "Engineer", "https://x.com/jobs/1", "Remote", null, Map.of()));
        assertThat(j.externalId()).isEqualTo("url:" + j.urlHash());
        assertThat(j.locationRemote()).isTrue();
    }

    @Test
    void structuredHintsAndSalaryTextAreKeptButNotTheCompanyName() {
        var raw = new RawJob("1", "Engineer", "https://x.com/1", "New York, NY", null, null, "$150K – $200K",
                Map.of(RawJob.Extra.SALARY_MIN, "211400", RawJob.Extra.SALARY_INTERVAL, "YEAR",
                        RawJob.Extra.EMPLOYMENT_TYPE, "Full-time", RawJob.Extra.COMPANY_NAME, "Acme"));
        var j = normalizer.normalize(raw);
        assertThat(j.sourceHints()).containsOnlyKeys(RawJob.Extra.SALARY_MIN, RawJob.Extra.SALARY_INTERVAL,
                RawJob.Extra.EMPLOYMENT_TYPE, RawJob.Extra.SALARY_TEXT);
        assertThat(j.sourceHints()).containsEntry(RawJob.Extra.SALARY_TEXT, "$150K – $200K");
    }

    @Test
    void contentHashFormulaIsUnchangedSincePhase1() {
        // Stored rows keep matching: same inputs, same hash as before classification existed.
        var j = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "NYC", "<p>a</p>", Map.of(
                RawJob.Extra.SALARY_MIN, "100", RawJob.Extra.SALARY_INTERVAL, "HOUR")));
        assertThat(j.contentHash()).isEqualTo(Normalizer.sha256(String.join("\u0001",
                "Engineer", "https://x.com/1", "NYC", "a", "", "")));
    }

    @Test
    void contentHashIsStableAndSensitiveToChanges() {
        var a = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        var b = normalizer.normalize(raw("1", "Engineer", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        var c = normalizer.normalize(raw("1", "Engineer II", "https://x.com/1", "NYC", "<p>a</p>", Map.of()));
        assertThat(a.contentHash()).isEqualTo(b.contentHash()).isNotEqualTo(c.contentHash());
    }
}
