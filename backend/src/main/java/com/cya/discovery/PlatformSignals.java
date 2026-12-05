package com.cya.discovery;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure detection rules: which hiring platform a URL or a page's HTML points to, and the identifiers an adapter
 * needs (Workday host/tenant/site, Oracle host/siteNumber, ...). No I/O, so every rule is unit-tested with
 * recorded pages; {@link PlatformFingerprinter} does the fetching and picks a winner.
 *
 * <p>Where a signal was found sets its weight: the page's own (final) URL is conclusive, an iframe or a script
 * loaded from the platform is strong, a plain link is good (a corporate page whose "Search jobs" button goes to
 * Workday), a string inside inline script is weak.
 */
public final class PlatformSignals {

    public enum Where {
        FINAL_URL(100), INPUT_URL(90), IFRAME(70), SCRIPT_SRC(50), NETWORK(50), FORM(45), LINK(40), INLINE(20);

        public final int weight;

        Where(int weight) {
            this.weight = weight;
        }
    }

    /** @param config adapter config built from the URL, or null if this signal names the platform only */
    public record Signal(Platform platform, Where where, String value, Map<String, String> config) {}

    private record Rule(Platform platform, Pattern pattern, Function<Matcher, Map<String, String>> config) {}

    private static final int I = Pattern.CASE_INSENSITIVE;

    /** Path segments / subdomains that belong to the platform itself, never to a customer. */
    /**
     * Paths on a *.myworkdayjobs.com host that are not a career site. Shorter than NOT_A_TENANT: "Careers", "Jobs"
     * and "External" are common real site names (pru.wd5.myworkdayjobs.com/Careers).
     */
    private static final Set<String> NOT_A_WORKDAY_SITE = Set.of("wday", "cdn-cgi", "email-protection", "assets",
            "static", "favicon.ico", "robots.txt", "sitemap.xml", "oauth", "sso", "auth", "logout", "login");

    private static final Set<String> NOT_A_TENANT = Set.of("www", "api", "cdn", "static", "assets", "help", "support",
            "community", "developer", "developers", "blog", "resources", "marketplace", "status", "login", "app",
            "apply", "careers", "jobs", "embed", "js", "css", "images", "img", "fonts", "__assets__", "oneclick-ui",
            "sr-jobs", "v1", "v0", "posting-api", "job_board", "job_app", "favicon.ico", "robots.txt", "sitemap.xml",
            "wday", "search", "privacy", "terms", "en", "en-us",
            // site infrastructure that shows up in links: Cloudflare email protection, CDNs, auth
            "cdn-cgi", "email-protection", "_next", "static-assets", "oauth", "sso", "auth", "logout");

    private static final Pattern LOCALE = Pattern.compile("[a-z]{2}(-[A-Za-z]{2})?");

