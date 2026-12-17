package io.github.tranzmatt.takfeeds.core;

import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The map item the user chose to follow, if any. The plugin reports where it is; the feeds read it from their own
 * threads. When the item has no position any more, the last one is kept. Not saved: a restart follows nothing.
 */
public final class Follow implements Supplier<Optional<Follow.Target>> {
    /** @param quiet how long since the item last reported; zero if that is not known. */
    public record Target(String name, Fix fix, Duration quiet) {}

    private final Clock clock;
    private String name;
    private Fix fix;
    private Fix taken;
    private long heardMillis;

    public Follow(Clock clock) {
        this.clock = clock;
    }

    /** @param heard when the item last reported, in epoch milliseconds, or 0 if not known. */
    public synchronized void start(String itemName, Fix at, long heard) {
        name = itemName;
        fix = at;
        taken = null;
        heardMillis = heard;
    }

    /** Where the item is now; does nothing if nothing is followed. */
    public synchronized void update(Optional<Fix> at, long heard) {
        if (name != null) {
            fix = at.orElse(fix);
            heardMillis = heard;
        }
    }

    public synchronized void stop() {
        name = null;
        fix = null;
        taken = null;
    }

    public synchronized Optional<Target> current() {
        if (name == null) {
            return Optional.empty();
        }
        long quiet = heardMillis <= 0 ? 0 : Math.max(0, clock.millis() - heardMillis);
        return Optional.of(new Target(name, fix, Duration.ofMillis(quiet)));
    }

    /** The position, if it is new since the last call: when the map should be moved. */
    public synchronized Optional<Fix> takeMove() {
        if (name == null || fix.equals(taken)) {
            return Optional.empty();
        }
        taken = fix;
        return Optional.of(fix);
    }

    @Override
    public Optional<Target> get() {
        return current();
    }
}
