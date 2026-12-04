package com.cya.api;

import com.cya.discovery.CompanyResolver;
import com.cya.discovery.CompanyResolver.Outcome;
import com.cya.discovery.CompanyResolver.Resolution;
import com.cya.registry.PollTier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Add a company by careers URL (BUILD_PLAN Phase 5). POST detects the platform, checks the source has jobs,
 * registers it with next_poll_at = now: the scheduler's next tick runs the baseline poll, and every posting
 * after that is a new job. Unsupported or undetectable sites are recorded too and answered with 422.
 */
@RestController
@RequestMapping("/api/admin/companies")
public class CompanyController {

    public record AddCompany(String careersUrl, String name, String domain, String tier) {}

    public record CompanyRow(long id, String name, String domain, String careersUrl, String detectedPlatform,
                             String resolveStatus, String resolveDetail, Instant resolvedAt, Long sourceId,
                             String sourceKey, String sourceType, String sourceStatus, Instant lastSuccessAt,
                             Integer lastJobCount, long openItJobs, long newItJobs7d) {}

    private final CompanyResolver resolver;
    private final JdbcClient jdbc;

    public CompanyController(CompanyResolver resolver, JdbcClient jdbc) {
        this.resolver = resolver;
        this.jdbc = jdbc;
    }

    /** Dry run: what would be added. {@code browser=false} skips the headless-browser fallback (faster). */
    @GetMapping("/resolve")
    public Resolution resolve(@RequestParam String url, @RequestParam(defaultValue = "true") boolean browser) {
        try {
            return resolver.preview(url, browser);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
    }

    @PostMapping
    public ResponseEntity<Resolution> add(@RequestBody AddCompany body) {
        if (body == null || body.careersUrl() == null || body.careersUrl().isBlank()) {
            throw ApiException.badRequest("careersUrl is required");
        }
        PollTier tier;
        try {
            tier = body.tier() == null || body.tier().isBlank() ? null : PollTier.valueOf(body.tier().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest("tier must be HOT, WARM or COLD");
        }
        Resolution r;
        try {
            r = resolver.add(new CompanyResolver.Request(body.careersUrl(), body.name(), body.domain(), tier, "MANUAL"), true);
        } catch (IllegalArgumentException e) {
            throw ApiException.badRequest(e.getMessage());
        }
        HttpStatus status = r.outcome() != Outcome.RESOLVED ? HttpStatus.UNPROCESSABLE_ENTITY
                : r.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).body(r);
    }

    /** Companies with a resolve result (added by URL or the enterprise seed), newest first. */
    @GetMapping
    public List<CompanyRow> list(@RequestParam(required = false) String status,
                                 @RequestParam(defaultValue = "100") int limit) {
        if (limit < 1 || limit > 500) throw ApiException.badRequest("1 <= limit <= 500");
        return jdbc.sql("""
                        SELECT c.id, c.name, c.domain, c.careers_url, c.detected_platform, c.resolve_status,
                               c.resolve_detail, c.resolved_at, s.id AS source_id, s.source_key, s.source_type,
                               s.status AS source_status, s.last_success_at, s.last_job_count,
                               (SELECT count(*) FROM jobs j WHERE j.source_id = s.id AND j.closed_at IS NULL AND j.is_it)
                                   AS open_it,
                               (SELECT count(*) FROM jobs j WHERE j.source_id = s.id AND j.is_it AND NOT j.baseline
                                   AND j.first_seen_at > now() - interval '7 days') AS new_it
                        FROM companies c
                        LEFT JOIN LATERAL (SELECT * FROM company_sources cs WHERE cs.company_id = c.id
                                           ORDER BY cs.id LIMIT 1) s ON true
                        WHERE c.resolve_status IS NOT NULL
                          AND (CAST(:status AS TEXT) IS NULL OR c.resolve_status = :status)
                        ORDER BY c.resolved_at DESC NULLS LAST, c.id DESC
                        LIMIT :limit
                        """)
                .param("status", status == null || status.isBlank() ? null : status.toUpperCase(Locale.ROOT))
                .param("limit", limit)
                .query((rs, n) -> new CompanyRow(rs.getLong("id"), rs.getString("name"), rs.getString("domain"),
                        rs.getString("careers_url"), rs.getString("detected_platform"), rs.getString("resolve_status"),
                        rs.getString("resolve_detail"), ts(rs.getTimestamp("resolved_at")),
                        (Long) rs.getObject("source_id"), rs.getString("source_key"), rs.getString("source_type"),
                        rs.getString("source_status"), ts(rs.getTimestamp("last_success_at")),
                        (Integer) rs.getObject("last_job_count"), rs.getLong("open_it"), rs.getLong("new_it")))
                .list();
    }

    private static Instant ts(java.sql.Timestamp t) {
        return t == null ? null : t.toInstant();
    }
}
