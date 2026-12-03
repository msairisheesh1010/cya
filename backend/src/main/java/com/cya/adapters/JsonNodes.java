package com.cya.adapters;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/** Null-tolerant accessors for Jackson trees; ATS payloads omit or null fields freely. */
public final class JsonNodes {

    private JsonNodes() {}

    /** Text at a path of field names, or null when missing, null or blank. */
    public static String text(JsonNode node, String... path) {
        JsonNode cur = node;
        for (String p : path) {
            if (cur == null || cur.isNull()) return null;
            cur = cur.get(p);
        }
        if (cur == null || cur.isNull() || cur.isContainerNode()) return null;
        String s = cur.asText().trim();
        return s.isEmpty() ? null : s;
    }

    /** ISO-8601 timestamp with offset, or null if absent or unparseable. */
    public static Instant isoInstant(String value) {
        if (value == null) return null;
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (Exception e) {
            try {
                return Instant.parse(value);
            } catch (Exception ignored) {
                return null;
            }
        }
    }

    /** Epoch-millis number at {@code field}, or null. */
    public static Instant epochMillis(JsonNode node, String field) {
        JsonNode v = node.get(field);
        return v != null && v.canConvertToLong() ? Instant.ofEpochMilli(v.asLong()) : null;
    }

    /** Non-blank texts of {@code field} for each element of an array node. */
    public static List<String> texts(JsonNode array, String field) {
        var out = new ArrayList<String>();
        if (array != null && array.isArray()) {
            for (JsonNode e : array) {
                String t = field == null ? (e.isTextual() ? e.asText().trim() : null) : text(e, field);
                if (t != null && !t.isEmpty() && !out.contains(t)) out.add(t);
            }
        }
        return out;
    }

    /** Required string config value of a source. */
    public static String requiredConfig(JsonNode config, String key) {
        String v = text(config, key);
        if (v == null) throw new IllegalArgumentException("source config is missing '" + key + "'");
        return v;
    }
}
