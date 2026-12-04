package com.cya.discovery;

import com.cya.adapters.HttpFetcher;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.discovery.PlatformSignals.Signal;
import com.cya.discovery.PlatformSignals.Where;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.RateLimitedHttp;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Given any careers URL, finds the hiring platform behind it and the identifiers its adapter needs
 * (CLAUDE.md §6 step 1). Steps, each only if the previous ones found nothing pollable:
 * <ol>
 *   <li>the URL itself (a pasted myworkdayjobs.com link is conclusive; no request needed);</li>
 *   <li>the page, after redirects: final URL, iframes, script/stylesheet sources, links, forms, inline config
 *       and platform markers ({@link PlatformSignals});</li>
 *   <li>up to two same-site "Search jobs" links from that page (corporate page → job search);</li>
 *   <li>a headless browser load, reading every network request the page makes (client-rendered sites).</li>
 * </ol>
 * robots.txt is honored for the HTML pages; all requests go through the host and platform rate limits.
 */
@Component
public class PlatformFingerprinter {

    private static final Logger log = LoggerFactory.getLogger(PlatformFingerprinter.class);

    public enum Confidence { HIGH, MEDIUM, LOW }

    public enum Status { RESOLVED, UNSUPPORTED, UNRESOLVED }

    public record Evidence(Platform platform, Where where, String value) {}

    /**
     * @param platform   best platform found, or null
     * @param sourceType its adapter, or null if the platform has none or no identifiers were found
     * @param config     adapter config (null unless RESOLVED)
     */
    public record Detection(String inputUrl, String finalUrl, Status status, Platform platform, SourceType sourceType,
                            Map<String, String> config, Confidence confidence, List<Evidence> evidence,
                            List<String> notes, boolean usedBrowser) {}

    /** Result of scoring the signals; pure, so it is tested directly. */
    record Choice(Platform platform, Map<String, String> config, int score) {}

    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final Robots robots;
    private final BrowserCapture browser;
    private final boolean browserEnabled;

    public PlatformFingerprinter(HttpFetcher http, HostRateLimiter rateLimiter, Robots robots, BrowserCapture browser,
                                 @Value("${cya.discovery.browser-fallback:true}") boolean browserEnabled) {
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.robots = robots;
        this.browser = browser;
        this.browserEnabled = browserEnabled;
    }

