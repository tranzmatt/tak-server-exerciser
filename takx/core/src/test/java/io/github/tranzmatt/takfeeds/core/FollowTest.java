package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class FollowTest {
    private Instant now = Instant.parse("2026-12-17T12:00:00Z");
    private final Clock clock = new Clock() {
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    };
    private final Follow follow = new Follow(clock);

    @Test
    void followsNothingAtFirst() {
        assertEquals(Optional.empty(), follow.current());
        follow.update(Optional.of(new Fix(1, 2)), now.toEpochMilli());
        assertEquals(Optional.empty(), follow.current(), "an update without a target starts nothing");
    }

    @Test
    void movesWithTheTarget() {
        follow.start("N12345", new Fix(28, -82), now.toEpochMilli());
        follow.update(Optional.of(new Fix(28.5, -82.5)), now.toEpochMilli());
        assertEquals(new Follow.Target("N12345", new Fix(28.5, -82.5), Duration.ZERO), follow.current().orElseThrow());
    }

    @Test
    void holdsTheLastPositionWhenTheTargetHasNone() {
        follow.start("N12345", new Fix(28, -82), now.toEpochMilli());
        long heard = now.toEpochMilli();
        now = now.plusSeconds(300);
        follow.update(Optional.empty(), heard);
        assertEquals(new Follow.Target("N12345", new Fix(28, -82), Duration.ofMinutes(5)), follow.current().orElseThrow());
    }

    @Test
    void anUnknownReportTimeIsNotCalledQuiet() {
        follow.start("Marker", new Fix(28, -82), 0);
        assertEquals(Duration.ZERO, follow.current().orElseThrow().quiet());
    }

    @Test
    void stopForgetsTheTarget() {
        follow.start("N12345", new Fix(28, -82), now.toEpochMilli());
        follow.stop();
        assertEquals(Optional.empty(), follow.current());
    }

    @Test
    void handsOutEachNewPositionOnce() {
        assertEquals(Optional.empty(), follow.takeMove());
        follow.start("N12345", new Fix(28, -82), 0);
        assertEquals(Optional.of(new Fix(28, -82)), follow.takeMove(), "the starting position");
        follow.update(Optional.of(new Fix(28, -82)), 0);
        assertEquals(Optional.empty(), follow.takeMove(), "not moved, so the map is left alone");
        follow.update(Optional.of(new Fix(28.1, -82)), 0);
        assertEquals(Optional.of(new Fix(28.1, -82)), follow.takeMove());
        follow.stop();
        assertEquals(Optional.empty(), follow.takeMove());
        follow.start("N12345", new Fix(28.1, -82), 0);
        assertEquals(Optional.of(new Fix(28.1, -82)), follow.takeMove(), "followed again");
    }
}
