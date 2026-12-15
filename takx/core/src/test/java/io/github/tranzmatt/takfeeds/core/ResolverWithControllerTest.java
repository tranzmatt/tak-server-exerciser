package io.github.tranzmatt.takfeeds.core;

import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.await;
import static io.github.tranzmatt.takfeeds.core.ControllerFixtures.ev;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.tranzmatt.takfeeds.core.ControllerFixtures.FakeFeed;
import io.github.tranzmatt.takfeeds.core.ControllerFixtures.RecordingSink;
import java.time.Clock;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** The real resolver feeding the real controller: GPS noise must not throw away work in flight. */
@Timeout(30)
class ResolverWithControllerTest {
    @Test
    void gpsJitterDuringASlowPollDoesNotDiscardItsResult() throws Exception {
        AtomicInteger reads = new AtomicInteger();
        // every read of the client position differs by about a metre, as a real GPS does
        PositionSource jittery = () -> Optional.of(new Fix(27.9506 + reads.incrementAndGet() * 1e-5, -82.4572));
        PositionResolver resolver = new PositionResolver(new Settings(), jittery, Optional::empty, m -> { });
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FakeFeed feed = new FakeFeed("f", Duration.ofSeconds(30), (areas, call) -> {
            entered.countDown();
            release.await();
            return List.of(ev("u"));
        });
        RecordingSink sink = new RecordingSink("local");
        FeedController c = new FeedController(List.of(feed), resolver, Map.of(), ControllerOptions.defaults(),
                Clock.fixed(GoldenSupport.NOW, ZoneOffset.UTC));
        c.addSink(sink);
        try {
            c.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            release.countDown();
            await(() -> sink.hasUid("u"), 5000, "the result is delivered");
            assertEquals(1, feed.calls.get(), "and it was not thrown away and fetched again");
        } finally {
            release.countDown();
            c.stop();
        }
    }
}
