package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;

/** A place CoT events go: the local map, a TAK Server, or stdout in the dev tool. */
public interface CotSink {
    /** Stable name used to enable or disable the sink, e.g. {@code "local"} or {@code "server"}. */
    String name();

    /** False when the sink cannot take events right now (for example no server connection). Checked per event. */
    boolean available();

    /** Delivers one {@code <event>} XML string. A failure is recorded by the controller and never stops other sinks. */
    void send(String xml) throws IOException;
}
