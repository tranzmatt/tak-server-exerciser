package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GpsdFollowerTest {
    private static final String TPV = "{\"class\":\"TPV\",\"mode\":3,\"lat\":27.9506,\"lon\":-82.4572}";
    private static final String TPV2 = "{\"class\":\"TPV\",\"mode\":3,\"lat\":28.5,\"lon\":-81.3}";

    private final Settings settings = new Settings();
    private ServerSocket first;
    private ServerSocket second;
    private GpsdFollower follower;

    @BeforeEach
    void listen() throws IOException {
        first = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        second = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
        follower = new GpsdFollower(settings, Clock.systemUTC());
    }

    @AfterEach
    void close() throws IOException {
        follower.close();
        first.close();
        second.close();
    }

    private static void waitFor(BooleanSupplier cond, String what) throws InterruptedException {
        long end = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(20);
        }
    }

    private static void send(Socket s, String line) throws IOException {
        s.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();
    }

    /** True once the peer has closed its end: the next read reports end of stream. */
    private static boolean peerClosed(Socket s) {
        try {
            s.setSoTimeout(50);
            InputStream in = s.getInputStream();
            while (in.available() > 0) {
                in.read();
            }
            return in.read() < 0;
        } catch (java.net.SocketTimeoutException e) {
            return false;
        } catch (IOException e) {
            return true;
        }
    }

    @Test
    void doesNothingUnlessGpsdIsTheChosenSource() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        assertEquals(Optional.empty(), follower.current());
        assertEquals("", follower.statusText());
        first.setSoTimeout(300);
        try {
            first.accept().close();
            throw new AssertionError("a client connected although gpsd was not chosen");
        } catch (java.net.SocketTimeoutException expected) {
            // good: nobody connected
        }
    }

    @Test
    void statusTextOnlyReportsItNeverStartsOrStopsAnything() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        settings.setMode(PositionMode.GPSD);
        assertEquals("", follower.statusText(), "nothing has started yet, so there is nothing to report");
        first.setSoTimeout(300);
        try {
            first.accept().close();
            throw new AssertionError("statusText() started a client; it runs on the event thread and must not");
        } catch (java.net.SocketTimeoutException expected) {
            // good
        }
        follower.current(); // now it is started
        first.setSoTimeout(5000);
        try (Socket a = first.accept()) {
            settings.setMode(PositionMode.CLIENT);
            assertEquals("", follower.statusText(), "gpsd is no longer chosen, so there is nothing to show");
            assertTrue(!peerClosed(a), "statusText() must not have stopped the client");
        }
    }

    @Test
    void followsTheChosenGpsdAndReportsItsState() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        settings.setMode(PositionMode.GPSD);
        follower.current(); // starts it
        try (Socket s = first.accept()) {
            waitFor(() -> follower.statusText().endsWith(": connected, no fix"), "connected, no fix");
            assertEquals("gpsd 127.0.0.1:" + first.getLocalPort() + ": connected, no fix", follower.statusText());
            send(s, TPV);
            waitFor(() -> follower.current().isPresent(), "a fix");
            assertEquals(new Fix(27.9506, -82.4572), follower.current().orElseThrow());
            assertEquals("gpsd 127.0.0.1:" + first.getLocalPort() + ": fix", follower.statusText());
        }
    }

    @Test
    void anUnreachableGpsdIsExplained() throws Exception {
        int dead = first.getLocalPort();
        first.close();
        settings.setGpsd("127.0.0.1", dead);
        settings.setMode(PositionMode.GPSD);
        follower.current();
        waitFor(() -> follower.statusText().contains("unreachable: "), "an unreachable message");
        assertTrue(follower.statusText().startsWith("gpsd 127.0.0.1:" + dead + ": unreachable: "), follower.statusText());
    }

    @Test
    void changingHostOrPortReconnectsAndDropsTheOldFix() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        settings.setMode(PositionMode.GPSD);
        follower.current();
        try (Socket a = first.accept()) {
            send(a, TPV);
            waitFor(() -> follower.current().isPresent(), "the first fix");
            settings.setGpsd("127.0.0.1", second.getLocalPort());
            follower.sync();
            assertEquals(Optional.empty(), follower.current(), "the old server's fix must not carry over");
            waitFor(() -> peerClosed(a), "the old connection closing");
            try (Socket b = second.accept()) {
                send(b, TPV2);
                waitFor(() -> follower.current().isPresent(), "the fix from the new server");
                assertEquals(new Fix(28.5, -81.3), follower.current().orElseThrow());
            }
        }
    }

    @Test
    void leavingGpsdModeStopsFollowing() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        settings.setMode(PositionMode.GPSD);
        follower.current();
        try (Socket a = first.accept()) {
            send(a, TPV);
            waitFor(() -> follower.current().isPresent(), "a fix");
            settings.setMode(PositionMode.CLIENT);
            follower.sync();
            waitFor(() -> peerClosed(a), "the connection closing");
            assertEquals("", follower.statusText());
            assertEquals(Optional.empty(), follower.current());
        }
    }

    @Test
    void closeStopsEverything() throws Exception {
        settings.setGpsd("127.0.0.1", first.getLocalPort());
        settings.setMode(PositionMode.GPSD);
        follower.current();
        try (Socket a = first.accept()) {
            long t0 = System.nanoTime();
            follower.close();
            assertTrue(Duration.ofNanos(System.nanoTime() - t0).toMillis() < 2000);
            waitFor(() -> peerClosed(a), "the connection closing");
        }
    }
}
