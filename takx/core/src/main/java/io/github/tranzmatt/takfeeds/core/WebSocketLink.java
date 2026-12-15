package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.TimeoutException;

/** One open WebSocket, text messages only. Messages sent in fragments are joined before {@link #receive} returns them. */
public interface WebSocketLink extends AutoCloseable {
    void send(String text) throws IOException;

    /** The next message; {@link TimeoutException} if none arrives in time, {@link IOException} once the link has ended. */
    String receive(Duration timeout) throws IOException, TimeoutException;

    /** Ends the link and wakes anything waiting in {@link #receive}. Safe to call twice. */
    @Override
    void close();
}
