package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class LevelDetectorTest {

    private static Level title(String t) {
        return LevelDetector.detect(TitleNormalizer.normalize(t), null);
    }

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            Software Engineer Intern                         | INTERN
            Year at Palantir - Forward Deployed SWE, Internship | INTERN
            Machine Learning Engineer - New Grad             | ENTRY
            Junior Data Engineer                             | ENTRY
            Jr. Developer                                    | ENTRY
            Associate Software Engineer                      | ENTRY
            Software Engineer I                              | ENTRY
            Software Engineer II                             | MID
            Software Engineer III                            | MID
            Senior Software Engineer                         | SENIOR
            Sr. Backend Engineer                             | SENIOR
            Software Engineer IV                             | SENIOR
            Tech Lead, Android                               | SENIOR
            Lead Data Engineer                               | SENIOR
            Staff Software Engineer                          | STAFF_PLUS
            Principal Engineer                               | STAFF_PLUS
            Distinguished Engineer                           | STAFF_PLUS
            Senior Staff Engineer, Agentic AI                | STAFF_PLUS
            Engineering Manager, Payments                    | MANAGER
            Director of Platform Engineering                 | MANAGER
            Head of Engineering                              | MANAGER
            VP of Engineering                                | MANAGER
            Deputy CISO                                      | MANAGER
            """)
    void fromTitle(String t, Level expected) {
        assertThat(title(t)).isEqualTo(expected);
    }

    // ---- user rules: PM / project manager / TPM are IC roles; level comes from Senior/Principal etc.

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            Senior Product Manager                           | SENIOR
            Principal Product Manager, Agentic AI            | STAFF_PLUS
            Staff Technical Product Manager                  | STAFF_PLUS
            Senior Technical Program Manager                 | SENIOR
            Principal Technical Program Manager              | STAFF_PLUS
            Senior Project Manager                           | SENIOR
            Sr. Technical Project Manager                    | SENIOR
            Lead Product Manager                             | SENIOR
            Associate Product Manager                        | ENTRY
            """)
    void productProjectProgramManagersAreIcRoles(String t, Level expected) {
        assertThat(title(t)).isEqualTo(expected);
    }

    @ParameterizedTest(name = "{0} has no title level")
    @CsvSource(textBlock = """
            Product Manager
            Technical Program Manager
            Project Manager
            Technical Project Manager
            """)
    void plainPmTitlesAreNotManagers(String t) {
        assertThat(title(t)).isNotEqualTo(Level.MANAGER);
    }

    @Test
    void managersOfPmsAreStillManagers() {
        assertThat(title("Director of Product Management")).isEqualTo(Level.MANAGER);
        assertThat(title("Manager, Technical Program Management")).isEqualTo(Level.MANAGER);
    }

    // ---- user rules: Architect -> SENIOR, STAFF_PLUS only with Principal/Distinguished; Lead -> SENIOR

    @ParameterizedTest(name = "{0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            Solutions Architect                              | SENIOR
            Cloud Architect                                  | SENIOR
            Lead Security Architect                          | SENIOR
            Principal Data Architect                         | STAFF_PLUS
            Distinguished Architect                          | STAFF_PLUS
            Team Lead, Backend                               | SENIOR
            QA Lead                                          | SENIOR
            """)
    void architectAndLead(String t, Level expected) {
        assertThat(title(t)).isEqualTo(expected);
    }

    @Test
    void memberOfTechnicalStaffIsNotStaffLevel() {
        assertThat(title("Member of Technical Staff")).isNotEqualTo(Level.STAFF_PLUS);
        assertThat(title("Chief of Staff, Engineering")).isNotEqualTo(Level.STAFF_PLUS);
    }

    @ParameterizedTest(name = "\"{0}\" -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            1+ years of experience with Python                        | ENTRY
            0-2 years of professional experience                      | ENTRY
            3+ years of experience building APIs                      | MID
            Experience: 4 years in backend development                | MID
            5+ years of software engineering experience               | SENIOR
            7 years experience with distributed systems               | SENIOR
            10+ years of industry experience                          | STAFF_PLUS
            """)
    void fromYearsOfExperience(String description, Level expected) {
        assertThat(LevelDetector.detect("software engineer", description.toLowerCase())).isEqualTo(expected);
    }

    @Test
    void yearsWithoutExperienceDoNotCount() {
        assertThat(LevelDetector.detect("software engineer", "we have been in business for 20 years.")).isNull();
    }

    @Test
    void unknownLevelStaysEmpty() {
        assertThat(LevelDetector.detect("software engineer", null)).isNull();
        assertThat(LevelDetector.detect("software engineer", "join our team")).isNull();
    }
}
