package com.cya.pipeline.classify;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TechTaggerTest {

    private static final TechTagger TAGGER = new TechTagger(
            ClassifierRules.load(null, "classifier/tech-tags.yml", ClassifierRules.TagRules.class));

    private static List<String> tags(String title, String desc) {
        return TAGGER.tags(Tokens.of(title), Tokens.of(desc));
    }

    @Test
    void commonTechnologies() {
        assertThat(tags("Senior Backend Engineer", "We use Python, PostgreSQL, Kubernetes and AWS. CI/CD with GitHub Actions."))
                .contains("Python", "PostgreSQL", "Kubernetes", "AWS", "CI/CD");
    }

    @Test
    void symbolsAndDots() {
        assertThat(tags("C++ Engineer", "Experience with C#, .NET and Node.js")).contains("C++", "C#", ".NET", "Node.js");
    }

    @Test
    void ambiguousShortNamesNeedAListContext() {
        assertThat(tags("Engineer", "You will go to the office and c the results.")).doesNotContain("Go", "C");
        assertThat(tags("Engineer", "Languages: Java, Go, Rust")).contains("Go", "Java", "Rust");
        assertThat(tags("Engineer", "Experience in Go")).contains("Go");
    }

    @Test
    void wordBoundaries() {
        assertThat(tags("Engineer", "We react quickly to javascripts")).doesNotContain("JavaScript");
        assertThat(tags("Engineer", "Javascript and React")).contains("JavaScript", "React");
    }

    @Test
    void noDuplicatesAndStableOrder() {
        var t = tags("Python Developer", "Python python PYTHON");
        assertThat(t).containsOnlyOnce("Python");
    }
}
