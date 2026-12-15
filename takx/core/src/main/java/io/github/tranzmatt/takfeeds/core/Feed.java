package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;
import java.util.List;

/** A source of public data that turns into CoT events for a set of areas. */
public interface Feed {
    String name();

    Duration defaultInterval();

    String description();

    /** Polls the source once and returns events for all areas, de-duplicated by uid. */
    List<CotEvent> fetch(List<Area> areas) throws Exception;
}
