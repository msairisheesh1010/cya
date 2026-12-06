package com.cya.alerts;

import com.cya.search.JobSummary;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** First 5 matches in a minute go out one by one, at once; the rest come as one grouped notification. */
class AlertDispatcherTest {

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2026-12-06T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }

        void plus(Duration d) {
            now = now.plus(d);
        }
    }

    static final class RecordingChannel implements AlertChannel {
        final List<String> sent = new ArrayList<>();
        boolean enabled = true;

        @Override
        public String name() {
            return "test";
        }

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public Result sendJob(long userId, AlertMatch m) {
            sent.add("user" + userId + " job " + m.job().id());
            return new Result(1, 0, 0);
        }

        @Override
        public Result sendGroup(long userId, List<AlertMatch> ms) {
            sent.add("user" + userId + " group " + ms.stream().map(m -> m.job().id()).toList());
            return new Result(1, 0, 0);
        }

        @Override
        public Result sendTest(long userId) {
            return Result.NONE;
        }
    }

    final MutableClock clock = new MutableClock();
    final RecordingChannel channel = new RecordingChannel();
    final AlertsProperties props = new AlertsProperties(null, 5, Duration.ofMinutes(1), null, null, null, null);
    final AlertDispatcher dispatcher = new AlertDispatcher(List.of(channel), props, null, clock);

    static AlertMatch match(long user, long jobId) {
        var job = new JobSummary(jobId, "Job " + jobId, "Acme", null, null, "Austin, TX", "Austin", "TX", null,
                null, null, "SENIOR", null, null, null, List.of(), null, null, Instant.EPOCH, Instant.EPOCH, false,
                false, null);
        return new AlertMatch(user, 7, "Backend", "q=backend", job);
    }

    @Test
    void fiveAtOnceThenTheRestGroupedWhenTheMinuteEnds() {
        for (long id = 1; id <= 9; id++) {
            dispatcher.offer(match(1, id));
            clock.plus(Duration.ofSeconds(3));
        }
        assertThat(channel.sent).containsExactly("user1 job 1", "user1 job 2", "user1 job 3", "user1 job 4",
                "user1 job 5");

        dispatcher.tick(); // 27 s in: the window is still open
        assertThat(channel.sent).hasSize(5);

        clock.plus(Duration.ofSeconds(40));
        dispatcher.tick();
        assertThat(channel.sent).hasSize(6).last().isEqualTo("user1 group [6, 7, 8, 9]");

        // a new minute: immediate again
        dispatcher.offer(match(1, 10));
        assertThat(channel.sent).last().isEqualTo("user1 job 10");
    }

    @Test
    void exactlyFiveIsNotGrouped() {
        for (long id = 1; id <= 5; id++) dispatcher.offer(match(1, id));
        clock.plus(Duration.ofMinutes(2));
        dispatcher.tick();
        assertThat(channel.sent).hasSize(5).allMatch(s -> s.contains(" job "));
    }

    @Test
    void aMatchAfterTheWindowFlushesTheHeldGroupFirst() {
        for (long id = 1; id <= 7; id++) dispatcher.offer(match(1, id));
        clock.plus(Duration.ofSeconds(61)); // no tick ran yet
        dispatcher.offer(match(1, 8));
        assertThat(channel.sent.subList(5, 7)).containsExactly("user1 group [6, 7]", "user1 job 8");
    }

    @Test
    void usersHaveTheirOwnWindows() {
        for (long id = 1; id <= 6; id++) dispatcher.offer(match(1, id));
        dispatcher.offer(match(2, 100));
        assertThat(channel.sent).contains("user2 job 100").doesNotContain("user1 job 6");
    }

    @Test
    void disabledChannelsSendNothing() {
        channel.enabled = false;
        dispatcher.offer(match(1, 1));
        assertThat(channel.sent).isEmpty();
        assertThat(dispatcher.anyChannelEnabled()).isFalse();
    }
}
