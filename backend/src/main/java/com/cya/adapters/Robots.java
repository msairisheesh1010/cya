package com.cya.adapters;

import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * robots.txt for HTML career pages (iCIMS, SuccessFactors, Jobvite, the fingerprinter). CLAUDE.md §7: respect
 * robots.txt for HTML pages. JSON APIs meant for programmatic use (Workday cxs, Oracle REST, SmartRecruiters,
 * Workable, BambooHR) are not checked.
 *
 * <p>Rules come from the group for our product token ("cyajobtracker") if there is one, else from "*".
 * Allow/Disallow with {@code *} and {@code $} wildcards; the longest matching rule wins, Allow on a tie.
 * A missing robots.txt (4xx) allows everything; an unreachable one (5xx, network error) disallows for now,
 * as Google does, and is retried after a short while. Results are cached per host for 24 hours.
 */
@Component
public class Robots {

    static final String AGENT = "cyajobtracker";
    private static final Duration TTL = Duration.ofHours(24);
    private static final Duration RETRY_TTL = Duration.ofMinutes(30);

    private record Rule(boolean allow, Pattern pattern, int length) {}

    private record Entry(List<Rule> rules, boolean unreachable, Instant expires) {}

    private final Map<String, Entry> cache = new ConcurrentHashMap<>();
    private final Clock clock;

    public Robots() {
        this(Clock.systemUTC());
    }

    Robots(Clock clock) {
        this.clock = clock;
    }

    /** May we fetch this URL? Fetches (and caches) the host's robots.txt through {@code http} if needed. */
    public boolean allowed(HttpFetcher http, URI uri) throws InterruptedException {
        String key = uri.getScheme() + "://" + uri.getRawAuthority();
        Entry e = cache.get(key);
        if (e == null || clock.instant().isAfter(e.expires())) {
            e = load(http, URI.create(key + "/robots.txt"));
            cache.put(key, e);
        }
        if (e.unreachable()) return false;
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        Rule best = null;
        for (Rule r : e.rules()) {
            if (r.pattern().matcher(path).lookingAt()
                    && (best == null || r.length() > best.length() || (r.length() == best.length() && r.allow()))) {
                best = r;
            }
        }
        return best == null || best.allow();
    }

    private Entry load(HttpFetcher http, URI robots) throws InterruptedException {
        try {
            var res = http.get(robots, Map.of("Accept", "text/plain"));
            if (res.status() >= 500) return new Entry(List.of(), true, clock.instant().plus(RETRY_TTL));
            if (res.status() >= 400) return new Entry(List.of(), false, clock.instant().plus(TTL));
            // A redirect to some HTML page (or a 200 HTML error page) is not a robots file.
            String body = res.body() == null || res.body().stripLeading().startsWith("<") ? "" : res.body();
            return new Entry(parse(body), false, clock.instant().plus(TTL));
        } catch (IOException ex) {
            return new Entry(List.of(), true, clock.instant().plus(RETRY_TTL));
        }
    }

    /** The rules that apply to us: our own group if present, else the "*" group. */
    static List<Rule> parse(String body) {
        List<Rule> ours = new ArrayList<>(), star = new ArrayList<>();
        boolean inOurs = false, inStar = false, sawOurs = false, lastWasAgent = false;
        for (String line : body.split("\r?\n")) {
            int hash = line.indexOf('#');
            String l = (hash >= 0 ? line.substring(0, hash) : line).trim();
            int colon = l.indexOf(':');
            if (colon < 0) continue;
            String field = l.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = l.substring(colon + 1).trim();
            if (field.equals("user-agent")) {
                if (!lastWasAgent) inOurs = inStar = false; // a new group starts
                String agent = value.toLowerCase(Locale.ROOT);
                if (agent.equals("*")) inStar = true;
                else if (AGENT.contains(agent) || agent.contains(AGENT)) inOurs = sawOurs = true;
                lastWasAgent = true;
                continue;
            }
            lastWasAgent = false;
            if (!field.equals("allow") && !field.equals("disallow")) continue;
            if (value.isEmpty()) continue; // "Disallow:" with no path allows everything
            Rule r = new Rule(field.equals("allow"), toPattern(value), value.length());
            if (inOurs) ours.add(r);
            if (inStar) star.add(r);
        }
        return sawOurs ? ours : star;
    }

    private static Pattern toPattern(String path) {
        var sb = new StringBuilder();
        boolean anchored = path.endsWith("$");
        String p = anchored ? path.substring(0, path.length() - 1) : path;
        for (String part : p.split("\\*", -1)) {
            if (!sb.isEmpty()) sb.append(".*");
            sb.append(Pattern.quote(part));
        }
        if (anchored) sb.append("$");
        return Pattern.compile(sb.toString());
    }
}
