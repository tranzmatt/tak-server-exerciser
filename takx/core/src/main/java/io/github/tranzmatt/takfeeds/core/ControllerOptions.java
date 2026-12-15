package io.github.tranzmatt.takfeeds.core;

/** Sending limits: {@code sendRatePerSecond} events per second at most, {@code maxQueue} events waiting at most. */
public record ControllerOptions(double sendRatePerSecond, int maxQueue) {
    public ControllerOptions {
        if (!(sendRatePerSecond > 0)) {
            throw new IllegalArgumentException("sendRatePerSecond must be positive");
        }
        if (maxQueue < 1) {
            throw new IllegalArgumentException("maxQueue must be at least 1");
        }
    }

    public static ControllerOptions defaults() {
        return new ControllerOptions(50, 5000);
    }
}
