package com.cya.discovery;

import com.cya.adapters.SourceType;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Pulls the board token out of a hosted job-board URL found in the crawl:
 * <pre>
 *   https://boards.greenhouse.io/stripe/jobs/123          -> stripe
 *   https://job-boards.greenhouse.io/embed/job_board?for=acme -> acme
 *   https://jobs.lever.co/palantir/uuid/apply            -> palantir
 *   https://jobs.ashbyhq.com/ramp/uuid                   -> ramp
 * </pre>
 * Tokens are lower-cased (the APIs are case-insensitive, the crawl has every casing). Paths that are not
 * company boards (assets, robots.txt, embed scripts) and malformed tokens are rejected.
 */
public final class BoardTokenExtractor {

    private static final Pattern TOKEN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,79}$");

    /** First path segments that are site infrastructure, not company boards. */
    private static final Set<String> RESERVED = Set.of(
            "embed", "robots.txt", "favicon.ico", "sitemap.xml", "sitemap", "assets", "static", "_next", "api",
            "v0", "v1", "jobs", "job_app", "job_board", "includes", "images", "img", "css", "js", "fonts",
            "cdn-cgi", "health", "login", "signin", "apply", "privacy", "terms", "404", "500", "undefined",
            "null", "search", "www", "blog", "careers", "posting-api", "static-assets");

    private BoardTokenExtractor() {}

    public static Optional<String> extract(SourceType type, String url) {
        URI uri;
        try {
            uri = URI.create(url.trim().replace(" ", "%20"));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        String[] segments = path.split("/");
        String first = null;
        for (String s : segments) {
            if (!s.isEmpty()) {
                first = s;
                break;
            }
        }

        String token;
        if (type == SourceType.GREENHOUSE && "embed".equalsIgnoreCase(first)) {
            // boards.greenhouse.io/embed/job_board?for=acme  and  /embed/job_app?for=acme&token=...
            token = queryParam(uri.getRawQuery(), "for");
        } else {
            token = first;
        }
        if (token == null) return Optional.empty();

        token = URLDecoder.decode(token, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
        if (RESERVED.contains(token) || !TOKEN.matcher(token).matches()) return Optional.empty();
        return Optional.of(token);
    }

    private static String queryParam(String rawQuery, String name) {
        if (rawQuery == null) return null;
        for (String pair : rawQuery.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equalsIgnoreCase(name)) {
                String v = pair.substring(eq + 1);
                return v.isEmpty() ? null : v;
            }
        }
        return null;
    }
}
