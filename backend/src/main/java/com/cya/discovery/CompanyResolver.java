package com.cya.discovery;

import com.cya.discovery.PlatformFingerprinter.Detection;
import com.cya.discovery.PlatformFingerprinter.Status;
import com.cya.discovery.PlatformSignals.Where;
import com.cya.registry.PollTier;
import com.cya.registry.SourceKeys;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.net.URI;
import java.util.Locale;
import java.util.Set;

/**
 * "Paste a careers URL": fingerprint it, check the source answers with jobs, then register the company and a
 * source due for polling now. Its first poll is the baseline (existing jobs are not "new"); after that every
 * new posting is. Companies on platforms without an adapter are still stored with what was detected
 * (resolve_status UNSUPPORTED): that list is the Phase 6 backlog.
 */
@Service
public class CompanyResolver {

    private static final Logger log = LoggerFactory.getLogger(CompanyResolver.class);

    /** Overall outcome; ERROR = platform found but its source didn't answer with a job list. */
    public enum Outcome { RESOLVED, UNSUPPORTED, UNRESOLVED, ERROR }

    public record Request(String careersUrl, String name, String domain, PollTier tier, String origin) {}

    public record Resolution(Outcome outcome, String detail, Detection detection, SourceProbe.Result probe,
                             Long companyId, String companyName, String domain, Long sourceId, String sourceKey,
                             boolean created) {}

    private static final Set<String> CAREER_PREFIXES = Set.of("www", "careers", "career", "jobs", "job", "work",
            "join", "hiring", "talent", "recruiting", "apply", "opportunities");

    private static final Set<String> SHARED_HOSTS = Set.of("boards.greenhouse.io", "job-boards.greenhouse.io",
            "jobs.lever.co", "jobs.ashbyhq.com", "jobs.jobvite.com", "apply.workable.com", "jobs.smartrecruiters.com",
            "careers.smartrecruiters.com");

    private final PlatformFingerprinter fingerprinter;
    private final SourceProbe probe;
    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final TransactionTemplate tx;

    public CompanyResolver(PlatformFingerprinter fingerprinter, SourceProbe probe, JdbcClient jdbc, ObjectMapper json,
                           TransactionTemplate tx) {
        this.fingerprinter = fingerprinter;
        this.probe = probe;
        this.jdbc = jdbc;
        this.json = json;
        this.tx = tx;
    }

    /** Detection + probe, no writes (the UI's "check" before adding). */
    public Resolution preview(String careersUrl, boolean allowBrowser) {
        Detection d = fingerprinter.detect(careersUrl, allowBrowser);
        SourceProbe.Result p = d.status() == Status.RESOLVED ? probe.probe(d.sourceType(), d.config()) : null;
        String domain = domainFor(careersUrl);
        return new Resolution(outcome(d, p), detail(d, p), d, p, null, null, domain, null,
                d.status() == Status.RESOLVED ? SourceKeys.of(d.sourceType(), d.config()) : null, false);
    }

    /** Detect, probe and register. Idempotent: the same URL again links to the existing company/source. */
    public Resolution add(Request req, boolean allowBrowser) {
        Resolution r = preview(req.careersUrl(), allowBrowser);
        String domain = req.domain() != null && !req.domain().isBlank()
                ? req.domain().trim().toLowerCase(Locale.ROOT) : r.domain();
        String name = req.name() != null && !req.name().isBlank() ? req.name().trim() : humanize(domain);
        String origin = req.origin() == null ? "MANUAL" : req.origin();
        PollTier tier = req.tier() == null ? PollTier.WARM : req.tier();

        record Ids(long company, Long source, boolean created) {}
        Ids ids = tx.execute(st -> {
            Detection d = r.detection();
            long companyId = jdbc.sql("""
                            INSERT INTO companies (name, domain, careers_url, detected_platform, resolve_status,
                                                   resolve_detail, resolve_evidence, resolved_at)
                            VALUES (:name, :domain, :url, :platform, :status, :detail, CAST(:evidence AS jsonb), now())
                            ON CONFLICT (domain) DO UPDATE SET careers_url = EXCLUDED.careers_url,
                                detected_platform = EXCLUDED.detected_platform, resolve_status = EXCLUDED.resolve_status,
                                resolve_detail = EXCLUDED.resolve_detail, resolve_evidence = EXCLUDED.resolve_evidence,
                                resolved_at = now()
                            RETURNING id
                            """)
                    .param("name", name).param("domain", domain).param("url", req.careersUrl())
                    .param("platform", d.platform() == null ? null : d.platform().name())
                    .param("status", r.outcome().name()).param("detail", r.detail())
                    .param("evidence", evidenceJson(d))
                    .query(Long.class).single();
            if (r.outcome() != Outcome.RESOLVED) return new Ids(companyId, null, false);

            Long sourceId = jdbc.sql("""
                            INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier,
                                                         next_poll_at, origin)
                            VALUES (?, ?, ?, CAST(? AS jsonb), ?, now(), ?)
                            ON CONFLICT (source_key) DO NOTHING
                            RETURNING id
                            """)
                    .params(companyId, r.sourceKey(), d.sourceType().name(), toJson(d.config()), tier.name(), origin)
                    .query(Long.class).optional().orElse(null);
            boolean created = sourceId != null;
            if (!created) {
                sourceId = jdbc.sql("SELECT id FROM company_sources WHERE source_key = ?").param(r.sourceKey())
                        .query(Long.class).single();
            }
            return new Ids(companyId, sourceId, created);
        });
        log.info("company resolve url={} outcome={} platform={} source={} created={}", req.careersUrl(), r.outcome(),
                r.detection().platform(), r.sourceKey(), ids.created());
        return new Resolution(r.outcome(), r.detail(), r.detection(), r.probe(), ids.company(), name, domain,
                ids.source(), r.sourceKey(), ids.created());
    }

