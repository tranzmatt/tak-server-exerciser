package io.github.tranzmatt.takfeeds.core;

import java.util.Optional;

/** A position on Earth. Out-of-range or non-numeric coordinates cannot be constructed. */
public record Fix(double lat, double lon) {
    public Fix {
        if (!(lat >= -90.0 && lat <= 90.0) || !(lon >= -180.0 && lon <= 180.0)) {
            throw new IllegalArgumentException("coordinates out of range: " + lat + ", " + lon);
        }
    }

    /**
     * A fix as reported by a location provider, or empty if it is not a usable place: out of range, not a
     * number, or exactly 0,0, which is what providers report when they have no fix.
     */
    public static Optional<Fix> fromReceiver(double lat, double lon) {
        if (lat == 0.0 && lon == 0.0) {
            return Optional.empty();
        }
        try {
            return Optional.of(new Fix(lat, lon));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