    public Detection detect(String rawUrl, boolean allowBrowser) {
        URI input = normalize(rawUrl);
        List<Signal> signals = new ArrayList<>(PlatformSignals.fromUrl(input.toString(), Where.INPUT_URL));
        List<String> notes = new ArrayList<>();
        URI finalUrl = input;
        boolean usedBrowser = false;
        var limited = new RateLimitedHttp(http, rateLimiter);

        if (!pollable(choose(signals))) {
            try {
                Page page = fetch(limited, input, notes);
                if (page != null) {
                    finalUrl = page.url();
                    signals.addAll(PlatformSignals.fromPage(page.url(), page.html()));
                    if (!pollable(choose(signals))) {
                        for (String link : PlatformSignals.jobSearchLinks(page.url(), page.html(), 4)) {
                            URI next = URI.create(link);
                            if (!sameSite(page.url(), next)) continue;
                            Page hop = fetch(limited, next, notes);
                            if (hop == null) continue;
                            notes.add("followed job search link " + link);
                            signals.addAll(PlatformSignals.fromPage(hop.url(), hop.html()));
                            if (pollable(choose(signals))) break;
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                notes.add("interrupted");
            } catch (Exception e) {
                notes.add("fetch failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        if (!pollable(choose(signals)) && allowBrowser && browserEnabled && !notes.contains(ROBOTS_NOTE)) {
            try {
                var cap = browser.capture(finalUrl);
                usedBrowser = true;
                notes.add("headless browser: " + cap.requests().size() + " network requests");
                signals.addAll(PlatformSignals.fromPage(cap.finalUrl(), cap.html()));
                for (String req : cap.requests()) signals.addAll(PlatformSignals.fromUrl(req, Where.NETWORK));
                if (cap.finalUrl() != null) finalUrl = cap.finalUrl();
            } catch (Exception e) {
                log.warn("browser fallback failed url={} error={}", finalUrl, e.toString());
                notes.add("headless browser failed: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }

        Choice c = choose(signals);
        List<Evidence> evidence = evidence(signals);
        if (c == null) {
            return new Detection(rawUrl, finalUrl.toString(), Status.UNRESOLVED, null, null, null, null, evidence,
                    notes, usedBrowser);
        }
        Confidence confidence = c.score() >= 90 ? Confidence.HIGH : c.score() >= 40 ? Confidence.MEDIUM : Confidence.LOW;
        boolean ok = pollable(c);
        if (!ok && c.platform().sourceType() != null) notes.add(c.platform().label()
                + " detected, but the page did not reveal the identifiers its adapter needs");
        return new Detection(rawUrl, finalUrl.toString(), ok ? Status.RESOLVED : Status.UNSUPPORTED, c.platform(),
                ok ? c.platform().sourceType() : null, ok ? c.config() : null, confidence, evidence, notes, usedBrowser);
    }

    // ------------------------------------------------------------------ scoring

    /**
     * Scores each platform by its strongest signal (+5 per extra signal, capped at +20). A pollable platform
     * (adapter + identifiers) wins if it is at least link-strength or the top platform overall: a corporate
     * page served by Phenom whose apply buttons go to Workday is polled through Workday.
     */
    static Choice choose(List<Signal> signals) {
        Map<Platform, List<Signal>> by = new LinkedHashMap<>();
        for (Signal s : signals) by.computeIfAbsent(s.platform(), p -> new ArrayList<>()).add(s);
        if (by.isEmpty()) return null;

        List<Choice> all = new ArrayList<>();
        by.forEach((p, list) -> {
            int max = list.stream().mapToInt(s -> s.where().weight).max().orElse(0);
            int score = max + Math.min(20, 5 * (list.size() - 1));
            all.add(new Choice(p, p.sourceType() == null ? null : bestConfig(list), score));
        });
        all.sort(Comparator.comparingInt(Choice::score).reversed());
        Choice top = all.getFirst();
        Choice bestPollable = all.stream().filter(PlatformFingerprinter::pollable).findFirst().orElse(null);
        if (bestPollable != null && (bestPollable == top || bestPollable.score() >= Where.LINK.weight)) return bestPollable;
        return top;
    }

    static boolean pollable(Choice c) {
        return c != null && c.platform().sourceType() != null && c.config() != null;
    }

    /** The config named by the most signals; ties go to the strongest signal. */
    private static Map<String, String> bestConfig(List<Signal> list) {
        Map<Map<String, String>, int[]> votes = new LinkedHashMap<>();
        for (Signal s : list) {
            if (s.config() == null) continue;
            int[] v = votes.computeIfAbsent(s.config(), k -> new int[2]);
            v[0]++;
            v[1] = Math.max(v[1], s.where().weight);
        }
        return votes.entrySet().stream()
                .max(Comparator.<Map.Entry<Map<String, String>, int[]>>comparingInt(e -> e.getValue()[0])
                        .thenComparingInt(e -> e.getValue()[1]))
                .map(Map.Entry::getKey).orElse(null);
    }

    private static List<Evidence> evidence(List<Signal> signals) {
        // strongest first, one line per (platform, where, value), at most 25
        return signals.stream()
                .sorted(Comparator.comparingInt((Signal s) -> s.where().weight).reversed())
                .map(s -> new Evidence(s.platform(), s.where(), s.value()))
                .distinct().limit(25).toList();
    }

    // ------------------------------------------------------------------ fetching

    private record Page(URI url, String html) {}

    private static final String ROBOTS_NOTE = "robots.txt disallows the page";

    private Page fetch(RateLimitedHttp h, URI uri, List<String> notes) throws Exception {
        if (!robots.allowed(h, uri)) {
            notes.add(ROBOTS_NOTE);
            return null;
        }
        var res = h.get(uri, Map.of("Accept", "text/html,application/xhtml+xml"));
        URI landed = res.uri() != null ? res.uri() : uri;
        if (!Objects.equals(landed, uri)) notes.add("redirected to " + landed);
        if (res.status() < 200 || res.status() >= 300) {
            notes.add("HTTP " + res.status() + " from " + landed);
            // a 403 page from a bot shield still has a URL worth scanning
            return new Page(landed, null);
        }
        return new Page(landed, res.body());
    }

    static URI normalize(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("careers URL is required");
        String s = raw.trim();
        if (!s.matches("(?i)^https?://.*")) s = "https://" + s;
        URI u = URI.create(s.replace(" ", "%20"));
        if (u.getHost() == null) throw new IllegalArgumentException("not a URL: " + raw);
        return u;
    }

    /** Same registrable domain, roughly: the last two labels match (careers.acme.com ~ www.acme.com). */
    static boolean sameSite(URI a, URI b) {
        return a.getHost() != null && b.getHost() != null && base(a.getHost()).equals(base(b.getHost()));
    }

    private static String base(String host) {
        String[] p = host.toLowerCase(Locale.ROOT).split("\\.");
        return p.length <= 2 ? host.toLowerCase(Locale.ROOT) : p[p.length - 2] + "." + p[p.length - 1];
    }
}
