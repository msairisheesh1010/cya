package com.cya.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Keeps Meilisearch in step with Postgres. Every change to a job sets {@code jobs.index_dirty_at} in the same
 * transaction (a durable outbox), so a crash or a Meilisearch outage loses nothing: the next flush catches up.
 * <p>
 * flush(): read dirty rows, upsert the IT ones still in retention, delete the rest, wait for Meilisearch,
 * then clear the flag only where {@code index_dirty_at} is unchanged (a row changed again meanwhile stays
 * dirty for the next flush). One flush runs at a time; a caller that finds one running waits for it and
 * then runs its own, so its changes are always included when it returns.
 */
@Component
public class SearchSync {

    private static final Logger log = LoggerFactory.getLogger(SearchSync.class);
    private static final int BATCH = 1000;

    private record Dirty(long id, Timestamp at) {}

    private final JdbcClient jdbc;
    private final JdbcTemplate template;
    private final JobDocuments documents;
    private final MeiliHttp meili;
    private final ReentrantLock lock = new ReentrantLock();
    private final boolean enabled;
    private volatile boolean indexReady;

    public SearchSync(JdbcClient jdbc, JdbcTemplate template, JobDocuments documents, MeiliHttp meili,
                      @Value("${cya.search.sync-enabled:true}") boolean enabled) {
        this.jdbc = jdbc;
        this.template = template;
        this.documents = documents;
        this.meili = meili;
        this.enabled = enabled;
    }

    /** Server start: apply current index settings right away (searches may come before the first flush). */
    @EventListener(ApplicationReadyEvent.class)
    void onStart() {
        if (!enabled) return;
        try {
            ensureIndex();
        } catch (RuntimeException e) {
            log.warn("search index setup failed, will retry on next flush error={}", e.getMessage());
        }
    }

    /** Creates the index (with settings) if it does not exist yet. Settings are re-applied on every start. */
    public void ensureIndex() {
        if (indexReady) return;
        if (!meili.indexExists(JobIndex.NAME)) meili.createIndex(JobIndex.NAME, JobIndex.PRIMARY_KEY);
        meili.updateSettings(JobIndex.NAME, JobIndex.settings());
        indexReady = true;
    }

    /** @return documents upserted + deleted */
    public int flush() {
        lock.lock();
        try {
            ensureIndex();
            int total = 0;
            while (true) {
                List<Dirty> dirty = jdbc.sql("""
                                SELECT id, index_dirty_at FROM jobs WHERE index_dirty_at IS NOT NULL
                                ORDER BY index_dirty_at, id LIMIT ?
                                """)
                        .param(BATCH)
                        .query((rs, n) -> new Dirty(rs.getLong(1), rs.getTimestamp(2))).list();
                if (dirty.isEmpty()) return total;
                List<Long> ids = dirty.stream().map(Dirty::id).toList();
                List<JobDocument> docs = documents.byIds(ids);
                Set<Long> keep = new HashSet<>();
                docs.forEach(d -> keep.add(d.id()));
                List<Long> remove = new ArrayList<>();
                for (Long id : ids) if (!keep.contains(id)) remove.add(id);
                meili.addDocuments(JobIndex.NAME, docs);
                meili.deleteDocuments(JobIndex.NAME, remove);
                template.batchUpdate("UPDATE jobs SET index_dirty_at = NULL WHERE id = ? AND index_dirty_at = ?",
                        dirty, 500, (ps, d) -> {
                            ps.setLong(1, d.id());
                            ps.setTimestamp(2, d.at());
                        });
                total += dirty.size();
                if (dirty.size() < BATCH) return total;
            }
        } finally {
            lock.unlock();
        }
    }

    /** Flush, logging instead of throwing (Meilisearch down must not fail a poll; rows stay dirty). */
    public int flushQuietly() {
        try {
            return flush();
        } catch (RuntimeException e) {
            indexReady = false;
            log.warn("search flush failed, will retry error={}", e.getMessage());
            return -1;
        }
    }

    /** Safety net for changes made outside a poll (classify command, status updates that failed to flush...). */
    @Scheduled(fixedDelayString = "${cya.search.flush-interval:30s}", initialDelayString = "${cya.search.flush-interval:30s}")
    void scheduledFlush() {
        int n = flushQuietly();
        if (n > 0) log.info("search flush docs={}", n);
    }

    /** Jobs closed longer than the retention period leave the index. */
    @Scheduled(cron = "${cya.search.purge-cron:0 30 4 * * *}")
    void purgeClosed() {
        try {
            long cutoff = Instant.now().minusSeconds(JobIndex.CLOSED_RETENTION_DAYS * 86_400L).getEpochSecond();
            meili.deleteDocumentsByFilter(JobIndex.NAME, "closed = true AND closedAt < " + cutoff);
            log.info("search purge closed before={}", cutoff);
        } catch (RuntimeException e) {
            log.warn("search purge failed error={}", e.getMessage());
        }
    }
}
