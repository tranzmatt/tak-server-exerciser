package io.github.tranzmatt.takfeeds.core;

/** A position on Earth. Out-of-range or non-numeric coordinates cannot be constructed. */
public record Fix(double lat, double lon) {
    public Fix {
        if (!(lat >= -90.0 && lat <= 90.0) || !(lon >= -180.0 && lon <= 180.0)) {
            throw new IllegalArgumentException("coordinates out of range: " + lat + ", " + lon);
        }
    }
}
