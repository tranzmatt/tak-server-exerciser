package io.github.tranzmatt.takfeeds.core;

import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.await;
import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.ev;
import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.evs;
import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.threadsNamed;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.tranzmatt.takfeeds.core.ControllerFixtures.FakeFeed;
import io.github.tranzmatt.takfeeds.core.ControllerFixtures.FakeStreamFeed;
import io.github.tranzmatt.takfeeds.core.ControllerFixtures.RecordingSink;
import io.github.tranzmatt.takfeeds.core.FeedStatus.State;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class FeedControllerTest {
    private static final Area A1 = new Area("a1", 27.9, -82.4, 60);
    private static final Area A2 = new Area("a2", 28.5, -81.9, 60);
    private static final Duration SLOW = Duration.ofSeconds(30);
    private static final ControllerOptions FAST_SEND = new ControllerOptions(10_000, 5000);

    private final List<FeedController> made = new ArrayList<>();

    @AfterEach
    void stopAll() {
        made.forEach(FeedController::stop);
    }

    private FeedController controller(List<Feed> feeds, Supplier<List<Area>> areas, Map<String, Duration> intervals,
            ControllerOptions opts) {
        FeedController c = new FeedController(feeds, areas, intervals, opts, Clock.fixed(GoldenSupport.NOW, ZoneOffset.UTC));
        made.add(c);
        return c;
    }

    private FeedController simple(Feed feed, Duration interval, RecordingSink... sinks) {
        FeedController c = controller(List.of(feed), () -> List.of(A1), Map.of(feed.name(), interval), FAST_SEND);
        for (RecordingSink s : sinks) {
            c.addSink(s);
        }
        return c;
    }

    @Test
    void pollsEachFeedAtItsInterval() {
        FakeFeed fast = new FakeFeed("fast", Duration.ofMillis(60), (a, n) -> List.of());
        FakeFeed slow = new FakeFeed("slow", Duration.ofMillis(500), (a, n) -> List.of());
        FeedController c = controller(List.of(fast, slow), () -> List.of(A1),
                Map.of("fast", Duration.ofMillis(60), "slow", Duration.ofMillis(500)), FAST_SEND);
        c.start();
        await(() -> fast.calls.get() >= 5, 5000, "five fast polls");
        assertTrue(slow.calls.get() >= 1, "every feed polls straight away");
        assertTrue(slow.calls.get() * 3 <= fast.calls.get() + 3,
                "slow feed polled " + slow.calls + " times against " + fast.calls);
    }

    @Test
    void feedWithoutAnIntervalUsesItsDefault() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(50), (a, n) -> List.of());
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of(), FAST_SEND);
        c.start();
        await(() -> f.calls.get() >= 3, 5000, "default-interval polls");
    }

    @Test
    void waitsWhenThereAreNoAreas() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> List.of(ev("u")));
        AtomicReference<List<Area>> areas = new AtomicReference<>(List.of());
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), areas::get, Map.of("f", Duration.ofMillis(40)), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> c.status().get("f").state() == State.WAITING_FOR_POSITION, 3000, "waiting state");
        assertEquals(0, f.calls.get(), "no fetch without a position");
        areas.set(List.of(A1));
        c.pollNow();
        await(() -> f.calls.get() >= 1 && !sink.sent.isEmpty(), 3000, "fetch once there is an area");
        assertNull(c.status().get("f").lastError());
    }

    @Test
    void aFeedWaitingForAPositionRechecksSoonEvenWithALongInterval() {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> List.of(ev("u")));
        AtomicReference<List<Area>> areas = new AtomicReference<>(List.of());
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), areas::get, Map.of("f", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> c.status().get("f").state() == State.WAITING_FOR_POSITION, 3000, "waiting");
        areas.set(List.of(A1)); // a position appears; nobody calls pollNow
        await(() -> sink.hasUid("u"), 8000, "the feed notices the position without waiting 15 minutes");
    }

    @Test
    void aBlockedFeedIsSkippedWithTheReasonAndNeverFetched() throws Exception {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> List.of(ev("u")));
        f.blocked = java.util.Optional.of("needs a test key");
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> c.status().get("f").state() == State.NEEDS_KEY, 3000, "the needs-key state");
        assertEquals("needs a test key", c.status().get("f").lastError());
        Thread.sleep(200);
        assertEquals(0, f.calls.get(), "a blocked feed is never fetched");
        assertTrue(sink.sent.isEmpty());
    }

    @Test
    void pollFeedPollsOnlyThatFeedAtOnceEvenWithALongInterval() {
        FakeFeed a = new FakeFeed("a", SLOW, (ar, n) -> List.of(ev("a" + n)));
        FakeFeed b = new FakeFeed("b", SLOW, (ar, n) -> List.of(ev("b" + n)));
        FeedController c = controller(List.of(a, b), () -> List.of(A1), Map.of("a", Duration.ofMinutes(15), "b", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(new RecordingSink("local"));
        c.start();
        await(() -> a.calls.get() == 1 && b.calls.get() == 1, 3000, "one first poll each");
        c.pollFeed("a");
        await(() -> a.calls.get() == 2, 3000, "feed a polled again at once");
        assertEquals(1, b.calls.get(), "feed b was left alone");
    }

    @Test
    void pollFeedSkipsADisabledFeedAnUnknownNameAndAStoppedController() throws Exception {
        FakeFeed a = new FakeFeed("a", SLOW, (ar, n) -> List.of(ev("a" + n)));
        FeedController c = controller(List.of(a), () -> List.of(A1), Map.of("a", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(new RecordingSink("local"));
        c.pollFeed("a"); // not running
        c.start();
        await(() -> a.calls.get() == 1, 3000, "first poll");
        c.pollFeed("nope"); // unknown: ignored
        c.setFeedEnabled("a", false);
        c.pollFeed("a"); // disabled
        Thread.sleep(300);
        assertEquals(1, a.calls.get());
    }

    @Test
    void pollFeedClearsAnOldErrorWhenTheFeedNowWorks() {
        FakeFeed a = new FakeFeed("a", SLOW, (ar, n) -> {
            if (n == 1) {
                throw new java.io.IOException("bad key");
            }
            return List.of(ev("ok"));
        });
        FeedController c = controller(List.of(a), () -> List.of(A1), Map.of("a", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(new RecordingSink("local"));
        c.start();
        await(() -> c.status().get("a").lastError() != null, 3000, "the first poll fails");
        c.pollFeed("a");
        await(() -> c.status().get("a").lastError() == null && c.status().get("a").state() == State.IDLE, 3000, "the error clears");
    }

    // ---- stream feeds -------------------------------------------------------------------------------------

    private static final ControllerOptions FAST_BACKOFF =
            new ControllerOptions(10_000, 5000, Duration.ofMillis(20), Duration.ofMillis(80));

    private FeedController streaming(FakeStreamFeed f, Supplier<List<Area>> areas, RecordingSink... sinks) {
        FeedController c = controller(List.of(f), areas, Map.of(), FAST_BACKOFF);
        for (RecordingSink s : sinks) {
            c.addSink(s);
        }
        return c;
    }

    @Test
    void aStreamFeedRunsItsSessionOnStartAndShowsStreamingOnceConnected() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming");
        assertEquals(1, f.sessions.get());
        assertNull(c.status().get("s").lastError());
    }

    @Test
    void eventsEmittedByAStreamFeedReachTheSinksAndCountAsSent() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        f.body = (ctx, n) -> {
            ctx.connected();
            ctx.emit(List.of(ev("one"), ev("two")));
            while (!ctx.stopped()) {
                Thread.sleep(5);
            }
        };
        RecordingSink sink = new RecordingSink("local");
        FeedController c = streaming(f, () -> List.of(A1), sink);
        c.start();
        await(() -> sink.hasUid("one") && sink.hasUid("two"), 3000, "both events sent");
        await(() -> c.status().get("s").eventsSent() == 2, 3000, "sent count");
    }

    @Test
    void aBlockedStreamFeedShowsNeedsKeyAndStartsWhenTheKeyAppears() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        f.blocked = java.util.Optional.of("needs a test key");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.NEEDS_KEY, 3000, "blocked");
        assertEquals("needs a test key", c.status().get("s").lastError());
        assertEquals(0, f.sessions.get());
        f.blocked = java.util.Optional.empty();
        await(() -> c.status().get("s").state() == State.STREAMING, 8000, "starts by itself");
        assertNull(c.status().get("s").lastError());
    }

    @Test
    void aStreamFeedWaitsForAPosition() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        AtomicReference<List<Area>> areas = new AtomicReference<>(List.of());
        FeedController c = streaming(f, areas::get);
        c.start();
        await(() -> c.status().get("s").state() == State.WAITING_FOR_POSITION, 3000, "waiting");
        assertEquals(0, f.sessions.get());
        areas.set(List.of(A1));
        await(() -> c.status().get("s").state() == State.STREAMING, 8000, "streams once there is a position");
    }

    @Test
    void aFailingSessionShowsTheMaskedErrorAndReconnectsWithBackoff() {
        String secret = "stream-" + "secret-123456";
        Secrets.register(secret);
        FakeStreamFeed f = new FakeStreamFeed("s");
        f.body = (ctx, n) -> {
            throw new IOException("socket said no to " + secret);
        };
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> f.sessions.get() >= 5, 5000, "five attempts");
        FeedStatus st = c.status().get("s");
        assertEquals(State.ERROR, st.state());
        assertFalse(st.lastError().contains(secret), st.lastError());
        assertTrue(st.lastError().contains("socket said no"), st.lastError());
        List<Long> t = f.startedAtNanos;
        long ms = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(t.get(1) - t.get(0));
        assertTrue(ms >= 18, "first retry waits the start backoff, waited " + ms);
        long gap = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(t.get(4) - t.get(3));
        assertTrue(gap >= 70 && gap < 400, "later retries wait about the capped backoff, waited " + gap);
    }

    @Test
    void backoffResetsAfterASessionThatConnected() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        f.body = (ctx, n) -> {
            if (n % 2 == 1) {
                throw new IOException("fails before connecting");
            }
            ctx.connected();
            throw new IOException("drops after connecting");
        };
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> f.sessions.get() >= 8, 5000, "eight attempts");
        List<Long> t = f.startedAtNanos;
        for (int i = 5; i < 8; i++) {
            long gap = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(t.get(i) - t.get(i - 1));
            assertTrue(gap < 75, "the wait never grows to the cap when sessions keep connecting, waited " + gap);
        }
    }

    @Test
    void disablingAStreamFeedEndsItsSessionAtOnce() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming");
        c.setFeedEnabled("s", false);
        await(() -> f.concurrent.get() == 0 && threadsNamed("tak-feeds-stream") == 0, 2000, "session ended");
        assertEquals(State.DISABLED, c.status().get("s").state());
        int sessions = f.sessions.get();
        c.setFeedEnabled("s", true);
        await(() -> f.sessions.get() == sessions + 1 && c.status().get("s").state() == State.STREAMING, 3000, "runs again");
    }

    @Test
    void pollFeedRestartsAStreamFeedSessionWithoutOverlap() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming");
        c.pollFeed("s");
        await(() -> f.sessions.get() == 2 && c.status().get("s").state() == State.STREAMING, 3000, "second session");
        assertEquals(1, f.maxConcurrent.get(), "never two connections at once");
    }

    @Test
    void stoppingTheControllerEndsEveryStreamSession() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming");
        c.stop();
        assertEquals(0, f.concurrent.get());
        assertEquals(0, threadsNamed("tak-feeds-stream"));
    }

    @Test
    void aStreamFeedIsNeverPolledByTheTimerOrByPollNow() throws Exception {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.start();
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming");
        c.pollNow();
        Thread.sleep(200);
        assertEquals(0, f.fetches.get());
        assertEquals(1, f.sessions.get(), "a new position does not restart the stream; the feed follows it itself");
    }

    @Test
    void enablingAStreamFeedAfterStartStartsItsSession() {
        FakeStreamFeed f = new FakeStreamFeed("s");
        FeedController c = streaming(f, () -> List.of(A1));
        c.setFeedEnabled("s", false);
        c.start();
        await(() -> c.status().get("s").state() == State.DISABLED, 3000, "disabled");
        assertEquals(0, f.sessions.get());
        c.setFeedEnabled("s", true);
        await(() -> c.status().get("s").state() == State.STREAMING, 3000, "streaming after enabling");
    }


    @Test
    void aFeedStartsByItselfWhenItsBlockerClears() {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> List.of(ev("u")));
        f.blocked = java.util.Optional.of("needs a test key");
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMinutes(15)), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> c.status().get("f").state() == State.NEEDS_KEY, 3000, "blocked");
        f.blocked = java.util.Optional.empty(); // the key appears; nobody calls pollNow
        await(() -> sink.hasUid("u"), 8000, "the feed notices the key without waiting 15 minutes");
        assertNull(c.status().get("f").lastError());
        assertTrue(c.status().get("f").state() != State.NEEDS_KEY);
    }

    @Test
    void aFeedThatBecomesBlockedAgainGoesBackToNeedsKeyWithoutAnError() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(50), (a, n) -> List.of(ev("u" + n)));
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(50)), FAST_SEND);
        c.addSink(sink);
        java.util.List<State> seen = new java.util.concurrent.CopyOnWriteArrayList<>();
        c.addStatusListener(m -> seen.add(m.get("f").state()));
        c.start();
        await(() -> f.calls.get() >= 1, 3000, "a first fetch");
        f.blocked = java.util.Optional.of("needs a test key");
        await(() -> c.status().get("f").state() == State.NEEDS_KEY, 3000, "needs key again");
        int calls = f.calls.get();
        try {
            Thread.sleep(300);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        assertTrue(f.calls.get() <= calls + 1, "no more fetches while blocked");
        assertTrue(!seen.contains(State.ERROR), "never shown as an error: " + seen);
    }

    @Test
    void sendsToEveryEnabledAvailableSink() {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> List.of(ev("u1"), ev("u2")));
        RecordingSink a = new RecordingSink("local");
        RecordingSink b = new RecordingSink("server");
        FeedController c = simple(f, SLOW, a, b);
        c.start();
        await(() -> a.sent.size() >= 2 && b.sent.size() >= 2, 5000, "both sinks receive both events");
        assertTrue(a.hasUid("u1") && a.hasUid("u2"));
        assertEquals(a.sent, b.sent, "every sink gets the same text in the same order");
        assertTrue(a.sent.get(0).contains("time=\"2026-01-01T00:00:00.123Z\""), "stamped from the injected clock: " + a.sent.get(0));
        await(() -> c.status().get("f").eventsSent() >= 2, 3000, "events counted");
        assertEquals(State.IDLE, c.status().get("f").state());
        assertTrue(c.status().get("f").lastPoll() != null);
    }

    @Test
    void disabledSinkReceivesNothing() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> List.of(ev("u")));
        RecordingSink on = new RecordingSink("local");
        RecordingSink off = new RecordingSink("server");
        FeedController c = simple(f, Duration.ofMillis(40), on, off);
        c.setSinkEnabled("server", false);
        c.start();
        await(() -> on.sent.size() >= 4, 5000, "several events on the enabled sink");
        assertTrue(off.sent.isEmpty());
        c.setSinkEnabled("server", true);
        await(() -> !off.sent.isEmpty(), 5000, "enabling it later delivers");
    }

    @Test
    void unavailableServerSinkDoesNotStopLocalSink() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> List.of(ev("u")));
        RecordingSink local = new RecordingSink("local");
        RecordingSink server = new RecordingSink("server");
        server.available = false;
        FeedController c = simple(f, Duration.ofMillis(40), local, server);
        c.start();
        await(() -> local.sent.size() >= 3, 5000, "local keeps receiving");
        assertTrue(server.sent.isEmpty());
        assertTrue(c.status().get("f").state() != State.ERROR, "a missing server is not a feed error");
        server.available = true;
        await(() -> !server.sent.isEmpty(), 5000, "server receives once it is available");
    }

    @Test
    void failingSinkIsRecordedAndDoesNotStopOthers() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> List.of(ev("u")));
        RecordingSink bad = new RecordingSink("server");
        bad.failing = true;
        RecordingSink good = new RecordingSink("local");
        FeedController c = simple(f, Duration.ofMillis(40), bad, good);
        c.start();
        await(() -> good.sent.size() >= 3, 5000, "the working sink still gets events");
        await(() -> {
            String e = c.status().get("f").lastError();
            return e != null && e.contains("server") && e.contains("sink down");
        }, 3000, "sink failure shown in status");
        assertTrue(c.running());
    }

    @Test
    void feedErrorIsRecordedAndRetriedNextInterval() {
        FakeFeed flaky = new FakeFeed("flaky", Duration.ofMillis(80), (a, n) -> {
            if (n == 1) {
                throw new IOException("429 Too Many Requests");
            }
            return List.of(ev("flaky-u"));
        });
        FakeFeed steady = new FakeFeed("steady", Duration.ofMillis(80), (a, n) -> List.of(ev("steady-u")));
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(flaky, steady), () -> List.of(A1),
                Map.of("flaky", Duration.ofMillis(80), "steady", Duration.ofMillis(80)), FAST_SEND);
        c.addSink(sink);
        List<Map<String, FeedStatus>> seen = new CopyOnWriteArrayList<>();
        c.addStatusListener(seen::add);
        c.start();
        await(() -> sink.hasUid("flaky-u") && sink.hasUid("steady-u"), 5000, "the flaky feed recovers");
        assertTrue(seen.stream().anyMatch(m -> m.get("flaky").state() == State.ERROR
                && m.get("flaky").lastError().contains("429")), "the error was reported to listeners");
        assertTrue(seen.stream().noneMatch(m -> m.get("steady").state() == State.ERROR), "the other feed never errored");
        await(() -> c.status().get("flaky").lastError() == null && c.status().get("flaky").state() == State.IDLE, 3000,
                "error cleared after a good poll");
    }

    @Test
    void aRateLimitedFeedWaitsForTheServersRetryAfterThenRecovers() {
        long[] at = new long[8];
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> {
            at[Math.min(n, 7)] = System.nanoTime();
            if (n == 1) {
                throw new RateLimitedException("GET https://x.example/v2 returned HTTP 429", Duration.ofMillis(600));
            }
            return List.of(ev("f-u"));
        });
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(40)), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> c.status().get("f").state() == State.RATE_LIMITED, 3000, "rate limited state shown");
        assertTrue(c.status().get("f").lastError().contains("429"), c.status().get("f").lastError());
        await(() -> sink.hasUid("f-u"), 5000, "the feed recovers after the wait");
        assertTrue((at[2] - at[1]) / 1_000_000 >= 550, "waited about the Retry-After, not the 40 ms interval: "
                + (at[2] - at[1]) / 1_000_000 + " ms");
        await(() -> c.status().get("f").state() == State.IDLE && c.status().get("f").lastError() == null, 3000,
                "error cleared after a good poll");
    }

    @Test
    void withoutARetryAfterTheWaitDoublesAndStartsOverAfterASuccess() {
        long[] at = new long[12];
        // 429, 429, 429, ok, 429, ok ...
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(30), (a, n) -> {
            at[Math.min(n, 11)] = System.nanoTime();
            if (n <= 3 || n == 5) {
                throw new RateLimitedException("GET https://x.example/v2 returned HTTP 429", null);
            }
            return List.of(ev("f-u" + n));
        });
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(30)), FAST_SEND);
        c.addSink(new RecordingSink("local"));
        c.start();
        await(() -> f.calls.get() >= 6, 8000, "six polls");
        long g1 = (at[2] - at[1]) / 1_000_000;
        long g2 = (at[3] - at[2]) / 1_000_000;
        long g3 = (at[4] - at[3]) / 1_000_000;
        long g5 = (at[6] - at[5]) / 1_000_000;
        assertTrue(g1 >= 55 && g2 >= 115 && g3 >= 235, "waits double: " + g1 + ", " + g2 + ", " + g3 + " ms");
        assertTrue(g5 >= 55 && g5 < 200, "after a success the wait starts over: " + g5 + " ms");
    }

    @Test
    void aHugeRetryAfterIsCappedAtTenMinutes() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> {
            throw new RateLimitedException("GET https://x.example/v2 returned HTTP 429", Duration.ofHours(5));
        });
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(40)), FAST_SEND);
        c.addSink(new RecordingSink("local"));
        c.start();
        await(() -> c.status().get("f").state() == State.RATE_LIMITED, 3000, "rate limited");
        assertTrue(c.status().get("f").lastError().contains("600 s"), c.status().get("f").lastError());
    }

    @Test
    void aSecretInAFeedErrorNeverReachesTheStatus() {
        Secrets.register("feed-secret-123456");
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> {
            throw new IOException("GET https://h/api/feed-secret-123456/x?key=other-value failed");
        });
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(40)), FAST_SEND);
        c.start();
        await(() -> c.status().get("f").lastError() != null, 3000, "the error");
        String e = c.status().get("f").lastError();
        assertTrue(e.contains("***") && !e.contains("feed-secret-123456") && !e.contains("other-value"), e);
    }

    @Test
    void aSecretInASinkErrorNeverReachesTheStatus() {
        Secrets.register("sink-secret-123456");
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> List.of(ev("u")));
        CotSink leaky = new CotSink() {
            @Override
            public String name() {
                return "server";
            }

            @Override
            public boolean available() {
                return true;
            }

            @Override
            public void send(String xml) throws IOException {
                throw new IOException("rejected sink-secret-123456");
            }
        };
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ofMillis(40)), FAST_SEND);
        c.addSink(leaky);
        c.start();
        await(() -> c.status().get("f").lastError() != null, 3000, "the sink error");
        String e = c.status().get("f").lastError();
        assertTrue(e.contains("server") && e.contains("***") && !e.contains("sink-secret-123456"), e);
    }

    @Test
    void garbageFromFeedDoesNotKillScheduler() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(40), (a, n) -> {
            if (n == 1) {
                throw new IllegalStateException("boom");
            }
            if (n == 2) {
                throw new StackOverflowError();
            }
            if (n == 3) {
                return null;
            }
            return List.of(ev("u"));
        });
        RecordingSink sink = new RecordingSink("local");
        FeedController c = simple(f, Duration.ofMillis(40), sink);
        c.start();
        await(() -> sink.hasUid("u"), 5000, "polling continues after exceptions, errors and null results");
        assertTrue(f.calls.get() >= 4);
    }

    @Test
    void rateLimitPacesSends() {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> n == 1 ? evs("e", 100) : List.of());
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", SLOW), new ControllerOptions(50, 5000));
        c.addSink(sink);
        c.start();
        await(() -> sink.sent.size() >= 100, 15000, "all 100 events");
        double seconds = (sink.sentAtNanos.get(99) - sink.sentAtNanos.get(0)) / 1e9;
        assertTrue(seconds >= 1.9, "100 events at 50/s need about 2 s but took " + seconds);
        assertTrue(seconds <= 4.0, "pacing should not be much slower than requested: " + seconds);
    }

    @Test
    void queueIsBoundedAndDropsOldest() throws Exception {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> n == 1 ? evs("e", 100) : List.of());
        RecordingSink sink = new RecordingSink("local");
        sink.gate = new CountDownLatch(1);
        FeedController c = controller(List.of(f), () -> List.of(A1), Map.of("f", SLOW), new ControllerOptions(10_000, 10));
        c.addSink(sink);
        c.start();
        assertTrue(sink.entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "sender is blocked inside the sink");
        await(() -> c.status().get("f").lastPoll() != null, 5000, "all 100 events enqueued while the sink is stuck");
        sink.gate.countDown();
        await(() -> sink.hasUid("e99"), 5000, "newest event delivered");
        await(() -> c.status().get("f").eventsSent() >= sink.sent.size(), 3000, "counted");
        assertTrue(sink.sent.size() >= 10 && sink.sent.size() <= 11,
                "one in flight plus the ten newest, got " + sink.sent.size());
        for (int i = 90; i < 100; i++) {
            assertTrue(sink.sent.get(sink.sent.size() - 100 + i).contains("uid=\"e" + i + "\""), "tail keeps the newest, in order");
        }
        assertFalse(sink.hasUid("e50"), "the middle was dropped");
    }

    @Test
    void stopThenStartLeavesOneSchedulerAndNoThreadLeak() {
        long before = threadsNamed("tak-feeds");
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(20), (a, n) -> List.of(ev("u")));
        FeedController c = simple(f, Duration.ofMillis(20), new RecordingSink("local"));
        for (int i = 0; i < 20; i++) {
            c.start();
            c.start(); // starting twice must not add a second scheduler
            assertTrue(c.running());
            assertEquals(1, threadsNamed("tak-feeds-send"), "exactly one sender while running");
            c.stop();
            c.stop(); // idempotent
            assertFalse(c.running());
        }
        await(() -> threadsNamed("tak-feeds") == before, 3000, "no leftover threads (before=" + before + ")");
    }

    @Test
    void nothingIsSentAfterStopReturns() throws Exception {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(10), (a, n) -> evs("e" + n + "-", 5));
        RecordingSink sink = new RecordingSink("local");
        FeedController c = simple(f, Duration.ofMillis(10), sink);
        c.start();
        await(() -> sink.sent.size() >= 10, 5000, "events flowing");
        c.stop();
        int atStop = sink.sent.size();
        int callsAtStop = f.calls.get();
        Thread.sleep(300);
        assertEquals(atStop, sink.sent.size(), "no sends after stop returned");
        assertEquals(callsAtStop, f.calls.get(), "no polls after stop returned");
    }

    @Test
    void pollNowDiscardsInFlightResultsForOldArea() throws Exception {
        AtomicReference<List<Area>> areas = new AtomicReference<>(List.of(A1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> {
            if (n == 1) {
                entered.countDown();
                release.await();
            }
            return List.of(ev("from-" + a.get(0).name()));
        });
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), areas::get, Map.of("f", SLOW), FAST_SEND);
        c.addSink(sink);
        c.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        areas.set(List.of(A2)); // the user moved while the first poll was still out
        c.pollNow();
        release.countDown();
        await(() -> sink.hasUid("from-a2"), 5000, "a new poll for the new area");
        assertFalse(sink.hasUid("from-a1"), "the late result for the old area was not sent");
        assertEquals(List.of("a1"), List.of(f.seenAreas.get(0).get(0).name()));
        assertEquals("a2", f.seenAreas.get(f.seenAreas.size() - 1).get(0).name());
    }

    @Test
    void areaChangeWithoutPollNowStillDropsTheOldResult() throws Exception {
        AtomicReference<List<Area>> areas = new AtomicReference<>(List.of(A1));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> {
            if (n == 1) {
                entered.countDown();
                release.await();
            }
            return List.of(ev("from-" + a.get(0).name()));
        });
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), areas::get, Map.of("f", SLOW), FAST_SEND);
        c.addSink(sink);
        c.start();
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
        areas.set(List.of(A2));
        release.countDown();
        await(() -> sink.hasUid("from-a2"), 5000, "the controller notices the area changed and polls again");
        assertFalse(sink.hasUid("from-a1"));
    }

    @Test
    void anAreaSourceThatChangesEveryCallStillDeliversEventually() {
        int[] n = {0};
        FakeFeed f = new FakeFeed("f", SLOW, (a, call) -> List.of(ev("u")));
        RecordingSink sink = new RecordingSink("local");
        FeedController c = controller(List.of(f), () -> List.of(new Area("x", 27 + (n[0]++) * 1e-6, -82, 60)),
                Map.of("f", SLOW), FAST_SEND);
        c.addSink(sink);
        c.start();
        await(() -> sink.hasUid("u"), 5000, "flapping positions must not starve the feed forever");
        assertTrue(f.calls.get() <= 5, "and must not hammer the source: " + f.calls);
    }

    @Test
    void disabledFeedIsNotPolledAndResumesWhenEnabled() {
        FakeFeed f = new FakeFeed("f", Duration.ofMillis(30), (a, n) -> List.of());
        FeedController c = simple(f, Duration.ofMillis(30));
        c.setFeedEnabled("f", false);
        c.start();
        await(() -> c.status().get("f").state() == State.DISABLED, 3000, "disabled state");
        assertEquals(0, f.calls.get());
        c.setFeedEnabled("f", true);
        await(() -> f.calls.get() >= 2, 5000, "polling resumes");
    }

    @Test
    void rejectsBadConfiguration() {
        FakeFeed f = new FakeFeed("f", SLOW, (a, n) -> List.of());
        FeedController c = simple(f, SLOW);
        c.addSink(new RecordingSink("local"));
        assertThrows(IllegalArgumentException.class, () -> c.addSink(new RecordingSink("local")), "duplicate sink name");
        assertThrows(IllegalArgumentException.class, () -> c.setSinkEnabled("nope", true));
        assertThrows(IllegalArgumentException.class, () -> c.setFeedEnabled("nope", true));
        assertThrows(IllegalArgumentException.class, () -> new ControllerOptions(0, 10));
        assertThrows(IllegalArgumentException.class, () -> new ControllerOptions(10, 0));
        assertThrows(IllegalArgumentException.class, () -> controller(List.of(f, f), () -> List.of(A1), Map.of(), FAST_SEND),
                "duplicate feed name");
        assertThrows(IllegalArgumentException.class,
                () -> controller(List.of(f), () -> List.of(A1), Map.of("f", Duration.ZERO), FAST_SEND), "zero interval");
    }
}
