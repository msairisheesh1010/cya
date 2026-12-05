package com.cya.discovery;

import com.cya.adapters.HttpFetcher;
import com.cya.adapters.HttpResponses;
import com.cya.adapters.Robots;
import com.cya.adapters.SourceType;
import com.cya.config.DiscoveryProperties;
import com.cya.config.DiscoveryProperties.IndexQuery;
import com.cya.discovery.CommonCrawlClient.Crawl;
import com.cya.discovery.DiscoveryRepository.EnterpriseBoard;
import com.cya.discovery.DiscoveryRepository.PageRef;
import com.cya.polling.BaselineAdmission;
import com.cya.polling.HostPacer;
import com.cya.polling.HostRateLimiter;
import com.cya.polling.PollOutcome;
import com.cya.polling.PollWorker;
import com.cya.polling.RateLimitedHttp;
import com.cya.registry.CompanySource;
import com.cya.registry.SourceKeys;
import com.cya.registry.SourceRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jsoup.Jsoup;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * Phase 5b: finds enterprise hiring-platform boards (Workday, Oracle, iCIMS, SmartRecruiters, Jobvite, Workable,
 * BambooHR, SuccessFactors) in the Common Crawl index, validates them, and queues the ones with US jobs for a
 * paced first sync. Same resumable, idempotent design as Phase 1b ({@link CommonCrawlDiscovery}): every step's
 * progress is in the database.
 * <ol>
 *   <li>crawl: index pages per query (domain queries cover every tenant subdomain), boards keyed by source key</li>
 *   <li>validate: one light probe each (US share, live?), a display name, SuccessFactors classic resolved to RMK</li>
 *   <li>register: boards with US jobs become QUEUED sources</li>
 *   <li>sync: BaselineAdmission starts first syncs while every platform stays under 80%; repeat until done</li>
 * </ol>
 */
@Component
public class EnterpriseDiscovery {

    private static final Logger log = LoggerFactory.getLogger(EnterpriseDiscovery.class);

    /** The index server is down if this many index requests in a row fail (each after its own retries). */
    static final int MAX_CONSECUTIVE_INDEX_FAILURES = 3;

    public static final List<String> TYPES = List.of("WORKDAY", "ORACLE", "ICIMS", "SMARTRECRUITERS", "JOBVITE",
            "WORKABLE", "BAMBOOHR", "SUCCESSFACTORS");

    public record CrawlStats(int pagesRead, int pagesFailed, int newBoards, boolean indexUnavailable, String error) {}

    public record ValidateStats(int validated, Map<String, Integer> byStatus) {}

    public record RegisterStats(int queued, int linked) {}

    public record SyncStats(int polled, int succeeded, int failed, String stoppedBecause) {}

    /** Thrown when the Common Crawl index keeps failing: stop and say so rather than loop. */
    public static class IndexUnavailable extends IOException {
        public IndexUnavailable(String message) {
            super(message);
        }
    }

    private final CommonCrawlClient cdx;
    private final DiscoveryRepository repo;
    private final SourceProbe probe;
    private final PlatformFingerprinter fingerprinter;
    private final HttpFetcher http;
    private final HostRateLimiter rateLimiter;
    private final Robots robots;
    private final ObjectMapper json;
    private final DiscoveryProperties props;
    private final BaselineAdmission admission;
    private final PollWorker worker;
    private final SourceRepository sources;

    public EnterpriseDiscovery(CommonCrawlClient cdx, DiscoveryRepository repo, SourceProbe probe,
                               PlatformFingerprinter fingerprinter, HttpFetcher http, HostRateLimiter rateLimiter,
                               Robots robots, ObjectMapper json, DiscoveryProperties props,
                               BaselineAdmission admission, PollWorker worker, SourceRepository sources) {
        this.cdx = cdx;
        this.repo = repo;
        this.probe = probe;
        this.fingerprinter = fingerprinter;
        this.http = http;
        this.rateLimiter = rateLimiter;
        this.robots = robots;
        this.json = json;
        this.props = props;
        this.admission = admission;
        this.worker = worker;
        this.sources = sources;
    }

    // ------------------------------------------------------------------ 1. crawl

