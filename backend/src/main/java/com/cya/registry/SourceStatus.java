package com.cya.registry;

/** ACTIVE and DEGRADED sources are polled; BROKEN and DISABLED are skipped by the scheduler. */
/** QUEUED: registered by discovery, first sync not admitted yet (see BaselineAdmission); never polled. */
public enum SourceStatus { QUEUED, ACTIVE, DEGRADED, BROKEN, DISABLED }
