package com.cya.alerts;

import java.util.List;

/**
 * A way to tell a user about matching jobs. Browser push is the only one today; email (a digest or per-match mails)
 * would be another implementation, picked up by {@link AlertDispatcher} without changes there.
 */
public interface AlertChannel {

    String name();

    /** Configured and able to send (push: VAPID keys set). */
    boolean enabled();

    /** One new job that matched one of the user's saved searches. */
    Result sendJob(long userId, AlertMatch match);

    /** Several matches at once (more than the per-minute threshold). */
    Result sendGroup(long userId, List<AlertMatch> matches);

    /** "Notifications work": the UI's test button. */
    Result sendTest(long userId);

    /**
     * @param sent    deliveries handed to the channel (push: accepted by the push service)
     * @param failed  deliveries that failed (kept, retried with the next message)
     * @param removed destinations that are gone for good and were removed (push: 404/410)
     */
    record Result(int sent, int failed, int removed) {
        public static final Result NONE = new Result(0, 0, 0);

        public Result plus(Result o) {
            return new Result(sent + o.sent, failed + o.failed, removed + o.removed);
        }
    }
}
