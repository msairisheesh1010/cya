package com.cya.registry;

/** ACTIVE and DEGRADED sources are polled; BROKEN and DISABLED are skipped by the scheduler. */
public enum SourceStatus { ACTIVE, DEGRADED, BROKEN, DISABLED }