    /**
     * @param boardTarget stop once this many boards await validation (a --limit run needs no full crawl)
     * @param only        restrict to these platforms (null = all)
     */
    public CrawlStats crawl(int crawls, Integer boardTarget, Set<SourceType> only) throws InterruptedException {
        List<Crawl> latest;
        try {
            latest = cdx.latestCrawls(crawls);
        } catch (IOException e) {
            return new CrawlStats(0, 0, 0, true, "crawl list: " + e.getMessage());
        }
        Map<String, IndexQuery> queryByKey = new LinkedHashMap<>();
        Map<String, Crawl> crawlById = new HashMap<>();
        int failuresInARow = 0;
        String lastError = null;
        for (Crawl c : latest) {
            crawlById.put(c.id(), c);
            for (IndexQuery q : props.enterprise()) {
                if (only != null && !only.contains(q.type())) continue;
                for (IndexQuery actual : expand(c, q)) {
                    queryByKey.put(actual.key(), actual);
                }
            }
        }
        // count pages for queries not counted yet (expand() already counted the ones with a page limit)
        for (Crawl c : latest) {
            for (IndexQuery q : queryByKey.values()) {
                if (repo.pagesKnown(c.id(), q.key())) continue;
                try {
                    int pages = cdx.numPages(c, q);
                    repo.addPages(c.id(), q.key(), pages);
                    failuresInARow = 0;
                    log.info("index crawl={} query={} pages={}", c.id(), q.key(), pages);
                } catch (IOException | RuntimeException e) {
                    lastError = e.getMessage();
                    log.warn("index page count failed crawl={} query={} error=\"{}\"", c.id(), q.key(), lastError);
                    if (++failuresInARow >= MAX_CONSECUTIVE_INDEX_FAILURES) {
                        return new CrawlStats(0, 0, 0, true, lastError);
                    }
                }
            }
        }

        List<PageRef> pending = repo.pendingPages(props.maxPageAttempts()).stream()
                .filter(p -> crawlById.containsKey(p.crawl()) && queryByKey.containsKey(p.domain())).toList();
        // One page per platform in turn: a --limit run then samples every platform, instead of filling its
        // target from the first big page (one SmartRecruiters page lists 465 companies).
        Map<SourceType, java.util.ArrayDeque<PageRef>> byType = new EnumMap<>(SourceType.class);
        for (PageRef p : pending) {
            byType.computeIfAbsent(queryByKey.get(p.domain()).type(), k -> new java.util.ArrayDeque<>()).add(p);
        }
        int perType = boardTarget == null ? Integer.MAX_VALUE
                : (int) Math.ceil(boardTarget / (double) Math.max(1, byType.size()));
        int read = 0, failed = 0, added = 0;
        while (byType.values().stream().anyMatch(d -> !d.isEmpty())) {
            for (var e : byType.entrySet()) {
                var queue = e.getValue();
                if (queue.isEmpty()) continue;
                if (boardTarget != null
                        && repo.countValidatable(props.maxTokenAttempts(), List.of(e.getKey().name())) >= perType) {
                    log.info("crawl {} done for this run: {} boards to validate (target {} per platform)", e.getKey(),
                            repo.countValidatable(props.maxTokenAttempts(), List.of(e.getKey().name())), perType);
                    queue.clear();
                    continue;
                }
                PageRef p = queue.poll();
                IndexQuery q = queryByKey.get(p.domain());
                try {
                    List<String> urls = cdx.pageUrls(crawlById.get(p.crawl()), q, p.page());
                    Map<String, String> boards = new LinkedHashMap<>();
                    for (String url : urls) {
                        EnterpriseTokens.extract(q.type(), url)
                                .ifPresent(bd -> boards.putIfAbsent(bd.key(), toJson(bd.config())));
                    }
                    int n = repo.addEnterpriseBoards(q.type(), boards, p.crawl());
                    repo.pageDone(p, boards.size());
                    read++;
                    added += n;
                    failuresInARow = 0;
                    log.info("crawl page crawl={} query={} page={} urls={} boards={} new={}", p.crawl(), q.key(),
                            p.page(), urls.size(), boards.size(), n);
                } catch (IOException | RuntimeException ex) {
                    repo.pageFailed(p, ex.getMessage());
                    failed++;
                    lastError = ex.getMessage();
                    log.warn("crawl page failed crawl={} query={} page={} error=\"{}\" (retried next run)", p.crawl(),
                            q.key(), p.page(), lastError);
                    // Every page already retried with backoff: several in a row means the index is down, not one page.
                    if (++failuresInARow >= MAX_CONSECUTIVE_INDEX_FAILURES) {
                        return new CrawlStats(read, failed, added, true, lastError);
                    }
                }
            }
        }
        return new CrawlStats(read, failed, added, false, null);
    }

