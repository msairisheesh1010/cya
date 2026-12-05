package com.cya;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.jdbc.JdbcTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Two processes are two NetworkLock instances on separate connections of one database. */
@JdbcTest(properties = "cya.seed.enabled=false")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class NetworkLockTest {

    @Container
    @ServiceConnection
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:16");

    @Autowired
    DataSource dataSource;
    @Autowired
    JdbcClient jdbc;

    @Test
    void oneNetworkHeavyCommandAtATimeAndTheSecondIsToldWhichHoldsIt() throws Exception {
        var discovery = new NetworkLock(dataSource, "discover-enterprise", false);
        var poll = new NetworkLock(dataSource, "poll-once", false);

        discovery.acquireAtStartup();
        assertThat(discovery.isHeld()).isTrue();

        assertThatThrownBy(poll::acquireAtStartup)
                .isInstanceOf(NetworkLock.Held.class)
                .hasMessageContaining("Cannot start 'poll-once'")
                .hasMessageContaining("cya discover-enterprise pid=" + ProcessHandle.current().pid())
                .satisfies(e -> assertThat(((NetworkLock.Held) e).holder()).startsWith("cya discover-enterprise"));
        assertThat(poll.isHeld()).isFalse();

        // a polling API server is network-heavy too
        assertThatThrownBy(new NetworkLock(dataSource, "", true)::acquireAtStartup)
                .isInstanceOf(NetworkLock.Held.class)
                .hasMessageContaining("Cannot start 'serve (polling)'");

        discovery.release();
        assertThat(discovery.isHeld()).isFalse();
        poll.acquireAtStartup(); // free again
        assertThat(poll.isHeld()).isTrue();
        poll.release();

        // the refused attempts gave their connections back without our name on them
        assertThat(jdbc.sql("SELECT count(*) FROM pg_stat_activity WHERE application_name LIKE 'cya %'")
                .query(Integer.class).single()).isZero();
    }

    @Test
    void theApiOnlyServerTakesNoLock() throws Exception {
        var holder = new NetworkLock(dataSource, "run", false);
        holder.acquireAtStartup();
        try {
            var api = new NetworkLock(dataSource, "", false);
            api.acquireAtStartup(); // no exception: not network-heavy
            assertThat(api.isHeld()).isFalse();
        } finally {
            holder.release();
        }
    }

    @Test
    void whichCommandsTakeTheLock() {
        String[] none = {};
        assertThat(CyaApplication.lockName("discover-enterprise", none)).isEqualTo("discover-enterprise");
        assertThat(CyaApplication.lockName("discover-enterprise", new String[]{"discover-enterprise", "--rename-workday"}))
                .isEqualTo("discover-enterprise");
        assertThat(CyaApplication.lockName("discover-enterprise", new String[]{"discover-enterprise", "--rename"}))
                .isEqualTo("discover-enterprise");
        assertThat(CyaApplication.lockName("discover", none)).isEqualTo("discover");
        assertThat(CyaApplication.lockName("resolve", none)).isEqualTo("resolve");
        assertThat(CyaApplication.lockName("poll-once", new String[]{"poll-once", "--dry-run"})).isEqualTo("poll-once");
        assertThat(CyaApplication.lockName("run", none)).isEqualTo("run");
        // read-only runs and commands that don't call job sites
        assertThat(CyaApplication.lockName("discover-enterprise", new String[]{"discover-enterprise", "--report"})).isNull();
        assertThat(CyaApplication.lockName("discover-enterprise", new String[]{"discover-enterprise", "--rename-preview"})).isNull();
        assertThat(CyaApplication.lockName("discover", new String[]{"discover", "--retier"})).isNull();
        assertThat(CyaApplication.lockName("serve", none)).isNull();
        assertThat(CyaApplication.lockName("classify", none)).isNull();
        assertThat(CyaApplication.lockName("reindex", none)).isNull();
    }
}
