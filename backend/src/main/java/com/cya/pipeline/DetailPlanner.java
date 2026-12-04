package com.cya.pipeline;

import com.cya.adapters.Details;
import com.cya.pipeline.classify.ItClassifier.TitleVerdict;
import com.cya.pipeline.classify.JobClassifier;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Decides, job by job during one fetch, whether the adapter should request the job's detail (description).
 * Order of priority:
 * <ol>
 *   <li>Titles that are clearly not IT never get a detail: the description could not make them IT, and
 *       non-IT jobs are never shown.</li>
 *   <li>New postings (source already synced, job not stored) always get it, without any cap: they are what
 *       users are alerted about.</li>
 *   <li>Stored jobs whose list fields changed get it too (uncapped), so their description is current.</li>
 *   <li>The baseline backlog (first sync, or stored without a description) gets it only while the per-poll
 *       budget lasts; the rest is picked up on later polls. A large employer's first sync is spread out
 *       instead of sending thousands of detail requests at once.</li>
 * </ol>
 * Adapters call this from one thread, but the counters are atomic anyway.
 */
public final class DetailPlanner implements Details {

    /** What one fetch asked for, for logs and the poll report. */
    public record Counts(int fresh, int changed, int backlog, int deferred, int skippedNotIt) {}

    private final Map<String, JobStore.Existing> existing;
    private final boolean baseline;
    private final JobClassifier classifier;
    private final AtomicInteger budget;
    private final AtomicInteger fresh = new AtomicInteger();
    private final AtomicInteger changed = new AtomicInteger();
    private final AtomicInteger backlog = new AtomicInteger();
    private final AtomicInteger deferred = new AtomicInteger();
    private final AtomicInteger skippedNotIt = new AtomicInteger();

    /**
     * @param existing      stored jobs of the source
     * @param baseline      the source never synced: every job is baseline backlog
     * @param backlogBudget detail requests allowed this poll for backlog jobs
     */
    public DetailPlanner(Map<String, JobStore.Existing> existing, boolean baseline, JobClassifier classifier,
                         int backlogBudget) {
        this.existing = existing;
        this.baseline = baseline;
        this.classifier = classifier;
        this.budget = new AtomicInteger(backlogBudget);
    }

    @Override
    public boolean known(String externalId) {
        return existing.containsKey(externalId);
    }

    @Override
    public boolean want(String externalId, String title, String listSignature) {
        JobStore.Existing e = existing.get(externalId);
        if (e != null && e.hasDescription() && !listChanged(e, listSignature)) return false;
        if (classifier.titleVerdict(title) == TitleVerdict.NOT_IT) {
            skippedNotIt.incrementAndGet();
            return false;
        }
        if (e == null && !baseline) {
            fresh.incrementAndGet();
            return true;
        }
        if (e != null && e.hasDescription()) { // list fields changed
            changed.incrementAndGet();
            return true;
        }
        if (budget.getAndDecrement() > 0) {
            backlog.incrementAndGet();
            return true;
        }
        deferred.incrementAndGet();
        return false;
    }

    private static boolean listChanged(JobStore.Existing e, String listSignature) {
        return listSignature != null && e.listHash() != null
                && !e.listHash().equals(Normalizer.listHash(listSignature));
    }

    public Counts counts() {
        return new Counts(fresh.get(), changed.get(), backlog.get(), deferred.get(), skippedNotIt.get());
    }
}
