package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.EmploymentType;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Employment type: an internship title wins (a "full-time" summer internship is still an internship), then
 * the ATS's own field (Lever commitment, Ashby employmentType), then the title, then description phrases.
 */
public final class EmploymentTypeDetector {

    private static final Pattern TITLE_INTERN = Pattern.compile("\\b(intern|interns|internship|co ?op|extern|externship)\\b");
    private static final Pattern TITLE_CONTRACT = Pattern.compile(
            "\\b(contract|contractor|freelance|freelancer|temp|temporary|1099|c2c|corp to corp|contract to hire|seasonal|locum|locums|per diem|prn)\\b");
    private static final Pattern TITLE_PART = Pattern.compile("\\b(part ?time|pt)\\b");
    private static final Pattern TITLE_FULL = Pattern.compile("\\b(full ?time|ft)\\b");

    private static final Pattern DESC_INTERN = Pattern.compile(
            "\\b(this is an? (paid )?(summer |fall |spring )?internship|internship program|summer internship|intern(ship)? (role|position))\\b");
    private static final Pattern DESC_CONTRACT = Pattern.compile(
            "\\b(this is an? (\\d+[- ]month |\\d+[- ]week |short[- ]term |long[- ]term |temporary |fixed[- ]term |hourly )?(contract|contractor|temporary|temp|freelance|1099) (role|position|assignment|opportunity|engagement|job)"
                    + "|contract[- ]to[- ]hire|\\d+[- ](month|week) (contract|assignment)|contract (duration|length|term)\\b"
                    + "|fixed[- ]term contract|(w2|1099|c2c|corp[- ]to[- ]corp) (contract|only|position|role)|independent contractor"
                    + "|employment type:? ?contract)");
    private static final Pattern DESC_PART = Pattern.compile(
            "\\b(this is a part[- ]time|part[- ]time (role|position|job|opportunity|schedule|contract)|employment type:? ?part[- ]time)\\b");
    private static final Pattern DESC_FULL = Pattern.compile(
            "\\b(this is a full[- ]time|full[- ]time (role|position|job|opportunity|employee|employment|salaried|exempt|permanent|hire)"
                    + "|permanent (role|position)|employment type:? ?full[- ]time|job type:? ?full[- ]time|full[- ]time)\\b");

    private EmploymentTypeDetector() {}

    /** @param hint the ATS value ("Full-time", "FullTime", "Contract", "Intern"...) or null */
    public static EmploymentType detect(String hint, String normalizedTitle, String descriptionLower) {
        if (TITLE_INTERN.matcher(normalizedTitle).find()) return EmploymentType.INTERNSHIP;
        EmploymentType fromHint = fromHint(hint);
        if (fromHint != null) return fromHint;
        if (TITLE_CONTRACT.matcher(normalizedTitle).find()) return EmploymentType.CONTRACT;
        boolean part = TITLE_PART.matcher(normalizedTitle).find();
        boolean full = TITLE_FULL.matcher(normalizedTitle).find();
        if (part && !full) return EmploymentType.PART_TIME;
        if (full && !part) return EmploymentType.FULL_TIME;
        if (descriptionLower == null) return EmploymentType.UNKNOWN;
        if (DESC_INTERN.matcher(descriptionLower).find()) return EmploymentType.INTERNSHIP;
        if (DESC_CONTRACT.matcher(descriptionLower).find()) return EmploymentType.CONTRACT;
        if (DESC_PART.matcher(descriptionLower).find()) return EmploymentType.PART_TIME;
        if (DESC_FULL.matcher(descriptionLower).find()) return EmploymentType.FULL_TIME;
        return EmploymentType.UNKNOWN;
    }

    static EmploymentType fromHint(String hint) {
        if (hint == null) return null;
        String h = hint.toLowerCase(Locale.ROOT).replaceAll("[^a-z]", "");
        if (h.contains("intern") || h.contains("coop")) return EmploymentType.INTERNSHIP;
        if (h.contains("parttime")) return EmploymentType.PART_TIME;
        if (h.contains("contract") || h.contains("temp") || h.contains("freelance") || h.contains("seasonal")) {
            return EmploymentType.CONTRACT;
        }
        if (h.contains("fulltime") || h.equals("permanent") || h.equals("regular")) return EmploymentType.FULL_TIME;
        return null;
    }
}
