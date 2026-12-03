package com.cya.api;

import com.cya.search.MeiliHttp;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Lightweight readiness check for the app and its two dependencies.
 * Returns 503 when either Postgres or Meilisearch is unreachable so uptime checks can alert.
 */
@RestController
@RequestMapping("/api")
public class HealthController {

    public record HealthResponse(String status, String db, String search,
                                 boolean virtualThreads, Instant time) {}

    private final JdbcTemplate jdbc;
    private final MeiliHttp meili;

    public HealthController(JdbcTemplate jdbc, MeiliHttp meili) {
        this.jdbc = jdbc;
        this.meili = meili;
    }

    @GetMapping("/health")
    public ResponseEntity<HealthResponse> health() {
        String db = check(() -> jdbc.queryForObject("SELECT 1", Integer.class));
        String search = meili.healthy() ? "UP" : "DOWN";
        boolean up = "UP".equals(db) && "UP".equals(search);
        var body = new HealthResponse(up ? "OK" : "DEGRADED", db, search,
                Thread.currentThread().isVirtual(), Instant.now());
        return ResponseEntity.status(up ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE).body(body);
    }

    private static String check(ThrowingSupplier probe) {
        try {
            probe.get();
            return "UP";
        } catch (Exception e) {
            return "DOWN";
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier {
        Object get() throws Exception;
    }
}
