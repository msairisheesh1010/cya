package com.cya.registry;

import com.cya.adapters.SourceType;
import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;

/** One pollable job source of a company (a row of company_sources, joined with the company name). */
public record CompanySource(
        long id,
        long companyId,
        String companyName,
        String sourceKey,
        SourceType type,
        JsonNode config,
        PollTier tier,
        Instant nextPollAt,
        String etag,
        String lastModified,
        String lastHash,
        Instant lastSuccessAt,
        Integer lastJobCount,
        int consecutiveErrors,
        SourceStatus status) {

    /** True until the first successful sync: its jobs are baseline, not "new". */
    public boolean neverSynced() {
        return lastSuccessAt == null;
    }
}