    /**
     * A query with a page limit (all of oraclecloud.com) runs as is if it is small enough, else as its narrower
     * fallback queries (the regional Fusion suffixes). Failing to count it also falls back.
     */
    private List<IndexQuery> expand(Crawl c, IndexQuery q) throws InterruptedException {
        if (q.maxPages() == null || q.fallback().isEmpty()) return List.of(q);
        if (repo.pagesKnown(c.id(), q.key())) return List.of(q);
        boolean narrowedBefore = q.fallback().stream().anyMatch(f -> repo.pagesKnown(c.id(), q.narrowed(f).key()));
        if (!narrowedBefore) {
            try {
                int pages = cdx.numPages(c, q);
                if (pages <= q.maxPages()) {
                    repo.addPages(c.id(), q.key(), pages);
                    log.info("index crawl={} query={} pages={}", c.id(), q.key(), pages);
                    return List.of(q);
                }
                log.info("index query too broad crawl={} query={} pages={} (max {}): using {}", c.id(), q.key(), pages,
                        q.maxPages(), q.fallback());
            } catch (IOException | RuntimeException e) {
                log.warn("index query failed crawl={} query={} error=\"{}\": using {}", c.id(), q.key(), e.getMessage(),
                        q.fallback());
            }
        }
        return q.fallback().stream().map(q::narrowed).toList();
    }

    // ------------------------------------------------------------------ 2. validate

    /** One validation's outcome; package-private for tests. */
    record Validation(String status, Integer jobCount, Integer usJobs, CompanyNames.Named name, String error,
                      Map<String, String> config, long requests) {}

    public ValidateStats validate(Integer limit, Set<SourceType> only) throws InterruptedException {
        // All validations together stay under 80% of every host and platform (SmartRecruiters companies all share
        // api.smartrecruiters.com: six concurrent probes would otherwise run it at its full limit). The command holds
        // the network lock, so nothing else polls meanwhile.
        return validate(limit, only, new HostPacer(rateLimiter, props.admission().maxUtilization()), b -> true);
    }