    static Outcome outcome(Detection d, SourceProbe.Result p) {
        return switch (d.status()) {
            case UNRESOLVED -> Outcome.UNRESOLVED;
            case UNSUPPORTED -> Outcome.UNSUPPORTED;
            case RESOLVED -> p != null && (p.status() == SourceProbe.Status.VALID || p.status() == SourceProbe.Status.EMPTY)
                    ? Outcome.RESOLVED : Outcome.ERROR;
        };
    }

    static String detail(Detection d, SourceProbe.Result p) {
        return switch (d.status()) {
            case UNRESOLVED -> unresolvedReason(d) + (d.notes().isEmpty() ? "" : " (" + String.join("; ", d.notes()) + ")");
            case UNSUPPORTED -> d.platform().label() + " detected; no adapter yet";
            case RESOLVED -> p == null ? null : switch (p.status()) {
                case VALID -> d.platform().label() + ": " + (p.partial() ? "at least " : "") + p.jobCount() + " jobs"
                        + (p.usJobCount() == null ? "" : ", " + p.usJobCount() + " in the US");
                case EMPTY -> d.platform().label() + ": live, no open jobs right now";
                case NOT_FOUND, ERROR -> d.platform().label() + " source did not answer: " + p.error();
            };
        };
    }

    /** Why nothing was found, so the Phase 6 list says what kind of work each company needs. */
    static String unresolvedReason(Detection d) {
        if (d.notes().stream().anyMatch(n -> n.startsWith("robots.txt"))) return "robots.txt disallows the careers page";
        if (d.notes().stream().anyMatch(n -> n.matches("HTTP (401|403|429) .*"))) {
            return "blocked: the site refuses automated requests";
        }
        return "no hiring platform found";
    }

    /**
     * The company's domain: careers.acme.com → acme.com. A platform-hosted URL (acme.wd5.myworkdayjobs.com) is
     * kept whole, since the platform's domain is not the company's.
     */
    static String domainFor(String careersUrl) {
        URI uri = PlatformFingerprinter.normalize(careersUrl);
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (SHARED_HOSTS.contains(host)) {
            // one host for every customer, the tenant is the first path segment: keep it so domains stay unique
            String path = uri.getPath() == null ? "" : uri.getPath();
            String first = path.replaceAll("^/+", "").split("/")[0].toLowerCase(Locale.ROOT);
            return first.isEmpty() ? host : host + "/" + first;
        }
        if (!PlatformSignals.fromUrl("https://" + host + "/", Where.INPUT_URL).isEmpty()) return host;
        String[] p = host.split("\\.");
        if (p.length > 2 && CAREER_PREFIXES.contains(p[0])) return host.substring(p[0].length() + 1);
        return host;
    }

    static String humanize(String domain) {
        String label = domain.split("\\.")[0];
        return BoardConfigs.humanize(label);
    }

    private String evidenceJson(Detection d) {
        var node = json.createObjectNode();
        node.put("finalUrl", d.finalUrl());
        node.put("confidence", d.confidence() == null ? null : d.confidence().name());
        node.put("usedBrowser", d.usedBrowser());
        var ev = node.putArray("evidence");
        d.evidence().forEach(e -> ev.addObject().put("platform", e.platform().name()).put("where", e.where().name())
                .put("value", e.value()));
        var notes = node.putArray("notes");
        d.notes().forEach(notes::add);
        return node.toString();
    }

    private String toJson(Object o) {
        try {
            return json.writeValueAsString(o);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

}
