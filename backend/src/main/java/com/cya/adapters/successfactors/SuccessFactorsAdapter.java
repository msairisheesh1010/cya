package com.cya.adapters.successfactors;

import com.cya.adapters.AdapterIo;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.RawJob;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.registry.CompanySource;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.parser.Parser;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.cya.adapters.JsonNodes.requiredConfig;

/**
 * SAP SuccessFactors Recruiting Marketing ("RMK") career sites, usually on the company's own domain
 * (careers.underarmour.com), recognizable by rmkcdn.successfactors.com assets.
 * Config: {@code {"baseUrl": "https://careers.underarmour.com"}}.
 *
 * <ul>
 *   <li>List: {@code /sitemap.xml}, which RMK generates with every open job ({@code /job/{slug}/{id}/}) and
 *       its {@code lastmod}. One request returns the complete list, so ordering doesn't matter and nothing is
 *       paged. The search pages are avoided: they show 10 jobs per page and RMK's robots.txt usually
 *       disallows search URLs with {@code q=}.</li>
 *   <li>The slug ends in the location, "Pooler-Stock-Keyholder,-PT-GA-31322": a two-letter state and a
 *       five-digit ZIP mean a US job, which is enough for the US filter without the detail.</li>
 *   <li>Detail: the job page, which carries schema.org microdata (title, address, datePosted) and the
 *       description in {@code .jobdescription}. lastmod is part of the list signature, so an edited job is
 *       fetched again.</li>
 * </ul>
 */
@Component
public class SuccessFactorsAdapter implements JobSourceAdapter {

    static final int MAX_CHILD_SITEMAPS = 20;
    private static final Pattern JOB_URL = Pattern.compile("/job/([^/]+)/(\\d+)/?$");
    private static final Pattern US_TAIL = Pattern.compile("^(.*?)-([A-Z]{2})-(\\d{5})$");
    private static final Pattern OTHER_TAIL = Pattern.compile("^(.*?)-([A-Za-z]{2,4})-([A-Z0-9]{3,10})$");
    /** RMK writes datePosted like "Thu Nov 12 08:00:00 UTC 2026". */
    private static final DateTimeFormatter RMK_DATE =
            DateTimeFormatter.ofPattern("EEE MMM d HH:mm:ss zzz yyyy", Locale.ENGLISH);

    private final Robots robots;

    public SuccessFactorsAdapter(Robots robots) {
        this.robots = robots;
    }

    @Override
    public SourceType type() {
        return SourceType.SUCCESSFACTORS;
    }

