package com.cya.alerts;

import com.cya.api.JobQueryParser;
import com.cya.api.ApiException;
import com.cya.search.JobQuery;
import com.cya.search.JobSummary;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationTextTest {

    static JobSummary job(String company, String location, String level, JobSummary.Salary salary) {
        return new JobSummary(1, "Senior Backend Engineer", company, null, null, location, null, null, "REMOTE", null,
                null, level, null, null, null, List.of(), salary, null, Instant.EPOCH, Instant.EPOCH, false, false, null);
    }

    @Test
    void jobLineHasCompanyLocationLevelAndPay() {
        var yearly = new JobSummary.Salary(new BigDecimal("150000"), new BigDecimal("190000"), "USD", "YEAR", null, null);
        assertThat(NotificationText.jobLine(job("Acme", "Austin, TX", "SENIOR", yearly)))
                .isEqualTo("Acme · Austin, TX · Senior · $150k–$190k");
        var hourly = new JobSummary.Salary(new BigDecimal("45.50"), new BigDecimal("60"), "USD", "HOUR", null, null);
        assertThat(NotificationText.jobLine(job("Acme", null, "NOT_SPECIFIED", hourly)))
                .isEqualTo("Acme · Remote · $45.5–$60/hr");
        assertThat(NotificationText.jobLine(job("Acme", "Remote - US", null, null))).isEqualTo("Acme · Remote - US");
    }

    @Test
    void groupTitleNamesTheSearchWhenThereIsOne() {
        var a = new AlertMatch(1, 7, "Backend · Remote", "", job("A", null, null, null));
        var b = new AlertMatch(1, 8, "Data", "", job("B", null, null, null));
        assertThat(NotificationText.groupTitle(List.of(a, a, a))).isEqualTo("3 more new jobs: Backend · Remote");
        assertThat(NotificationText.groupTitle(List.of(a, b))).isEqualTo("2 more new jobs match your saved searches");
        assertThat(NotificationText.groupBody(List.of(a, a, a, a, a)).lines().toList())
                .containsExactly("Senior Backend Engineer — A", "Senior Backend Engineer — A",
                        "Senior Backend Engineer — A", "and 2 more");
    }

    // ------------------------------------------------------------------ a saved search as an alert query

    final ObjectMapper json = new ObjectMapper();

    @Test
    void alertsUseTheSearchFiltersButNotSinceFreshSortPagingOrStatus() throws Exception {
        var filters = json.readTree("""
                {"category": ["Software Engineering"], "level": "senior,staff_plus", "salaryMin": 150000,
                 "since": "24h", "fresh": "true", "sort": "salary", "page": 3, "size": 5, "status": "SAVED"}""");
        JobQuery q = JobQueryParser.forAlerts("backend java", filters);
        assertThat(q.q()).isEqualTo("backend java");
        assertThat(q.facetFilters()).containsEntry("category", List.of("Software Engineering"))
                .containsEntry("level", List.of("SENIOR", "STAFF_PLUS"));
        assertThat(q.salaryMin()).isEqualTo(150000);
        assertThat(q.since()).isNull();
        assertThat(q.freshOnly()).isFalse();
        assertThat(q.status()).isNull();
    }

    @Test
    void anUnknownValueIsRejectedLikeInASearch() throws Exception {
        assertThatThrownBy(() -> JobQueryParser.forAlerts(null, json.readTree("{\"level\":\"WIZARD\"}")))
                .isInstanceOf(ApiException.class).hasMessageContaining("Unknown level");
    }

    @Test
    void theSavedSearchAsAnAppUrlQuery() throws Exception {
        var filters = json.readTree("{\"category\":[\"AI/ML\",\"Data\"],\"workMode\":\"REMOTE\",\"q\":\"ignored\"}");
        assertThat(JobQueryParser.toQueryString("ml engineer", filters))
                .isEqualTo("q=ml%20engineer&category=AI/ML,Data&workMode=REMOTE");
    }
}
