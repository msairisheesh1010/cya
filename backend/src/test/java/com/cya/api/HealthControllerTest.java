package com.cya.api;

import com.meilisearch.sdk.Client;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class HealthControllerTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final Client meili = mock(Client.class);
    private final HealthController controller = new HealthController(jdbc, meili);

    @Test
    void okWhenDbAndSearchAreUp() throws Exception {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(meili.health()).thenReturn("available");

        var res = controller.health();

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody().status()).isEqualTo("OK");
        assertThat(res.getBody().db()).isEqualTo("UP");
        assertThat(res.getBody().search()).isEqualTo("UP");
    }

    @Test
    void degradedWith503WhenSearchIsDown() throws Exception {
        when(jdbc.queryForObject("SELECT 1", Integer.class)).thenReturn(1);
        when(meili.health()).thenThrow(new RuntimeException("connection refused"));

        var res = controller.health();

        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(res.getBody().status()).isEqualTo("DEGRADED");
        assertThat(res.getBody().search()).isEqualTo("DOWN");
    }
}
