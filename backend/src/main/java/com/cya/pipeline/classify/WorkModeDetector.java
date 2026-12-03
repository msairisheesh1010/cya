package com.cya.pipeline.classify;

import com.cya.pipeline.NormalizedJob.WorkMode;

import java.util.regex.Pattern;

/**
 * Work mode, most reliable signal first: the ATS's own field, then the title, then the location, then
 * phrases in the description. In the description a role-specific hybrid or on-site statement beats a
 * general "remote" one ("we're remote-friendly, but this role is on-site").
 */
public final class WorkModeDetector {

    private static final Pattern TITLE_HYBRID = Pattern.compile("\\bhybrid\\b");
    private static final Pattern TITLE_REMOTE = Pattern.compile("\\b(remote|work from home|wfh)\\b(?! (sensing|pilot|monitoring|operations center))");
    private static final Pattern TITLE_ONSITE = Pattern.compile("\\b(on ?site|in office|in person)\\b");
    private static final Pattern HYBRID_TEXT = Pattern.compile("\\bhybrid\\b");

    private static final Pattern DESC_HYBRID = Pattern.compile(
            "\\bhybrid (role|position|work|working|schedule|model|environment|opportunity|arrangement|policy|setup|basis)\\b"
                    + "|\\b(\\d|one|two|three|four) (or (\\d|two|three|four) )?days? (a|per|each) week (in|at|from) (the |our |an? )?(office|hq|headquarters|on ?site|studio)"
                    + "|\\bin (the |our )?office (\\d|one|two|three|four) days\\b"
                    + "|\\b(this|the) (role|position|job) is (a )?hybrid\\b");
    private static final Pattern DESC_ONSITE = Pattern.compile(
            "\\b(this|the) (role|position|job) is (fully |100% |an? )?(on ?site|in[- ]office|in[- ]person|office[- ]based)\\b"
                    + "|\\b(fully|100%) (on ?site|in[- ]office|in[- ]person)\\b"
                    + "|\\bon ?site (role|position)\\b"
                    + "|\\b(five|5) days (a|per) week (in|at) (the |our )?office"
                    + "|\\b(this|the) (role|position|job) is not (a )?remote\\b|\\bnot eligible for remote\\b"
                    + "|\\bmust (be able to )?(work|report) (on ?site|in (the |our )?office|in[- ]person)\\b"
                    + "|\\bin[- ]person (role|position)\\b");
    private static final Pattern DESC_REMOTE = Pattern.compile(
            "\\b(fully|100%|completely) remote\\b"
                    + "|\\bremote (role|position|job|opportunity)\\b"
                    + "|\\b(this|the) (role|position|job) is (a )?(fully )?remote\\b"
                    + "|\\bremote (within|in|from) (anywhere in )?(the )?(us|u\\.s\\.?|united states)\\b"
                    + "|\\bwork (from )?(anywhere|home) (in|within) the (us|u\\.s\\.?|united states)\\b"
                    + "|\\bopen to remote\\b|\\bremote[- ]eligible\\b|\\bcan be (done |performed |based )?remote(ly)?\\b"
                    + "|\\bwork remotely\\b");

    private WorkModeDetector() {}

    /**
     * @param explicit        the ATS's work mode (REMOTE/HYBRID/ONSITE) or null
     * @param locationRemote  the location parser saw "Remote"
     * @param descriptionLower lower-cased description (start), may be null
     */
    public static WorkMode detect(String explicit, String normalizedTitle, boolean locationRemote, String locationRaw,
                                  String descriptionLower) {
        if (explicit != null) {
            try {
                WorkMode m = WorkMode.valueOf(explicit);
                if (m != WorkMode.UNKNOWN) return m;
            } catch (IllegalArgumentException ignored) {
                // not one of ours: fall through
            }
        }
        if (TITLE_HYBRID.matcher(normalizedTitle).find()) return WorkMode.HYBRID;
        if (TITLE_REMOTE.matcher(normalizedTitle).find()) return WorkMode.REMOTE;
        if (TITLE_ONSITE.matcher(normalizedTitle).find()) return WorkMode.ONSITE;
        if (locationRaw != null && HYBRID_TEXT.matcher(locationRaw.toLowerCase(java.util.Locale.ROOT)).find()) {
            return WorkMode.HYBRID;
        }
        if (locationRemote) return WorkMode.REMOTE;
        if (descriptionLower == null) return WorkMode.UNKNOWN;
        if (DESC_HYBRID.matcher(descriptionLower).find()) return WorkMode.HYBRID;
        if (DESC_ONSITE.matcher(descriptionLower).find()) return WorkMode.ONSITE;
        if (DESC_REMOTE.matcher(descriptionLower).find()) return WorkMode.REMOTE;
        return WorkMode.UNKNOWN;
    }
}
