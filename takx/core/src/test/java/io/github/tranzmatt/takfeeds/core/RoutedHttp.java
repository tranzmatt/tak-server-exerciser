package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** An {@link HttpSource} that answers by URL and records requests in the Python golden format. */
final class RoutedHttp implements HttpSource {
    interface Route {
        String body(String url, Map<String, String> params) throws IOException;
    }

    final List<String> requests = new ArrayList<>();
    private final Route route;

    RoutedHttp(Route route) {
        this.route = route;
    }

    long count(String urlPart) {
        return requests.stream().filter(r -> r.contains(urlPart)).count();
    }

    @Override
    public String get(String url, Map<String, String> params) throws IOException {
        StringBuilder sb = new StringBuilder(url);
        int i = 0;
        for (Map.Entry<String, String> e : new TreeMap<>(params).entrySet()) {
            sb.append(i++ == 0 ? '?' : '&').append(e.getKey()).append('=').append(e.getValue());
        }
        requests.add(sb.toString());
        return route.body(url, params);
    }
}
