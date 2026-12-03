package com.cya.config;

import com.cya.adapters.SourceType;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.List;

/** {@code cya.discovery.*} — Common Crawl board discovery. See application.yml. */
@ConfigurationProperties(prefix = "cya.discovery")
public record DiscoveryProperties(
        String indexBase,
        int crawls,
        Duration requestTimeout,
        int maxPageAttempts,
        int maxTokenAttempts,
        int validationConcurrency,
        List<AtsDomain> domains) {

    /** A hostname whose URLs carry board tokens of one ATS, e.g. jobs.lever.co -> LEVER. */
    public record AtsDomain(String domain, SourceType type) {}

    public DiscoveryProperties {
        if (indexBase == null) indexBase = "https://index.commoncrawl.org";
        if (crawls <= 0) crawls = 4;
        if (requestTimeout == null) requestTimeout = Duration.ofSeconds(90);
        if (maxPageAttempts <= 0) maxPageAttempts = 5;
        if (maxTokenAttempts <= 0) maxTokenAttempts = 3;
        if (validationConcurrency <= 0) validationConcurrency = 6;
        domains = domains == null ? List.of() : List.copyOf(domains);
    }
}
