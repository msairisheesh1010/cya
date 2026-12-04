package com.cya.adapters.icims;

import com.cya.adapters.AdapterIo;
import com.cya.adapters.FetchContext;
import com.cya.adapters.FetchResult;
import com.cya.adapters.JobSourceAdapter;
import com.cya.adapters.JsonLd;
import com.cya.adapters.RawJob;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.registry.CompanySource;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.springframework.stereotype.Component;

import com.fasterxml.jackson.databind.JsonNode;
import java.net.URI;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.cya.adapters.JsonNodes.requiredConfig;
import static com.cya.adapters.JsonNodes.text;

/**
 * iCIMS career portals ({@code careers-{company}.icims.com}). HTML only, so robots.txt is checked first.
 * Config: {@code {"host": "uscareers-acuren.icims.com"}}.
 *
 * <ul>
 *   <li>List: {@code /jobs/search?ss=1&in_iframe=1&pr={page}} (the portal's own iframe view), job cards with
 *       title, location ("US-PA-Washington") and position type. Usually 50 per page.</li>
 *   <li><b>Ordering:</b> the default order looks newest first, but no sort parameter is documented or
 *       echoed, so newest-first can't be guaranteed: every poll reads all pages (complete list).</li>
 *   <li>Detail: the job page with {@code in_iframe=1}, which carries schema.org JobPosting JSON-LD
 *       (description, datePosted, structured address, employment type).</li>
 * </ul>
 */
@Component
public class IcimsAdapter implements JobSourceAdapter {

    static final int MAX_PAGES = 200;
    private static final Pattern JOB_ID = Pattern.compile("/jobs/(\\d+)/");
    /** "US-PA-Washington": country-state-city. */
    private static final Pattern COUNTRY_STATE_CITY = Pattern.compile("^([A-Z]{2})-([A-Z]{2})-(.+)$");

    private final ObjectMapper json;
    private final Robots robots;

    public IcimsAdapter(ObjectMapper json, Robots robots) {
        this.json = json;
        this.robots = robots;
    }

    @Override
    public SourceType type() {
        return SourceType.ICIMS;
    }

    @Override
    public String apiHost(JsonNode config) {
        return config == null ? null : text(config, "host");
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String host = requiredConfig(source.config(), "host");
        return AdapterIo.guard(() -> {
            URI first = searchUri(host, 0);
            if (!robots.allowed(ctx.http(), first)) {
                return FetchResult.Failure.of("robots.txt disallows " + first.getPath(), false);
            }
            var listed = new LinkedHashMap<String, Card>();
            for (int p = 0; p < MAX_PAGES; p++) {
                var res = AdapterIo.ok(ctx.http().get(p == 0 ? first : searchUri(host, p), Map.of("Accept", "text/html")));
                List<Card> cards = parseSearch(res.body(), host);
                int before = listed.size();
                for (Card c : cards) listed.putIfAbsent(c.id(), c);
                if (cards.isEmpty() || listed.size() == before) break; // past the last page iCIMS repeats it
            }
            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(listed.size());
            for (Card c : listed.values()) {
                URI detailUri = URI.create(c.url() + (c.url().contains("?") ? "&" : "?") + "in_iframe=1");
                String body = ctx.details().want(c.id(), c.title(), c.signature()) && robots.allowed(ctx.http(), detailUri)
                        ? gate.fetch(() -> ctx.http().get(detailUri, Map.of("Accept", "text/html")))
                        : null;
                jobs.add(c.toRaw(body == null ? null : JsonLd.jobPosting(json, Jsoup.parse(body))));
            }
            return new FetchResult.Success(jobs, true, null, null, 200);
        });
    }

    static URI searchUri(String host, int page) {
        return URI.create("https://" + host + "/jobs/search?ss=1&in_iframe=1&pr=" + page);
    }

    record Card(String id, String title, String url, String location, String country, String region,
                String positionType, String signature) {

        RawJob toRaw(JsonLd.Posting detail) {
            var extra = new HashMap<String, String>();
            extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
            if (country != null) extra.put(RawJob.Extra.COUNTRY, country);
            if (region != null) extra.put(RawJob.Extra.REGION, region);
            if (positionType != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, positionType);
            if (detail == null) {
                extra.put(RawJob.Extra.DETAIL_PENDING, "true");
                return new RawJob(id, title, url, location, null, null, null, extra);
            }
            detail.putHints(extra);
            return new RawJob(id, detail.title() != null ? detail.title() : title, url,
                    detail.location() != null ? detail.location() : location, detail.descriptionHtml(),
                    detail.datePosted(), null, extra);
        }
    }

    static List<Card> parseSearch(String html, String host) {
        Document doc = Jsoup.parse(html, "https://" + host + "/");
        var out = new ArrayList<Card>();
        for (Element item : doc.select(".iCIMS_JobsTable .iCIMS_JobCardItem, .iCIMS_JobsTable .row:has(a.iCIMS_Anchor)")) {
            Element a = item.selectFirst("a.iCIMS_Anchor[href*=/jobs/]");
            if (a == null) continue;
            String href = a.absUrl("href");
            Matcher m = JOB_ID.matcher(href);
            if (!m.find()) continue;
            String url = href.replaceAll("[?&]in_iframe=1", "");
            Element h = a.selectFirst("h3, h2");
            String title = (h != null ? h.text() : a.text()).trim();
            if (title.isEmpty()) continue;
            String rawLocation = locationText(item);
            var locations = new ArrayList<String>();
            String country = null, region = null;
            if (rawLocation != null) {
                for (String part : rawLocation.split("\\s*\\|\\s*")) {
                    Matcher l = COUNTRY_STATE_CITY.matcher(part.trim());
                    if (l.matches()) {
                        locations.add(l.group(3).replace('-', ' ') + ", " + l.group(2) + ", " + l.group(1));
                        if (country == null) {
                            country = l.group(1);
                            region = l.group(2);
                        }
                    } else if (!part.isBlank()) {
                        locations.add(part.trim());
                    }
                }
            }
            String positionType = headerValue(item, "Position Type");
            String location = locations.isEmpty() ? null : String.join("; ", locations);
            String signature = String.join("\u0001", title, String.valueOf(rawLocation), String.valueOf(positionType));
            // Several locations in different countries: let the location text decide, not the first country.
            if (locations.size() > 1) country = region = null;
            out.add(new Card(m.group(1), title, url, location, country, region, positionType, signature));
        }
        return out;
    }

    /** The "Job Locations" field of a card (its label is a screen-reader-only span). */
    private static String locationText(Element item) {
        for (Element label : item.select("span.sr-only.field-label")) {
            if (label.text().toLowerCase().contains("location")) {
                Element value = label.nextElementSibling();
                if (value != null && !value.text().isBlank()) return value.text().trim();
            }
        }
        return null;
    }

    private static String headerValue(Element item, String field) {
        for (Element dt : item.select("dt.iCIMS_JobHeaderField")) {
            if (dt.text().trim().equalsIgnoreCase(field)) {
                Element dd = dt.nextElementSibling();
                return dd == null ? null : dd.text().trim();
            }
        }
        return null;
    }
}
