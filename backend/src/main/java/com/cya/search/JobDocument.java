package com.cya.search;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.math.BigDecimal;
import java.util.List;

/**
 * One job as stored in Meilisearch. Times are epoch seconds (Meilisearch filters and sorts numbers).
 * Salary figures are as posted ({@code salaryPeriod}); the {@code *Annual} fields are for filtering and sorting.
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record JobDocument(
        long id,
        String title,
        String company,
        long companyId,
        String companyDomain,
        String url,
        String locationRaw,
        String city,
        String state,
        String country,
        String workMode,
        String locationConfidence,
        String category,
        String subcategory,
        String level,
        String employmentType,
        String sponsorship,
        List<String> techTags,
        BigDecimal salaryMin,
        BigDecimal salaryMax,
        String salaryCurrency,
        String salaryPeriod,
        BigDecimal salaryMinAnnual,
        BigDecimal salaryMaxAnnual,
        Long postedAt,
        long firstSeenAt,
        boolean baseline,
        boolean closed,
        Long closedAt,
        String userStatus,
        String description) {}
