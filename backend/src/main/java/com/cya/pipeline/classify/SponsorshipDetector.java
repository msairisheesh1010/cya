package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.Sponsorship;

import java.util.regex.Pattern;

/**
 * Visa sponsorship from description phrases. A "no" statement wins over an "available" one, because
 * negated sentences ("we are unable to offer visa sponsorship") contain the positive wording too.
 * A US-citizenship or security-clearance requirement also means no sponsorship.
 */
public final class SponsorshipDetector {

    private static final String US = "(us|u\\.s\\.?|united states|american)";
    private static final String KIND = "(visa |employment |immigration |work |h-?1b |employer |work visa |company )?";

    private static final Pattern NO = Pattern.compile(String.join("|",
            "\\b(not|unable to|cannot|can ?not|can't|won't|will not|do not|does not|don't|doesn't|are not able to|is not able to|not able to|are unable to|no longer|not currently|not in a position to|unfortunately,? we do not)\\s+(currently\\s+)?(be\\s+)?(able\\s+to\\s+)?(provide|offer|sponsor|support|consider|pursue|accommodate|extend|available)[^.]{0,60}?sponsor",
            "\\bsponsorship (is |will |would )?(not|n't) (be )?(available|provided|offered|considered|possible|supported)",
            "\\bsponsorship[^.]{0,40}\\b(is|are) not (available|offered|provided|supported)",
            "\\bno " + KIND + "sponsorship",
            "\\bwithout (the )?(need for |needing |requiring |requirement of |need of |the need of )?(current or future |future |any |now or in the future )?" + KIND + "sponsorship",
            "\\b(not eligible|ineligible) for " + KIND + "sponsorship",
            "\\bdo(es)? not (currently )?sponsor\\b",
            "\\bwill not sponsor\\b|\\bunable to sponsor\\b|\\bcannot sponsor\\b",
            "\\b" + US + " citizenship (is )?(required|a requirement|mandatory)",
            "\\bmust (be|hold) (a |an )?" + US + " (citizen|national)",
            "\\b" + US + " citizens? only\\b",
            "\\brequires? " + US + " citizenship",
            "\\b(active|current) (secret|top secret|ts/sci|ts sci|ts|security|dod) (security )?clearance (is )?required",
            "\\bmust (have|hold|possess|obtain|be able to obtain) (an? )?(active |current )?(secret|top secret|ts/sci|ts|security|dod) (security )?clearance"));
    private static final Pattern AVAILABLE = Pattern.compile(String.join("|",
            "\\b(visa|h-?1b|immigration|employment) sponsorship (is |may be |will be |can be )?(available|offered|provided|possible|supported|considered)",
            "\\b(we|will|can|able to|happy to|willing to|glad to|do|does|may) (provide|offer|sponsor|support|consider) (visa |h-?1b |immigration |employment )?(sponsorship|visas?|h-?1b)",
            "\\bsponsorship (is )?available\\b",
            "\\bopen to sponsor(ing|ship)?\\b",
            // "we sponsor" alone also matches "we sponsor hackathons": require an immigration word nearby
            "\\bwe (do |will |can )?sponsor\\b[^.]{0,40}\\b(visas?|h-?1b|immigration|green cards?|work authorization|work permits?)\\b",
            "\\b(h-?1b|visa) transfers? (are |is )?(welcome|supported|accepted|considered)"));

    private SponsorshipDetector() {}

    public static Sponsorship detect(String descriptionLower) {
        if (descriptionLower == null) return Sponsorship.NOT_MENTIONED;
        boolean relevant = descriptionLower.contains("sponsor") || descriptionLower.contains("citizen")
                || descriptionLower.contains("clearance");
        if (!relevant) return Sponsorship.NOT_MENTIONED;
        if (NO.matcher(descriptionLower).find()) return Sponsorship.NO_SPONSORSHIP;
        if (AVAILABLE.matcher(descriptionLower).find()) return Sponsorship.SPONSORSHIP_AVAILABLE;
        return Sponsorship.NOT_MENTIONED;
    }
}
