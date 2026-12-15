package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class GpsdClientTest {
    private static final String TPV = "{\"class\":\"TPV\",\"mode\":3,\"lat\":27.9506,\"lon\":-82.4572}";

    /** A clock the test moves by hand. */
    private static final class MovableClock extends Clock {
        private volatile Instant now = Instant.parse("2026-12-15T12:00:00Z");

        void advance(Duration d) {
            now = now.plus(d);
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    private ServerSocket fake;
    private GpsdClient client;
    private final MovableClock clock = new MovableClock();

    @BeforeEach
    void listen() throws IOException {
        fake = new ServerSocket(0, 5, InetAddress.getLoopbackAddress());
    }

    @AfterEach
    void close() throws IOException {
        if (client != null) {
            client.close();
        }
        fake.close();
    }

    private GpsdClient start() {
        client = new GpsdClient("127.0.0.1", fake.getLocalPort(), clock, Duration.ofSeconds(60));
        client.start();
        return client;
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

    private static void sendLine(Socket s, String line) throws IOException {
        OutputStream out = s.getOutputStream();
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    @Test
    void parseTpvAcceptsAThreeDimensionalFix() {
        assertEquals(Optional.of(new Fix(27.9506, -82.4572)), GpsdClient.parseTpv(TPV));
    }

    @Test
    void parseTpvRejectsEverythingThatIsNotAUsableFix() {
        assertEquals(Optional.empty(), GpsdClient.parseTpv("{\"class\":\"TPV\",\"mode\":1,\"lat\":1.0,\"lon\":2.0}"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv("{\"class\":\"VERSION\",\"release\":\"3.25\"}"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv("not json"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv("{\"class\":\"TPV\",\"mode\":3,\"lat\":95.0,\"lon\":2.0}"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv("{\"class\":\"TPV\",\"mode\":3,\"lat\":0.0,\"lon\":0.0}"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv("{\"class\":\"TPV\",\"mode\":3,\"lon\":2.0}"));
        assertEquals(Optional.empty(), GpsdClient.parseTpv(""));
    }

    @Test
    void asksGpsdToWatchAndFollowsTheFix() throws Exception {
        start();
        try (Socket s = fake.accept()) {
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            assertEquals("?WATCH={\"enable\":true,\"json\":true};", in.readLine());
            sendLine(s, "{\"class\":\"VERSION\",\"release\":\"3.25\"}");
            sendLine(s, TPV);
            waitFor(() -> client.current().isPresent(), "a fix");
            assertEquals(new Fix(27.9506, -82.4572), client.current().orElseThrow());
            assertEquals(GpsdClient.Status.FIX, client.status());
            assertNull(client.lastError());
        }
    }

    @Test
    void aFixOlderThanTheMaximumAgeIsNoFix() throws Exception {
        start();
        try (Socket s = fake.accept()) {
            sendLine(s, TPV);
            waitFor(() -> client.current().isPresent(), "a fix");
            clock.advance(Duration.ofSeconds(61));
            assertEquals(Optional.empty(), client.current());
            assertEquals(GpsdClient.Status.CONNECTED, client.status());
        }
    }

    @Test
    void reconnectsAfterGpsdHangsUp() throws Exception {
        start();
        try (Socket first = fake.accept()) {
            sendLine(first, TPV);
            waitFor(() -> client.current().isPresent(), "the first fix");
        }
        try (Socket second = fake.accept()) {
            sendLine(second, "{\"class\":\"TPV\",\"mode\":2,\"lat\":28.0,\"lon\":-81.0}");
            waitFor(() -> client.current().map(f -> f.lat() == 28.0).orElse(false), "the fix from the second connection");
        }
    }

    @Test
    void anOversizedLineIsIgnoredEvenIfItIsAValidReportAndTheNextGoodLineIsStillRead() throws Exception {
        start();
        try (Socket s = fake.accept()) {
            String padding = "x".repeat(200_000);
            sendLine(s, "{\"class\":\"TPV\",\"mode\":3,\"lat\":10.0,\"lon\":20.0,\"pad\":\"" + padding + "\"}");
            Thread.sleep(500);
            assertEquals(Optional.empty(), client.current(), "a 200 000 character line must not be used");
            sendLine(s, TPV);
            waitFor(() -> client.current().isPresent(), "the fix after the oversized line");
            assertEquals(new Fix(27.9506, -82.4572), client.current().orElseThrow());
        }
    }

    @Test
    void anUnreachableGpsdIsReportedAndCloseReturnsPromptly() throws Exception {
        int dead;
        try (ServerSocket probe = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            dead = probe.getLocalPort();
        }
        client = new GpsdClient("127.0.0.1", dead, clock, Duration.ofSeconds(60));
        client.start();
        waitFor(() -> client.lastError() != null, "an error for the dead port");
        assertEquals(GpsdClient.Status.DISCONNECTED, client.status());
        assertNotNull(client.lastError());
        long t0 = System.nanoTime();
        client.close();
        assertTrue(Duration.ofNanos(System.nanoTime() - t0).toMillis() < 2000, "close() must not wait out the backoff");
    }

    @Test
    void closeReturnsPromptlyWhileConnectedAndSilent() throws Exception {
        AtomicReference<Socket> accepted = new AtomicReference<>();
        start();
        accepted.set(fake.accept());
        try {
            waitFor(() -> client.status() == GpsdClient.Status.CONNECTED, "the connection");
            long t0 = System.nanoTime();
            client.close();
            assertTrue(Duration.ofNanos(System.nanoTime() - t0).toMillis() < 2000, "close() must not wait for the read timeout");
            assertFalse(client.current().isPresent());
        } finally {
            accepted.get().close();
        }
    }
}
