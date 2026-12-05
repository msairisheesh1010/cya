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
        List<AtsDomain> domains,
        List<IndexQuery> enterprise,
        Admission admission) {

    /** A hostname whose URLs carry board tokens of one ATS, e.g. jobs.lever.co -> LEVER. */
    public record AtsDomain(String domain, SourceType type) {}

    /**
     * One Common Crawl index query for an enterprise platform.
     *
     * @param url       the CDX url parameter: a host for prefix queries (jobs.jobvite.com) or a registered domain
     *                  for domain queries (myworkdayjobs.com covers every tenant subdomain)
     * @param matchType "prefix" (url/*) or "domain" (all subdomains)
     * @param filter    optional CDX filter, e.g. {@code ~url:.*CandidateExperience.*}
     * @param maxPages  above this many index pages the query is too broad: the fallback queries run instead
     * @param fallback  narrower queries (same matchType and filter) used when this one is too broad or failing
     */
    public record IndexQuery(String url, String matchType, String filter, SourceType type, Integer maxPages,
                             List<String> fallback) {
        public IndexQuery {
            if (matchType == null) matchType = "prefix";
            fallback = fallback == null ? List.of() : List.copyOf(fallback);
        }

        /** The key under which this query's pages are tracked in discovery_pages. */
        public String key() {
            return ("domain".equals(matchType) ? "*." : "") + url + (filter == null ? "" : " " + filter);
        }

        public IndexQuery narrowed(String narrowerUrl) {
            return new IndexQuery(narrowerUrl, matchType, filter, type, null, List.of());
        }
    }

    /**
     * Paced first syncs of discovered sources (BaselineAdmission).
     *
     * @param maxUtilization  share of a host's and a platform's rate limit that polling may use (0.8)
     * @param maxPerHour      first syncs admitted per platform per hour, at most
     * @param interval        how often admission runs
     * @param maxPerHourByGroup per rate-limit group (".bamboohr.com", "api.smartrecruiters.com"), overrides maxPerHour.
     *                        Only a cap: the 80% load checks and the hourly request budget still apply.
     */
    public record Admission(double maxUtilization, int maxPerHour, Duration interval,
                            java.util.Map<String, Integer> maxPerHourByGroup) {
        @org.springframework.boot.context.properties.bind.ConstructorBinding
        public Admission {
            if (maxUtilization <= 0 || maxUtilization > 1) maxUtilization = 0.8;
            if (maxPerHour <= 0) maxPerHour = 60;
            if (interval == null) interval = Duration.ofMinutes(1);
            maxPerHourByGroup = maxPerHourByGroup == null ? java.util.Map.of() : java.util.Map.copyOf(maxPerHourByGroup);
        }

        public Admission(double maxUtilization, int maxPerHour, Duration interval) {
            this(maxUtilization, maxPerHour, interval, null);
        }

        /** The cap for one rate-limit group. */
        public int maxPerHour(String group) {
            Integer v = maxPerHourByGroup.get(group);
            return v != null && v > 0 ? v : maxPerHour;
        }
    }

    /** Phase 1b shape (no enterprise queries, default admission), kept for tests. */
    public DiscoveryProperties(String indexBase, int crawls, Duration requestTimeout, int maxPageAttempts,
                               int maxTokenAttempts, int validationConcurrency, List<AtsDomain> domains) {
        this(indexBase, crawls, requestTimeout, maxPageAttempts, maxTokenAttempts, validationConcurrency, domains,
                null, null);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public DiscoveryProperties {
        if (indexBase == null) indexBase = "https://index.commoncrawl.org";
        if (crawls <= 0) crawls = 4;
        if (requestTimeout == null) requestTimeout = Duration.ofSeconds(90);
        if (maxPageAttempts <= 0) maxPageAttempts = 5;
        if (maxTokenAttempts <= 0) maxTokenAttempts = 3;
        if (validationConcurrency <= 0) validationConcurrency = 6;
        domains = domains == null ? List.of() : List.copyOf(domains);
        enterprise = enterprise == null ? List.of() : List.copyOf(enterprise);
        if (admission == null) admission = new Admission(0.8, 60, Duration.ofMinutes(1));
    }
}
