package io.github.tranzmatt.takfeeds.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/** {@link HttpSource} backed by the JDK's built-in HTTP client, so the plugin needs no extra libraries. */
public final class JdkHttpSource implements HttpSource {
    private final HttpClient client;
    private final Duration timeout;
    private final String userAgent;

    public JdkHttpSource(Duration timeout, String userAgent) {
        this.timeout = timeout;
        this.userAgent = userAgent;
        this.client = HttpClient.newBuilder()
                .connectTimeout(timeout)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    @Override
    public String get(String url, Map<String, String> params) throws IOException {
        StringBuilder full = new StringBuilder(url);
        if (params != null && !params.isEmpty()) {
            char sep = url.contains("?") ? '&' : '?';
            for (Map.Entry<String, String> e : params.entrySet()) {
                full.append(sep)
                        .append(URLEncoder.encode(e.getKey(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(e.getValue(), StandardCharsets.UTF_8));
                sep = '&';
            }
        }
        HttpRequest request = HttpRequest.newBuilder(URI.create(full.toString()))
                .timeout(timeout)
                .header("User-Agent", userAgent)
                .header("Accept", "application/json, text/csv, text/plain")
                .header("Accept-Encoding", "gzip") // the alert list is 15 times smaller
                .GET()
                .build();
        HttpResponse<byte[]> response;
        try {
            response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new IOException(Secrets.redact("GET " + url + " failed: " + e));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(Secrets.redact("interrupted while fetching " + url));
        }
        if (response.statusCode() == 429) {
            throw new RateLimitedException(Secrets.redact("GET " + url + " returned HTTP 429"),
                    retryAfterSeconds(response.headers().firstValue("Retry-After").orElse(null)));
        }
        if (response.statusCode() / 100 != 2) {
            // Only the URL without its query is named, so a key passed as a parameter never reaches a log.
            throw new IOException(Secrets.redact("GET " + url + " returned HTTP " + response.statusCode()));
        }
        byte[] body = response.body();
        if (response.headers().firstValue("Content-Encoding").orElse("").equalsIgnoreCase("gzip")) {
            try (var in = new GZIPInputStream(new ByteArrayInputStream(body))) {
                body = in.readAllBytes();
            } catch (IOException e) {
                throw new IOException(Secrets.redact("GET " + url + " returned a damaged response: " + e.getMessage()));
            }
        }
        return new String(body, StandardCharsets.UTF_8);
    }

    /** A Retry-After given as a number of seconds; a date, or anything else, counts as not given. */
    private static Duration retryAfterSeconds(String header) {
        if (header == null || !header.trim().matches("[0-9]{1,9}")) {
            return null;
        }
        return Duration.ofSeconds(Long.parseLong(header.trim()));
    }
}
