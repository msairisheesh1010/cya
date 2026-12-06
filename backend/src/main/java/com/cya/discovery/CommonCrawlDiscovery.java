package com.cya.discovery;

import com.cya.adapters.SourceType;
import com.cya.config.DiscoveryProperties;
import com.cya.config.PollingProperties;
import com.cya.discovery.CommonCrawlClient.Crawl;
import com.cya.discovery.DiscoveryRepository.PageRef;
import com.cya.polling.PollOutcome;
import com.cya.polling.PollWorker;
import com.cya.registry.CompanySource;
import com.cya.registry.SourceRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Finds Greenhouse / Lever / Ashby boards in the Common Crawl index and adds the live ones to the registry.
 * Each step reads and writes its progress in the database, so a run can be stopped at any point and the
 * next run continues where it left off; repeating a finished run does nothing new.
 * <ol>
 *   <li>crawl — read index pages for each ATS domain of the newest crawls, store unique tokens</li>
 *   <li>validate — fetch each token's board once (light, rate-limited): VALID / EMPTY / NOT_FOUND / ERROR</li>
 *   <li>register — VALID boards become COLD sources, due now</li>
 *   <li>sync — first poll of each new source (a baseline sync), which also tiers it</li>
 * </ol>
 */
@Component
public class CommonCrawlDiscovery {

    private static final Logger log = LoggerFactory.getLogger(CommonCrawlDiscovery.class);

    public record CrawlStats(int pagesRead, int pagesFailed, int newTokens) {}

    public record ValidateStats(int validated, Map<BoardValidator.Status, Integer> byStatus) {}

    public record RegisterStats(int created, int linked) {}

    public record SyncStats(int polled, int succeeded, int failed, int usJobs) {}

    private final CommonCrawlClient cdx;
    private final DiscoveryRepository repo;
    private final BoardValidator validator;
    private final SourceRepository sources;
    private final PollWorker worker;
    private final DiscoveryProperties props;
    private final PollingProperties polling;

    public CommonCrawlDiscovery(CommonCrawlClient cdx, DiscoveryRepository repo, BoardValidator validator,
                                SourceRepository sources, PollWorker worker, DiscoveryProperties props,
                                PollingProperties polling) {
        this.cdx = cdx;
        this.repo = repo;
        this.validator = validator;
        this.sources = sources;
        this.worker = worker;
        this.props = props;
        this.polling = polling;
    }

    /**
     * @param crawls      newest N crawls to read
     * @param tokenTarget stop once this many tokens await validation (a --limit run needs no full crawl); null = read all
     */
    public CrawlStats crawl(int crawls, Integer tokenTarget) throws IOException, InterruptedException {
        return crawl(crawls, tokenTarget, false);
    }

    /**
     * @param stopOnIndexFailures stop after {@value EnterpriseDiscovery#MAX_CONSECUTIVE_INDEX_FAILURES} failures in a
     *                            row (the index answering 504): the rest stay for the next run instead of each being
     *                            retried against a failing service. The in-process crawl of {@code run} uses it.
     */
    public CrawlStats crawl(int crawls, Integer tokenTarget, boolean stopOnIndexFailures)
            throws IOException, InterruptedException {
        Map<String, SourceType> typeByDomain = new HashMap<>();
        props.domains().forEach(d -> typeByDomain.put(d.domain(), d.type()));

        List<Crawl> latest = cdx.latestCrawls(crawls);
        Map<String, Crawl> crawlById = new HashMap<>();
        for (Crawl c : latest) {
            crawlById.put(c.id(), c);
            for (String domain : typeByDomain.keySet()) {
                if (repo.pagesKnown(c.id(), domain)) continue;
                try {
                    int pages = cdx.numPages(c, domain);
                    repo.addPages(c.id(), domain, pages);
                    log.info("index crawl={} domain={} pages={}", c.id(), domain, pages);
                } catch (IOException | RuntimeException e) {
                    log.warn("index page count failed crawl={} domain={} error=\"{}\" (retried next run)",
                            c.id(), domain, e.getMessage());
                }
            }
        }

        List<PageRef> pending = repo.pendingPages(props.maxPageAttempts()).stream()
                .filter(p -> crawlById.containsKey(p.crawl())).toList();
        int read = 0, failed = 0, newTokens = 0, failuresInARow = 0;
        for (PageRef p : pending) {
            if (stopOnIndexFailures && failuresInARow >= EnterpriseDiscovery.MAX_CONSECUTIVE_INDEX_FAILURES) {
                log.warn("crawl stopping: {} index failures in a row, {} pages left for the next run", failuresInARow,
                        pending.size() - read - failed);
                break;
            }
            if (tokenTarget != null && repo.countValidatable(props.maxTokenAttempts()) >= tokenTarget) {
                log.info("crawl stopping early: {} tokens queued (target {})", repo.countValidatable(
                        props.maxTokenAttempts()), tokenTarget);
                break;
            }
            SourceType type = typeByDomain.get(p.domain());
            try {
                List<String> urls = cdx.pageUrls(crawlById.get(p.crawl()), p.domain(), p.page());
                var tokens = new LinkedHashSet<String>();
                for (String url : urls) BoardTokenExtractor.extract(type, url).ifPresent(tokens::add);
                int added = repo.addTokens(type, tokens, p.crawl());
                repo.pageDone(p, tokens.size());
                read++;
                failuresInARow = 0;
                newTokens += added;
                log.info("crawl page {}/{} crawl={} domain={} page={} urls={} tokens={} new={}",
                        read + failed, pending.size(), p.crawl(), p.domain(), p.page(), urls.size(), tokens.size(),
                        added);
            } catch (IOException | RuntimeException e) {
                // One bad page must not stop the run: record it, it is retried on the next run.
                repo.pageFailed(p, e.getMessage());
                failed++;
                failuresInARow++;
                log.warn("crawl page failed crawl={} domain={} page={} error=\"{}\" (retried next run)",
                        p.crawl(), p.domain(), p.page(), e.getMessage());
            }
        }
        return new CrawlStats(read, failed, newTokens);
    }

