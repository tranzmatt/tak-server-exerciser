package io.github.tranzmatt.takfeeds.core;

import java.util.List;

/** The API keys the feeds can use. Only these names are ever read from the environment or a keys file. */
public final class KeyNames {
    public static final List<String> ALL = List.of("TOMTOM_API_KEY", "FIRMS_MAP_KEY", "AISSTREAM_API_KEY");

    private KeyNames() {}
}
