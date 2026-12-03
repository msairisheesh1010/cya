package com.cya.discovery;

import com.cya.adapters.SourceType;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/** Per-ATS facts needed to turn a board token into a registry source. */
final class BoardConfigs {

    private BoardConfigs() {}

    /** The adapter config key that holds the token (must match the adapters and seed file). */
    static String configKey(SourceType ats) {
        return switch (ats) {
            case GREENHOUSE -> "boardToken";
            case LEVER -> "site";
            case ASHBY -> "boardName";
            default -> throw new IllegalArgumentException("discovery does not support " + ats);
        };
    }

    static String configJson(SourceType ats, String token) {
        // Tokens match [a-z0-9._-]+ (BoardTokenExtractor), so no JSON escaping is needed.
        return "{\"" + configKey(ats) + "\":\"" + token + "\"}";
    }

    /** Same scheme as SeedLoader: greenhouse:stripe. */
    static String sourceKey(SourceType ats, String token) {
        return ats.name().toLowerCase(Locale.ROOT) + ":" + token;
    }

    static String boardUrl(SourceType ats, String token) {
        return switch (ats) {
            case GREENHOUSE -> "https://job-boards.greenhouse.io/" + token;
            case LEVER -> "https://jobs.lever.co/" + token;
            case ASHBY -> "https://jobs.ashbyhq.com/" + token;
            default -> null;
        };
    }

    /** Readable fallback name when the ATS doesn't tell us the company's name: "lemon.markets" -> "Lemon Markets". */
    static String humanize(String token) {
        return Arrays.stream(token.split("[._-]+"))
                .filter(w -> !w.isEmpty())
                .map(w -> Character.toUpperCase(w.charAt(0)) + w.substring(1))
                .collect(Collectors.joining(" "));
    }
}
