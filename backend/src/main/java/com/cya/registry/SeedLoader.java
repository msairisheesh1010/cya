package com.cya.registry;

import com.cya.adapters.SourceType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.Resource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Locale;

/**
 * Upserts the seed files (seed/companies.yml, seed/enterprise.yml; {@code cya.seed.location} is a
 * comma-separated list) into the registry at startup. Idempotent: companies are keyed by domain,
 * sources by source_key. Only static facts (name, URLs, config) are updated; runtime state such as
 * tier, validators, errors and status is never overwritten.
 */
@Component
@Order(0)
@ConditionalOnProperty(name = "cya.seed.enabled", havingValue = "true", matchIfMissing = true)
public class SeedLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedLoader.class);

    record SeedFile(List<SeedCompany> companies) {}

    /**
     * @param platform      what the fingerprinter detected (enterprise seed); kept for companies without a source
     * @param resolveStatus RESOLVED / UNSUPPORTED / UNRESOLVED / ERROR from the last `./cya resolve`
     * @param industry      documentation only
     */
    record SeedCompany(String name, String domain, String careersUrl, String hqState, PollTier tier,
                       List<SeedSource> sources, String platform, String resolveStatus, String resolveDetail,
                       String industry) {}

    record SeedSource(SourceType type, JsonNode config) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Resource[] seeds;

    public SeedLoader(JdbcClient jdbc, ObjectMapper json, @Value("${cya.seed.location}") Resource[] seeds) {
        this.jdbc = jdbc;
        this.json = json;
        this.seeds = seeds;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws IOException {
        for (Resource seed : seeds) {
            if (!seed.exists()) {
                log.warn("seed file missing: {}", seed.getDescription());
                continue;
            }
            load(seed);
        }
    }

    private void load(Resource seed) throws IOException {
        SeedFile file;
        try (InputStream in = seed.getInputStream()) {
            file = new ObjectMapper(new YAMLFactory()).findAndRegisterModules().readValue(in, SeedFile.class);
        }
        if (file.companies() == null) return;

        int sources = 0;
        for (SeedCompany c : file.companies()) {
            long companyId = jdbc.sql("""
                            INSERT INTO companies (name, domain, careers_url, hq_state, detected_platform,
                                                   resolve_status, resolve_detail, resolved_at)
                            VALUES (:name, :domain, :careersUrl, :hqState, :platform, :status, :detail,
                                    CASE WHEN CAST(:status AS TEXT) IS NULL THEN NULL ELSE now() END)
                            ON CONFLICT (domain) DO UPDATE SET name = EXCLUDED.name,
                                careers_url = EXCLUDED.careers_url, hq_state = EXCLUDED.hq_state,
                                detected_platform = COALESCE(EXCLUDED.detected_platform, companies.detected_platform),
                                resolve_status = COALESCE(EXCLUDED.resolve_status, companies.resolve_status),
                                resolve_detail = COALESCE(EXCLUDED.resolve_detail, companies.resolve_detail),
                                resolved_at = COALESCE(companies.resolved_at, EXCLUDED.resolved_at)
                            RETURNING id
                            """)
                    .param("name", c.name()).param("domain", c.domain().toLowerCase(Locale.ROOT))
                    .param("careersUrl", c.careersUrl()).param("hqState", c.hqState())
                    .param("platform", c.platform()).param("status", c.resolveStatus())
                    .param("detail", c.resolveDetail())
                    .query(Long.class).single();

            for (SeedSource s : c.sources() == null ? List.<SeedSource>of() : c.sources()) {
                jdbc.sql("""
                                INSERT INTO company_sources (company_id, source_key, source_type, config, poll_tier)
                                VALUES (:companyId, :key, :type, CAST(:config AS jsonb), :tier)
                                ON CONFLICT (source_key) DO UPDATE SET config = EXCLUDED.config,
                                    company_id = EXCLUDED.company_id
                                """)
                        .param("companyId", companyId).param("key", sourceKey(s))
                        .param("type", s.type().name()).param("config", json.writeValueAsString(s.config()))
                        .param("tier", (c.tier() != null ? c.tier() : PollTier.WARM).name())
                        .update();
                sources++;
            }
        }
        log.info("seed loaded file={} companies={} sources={}", seed.getFilename(), file.companies().size(), sources);
    }

    /** e.g. greenhouse:stripe, workday:capitalone/capital_one ({@link SourceKeys}). */
    static String sourceKey(SeedSource s) {
        var config = new java.util.LinkedHashMap<String, String>();
        s.config().properties().forEach(e -> config.put(e.getKey(), e.getValue().asText()));
        return SourceKeys.of(s.type(), config);
    }
}
