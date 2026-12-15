package io.github.tranzmatt.takfeeds.core;

import java.io.PrintStream;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Command-line smoke tool for the core, without TAKX: polls the chosen feeds for a fixed place and prints the
 * CoT events to stdout. {@code ./build.sh run-dev -- --lat 27.9506 --lon -82.4572 --radius-km 60 --feeds adsb,eonet --seconds 20}
 */
public final class DevRun {
    static final String USER_AGENT = "tak-feeds-takx/0.1 (+https://github.com/tranzmatt/tak-server-exerciser)";

    record Args(double lat, double lon, double radiusKm, List<String> feeds, int seconds) {}

    private DevRun() {}

    static Args parse(String[] args) {
        Double lat = null;
        Double lon = null;
        double radius = 25.0;
        List<String> feeds = Feeds.names();
        int seconds = 20;
        for (int i = 0; i < args.length; i += 2) {
            if (i + 1 >= args.length) {
                throw new IllegalArgumentException("missing value for " + args[i]);
            }
            String v = args[i + 1];
            try {
                switch (args[i]) {
                    case "--lat" -> lat = Double.parseDouble(v);
                    case "--lon" -> lon = Double.parseDouble(v);
                    case "--radius-km" -> radius = Double.parseDouble(v);
                    case "--seconds" -> seconds = Integer.parseInt(v);
                    case "--feeds" -> {
                        feeds = List.of(v.split(","));
                        for (String f : feeds) {
                            if (!Feeds.names().contains(f)) {
                                throw new IllegalArgumentException("unknown feed " + f + " (have " + Feeds.names() + ")");
                            }
                        }
                    }
                    default -> throw new IllegalArgumentException("unknown option " + args[i]);
                }
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("bad number for " + args[i] + ": " + v);
            }
        }
        if (lat == null || lon == null) {
            throw new IllegalArgumentException("--lat and --lon are required");
        }
        return new Args(lat, lon, radius, feeds, seconds);
    }

    public static void main(String[] argv) throws Exception {
        Args a;
        try {
            a = parse(argv);
        } catch (IllegalArgumentException e) {
            System.err.println(e.getMessage());
            System.err.println("usage: DevRun --lat N --lon N [--radius-km N] [--feeds adsb,eonet] [--seconds N]");
            System.exit(2);
            return;
        }
        HttpSource http = new JdkHttpSource(Duration.ofSeconds(20), USER_AGENT);
        List<Feed> feeds = new ArrayList<>();
        for (String name : a.feeds()) {
            feeds.add(Feeds.create(name, http, FeedOptions.defaultsFor(name)));
        }
        List<Area> area = List.of(new Area("dev", a.lat(), a.lon(), a.radiusKm()));
        FeedController controller = new FeedController(feeds, () -> area, Map.of(), ControllerOptions.defaults(), Clock.systemUTC());
        PrintStream out = System.out;
        controller.addSink(new CotSink() {
            @Override
            public String name() {
                return "stdout";
            }

            @Override
            public boolean available() {
                return true;
            }

            @Override
            public void send(String xml) {
                out.println(xml);
            }
        });
        controller.start();
        Thread.sleep(a.seconds() * 1000L);
        controller.stop();
        controller.status().forEach((name, s) -> System.err.println(name + ": " + s));
    }
}
