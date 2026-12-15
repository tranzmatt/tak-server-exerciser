package io.github.tranzmatt.takfeeds.core;

/** Which position the user wants feeds to follow. */
public enum PositionMode {
    /** Follow the client's own location (GPS or whatever the client uses), falling back to the pinned spot. */
    CLIENT,
    /** Use only the pinned spot. */
    PINNED
}
