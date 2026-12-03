package com.cya.polling;

import com.cya.config.PollingProperties;
import com.cya.registry.SourceRepository;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Continuous polling (CLAUDE.md §7). Every tick it claims as many due sources as there are free worker
 * slots and polls each on its own virtual thread. Per-host politeness is enforced by HostRateLimiter, so
 * max-concurrent only bounds DB/memory pressure, not request rate.
 */
@Component
@ConditionalOnProperty(name = "cya.polling.enabled", havingValue = "true")
public class Scheduler {

    private static final Logger log = LoggerFactory.getLogger(Scheduler.class);

    private final SourceRepository sources;
    private final PollWorker worker;
    private final PollingProperties props;
    private final Semaphore slots;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public Scheduler(SourceRepository sources, PollWorker worker, PollingProperties props) {
        this.sources = sources;
        this.worker = worker;
        this.props = props;
        this.slots = new Semaphore(props.maxConcurrent());
        log.info("polling scheduler enabled tick={} maxConcurrent={}", props.tickInterval(), props.maxConcurrent());
    }

    @Scheduled(fixedDelayString = "${cya.polling.tick-interval}", initialDelay = 1000)
    public void tick() {
        int free = slots.availablePermits();
        if (free == 0) return;
        try {
            var due = sources.claimDue(free, props.lease());
            for (var source : due) {
                slots.acquireUninterruptibly();
                executor.submit(() -> {
                    try {
                        worker.poll(source, false);
                    } finally {
                        slots.release();
                    }
                });
            }
        } catch (RuntimeException e) {
            log.error("scheduler tick failed error=\"{}\"", e.toString());
        }
    }

    @PreDestroy
    void shutdown() throws InterruptedException {
        executor.shutdown();
        if (!executor.awaitTermination(20, TimeUnit.SECONDS)) executor.shutdownNow();
    }
}
