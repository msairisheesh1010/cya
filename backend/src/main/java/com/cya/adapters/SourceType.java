package com.cya.adapters;

/** Every kind of job source the registry can hold (CLAUDE.md §4). Stored as TEXT in company_sources. */
public enum SourceType {
    GREENHOUSE, LEVER, ASHBY, WORKDAY, ICIMS, SUCCESSFACTORS, ORACLE, SMARTRECRUITERS, JOBVITE,
    WORKABLE, BAMBOOHR, LEARNED_ENDPOINT, JSONLD, SITEMAP, PAGE_DIFF,
    CUSTOM_AMAZON, CUSTOM_MICROSOFT, CUSTOM_GOOGLE, CUSTOM_APPLE, CUSTOM_META
}
