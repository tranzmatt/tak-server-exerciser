package io.github.tranzmatt.takfeeds.core;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

/**
 * Polls feeds on a schedule and delivers their events to sinks at a limited rate.
 *
 * <p>One scheduler thread per feed (so a slow feed never delays another), one sender thread draining a bounded
 * queue (oldest events are dropped first when it fills). Everything that can go wrong in a feed or a sink is
 * recorded in {@link #status()} instead of being thrown.
 */
public final class FeedController {
    private static final System.Logger LOG = System.getLogger("tak-feeds");
    /** After this many polls in a row whose area changed mid-fetch, accept the result instead of polling forever. */
    private static final int MAX_CONSECUTIVE_DISCARDS = 3;
    /** How soon a feed that is waiting for a position looks again, however long its normal interval. */
    private static final long RECHECK_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long NOTIFY_EVERY_NANOS = TimeUnit.MILLISECONDS.toNanos(250);
    private static final long STOP_WAIT_NANOS = TimeUnit.SECONDS.toNanos(5);
    private static final long STREAM_JOIN_MILLIS = 2000;
    /** The longest wait after an HTTP 429, whatever the server asks for. */
    private static final Duration MAX_RATE_LIMIT_WAIT = Duration.ofMinutes(10);
    private static final AtomicInteger POLL_THREADS = new AtomicInteger();

    private static final class FeedState {
        final Feed feed;
        final Duration interval;
        volatile boolean enabled = true;
        final ReentrantLock pollLock = new ReentrantLock();
        volatile boolean again;
        int discards; // guarded by pollLock
        volatile boolean waiting; // after HTTP 429: skip polls until waitUntil
        volatile long waitUntil; // System.nanoTime() value
        volatile int rateLimits; // consecutive 429 answers
        final StreamFeed stream; // null for an ordinary polling feed
        final ReentrantLock streamLock = new ReentrantLock();
        StreamRun run; // the running session of a stream feed; guarded by streamLock

        FeedState(Feed feed, Duration interval) {
            this.feed = feed;
            this.interval = interval;
            this.stream = feed instanceof StreamFeed sf ? sf : null;
        }
    }

    /** One run of a stream feed's thread; ended by setting {@code stopped} and interrupting the thread. */
    private static final class StreamRun {
        volatile boolean stopped;
        Thread thread;
    }

    private static final class SinkEntry {
        final CotSink sink;
        volatile boolean enabled = true;

        SinkEntry(CotSink sink) {
            this.sink = sink;
        }
    }

    private record Queued(String feed, CotEvent event) {}

    private final Map<String, FeedState> feeds = new LinkedHashMap<>(); // fixed after construction
    private final Supplier<List<Area>> areas;
    private final ControllerOptions opts;
    private final Clock clock;
    private final List<SinkEntry> sinks = new CopyOnWriteArrayList<>();
    private final List<Consumer<Map<String, FeedStatus>>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong generation = new AtomicLong();

    private final Object statusLock = new Object();
    private final Map<String, FeedStatus> statuses = new LinkedHashMap<>();

    private final Object queueLock = new Object();
    private final ArrayDeque<Queued> queue = new ArrayDeque<>();

    private final Object lifecycle = new Object();
    private volatile boolean running;
    private volatile long epoch; // bumped on every start, so tasks left over from an earlier run do nothing
    private ScheduledThreadPoolExecutor pool;
    private volatile Thread sender;

    public FeedController(List<Feed> feedList, Supplier<List<Area>> areas, Map<String, Duration> intervals,
            ControllerOptions opts, Clock clock) {
        for (Feed f : feedList) {
            Duration interval = intervals.getOrDefault(f.name(), f.defaultInterval());
            if (interval.isZero() || interval.isNegative()) {
                throw new IllegalArgumentException("interval for " + f.name() + " must be positive");
            }
            if (feeds.put(f.name(), new FeedState(f, interval)) != null) {
                throw new IllegalArgumentException("duplicate feed " + f.name());
            }
            statuses.put(f.name(), FeedStatus.initial());
        }
        this.areas = areas;
        this.opts = opts;
        this.clock = clock;
    }

