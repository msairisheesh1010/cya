package com.cya.discovery;

import com.cya.adapters.SourceType;

/**
 * Hiring platforms the fingerprinter recognizes. {@link #sourceType()} is the adapter that polls it, or null for
 * platforms detected but not (yet) pollable: those companies are kept as Phase 6 candidates.
 */
public enum Platform {
    GREENHOUSE("Greenhouse", SourceType.GREENHOUSE),
    LEVER("Lever", SourceType.LEVER),
    ASHBY("Ashby", SourceType.ASHBY),
    WORKDAY("Workday", SourceType.WORKDAY),
    ICIMS("iCIMS", SourceType.ICIMS),
    SUCCESSFACTORS("SAP SuccessFactors", SourceType.SUCCESSFACTORS),
    ORACLE("Oracle Recruiting Cloud", SourceType.ORACLE),
    TALEO("Oracle Taleo", null),           // detect-only (approved plan)
    SMARTRECRUITERS("SmartRecruiters", SourceType.SMARTRECRUITERS),
    JOBVITE("Jobvite", SourceType.JOBVITE),
    WORKABLE("Workable", SourceType.WORKABLE),
    BAMBOOHR("BambooHR", SourceType.BAMBOOHR),
    PHENOM("Phenom", null),
    EIGHTFOLD("Eightfold", null),
    AVATURE("Avature", null),
    UKG("UKG (UltiPro)", null),
    ADP("ADP", null),
    DAYFORCE("Dayforce", null),
    PAYLOCITY("Paylocity", null);

    private final String label;
    private final SourceType sourceType;

    Platform(String label, SourceType sourceType) {
        this.label = label;
        this.sourceType = sourceType;
    }

    public String label() {
        return label;
    }

    /** The adapter for this platform, or null if detection is all we can do today. */
    public SourceType sourceType() {
        return sourceType;
    }
}
