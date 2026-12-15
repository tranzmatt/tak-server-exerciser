package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.io.ByteArrayOutputStream;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * WebSocket links over the JDK's own client; no dependency. Text and binary messages both come back as text (binary
 * is read as UTF-8). Every failure is an {@link IOException}.
 */
public final class JdkWebSocketConnector implements WebSocketConnector {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();
    private static final long SEND_LIMIT_SECONDS = 10;
    private static final Object ENDED = new Object();

    @Override
    public WebSocketLink open(String url, Duration connectTimeout) throws IOException {
        Link link = new Link();
        try {
            WebSocket ws = CLIENT.newWebSocketBuilder().connectTimeout(connectTimeout)
                    .buildAsync(URI.create(url), link.listener)
                    .get(connectTimeout.toMillis() + 1000, TimeUnit.MILLISECONDS);
            link.ws = ws;
            return link;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while connecting", e);
        } catch (ExecutionException e) {
            throw new IOException(message(e.getCause()), e.getCause());
        } catch (TimeoutException e) {
            throw new IOException("timed out connecting");
        } catch (IllegalArgumentException e) {
            throw new IOException("not a WebSocket address", e);
        }
    }

    private static String message(Throwable t) {
        String m = t == null ? null : t.getMessage();
        return m == null || m.isBlank() ? String.valueOf(t == null ? "connection failed" : t.getClass().getSimpleName()) : m;
    }

    private static final class Link implements WebSocketLink {
        private final LinkedBlockingQueue<Object> inbox = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder(); // only the JDK's listener thread touches this
        private final ByteArrayOutputStream partialBytes = new ByteArrayOutputStream(); // so does this
        private volatile WebSocket ws;
        private volatile boolean closed;
        private volatile Throwable failure;

        private final WebSocket.Listener listener = new WebSocket.Listener() {
            @Override
            public void onOpen(WebSocket socket) {
                socket.request(1);
            }

            @Override
            public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                partial.append(data);
                if (last) {
                    inbox.add(partial.toString());
                    partial.setLength(0);
                }
                socket.request(1);
                return null;
            }

            /** aisstream sends its JSON as binary messages; bytes are joined first so a split character survives. */
            @Override
            public CompletionStage<?> onBinary(WebSocket socket, ByteBuffer data, boolean last) {
                byte[] chunk = new byte[data.remaining()];
                data.get(chunk);
                partialBytes.writeBytes(chunk);
                if (last) {
                    inbox.add(new String(partialBytes.toByteArray(), StandardCharsets.UTF_8));
                    partialBytes.reset();
                }
                socket.request(1);
                return null;
            }

            @Override
            public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
                inbox.add(ENDED);
                return null;
            }

            @Override
            public void onError(WebSocket socket, Throwable error) {
                failure = error;
                inbox.add(ENDED);
            }
        };

        @Override
        public void send(String text) throws IOException {
            WebSocket socket = ws;
            if (closed || socket == null) {
                throw new IOException("the connection is closed");
            }
            try {
                socket.sendText(text, true).get(SEND_LIMIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while sending", e);
            } catch (ExecutionException e) {
                throw new IOException(message(e.getCause()), e.getCause());
            } catch (TimeoutException e) {
                throw new IOException("timed out sending");
            }
        }

        @Override
        public String receive(Duration timeout) throws IOException, TimeoutException {
            Object next;
            try {
                next = inbox.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted while waiting", e);
            }
            if (next == null) {
                if (closed) {
                    throw new IOException("the connection is closed");
                }
                throw new TimeoutException();
            }
            if (next == ENDED) {
                inbox.add(ENDED); // stays ended for every later call
                Throwable t = failure;
                throw new IOException(closed ? "the connection is closed"
                        : t != null ? message(t) : "the server closed the connection", t);
            }
            return (String) next;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            closed = true;
            WebSocket socket = ws;
            if (socket != null) {
                try {
                    socket.sendClose(WebSocket.NORMAL_CLOSURE, "");
                } catch (RuntimeException e) {
                    // already ending
                }
                socket.abort();
            }
            inbox.add(ENDED);
        }
    }
}
