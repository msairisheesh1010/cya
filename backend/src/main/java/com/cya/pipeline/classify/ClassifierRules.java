package com.cya.pipeline.classify;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** The YAML rules files, as written. {@link ItClassifier} and {@link TechTagger} compile them. */
public final class ClassifierRules {

    private ClassifierRules() {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ItRules(int version, String strongIt, List<RuleDef> rules, List<SubcategoryDef> softwareSubcategories,
                          FallbackDef fallback, List<RescueDef> rescues) {}

    /**
     * Second chance for a title the rules called non-IT: IT if the description has at least {@code threshold}
     * distinct {@code terms}. Only non-IT results are rescued, so it never turns an IT job into non-IT.
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RescueDef(String id, String title, String unless, int threshold, List<String> terms,
                            String category, String subcategory) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RuleDef(String id, String title, String unless, Boolean it, Boolean ambiguous, Boolean scoreCategory,
                          Integer threshold, String category, String subcategory) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record SubcategoryDef(String subcategory, String title) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record FallbackDef(int threshold, int maxChars, List<String> itTerms, List<String> nonItTerms,
                              int minCategoryTerms, List<CategoryDef> categories) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CategoryDef(String category, String subcategory, List<String> terms) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TagRules(int version, List<TagDef> tags) {}

    /**
     * @param caseSensitive aliases must match as written ("Go", "React", "Swift")
     * @param listOnly      only count when written as part of a list or after "in"/"with" ("experience in Go",
     *                      "Python, R, SQL"), for one-letter or common-word names
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record TagDef(String name, List<String> aliases, Boolean caseSensitive, Boolean listOnly) {}

    private static final ObjectMapper YAML = new ObjectMapper(new YAMLFactory());

    /** Reads {@code path} from the file system if given, else the classpath resource. */
    public static <T> T load(String path, String classpathDefault, Class<T> type) {
        try {
            if (path != null && !path.isBlank()) {
                try (InputStream in = Files.newInputStream(Path.of(path))) {
                    return YAML.readValue(in, type);
                }
            }
            try (InputStream in = ClassifierRules.class.getClassLoader().getResourceAsStream(classpathDefault)) {
                if (in == null) throw new IllegalStateException("missing classpath resource " + classpathDefault);
                return YAML.readValue(in, type);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("cannot read classifier rules " + (path != null ? path : classpathDefault), e);
        }
    }
}