    /**
     * @param pacer   paces every probe together (inside {@code run}: the share reserved next to polling)
     * @param include boards to validate now; the others stay PENDING for a later run
     */
    public ValidateStats validate(Integer limit, Set<SourceType> only, HostPacer pacer,
                                  java.util.function.Predicate<EnterpriseBoard> include) throws InterruptedException {
        List<String> types = only == null ? TYPES : only.stream().map(Enum::name).toList();
        var boards = repo.enterpriseBoardsToValidate(limit == null ? Integer.MAX_VALUE : limit,
                props.maxTokenAttempts(), types).stream().filter(include).toList();
        log.info("validate boards={}", boards.size());
        Map<SourceType, Semaphore> slots = new EnumMap<>(SourceType.class);
        Map<String, AtomicInteger> counts = new ConcurrentHashMap<>();
        var done = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (EnterpriseBoard b : boards) {
                Semaphore slot = slots.computeIfAbsent(b.type(), k -> new Semaphore(props.validationConcurrency()));
                slot.acquire();
                executor.submit(() -> {
                    try {
                        Validation v = validateOne(b, pacer);
                        repo.validatedEnterprise(b.id(), v.status(), v.jobCount(), v.usJobs(),
                                v.name() == null ? null : v.name().name(), v.name() == null ? null : v.name().source(),
                                v.error(), v.config() == null ? null : toJson(v.config()), v.requests());
                        counts.computeIfAbsent(v.status(), k -> new AtomicInteger()).incrementAndGet();
                        int n = done.incrementAndGet();
                        if (n % 50 == 0 || n == boards.size()) {
                            log.info("validate progress {}/{} {}", n, boards.size(), counts);
                        }
                    } catch (RuntimeException e) {
                        log.warn("validate failed type={} key={} error=\"{}\"", b.type(), b.key(), e.toString());
                    } finally {
                        slot.release();
                    }
                });
            }
        }
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        counts.forEach((k, v) -> byStatus.put(k, v.get()));
        return new ValidateStats(done.get(), byStatus);
    }

    Validation validateOne(EnterpriseBoard b) {
        return validateOne(b, null);
    }

    Validation validateOne(EnterpriseBoard b, HostPacer pacer) {
        Map<String, String> config = readConfig(b.configJson());
        long requests = 0;
        if (b.type() == SourceType.SUCCESSFACTORS && EnterpriseTokens.isSuccessFactorsClassic(b.key())) {
            // Classic career site: does it lead to an RMK site (the one our adapter reads)? One fingerprinter fetch.
            var d = fingerprinter.detect(config.get("classicUrl"), false);
            if (d.sourceType() != SourceType.SUCCESSFACTORS || d.config() == null || d.config().get("baseUrl") == null) {
                return new Validation("UNSUPPORTED", null, null, null,
                        "SuccessFactors classic career site, no RMK site found (" + d.status() + ")", null, 1);
            }
            config = d.config();
            requests++;
        }
        SourceProbe.Result r = probe.probe(b.type(), config, pacer);
        requests += r.requests();
        if (r.status() != SourceProbe.Status.VALID) {
            String status = switch (r.status()) {
                case EMPTY -> "EMPTY";
                case NOT_FOUND -> "NOT_FOUND";
                default -> r.error() != null && r.error().startsWith("robots.txt disallows") ? "BLOCKED_ROBOTS" : "ERROR";
            };
            return new Validation(status, r.jobCount(), r.usJobCount(), null, r.error(), config, requests);
        }
        if (r.usJobCount() != null && r.usJobCount() == 0) {
            return new Validation("NO_US", r.jobCount(), 0, null, null, config, requests);
        }
        var limited = new RateLimitedHttp(http, rateLimiter, pacer);
        CompanyNames.Named name = name(b.type(), config, r, limited);
        return new Validation("VALID", r.jobCount(), r.usJobCount(), name, null, config, requests + limited.requests());
    }

    /**
     * The Workday name again with today's rule (shared hiring-organization words of 3 jobs, else the site name):
     * one list request and up to 3 job details, paced by {@code pacer}. Null if the board doesn't answer.
     */
    public CompanyNames.Named workdayName(String configJson, HostPacer pacer) {
        Map<String, String> config = readConfig(configJson);
        SourceProbe.Result r = probe.probe(SourceType.WORKDAY, config, pacer);
        if (r.status() != SourceProbe.Status.VALID) return null;
        return name(SourceType.WORKDAY, config, r, new RateLimitedHttp(http, rateLimiter, pacer));
    }

    /** A pacer at the 80% share, for one-off network work outside validation. */
    public HostPacer pacer() {
        return new HostPacer(rateLimiter, props.admission().maxUtilization());
    }

    /** The company's display name: what the platform says, else the careers page title, else the tenant id. */
    CompanyNames.Named name(SourceType type, Map<String, String> c, SourceProbe.Result r, RateLimitedHttp h) {
        return switch (type) {
            case WORKDAY -> CompanyNames.first(
                    CompanyNames.named(CompanyNames.commonOrganization(workdayHiringOrgs(c, r.samplePaths(), h), c.get("tenant")), "hiring-org"),
                    CompanyNames.named(CompanyNames.fromSite(c.get("site")), "site"),
                    CompanyNames.named(CompanyNames.fromTenant(c.get("tenant")), "tenant"));
            case SMARTRECRUITERS, WORKABLE -> CompanyNames.first(
                    CompanyNames.named(CompanyNames.fromOrganization(r.companyName()), "platform"),
                    CompanyNames.named(CompanyNames.fromTitle(pageTitle(careersUrl(type, c), h)), "page-title"),
                    CompanyNames.named(CompanyNames.fromTenant(tenantId(type, c)), "tenant"));
            default -> CompanyNames.first(
                    CompanyNames.named(CompanyNames.fromTitle(pageTitle(careersUrl(type, c), h)), "page-title"),
                    CompanyNames.named(CompanyNames.fromTenant(tenantId(type, c)), "tenant"));
        };
    }

    /** The hiring organization of each sample job (one detail request each, at most 3). */
    private List<String> workdayHiringOrgs(Map<String, String> c, List<String> samplePaths, RateLimitedHttp h) {
        List<String> orgs = new ArrayList<>();
        for (String path : samplePaths) {
            try {
                URI uri = URI.create("https://" + c.get("host") + "/wday/cxs/" + c.get("tenant") + "/" + c.get("site")
                        + path);
                var res = h.get(uri, Map.of("Accept", "application/json"));
                if (HttpResponses.nonSuccess(res).isPresent()) continue;
                String org = json.readTree(res.body()).path("hiringOrganization").path("name").asText(null);
                if (org != null && !org.isBlank()) orgs.add(org);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                // a detail that fails just doesn't vote
            }
        }
        log.info("workday hiring orgs tenant={} site={} orgs={}", c.get("tenant"), c.get("site"), orgs);
        return orgs;
    }

    /** og:site_name, else the title, of a careers page (robots.txt respected); null if unavailable. */
    private String pageTitle(String url, RateLimitedHttp h) {
        if (url == null) return null;
        try {
            URI uri = URI.create(url);
            if (!robots.allowed(h, uri)) return null;
            var res = h.get(uri, Map.of("Accept", "text/html"));
            if (HttpResponses.nonSuccess(res).isPresent()) return null;
            var doc = Jsoup.parse(res.body(), url);
            String site = doc.select("meta[property=og:site_name]").attr("content");
            if (CompanyNames.fromTitle(site) != null) return site;
            return doc.title();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    static String careersUrl(SourceType type, Map<String, String> c) {
        return switch (type) {
            case WORKDAY -> "https://" + c.get("host") + "/" + c.get("site");
            case ORACLE -> "https://" + c.get("host") + "/hcmUI/CandidateExperience/en/sites/" + c.get("siteNumber");
            case ICIMS -> "https://" + c.get("host") + "/jobs/intro";
            case SMARTRECRUITERS -> "https://jobs.smartrecruiters.com/" + c.get("companyId");
            case JOBVITE -> "https://jobs.jobvite.com/" + c.get("company");
            case WORKABLE -> "https://apply.workable.com/" + c.get("account") + "/";
            case BAMBOOHR -> "https://" + c.get("subdomain") + ".bamboohr.com/careers";
            case SUCCESSFACTORS -> c.get("baseUrl");
            default -> null;
        };
    }

    static String tenantId(SourceType type, Map<String, String> c) {
        return switch (type) {
            case WORKDAY -> c.get("tenant");
            case ORACLE -> c.get("host") == null ? null : c.get("host").split("\\.")[0];
            case ICIMS -> c.get("host") == null ? null
                    : c.get("host").split("\\.")[0].replaceFirst("^(?:[a-z]{0,4}careers|jobs|careers)-", "");
            case SMARTRECRUITERS -> c.get("companyId");
            case JOBVITE -> c.get("company");
            case WORKABLE -> c.get("account");
            case BAMBOOHR -> c.get("subdomain");
            case SUCCESSFACTORS -> c.get("baseUrl") == null ? null
                    : URI.create(c.get("baseUrl")).getHost().replaceFirst("^(?:careers?|jobs)\\.", "").split("\\.")[0];
            default -> null;
        };
    }

    // ------------------------------------------------------------------ 3. register

    public RegisterStats register() {
        int queued = 0, linked = 0;
        for (var b : repo.validEnterpriseUnregistered(TYPES)) {
            Map<String, String> config = readConfig(b.configJson());
            String key = SourceKeys.of(b.type(), config);
            String name = b.companyName() != null ? b.companyName() : CompanyNames.fromTenant(tenantId(b.type(), config));
            var withName = new DiscoveryRepository.ValidEnterpriseBoard(b.id(), b.type(), b.key(), b.configJson(),
                    name == null ? key : name, b.companyName() != null ? b.nameSource() : "tenant", b.usJobs(), null);
            if (repo.registerQueued(withName, key, careersUrl(b.type(), config)).registered()) queued++;
            else linked++;
        }
        log.info("register queued={} linkedExisting={}", queued, linked);
        return new RegisterStats(queued, linked);
    }

    // ------------------------------------------------------------------ 4. paced first syncs

    /**
     * Admits and polls first syncs until the queue is empty, or admission is blocked by load or budget with nothing
     * left running (it would only wait), or {@code maxDuration} passes. Concurrent polls are bounded by admission.
     */
    public SyncStats sync(java.time.Duration maxDuration) throws InterruptedException {
        long deadline = System.nanoTime() + maxDuration.toNanos();
        var polled = new AtomicInteger();
        var ok = new AtomicInteger();
        var inFlight = new AtomicInteger();
        Set<Long> running = ConcurrentHashMap.newKeySet();
        String stopped = null;
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            while (true) {
                List<Long> admitted = admission.admit();
                // failed first syncs (and ones a stopped run admitted) are retried in the slot they already hold
                List<Long> start = new ArrayList<>(admitted);
                for (long id : admission.firstSyncsToRetry()) {
                    if (!start.contains(id)) start.add(id);
                }
                start.removeIf(running::contains);
                for (CompanySource s : sources.findByIds(start)) {
                    inFlight.incrementAndGet();
                    running.add(s.id());
                    if (!admitted.contains(s.id())) {
                        log.info("first sync retry {} {} after {} failure(s)", s.companyName(), s.type(),
                                s.consecutiveErrors());
                    }
                    executor.submit(() -> {
                        try {
                            PollOutcome o = worker.poll(s, false);
                            polled.incrementAndGet();
                            if (o.kind() != PollOutcome.Kind.FAILURE) ok.incrementAndGet();
                            log.info("first sync {} {} kind={} listed={} us={} requests~{} ({}s)", s.companyName(),
                                    s.type(), o.kind(), o.pipeline() == null ? "-" : o.pipeline().listed(),
                                    o.pipeline() == null ? "-" : o.pipeline().usJobs(),
                                    o.details() == null ? "-" : o.details(), o.durationMs() / 1000);
                        } finally {
                            running.remove(s.id());
                            inFlight.decrementAndGet();
                        }
                    });
                }
                var plans = admission.plan();
                // queue empty, nothing running and no failed first sync waiting for its retry: done
                if (plans.isEmpty() && inFlight.get() == 0 && admission.firstSyncsUnfinished() == 0) break;
                if (System.nanoTime() > deadline) {
                    stopped = "time limit (" + maxDuration.toMinutes() + " min): " + queuedCount(plans)
                            + " sources still queued; admission continues in `./cya run`";
                    break;
                }
                if (admitted.isEmpty() && inFlight.get() == 0
                        && plans.stream().allMatch(p -> "steady load".equals(p.limitedBy()))) {
                    stopped = "steady load: regular polls already use 80% of every platform with queued sources ("
                            + queuedCount(plans) + " queued)";
                    break;
                }
                Thread.sleep(admitted.isEmpty() ? 15_000 : 2_000);
            }
            if (stopped != null) log.info("sync stopping: {} (waiting for {} running first syncs)", stopped, inFlight.get());
        }
        admission.retireNoUs(); // the last first syncs
        return new SyncStats(polled.get(), ok.get(), polled.get() - ok.get(), stopped);
    }

    private static int queuedCount(List<BaselineAdmission.GroupPlan> plans) {
        return plans.stream().mapToInt(BaselineAdmission.GroupPlan::queued).sum();
    }

    // ------------------------------------------------------------------ helpers

    private Map<String, String> readConfig(String configJson) {
        Map<String, String> m = new LinkedHashMap<>();
        if (configJson == null) return m;
        try {
            JsonNode n = json.readTree(configJson);
            n.fields().forEachRemaining(e -> m.put(e.getKey(), e.getValue().asText()));
        } catch (IOException e) {
            // an unreadable config validates as NOT_FOUND below
        }
        return m;
    }

    private String toJson(Map<String, String> config) {
        try {
            return json.writeValueAsString(config);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static String describe(Map<String, Integer> m) {
        return m.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining(" "));
    }

    static List<String> listOf(String... s) {
        return new ArrayList<>(List.of(s));
    }
}
