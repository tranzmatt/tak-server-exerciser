package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;

/**
 * Sending limits: {@code sendRatePerSecond} events per second at most, {@code maxQueue} events waiting at most.
 * Stream feeds wait {@code streamBackoffStart} before reconnecting, doubling up to {@code streamBackoffMax}.
 */
public record ControllerOptions(double sendRatePerSecond, int maxQueue, Duration streamBackoffStart,
        Duration streamBackoffMax) {
    public ControllerOptions {
        if (!(sendRatePerSecond > 0)) {
            throw new IllegalArgumentException("sendRatePerSecond must be positive");
        }
        if (maxQueue < 1) {
            throw new IllegalArgumentException("maxQueue must be at least 1");
        }
        if (streamBackoffStart.isZero() || streamBackoffStart.isNegative() || streamBackoffMax.compareTo(streamBackoffStart) < 0) {
            throw new IllegalArgumentException("stream backoff must be positive and the maximum at least the start");
        }
    }

    public ControllerOptions(double sendRatePerSecond, int maxQueue) {
        this(sendRatePerSecond, maxQueue, Duration.ofSeconds(2), Duration.ofSeconds(60));
    }

    public static ControllerOptions defaults() {
        return new ControllerOptions(50, 5000);
    }
}
