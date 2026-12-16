package io.github.tranzmatt.takfeeds.plugin;

import gov.tak.api.cot.ICotEventReceiver;
import gov.tak.api.cot.event.CotEvent;
import gov.tak.api.cot.importer.ImportResult;
import io.github.tranzmatt.takfeeds.core.AreaBook;
import io.github.tranzmatt.takfeeds.core.CotSink;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Puts events on this client's own map, the same way a CoT message arriving from the network would. */
final class LocalMapSink implements CotSink {
    private final ICotEventReceiver receiver;
    private final AreaBook areas;
    private final AtomicLong sent = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    LocalMapSink(ICotEventReceiver receiver, AreaBook areas) {
        this.receiver = receiver;
        this.areas = areas;
    }

    @Override
    public String name() {
        return "local";
    }

    @Override
    public boolean available() {
        return true;
    }

    @Override
    public void send(String xml) throws IOException {
        CotEvent event;
        try {
            event = CotEvent.parse(xml);
        } catch (RuntimeException e) {
            throw new IOException("TAKX could not parse the event: " + e.getMessage(), e);
        }
        if (event == null || !event.isValid()) {
            throw new IOException("TAKX did not accept the event as valid CoT");
        }
        // The import runs on TAKX's side; do not hold the sender up waiting for it, just count a refusal.
        receiver.cotEventReceived(event).whenComplete((result, error) -> {
            if (error != null || result == ImportResult.FAILURE) {
                failed.incrementAndGet();
            }
        });
        sent.incrementAndGet();
        areas.note(xml);
    }

    long sent() {
        return sent.get();
    }

    long failed() {
        return failed.get();
    }
}
