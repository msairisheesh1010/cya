package com.cya.pipeline.classify;

import com.cya.pipeline.NormalizedJob.WorkMode;

import java.math.BigDecimal;
import java.util.List;

/**
 * Everything derived from a job's text and ATS hints. Pure output of {@link JobClassifier}.
 *
 * @param it          true for IT roles (CLAUDE.md §9); non-IT jobs are stored but not indexed
 * @param category    IT category, null when not IT
 * @param level       null when nothing in the title or description says (shown as "Not specified")
 * @param rule        id of the rule that decided IT / non-IT, for explaining decisions
 */
public record Classification(
        boolean it,
        String category,
        String subcategory,
        Level level,
        String rule,
        WorkMode workMode,
        EmploymentType employmentType,
        Sponsorship sponsorship,
        List<String> techTags,
        Salary salary) {

    public enum Level { INTERN, ENTRY, MID, SENIOR, STAFF_PLUS, MANAGER }

    public enum EmploymentType { FULL_TIME, CONTRACT, PART_TIME, INTERNSHIP, UNKNOWN }

    public enum Sponsorship { NO_SPONSORSHIP, SPONSORSHIP_AVAILABLE, NOT_MENTIONED }

    public enum SalaryPeriod { YEAR, HOUR }

    /**
     * Pay as posted ({@code min}/{@code max} in {@code period}), plus yearly equivalents for filtering and
     * sorting. Either bound may be null (a single figure sets both).
     */
    public record Salary(BigDecimal min, BigDecimal max, String currency, SalaryPeriod period,
                         BigDecimal minAnnual, BigDecimal maxAnnual) {}
}
