package com.cya.pipeline.classify;

import com.cya.adapters.RawJob;
import com.cya.pipeline.classify.Classification.Salary;
import com.cya.pipeline.classify.Classification.SalaryPeriod;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SalaryParserTest {

    private static Salary text(String description) {
        return SalaryParser.parse(Map.of(), null, "Software Engineer", description);
    }

    private static void assertRange(Salary s, long min, long max, SalaryPeriod p) {
        assertThat(s).isNotNull();
        assertThat(s.period()).isEqualTo(p);
        assertThat(s.min()).isEqualByComparingTo(BigDecimal.valueOf(min));
        assertThat(s.max()).isEqualByComparingTo(BigDecimal.valueOf(max));
    }

    @Test
    void structuredYearlyHints() {
        Salary s = SalaryParser.parse(Map.of(RawJob.Extra.SALARY_MIN, "150000", RawJob.Extra.SALARY_MAX, "200000",
                RawJob.Extra.SALARY_CURRENCY, "USD", RawJob.Extra.SALARY_INTERVAL, "YEAR"), null, "x", null);
        assertRange(s, 150_000, 200_000, SalaryPeriod.YEAR);
        assertThat(s.minAnnual()).isEqualByComparingTo("150000");
        assertThat(s.currency()).isEqualTo("USD");
    }

    @Test
    void hourlyIsKeptAsPostedAndAnnualIsTimes2080() {
        Salary s = SalaryParser.parse(Map.of(RawJob.Extra.SALARY_MIN, "40", RawJob.Extra.SALARY_MAX, "55",
                RawJob.Extra.SALARY_INTERVAL, "HOUR"), null, "x", null);
        assertRange(s, 40, 55, SalaryPeriod.HOUR);
        assertThat(s.minAnnual()).isEqualByComparingTo("83200");
        assertThat(s.maxAnnual()).isEqualByComparingTo("114400");
    }

    @Test
    void monthlyHintBecomesYearly() {
        Salary s = SalaryParser.parse(Map.of(RawJob.Extra.SALARY_MIN, "10000", RawJob.Extra.SALARY_INTERVAL, "MONTH"),
                null, "x", null);
        assertRange(s, 120_000, 120_000, SalaryPeriod.YEAR);
    }

    @Test
    void ashbyCompensationSummary() {
        Salary s = SalaryParser.parse(Map.of(), "$180K – $240K • Offers Equity", "x", null);
        assertRange(s, 180_000, 240_000, SalaryPeriod.YEAR);
    }

    @Test
    void descriptionRanges() {
        assertRange(text("The base salary range for this role is $120,000 - $160,000 per year."),
                120_000, 160_000, SalaryPeriod.YEAR);
        assertRange(text("Pay range: $45.00 - $60.00 per hour"), 45, 60, SalaryPeriod.HOUR);
        assertRange(text("Compensation: $150k–$190k + equity"), 150_000, 190_000, SalaryPeriod.YEAR);
    }

    @Test
    void hourlyDescriptionKeepsHourlyFigures() {
        Salary s = text("The hourly rate for this position is $50/hr to $70/hr.");
        assertRange(s, 50, 70, SalaryPeriod.HOUR);
        assertThat(s.maxAnnual()).isEqualByComparingTo("145600");
    }

    @Test
    void dollarFiguresThatAreNotPayAreIgnored() {
        assertThat(text("We raised $50M in Series B funding from top investors.")).isNull();
        assertThat(text("We have helped customers save $200,000 a year.")).isNull();
        assertThat(text("Includes a $5,000 annual learning stipend.")).isNull();
        assertThat(text("Build great things.")).isNull();
    }

    @Test
    void implausibleAmountsAreRejected() {
        assertThat(text("Salary: $5 - $6 per hour")).isNull();
        assertThat(text("Salary: $10,000 - $900,000")).isNull(); // high end more than 4x the low end
    }

    @Test
    void nonUsdHasNoAnnualFigures() {
        Salary s = SalaryParser.parse(Map.of(RawJob.Extra.SALARY_MIN, "100000", RawJob.Extra.SALARY_CURRENCY, "EUR",
                RawJob.Extra.SALARY_INTERVAL, "YEAR"), null, "x", null);
        assertThat(s.minAnnual()).isNull();
    }
}
