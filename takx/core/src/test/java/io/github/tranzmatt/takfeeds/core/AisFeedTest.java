package io.github.tranzmatt.takfeeds.core;

import static io.github.tranzmatt.takfeeds.core.GoldenSupport.NOW;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class AisFeedTest {
    private static final String KEY = "golden-" + "aisstream-key"; // the placeholder the golden generator uses
    private static final FeedOptions OPTIONS = new FeedOptions(Duration.ofSeconds(60), 900, 500);
    private static final Area HERE = AdsbFeedTest.AREA;

    // ---- fakes -----------------------------------------------------------------------------------------------

    /** A link that answers from a script: strings are messages, IOExceptions are thrown, nothing means a timeout. */
    static final class FakeLink implements WebSocketLink {
        final BlockingQueue<Object> script = new ArrayBlockingQueue<>(100);
        final List<String> sent = new ArrayList<>();
        volatile boolean closed;
        int receives;
        IntConsumer onReceive = n -> { };

        @Override
        public void send(String text) {
            sent.add(text);
        }

        @Override
        public String receive(Duration timeout) throws IOException, TimeoutException {
            onReceive.accept(++receives);
            Object next;
            try {
                next = script.poll(Math.min(timeout.toMillis(), 20), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
            if (next == null) {
                throw new TimeoutException();
            }
            if (next instanceof IOException e) {
                throw e;
            }
            return (String) next;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    static final class FakeConnector implements WebSocketConnector {
        final List<FakeLink> links = new ArrayList<>();
        final List<String> urls = new ArrayList<>();
        final List<Duration> timeouts = new ArrayList<>();
        IOException failure;
        int next;

        FakeLink add() {
            FakeLink l = new FakeLink();
            links.add(l);
            return l;
        }

        @Override
        public WebSocketLink open(String url, Duration connectTimeout) throws IOException {
            urls.add(url);
            timeouts.add(connectTimeout);
            if (failure != null) {
                throw failure;
            }
            return links.get(next++);
        }
    }

    static final class TestCtx implements StreamContext {
        volatile List<Area> areas = List.of(HERE);
        final AtomicBoolean stop = new AtomicBoolean();
        final List<CotEvent> emitted = new ArrayList<>();
        int connected;

        @Override
        public List<Area> areas() {
            return areas;
        }

        @Override
        public boolean stopped() {
            return stop.get();
        }

        @Override
        public void emit(List<CotEvent> events) {
            emitted.addAll(events);
        }

        @Override
        public void connected() {
            connected++;
        }
    }

    private static AisFeed feed(FakeConnector c) {
        return new AisFeed(c, OPTIONS, name -> Optional.of(KEY));
    }

    private static String position(long mmsi, double lat, double lon) {
        return "{\"MessageType\":\"PositionReport\",\"MetaData\":{\"MMSI\":" + mmsi + ",\"latitude\":" + lat
                + ",\"longitude\":" + lon + ",\"ShipName\":\"NAMED\"},\"Message\":{\"PositionReport\":{\"UserID\":" + mmsi
                + ",\"Sog\":4.0,\"Cog\":90.0}}}";
    }

    // ---- golden ----------------------------------------------------------------------------------------------

    @SuppressWarnings("unchecked")
    @Test
    void eventsMatchThePythonGolden() {
        AisFeed f = feed(new FakeConnector());
        List<String> got = new ArrayList<>();
        for (Object item : (List<Object>) Json.parse(GoldenSupport.fixture("ais.json"))) {
            Map<String, Object> m = (Map<String, Object>) item;
            f.handle(m.get("message"), ((Number) m.get("now")).doubleValue())
                    .ifPresent(e -> got.add(GoldenSupport.oneLine(e.toXml(NOW))));
        }
        assertEquals(GoldenSupport.goldenLines("ais.xml"), got);
        assertEquals(9, got.size());
    }

    @Test
    void theSubscribeMessageMatchesThePythonGolden() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        link.onReceive = n -> ctx.stop.set(true);
        feed(c).session(ctx);
        assertEquals(1, link.sent.size());
        @SuppressWarnings("unchecked")
        Map<String, Object> sent = (Map<String, Object>) Json.parse(link.sent.get(0));
        assertEquals(KEY, sent.put("APIKey", "KEY-GOES-HERE")); // the golden file holds a token, not a key
        assertSameJson(Json.parse(GoldenSupport.goldenLines("ais.subscribe.txt").get(0)), sent);
    }

    /** Equal structure; numbers may differ in the last digits. */
    private static void assertSameJson(Object expected, Object actual) {
        if (expected instanceof Number e && actual instanceof Number a) {
            assertEquals(e.doubleValue(), a.doubleValue(), 1e-9);
        } else if (expected instanceof Map<?, ?> e && actual instanceof Map<?, ?> a) {
            assertEquals(e.keySet(), a.keySet());
            e.forEach((k, v) -> assertSameJson(v, a.get(k)));
        } else if (expected instanceof List<?> e && actual instanceof List<?> a) {
            assertEquals(e.size(), a.size());
            for (int i = 0; i < e.size(); i++) {
                assertSameJson(e.get(i), a.get(i));
            }
        } else {
            assertEquals(expected, actual);
        }
    }

    // ---- key -------------------------------------------------------------------------------------------------

    @Test
    void blockerNamesTheMissingKeyAndClearsOnceItIsFound() {
        AtomicReference<Optional<String>> key = new AtomicReference<>(Optional.empty());
        AisFeed f = new AisFeed(new FakeConnector(), OPTIONS, name -> name.equals("AISSTREAM_API_KEY") ? key.get() : Optional.empty());
        assertEquals(Optional.of("needs an AISstream key"), f.blocker());
        key.set(Optional.of(KEY));
        assertEquals(Optional.empty(), f.blocker());
    }

    @Test
    void theKeyIsOnlyEverInTheSubscribeMessageAndTheConnectTimeoutIs30Seconds() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        link.onReceive = n -> ctx.stop.set(true);
        feed(c).session(ctx);
        assertEquals(List.of("wss://stream.aisstream.io/v0/stream"), c.urls);
        assertEquals(List.of(Duration.ofSeconds(30)), c.timeouts);
        assertTrue(link.sent.get(0).contains(KEY));
        assertTrue(link.closed);
        assertEquals(1, ctx.connected);
    }

    @Test
    void anAisErrorMessageBecomesAnExceptionAndTheLinkIsClosed() {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        link.script.add("{\"error\":\"Api Key Is Not Valid\"}");
        IOException e = assertThrows(IOException.class, () -> feed(c).session(new TestCtx()));
        assertTrue(e.getMessage().contains("aisstream error"), e.getMessage());
        assertTrue(link.closed);
    }

    @Test
    void theKeyNeverReachesTheStatusEvenIfTheServerEchoesIt() {
        Settings settings = new Settings();
        settings.setKeysFile(java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "tak-feeds-no-such-keys-file").toString());
        String echoed = "ais-test-" + "key-123456";
        KeyResolver resolver = new KeyResolver(settings, name -> name.equals(AisFeed.KEY_NAME) ? echoed : null);
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        link.script.add("{\"error\":\"bad key " + echoed + "\"}");
        for (int i = 0; i < 50; i++) { // the controller keeps reconnecting
            c.add().script.add("{\"error\":\"bad key " + echoed + "\"}");
        }
        AisFeed f = new AisFeed(c, OPTIONS, resolver);
        FeedController ctl = new FeedController(List.of(f), () -> List.of(HERE), Map.of(), new ControllerOptions(10_000, 5000,
                Duration.ofMillis(20), Duration.ofMillis(40)), Clock.fixed(NOW, ZoneOffset.UTC));
        try {
            ctl.start();
            ControllerFixtures.await(() -> ctl.status().get("ais").lastError() != null, 3000, "the error");
            String e = ctl.status().get("ais").lastError();
            assertFalse(e.contains(echoed), e);
            assertTrue(e.contains("***"), e);
        } finally {
            ctl.stop();
        }
    }

    // ---- subscription follows the user -------------------------------------------------------------------------

    @Test
    void reSubscribesWhenAnAreaMovedMoreThanAQuarterOfTheRadius() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        link.onReceive = n -> {
            if (n == 1) {
                ctx.areas = List.of(new Area("t", HERE.lat() + 0.2, HERE.lon(), 60)); // about 22 km north
            } else {
                ctx.stop.set(true);
            }
        };
        feed(c).session(ctx);
        assertEquals(2, link.sent.size(), "subscribed again around the new place");
        assertNotEquals(link.sent.get(0), link.sent.get(1));
    }

    private static void assertNotEquals(Object a, Object b) {
        assertFalse(a.equals(b));
    }

    @Test
    void doesNotReSubscribeForSmallMoves() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        link.onReceive = n -> {
            if (n == 1) {
                ctx.areas = List.of(new Area("t", HERE.lat() + 0.05, HERE.lon(), 60)); // about 5.5 km
            } else if (n == 3) {
                ctx.stop.set(true);
            }
        };
        feed(c).session(ctx);
        assertEquals(1, link.sent.size());
    }

    @Test
    void reSubscribesInBusyWaterWhereMessagesNeverPause() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        AtomicLong nanos = new AtomicLong();
        for (int i = 0; i < 10; i++) {
            link.script.add(position(100 + i, 27.9, -82.4));
        }
        link.onReceive = n -> {
            nanos.addAndGet(1_000_000_000L); // a message every second, never a quiet spell
            if (n == 1) {
                ctx.areas = List.of(new Area("t", HERE.lat() + 0.2, HERE.lon(), 60));
            } else if (n == 10) {
                ctx.stop.set(true);
            }
        };
        AisFeed f = new AisFeed(c, OPTIONS, name -> Optional.of(KEY), nanos::get);
        AtomicLong moves = new AtomicLong();
        f.onMove(moves::incrementAndGet);
        f.session(ctx);
        assertEquals(1, moves.get(), "each move is reported");
        assertEquals(2, link.sent.size(), "subscribed again around the new place, once");
    }

    @Test
    void noPositionMeansNoConnection() throws Exception {
        FakeConnector c = new FakeConnector();
        TestCtx ctx = new TestCtx();
        ctx.areas = List.of();
        feed(c).session(ctx);
        assertTrue(c.urls.isEmpty());
    }

    // ---- messages --------------------------------------------------------------------------------------------

    @Test
    void shipTypeNamesMatchPython() {
        assertEquals("unknown", AisFeed.shipTypeName(null));
        Map<Integer, String> expected = Map.ofEntries(Map.entry(30, "fishing"), Map.entry(31, "towing"),
                Map.entry(32, "towing (large)"), Map.entry(33, "dredging"), Map.entry(34, "diving ops"),
                Map.entry(35, "military"), Map.entry(36, "sailing"), Map.entry(37, "pleasure craft"),
                Map.entry(50, "pilot vessel"), Map.entry(51, "search and rescue"), Map.entry(52, "tug"),
                Map.entry(53, "port tender"), Map.entry(55, "law enforcement"), Map.entry(60, "passenger"),
                Map.entry(69, "passenger"), Map.entry(70, "cargo"), Map.entry(79, "cargo"), Map.entry(80, "tanker"),
                Map.entry(89, "tanker"), Map.entry(90, "other"), Map.entry(99, "other"), Map.entry(0, "other"),
                Map.entry(20, "other"), Map.entry(38, "other"), Map.entry(54, "other"), Map.entry(59, "other"),
                Map.entry(100, "other"));
        expected.forEach((t, name) -> assertEquals(name, AisFeed.shipTypeName(t), "type " + t));
    }

    @Test
    void staticDataSurvivesAReconnect() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink first = c.add();
        first.script.add("{\"MessageType\":\"ShipStaticData\",\"MetaData\":{\"MMSI\":5},\"Message\":{\"ShipStaticData\":"
                + "{\"UserID\":5,\"Name\":\"KEPT NAME\",\"Type\":70}}}");
        TestCtx ctx1 = new TestCtx();
        first.onReceive = n -> {
            if (n == 2) {
                ctx1.stop.set(true);
            }
        };
        AisFeed f = feed(c);
        f.session(ctx1);
        FakeLink second = c.add();
        second.script.add("{\"MessageType\":\"PositionReport\",\"MetaData\":{\"MMSI\":5,\"latitude\":27.9,\"longitude\":-82.4},"
                + "\"Message\":{\"PositionReport\":{\"UserID\":5}}}");
        TestCtx ctx2 = new TestCtx();
        second.onReceive = n -> {
            if (n == 2) {
                ctx2.stop.set(true);
            }
        };
        f.session(ctx2);
        assertEquals(1, ctx2.emitted.size());
        String xml = ctx2.emitted.get(0).toXml(NOW);
        assertTrue(xml.contains("callsign=\"KEPT NAME\""), xml);
        assertTrue(xml.contains("type=\"a-n-S-X-M\""), xml);
    }

    @Test
    void aSessionEndsWhenTheContextStops() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        ctx.stop.set(true);
        feed(c).session(ctx);
        assertTrue(link.closed);
    }

    @Test
    void unreadableMessagesAreSkippedAndGoodOnesStillCome() throws Exception {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        TestCtx ctx = new TestCtx();
        for (String junk : List.of("not json at all", "[]", "{}", "{\"MessageType\":\"PositionReport\"}", "null", "42",
                "{\"MessageType\":\"PositionReport\",\"MetaData\":{\"MMSI\":7,\"latitude\":\"north\",\"longitude\":1},\"Message\":{}}",
                position(8, 27.9, -82.4))) {
            link.script.add(junk);
        }
        link.onReceive = n -> {
            if (n == 10) {
                ctx.stop.set(true);
            }
        };
        feed(c).session(ctx);
        assertEquals(1, ctx.emitted.size());
        assertEquals("exerciser-ais-8", ctx.emitted.get(0).uid());
    }

    @Test
    void aLinkFailureEndsTheSessionWithAnErrorAndClosesTheLink() {
        FakeConnector c = new FakeConnector();
        FakeLink link = c.add();
        link.script.add(new IOException("connection reset"));
        IOException e = assertThrows(IOException.class, () -> feed(c).session(new TestCtx()));
        assertEquals("connection reset", e.getMessage());
        assertTrue(link.closed);
    }

    @Test
    void aConnectFailureIsReportedAsIs() {
        FakeConnector c = new FakeConnector();
        c.failure = new IOException("no route");
        assertEquals("no route", assertThrows(IOException.class, () -> feed(c).session(new TestCtx())).getMessage());
    }

    @Test
    void everyShipIsSentAsTheTypeThatDrawsAsAShip() {
        AisFeed f = feed(new FakeConnector());
        f.handle(Json.parse("{\"MessageType\":\"ShipStaticData\",\"MetaData\":{\"MMSI\":11},\"Message\":{\"ShipStaticData\":{\"UserID\":11,\"Type\":70}}}"), 0);
        for (String mmsi : List.of("11", "12")) { // a cargo ship, then one with no static data at all
            String xml = f.handle(Json.parse(position(Long.parseLong(mmsi), 27.9, -82.4)), 100).orElseThrow().toXml(NOW);
            assertTrue(xml.contains("type=\"a-n-S-X-M\""), xml);
        }
    }

    @Test
    void theFeedNeverAsksForAFetch() {
        assertEquals(List.of(), feed(new FakeConnector()).fetch(List.of(HERE)));
        assertEquals("ais", feed(new FakeConnector()).name());
        assertNull(null);
    }

    private static String staticData(long mmsi, String name) {
        return "{\"MessageType\":\"ShipStaticData\",\"MetaData\":{\"MMSI\":" + mmsi
                + "},\"Message\":{\"ShipStaticData\":{\"UserID\":" + mmsi + ",\"CallSign\":\"" + name + "\"}}}";
    }

    @Test
    void shipsNotHeardForAnHourAreForgotten() {
        AisFeed f = feed(null);
        f.handle(Json.parse(staticData(11, "OLD TIMER")), 0);
        f.handle(Json.parse(position(11, 27.9, -82.4)), 0);
        f.handle(Json.parse(position(22, 27.9, -82.4)), 3700);
        assertEquals(1, f.trackedShips());
        String again = f.handle(Json.parse(position(11, 27.9, -82.4)), 3701).orElseThrow().toXml(NOW);
        assertEquals(false, again.contains("call OLD TIMER"));
    }

    @Test
    void aShipStillBeingHeardKeepsItsStaticData() {
        AisFeed f = feed(null);
        f.handle(Json.parse(staticData(11, "STILL HERE")), 0);
        for (int t = 0; t <= 7200; t += 600) {
            f.handle(Json.parse(position(11, 27.9, -82.4)), t);
            f.handle(Json.parse(position(11, 27.9, -82.4)), t + 1); // too soon to send, still heard
        }
        String last = f.handle(Json.parse(position(11, 27.9, -82.4)), 7800).orElseThrow().toXml(NOW);
        assertEquals(true, last.contains("call STILL HERE"), last);
    }
}
