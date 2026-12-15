package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** Runs the real JDK WebSocket against a tiny RFC 6455 server on the loopback interface. */
@Timeout(30)
class JdkWebSocketConnectorTest {
    private static final String GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    /** What the server does once the handshake is done. */
    interface Script {
        void run(Peer peer) throws Exception;
    }

    static final class Peer {
        final Socket socket;
        final DataInputStream in;
        final OutputStream out;

        Peer(Socket socket) throws IOException {
            this.socket = socket;
            this.in = new DataInputStream(socket.getInputStream());
            this.out = socket.getOutputStream();
        }

        /** Sends one unmasked frame. */
        void frame(int firstByte, byte[] payload) throws IOException {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(firstByte);
            if (payload.length < 126) {
                b.write(payload.length);
            } else {
                b.write(126);
                b.write(payload.length >> 8);
                b.write(payload.length & 0xff);
            }
            b.write(payload);
            out.write(b.toByteArray());
            out.flush();
        }

        void text(String s) throws IOException {
            frame(0x81, s.getBytes(StandardCharsets.UTF_8));
        }

        /** Reads one client frame (always masked) and returns its payload as text. */
        String readText() throws IOException {
            int b0 = in.readUnsignedByte();
            int b1 = in.readUnsignedByte();
            int len = b1 & 0x7f;
            if (len == 126) {
                len = in.readUnsignedShort();
            }
            byte[] mask = new byte[4];
            in.readFully(mask);
            byte[] data = new byte[len];
            in.readFully(data);
            for (int i = 0; i < len; i++) {
                data[i] ^= mask[i % 4];
            }
            return (b0 & 0x0f) == 1 ? new String(data, StandardCharsets.UTF_8) : "";
        }
    }

    private ServerSocket server;
    private Thread acceptor;

    @AfterEach
    void shutDown() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    private String serve(boolean handshake, Script script) throws IOException {
        server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
        acceptor = new Thread(() -> {
            try (Socket s = server.accept()) {
                Peer peer = new Peer(s);
                if (handshake) {
                    handshake(s.getInputStream(), s.getOutputStream());
                } else {
                    Thread.sleep(10_000); // accepted, but never answers
                    return;
                }
                script.run(peer);
            } catch (Exception e) {
                // the test decides what it saw
            }
        }, "test-ws-server");
        acceptor.setDaemon(true);
        acceptor.start();
        return "ws://127.0.0.1:" + server.getLocalPort() + "/v0/stream";
    }

