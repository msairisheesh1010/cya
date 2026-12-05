package com.cya.discovery;

import com.cya.adapters.SourceType;
import com.cya.registry.SourceKeys;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns one URL captured by Common Crawl into an enterprise board: the source key (the dedupe key, e.g.
 * {@code workday:acme/external}) and the adapter config. The URL rules are the fingerprinter's
 * ({@link PlatformSignals#fromUrl}), so a tenant found by discovery and one added by careers URL get the same key.
 *
 * <p>SuccessFactors is different: Common Crawl only finds the classic career site
 * ({@code career4.successfactors.com/career?company=acme}); its RMK site, the one our adapter reads, is on the
 * company's own domain and is resolved during validation.
 */
public final class EnterpriseTokens {

    /** @param key source key, unique per board; config the adapter config (SuccessFactors classic: see above) */
    public record Board(String key, Map<String, String> config) {}

    static final String SF_CLASSIC_PREFIX = "sfclassic:";

    private static final Pattern SF_CLASSIC = Pattern.compile(
            "https?://(career\\d*\\.successfactors\\.(?:com|eu))(?::443)?/career\\?(?:.*&)?company=([A-Za-z0-9_-]+)",
            Pattern.CASE_INSENSITIVE);

    private EnterpriseTokens() {}

    public static Optional<Board> extract(SourceType type, String url) {
        if (url == null) return Optional.empty();
        if (type == SourceType.SUCCESSFACTORS) return successFactorsClassic(url);
        for (var signal : PlatformSignals.fromUrl(url, PlatformSignals.Where.LINK)) {
            if (signal.config() == null || signal.platform().sourceType() != type) continue;
            return Optional.of(new Board(SourceKeys.of(type, signal.config()), signal.config()));
        }
        return Optional.empty();
    }

    static Optional<Board> successFactorsClassic(String url) {
        Matcher m = SF_CLASSIC.matcher(url.trim());
        if (!m.lookingAt()) return Optional.empty();
        String host = m.group(1).toLowerCase(Locale.ROOT);
        String company = m.group(2);
        Map<String, String> config = new LinkedHashMap<>();
        config.put("classicUrl", "https://" + host + "/career?company=" + company);
        config.put("host", host);
        config.put("company", company);
        return Optional.of(new Board(SF_CLASSIC_PREFIX + host + "/" + company.toLowerCase(Locale.ROOT), config));
    }

    static boolean isSuccessFactorsClassic(String key) {
        return key.startsWith(SF_CLASSIC_PREFIX);
    }
}
