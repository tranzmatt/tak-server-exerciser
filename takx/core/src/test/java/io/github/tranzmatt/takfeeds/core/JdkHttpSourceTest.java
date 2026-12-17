package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JdkHttpSourceTest {
    private HttpServer server;
    private final AtomicReference<String> rawQuery = new AtomicReference<>();
    private final AtomicReference<String> userAgent = new AtomicReference<>();
    private String base;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/ok", ex -> {
            rawQuery.set(ex.getRequestURI().getRawQuery());
            userAgent.set(ex.getRequestHeaders().getFirst("User-Agent"));
            byte[] body = "{\"hello\":\"wörld\"}".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.createContext("/zipped", ex -> {
            var bytes = new java.io.ByteArrayOutputStream();
            boolean asked = String.valueOf(ex.getRequestHeaders().getFirst("Accept-Encoding")).contains("gzip");
            if (asked) {
                try (var zip = new java.util.zip.GZIPOutputStream(bytes)) {
                    zip.write("wörld".getBytes(StandardCharsets.UTF_8));
                }
                ex.getResponseHeaders().add("Content-Encoding", "gzip");
            } else {
                bytes.write("not asked".getBytes(StandardCharsets.UTF_8));
            }
            ex.sendResponseHeaders(200, bytes.size());
            ex.getResponseBody().write(bytes.toByteArray());
            ex.close();
        });
        server.createContext("/missing", ex -> {
            ex.sendResponseHeaders(404, -1);
            ex.close();
        });
        server.createContext("/busy", ex -> {
            ex.getResponseHeaders().add("Retry-After", "7");
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/busy-plain", ex -> {
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/busy-date", ex -> {
            ex.getResponseHeaders().add("Retry-After", "Wed, 21 Oct 2026 07:28:00 GMT");
            ex.sendResponseHeaders(429, -1);
            ex.close();
        });
        server.createContext("/slow", ex -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            ex.sendResponseHeaders(200, -1);
            ex.close();
        });
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Test
    void asksForCompressionAndUnpacksIt() throws IOException {
        assertEquals("wörld", new JdkHttpSource(Duration.ofSeconds(5), "t").get(base + "/zipped", Map.of()));
    }

    @Test
    void aRegisteredSecretInThePathNeverAppearsInAnErrorMessage() {
        Secrets.register("path-secret-123456");
        JdkHttpSource source = new JdkHttpSource(Duration.ofSeconds(5), "test-agent");
        IOException e = assertThrows(IOException.class, () -> source.get(base + "/missing/path-secret-123456", Map.of()));
        assertTrue(e.getMessage().contains("404") && e.getMessage().contains("***"), e.getMessage());
        assertTrue(!e.getMessage().contains("path-secret-123456"), e.getMessage());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void returnsBodyAsUtf8AndSendsUserAgent() throws IOException {
        JdkHttpSource http = new JdkHttpSource(Duration.ofSeconds(5), "tak-feeds-test/1");
        assertEquals("{\"hello\":\"wörld\"}", http.get(base + "/ok", null));
        assertEquals("tak-feeds-test/1", userAgent.get());
    }

    @Test
    void encodesParamsInOrder() throws IOException {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("status", "open");
        params.put("bbox", "-83.067,28.490");
        params.put("q", "a b&c");
        new JdkHttpSource(Duration.ofSeconds(5), "ua").get(base + "/ok", params);
        assertEquals("status=open&bbox=-83.067%2C28.490&q=a+b%26c", rawQuery.get());
    }

    @Test
    void nonSuccessStatusIsAnIoExceptionNamingTheStatus() {
        IOException e = assertThrows(IOException.class,
                () -> new JdkHttpSource(Duration.ofSeconds(5), "ua").get(base + "/missing", null));
        assertTrue(e.getMessage().contains("404"), e.getMessage());
    }

    @Test
    void status429IsARateLimitCarryingTheServersRetryAfter() {
        RateLimitedException e = assertThrows(RateLimitedException.class,
                () -> new JdkHttpSource(Duration.ofSeconds(5), "ua").get(base + "/busy", null));
        assertTrue(e.getMessage().contains("429"), e.getMessage());
        assertEquals(Optional.of(Duration.ofSeconds(7)), e.retryAfter());
    }

    @Test
    void status429WithoutAUsableRetryAfterHasNoDelay() {
        for (String path : new String[] {"/busy-plain", "/busy-date"}) {
            RateLimitedException e = assertThrows(RateLimitedException.class,
                    () -> new JdkHttpSource(Duration.ofSeconds(5), "ua").get(base + path, null));
            assertEquals(Optional.empty(), e.retryAfter(), path);
        }
    }

    @Test
    void timesOutInsteadOfHanging() {
        assertThrows(IOException.class, () -> new JdkHttpSource(Duration.ofMillis(300), "ua").get(base + "/slow", null));
    }
}
