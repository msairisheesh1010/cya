package com.cya.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * @Scheduled jobs run in server modes (search index flush and purge; with polling also the poll scheduler and
 * the daily re-tier). CLI commands turn them off with cya.scheduling.enabled=false.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "cya.scheduling.enabled", havingValue = "true", matchIfMissing = true)
public class SchedulingConfig {}
