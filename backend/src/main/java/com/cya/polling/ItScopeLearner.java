package com.cya.polling;

import com.cya.adapters.RawJob;
import com.cya.polling.ItFamilies.Verdict;
import com.cya.registry.CompanySource;
import com.cya.registry.SourceRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Learns which of a source's job families hold IT jobs, after each full sync (which reads one family at a time and
 * tags every job with its family). HOT/WARM polls then query only those families.
 *
 * <p>A family is IT-relevant if its name says so ({@link ItFamilies}), or if the classifier found IT jobs in it:
 * at least {@value #MIN_IT_JOBS} that are at least {@value #MIN_IT_SHARE_PCT}% of its jobs, or any IT job in a
 * family whose name says nothing (UNMAPPED) unless that family is big and almost all non-IT ({@link #worthPolling}). Families named non-IT but full of IT jobs are included too: the data
 * wins, so the scope keeps recall. Families with an UNMAPPED name are logged. Re-learned daily, so a family that
 * starts posting IT jobs joins the scope within a day.
 */
@Component
public class ItScopeLearner {

    private static final Logger log = LoggerFactory.getLogger(ItScopeLearner.class);
    static final int MIN_IT_JOBS = 2;
    static final int MIN_IT_SHARE_PCT = 15;

    /** One family's numbers. jobs = listed in the full sync (all countries the search returns). */
    record FamilyStats(String id, String name, int listed, int usJobs, int itJobs, Verdict nameVerdict) {}

    private final JdbcClient jdbc;
    private final SourceRepository sources;
    private final ObjectMapper json;

    public ItScopeLearner(JdbcClient jdbc, SourceRepository sources, ObjectMapper json) {
        this.jdbc = jdbc;
        this.sources = sources;
        this.json = json;
    }

    public void learn(CompanySource source, List<RawJob> raws) {
        learn(source, raws, true);
    }

    /**
     * @param raws     the jobs of a full sync, tagged with {@link RawJob.Extra#FAMILY_ID}
     * @param complete false if the sync stopped early (a failed page, the machine slept): families it never reached
     *                 look empty, so the scope may only grow, never shrink, from such a sync
     */
    public void learn(CompanySource source, List<RawJob> raws, boolean complete) {
        String facet = null;
        Map<String, String> familyOf = new HashMap<>();
        Map<String, String> names = new LinkedHashMap<>();
        Map<String, Integer> listed = new HashMap<>();
        for (RawJob r : raws) {
            String id = r.extra(RawJob.Extra.FAMILY_ID);
            if (id == null) continue;
            facet = r.extra(RawJob.Extra.FAMILY_FACET);
            familyOf.put(r.externalId(), id);
            names.putIfAbsent(id, r.extra(RawJob.Extra.FAMILY_NAME));
            listed.merge(id, 1, Integer::sum);
        }
        var previous = sources.itScope(source.id());
        if (facet == null) {
            if (!complete) return; // maybe the sync never got to the families
            if (previous != null) {
                log.warn("it-scope cleared source={}: the full sync had no job family facet", source.sourceKey());
                sources.saveItScope(source.id(), null);
            }
            return;
        }

        Map<String, int[]> counts = new HashMap<>(); // familyId -> {usJobs, itJobs}
        jdbc.sql("SELECT external_id, is_it FROM jobs WHERE source_id = ? AND closed_at IS NULL")
                .param(source.id())
                .query((rs, n) -> {
                    String fam = familyOf.get(rs.getString(1));
                    if (fam != null) {
                        int[] c = counts.computeIfAbsent(fam, k -> new int[2]);
                        c[0]++;
                        if (rs.getBoolean(2)) c[1]++;
                    }
                    return null;
                }).list();

        List<FamilyStats> stats = new ArrayList<>();
        names.forEach((id, name) -> {
            int[] c = counts.getOrDefault(id, new int[2]);
            stats.add(new FamilyStats(id, name, listed.getOrDefault(id, 0), c[0], c[1], ItFamilies.verdict(name)));
        });
        ObjectNode scope = scope(facet, stats);
        if (!complete && previous != null && facet.equals(previous.path("facet").asText())) {
            keepPrevious(scope, previous);
            log.warn("it-scope from an incomplete full sync source={}: kept the previous IT families, added any new",
                    source.sourceKey());
        }
        var unmapped = stats.stream().filter(f -> f.nameVerdict() == Verdict.UNMAPPED)
                .map(f -> f.name() + " (" + f.usJobs() + " US jobs, " + f.itJobs() + " IT)").toList();
        if (!unmapped.isEmpty()) {
            log.warn("it-scope unmapped families source={} families={}", source.sourceKey(), unmapped);
        }
        log.info("it-scope learned source={} facet={} itFamilies={}/{} recall={} scopedListed={}/{}",
                source.sourceKey(), facet, scope.path("itIds").size(), stats.size(), scope.path("recall").asText(),
                scope.path("scopedListed").asInt(), scope.path("listed").asInt());
        // No IT family at all: nothing to scope to; cost-aware tiering handles the source (it will be COLD).
        sources.saveItScope(source.id(), scope.path("itIds").isEmpty() ? null : scope.toString());
    }

    /** The scope JSON for these family numbers. Pure, for tests. */
    ObjectNode scope(String facet, List<FamilyStats> stats) {
        ObjectNode root = json.createObjectNode();
        root.put("facet", facet);
        ArrayNode ids = root.putArray("itIds");
        ArrayNode families = root.putArray("families");
        int itTotal = 0, itInScope = 0, listedTotal = 0, scopedListed = 0;
        for (FamilyStats f : stats) {
            String reason;
            boolean it;
            boolean dataSaysIt = f.itJobs() >= MIN_IT_JOBS && f.itJobs() * 100 >= MIN_IT_SHARE_PCT * Math.max(1, f.usJobs());
            if (dataSaysIt) {
                it = true;
                reason = f.nameVerdict() == Verdict.IT ? "name+jobs" : "jobs";
            } else if (f.nameVerdict() == Verdict.IT) {
                it = true;
                reason = "name";
            } else if (f.nameVerdict() == Verdict.UNMAPPED && f.itJobs() > 0 && worthPolling(f)) {
                it = true;
                reason = "jobs (unmapped name)";
            } else if (f.nameVerdict() == Verdict.UNMAPPED && f.itJobs() > 0) {
                it = false;
                reason = "too costly for its IT jobs (unmapped name)";
            } else {
                it = false;
                reason = f.nameVerdict() == Verdict.NOT_IT ? "name" : "no IT jobs (unmapped name)";
            }
            if (it) ids.add(f.id());
            itTotal += f.itJobs();
            listedTotal += f.listed();
            if (it) {
                itInScope += f.itJobs();
                scopedListed += f.listed();
            }
            families.addObject().put("id", f.id()).put("name", f.name()).put("listed", f.listed())
                    .put("usJobs", f.usJobs()).put("itJobs", f.itJobs()).put("verdict", it ? "IT" : "NOT_IT")
                    .put("reason", reason).put("nameVerdict", f.nameVerdict().name());
        }
        root.put("itJobs", itTotal);
        root.put("itJobsInScope", itInScope);
        root.put("recall", itTotal == 0 ? 1.0 : Math.round(1000.0 * itInScope / itTotal) / 1000.0);
        root.put("listed", listedTotal);
        root.put("scopedListed", scopedListed);
        root.put("learnedAt", Instant.now().toString());
        return root;
    }

    /** An incomplete sync's scope: its IT families plus every previous one (it may only grow). */
    static void keepPrevious(ObjectNode scope, com.fasterxml.jackson.databind.JsonNode previous) {
        List<String> merged = new ArrayList<>(itIds(scope));
        for (String id : itIds(previous)) if (!merged.contains(id)) merged.add(id);
        ArrayNode ids = scope.putArray("itIds");
        merged.forEach(ids::add);
        scope.put("partial", true);
    }

    /**
     * A family with a few IT jobs in a sea of others (CVS "Internships and Devlpmt Pgms": 5 IT jobs among 2,833)
     * would cost far more list pages on every HOT poll than it yields; its IT jobs still arrive with the daily
     * full sync. Small families are always worth it.
     */
    static boolean worthPolling(FamilyStats f) {
        return f.listed() <= MAX_CHEAP_FAMILY || f.listed() <= (long) MAX_LISTED_PER_IT_JOB * f.itJobs();
    }

    static final int MAX_CHEAP_FAMILY = 200;
    static final int MAX_LISTED_PER_IT_JOB = 50;

    /** The families a scoped poll should query, from a stored scope; empty if none. */
    public static List<String> itIds(com.fasterxml.jackson.databind.JsonNode scope) {
        List<String> out = new ArrayList<>();
        if (scope != null) scope.path("itIds").forEach(n -> out.add(n.asText()));
        return out;
    }

    static final Set<String> KINDS = Set.of("BASELINE", "FULL", "SCOPED", "REGULAR");
}
