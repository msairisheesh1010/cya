package com.cya.pipeline.classify;

import com.cya.pipeline.classify.ClassifierRules.TagRules;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Tags technologies mentioned in a job's title and description (tech-tags.yml). */
public final class TechTagger {

    private static final Set<String> LIST_WORDS = Set.of("in", "with", "using", "and", "or", "like", "including");

    private final int version;
    private final TermMatcher<String> matcher;

    public TechTagger(TagRules def) {
        this.version = def.version();
        var terms = new ArrayList<TermMatcher.Term<String>>();
        for (var tag : def.tags()) {
            boolean cs = Boolean.TRUE.equals(tag.caseSensitive());
            java.util.function.BiPredicate<Integer, Tokens> accept = Boolean.TRUE.equals(tag.listOnly()) ? TechTagger::inList : null;
            for (String alias : tag.aliases()) {
                var tokens = Tokens.of(alias);
                String[] words = new String[tokens.size()];
                for (int i = 0; i < words.length; i++) {
                    words[i] = cs ? tokens.get(i).text() : tokens.get(i).lower();
                }
                terms.add(new TermMatcher.Term<>(words, tag.name(), cs, accept));
            }
        }
        this.matcher = new TermMatcher<>(terms);
    }

    public int version() {
        return version;
    }

    /** Distinct tag names, title first, then description order. */
    public List<String> tags(Tokens title, Tokens description) {
        var out = new java.util.LinkedHashSet<String>(matcher.distinct(title));
        out.addAll(matcher.distinct(description));
        return List.copyOf(out);
    }

    /** "Python, Go and Java" / "experience in Go" / "(Go)" — not "Go to market" or a sentence-starting "Go". */
    private static boolean inList(int i, Tokens t) {
        Tokens.Token tok = t.get(i);
        char before = t.charBefore(tok.start());
        char after = t.charAfter(tok.end());
        if (before == ',' || before == '/' || before == '(' || after == ',' || after == '/' || after == ')') return true;
        if (i > 0 && LIST_WORDS.contains(t.get(i - 1).lower()) && (after == '.' || after == ',' || after == ';' || after == 0
                || (i + 1 < t.size() && LIST_WORDS.contains(t.get(i + 1).lower())))) {
            return true;
        }
        return false;
    }
}
