package io.github.tranzmatt.takfeeds.core;

import java.time.Instant;

/** What a feed is doing, for display. {@code lastError} is null when the last poll and sends were fine. */
public record FeedStatus(State state, long eventsSent, String lastError, Instant lastPoll) {
    public enum State { IDLE, WAITING_FOR_POSITION, POLLING, ERROR, DISABLED }

    static FeedStatus initial() {
        return new FeedStatus(State.IDLE, 0, null, null);
    }
}
