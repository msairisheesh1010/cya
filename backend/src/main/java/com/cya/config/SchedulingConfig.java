package com.cya.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** @Scheduled jobs (poll scheduler, tier manager) only run in continuous mode. */
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "cya.polling.enabled", havingValue = "true")
public class SchedulingConfig {}
