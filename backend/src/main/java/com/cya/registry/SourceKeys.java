package com.cya.registry;

import com.cya.adapters.SourceType;

import java.net.URI;
import java.util.Locale;
import java.util.Map;

/**
 * The stable, human-readable identity of a source (company_sources.source_key). Single-token platforms use the
 * token (greenhouse:stripe, as before). Per-tenant platforms use what identifies one job site, so two Workday
 * sites of one tenant are two sources: workday:capitalone/capital_one, oracle:jpmc.fa.oraclecloud.com/cx_1001.
 */
public final class SourceKeys {

    private SourceKeys() {}

    public static String of(SourceType type, Map<String, String> config) {
        String id = switch (type) {
            case WORKDAY -> config.get("tenant") + "/" + config.get("site");
            case ORACLE -> config.get("host") + "/" + config.get("siteNumber");
            case SUCCESSFACTORS -> URI.create(config.get("baseUrl")).getHost();
            default -> config.values().stream().findFirst().orElse("default");
        };
        return type.name().toLowerCase(Locale.ROOT) + ":" + id.toLowerCase(Locale.ROOT);
    }
}
