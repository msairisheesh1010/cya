package com.cya.api;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;

/**
 * Saved searches: a name, the text query and the filters (the same keys as GET /api/jobs parameters),
 * with an alert toggle used by the alert matcher (Phase 3).
 */
@RestController
@RequestMapping("/api/saved-searches")
public class SavedSearchController {

    public record SavedSearch(long id, String name, String query, JsonNode filters, boolean alertsEnabled,
                              Instant createdAt) {}

    public record SavedSearchRequest(String name, String query, JsonNode filters, Boolean alertsEnabled) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;

    public SavedSearchController(JdbcClient jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    @GetMapping
    public List<SavedSearch> list() {
        return jdbc.sql("SELECT * FROM saved_searches ORDER BY created_at, id").query(this::map).list();
    }

    @GetMapping("/{id}")
    public SavedSearch get(@PathVariable long id) {
        return jdbc.sql("SELECT * FROM saved_searches WHERE id = ?").param(id).query(this::map).optional()
                .orElseThrow(() -> notFound(id));
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public SavedSearch create(@RequestBody SavedSearchRequest r) {
        validate(r);
        return jdbc.sql("""
                        INSERT INTO saved_searches (name, query, filters, alerts_enabled)
                        VALUES (?, ?, ?::jsonb, ?) RETURNING *
                        """)
                .params(r.name().trim(), blankToNull(r.query()), filters(r), r.alertsEnabled() != null && r.alertsEnabled())
                .query(this::map).single();
    }

    @PutMapping("/{id}")
    public SavedSearch update(@PathVariable long id, @RequestBody SavedSearchRequest r) {
        validate(r);
        return jdbc.sql("""
                        UPDATE saved_searches SET name = ?, query = ?, filters = ?::jsonb, alerts_enabled = ?
                        WHERE id = ? RETURNING *
                        """)
                .params(r.name().trim(), blankToNull(r.query()), filters(r),
                        r.alertsEnabled() != null && r.alertsEnabled(), id)
                .query(this::map).optional().orElseThrow(() -> notFound(id));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void delete(@PathVariable long id) {
        if (jdbc.sql("DELETE FROM saved_searches WHERE id = ?").param(id).update() == 0) throw notFound(id);
    }

    private static void validate(SavedSearchRequest r) {
        if (r == null || r.name() == null || r.name().isBlank()) throw ApiException.badRequest("name is required");
        if (r.name().length() > 200) throw ApiException.badRequest("name is longer than 200 characters");
        if (r.filters() != null && !r.filters().isNull() && !r.filters().isObject()) {
            throw ApiException.badRequest("filters must be a JSON object");
        }
    }

    private String filters(SavedSearchRequest r) {
        try {
            return r.filters() == null || r.filters().isNull() ? "{}" : json.writeValueAsString(r.filters());
        } catch (Exception e) {
            throw ApiException.badRequest("filters must be a JSON object");
        }
    }

    private SavedSearch map(ResultSet rs, int n) throws SQLException {
        JsonNode filters;
        try {
            filters = json.readTree(rs.getString("filters"));
        } catch (Exception e) {
            filters = json.createObjectNode();
        }
        return new SavedSearch(rs.getLong("id"), rs.getString("name"), rs.getString("query"), filters,
                rs.getBoolean("alerts_enabled"), rs.getTimestamp("created_at").toInstant());
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    private static ApiException notFound(long id) {
        return ApiException.notFound("Saved search " + id + " not found");
    }
}
