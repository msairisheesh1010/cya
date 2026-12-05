package com.cya.polling;

import com.cya.adapters.SourceType;
import com.cya.config.PollingProperties;
import com.cya.pipeline.NormalizedJob;
import com.cya.registry.CompanySource;
import com.cya.registry.SourceRepository;
import com.cya.registry.SourceStatus;
import org.springframework.stereotype.Component;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * {@code poll-once [--dry-run] [--company=<name or key substring>] [--type=GREENHOUSE]}:
 * polls every matching source once, concurrently on virtual threads (per-host rate limits still apply),
 * and prints a summary table. With --dry-run nothing is written.
 */
@Component
public class PollOnceCommand {

    private final SourceRepository sources;
    private final PollWorker worker;
    private final PollingProperties props;
    private final PrintStream out = System.out;

    public PollOnceCommand(SourceRepository sources, PollWorker worker, PollingProperties props) {
        this.sources = sources;
        this.worker = worker;
        this.props = props;
    }

    public int run(String[] args) {
        boolean dryRun = false;
        String company = null;
        SourceType type = null;
        for (String a : args) {
            if (a.equals("--dry-run")) dryRun = true;
            else if (a.startsWith("--company=")) company = a.substring(10).toLowerCase(Locale.ROOT);
            else if (a.startsWith("--type=")) type = SourceType.valueOf(a.substring(7).toUpperCase(Locale.ROOT));
        }
        final String companyFilter = company;
        final SourceType typeFilter = type;

        List<CompanySource> selected = sources.findAll().stream()
                .filter(s -> s.status() != SourceStatus.DISABLED && s.status() != SourceStatus.QUEUED)
                .filter(s -> typeFilter == null || s.type() == typeFilter)
                .filter(s -> companyFilter == null || s.sourceKey().contains(companyFilter)
                        || s.companyName().toLowerCase(Locale.ROOT).contains(companyFilter))
                .toList();
        if (selected.isEmpty()) {
            out.println("No sources match.");
            return 1;
        }
        out.printf("%s %d source(s)%s...%n", dryRun ? "Dry run:" : "Polling", selected.size(),
                dryRun ? " (no writes, unconditional requests)" : "");

        List<PollOutcome> outcomes = pollAll(selected, dryRun);
        printTable(outcomes, dryRun);
        printSamples(outcomes, dryRun);

        long failed = outcomes.stream().filter(o -> o.kind() == PollOutcome.Kind.FAILURE).count();
        return failed == outcomes.size() ? 1 : 0;
    }

    private List<PollOutcome> pollAll(List<CompanySource> selected, boolean dryRun) {
        var slots = new Semaphore(props.maxConcurrent());
        var futures = new ArrayList<Future<PollOutcome>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (CompanySource s : selected) {
                futures.add(executor.submit(() -> {
                    slots.acquire();
                    try {
                        return worker.poll(s, dryRun);
                    } finally {
                        slots.release();
                    }
                }));
            }
        } // close() waits for all tasks
        var outcomes = new ArrayList<PollOutcome>();
        for (var f : futures) {
            try {
                outcomes.add(f.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            }
        }
        outcomes.sort(Comparator.comparing((PollOutcome o) -> o.source().type()).thenComparing(o -> o.source().sourceKey()));
        return outcomes;
    }

    private void printTable(List<PollOutcome> outcomes, boolean dryRun) {
        String fmt = "%-28s %-12s %5s %7s %6s %6s %8s %6s %6s %7s%n";
        out.println();
        out.printf(fmt, "SOURCE", "RESULT", "HTTP", "LISTED", "US", dryRun ? "NEW*" : "NEW", "BASELINE", "UPD",
                "CLOSED", "MS");
        int listed = 0, us = 0, newJobs = 0, baseline = 0, updated = 0, closed = 0, failures = 0, notModified = 0;
        for (PollOutcome o : outcomes) {
            var p = o.pipeline();
            out.printf(fmt, o.source().sourceKey(), o.kind(), o.httpStatus() == null ? "-" : o.httpStatus(),
                    p == null ? "-" : p.listed(), p == null ? "-" : p.usJobs(), p == null ? "-" : p.newJobs(),
                    p == null ? "-" : p.baselineJobs(), p == null ? "-" : p.updated(), p == null ? "-" : p.closed(),
                    o.durationMs());
            if (o.kind() == PollOutcome.Kind.FAILURE) {
                failures++;
                out.println("    ! " + o.error());
            }
            if (o.kind() == PollOutcome.Kind.NOT_MODIFIED) notModified++;
            if (p != null) {
                listed += p.listed();
                us += p.usJobs();
                newJobs += p.newJobs();
                baseline += p.baselineJobs();
                updated += p.updated();
                closed += p.closed();
            }
        }
        out.printf(fmt, "TOTAL", outcomes.size() + " src", "", listed, us, newJobs, baseline, updated, closed, "");

        Map<SourceType, int[]> byType = new EnumMap<>(SourceType.class);
        for (PollOutcome o : outcomes) {
            int[] t = byType.computeIfAbsent(o.source().type(), k -> new int[2]);
            t[0]++;
            if (o.pipeline() != null) t[1] += o.pipeline().usJobs();
        }
        out.println();
        byType.forEach((t, v) -> out.printf("  %-11s sources=%d usJobs=%d%n", t, v[0], v[1]));
        out.printf("  failures=%d notModified=%d new=%d baseline=%d closed=%d%n", failures, notModified, newJobs,
                baseline, closed);
        if (dryRun) out.println("  NEW* = would be new compared with the database (baseline if never synced).");
    }

    private void printSamples(List<PollOutcome> outcomes, boolean dryRun) {
        // A few recent US jobs per platform, so a dry run visibly shows data from each ATS.
        Map<SourceType, List<String>> samples = new LinkedHashMap<>();
        for (PollOutcome o : outcomes) {
            if (o.pipeline() == null) continue;
            var list = samples.computeIfAbsent(o.source().type(), k -> new ArrayList<>());
            for (NormalizedJob j : o.pipeline().newSamples()) {
                if (list.size() >= 3) break;
                list.add(String.format("%s — %s — %s%s", o.source().companyName(), j.title(),
                        j.city() == null ? (j.state() == null ? "US" : j.state()) : j.city() + ", " + j.state(),
                        j.workMode() == NormalizedJob.WorkMode.UNKNOWN ? "" : " (" + j.workMode() + ")"));
            }
        }
        if (samples.values().stream().anyMatch(l -> !l.isEmpty())) {
            out.println();
            out.println(dryRun ? "Sample US jobs:" : "New jobs:");
            samples.forEach((t, l) -> l.forEach(s -> out.println("  [" + t + "] " + s)));
        }
        if (dryRun) {
            out.println();
            out.println("Sample locations dropped as non-US/unknown (for tuning LocationParser):");
            outcomes.stream().filter(o -> o.pipeline() != null)
                    .flatMap(o -> o.pipeline().droppedSamples().stream().limit(2)
                            .map(l -> "  " + o.source().sourceKey() + ": " + l))
                    .limit(24).forEach(out::println);
        }
    }
}
