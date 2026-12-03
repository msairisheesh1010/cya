package com.cya.pipeline;

import com.cya.adapters.RawJob;
import com.cya.pipeline.NormalizedJob.WorkMode;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** RawJob -> NormalizedJob: clean title, HTML -> text, canonical URL, location, work mode, salary, hashes. */
@Component
public class Normalizer {

    /** Descriptions beyond this are truncated; enough for search and classification. */
    static final int MAX_DESCRIPTION_CHARS = 50_000;

    private static final Set<String> TRACKING_PARAMS = Set.of(
            "gh_src", "source", "src", "ref", "referrer", "lever-source", "lever-origin", "utm_source",
            "utm_medium", "utm_campaign", "utm_term", "utm_content", "trk", "ashby_jid_source");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n{3,}");
    private static final Pattern SPACES = Pattern.compile("[ \\t\\x0B\\f\\r\\u00A0]+");
    private static final Pattern HYBRID = Pattern.compile("\\bhybrid\\b", Pattern.CASE_INSENSITIVE);

    private final LocationParser locations;

    public Normalizer(LocationParser locations) {
        this.locations = locations;
    }

    public NormalizedJob normalize(RawJob raw) {
        String title = collapse(raw.title());
        String url = canonicalUrl(raw.url());
        String urlHash = sha256(url == null ? "" : url);
        // Fallback dedupe key when a source gives no stable id (CLAUDE.md §8).
        String externalId = raw.externalId() != null && !raw.externalId().isBlank()
                ? raw.externalId().trim() : "url:" + urlHash;
        String description = htmlToText(raw.descriptionHtml());

        var hints = new LocationParser.Hints(raw.extra(RawJob.Extra.COUNTRY), raw.extra(RawJob.Extra.REGION),
                raw.extra(RawJob.Extra.CITY), raw.extra(RawJob.Extra.LOCATION_FALLBACK));
        var loc = locations.parse(raw.locationRaw(), hints);

        BigDecimal salaryMin = null, salaryMax = null;
        String currency = null;
        // Only yearly structured salaries for now; free-text salary parsing is Phase 2 (SalaryParser).
        if ("YEAR".equals(raw.extra(RawJob.Extra.SALARY_INTERVAL))) {
            salaryMin = decimal(raw.extra(RawJob.Extra.SALARY_MIN));
            salaryMax = decimal(raw.extra(RawJob.Extra.SALARY_MAX));
            currency = raw.extra(RawJob.Extra.SALARY_CURRENCY);
            if (salaryMin == null && salaryMax == null) currency = null;
        }

        String contentHash = sha256(String.join("\u0001",
                Objects.toString(title, ""), Objects.toString(url, ""), Objects.toString(raw.locationRaw(), ""),
                Objects.toString(description, ""), Objects.toString(salaryMin, ""), Objects.toString(salaryMax, "")));

        return new NormalizedJob(externalId, title, url, urlHash, description, collapse(raw.locationRaw()),
                loc.city(), loc.state(), loc.country(), loc.us(), loc.confidence(), workMode(raw, loc), salaryMin, salaryMax,
                currency, raw.postedAt(), contentHash);
    }

    static WorkMode workMode(RawJob raw, LocationParser.ParsedLocation loc) {
        String explicit = raw.extra(RawJob.Extra.WORK_MODE);
        if (explicit != null) {
            try {
                return WorkMode.valueOf(explicit);
            } catch (IllegalArgumentException ignored) {
                // fall through to text heuristics
            }
        }
        if (loc.remote()) return WorkMode.REMOTE;
        if (raw.locationRaw() != null && HYBRID.matcher(raw.locationRaw()).find()) return WorkMode.HYBRID;
        return WorkMode.UNKNOWN;
    }

    /** HTML to readable plain text: block elements become line breaks, entities decoded, whitespace tidied. */
    static String htmlToText(String html) {
        if (html == null || html.isBlank()) return null;
        Document doc = Jsoup.parse(html);
        doc.outputSettings().prettyPrint(false);
        doc.select("br").after("\\n");
        // Literal "\\n" markers survive Jsoup's whitespace normalization and become real newlines below.
        for (Element e : doc.select("p, div, li, h1, h2, h3, h4, h5, h6, tr, ul, ol")) {
            switch (e.tagName()) {
                case "li" -> e.prepend("\\n• ");
                case "p", "h1", "h2", "h3", "h4", "h5", "h6" -> e.prepend("\\n\\n");
                default -> e.prepend("\\n");
            }
        }
        String text = doc.text().replace("\\n", "\n");
        text = Stream.of(text.split("\n"))
                .map(line -> SPACES.matcher(line).replaceAll(" ").strip())
                .collect(Collectors.joining("\n"));
        text = BLANK_LINES.matcher(text).replaceAll("\n\n").strip();
        if (text.isEmpty()) return null;
        return text.length() > MAX_DESCRIPTION_CHARS ? text.substring(0, MAX_DESCRIPTION_CHARS) : text;
    }

    /** Lower-case scheme/host, drop fragment and tracking parameters, keep meaningful ones (e.g. gh_jid). */
    static String canonicalUrl(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI u = new URI(url.trim());
            String query = u.getRawQuery();
            if (query != null) {
                query = Stream.of(query.split("&"))
                        .filter(p -> !p.isBlank())
                        .filter(p -> !TRACKING_PARAMS.contains(p.split("=", 2)[0].toLowerCase(Locale.ROOT)))
                        .collect(Collectors.joining("&"));
                if (query.isEmpty()) query = null;
            }
            String scheme = u.getScheme() == null ? "https" : u.getScheme().toLowerCase(Locale.ROOT);
            String host = u.getHost() == null ? null : u.getHost().toLowerCase(Locale.ROOT);
            String path = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
            String port = u.getPort() == -1 ? "" : ":" + u.getPort();
            return scheme + "://" + host + port + path + (query == null ? "" : "?" + query);
        } catch (URISyntaxException e) {
            return url.trim();
        }
    }

    static String sha256(String s) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String collapse(String s) {
        if (s == null) return null;
        String c = SPACES.matcher(s.replace('\n', ' ')).replaceAll(" ").strip();
        return c.isEmpty() ? null : c;
    }

    private static BigDecimal decimal(String s) {
        if (s == null) return null;
        try {
            var d = new BigDecimal(s.trim());
            return d.signum() > 0 ? d : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