    // ---- configuration -------------------------------------------------------------------------------------

    public void addSink(CotSink sink) {
        for (SinkEntry e : sinks) {
            if (e.sink.name().equals(sink.name())) {
                throw new IllegalArgumentException("duplicate sink " + sink.name());
            }
        }
        sinks.add(new SinkEntry(sink));
    }

    public void setSinkEnabled(String sinkName, boolean enabled) {
        for (SinkEntry e : sinks) {
            if (e.sink.name().equals(sinkName)) {
                e.enabled = enabled;
                return;
            }
        }
        throw new IllegalArgumentException("unknown sink " + sinkName);
    }

    public void setFeedEnabled(String feedName, boolean enabled) {
        FeedState fs = feeds.get(feedName);
        if (fs == null) {
            throw new IllegalArgumentException("unknown feed " + feedName);
        }
        fs.enabled = enabled;
        if (enabled) {
            fs.waiting = false;
            fs.rateLimits = 0;
            update(feedName, s -> new FeedStatus(FeedStatus.State.IDLE, s.eventsSent(), s.lastError(), s.lastPoll()));
            if (fs.stream != null) {
                startStream(fs);
            } else {
                triggerPoll(fs);
            }
        } else {
            if (fs.stream != null) {
                stopStream(fs);
            }
            update(feedName, s -> new FeedStatus(FeedStatus.State.DISABLED, s.eventsSent(), s.lastError(), s.lastPoll()));
        }
    }

    public void addStatusListener(Consumer<Map<String, FeedStatus>> listener) {
        listeners.add(listener);
    }

    // ---- lifecycle -------------------------------------------------------------------------------------------

    public boolean running() {
        return running;
    }

    public void start() {
        synchronized (lifecycle) {
            if (running) {
                return;
            }
            running = true;
            long ep = ++epoch;
            generation.incrementAndGet();
            synchronized (queueLock) {
                queue.clear();
            }
            pool = new ScheduledThreadPoolExecutor(Math.max(1, feeds.size()), r -> {
                Thread t = new Thread(r, "tak-feeds-poll-" + POLL_THREADS.incrementAndGet());
                t.setDaemon(true);
                return t;
            });
            pool.setRemoveOnCancelPolicy(true);
            for (FeedState fs : feeds.values()) {
                fs.waiting = false;
                fs.rateLimits = 0;
                if (!fs.enabled) {
                    update(fs.feed.name(), s -> new FeedStatus(FeedStatus.State.DISABLED, s.eventsSent(), s.lastError(), s.lastPoll()));
                }
                if (fs.stream != null) {
                    if (fs.enabled) {
                        startStream(fs);
                    }
                    continue;
                }
                pool.scheduleWithFixedDelay(() -> pollSafely(fs, ep), 0, fs.interval.toNanos(), TimeUnit.NANOSECONDS);
            }
            Thread t = new Thread(() -> senderLoop(ep), "tak-feeds-send");
            t.setDaemon(true);
            sender = t;
            t.start();
        }
    }

