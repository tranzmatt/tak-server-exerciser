package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

/** A source of public data that turns into CoT events for a set of areas. */
public interface Feed {
    String name();

    Duration defaultInterval();

    String description();

    /**
     * Why this feed cannot poll right now (for example "needs a TomTom key"), or empty when it can. The controller
     * asks before every poll, so a feed starts by itself once what it was missing appears.
     */
    default Optional<String> blocker() {
        return Optional.empty();
    }

    /** Polls the source once and returns events for all areas, de-duplicated by uid. */
    List<CotEvent> fetch(List<Area> areas) throws Exception;
}
