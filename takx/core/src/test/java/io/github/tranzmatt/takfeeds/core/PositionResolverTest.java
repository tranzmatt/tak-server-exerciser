package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class PositionResolverTest {
    private final Settings settings = new Settings();
    private final AtomicReference<Optional<Fix>> client = new AtomicReference<>(Optional.empty());
    private final List<String> messages = new ArrayList<>();
    private final AtomicReference<Optional<Fix>> gpsd = new AtomicReference<>(Optional.empty());
    private final PositionResolver resolver = new PositionResolver(settings, () -> client.get(), () -> gpsd.get(), messages::add);

    private void gpsdAt(double lat, double lon) {
        gpsd.set(Optional.of(new Fix(lat, lon)));
    }

    private void clientAt(double lat, double lon) {
        client.set(Optional.of(new Fix(lat, lon)));
    }

    @Test
    void clientFixWins() {
        settings.setPin(27.0, -82.0);
        clientAt(28.0, -81.0);
        assertEquals(List.of(new Area("client", 28.0, -81.0, 150.0)), resolver.areas());
    }

    @Test
    void fallsBackToPinWhenClientHasNoFix() {
        settings.setPin(27.0, -82.0);
        assertEquals(List.of(new Area("pinned", 27.0, -82.0, 150.0)), resolver.areas());
    }

    @Test
    void emptyWhenNothing() {
        assertEquals(List.of(), resolver.areas());
        assertEquals("No position: client has no fix and no spot is pinned", resolver.describe());
    }

    @Test
    void pinnedModeIgnoresClient() {
        settings.setMode(PositionMode.PINNED);
        clientAt(28.0, -81.0);
        assertEquals(List.of(), resolver.areas(), "pinned mode with no pin has nothing, even with a client fix");
        assertEquals("No position: no spot is pinned", resolver.describe());
        settings.setPin(27.0, -82.0);
        assertEquals(List.of(new Area("pinned", 27.0, -82.0, 150.0)), resolver.areas());
    }

    @Test
    void onChangeFiresOncePerSwitch() {
        settings.setPin(27.0, -82.0);
        clientAt(28.0, -81.0);
        resolver.areas();
        resolver.areas();
        client.set(Optional.empty());
        resolver.areas();
        resolver.areas();
        clientAt(28.1, -81.1);
        resolver.areas();
        resolver.areas();
        assertEquals(List.of("Using the client location", "Using the pinned spot: client has no fix",
                "Using the client location"), messages);
    }

    @Test
    void saysWhenThereIsNothingToUse() {
        resolver.areas();
        resolver.areas();
        assertEquals(List.of("No position: client has no fix and no spot is pinned"), messages);
    }

    @Test
    void radiusFromSettings() {
        clientAt(28.0, -81.0);
        settings.setRadiusKm(40);
        assertEquals(40.0, resolver.areas().get(0).radiusKm());
        settings.setRadiusKm(60);
        assertEquals(60.0, resolver.areas().get(0).radiusKm());
    }

    @Test
    void describeNamesTheActiveSource() {
        settings.setPin(28.0, -81.0);
        assertEquals("Pinned spot 28.00, -81.00 (150 km): client has no fix", resolver.describe());
        clientAt(27.9506, -82.4572);
        assertEquals("Client location 27.95, -82.46 (150 km)", resolver.describe());
        settings.setMode(PositionMode.PINNED);
        settings.setRadiusKm(12.5);
        assertEquals("Pinned spot 28.00, -81.00 (12.5 km)", resolver.describe());
    }

    @Test
    void smallGpsJitterKeepsTheVeryAreaSoFeedsAreNotRestarted() {
        clientAt(27.9506, -82.4572);
        Area first = resolver.areas().get(0);
        clientAt(27.950612, -82.457188); // about a metre of drift
        assertEquals(first, resolver.areas().get(0), "equal Area, so an in-flight poll is not thrown away");
        assertEquals(List.of(first), resolver.areas());
    }

    @Test
    void realMovementUpdatesTheArea() {
        clientAt(27.9506, -82.4572);
        Area first = resolver.areas().get(0);
        clientAt(28.1506, -82.4572); // about 22 km north, over the 7.5 km threshold for a 150 km radius
        Area moved = resolver.areas().get(0);
        assertNotEquals(first, moved);
        assertEquals(28.1506, moved.lat());
    }

    @Test
    void slowDriftIsMeasuredFromTheAreaInUseNotFromTheLastFix() {
        clientAt(27.0, -82.0);
        Area start = resolver.areas().get(0);
        clientAt(27.027, -82.0); // 3 km
        assertEquals(start, resolver.areas().get(0));
        clientAt(27.054, -82.0); // 6 km
        assertEquals(start, resolver.areas().get(0));
        clientAt(27.081, -82.0); // 9 km from where the area is, over the 7.5 km threshold
        assertEquals(27.081, resolver.areas().get(0).lat());
    }

    @Test
    void smallRadiusMeansASmallerThreshold() {
        settings.setRadiusKm(2);
        clientAt(27.0, -82.0);
        resolver.areas();
        clientAt(27.0045, -82.0); // 0.5 km, over the 0.25 km floor
        assertEquals(27.0045, resolver.areas().get(0).lat());
    }

    @Test
    void returningToTheClientAfterAPinStartsFresh() {
        clientAt(27.0, -82.0);
        resolver.areas();
        settings.setMode(PositionMode.PINNED);
        settings.setPin(30.0, -85.0);
        resolver.areas();
        settings.setMode(PositionMode.CLIENT);
        clientAt(27.0001, -82.0001);
        assertEquals(27.0001, resolver.areas().get(0).lat(), "no stale anchor from before the pin");
    }

    @Test
    void aBrokenClientSourceCountsAsNoFix() {
        PositionResolver broken = new PositionResolver(settings, () -> {
            throw new IllegalStateException("provider gone");
        }, Optional::empty, messages::add);
        settings.setPin(27.0, -82.0);
        assertEquals("pinned", broken.areas().get(0).name());
    }

    @Test
    void aFailingMessageCallbackDoesNotBreakResolution() {
        PositionResolver r = new PositionResolver(settings, () -> client.get(), Optional::empty, m -> {
            throw new IllegalStateException("ui gone");
        });
        clientAt(28.0, -81.0);
        assertTrue(r.areas().size() == 1);
    }

    @Test
    void gpsdModeFollowsGpsdAndIgnoresTheClient() {
        settings.setMode(PositionMode.GPSD);
        clientAt(28.0, -81.0);
        gpsdAt(27.0, -82.0);
        assertEquals(List.of(new Area("gpsd", 27.0, -82.0, 150.0)), resolver.areas());
        assertEquals("gpsd 27.00, -82.00 (150 km)", resolver.describe());
        assertEquals(List.of("Using gpsd"), messages);
    }

    @Test
    void gpsdJitterKeepsTheSameArea() {
        settings.setMode(PositionMode.GPSD);
        gpsdAt(27.0, -82.0);
        Area first = resolver.areas().get(0);
        gpsdAt(27.00001, -82.00001);
        assertEquals(first, resolver.areas().get(0));
        gpsdAt(27.5, -82.0);
        assertNotEquals(first, resolver.areas().get(0));
    }

    @Test
    void gpsdWithoutAFixFallsBackToThePin() {
        settings.setMode(PositionMode.GPSD);
        settings.setPin(26.0, -81.0);
        assertEquals(List.of(new Area("pinned", 26.0, -81.0, 150.0)), resolver.areas());
        assertEquals("Pinned spot 26.00, -81.00 (150 km): gpsd has no fix", resolver.describe());
        assertEquals(List.of("Using the pinned spot: gpsd has no fix"), messages);
    }

    @Test
    void gpsdWithoutAFixOrAPinHasNoPosition() {
        settings.setMode(PositionMode.GPSD);
        assertEquals(List.of(), resolver.areas());
        assertEquals("No position: gpsd has no fix and no spot is pinned", resolver.describe());
    }

    @Test
    void aBrokenGpsdSourceCountsAsNoFix() {
        PositionResolver broken = new PositionResolver(settings, Optional::empty, () -> {
            throw new IllegalStateException("socket gone");
        }, messages::add);
        settings.setMode(PositionMode.GPSD);
        settings.setPin(27.0, -82.0);
        assertEquals("pinned", broken.areas().get(0).name());
    }

    private final AtomicReference<Optional<Follow.Target>> target = new AtomicReference<>(Optional.empty());
    private final PositionResolver following = new PositionResolver(settings, () -> client.get(), () -> gpsd.get(),
            messages::add, () -> target.get());

    private void targetAt(double lat, double lon, long quietMinutes) {
        target.set(Optional.of(new Follow.Target("N12345", new Fix(lat, lon), java.time.Duration.ofMinutes(quietMinutes))));
    }

    @Test
    void aFollowedTargetBeatsEveryMode() {
        settings.setPin(27.0, -82.0);
        clientAt(28.0, -81.0);
        gpsdAt(29.0, -80.0);
        targetAt(30.0, -85.0, 0);
        for (PositionMode mode : PositionMode.values()) {
            settings.setMode(mode);
            assertEquals(List.of(new Area("followed", 30.0, -85.0, 150.0)), following.areas(), mode.name());
        }
        assertEquals("Following N12345 30.00, -85.00 (150 km)", following.describe());
    }

    @Test
    void theAreaMovesWithTheTargetButNotForJitter() {
        targetAt(30.0, -85.0, 0);
        following.areas();
        targetAt(30.01, -85.0, 0); // 1 km, under 5% of 150 km
        assertEquals(30.0, following.areas().get(0).lat());
        targetAt(31.0, -85.0, 0);
        assertEquals(31.0, following.areas().get(0).lat());
    }

    @Test
    void stoppingGoesBackToTheChosenMode() {
        clientAt(28.0, -81.0);
        targetAt(30.0, -85.0, 0);
        following.areas();
        target.set(Optional.empty());
        assertEquals(List.of(new Area("client", 28.0, -81.0, 150.0)), following.areas());
        assertEquals(List.of("Following the picked item", "Using the client location"), messages);
    }

    @Test
    void aQuietTargetSaysHowLongAgoItReported() {
        targetAt(30.0, -85.0, 1);
        assertEquals("Following N12345 30.00, -85.00 (150 km)", following.describe());
        targetAt(30.0, -85.0, 7);
        assertEquals("Following N12345 30.00, -85.00 (150 km): last report 7 min ago", following.describe());
    }
}
