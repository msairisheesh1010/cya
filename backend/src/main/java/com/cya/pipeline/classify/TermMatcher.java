package com.cya.pipeline.classify;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiPredicate;

/**
 * Finds multi-word terms in {@link Tokens} without building n-gram strings: terms are indexed by their first
 * token, so each text position costs one hash lookup. Used for description scoring and tech tags, over
 * ~160k descriptions of ~5,000 characters.
 *
 * @param <T> what a match yields (a tag name, a category...)
 */
public final class TermMatcher<T> {

    /**
     * @param words        the term's tokens (lower-case, or as written when caseSensitive)
     * @param value        returned on a match
     * @param caseSensitive compare original text instead of lower-cased text ("Go", "React")
     * @param accept       extra check on a candidate match (token index, tokens); null accepts all
     */
    public record Term<T>(String[] words, T value, boolean caseSensitive, BiPredicate<Integer, Tokens> accept) {}

    private final Map<String, List<Term<T>>> byFirstLower = new HashMap<>();
    private final Map<String, List<Term<T>>> byFirstExact = new HashMap<>();

    public TermMatcher(Collection<Term<T>> terms) {
        for (Term<T> t : terms) {
            if (t.words().length == 0) continue;
            (t.caseSensitive() ? byFirstExact : byFirstLower)
                    .computeIfAbsent(t.words()[0], k -> new ArrayList<>()).add(t);
        }
    }

    /** Builds a case-insensitive term from configured text ("CI/CD" matches "ci/cd", "CI CD"). */
    public static <T> Term<T> term(String text, T value) {
        return new Term<>(Tokens.normalizeTerm(text).split(" "), value, false, null);
    }

    /** Distinct values of every term found, in order of first appearance. */
    public Set<T> distinct(Tokens tokens) {
        var out = new LinkedHashSet<T>();
        for (int i = 0; i < tokens.size(); i++) {
            Tokens.Token tok = tokens.get(i);
            match(byFirstLower.get(tok.lower()), tokens, i, false, out);
            match(byFirstExact.get(tok.text()), tokens, i, true, out);
        }
        return out;
    }

    private void match(List<Term<T>> candidates, Tokens tokens, int i, boolean exact, Set<T> out) {
        if (candidates == null) return;
        for (Term<T> t : candidates) {
            String[] w = t.words();
            if (i + w.length > tokens.size()) continue;
            boolean ok = true;
            for (int k = 1; k < w.length && ok; k++) {
                Tokens.Token next = tokens.get(i + k);
                ok = w[k].equals(exact ? next.text() : next.lower());
            }
            if (ok && (t.accept() == null || t.accept().test(i, tokens))) out.add(t.value());
        }
    }
}
