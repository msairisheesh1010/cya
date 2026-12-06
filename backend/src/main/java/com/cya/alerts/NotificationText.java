package com.cya.alerts;

import com.cya.search.JobSummary;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The words of a notification: shared by every channel, so push and a future email say the same thing. */
public final class NotificationText {

    private static final Map<String, String> LEVELS = Map.of(
            "INTERN", "Intern", "ENTRY", "Entry level", "MID", "Mid level", "SENIOR", "Senior",
            "STAFF_PLUS", "Staff+", "MANAGER", "Manager");

    private NotificationText() {}

    /** "Acme · Austin, TX · Senior · $150k–$190k" (parts that are missing are left out). */
    public static String jobLine(JobSummary j) {
        List<String> parts = new ArrayList<>();
        if (j.company() != null && !j.company().isBlank()) parts.add(j.company());
        String loc = location(j);
        if (loc != null) parts.add(loc);
        String level = j.level() == null ? null : LEVELS.get(j.level());
        if (level != null) parts.add(level);
        String pay = salary(j.salary());
        if (pay != null) parts.add(pay);
        return String.join(" · ", parts);
    }

    static String location(JobSummary j) {
        if (j.location() != null && !j.location().isBlank()) {
            String l = j.location().strip();
            return l.length() > 60 ? l.substring(0, 57) + "…" : l;
        }
        if (j.city() != null && j.state() != null) return j.city() + ", " + j.state();
        return "REMOTE".equals(j.workMode()) ? "Remote" : null;
    }

    static String salary(JobSummary.Salary s) {
        if (s == null || (s.min() == null && s.max() == null)) return null;
        String sym = s.currency() == null || "USD".equals(s.currency()) ? "$" : s.currency() + " ";
        boolean hourly = "HOUR".equals(s.period());
        String min = s.min() == null ? null : amount(s.min(), hourly);
        String max = s.max() == null ? null : amount(s.max(), hourly);
        String range = min != null && max != null && !min.equals(max) ? sym + min + "–" + sym + max
                : sym + (min != null ? min : max);
        return hourly ? range + "/hr" : range;
    }

    private static String amount(BigDecimal v, boolean hourly) {
        if (hourly || v.compareTo(BigDecimal.valueOf(1000)) < 0) return v.stripTrailingZeros().toPlainString();
        return v.divide(BigDecimal.valueOf(1000), 0, RoundingMode.HALF_UP).toPlainString() + "k";
    }

    /** Title of a grouped notification. */
    public static String groupTitle(List<AlertMatch> ms) {
        long searches = ms.stream().map(AlertMatch::searchId).distinct().count();
        String jobs = ms.size() + " more new " + (ms.size() == 1 ? "job" : "jobs");
        return searches == 1 ? jobs + ": " + ms.getFirst().searchName() : jobs + " match your saved searches";
    }

    /** Body of a grouped notification: the first few, then "and N more". */
    public static String groupBody(List<AlertMatch> ms) {
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < Math.min(3, ms.size()); i++) {
            var j = ms.get(i).job();
            lines.add(j.title() + (j.company() == null ? "" : " — " + j.company()));
        }
        if (ms.size() > 3) lines.add("and " + (ms.size() - 3) + " more");
        return String.join("\n", lines);
    }
}
