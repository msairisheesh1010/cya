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
 * Upserts seed/companies.yml into the registry at startup. Idempotent: companies are keyed by domain,
 * sources by source_key. Only static facts (name, URLs, config) are updated; runtime state such as
 * tier, validators, errors and status is never overwritten.
 */
@Component
@Order(0)
@ConditionalOnProperty(name = "cya.seed.enabled", havingValue = "true", matchIfMissing = true)
public class SeedLoader implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(SeedLoader.class);

    record SeedFile(List<SeedCompany> companies) {}

    record SeedCompany(String name, String domain, String careersUrl, String hqState, PollTier tier,
                       List<SeedSource> sources) {}

    record SeedSource(SourceType type, JsonNode config) {}

    private final JdbcClient jdbc;
    private final ObjectMapper json;
    private final Resource seed;

    public SeedLoader(JdbcClient jdbc, ObjectMapper json, @Value("${cya.seed.location}") Resource seed) {
        this.jdbc = jdbc;
        this.json = json;
        this.seed = seed;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) throws IOException {
        SeedFile file;
        try (InputStream in = seed.getInputStream()) {
            file = new ObjectMapper(new YAMLFactory()).findAndRegisterModules().readValue(in, SeedFile.class);
        }
        if (file.companies() == null) return;

        int sources = 0;
        for (SeedCompany c : file.companies()) {
            long companyId = jdbc.sql("""
                            INSERT INTO companies (name, domain, careers_url, hq_state)
                            VALUES (:name, :domain, :careersUrl, :hqState)
                            ON CONFLICT (domain) DO UPDATE SET name = EXCLUDED.name,
                                careers_url = EXCLUDED.careers_url, hq_state = EXCLUDED.hq_state
                            RETURNING id
                            """)
                    .param("name", c.name()).param("domain", c.domain().toLowerCase(Locale.ROOT))
                    .param("careersUrl", c.careersUrl()).param("hqState", c.hqState())
                    .query(Long.class).single();

            for (SeedSource s : c.sources()) {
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
        log.info("seed loaded companies={} sources={}", file.companies().size(), sources);
    }

    /** e.g. greenhouse:stripe — the type plus the config's first value (board token / site / board name). */
    static String sourceKey(SeedSource s) {
        String id = s.config().properties().stream().findFirst()
                .map(e -> e.getValue().asText()).orElse("default");
        return s.type().name().toLowerCase(Locale.ROOT) + ":" + id.toLowerCase(Locale.ROOT);
    }
}
