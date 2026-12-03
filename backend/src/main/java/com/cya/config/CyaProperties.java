package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** Typed view of the {@code cya.*} settings in application.yml. */
@ConfigurationProperties(prefix = "cya")
public record CyaProperties(String contactEmail, Meili meili) {
    public record Meili(String url, String masterKey) {}
}
