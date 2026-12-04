package com.cya.pipeline.classify;

import com.cya.pipeline.classify.ClassifierRules.ItRules;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Decides IT / non-IT and the IT category from the title first (ordered rules from it-rules.yml, first match
 * wins), falling back to the description only for ambiguous titles ("Engineer", "Product Manager").
 * A title that matches no rule is not IT: most postings on these boards are not (nurses, sales, trades).
 */
public final class ItClassifier {

    public record Result(boolean it, String category, String subcategory, String rule) {
        static Result notIt(String rule) {
            return new Result(false, null, null, rule);
        }
    }

    private record Rule(String id, Pattern title, Pattern unless, boolean it, boolean ambiguous, boolean scoreCategory,
                        int threshold, String category, String subcategory) {}

    private record CategoryRef(String category, String subcategory) {}

    private record Rescue(String id, Pattern title, Pattern unless, int threshold, TermMatcher<String> terms,
                          String category, String subcategory) {}

    private static final String SOFTWARE = "Software Engineering";
    private static final String GENERAL = "General";

    private final int version;
    private final List<Rule> rules = new ArrayList<>();
    private final List<Map.Entry<Pattern, String>> softwareSubcategories = new ArrayList<>();
    private final int maxChars;
    private final int minCategoryTerms;
    private final TermMatcher<String> itTerms;
    private final TermMatcher<String> nonItTerms;
    private final TermMatcher<String> categoryTerms; // value = index into categoryRefs, as text
    private final List<CategoryRef> categoryRefs = new ArrayList<>();
    private final List<Rescue> rescues = new ArrayList<>();

    public ItClassifier(ItRules def) {
        this.version = def.version();
        Pattern strong = Pattern.compile(def.strongIt());
        for (var r : def.rules()) {
            Pattern unless = r.unless() == null ? null
                    : "STRONG_IT".equals(r.unless()) ? strong : Pattern.compile(r.unless());
            boolean it = r.it() == null || r.it();
            if (it && r.category() == null) throw new IllegalArgumentException("IT rule without category: " + r.id());
            rules.add(new Rule(r.id(), Pattern.compile(r.title()), unless, it, Boolean.TRUE.equals(r.ambiguous()),
                    Boolean.TRUE.equals(r.scoreCategory()), r.threshold() == null ? def.fallback().threshold() : r.threshold(),
                    r.category(), r.subcategory()));
        }
        if (def.softwareSubcategories() != null) {
            for (var s : def.softwareSubcategories()) {
                softwareSubcategories.add(Map.entry(Pattern.compile(s.title()), s.subcategory()));
            }
        }
        var f = def.fallback();
        this.maxChars = f.maxChars();
        this.minCategoryTerms = f.minCategoryTerms();
        this.itTerms = new TermMatcher<>(f.itTerms().stream().map(t -> TermMatcher.term(t, Tokens.normalizeTerm(t))).toList());
        this.nonItTerms = new TermMatcher<>(f.nonItTerms().stream().map(t -> TermMatcher.term(t, Tokens.normalizeTerm(t))).toList());
        var cats = new ArrayList<TermMatcher.Term<String>>();
        for (var c : f.categories()) {
            int idx = categoryRefs.size();
            categoryRefs.add(new CategoryRef(c.category(), c.subcategory()));
            // value encodes (category index, term) so distinct() counts distinct terms per category
            for (String t : c.terms()) cats.add(TermMatcher.term(t, idx + "\u0000" + Tokens.normalizeTerm(t)));
        }
        this.categoryTerms = new TermMatcher<>(cats);
        if (def.rescues() != null) {
            for (var r : def.rescues()) {
                rescues.add(new Rescue(r.id(), Pattern.compile(r.title()),
                        r.unless() == null ? null : Pattern.compile(r.unless()), r.threshold(),
                        new TermMatcher<>(r.terms().stream().map(t -> TermMatcher.term(t, Tokens.normalizeTerm(t)))
                                .toList()),
                        r.category(), r.subcategory()));
            }
        }
    }

    public int version() {
        return version;
    }

    /** How much of the description the fallback reads. */
    public int maxChars() {
        return maxChars;
    }

