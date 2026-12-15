package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.time.Duration;

/** Opens WebSocket links; a fake of this is how the streaming feeds are tested without a network. */
@FunctionalInterface
public interface WebSocketConnector {
    WebSocketLink open(String url, Duration connectTimeout) throws IOException;
}
