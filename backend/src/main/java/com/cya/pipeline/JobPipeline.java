package com.cya.pipeline;

import com.cya.adapters.RawJob;
import com.cya.pipeline.classify.JobClassifier;
import com.cya.registry.CompanySource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Runs fetched jobs through: normalize -> dedupe within the batch -> US filter -> classify -> store (dedupe
 * vs DB, closed-job detection). Non-IT jobs are stored too (is_it = false) and simply never indexed.
 * Indexing and new-job events happen after the store commits (PollWorker).
 */
@Component
public class JobPipeline {

    private static final Logger log = LoggerFactory.getLogger(JobPipeline.class);

    /**
     * A board that suddenly lists nothing is more likely broken than empty: don't close every job on it.
     * Applies when it previously listed more than this many jobs.
     */
    static final int SUSPICIOUS_DROP_MIN_PREVIOUS = 5;

    /**
     * @param listed       jobs the source listed
     * @param usJobs       of those, US jobs kept
     * @param newJobs      newly detected postings (excludes baseline)
     * @param baselineJobs jobs inserted on the source's first sync
     * @param unchanged    true when the listing was identical to the previous successful poll
     * @param droppedSamples a few non-US / unparseable locations, for tuning the parser
     * @param newSamples   a few new (or, in dry runs, would-be-new) jobs
     */
    public record Result(int listed, int usJobs, int newJobs, int baselineJobs, int updated, int reopened,
                         int closed, boolean unchanged, String snapshotHash, List<String> droppedSamples,
                         List<NormalizedJob> newSamples, List<Long> newJobIds) {}

    private final Normalizer normalizer;
    private final JobClassifier classifier;
    private final JobStore store;

    public JobPipeline(Normalizer normalizer, JobClassifier classifier, JobStore store) {
        this.normalizer = normalizer;
        this.classifier = classifier;
        this.store = store;
    }

    public Result process(CompanySource source, List<RawJob> rawJobs, boolean complete, boolean dryRun) {
        return process(source, rawJobs, complete, dryRun, store.existing(source.id()));
    }

    /** Stored state of a source's jobs, read once per poll (the detail planner uses it before the fetch). */
    public Map<String, JobStore.Existing> existing(long sourceId) {
        return store.existing(sourceId);
    }

    /**
     * @param existing {@link #existing} as read before the fetch
     */
    public Result process(CompanySource source, List<RawJob> rawJobs, boolean complete, boolean dryRun,
                          Map<String, JobStore.Existing> existing) {
        // Normalize and dedupe within the batch (some boards list the same posting twice).
        Map<String, NormalizedJob> byId = new LinkedHashMap<>();
        Map<String, RawJob> rawById = new HashMap<>();
        for (RawJob raw : rawJobs) {
            try {
                NormalizedJob j = normalizer.normalize(raw);
                if (j.title() == null || j.url() == null) continue;
                if (byId.putIfAbsent(j.externalId(), j) == null) rawById.put(j.externalId(), raw);
            } catch (RuntimeException e) {
                log.warn("normalize failed source={} externalId={} error={}", source.sourceKey(), raw.externalId(),
                        e.toString());
            }
        }
        var listedIds = new LinkedHashSet<>(byId.keySet());

        // Jobs listed without their detail (the adapter skipped the request): unchanged ones are only marked
        // as seen; changed ones are rebuilt from the stored description and detail hints, never blanked.
        int version = classifier.version();
        Set<String> touchOnly = new HashSet<>();
        List<String> reuse = new ArrayList<>();
        for (NormalizedJob j : byId.values()) {
            JobStore.Existing e = existing.get(j.externalId());
            if (!j.us() || !j.detailPending() || e == null) continue;
            if (j.listHash().equals(e.listHash()) && Integer.valueOf(version).equals(e.classifierVersion())) {
                touchOnly.add(j.externalId());
            } else if (e.hasDescription()) {
                reuse.add(j.externalId());
            }
        }
        if (!reuse.isEmpty() && !dryRun) {
            store.stored(source.id(), reuse).forEach((id, stored) -> {
                RawJob raw = rawById.get(id);
                var extra = new java.util.TreeMap<>(stored.sourceHints());
                raw.extra().forEach((k, v) -> {
                    if (!RawJob.Extra.DETAIL_PENDING.equals(k)) extra.put(k, v);
                });
                byId.put(id, normalizer.normalize(new RawJob(raw.externalId(), raw.title(), raw.url(),
                        raw.locationRaw(), stored.descriptionText(), raw.postedAt(), raw.salaryRaw(), extra)));
            });
        }

        var us = new ArrayList<NormalizedJob>();
        var dropped = new ArrayList<String>();
        for (NormalizedJob j : byId.values()) {
            if (j.us()) {
                us.add(touchOnly.contains(j.externalId()) ? j : j.withClassification(classifier.classify(
                        new JobClassifier.Input(j.title(), j.descriptionText(), j.locationRaw(), j.locationRemote(),
                                j.sourceHints()))));
            } else if (dropped.size() < 8 && j.locationRaw() != null && !dropped.contains(j.locationRaw())) {
                dropped.add(j.locationRaw());
            }
        }

        String snapshot = snapshotHash(byId.values());
        boolean unchanged = snapshot.equals(source.lastHash());
        boolean baseline = source.neverSynced();
        boolean suspiciousDrop = byId.isEmpty() && source.lastJobCount() != null
                && source.lastJobCount() > SUSPICIOUS_DROP_MIN_PREVIOUS;
        if (suspiciousDrop) {
            log.warn("source listed 0 jobs (previously {}), skipping closed-job detection source={}",
                    source.lastJobCount(), source.sourceKey());
        }

        if (dryRun) {
            var wouldBeNew = us.stream().filter(j -> !existing.containsKey(j.externalId())).toList();
            int n = baseline ? 0 : wouldBeNew.size();
            return new Result(byId.size(), us.size(), n, baseline ? wouldBeNew.size() : 0, 0, 0, 0, unchanged,
                    snapshot, dropped, newest(wouldBeNew), List.of());
        }

        var saved = store.save(source.companyId(), source.id(), us, listedIds, complete && !suspiciousDrop, baseline,
                version, existing, touchOnly);
        int inserted = saved.insertedIds().size();
        var insertedIds = new HashSet<>(saved.insertedExternalIds());
        List<NormalizedJob> newSamples = baseline ? List.of()
                : newest(us.stream().filter(j -> insertedIds.contains(j.externalId())).toList());
        return new Result(byId.size(), us.size(), baseline ? 0 : inserted, baseline ? inserted : 0,
                saved.updated(), saved.reopened(), saved.closed(), unchanged, snapshot, dropped, newSamples,
                baseline ? List.of() : saved.insertedIds());
    }

    private static List<NormalizedJob> newest(List<NormalizedJob> jobs) {
        return jobs.stream()
                .sorted(Comparator.comparing(NormalizedJob::postedAt, Comparator.nullsLast(Comparator.reverseOrder())))
                .limit(3).toList();
    }

    /** Order-independent fingerprint of the listing; equal hashes mean nothing changed since last poll. */
    static String snapshotHash(java.util.Collection<NormalizedJob> jobs) {
        try {
            var md = MessageDigest.getInstance("SHA-256");
            // list-level hash: the same whether or not this poll fetched each job's detail
            jobs.stream().map(j -> j.externalId() + ":" + j.listHash()).sorted()
                    .forEach(s -> md.update((s + "\n").getBytes(StandardCharsets.UTF_8)));
            return HexFormat.of().formatHex(md.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
