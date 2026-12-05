package com.cya;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * Only one network-heavy command (discover, discover-enterprise, resolve, poll-once, run, ...) at a time: each runs
 * its own rate limiters and pacers, so two at once could together go over a host's limit.
 *
 * <p>A Postgres session advisory lock, taken while the application context starts (before schedulers, polling or
 * the web port) on a connection held for the life of the process. A crashed process loses its connection, so the
 * lock never outlives it. The holder names itself in that connection's {@code application_name}; a command that
 * finds the lock taken reads it from {@code pg_locks} / {@code pg_stat_activity} and stops with that name.
 *
 * <p>{@code cya.lock.command} names the command (set by {@link CyaApplication}); the API-only server sets none
 * and takes no lock, unless it polls ({@code CYA_POLLING_ENABLED=true}).
 */
@Component
public class NetworkLock {

    private static final Logger log = LoggerFactory.getLogger(NetworkLock.class);

    /** The lock key ("CYA1"): class id 0, object id this value in pg_locks. */
    static final int KEY = 0x43594131;

    /** Thrown at startup when another command holds the lock. */
    public static class Held extends RuntimeException {
        private final String holder;

        Held(String command, String holder) {
            super("Cannot start '" + command + "': another network-heavy Cya command is running: " + holder
                    + ". Only one of discover, discover-enterprise, resolve, poll-once and run (or a polling server)"
                    + " runs at a time, so their rate limits add up correctly. Wait for it to finish (or stop it),"
                    + " then retry.");
            this.holder = holder;
        }

        public String holder() {
            return holder;
        }
    }

    private final DataSource dataSource;
    private final String command;
    private Connection held;

    public NetworkLock(DataSource dataSource, @Value("${cya.lock.command:}") String command,
                       @Value("${cya.polling.enabled:false}") boolean polling) {
        this.dataSource = dataSource;
        this.command = !command.isBlank() ? command : polling ? "serve (polling)" : null;
    }

    @PostConstruct
    void acquireAtStartup() throws SQLException {
        if (command != null) acquire();
    }

    /** Takes the lock or throws {@link Held}. Idempotent. */
    public synchronized void acquire() throws SQLException {
        if (held != null) return;
        Connection c = dataSource.getConnection();
        try {
            c.setAutoCommit(true);
            try (var st = c.prepareStatement("SELECT set_config('application_name', ?, false)")) {
                st.setString(1, label());
                st.execute();
            }
            boolean got;
            try (var st = c.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                st.setLong(1, KEY);
                try (var rs = st.executeQuery()) {
                    rs.next();
                    got = rs.getBoolean(1);
                }
            }
            if (!got) throw new Held(command, holder(c));
            held = c;
            log.info("network lock taken by {}", label());
        } catch (SQLException | RuntimeException e) {
            close(c);
            throw e;
        }
    }

    /** Who holds the lock, from the holder's application_name and session start. */
    private static String holder(Connection c) throws SQLException {
        try (var st = c.prepareStatement("""
                SELECT a.application_name, to_char(a.backend_start, 'YYYY-MM-DD HH24:MI'), coalesce(host(a.client_addr), 'local')
                FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid
                WHERE l.locktype = 'advisory' AND l.classid = 0 AND l.objid = ? AND l.objsubid = 1 AND l.granted
                """)) {
            st.setLong(1, KEY);
            try (var rs = st.executeQuery()) {
                if (!rs.next()) return "unknown (the lock was released a moment ago: retry)";
                String name = rs.getString(1);
                return (name == null || name.isBlank() ? "an unnamed session" : name)
                        + ", connected since " + rs.getString(2) + " from " + rs.getString(3);
            }
        }
    }

    /** "cya discover-enterprise pid=1234 started=2026-12-04 03:12" (application_name keeps 63 characters). */
    private String label() {
        String pid = String.valueOf(ProcessHandle.current().pid());
        String started = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"));
        String s = "cya " + command + " pid=" + pid + " started=" + started;
        return s.length() <= 63 ? s : s.substring(0, 63);
    }

    public synchronized boolean isHeld() {
        return held != null;
    }

    @PreDestroy
    public synchronized void release() {
        if (held == null) return;
        try (var st = held.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            st.setLong(1, KEY);
            st.execute();
        } catch (SQLException e) {
            log.warn("network lock release failed (closing the session releases it): {}", e.getMessage());
        }
        close(held);
        held = null;
    }

    /** Back to the pool without our name on it. */
    private static void close(Connection c) {
        try (var st = c.createStatement()) {
            st.execute("RESET application_name");
        } catch (SQLException ignored) {
            // closing below is what matters
        }
        try {
            c.close();
        } catch (SQLException ignored) {
            // the session is gone either way
        }
    }
}
