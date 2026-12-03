package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.Level;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Seniority from title keywords, else from years of experience in the description; null when neither says.
 * <p>
 * Title precedence: INTERN > MANAGER > STAFF_PLUS > SENIOR > ENTRY > MID. Product, project and program
 * managers are individual contributors: their "manager" is ignored and their level comes from words like
 * Senior or Principal. "Architect" and "Lead" mean SENIOR; Principal / Distinguished / Staff make STAFF_PLUS.
 */
public final class LevelDetector {

    private static final Pattern INTERN = Pattern.compile(
            "\\b(intern|interns|internship|co ?op|extern|externship|summer (associate|analyst) program)\\b");
    // IC roles whose title says "manager"; removed before looking for MANAGER words.
    private static final Pattern IC_MANAGER = Pattern.compile(
            "\\b((senior |staff |principal |lead )?(technical |associate |group )?(product|project|program|delivery|release) manager)s?\\b");
    private static final Pattern NOT_STAFF = Pattern.compile("\\b(member of (the )?technical staff|chief of staff|staff accountant|staffing)\\b");
    private static final Pattern MANAGER = Pattern.compile(
            "\\b(manager|managers|director|directors|head of|vp|vice president|svp|evp|chief|cto|cio|ciso|cpo|supervisor)\\b");
    private static final Pattern STAFF_PLUS = Pattern.compile("\\b(staff|principal|distinguished|fellow)\\b");
    private static final Pattern SENIOR = Pattern.compile("\\b(senior|lead|leads|architect|iv|v)\\b");
    private static final Pattern ENTRY = Pattern.compile(
            "\\b(junior|entry level|entry|new grad|new graduate|graduate|graduates|early career|apprentice|trainee|i|1|level 1)\\b|^associate\\b|\\bassociate (software|data|product|engineer|developer|analyst|it|technical|security|solutions|cloud|qa|test|systems|network|ux|product designer)\\b");
    private static final Pattern MID = Pattern.compile("\\b(ii|iii|2|3|mid|mid level|intermediate|level 2|level 3)\\b");

    // "5+ years", "3-5 years", "minimum of 2 years", "at least 4 yrs" ... followed or preceded by "experience".
    private static final Pattern YEARS = Pattern.compile(
            "\\b(\\d{1,2})\\s*\\+?\\s*(?:(?:-|–|to)\\s*\\d{1,2}\\s*\\+?\\s*)?(?:years?|yrs?)\\b");

    private LevelDetector() {}

    /** @param normalizedTitle from {@link TitleNormalizer}; descriptionLower may be null */
    public static Level detect(String normalizedTitle, String descriptionLower) {
        Level fromTitle = fromTitle(normalizedTitle);
        if (fromTitle != null) return fromTitle;
        return descriptionLower == null ? null : fromYears(descriptionLower);
    }

    static Level fromTitle(String t) {
        if (INTERN.matcher(t).find()) return Level.INTERN;
        String noIc = IC_MANAGER.matcher(t).replaceAll(" ");
        if (MANAGER.matcher(noIc).find()) return Level.MANAGER;
        String noStaffNoise = NOT_STAFF.matcher(t).replaceAll(" ");
        if (STAFF_PLUS.matcher(noStaffNoise).find()) return Level.STAFF_PLUS;
        if (SENIOR.matcher(t).find()) return Level.SENIOR;
        if (ENTRY.matcher(t).find()) return Level.ENTRY;
        if (MID.matcher(t).find()) return Level.MID;
        return null;
    }

    /** The first "N years ... experience" requirement: 0-2 ENTRY, 3-4 MID, 5-7 SENIOR, 8+ STAFF_PLUS. */
    static Level fromYears(String d) {
        Matcher m = YEARS.matcher(d);
        while (m.find()) {
            int after = Math.min(d.length(), m.end() + 80);
            int before = Math.max(0, m.start() - 40);
            boolean experience = d.substring(m.end(), after).contains("experience")
                    || d.substring(before, m.start()).contains("experience");
            if (!experience) continue;
            int years = Integer.parseInt(m.group(1));
            if (years > 25) continue;
            if (years <= 2) return Level.ENTRY;
            if (years <= 4) return Level.MID;
            if (years <= 7) return Level.SENIOR;
            return Level.STAFF_PLUS;
        }
        return null;
    }
}
