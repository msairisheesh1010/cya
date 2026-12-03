package com.cya.pipeline.classify;

import com.cya.pipeline.classify.Classification.EmploymentType;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class EmploymentTypeDetectorTest {

    private static EmploymentType detect(String hint, String title, String desc) {
        return EmploymentTypeDetector.detect(hint, TitleNormalizer.normalize(title),
                desc == null ? null : desc.toLowerCase());
    }

    @ParameterizedTest(name = "hint {0} -> {1}")
    @CsvSource(delimiter = '|', textBlock = """
            FullTime          | FULL_TIME
            Full-time         | FULL_TIME
            Full Time         | FULL_TIME
            PartTime          | PART_TIME
            Part-time         | PART_TIME
            Contract          | CONTRACT
            Contractor        | CONTRACT
            Temporary         | CONTRACT
            Intern            | INTERNSHIP
            Internship        | INTERNSHIP
            """)
    void atsHints(String hint, EmploymentType expected) {
        assertThat(detect(hint, "Software Engineer", null)).isEqualTo(expected);
    }

    @Test
    void internTitleBeatsFullTimeHint() {
        // Lever often labels internships "Full-time"
        assertThat(detect("Full-time", "Software Engineer Intern", null)).isEqualTo(EmploymentType.INTERNSHIP);
    }

    @Test
    void title() {
        assertThat(detect(null, "Data Engineer - Flight Data (contract)", null)).isEqualTo(EmploymentType.CONTRACT);
        assertThat(detect(null, "Part-Time Help Desk Technician", null)).isEqualTo(EmploymentType.PART_TIME);
        assertThat(detect(null, "Full-Time Software Engineer", null)).isEqualTo(EmploymentType.FULL_TIME);
    }

    @Test
    void description() {
        assertThat(detect(null, "Engineer", "This is a 6-month contract role.")).isEqualTo(EmploymentType.CONTRACT);
        assertThat(detect(null, "Engineer", "This is a full-time position with benefits."))
                .isEqualTo(EmploymentType.FULL_TIME);
    }

    @Test
    void unknownWhenNothingSaid() {
        assertThat(detect(null, "Engineer", "Build great things.")).isEqualTo(EmploymentType.UNKNOWN);
        assertThat(detect(null, "Engineer", null)).isEqualTo(EmploymentType.UNKNOWN);
    }
}
