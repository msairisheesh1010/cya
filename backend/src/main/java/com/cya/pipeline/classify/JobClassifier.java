package com.cya.pipeline.classify;

import com.cya.adapters.RawJob;
import com.cya.config.ClassifierProperties;
import com.cya.pipeline.classify.ClassifierRules.ItRules;
import com.cya.pipeline.classify.ClassifierRules.TagRules;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * One entry point for everything derived from a job's text: IT category, level, work mode, employment type,
 * sponsorship, tech tags and salary. Pure and deterministic given the same input and rules, so the poll
 * pipeline and the {@code classify} command always agree.
 */
@Component
public class JobClassifier {

    /** Bump when detector code (not the YAML) changes, so stored rows are reclassified. */
    static final int CODE_VERSION = 2; // bump when detector code changes output

    /**
     * @param hints          structured ATS fields (RawJob.Extra keys); never null
     * @param locationRemote the location parser saw "Remote"
     */
    public record Input(String title, String description, String locationRaw, boolean locationRemote,
                        Map<String, String> hints) {
        public Input {
            hints = hints == null ? Map.of() : hints;
        }
    }

    private final ItClassifier it;
    private final TechTagger tagger;

    @Autowired
    public JobClassifier(ClassifierProperties props) {
        this(ClassifierRules.load(props.rulesPath(), "classifier/it-rules.yml", ItRules.class),
                ClassifierRules.load(props.tagsPath(), "classifier/tech-tags.yml", TagRules.class));
    }

    public JobClassifier(ItRules rules, TagRules tags) {
        this.it = new ItClassifier(rules);
        this.tagger = new TechTagger(tags);
    }

    /** Loads the bundled rules; for tests and tools. */
    public static JobClassifier fromClasspath() {
        return new JobClassifier(new ClassifierProperties(null, null));
    }

    /** Changes whenever code, rules or tags change; rows with another version get reclassified. */
    public int version() {
        return CODE_VERSION * 1_000_000 + it.version() * 1_000 + tagger.version();
    }

    /** Title-only IT verdict (see {@link ItClassifier#titleVerdict}); decides whether a description is fetched. */
    public ItClassifier.TitleVerdict titleVerdict(String title) {
        return it.titleVerdict(TitleNormalizer.normalize(title == null ? "" : title));
    }

    public Classification classify(Input in) {
        String title = in.title() == null ? "" : in.title();
        String normTitle = TitleNormalizer.normalize(title);
        String description = in.description();
        String head = description == null ? null
                : description.length() > it.maxChars() ? description.substring(0, it.maxChars()) : description;
        String headLower = head == null ? null : head.toLowerCase(Locale.ROOT);
        String fullLower = description == null ? null
                : description == head ? headLower : description.toLowerCase(Locale.ROOT);
        Supplier<Tokens> headTokens = memo(() -> Tokens.of(head));

        ItClassifier.Result r = it.classify(normTitle, headTokens);
        Map<String, String> h = in.hints();
        List<String> tags = r.it() ? tagger.tags(Tokens.of(title), headTokens.get()) : List.of();
        return new Classification(
                r.it(), r.category(), r.subcategory(),
                LevelDetector.detect(normTitle, headLower),
                r.rule(),
                WorkModeDetector.detect(h.get(RawJob.Extra.WORK_MODE), normTitle, in.locationRemote(), in.locationRaw(),
                        headLower),
                EmploymentTypeDetector.detect(h.get(RawJob.Extra.EMPLOYMENT_TYPE), normTitle, headLower),
                SponsorshipDetector.detect(fullLower),
                tags,
                SalaryParser.parse(h, h.get(RawJob.Extra.SALARY_TEXT), title, description));
    }

    private static <T> Supplier<T> memo(Supplier<T> s) {
        return new Supplier<>() {
            private T value;

            @Override
            public T get() {
                if (value == null) value = s.get();
                return value;
            }
        };
    }
}
