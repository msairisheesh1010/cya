package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "cya.http")
public record HttpProperties(Duration connectTimeout, Duration requestTimeout) {
    public HttpProperties {
        if (connectTimeout == null) connectTimeout = Duration.ofSeconds(5);
        if (requestTimeout == null) requestTimeout = Duration.ofSeconds(15);
    }
}
