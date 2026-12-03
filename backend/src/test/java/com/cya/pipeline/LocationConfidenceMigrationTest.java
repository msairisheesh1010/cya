package com.cya.pipeline;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Migrates a real Postgres to V3, inserts pre-existing jobs, then runs V4 and checks the backfill. */
@Testcontainers
class LocationConfidenceMigrationTest {

    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    private Flyway flyway(String target) {
        return Flyway.configure()
                .dataSource(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword())
                .locations("classpath:db/migration")
                .target(target)
                .load();
    }

    @Test
    void backfillsExistingRowsAndMakesColumnRequired() throws SQLException {
        flyway("3").migrate();

        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.execute("INSERT INTO companies (id, name, domain) VALUES (1, 'Acme', 'acme.test')");
            st.execute("""
                    INSERT INTO company_sources (id, company_id, source_key, source_type) VALUES
                        (1, 1, 'greenhouse:acme', 'GREENHOUSE'),
                        (2, 1, 'lever:acme', 'LEVER'),
                        (3, 1, 'ashby:acme', 'ASHBY')
                    """);
            insertJob(st, 1, "gh-city", "San Francisco, CA");
            insertJob(st, 1, "gh-na", "N/A");
            insertJob(st, 1, "gh-remote", "Remote");
            insertJob(st, 2, "lv-hq", "HQ");
            insertJob(st, 3, "ab-global", "Remote, Global");
            insertJob(st, 3, "ab-amer", "Remote, AMER");
        }

        flyway("latest").migrate();

        try (Connection c = connect(); Statement st = c.createStatement()) {
            Map<String, String> byId = new HashMap<>();
            try (var rs = st.executeQuery("SELECT external_id, location_confidence FROM jobs")) {
                while (rs.next()) byId.put(rs.getString(1), rs.getString(2));
            }
            assertThat(byId).containsExactlyInAnyOrderEntriesOf(Map.of(
                    "gh-city", "US_EXPLICIT",
                    "gh-na", "US_FROM_OFFICE",
                    "gh-remote", "REMOTE_UNSPECIFIED",
                    "lv-hq", "US_EXPLICIT",
                    "ab-global", "REMOTE_UNSPECIFIED",
                    "ab-amer", "REMOTE_UNSPECIFIED"));

            // NOT NULL and the CHECK constraint now hold for new rows.
            assertThatThrownBy(() -> insertJob(st, 1, "no-confidence", "Austin, TX"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("location_confidence");
            assertThatThrownBy(() -> st.execute("UPDATE jobs SET location_confidence = 'MAYBE'"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("location_confidence");
        }
    }

    private static void insertJob(Statement st, long sourceId, String externalId, String location)
            throws SQLException {
        st.execute(String.format("""
                INSERT INTO jobs (company_id, source_id, external_id, url, url_hash, title, location_raw, content_hash)
                VALUES (1, %d, '%s', 'https://acme.test/%s', 'h', 'Engineer', '%s', 'c')
                """, sourceId, externalId, externalId, location));
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
    }
}
