package com.cya.search;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.sql.Timestamp;
import java.util.List;

/**
 * {@code reindex}: rebuilds the search index from Postgres without downtime. Documents go into
 * {@code jobs_tmp}, which is then swapped with {@code jobs} in one atomic step, so searches keep working on
 * the old index until the new one is complete.
 * <p>
 * Dirty flags set before the rebuild started are cleared (the new index has those rows). Rows changed while it
 * ran stay dirty, and the next flush applies them to the new index.
 */
@Component
public class ReindexCommand {

    private static final Logger log = LoggerFactory.getLogger(ReindexCommand.class);
    private static final int BATCH = 5000;

    private final MeiliHttp meili;
    private final JobDocuments documents;
    private final JdbcClient jdbc;
    private final SearchSync sync;

    public ReindexCommand(MeiliHttp meili, JobDocuments documents, JdbcClient jdbc, SearchSync sync) {
        this.meili = meili;
        this.documents = documents;
        this.jdbc = jdbc;
        this.sync = sync;
    }

    public int run(String[] args) {
        if (!meili.healthy()) {
            System.err.println("Meilisearch is not reachable. Start it with: docker compose up -d meilisearch");
            return 1;
        }
        long t0 = System.nanoTime();
        // Taken from the database clock, like index_dirty_at.
        Timestamp started = jdbc.sql("SELECT now()").query(Timestamp.class).single();

        meili.deleteIndexIfExists(JobIndex.TMP);
        meili.createIndex(JobIndex.TMP, JobIndex.PRIMARY_KEY);
        meili.updateSettings(JobIndex.TMP, JobIndex.settings());

        long lastId = 0, count = 0;
        while (true) {
            List<JobDocument> page = documents.page(lastId, BATCH);
            if (page.isEmpty()) break;
            meili.addDocuments(JobIndex.TMP, page);
            count += page.size();
            lastId = page.getLast().id();
            log.info("reindex progress docs={}", count);
        }

        if (!meili.indexExists(JobIndex.NAME)) meili.createIndex(JobIndex.NAME, JobIndex.PRIMARY_KEY);
        meili.swapIndexes(JobIndex.NAME, JobIndex.TMP);
        meili.deleteIndexIfExists(JobIndex.TMP);

        int cleared = jdbc.sql("UPDATE jobs SET index_dirty_at = NULL WHERE index_dirty_at <= ?")
                .param(started).update();
        int caughtUp = sync.flush();

        Duration d = Duration.ofNanos(System.nanoTime() - t0);
        System.out.printf("reindexed %,d IT jobs into '%s' in %dm%02ds (dirty flags cleared %,d, changed during "
                        + "rebuild %,d)%n", count, JobIndex.NAME, d.toMinutes(), d.toSecondsPart(), cleared, caughtUp);
        var stats = meili.get("/indexes/" + JobIndex.NAME + "/stats");
        System.out.printf("index '%s': %,d documents at %s%n", JobIndex.NAME,
                stats.path("numberOfDocuments").asLong(), Instant.now());
        return 0;
    }
}
