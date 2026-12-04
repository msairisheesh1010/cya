package com.cya.adapters.jobvite;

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
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.cya.adapters.JsonNodes.requiredConfig;

/**
 * Jobvite hosted career pages: {@code jobs.jobvite.com/{company}/jobs}. HTML; robots.txt is checked (jobvite
 * has none today, which allows everything). Config: {@code {"company": "nutanix"}}.
 *
 * <ul>
 *   <li>List: the jobs page lists every opening (table rows, grouped by category) with title and location;
 *       a "next" link is followed when a board pages. The list is complete, so ordering doesn't matter.</li>
 *   <li>An unknown company redirects to jobvite.com's job-seeker support page: reported as a permanent
 *       failure.</li>
 *   <li>Detail: the job page, description in {@code .jv-job-detail-description}.</li>
 * </ul>
 */
@Component
public class JobviteAdapter implements JobSourceAdapter {

    static final String BASE = "https://jobs.jobvite.com";
    static final int MAX_PAGES = 50;

    private final Robots robots;

    public JobviteAdapter(Robots robots) {
        this.robots = robots;
    }

    @Override
    public SourceType type() {
        return SourceType.JOBVITE;
    }

    @Override
    public String apiHost() {
        return "jobs.jobvite.com";
    }

    @Override
    public FetchResult fetch(CompanySource source, FetchContext ctx) {
        String company = URLEncoder.encode(requiredConfig(source.config(), "company"), StandardCharsets.UTF_8);
        return AdapterIo.guard(() -> {
            URI uri = URI.create(BASE + "/" + company + "/jobs");
            if (!robots.allowed(ctx.http(), uri)) return FetchResult.Failure.of("robots.txt disallows " + uri, false);
            var listed = new LinkedHashMap<String, Row>();
            for (int p = 0; p < MAX_PAGES && uri != null; p++) {
                var res = AdapterIo.ok(ctx.http().get(uri, Map.of("Accept", "text/html")));
                if (res.uri() != null && !res.uri().getHost().equals("jobs.jobvite.com")) {
                    return new FetchResult.Failure("no Jobvite board '" + company + "' (redirected to "
                            + res.uri().getHost() + ")", false, 404, null);
                }
                Document doc = Jsoup.parse(res.body(), uri.toString());
                int before = listed.size();
                for (Row r : parseList(doc)) listed.putIfAbsent(r.id(), r);
                Element next = doc.selectFirst("a.jv-pagination-next[href]");
                uri = next == null || listed.size() == before ? null : URI.create(next.absUrl("href"));
            }
            var gate = new AdapterIo.DetailGate();
            var jobs = new ArrayList<RawJob>(listed.size());
            for (Row r : listed.values()) {
                URI page = URI.create(r.url());
                String body = ctx.details().want(r.id(), r.title(), r.signature()) && robots.allowed(ctx.http(), page)
                        ? gate.fetch(() -> ctx.http().get(page, Map.of("Accept", "text/html")))
                        : null;
                jobs.add(r.toRaw(body == null ? null : Jsoup.parse(body, r.url())));
            }
            return new FetchResult.Success(jobs, true, null, null, 200);
        });
    }

    record Row(String id, String title, String url, String location, String signature) {
        RawJob toRaw(Document detail) {
            var extra = new HashMap<String, String>();
            extra.put(RawJob.Extra.LIST_SIGNATURE, signature);
            if (detail == null) {
                extra.put(RawJob.Extra.DETAIL_PENDING, "true");
                return new RawJob(id, title, url, location, null, null, null, extra);
            }
            Element desc = detail.selectFirst(".jv-job-detail-description");
            return new RawJob(id, title, url, location, desc == null ? null : desc.html(), null, null, extra);
        }
    }

    static List<Row> parseList(Document doc) {
        var out = new ArrayList<Row>();
        for (Element tr : doc.select("tr:has(td.jv-job-list-name a[href])")) {
            Element a = tr.selectFirst("td.jv-job-list-name a[href]");
            String href = a.absUrl("href");
            String id = href.substring(href.lastIndexOf('/') + 1);
            String title = a.text().trim();
            Element loc = tr.selectFirst("td.jv-job-list-location");
            // "San Jose,\n California" -> "San Jose, California"
            String location = loc == null ? null : loc.text().replaceAll("\\s+", " ").replace(" ,", ",").trim();
            if (id.isEmpty() || title.isEmpty()) continue;
            out.add(new Row(id, title, href, location == null || location.isEmpty() ? null : location,
                    title + "\u0001" + location));
        }
        return out;
    }
}
