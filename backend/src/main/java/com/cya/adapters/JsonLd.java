package com.cya.adapters;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Map;

import static com.cya.adapters.JsonNodes.isoInstant;
import static com.cya.adapters.JsonNodes.text;

/** schema.org JobPosting from a job page's JSON-LD (iCIMS detail pages, and the Phase 6 JSONLD adapter). */
public final class JsonLd {

    private JsonLd() {}

    /**
     * @param location    "City, ST, CC" for each address, joined with "; "
     * @param country     addressCountry of the first address
     */
    public record Posting(String title, String descriptionHtml, Instant datePosted, String location, String country,
                          String region, String city, String employmentType, boolean remote) {

        /** Adds what the posting states to an adapter's RawJob extras. */
        public void putHints(Map<String, String> extra) {
            if (country != null) extra.put(RawJob.Extra.COUNTRY, country);
            if (region != null) extra.put(RawJob.Extra.REGION, region);
            if (city != null) extra.put(RawJob.Extra.CITY, city);
            if (employmentType != null) extra.put(RawJob.Extra.EMPLOYMENT_TYPE, employmentType);
            if (remote) extra.put(RawJob.Extra.WORK_MODE, "REMOTE");
        }
    }

    /** The first JobPosting in the page's JSON-LD blocks, or null. */
    public static Posting jobPosting(ObjectMapper json, Document doc) {
        for (Element script : doc.select("script[type=application/ld+json]")) {
            try {
                JsonNode root = json.readTree(script.data());
                JsonNode p = find(root);
                if (p != null) return toPosting(p);
            } catch (Exception ignored) {
                // a broken block: try the next one
            }
        }
        return null;
    }

    private static JsonNode find(JsonNode n) {
        if (n == null) return null;
        if (n.isArray()) {
            for (JsonNode c : n) {
                JsonNode f = find(c);
                if (f != null) return f;
            }
            return null;
        }
        if ("JobPosting".equals(text(n, "@type"))) return n;
        return find(n.get("@graph"));
    }

    private static Posting toPosting(JsonNode p) {
        var locations = new ArrayList<String>();
        String country = null, region = null, city = null;
        JsonNode locs = p.path("jobLocation");
        for (JsonNode l : locs.isArray() ? locs : java.util.List.of(locs)) {
            JsonNode a = l.path("address");
            String c = a.path("addressCountry").isObject() ? text(a, "addressCountry", "name") : text(a, "addressCountry");
            String r = text(a, "addressRegion"), ci = text(a, "addressLocality");
            var parts = new ArrayList<String>();
            for (String s : new String[]{ci, r, c}) if (s != null && !s.isBlank()) parts.add(s);
            if (!parts.isEmpty()) locations.add(String.join(", ", parts));
            if (country == null && c != null) {
                country = c;
                region = r;
                city = ci;
            }
        }
        if (locations.size() > 1) country = region = city = null; // several places: the text decides
        boolean remote = "TELECOMMUTE".equalsIgnoreCase(text(p, "jobLocationType"));
        JsonNode et = p.path("employmentType");
        String employment = et.isArray() ? (et.isEmpty() ? null : et.get(0).asText()) : text(p, "employmentType");
        return new Posting(text(p, "title"), text(p, "description"), isoInstant(text(p, "datePosted")),
                locations.isEmpty() ? null : String.join("; ", locations), country, region, city, employment, remote);
    }
}