    @Override
    public String apiHost(JsonNode config) {
        String base = config == null ? null : com.cya.adapters.JsonNodes.text(config, "baseUrl");
        try {
            return base == null ? null : URI.create(base).getHost();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String base = requiredConfig(source.config(), "baseUrl").replaceAll("/+$", "");
        return AdapterIo.guard(() -> {
            URI sitemap = URI.create(base + "/sitemap.xml");
            if (!robots.allowed(ctx.http(), sitemap)) {
                return FetchResult.Failure.of("robots.txt disallows /sitemap.xml", false);
            }
            var listed = new LinkedHashMap<String, Entry>();
            String xml = AdapterIo.ok(ctx.http().get(sitemap, Map.of("Accept", "application/xml"))).body();
            Document doc = Jsoup.parse(xml, "", Parser.xmlParser());
            // A sitemap index: read the child sitemaps that hold jobs.
            List<String> children = doc.select("sitemapindex > sitemap > loc").eachText();
            if (!children.isEmpty()) {
                int read = 0;
                for (String child : children) {
                    if (read++ >= MAX_CHILD_SITEMAPS) break;
                    String body = AdapterIo.ok(ctx.http().get(URI.create(child), Map.of("Accept", "application/xml"))).body();
                    parseSitemap(body, listed);
                }
            } else {
                parseSitemap(xml, listed);
            }
            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(listed.size());
            for (Entry e : listed.values()) {
                URI page = URI.create(e.url());
                String body = ctx.details().want(e.id(), e.title(), e.signature()) && robots.allowed(ctx.http(), page)
                        ? gate.fetch(() -> ctx.http().get(page, Map.of("Accept", "text/html")))
                        : null;
                jobs.add(e.toRaw(body == null ? null : Jsoup.parse(body, e.url())));
            }
            return new FetchResult.Success(jobs, true, null, null, 200);
        });
    }

    record Entry(String id, String url, String title, String location, String country, String region,
                 String signature) {

        RawJob toRaw(Document page) {
            var extra = new HashMap<String, String>();
            extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
            if (country != null) extra.put(RawJob.Extra.COUNTRY, country);
            if (region != null) extra.put(RawJob.Extra.REGION, region);
            if (page == null) {
                extra.put(RawJob.Extra.DETAIL_PENDING, "true");
                return new RawJob(id, title, url, location, null, null, null, extra);
            }
            String t = text(page.selectFirst("[itemprop=title]"));
            var locations = new ArrayList<String>();
            String firstCountry = null, firstRegion = null, firstCity = null;
            for (Element addr : page.select("[itemprop=jobLocation] [itemprop=address]")) {
                String city = meta(addr, "addressLocality"), reg = meta(addr, "addressRegion");
                String cc = meta(addr, "addressCountry");
                var parts = new ArrayList<String>();
                for (String s : new String[]{city, reg, cc}) if (s != null && !s.isBlank()) parts.add(s);
                String l = String.join(", ", parts);
                if (!l.isEmpty() && !locations.contains(l)) locations.add(l);
                if (firstCountry == null) {
                    firstCountry = cc;
                    firstRegion = reg;
                    firstCity = city;
                }
            }
            if (locations.size() == 1) {
                if (firstCountry != null) extra.put(RawJob.Extra.COUNTRY, firstCountry);
                if (firstRegion != null) extra.put(RawJob.Extra.REGION, firstRegion);
                if (firstCity != null) extra.put(RawJob.Extra.CITY, firstCity);
            } else if (locations.size() > 1) {
                extra.remove(RawJob.Extra.COUNTRY);
                extra.remove(RawJob.Extra.REGION);
            }
            Element desc = page.selectFirst(".jobdescription, [itemprop=description]");
            Element posted = page.selectFirst("meta[itemprop=datePosted]");
            return new RawJob(id, t != null ? t : title, url,
                    locations.isEmpty() ? location : String.join("; ", locations),
                    desc == null ? null : desc.html(), posted == null ? null : rmkDate(posted.attr("content")),
                    null, extra);
        }
    }

    static void parseSitemap(String xml, Map<String, Entry> out) {
        Document doc = Jsoup.parse(xml, "", Parser.xmlParser());
        for (Element u : doc.select("urlset > url")) {
            Element loc = u.selectFirst("loc");
            if (loc == null) continue;
            String url = loc.text().trim();
            Matcher m = JOB_URL.matcher(url);
            if (!m.find()) continue;
            Element lastmod = u.selectFirst("lastmod");
            Entry e = entry(m.group(2), url, URLDecoder.decode(m.group(1), StandardCharsets.UTF_8),
                    lastmod == null ? "" : lastmod.text().trim());
            out.putIfAbsent(e.id(), e);
        }
    }

    /**
     * Title and location from the slug alone. "Pooler-Stock-Keyholder,-PT-(9pm-3am)-GA-31322" ends in a US state
     * and ZIP: US, region GA. "León-Sales-Associate,-PT-GUA-37295" ends in something else: not US. The city is
     * glued to the front of the title, so the title is only a placeholder until the detail is fetched.
     */
    static Entry entry(String id, String url, String slug, String lastmod) {
        String signature = url + "\u0001" + lastmod;
        Matcher us = US_TAIL.matcher(slug);
        if (us.matches()) {
            return new Entry(id, url, us.group(1).replace('-', ' ').trim(), us.group(2) + ", US", "US", us.group(2),
                    signature);
        }
        Matcher other = OTHER_TAIL.matcher(slug);
        if (other.matches()) {
            return new Entry(id, url, other.group(1).replace('-', ' ').trim(), other.group(2) + " " + other.group(3),
                    other.group(2), null, signature);
        }
        return new Entry(id, url, slug.replace('-', ' ').trim(), null, null, null, signature);
    }

    private static String meta(Element scope, String prop) {
        Element m = scope.selectFirst("meta[itemprop=" + prop + "]");
        if (m != null) return blankToNull(m.attr("content"));
        Element e = scope.selectFirst("[itemprop=" + prop + "]");
        return e == null ? null : blankToNull(e.text());
    }

    private static String text(Element e) {
        return e == null ? null : blankToNull(e.text());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    static Instant rmkDate(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return ZonedDateTime.parse(s.trim(), RMK_DATE).toInstant();
        } catch (RuntimeException e) {
            return com.cya.adapters.JsonNodes.isoInstant(s.trim());
        }
    }
}