    private static void handshake(InputStream in, OutputStream out) throws Exception {
        StringBuilder head = new StringBuilder();
        int c;
        while (!head.toString().endsWith("\r\n\r\n") && (c = in.read()) >= 0) {
            head.append((char) c);
        }
        String key = null;
        for (String line : head.toString().split("\r\n")) {
            if (line.toLowerCase().startsWith("sec-websocket-key:")) {
                key = line.substring(line.indexOf(':') + 1).trim();
            }
        }
        String accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + GUID).getBytes(StandardCharsets.US_ASCII)));
        out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                + "Sec-WebSocket-Accept: " + accept + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private static final Duration CONNECT = Duration.ofSeconds(5);

    @Test
    void connectsSendsAndReceivesText() throws Exception {
        String url = serve(true, p -> p.text("echo:" + p.readText()));
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            link.send("hello");
            assertEquals("echo:hello", link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void joinsAMessageSentInFragments() throws Exception {
        String url = serve(true, p -> {
            p.frame(0x01, "hel".getBytes(StandardCharsets.UTF_8)); // text, not final
            p.frame(0x00, "lo ".getBytes(StandardCharsets.UTF_8)); // continuation
            p.frame(0x80, "world".getBytes(StandardCharsets.UTF_8)); // final continuation
            p.text("second");
            Thread.sleep(2000);
        });
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertEquals("hello world", link.receive(Duration.ofSeconds(5)));
            assertEquals("second", link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void aBinaryMessageIsReadAsUtf8Text() throws Exception {
        String url = serve(true, p -> {
            p.frame(0x82, "{\"MessageType\":\"PositionReport\"}".getBytes(StandardCharsets.UTF_8)); // binary, final
            p.text("then text");
            Thread.sleep(2000);
        });
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertEquals("{\"MessageType\":\"PositionReport\"}", link.receive(Duration.ofSeconds(5)));
            assertEquals("then text", link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void aBinaryMessageInFragmentsIsJoinedEvenWhenACharacterIsSplit() throws Exception {
        byte[] all = "caf\u00e9 \u2693 ship".getBytes(StandardCharsets.UTF_8); // e-acute is 2 bytes, the anchor 3
        int cut = 4; // inside the two-byte e-acute
        String url = serve(true, p -> {
            p.frame(0x02, java.util.Arrays.copyOfRange(all, 0, cut)); // binary, not final
            p.frame(0x00, java.util.Arrays.copyOfRange(all, cut, 8)); // continuation, splits the anchor too
            p.frame(0x80, java.util.Arrays.copyOfRange(all, 8, all.length));
            Thread.sleep(2000);
        });
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertEquals("caf\u00e9 \u2693 ship", link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void aLongMessageArrivesWhole() throws Exception {
        String big = "x".repeat(70_000);
        String url = serve(true, p -> {
            p.frame(0x81, new byte[0]); // an empty message first
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            b.write(0x81);
            b.write(127);
            long n = big.length();
            for (int i = 7; i >= 0; i--) {
                b.write((int) (n >> (8 * i)) & 0xff);
            }
            b.write(big.getBytes(StandardCharsets.UTF_8));
            p.out.write(b.toByteArray());
            p.out.flush();
            Thread.sleep(2000);
        });
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertEquals("", link.receive(Duration.ofSeconds(5)));
            assertEquals(big, link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void receiveTimesOutWhenNothingArrives() throws Exception {
        String url = serve(true, p -> Thread.sleep(5000));
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            long t0 = System.nanoTime();
            assertThrows(TimeoutException.class, () -> link.receive(Duration.ofMillis(300)));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(ms >= 250 && ms < 2000, "took " + ms + " ms");
        }
    }

    @Test
    void aServerCloseEndsReceiveWithAnIOException() throws Exception {
        String url = serve(true, p -> {
            p.frame(0x88, new byte[] {0x03, (byte) 0xe8}); // close, 1000
            Thread.sleep(500);
        });
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertThrows(IOException.class, () -> link.receive(Duration.ofSeconds(5)));
            assertThrows(IOException.class, () -> link.receive(Duration.ofSeconds(1)), "and it stays ended");
        }
    }

    @Test
    void aDroppedConnectionEndsReceiveWithAnIOException() throws Exception {
        String url = serve(true, p -> p.socket.close());
        try (WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT)) {
            assertThrows(IOException.class, () -> link.receive(Duration.ofSeconds(5)));
        }
    }

    @Test
    void connectFailureIsAnIOException() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            port = s.getLocalPort();
        }
        assertThrows(IOException.class, () -> new JdkWebSocketConnector().open("ws://127.0.0.1:" + port + "/", CONNECT));
        assertThrows(IOException.class, () -> new JdkWebSocketConnector().open("not a url", CONNECT));
    }

    @Test
    void aConnectTimeoutIsHonoured() throws Exception {
        String url = serve(false, p -> { });
        long t0 = System.nanoTime();
        assertThrows(IOException.class, () -> new JdkWebSocketConnector().open(url, Duration.ofMillis(500)));
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue(ms < 3000, "took " + ms + " ms");
    }

    @Test
    void closeIsIdempotentAndEndsAWaitingReceive() throws Exception {
        String url = serve(true, p -> Thread.sleep(5000));
        WebSocketLink link = new JdkWebSocketConnector().open(url, CONNECT);
        Thread waiter = new Thread(() -> {
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                return;
            }
            link.close();
        });
        waiter.start();
        long t0 = System.nanoTime();
        assertThrows(IOException.class, () -> link.receive(Duration.ofSeconds(10)));
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000, "the wait ended when the link was closed");
        link.close();
        assertThrows(IOException.class, () -> link.send("late"));
    }
}
