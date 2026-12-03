package com.cya.pipeline.classify;

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Lower-cases a job title and evens out spelling so rules can be simple: "Sr." -> "senior", "Jr." ->
 * "junior", "Eng." -> "engineer", "Mgr" -> "manager"; brackets, dashes and other punctuation become spaces.
 * Kept: letters, digits and / + # . & (for "ai/ml", "c++", "c#", ".net", "r&d").
 */
public final class TitleNormalizer {

    private static final Pattern NOT_KEPT = Pattern.compile("[^a-z0-9/+#.&]+");
    private static final Pattern SPACES = Pattern.compile("\\s+");
    // A dot is kept only inside tokens like ".net" or "node.js"; trailing dots ("sr.") are removed after
    // abbreviations are expanded.
    private static final Pattern LONE_DOT = Pattern.compile("(?<![a-z0-9])\\.(?![a-z])|\\.(?![a-z0-9])");
    private static final String[][] ABBREVIATIONS = {
            {"\\bsr\\b\\.?", "senior"}, {"\\bjr\\b\\.?", "junior"}, {"\\beng\\b\\.?", "engineer"},
            {"\\bengr\\b\\.?", "engineer"}, {"\\bmgr\\b\\.?", "manager"}, {"\\bdir\\b\\.?", "director"},
            {"\\bassoc\\b\\.?", "associate"}, {"\\bdev\\b", "developer"}, {"\\bdevs\\b", "developers"},
            {"\\bswe\\b", "software engineer"}, {"\\bsde\\b", "software development engineer"},
            {"\\bml\\s*/\\s*ai\\b", "ml/ai"}, {"\\bai\\s*/\\s*ml\\b", "ai/ml"}, {"\\bui\\s*/\\s*ux\\b", "ui/ux"},
            {"\\bux\\s*/\\s*ui\\b", "ux/ui"},
    };
    private static final Pattern[] ABBREVIATION_PATTERNS = new Pattern[ABBREVIATIONS.length];

    static {
        for (int i = 0; i < ABBREVIATIONS.length; i++) ABBREVIATION_PATTERNS[i] = Pattern.compile(ABBREVIATIONS[i][0]);
    }

    private TitleNormalizer() {}

    public static String normalize(String title) {
        if (title == null) return "";
        String t = title.toLowerCase(Locale.ROOT).replace('’', '\'');
        for (int i = 0; i < ABBREVIATIONS.length; i++) {
            t = ABBREVIATION_PATTERNS[i].matcher(t).replaceAll(ABBREVIATIONS[i][1]);
        }
        t = LONE_DOT.matcher(t).replaceAll(" ");
        t = NOT_KEPT.matcher(t).replaceAll(" ");
        return SPACES.matcher(t).replaceAll(" ").strip();
    }
}
