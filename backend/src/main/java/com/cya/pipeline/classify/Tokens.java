package com.cya.pipeline.classify;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Splits text into word tokens once, so term and tech-tag lookups are hash lookups over n-grams instead of
 * hundreds of regex scans over a 5,000-character description.
 * <p>
 * Token characters are letters, digits, '+' and '#' (C++, C#), and a '.' between word characters or before
 * one at the start (Node.js, .NET). Everything else separates tokens.
 */
public final class Tokens {

    /** One token: its text as written, lower-cased text, and position in the source. */
    public record Token(String text, String lower, int start, int end) {}

    private final String source;
    private final List<Token> tokens;

    private Tokens(String source, List<Token> tokens) {
        this.source = source;
        this.tokens = tokens;
    }

    public static Tokens of(String text) {
        if (text == null) return new Tokens("", List.of());
        var out = new ArrayList<Token>();
        int n = text.length();
        int i = 0;
        while (i < n) {
            while (i < n && !startsToken(text, i)) i++;
            if (i >= n) break;
            int start = i;
            while (i < n && continuesToken(text, i)) i++;
            String t = text.substring(start, i);
            out.add(new Token(t, t.toLowerCase(Locale.ROOT), start, i));
        }
        return new Tokens(text, out);
    }

    private static boolean startsToken(String s, int i) {
        char c = s.charAt(i);
        if (Character.isLetterOrDigit(c)) return true;
        // ".NET" style: a dot directly followed by a letter, not preceded by a word character.
        return c == '.' && i + 1 < s.length() && Character.isLetter(s.charAt(i + 1))
                && (i == 0 || !Character.isLetterOrDigit(s.charAt(i - 1)));
    }

    private static boolean continuesToken(String s, int i) {
        char c = s.charAt(i);
        if (Character.isLetterOrDigit(c) || c == '+' || c == '#') return true;
        // Keep the dot in "node.js", drop it at the end of a sentence.
        return c == '.' && i + 1 < s.length() && Character.isLetterOrDigit(s.charAt(i + 1));
    }

    public List<Token> list() {
        return tokens;
    }

    public int size() {
        return tokens.size();
    }

    public Token get(int i) {
        return tokens.get(i);
    }

    /** Lower-cased tokens i..i+len-1 joined with single spaces, or null past the end. */
    public String lowerGram(int i, int len) {
        if (i + len > tokens.size()) return null;
        if (len == 1) return tokens.get(i).lower();
        var sb = new StringBuilder(tokens.get(i).lower());
        for (int k = 1; k < len; k++) sb.append(' ').append(tokens.get(i + k).lower());
        return sb.toString();
    }

    /** As {@link #lowerGram} but with the original case. */
    public String gram(int i, int len) {
        if (i + len > tokens.size()) return null;
        if (len == 1) return tokens.get(i).text();
        var sb = new StringBuilder(tokens.get(i).text());
        for (int k = 1; k < len; k++) sb.append(' ').append(tokens.get(i + k).text());
        return sb.toString();
    }

    /** The nearest non-space character before {@code pos}, or 0. */
    public char charBefore(int pos) {
        for (int i = pos - 1; i >= 0; i--) {
            char c = source.charAt(i);
            if (!Character.isWhitespace(c)) return c;
        }
        return 0;
    }

    /** The nearest non-space character at or after {@code pos}, or 0. */
    public char charAfter(int pos) {
        for (int i = pos; i < source.length(); i++) {
            char c = source.charAt(i);
            if (!Character.isWhitespace(c)) return c;
        }
        return 0;
    }

    /** Normalizes a configured term the same way text is tokenized ("CI/CD" -> "ci cd"). */
    public static String normalizeTerm(String term) {
        var t = of(term);
        return t.lowerGram(0, t.size());
    }
}
