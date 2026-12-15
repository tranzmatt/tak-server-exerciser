package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;
import java.util.List;

/**
 * A feed that keeps a connection open and pushes events as they arrive. The controller runs one thread per enabled
 * stream feed and calls {@link #session} again (with a growing pause) whenever it ends or fails, so a feed only
 * has to know how to run one connection. {@link #fetch} is never called.
 */
public interface StreamFeed extends Feed {
    /**
     * Runs one connection until it ends or {@link StreamContext#stopped()} turns true, calling
     * {@link StreamContext#connected()} once it is up and {@link StreamContext#emit} for every event. Throw to
     * report a failure (the message is masked and shown); returning normally means the connection ended.
     */
    void session(StreamContext ctx) throws Exception;

    @Override
    default Duration defaultInterval() {
        return Duration.ofSeconds(60);
    }

    @Override
    default List<CotEvent> fetch(List<Area> areas) {
        return List.of();
    }
}
