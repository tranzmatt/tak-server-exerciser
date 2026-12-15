package io.github.tranzmatt.takfeeds.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** An {@link HttpSource} that returns one canned body and records requests in the Python golden format. */
final class FakeHttp implements HttpSource {
    final List<String> requests = new ArrayList<>();
    private final String body;

    FakeHttp(String body) {
        this.body = body;
    }

    @Override
    public String get(String url, Map<String, String> params) {
        StringBuilder sb = new StringBuilder(url);
        int i = 0;
        for (Map.Entry<String, String> e : new TreeMap<>(params == null ? Map.<String, String>of() : params).entrySet()) {
            sb.append(i++ == 0 ? '?' : '&').append(e.getKey()).append('=').append(e.getValue());
        }
        requests.add(sb.toString());
        return body;
    }
}
