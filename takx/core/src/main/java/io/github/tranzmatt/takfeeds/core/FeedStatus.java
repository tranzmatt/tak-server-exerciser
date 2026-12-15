package io.github.tranzmatt.takfeeds.core;

import java.time.Instant;

/**
 * What a feed is doing, for display. {@code lastError} is null when the last poll and sends were fine. In state
 * {@code NEEDS_KEY} it holds the reason the feed cannot run, which is not an error. {@code RATE_LIMITED} means the
 * server said "too many requests"; the feed waits before it asks again.
 */
public record FeedStatus(State state, long eventsSent, String lastError, Instant lastPoll) {
    public enum State { IDLE, WAITING_FOR_POSITION, POLLING, ERROR, DISABLED, NEEDS_KEY, STREAMING, RATE_LIMITED }

    static FeedStatus initial() {
        return new FeedStatus(State.IDLE, 0, null, null);
    }
}