    /** Stops polling and sending. Idempotent. Returns once the threads have ended (waits at most 5 s). */
    public void stop() {
        ScheduledThreadPoolExecutor p;
        Thread s;
        synchronized (lifecycle) {
            if (!running) {
                return;
            }
            running = false;
            p = pool;
            s = sender;
            pool = null;
            sender = null;
        }
        long deadline = System.nanoTime() + STOP_WAIT_NANOS;
        try {
            p.shutdownNow();
            s.interrupt();
            p.awaitTermination(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            s.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        for (FeedState fs : feeds.values()) {
            if (fs.stream != null) {
                stopStream(fs);
            }
        }
        synchronized (queueLock) {
            queue.clear();
        }
        for (FeedState fs : feeds.values()) {
            update(fs.feed.name(), st -> st.state() == FeedStatus.State.DISABLED ? st
                    : new FeedStatus(FeedStatus.State.IDLE, st.eventsSent(), st.lastError(), st.lastPoll()));
        }
        notifyListeners();
    }

    /** Polls every enabled feed now, and discards results of polls that were already under way. */
    public void pollNow() {
        if (!running) {
            return;
        }
        generation.incrementAndGet();
        for (FeedState fs : feeds.values()) {
            if (fs.enabled && fs.stream == null) { // a stream follows the user's position by itself
                triggerPoll(fs);
            }
        }
    }

    /**
     * Polls just this feed now, for example because its key changed (a stream feed reconnects instead). Does nothing
     * when the controller is stopped, the name is unknown or the feed is switched off. A poll already under way runs
     * once more when it returns.
     */
    public void pollFeed(String feedName) {
        FeedState fs = feeds.get(feedName);
        if (!running || fs == null || !fs.enabled) {
            return;
        }
        if (fs.stream != null) {
            startStream(fs);
        } else {
            triggerPoll(fs);
        }
    }

    public Map<String, FeedStatus> status() {
        synchronized (statusLock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
        }
    }

    // ---- streaming -------------------------------------------------------------------------------------------

    /** Starts (or restarts) the session thread of a stream feed; the old one is ended first, so never two at once. */
    private void startStream(FeedState fs) {
        long ep;
        synchronized (lifecycle) {
            if (!running) {
                return;
            }
            ep = epoch;
        }
        fs.streamLock.lock();
        try {
            endStream(fs);
            if (!running || !fs.enabled) {
                return;
            }
            StreamRun run = new StreamRun();
            Thread t = new Thread(() -> streamLoop(fs, run, ep), "tak-feeds-stream-" + fs.feed.name());
            t.setDaemon(true);
            run.thread = t;
            fs.run = run;
            t.start();
        } finally {
            fs.streamLock.unlock();
        }
    }

    private void stopStream(FeedState fs) {
        fs.streamLock.lock();
        try {
            endStream(fs);
        } finally {
            fs.streamLock.unlock();
        }
    }

    /** Ends the running session, if any, and waits briefly for its thread. Callers hold {@code streamLock}. */
    private static void endStream(FeedState fs) {
        StreamRun old = fs.run;
        fs.run = null;
        if (old == null) {
            return;
        }
        old.stopped = true;
        old.thread.interrupt();
        if (Thread.currentThread() == old.thread) {
            return;
        }
        try {
            old.thread.join(STREAM_JOIN_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private boolean alive(FeedState fs, StreamRun run, long ep) {
        return !run.stopped && live(ep) && fs.enabled;
    }

    private void streamLoop(FeedState fs, StreamRun run, long ep) {
        String name = fs.feed.name();
        Duration backoff = opts.streamBackoffStart();
        try {
            while (alive(fs, run, ep)) {
                Optional<String> blocked = fs.feed.blocker();
                if (blocked.isPresent()) {
                    String why = blocked.get();
                    update(name, s -> new FeedStatus(FeedStatus.State.NEEDS_KEY, s.eventsSent(), why, s.lastPoll()));
                    TimeUnit.NANOSECONDS.sleep(RECHECK_NANOS);
                    continue;
                }
                List<Area> here = currentAreas(name);
                if (here == null) {
                    TimeUnit.NANOSECONDS.sleep(backoff.toNanos());
                    continue;
                }
                if (here.isEmpty()) {
                    update(name, s -> new FeedStatus(FeedStatus.State.WAITING_FOR_POSITION, s.eventsSent(), s.lastError(), s.lastPoll()));
                    TimeUnit.NANOSECONDS.sleep(RECHECK_NANOS);
                    continue;
                }
                boolean[] up = {false};
                try {
                    fs.stream.session(streamContext(fs, run, ep, name, up));
                    if (!alive(fs, run, ep)) {
                        break;
                    }
                    update(name, s -> new FeedStatus(FeedStatus.State.IDLE, s.eventsSent(), null, s.lastPoll()));
                } catch (Throwable t) {
                    if (!alive(fs, run, ep)) {
                        break;
                    }
                    setError(name, describe(t));
                }
                if (up[0]) {
                    backoff = opts.streamBackoffStart();
                }
                TimeUnit.NANOSECONDS.sleep(backoff.toNanos());
                Duration doubled = backoff.multipliedBy(2);
                backoff = doubled.compareTo(opts.streamBackoffMax()) > 0 ? opts.streamBackoffMax() : doubled;
            }
        } catch (InterruptedException e) {
            // ended on purpose
        }
    }

    private StreamContext streamContext(FeedState fs, StreamRun run, long ep, String name, boolean[] up) {
        return new StreamContext() {
            @Override
            public List<Area> areas() {
                List<Area> a = areas.get();
                return a == null ? List.of() : a;
            }

            @Override
            public boolean stopped() {
                return !alive(fs, run, ep);
            }

            @Override
            public void emit(List<CotEvent> events) {
                if (alive(fs, run, ep)) {
                    enqueue(name, events);
                }
            }

            @Override
            public void connected() {
                up[0] = true;
                if (alive(fs, run, ep)) {
                    Instant now = clock.instant();
                    update(name, s -> new FeedStatus(FeedStatus.State.STREAMING, s.eventsSent(), null, now));
                }
            }
        };
    }

    // ---- polling ---------------------------------------------------------------------------------------------

    private void triggerPoll(FeedState fs) {
        ScheduledThreadPoolExecutor p;
        long ep;
        synchronized (lifecycle) {
            p = pool;
            ep = epoch;
        }
        if (p == null) {
            return;
        }
        try {
            p.execute(() -> pollSafely(fs, ep));
        } catch (RejectedExecutionException e) {
            // stopped meanwhile
        }
    }

    private boolean live(long ep) {
        return running && ep == epoch;
    }

    /** Never throws: an exception escaping a scheduled task would silently cancel every later poll. */
    private void pollSafely(FeedState fs, long ep) {
        try {
            poll(fs, ep);
        } catch (Throwable t) {
            if (live(ep)) {
                setError(fs.feed.name(), describe(t));
            }
        }
    }

    private void poll(FeedState fs, long ep) {
        if (!live(ep)) {
            return;
        }
        if (!fs.enabled) {
            update(fs.feed.name(), s -> new FeedStatus(FeedStatus.State.DISABLED, s.eventsSent(), s.lastError(), s.lastPoll()));
            return;
        }
        if (!fs.pollLock.tryLock()) {
            fs.again = true; // a poll is already out; it will run once more when it returns
            return;
        }
        try {
            do {
                fs.again = false;
                pollOnce(fs, ep);
            } while (fs.again && live(ep) && fs.enabled);
        } finally {
            fs.pollLock.unlock();
        }
        if (fs.again && live(ep) && fs.enabled) { // asked again just as the loop ended
            triggerPoll(fs);
        }
    }

    private void pollOnce(FeedState fs, long ep) {
        String name = fs.feed.name();
        if (fs.waiting && System.nanoTime() - fs.waitUntil < 0) {
            return; // the server asked for a pause (HTTP 429); the status already says so
        }
        Optional<String> blocked = fs.feed.blocker();
        if (blocked.isPresent()) {
            fs.discards = 0;
            String why = blocked.get();
            update(name, s -> new FeedStatus(FeedStatus.State.NEEDS_KEY, s.eventsSent(), why, s.lastPoll()));
            if (fs.interval.toNanos() > RECHECK_NANOS) {
                recheckSoon(fs, ep);
            }
            return;
        }
        long gen = generation.get();
        List<Area> polled = currentAreas(name);
        if (polled == null) {
            return;
        }
        if (polled.isEmpty()) {
            fs.discards = 0;
            update(name, s -> new FeedStatus(FeedStatus.State.WAITING_FOR_POSITION, s.eventsSent(), s.lastError(), s.lastPoll()));
            if (fs.interval.toNanos() > RECHECK_NANOS) {
                recheckSoon(fs, ep);
            }
            return;
        }
        update(name, s -> new FeedStatus(FeedStatus.State.POLLING, s.eventsSent(), s.lastError(), s.lastPoll()));
        List<CotEvent> events;
        try {
            events = fs.feed.fetch(polled);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        } catch (RateLimitedException e) {
            if (live(ep)) {
                rateLimited(fs, e);
            }
            return;
        } catch (Exception e) {
            if (live(ep)) {
                setError(name, describe(e));
            }
            return;
        }
        if (!live(ep) || !fs.enabled) {
            return;
        }
        List<Area> after = currentAreas(name);
        boolean stale = gen != generation.get() || (after != null && !polled.equals(after));
        if (stale && fs.discards < MAX_CONSECUTIVE_DISCARDS) {
            fs.discards++;
            fs.again = true; // the answer is for somewhere the user no longer is; ask again
            return;
        }
        fs.discards = 0;
        fs.waiting = false;
        fs.rateLimits = 0;
        enqueue(name, events);
        Instant now = clock.instant();
        update(name, s -> new FeedStatus(FeedStatus.State.IDLE, s.eventsSent(), null, now));
    }

    /**
     * HTTP 429: wait as long as the server asked (at most ten minutes), or, if it did not say, twice the feed's
     * interval, doubling with every further 429 up to five minutes. Polls during the wait do nothing.
     */
    private void rateLimited(FeedState fs, RateLimitedException e) {
        int n = Math.min(fs.rateLimits + 1, 20);
        fs.rateLimits = n;
        Duration wait = e.retryAfter().orElseGet(() -> {
            Duration w = fs.interval.multipliedBy(1L << Math.min(n, 20));
            return w.compareTo(Duration.ofMinutes(5)) > 0 ? Duration.ofMinutes(5) : w;
        });
        if (wait.compareTo(MAX_RATE_LIMIT_WAIT) > 0) {
            wait = MAX_RATE_LIMIT_WAIT;
        }
        fs.waitUntil = System.nanoTime() + wait.toNanos();
        fs.waiting = true;
        long seconds = Math.max(1, (wait.toMillis() + 999) / 1000);
        String text = "too many requests, next try in " + seconds + " s (" + describe(e) + ")";
        update(fs.feed.name(), s -> new FeedStatus(FeedStatus.State.RATE_LIMITED, s.eventsSent(), text, s.lastPoll()));
    }

    private void recheckSoon(FeedState fs, long ep) {
        ScheduledThreadPoolExecutor p;
        synchronized (lifecycle) {
            p = pool;
        }
        if (p == null || !live(ep)) {
            return;
        }
        try {
            p.schedule(() -> pollSafely(fs, ep), RECHECK_NANOS, TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException e) {
            // stopped meanwhile
        }
    }

    /** The current areas, or null (after recording an error) if the area source failed. */
    private List<Area> currentAreas(String feedName) {
        try {
            List<Area> a = areas.get();
            return a == null ? List.of() : a;
        } catch (RuntimeException e) {
            setError(feedName, "position unavailable: " + describe(e));
            return null;
        }
    }

    private void enqueue(String feedName, List<CotEvent> events) {
        if (events == null || events.isEmpty()) {
            return;
        }
        synchronized (queueLock) {
            for (CotEvent e : events) {
                if (e == null) {
                    continue;
                }
                if (queue.size() >= opts.maxQueue()) {
                    queue.pollFirst(); // keep the newest
                }
                queue.addLast(new Queued(feedName, e));
            }
            queueLock.notifyAll();
        }
    }

    // ---- sending ---------------------------------------------------------------------------------------------

    private void senderLoop(long ep) {
        Thread me = Thread.currentThread();
        long gap = (long) (1e9 / opts.sendRatePerSecond());
        long next = System.nanoTime();
        long lastNotify = 0;
        try {
            while (live(ep) && sender == me) {
                Queued item;
                synchronized (queueLock) {
                    while (queue.isEmpty()) {
                        if (!live(ep) || sender != me) {
                            return;
                        }
                        queueLock.wait();
                    }
                    item = queue.pollFirst();
                }
                long wait = next - System.nanoTime();
                if (wait > 0) {
                    TimeUnit.NANOSECONDS.sleep(wait);
                }
                if (!live(ep) || sender != me) {
                    return;
                }
                next = Math.max(next, System.nanoTime()) + gap;
                dispatch(item);
                boolean drained;
                synchronized (queueLock) {
                    drained = queue.isEmpty();
                }
                long now = System.nanoTime();
                if (drained || now - lastNotify >= NOTIFY_EVERY_NANOS) {
                    lastNotify = now;
                    notifyListeners();
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void dispatch(Queued item) {
        String xml = item.event().toXml(clock.instant());
        boolean delivered = false;
        String error = null;
        for (SinkEntry s : sinks) {
            if (!s.enabled) {
                continue;
            }
            try {
                if (!s.sink.available()) {
                    continue;
                }
                s.sink.send(xml);
                delivered = true;
            } catch (Throwable t) {
                error = s.sink.name() + ": " + describe(t);
            }
        }
        boolean sent = delivered;
        String err = error;
        update(item.feed(), s -> new FeedStatus(s.state(), s.eventsSent() + (sent ? 1 : 0),
                err != null ? err : s.lastError(), s.lastPoll()), err != null);
    }

    // ---- status ----------------------------------------------------------------------------------------------

    private void setError(String feedName, String message) {
        update(feedName, s -> new FeedStatus(FeedStatus.State.ERROR, s.eventsSent(), message, s.lastPoll()));
    }

    private void update(String feedName, UnaryOperator<FeedStatus> change) {
        update(feedName, change, true);
    }

    /** Applies a change; listeners hear about it if {@code notify} is set and anything but the sent count changed. */
    private void update(String feedName, UnaryOperator<FeedStatus> change, boolean notify) {
        FeedStatus before;
        FeedStatus after;
        synchronized (statusLock) {
            before = statuses.get(feedName);
            after = change.apply(before);
            statuses.put(feedName, after);
        }
        boolean visible = before.state() != after.state() || !Objects.equals(before.lastError(), after.lastError())
                || !Objects.equals(before.lastPoll(), after.lastPoll());
        boolean routine = isRoutine(before.state()) && isRoutine(after.state())
                && Objects.equals(before.lastError(), after.lastError());
        if (!routine && (before.state() != after.state() || !Objects.equals(before.lastError(), after.lastError()))) {
            LOG.log(System.Logger.Level.INFO, "feed {0}: {1}{2}", feedName, after.state(),
                    after.lastError() == null ? "" : " (" + after.lastError() + ")");
        }
        if (notify && visible) {
            notifyListeners();
        }
    }

    /** Idle and polling alternate on every poll; only the other states (and errors) are worth a log line. */
    private static boolean isRoutine(FeedStatus.State state) {
        return state == FeedStatus.State.IDLE || state == FeedStatus.State.POLLING || state == FeedStatus.State.NEEDS_KEY;
    }

    private void notifyListeners() {
        if (listeners.isEmpty()) {
            return;
        }
        Map<String, FeedStatus> snapshot = status();
        for (Consumer<Map<String, FeedStatus>> l : listeners) {
            try {
                l.accept(snapshot);
            } catch (RuntimeException e) {
                LOG.log(System.Logger.Level.WARNING, "status listener failed: {0}", e.toString());
            }
        }
    }

    private static String describe(Throwable t) {
        String m = t.getMessage();
        return Secrets.redact(m == null || m.isBlank() ? t.getClass().getSimpleName() : m);
    }
}
