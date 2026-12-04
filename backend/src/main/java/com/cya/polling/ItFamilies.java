package com.cya.polling;

import java.util.regex.Pattern;

/**
 * First guess at whether an employer's job family ("Software Engineering", "Store Operations", "AI & Data") holds
 * IT jobs, from its name alone. Names say nothing for many families ("Consulting", "Security", "Design"): those
 * are UNMAPPED and decided by the jobs actually found in them (ItScopeLearner), and logged.
 * Non-IT words are checked first so "Facility Eng/Construction" doesn't count as engineering.
 */
public final class ItFamilies {

    public enum Verdict { IT, NOT_IT, UNMAPPED }

    private static final int I = Pattern.CASE_INSENSITIVE;

    private static final Pattern NOT_IT = Pattern.compile(String.join("|",
            "facilit", "mainten", "construction", "manufactur", "mechanical", "civil", "plant\\b", "field service",
            "nurs", "clinical", "pharmac", "physician", "medical", "patient", "therap", "dental", "behavioral",
            "store", "retail", "warehouse", "distribution", "driver", "transport", "logistic", "supply chain",
            "culinary", "food", "restaurant", "hospitality", "merchandis", "jewel", "asset protection", "loss prevention",
            "teller", "branch", "banker", "advisor", "lending", "mortgage", "underwrit", "claims", "actuar", "insurance agent",
            "human resources", "\\bhr\\b", "talent acquisition", "recruit", "legal", "compliance", "audit", "tax\\b",
            "accounting", "finance(?!.*(tech|system))", "treasury", "marketing", "communications", "public relations",
            "sales(?! engineer)", "customer service", "call center", "contact center", "administrative", "office support",
            "seasonal", "hourly", "skilled trades", "security officer", "guard", "real estate", "procurement"), I);

    private static final Pattern IT = Pattern.compile(String.join("|",
            "technolog", "\\btech\\b", "software", "engineering", "engineer", "\\bdata\\b", "analytics", "\\bai\\b",
            "artificial intelligence", "machine learning", "\\bml\\b", "cyber", "information security", "infosec",
            "digital", "product management", "product development", "information technology", "\\bit\\b", "\\bi\\.t\\.",
            "architect", "cloud", "devops", "infrastructure", "network", "systems", "developer", "development",
            "quality assurance", "\\bqa\\b", "\\bux\\b", "user experience", "platform", "predictive science",
            "quant", "computer", "programm"), I);

    private ItFamilies() {}

    public static Verdict verdict(String familyName) {
        if (familyName == null || familyName.isBlank()) return Verdict.UNMAPPED;
        if (NOT_IT.matcher(familyName).find()) return Verdict.NOT_IT;
        if (IT.matcher(familyName).find()) return Verdict.IT;
        return Verdict.UNMAPPED;
    }
}
