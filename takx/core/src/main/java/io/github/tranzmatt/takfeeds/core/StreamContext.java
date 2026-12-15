package io.github.tranzmatt.takfeeds.core;

import java.util.List;

/** What the controller gives a {@link StreamFeed} session. */
public interface StreamContext {
    /** Where the user is now; can change during a session. Never empty during a session. */
    List<Area> areas();

    /** True once the session must end (the feed was switched off, restarted or the controller stopped). */
    boolean stopped();

    /** Hands events to the send queue. */
    void emit(List<CotEvent> events);

    /** Says the connection is up: the feed shows as streaming and the reconnect pause starts over. */
    void connected();
}