    private static final List<Rule> URL_RULES = List.of(
            // Workday's JSON API, as seen in a browser's network calls: /wday/cxs/{tenant}/{site}/jobs
            new Rule(Platform.WORKDAY, Pattern.compile(
                    "https?://([a-z0-9-]+\\.wd\\d+\\.myworkday(?:jobs|site)\\.com)/wday/cxs/([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)", I),
                    m -> cfg("host", m.group(1).toLowerCase(Locale.ROOT), "tenant", m.group(2).toLowerCase(Locale.ROOT),
                            "site", m.group(3))),
            // Workday: https://capitalone.wd12.myworkdayjobs.com/en-US/Capital_One/job/...
            new Rule(Platform.WORKDAY, Pattern.compile(
                    "https?://([a-z0-9-]+)\\.(wd\\d+)\\.myworkdayjobs\\.com/([A-Za-z0-9_-]+)(?:/([A-Za-z0-9_-]+))?(?=$|[/?#])", I),
                    m -> {
                        String site = LOCALE.matcher(m.group(3)).matches() ? m.group(4) : m.group(3);
                        if (site == null || NOT_A_WORKDAY_SITE.contains(site.toLowerCase(Locale.ROOT))) return null;
                        String tenant = m.group(1).toLowerCase(Locale.ROOT);
                        return cfg("host", tenant + "." + m.group(2).toLowerCase(Locale.ROOT) + ".myworkdayjobs.com",
                                "tenant", tenant, "site", site);
                    }),
            // Workday's other domain: https://wd1.myworkdaysite.com/recruiting/{tenant}/{site}
            new Rule(Platform.WORKDAY, Pattern.compile(
                    "https?://((?:[a-z0-9-]+\\.)?wd\\d+\\.myworkdaysite\\.com)/(?:[a-z]{2}-[A-Z]{2}/)?recruiting/([A-Za-z0-9_-]+)/([A-Za-z0-9_-]+)", I),
                    m -> cfg("host", m.group(1).toLowerCase(Locale.ROOT), "tenant", m.group(2).toLowerCase(Locale.ROOT),
                            "site", m.group(3))),
            new Rule(Platform.WORKDAY, Pattern.compile("https?://[a-z0-9.-]*myworkday(?:jobs|site)\\.com", I), m -> null),
            // Oracle Recruiting Cloud: https://jpmc.fa.oraclecloud.com/hcmUI/CandidateExperience/en/sites/CX_1001
            new Rule(Platform.ORACLE, Pattern.compile(
                    "https?://([a-z0-9.-]+\\.oraclecloud\\.com)(?::443)?/hcmUI/CandidateExperience/[a-z]{2}(?:-[A-Za-z]{2})?/sites/([A-Za-z0-9_]+)", I),
                    m -> cfg("host", m.group(1).toLowerCase(Locale.ROOT), "siteNumber", m.group(2))),
            new Rule(Platform.ORACLE, Pattern.compile("https?://[a-z0-9.-]+\\.oraclecloud\\.com(?::443)?/(?:hcmUI/CandidateExperience|hcmUI/CandExpStatic|hcmRestApi/CandidateExperience)", I),
                    m -> null),
            new Rule(Platform.TALEO, Pattern.compile("https?://[a-z0-9.-]+\\.taleo\\.net", I), m -> null),
            // iCIMS: https://uscareers-acuren.icims.com/jobs/...
            new Rule(Platform.ICIMS, Pattern.compile("https?://([a-z0-9-]+)\\.icims\\.com", I),
                    m -> tenant(m.group(1)) ? cfg("host", m.group(1).toLowerCase(Locale.ROOT) + ".icims.com") : null),
            // SuccessFactors classic career site (no RMK front end): detect only
            new Rule(Platform.SUCCESSFACTORS, Pattern.compile("https?://career\\d*\\.successfactors\\.(?:com|eu)/career", I),
                    m -> null),
            new Rule(Platform.SMARTRECRUITERS, Pattern.compile(
                    "https?://(?:jobs|careers)\\.smartrecruiters\\.com/([A-Za-z0-9_-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("companyId", m.group(1)) : null),
            new Rule(Platform.SMARTRECRUITERS, Pattern.compile(
                    "https?://api\\.smartrecruiters\\.com/v1/companies/([A-Za-z0-9_-]+)", I),
                    m -> cfg("companyId", m.group(1))),
            new Rule(Platform.JOBVITE, Pattern.compile("https?://jobs\\.jobvite\\.com/([A-Za-z0-9_-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("company", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.JOBVITE, Pattern.compile("https?://(?:app|hire)\\.jobvite\\.com", I), m -> null),
            new Rule(Platform.WORKABLE, Pattern.compile("https?://apply\\.workable\\.com/(?:api/v\\d+/widget/accounts/)?([A-Za-z0-9_-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("account", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.WORKABLE, Pattern.compile("https?://([a-z0-9-]+)\\.workable\\.com", I),
                    m -> tenant(m.group(1)) ? cfg("account", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.BAMBOOHR, Pattern.compile("https?://([a-z0-9-]+)\\.bamboohr\\.com", I),
                    m -> tenant(m.group(1)) ? cfg("subdomain", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.GREENHOUSE, Pattern.compile(
                    "https?://(?:boards|job-boards)\\.greenhouse\\.io/(?:embed/job_board(?:/js)?\\?for=)?([A-Za-z0-9._-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("boardToken", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.GREENHOUSE, Pattern.compile(
                    "https?://boards-api\\.greenhouse\\.io/v1/boards/([A-Za-z0-9._-]+)", I),
                    m -> cfg("boardToken", m.group(1).toLowerCase(Locale.ROOT))),
            new Rule(Platform.LEVER, Pattern.compile("https?://(?:jobs|api)\\.lever\\.co/(?:v0/postings/)?([A-Za-z0-9._-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("site", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.ASHBY, Pattern.compile(
                    "https?://(?:jobs\\.ashbyhq\\.com|api\\.ashbyhq\\.com/posting-api/job-board)/([A-Za-z0-9._-]+)", I),
                    m -> tenant(m.group(1)) ? cfg("boardName", m.group(1).toLowerCase(Locale.ROOT)) : null),
            new Rule(Platform.PHENOM, Pattern.compile("https?://[a-z0-9.-]*phenompeople\\.com", I), m -> null),
            new Rule(Platform.EIGHTFOLD, Pattern.compile("https?://[a-z0-9.-]*eightfold\\.ai", I), m -> null),
            new Rule(Platform.AVATURE, Pattern.compile("https?://[a-z0-9.-]*avature\\.net", I), m -> null),
            new Rule(Platform.UKG, Pattern.compile("https?://[a-z0-9.-]*(?:ultipro\\.com|ukg\\.net)", I), m -> null),
            new Rule(Platform.ADP, Pattern.compile(
                    "https?://(?:workforcenow|recruiting|myjobs|jobs)\\.adp\\.com", I), m -> null),
            new Rule(Platform.DAYFORCE, Pattern.compile("https?://[a-z0-9.-]*dayforcehcm\\.com", I), m -> null),
            new Rule(Platform.PAYLOCITY, Pattern.compile("https?://recruiting\\.paylocity\\.com", I), m -> null));

    /**
     * Strings inside a page that identify a platform even without a URL to it: front-end bundles and globals of
     * platforms that serve the career site on the company's own domain (Phenom, SuccessFactors RMK, Eightfold).
     */
    private static final List<Map.Entry<Platform, Pattern>> MARKERS = List.of(
            Map.entry(Platform.SUCCESSFACTORS, Pattern.compile("rmkcdn\\.successfactors\\.com|jobs2web\\.com|\\bj2w\\.", I)),
            Map.entry(Platform.PHENOM, Pattern.compile("phenompeople|\\bphApp\\b|cdn\\.phenom", I)),
            Map.entry(Platform.EIGHTFOLD, Pattern.compile("eightfold\\.ai|\"eightfold", I)),
            Map.entry(Platform.AVATURE, Pattern.compile("avature", I)),
            Map.entry(Platform.WORKDAY, Pattern.compile("myworkdayjobs\\.com", I)),
            Map.entry(Platform.ICIMS, Pattern.compile("\\.icims\\.com", I)),
            Map.entry(Platform.TALEO, Pattern.compile("taleo\\.net", I)));

    private static final Pattern ORACLE_HOST = Pattern.compile("https?://([a-z0-9.-]+\\.oraclecloud\\.com)", I);
    private static final Pattern ORACLE_SITE = Pattern.compile("/sites/([A-Za-z0-9_]+)");
    private static final Pattern ORACLE_SITE_PARAM = Pattern.compile("siteNumber=([A-Za-z0-9_]+)");

    /** URLs embedded in inline script/JSON; slashes may be escaped ("https:\/\/acme.wd5.myworkdayjobs.com"). */
    private static final Pattern EMBEDDED_URL = Pattern.compile("https?:(?:\\\\?/){2}[A-Za-z0-9.-]+[^\\s\"'<>()]*");

    private PlatformSignals() {}

    /** Every platform the URL points to, with identifiers when the URL carries them. */
    public static List<Signal> fromUrl(String url, Where where) {
        List<Signal> out = new ArrayList<>();
        if (url == null || url.isBlank()) return out;
        String u = url.trim().replace("\\/", "/");
        for (Rule r : URL_RULES) {
            Matcher m = r.pattern().matcher(u);
            // only a match at the very start: "…?redirect=https://x.icims.com" in a tracking link is not the target
            if (m.lookingAt()) {
                Map<String, String> config = r.config().apply(m);
                out.add(new Signal(r.platform(), where, trim(u), config));
                if (config != null) break; // the identifying rule for this URL wins over its generic sibling
            }
        }
        // keep one signal per platform: the identifying one if any
        return dedupe(out);
    }

    /**
     * Everything the page itself reveals: its URL, iframes, scripts, stylesheets, links, forms and inline
     * markers. A SuccessFactors RMK site is detected from its markers; its config is the page's own origin
     * (the adapter reads {origin}/sitemap.xml).
     */
    public static List<Signal> fromPage(URI pageUrl, String html) {
        List<Signal> out = new ArrayList<>();
        if (pageUrl != null) out.addAll(fromUrl(pageUrl.toString(), Where.FINAL_URL));
        if (html == null || html.isBlank()) return out;
        Document doc = Jsoup.parse(html, pageUrl == null ? "" : pageUrl.toString());

        for (Element e : doc.select("iframe[src], frame[src]")) out.addAll(fromUrl(e.absUrl("src"), Where.IFRAME));
        for (Element e : doc.select("script[src], link[href][rel~=(?i)stylesheet|preload|preconnect|dns-prefetch]")) {
            out.addAll(fromUrl(e.hasAttr("src") ? e.absUrl("src") : e.absUrl("href"), Where.SCRIPT_SRC));
        }
        for (Element e : doc.select("a[href]")) out.addAll(fromUrl(e.absUrl("href"), Where.LINK));
        for (Element e : doc.select("form[action]")) out.addAll(fromUrl(e.absUrl("action"), Where.FORM));
        for (Element e : doc.select("meta[content]")) {
            String c = e.attr("content");
            if (c.startsWith("http")) out.addAll(fromUrl(c, Where.LINK));
        }
        // Oracle Recruiting Cloud on a vanity domain (www.krogerfamilycareers.com/en/sites/CX_2001): the page
        // names the real API host in data-apibaseurl; the site number is in the page path.
        for (Element e : doc.select("[data-apibaseurl]")) {
            String api = e.attr("data-apibaseurl");
            Matcher host = ORACLE_HOST.matcher(api);
            Matcher site = ORACLE_SITE.matcher(pageUrl == null ? "" : pageUrl.getPath());
            if (!site.find()) site = ORACLE_SITE_PARAM.matcher(html);
            if (host.find() && (site.reset().find())) {
                out.add(new Signal(Platform.ORACLE, Where.IFRAME, api,
                        cfg("host", host.group(1).toLowerCase(Locale.ROOT), "siteNumber", site.group(1))));
            }
        }

        StringBuilder inline = new StringBuilder();
        for (Element s : doc.select("script:not([src])")) inline.append(s.data()).append('\n');
        Matcher m = EMBEDDED_URL.matcher(inline);
        while (m.find()) out.addAll(fromUrl(m.group(), Where.INLINE));

        for (var marker : MARKERS) {
            Matcher mm = marker.getValue().matcher(html);
            if (!mm.find()) continue;
            Map<String, String> config = null;
            if (marker.getKey() == Platform.SUCCESSFACTORS && pageUrl != null && pageUrl.getHost() != null
                    && !pageUrl.getHost().toLowerCase(Locale.ROOT).endsWith("successfactors.com")) {
                config = cfg("baseUrl", pageUrl.getScheme() + "://" + pageUrl.getHost().toLowerCase(Locale.ROOT));
            }
            out.add(new Signal(marker.getKey(), Where.INLINE, mm.group(), config));
        }
        return out;
    }

    /** Same-site links that likely lead to the real job search ("Search jobs", "View openings"). */
    public static List<String> jobSearchLinks(URI pageUrl, String html, int max) {
        List<String> out = new ArrayList<>();
        if (html == null || pageUrl == null) return out;
        Document doc = Jsoup.parse(html, pageUrl.toString());
        Pattern text = Pattern.compile(
                "search (all )?(jobs|openings|careers|positions)|(view|see|browse|explore|find) (all |open )?(jobs|openings|positions|roles|opportunities)|"
                        + "(job|current|open) (openings|opportunities|positions)|career opportunities|job search|search and apply", I);
        for (Element a : doc.select("a[href]")) {
            String href = a.absUrl("href");
            if (href.isEmpty() || !href.startsWith("http") || href.equals(pageUrl.toString()) || out.contains(href)) continue;
            String label = (a.text() + " " + a.attr("aria-label") + " " + a.attr("title")).trim();
            if (text.matcher(label).find()) out.add(href);
            if (out.size() >= max) break;
        }
        return out;
    }

    /** Numbered infrastructure hosts: cdn02.icims.com, static1.bamboohr.com, images2... */
    private static final Pattern INFRA = Pattern.compile("(cdn|static|assets|images?|img|media|files|mail|email)\\d*", I);

    private static boolean tenant(String s) {
        return s != null && !s.isBlank() && !NOT_A_TENANT.contains(s.toLowerCase(Locale.ROOT))
                && !INFRA.matcher(s).matches();
    }

    private static Map<String, String> cfg(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    private static String trim(String u) {
        return u.length() <= 300 ? u : u.substring(0, 300);
    }

    private static List<Signal> dedupe(List<Signal> in) {
        Map<Platform, Signal> best = new LinkedHashMap<>();
        for (Signal s : in) {
            Signal prev = best.get(s.platform());
            if (prev == null || (prev.config() == null && s.config() != null)) best.put(s.platform(), s);
        }
        return new ArrayList<>(best.values());
    }
}
