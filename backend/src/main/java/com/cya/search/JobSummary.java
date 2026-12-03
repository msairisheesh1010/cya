package com.cya.search;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

/**
 * A job card: what the feed, the SSE stream and notifications show. A baseline card shows "Posted <date>"
 * ({@code freshAt}); a job detected later shows "Detected X ago" ({@code firstSeenAt}).
 */
public record JobSummary(
        long id,
        String title,
        String company,
        String companyDomain,
        String url,
        String location,
        String city,
        String state,
        String workMode,
        String category,
        String subcategory,
        String level,
        String employmentType,
        String sponsorship,
        String locationConfidence,
        List<String> techTags,
        Salary salary,
        Instant postedAt,
        Instant firstSeenAt,
        Instant freshAt,
        boolean isBaseline,
        boolean closed,
        String userStatus) {

    /** Pay as posted; {@code period} is YEAR or HOUR. */
    public record Salary(BigDecimal min, BigDecimal max, String currency, String period, BigDecimal minAnnual,
                         BigDecimal maxAnnual) {}

    public static JobSummary from(JobDocument d) {
        Salary salary = d.salaryMin() == null && d.salaryMax() == null ? null
                : new Salary(d.salaryMin(), d.salaryMax(), d.salaryCurrency(), d.salaryPeriod(), d.salaryMinAnnual(),
                d.salaryMaxAnnual());
        return new JobSummary(d.id(), d.title(), d.company(), d.companyDomain(), d.url(), d.locationRaw(), d.city(),
                d.state(), d.workMode(), d.category(), d.subcategory(), d.level(), d.employmentType(), d.sponsorship(),
                d.locationConfidence(), d.techTags(), salary,
                d.postedAt() == null ? null : Instant.ofEpochSecond(d.postedAt()),
                Instant.ofEpochSecond(d.firstSeenAt()), Instant.ofEpochSecond(d.freshAt()), d.isBaseline(), d.closed(),
                d.userStatus());
    }
}