    /** Validates up to {@code limit} pending boards (null = all), with bounded concurrency per ATS. */
    public ValidateStats validate(Integer limit) throws InterruptedException {
        return validate(limit, null, b -> true);
    }

    /**
     * @param pacer   shared by all validations of this call (a share of each host), or null
     * @param include boards to validate now; the others stay PENDING for a later run
     */
    public ValidateStats validate(Integer limit, com.cya.polling.HostPacer pacer,
                                  java.util.function.Predicate<DiscoveryRepository.Board> include)
            throws InterruptedException {
        var boards = repo.boardsToValidate(limit == null ? Integer.MAX_VALUE : limit, props.maxTokenAttempts())
                .stream().filter(include).toList();
        log.info("validate boards={}", boards.size());
        Map<SourceType, Semaphore> slots = new EnumMap<>(SourceType.class);
        Map<BoardValidator.Status, AtomicInteger> counts = new EnumMap<>(BoardValidator.Status.class);
        for (var s : BoardValidator.Status.values()) counts.put(s, new AtomicInteger());
        var done = new AtomicInteger();
        long t0 = System.nanoTime();

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (var b : boards) {
                Semaphore slot = slots.computeIfAbsent(b.ats(), k -> new Semaphore(props.validationConcurrency()));
                slot.acquire(); // bounds in-flight requests per ATS host; the rate limiter sets the pace
                executor.submit(() -> {
                    try {
                        var r = validator.validate(b.ats(), b.token(), pacer);
                        repo.validated(b.id(), r);
                        counts.get(r.status()).incrementAndGet();
                        int n = done.incrementAndGet();
                        if (n % 100 == 0 || n == boards.size()) {
                            double secs = (System.nanoTime() - t0) / 1e9;
                            log.info("validate progress {}/{} valid={} empty={} notFound={} error={} rate={}/s",
                                    n, boards.size(), counts.get(BoardValidator.Status.VALID),
                                    counts.get(BoardValidator.Status.EMPTY), counts.get(BoardValidator.Status.NOT_FOUND),
                                    counts.get(BoardValidator.Status.ERROR), String.format("%.1f", n / secs));
                        }
                    } catch (RuntimeException e) {
                        log.warn("validate failed ats={} token={} error=\"{}\"", b.ats(), b.token(), e.toString());
                    } finally {
                        slot.release();
                    }
                });
            }
        }
        Map<BoardValidator.Status, Integer> byStatus = new EnumMap<>(BoardValidator.Status.class);
        counts.forEach((k, v) -> byStatus.put(k, v.get()));
        return new ValidateStats(done.get(), byStatus);
    }

    public RegisterStats register() {
        return register(false);
    }

    /** @param queued register as QUEUED: BaselineAdmission paces the first syncs (inside {@code run}) */
    public RegisterStats register(boolean queued) {
        int created = 0, linked = 0;
        for (var b : repo.validUnregistered()) {
            if (repo.register(b, queued).registered()) created++;
            else linked++;
        }
        log.info("register created={} linkedExisting={}", created, linked);
        return new RegisterStats(created, linked);
    }

    /** First (baseline) poll of every discovered source that never synced; PollWorker tiers each one. */
    public SyncStats sync() throws InterruptedException {
        List<Long> ids = repo.unsyncedDiscoveredSources();
        List<CompanySource> todo = sources.findByIds(ids);
        log.info("sync sources={}", todo.size());
        var slots = new Semaphore(polling.maxConcurrent());
        var done = new AtomicInteger();
        var ok = new AtomicInteger();
        var us = new AtomicInteger();
        long t0 = System.nanoTime();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (CompanySource s : todo) {
                slots.acquire();
                executor.submit(() -> {
                    try {
                        PollOutcome o = worker.poll(s, false);
                        if (o.kind() != PollOutcome.Kind.FAILURE) ok.incrementAndGet();
                        if (o.pipeline() != null) us.addAndGet(o.pipeline().usJobs());
                        int n = done.incrementAndGet();
                        if (n % 50 == 0 || n == todo.size()) {
                            log.info("sync progress {}/{} ok={} usJobs={} rate={}/s", n, todo.size(), ok.get(),
                                    us.get(), String.format("%.1f", n / ((System.nanoTime() - t0) / 1e9)));
                        }
                    } finally {
                        slots.release();
                    }
                });
            }
        }
        return new SyncStats(done.get(), ok.get(), done.get() - ok.get(), us.get());
    }
}
