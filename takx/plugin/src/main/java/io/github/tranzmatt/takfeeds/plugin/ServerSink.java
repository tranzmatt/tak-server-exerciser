package io.github.tranzmatt.takfeeds.plugin;

import com.atakmap.commoncommo.CoTSendMethod;
import com.atakmap.commoncommo.CommoException;
import gov.tak.api.comms.commo.ICommonCommoManager;
import gov.tak.api.comms.takserver.ITakServerConnection;
import gov.tak.api.comms.takserver.ITakServerConnectionManager;
import io.github.tranzmatt.takfeeds.core.CotSink;
import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/** Sends events to the TAK Server(s) this client is connected to, so other clients see them. */
final class ServerSink implements CotSink {
    private final ICommonCommoManager commo;
    private final ITakServerConnectionManager servers;
    private final AtomicLong sent = new AtomicLong();

    ServerSink(ICommonCommoManager commo, ITakServerConnectionManager servers) {
        this.commo = commo;
        this.servers = servers;
    }

    @Override
    public String name() {
        return "server";
    }

    /** True while at least one enabled TAK Server connection is up; the local map keeps working without one. */
    @Override
    public boolean available() {
        for (ITakServerConnection c : servers.getTakServerConnections()) {
            if (c.isEnabled() && c.isConnected()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void send(String xml) throws IOException {
        try {
            commo.broadcastCoT(xml, CoTSendMethod.TAK_SERVER);
        } catch (CommoException e) {
            throw new IOException("TAK Server send failed: " + e.getMessage(), e);
        }
        sent.incrementAndGet();
    }

    long sent() {
        return sent.get();
    }
}
