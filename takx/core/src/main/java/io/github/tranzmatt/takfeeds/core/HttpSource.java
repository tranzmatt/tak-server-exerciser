package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.util.Map;

/** Fetches a URL and returns the response body as text. Feeds depend on this, so tests can substitute it. */
public interface HttpSource {
    /**
     * GET {@code url} with optional query {@code params} (iteration order is kept).
     *
     * @throws IOException on network failure, timeout, or a non-2xx status (the message names the status)
     */
    String get(String url, Map<String, String> params) throws IOException;
}
