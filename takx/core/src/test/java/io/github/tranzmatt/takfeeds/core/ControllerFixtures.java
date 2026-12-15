package io.github.tranzmatt.takfeeds.core;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/** Fakes and helpers for the controller tests. */
final class ControllerFixtures {
    private ControllerFixtures() {}

    static CotEvent ev(String uid) {
        return CotEvent.builder(uid, "a-n-A-C-F", 1, 2).build();
    }

    static List<CotEvent> evs(String prefix, int n) {
        List<CotEvent> out = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            out.add(ev(prefix + i));
        }
        return out;
    }

    /** Polls a condition until it holds; fails the test (AssertionError) after the timeout. */
    static void await(BooleanSupplier cond, long timeoutMs, String what) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            try {
                Thread.sleep(5);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted waiting for " + what);
            }
        }
    }

    static long threadsNamed(String prefix) {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.isAlive() && t.getName().startsWith(prefix)).count();
    }

    interface Fetcher {
        List<CotEvent> fetch(List<Area> areas, int call) throws Exception;
    }

    static final class FakeFeed implements Feed {
        final AtomicInteger calls = new AtomicInteger();
        final List<List<Area>> seenAreas = new CopyOnWriteArrayList<>();
        /** Why this fake cannot run right now; empty means it can. */
        volatile java.util.Optional<String> blocked = java.util.Optional.empty();
        private final String name;
        private final Duration interval;
        private final Fetcher fetcher;

        FakeFeed(String name, Duration interval, Fetcher fetcher) {
            this.name = name;
            this.interval = interval;
            this.fetcher = fetcher;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Duration defaultInterval() {
            return interval;
        }

        @Override
        public String description() {
            return "fake " + name;
        }

        @Override
        public java.util.Optional<String> blocker() {
            return blocked;
        }

        @Override
        public List<CotEvent> fetch(List<Area> areas) throws Exception {
            seenAreas.add(areas);
            return fetcher.fetch(areas, calls.incrementAndGet());
        }
    }


    /** A fake streaming feed: each session runs {@code body}; by default it connects and waits to be stopped. */
    interface Session {
        void run(StreamContext ctx, int session) throws Exception;
    }

    static final class FakeStreamFeed implements StreamFeed {
        final AtomicInteger sessions = new AtomicInteger();
        final AtomicInteger fetches = new AtomicInteger();
        final AtomicInteger concurrent = new AtomicInteger();
        final AtomicInteger maxConcurrent = new AtomicInteger();
        final List<Long> startedAtNanos = new CopyOnWriteArrayList<>();
        volatile java.util.Optional<String> blocked = java.util.Optional.empty();
        volatile Session body = (ctx, n) -> {
            ctx.connected();
            while (!ctx.stopped()) {
                Thread.sleep(5);
            }
        };
        private final String name;

        FakeStreamFeed(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public String description() {
            return "fake stream " + name;
        }

        @Override
        public java.util.Optional<String> blocker() {
            return blocked;
        }

        @Override
        public List<CotEvent> fetch(List<Area> areas) {
            fetches.incrementAndGet();
            return List.of();
        }

        @Override
        public void session(StreamContext ctx) throws Exception {
            int n = sessions.incrementAndGet();
            startedAtNanos.add(System.nanoTime());
            int now = concurrent.incrementAndGet();
            maxConcurrent.accumulateAndGet(now, Math::max);
            try {
                body.run(ctx, n);
            } finally {
                concurrent.decrementAndGet();
            }
        }
    }

    static final class RecordingSink implements CotSink {
        final List<String> sent = new CopyOnWriteArrayList<>();
        final List<Long> sentAtNanos = new CopyOnWriteArrayList<>();
        volatile boolean available = true;
        volatile boolean failing;
        /** If set, the first send announces itself and then waits for the gate. */
        volatile CountDownLatch gate;
        final CountDownLatch entered = new CountDownLatch(1);
        private final String name;

        RecordingSink(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public boolean available() {
            return available;
        }

        @Override
        public void send(String xml) throws java.io.IOException {
            entered.countDown();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.io.IOException("interrupted");
                }
            }
            if (failing) {
                throw new java.io.IOException("sink down");
            }
            sent.add(xml);
            sentAtNanos.add(System.nanoTime());
        }

        boolean hasUid(String uid) {
            return sent.stream().anyMatch(x -> x.contains("uid=\"" + uid + "\""));
        }
    }
}