    /** What the title alone says, before any description is fetched. */
    public enum TitleVerdict {
        /** An IT rule matched the title outright. */
        IT,
        /** A non-IT rule matched, or no rule did, and no description could change that. */
        NOT_IT,
        /** The decision depends on the description (an ambiguous title, or one a rescue rule may still lift). */
        NEEDS_DESCRIPTION
    }

    /** Thrown by the description supplier in {@link #titleVerdict} the moment a rule asks for the description. */
    private static final class NeedsDescription extends RuntimeException {
        static final NeedsDescription INSTANCE = new NeedsDescription();

        private NeedsDescription() {
            super(null, null, false, false);
        }
    }

    /**
     * Classifies from the title only, for deciding whether a job's description is worth a request. Runs the same
     * rules as {@link #classify}, so a NOT_IT verdict means fetching the description could not make the job IT.
     */
    public TitleVerdict titleVerdict(String normalizedTitle) {
        try {
            if (byRules(normalizedTitle, () -> { throw NeedsDescription.INSTANCE; }).it()) return TitleVerdict.IT;
        } catch (NeedsDescription e) {
            return TitleVerdict.NEEDS_DESCRIPTION;
        }
        for (Rescue r : rescues) {
            if (r.title().matcher(normalizedTitle).find()
                    && (r.unless() == null || !r.unless().matcher(normalizedTitle).find())) {
                return TitleVerdict.NEEDS_DESCRIPTION;
            }
        }
        return TitleVerdict.NOT_IT;
    }

    /**
     * @param normalizedTitle from {@link TitleNormalizer}
     * @param description     tokens of the start of the description (see {@link #maxChars()}), only computed
     *                        when an ambiguous title needs them
     */
    public Result classify(String normalizedTitle, Supplier<Tokens> description) {
        Result result = byRules(normalizedTitle, description);
        if (result.it()) return result;
        for (Rescue r : rescues) {
            if (!r.title().matcher(normalizedTitle).find()) continue;
            if (r.unless() != null && r.unless().matcher(normalizedTitle).find()) continue;
            if (r.terms().distinct(description.get()).size() >= r.threshold()) {
                return new Result(true, r.category(), r.subcategory(), r.id() + ":description");
            }
        }
        return result;
    }

    private Result byRules(String normalizedTitle, Supplier<Tokens> description) {
        for (Rule r : rules) {
            if (!r.title().matcher(normalizedTitle).find()) continue;
            if (r.unless() != null && r.unless().matcher(normalizedTitle).find()) continue;
            if (!r.it()) return Result.notIt(r.id());
            if (!r.ambiguous()) return it(r, r.category(), r.subcategory(), normalizedTitle);

            Tokens d = description.get();
            int score = itTerms.distinct(d).size() - nonItTerms.distinct(d).size();
            if (score < r.threshold()) return Result.notIt(r.id() + ":description");
            if (r.scoreCategory()) {
                CategoryRef best = bestCategory(d);
                if (best != null) return it(r, best.category(), best.subcategory(), normalizedTitle);
            }
            return it(r, r.category(), r.subcategory(), normalizedTitle);
        }
        return Result.notIt("no-rule");
    }

    private Result it(Rule r, String category, String subcategory, String title) {
        if (SOFTWARE.equals(category) && GENERAL.equals(subcategory)) subcategory = softwareSubcategory(title);
        return new Result(true, category, subcategory, r.id() + (r.ambiguous() ? ":description" : ""));
    }

    private String softwareSubcategory(String title) {
        for (var e : softwareSubcategories) if (e.getKey().matcher(title).find()) return e.getValue();
        return GENERAL;
    }

    private CategoryRef bestCategory(Tokens description) {
        Map<Integer, Integer> counts = new HashMap<>();
        Set<String> found = categoryTerms.distinct(description);
        for (String v : found) counts.merge(Integer.parseInt(v.substring(0, v.indexOf('\u0000'))), 1, Integer::sum);
        int bestIdx = -1, best = 0;
        for (var e : counts.entrySet()) {
            // ties keep the earlier category in the file
            if (e.getValue() > best || (e.getValue() == best && e.getKey() < bestIdx)) {
                best = e.getValue();
                bestIdx = e.getKey();
            }
        }
        return best >= minCategoryTerms ? categoryRefs.get(bestIdx) : null;
    }
}
