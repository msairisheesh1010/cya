package com.cya.api;

import com.cya.discovery.BackgroundDiscovery;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * The in-process enterprise discovery of {@code ./cya run}: start a crawl now, and see the current or last run.
 * The weekly schedule starts the same run.
 */
@RestController
@RequestMapping("/api/admin/discovery")
public class DiscoveryAdminController {

    private final BackgroundDiscovery discovery;

    public DiscoveryAdminController(BackgroundDiscovery discovery) {
        this.discovery = discovery;
    }

    /** The current or last run: state, crawl / validation / registration counts, groups validated and deferred. */
    @GetMapping
    public BackgroundDiscovery.Status status() {
        return discovery.status();
    }

    /** Starts crawl + validate + register in the background: 202, or 409 if one runs or this process doesn't poll. */
    @PostMapping("/crawl")
    public ResponseEntity<BackgroundDiscovery.Status> crawl() {
        try {
            return ResponseEntity.status(HttpStatus.ACCEPTED).body(discovery.start("admin"));
        } catch (BackgroundDiscovery.Refused e) {
            throw new ApiException(HttpStatus.CONFLICT, e.getMessage());
        }
    }
}
