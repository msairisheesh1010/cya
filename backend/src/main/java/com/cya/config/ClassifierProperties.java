package com.cya.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * {@code cya.classifier.*}: optional file-system paths that replace the bundled rule files, so rules can be
 * tuned without rebuilding. Empty = use classpath:classifier/it-rules.yml and tech-tags.yml.
 */
@ConfigurationProperties(prefix = "cya.classifier")
public record ClassifierProperties(String rulesPath, String tagsPath) {}
