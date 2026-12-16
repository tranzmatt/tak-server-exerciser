package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class SettingsTest {
    private static void assertDefaults(Settings s) {
        assertTrue(s.localOutput());
        assertTrue(s.serverOutput());
        assertEquals(PositionMode.CLIENT, s.mode());
        assertNull(s.pinLat());
        assertNull(s.pinLon());
        assertEquals(150.0, s.radiusKm());
        assertEquals(Set.of("adsb", "usgs", "nws", "nws_obs", "eonet"), s.enabledFeeds()); // keyless feeds only
        assertEquals(50.0, s.sendRate());
    }

    @Test
    void defaults() {
        assertDefaults(new Settings());
    }

    @Test
    void settingsRoundTrip() {
        Settings s = new Settings();
        s.setLocalOutput(false);
        s.setServerOutput(false);
        s.setMode(PositionMode.PINNED);
        s.setPin(27.9506, -82.4572);
        s.setRadiusKm(42.5);
        s.setEnabledFeeds(List.of("eonet"));
        s.setSendRate(12.5);
        Settings back = Settings.fromJson(s.toJson());
        assertEquals(false, back.localOutput());
        assertEquals(false, back.serverOutput());
        assertEquals(PositionMode.PINNED, back.mode());
        assertEquals(27.9506, back.pinLat());
        assertEquals(-82.4572, back.pinLon());
        assertEquals(42.5, back.radiusKm());
        assertEquals(Set.of("eonet"), back.enabledFeeds());
        assertEquals(12.5, back.sendRate());
        assertEquals(s.toJson(), back.toJson(), "stable text");
    }

    @Test
    void settingsFromGarbageGivesDefaults() {
        for (String bad : new String[] {null, "", "   ", "not json", "{", "[1,2]", "42", "\"x\"", "null"}) {
            assertDefaults(Settings.fromJson(bad));
        }
    }

    @Test
    void unknownKeysAndWrongTypesAreIgnored() {
        Settings s = Settings.fromJson("{\"futureThing\":{\"a\":1},\"localOutput\":\"yes\",\"radiusKm\":\"far\","
                + "\"mode\":\"TELEPORT\",\"enabledFeeds\":\"adsb\",\"sendRate\":null,\"serverOutput\":false}");
        assertTrue(s.localOutput(), "a string is not a boolean, so the default stays");
        assertEquals(false, s.serverOutput(), "valid keys beside bad ones still apply");
        assertEquals(150.0, s.radiusKm());
        assertEquals(PositionMode.CLIENT, s.mode());
        assertEquals(Set.of("adsb", "usgs", "nws", "nws_obs", "eonet"), s.enabledFeeds()); // keyless feeds only
        assertEquals(50.0, s.sendRate());
    }

    @Test
    void settingsRejectsBadLatLon() {
        Settings badLat = Settings.fromJson("{\"pinLat\":91,\"pinLon\":10}");
        assertNull(badLat.pinLat());
        assertNull(badLat.pinLon());
        Settings badLon = Settings.fromJson("{\"pinLat\":10,\"pinLon\":-181}");
        assertNull(badLon.pinLat());
        assertNull(badLon.pinLon());
        Settings half = Settings.fromJson("{\"pinLat\":10}");
        assertNull(half.pinLat(), "a pin needs both halves");
        Settings text = Settings.fromJson("{\"pinLat\":\"10\",\"pinLon\":\"20\"}");
        assertNull(text.pinLat());
        Settings good = Settings.fromJson("{\"pinLat\":10,\"pinLon\":-20.5}");
        assertEquals(10.0, good.pinLat());
        assertEquals(-20.5, good.pinLon());
    }

    @Test
    void radiusIsClamped() {
        assertEquals(2000.0, Settings.fromJson("{\"radiusKm\":5000}").radiusKm());
        assertEquals(1.0, Settings.fromJson("{\"radiusKm\":0}").radiusKm());
        assertEquals(1.0, Settings.fromJson("{\"radiusKm\":-30}").radiusKm());
        Settings s = new Settings();
        s.setRadiusKm(99999);
        assertEquals(2000.0, s.radiusKm());
        s.setRadiusKm(0.2);
        assertEquals(1.0, s.radiusKm());
        assertThrows(IllegalArgumentException.class, () -> s.setRadiusKm(Double.NaN));
    }

    @Test
    void enabledFeedsKeepOnlyKnownNamesAndMayBeEmpty() {
        assertEquals(Set.of("adsb"), Settings.fromJson("{\"enabledFeeds\":[\"adsb\",\"bogus\",7]}").enabledFeeds());
        assertEquals(Set.of(), Settings.fromJson("{\"enabledFeeds\":[]}").enabledFeeds(), "the user may switch everything off");
        Settings s = new Settings();
        s.setEnabledFeeds(List.of("eonet", "nope"));
        assertEquals(Set.of("eonet"), s.enabledFeeds());
    }

    @Test
    void sendRateMustBeSensible() {
        assertEquals(50.0, Settings.fromJson("{\"sendRate\":0}").sendRate());
        assertEquals(50.0, Settings.fromJson("{\"sendRate\":-4}").sendRate());
        assertEquals(50.0, Settings.fromJson("{\"sendRate\":100000}").sendRate());
        assertEquals(10.0, Settings.fromJson("{\"sendRate\":10}").sendRate());
        assertThrows(IllegalArgumentException.class, () -> new Settings().setSendRate(0));
    }

    @Test
    void setPinValidatesAndClearPinClears() {
        Settings s = new Settings();
        assertThrows(IllegalArgumentException.class, () -> s.setPin(91, 0));
        assertNull(s.pinLat(), "a rejected pin changes nothing");
        s.setPin(10, 20);
        assertEquals(new Fix(10, 20), s.pin().orElseThrow());
        s.clearPin();
        assertTrue(s.pin().isEmpty());
    }

    @Test
    void toJsonIsPlainJsonWithNoSecrets() {
        Object parsed = Json.parse(new Settings().toJson());
        assertTrue(parsed instanceof Map);
        String text = new Settings().toJson().toLowerCase();
        // "keysFile" is a path setting; what must never appear is a key name, a key value or a credential word
        for (String forbidden : java.util.List.of("password", "secret", "token", "api_key", "map_key", "tomtom", "aisstream")) {
            assertTrue(!text.contains(forbidden), forbidden + " in " + text);
        }
    }

    @Test
    void applyCopiesEveryChoiceIntoTheLiveObject() {
        Settings live = new Settings();
        Settings loaded = new Settings();
        loaded.setLocalOutput(false);
        loaded.setServerOutput(false);
        loaded.setMode(PositionMode.PINNED);
        loaded.setPin(10, 20);
        loaded.setRadiusKm(33);
        loaded.setEnabledFeeds(List.of("eonet"));
        loaded.setSendRate(7);
        live.apply(loaded);
        assertEquals(loaded.toJson(), live.toJson());
        live.apply(new Settings());
        assertDefaults(live);
    }

    @Test
    void gpsdDefaultsToTheLocalMachine() {
        Settings s = new Settings();
        assertEquals("127.0.0.1", s.gpsdHost());
        assertEquals(2947, s.gpsdPort());
    }

    @Test
    void gpsdChoiceSurvivesAJsonRoundTrip() {
        Settings s = new Settings();
        s.setGpsd("gps.example.net", 2948);
        s.setMode(PositionMode.GPSD);
        Settings back = Settings.fromJson(s.toJson());
        assertEquals("gps.example.net", back.gpsdHost());
        assertEquals(2948, back.gpsdPort());
        assertEquals(PositionMode.GPSD, back.mode());
    }

    @Test
    void anInvalidGpsdChoiceIsRejectedAndChangesNothing() {
        Settings s = new Settings();
        s.setGpsd("gps.example.net", 2948);
        for (Object[] bad : new Object[][] {{"", 2947}, {"   ", 2947}, {"a b", 2947}, {"h", 0}, {"h", 70000}, {null, 2947}}) {
            assertThrows(IllegalArgumentException.class, () -> s.setGpsd((String) bad[0], (Integer) bad[1]));
        }
        assertThrows(IllegalArgumentException.class, () -> s.setGpsd("h".repeat(254), 2947));
        assertEquals("gps.example.net", s.gpsdHost());
        assertEquals(2948, s.gpsdPort());
    }

    @Test
    void invalidStoredGpsdValuesAreIgnoredOneByOne() {
        Settings s = Settings.fromJson("{\"gpsdHost\":\"ok.example\",\"gpsdPort\":99999}");
        assertEquals("ok.example", s.gpsdHost());
        assertEquals(2947, s.gpsdPort());
        Settings t = Settings.fromJson("{\"gpsdHost\":\"a b\",\"gpsdPort\":2950}");
        assertEquals("127.0.0.1", t.gpsdHost());
        assertEquals(2950, t.gpsdPort());
    }

    @Test
    void applyCopiesTheGpsdChoice() {
        Settings other = new Settings();
        other.setGpsd("far.example", 3000);
        Settings mine = new Settings();
        mine.apply(other);
        assertEquals("far.example", mine.gpsdHost());
        assertEquals(3000, mine.gpsdPort());
    }

    @Test
    void aFreshInstallTicksOnlyTheFeedsThatNeedNoKey() {
        assertEquals(java.util.Set.of("adsb", "usgs", "nws", "nws_obs", "eonet"), new Settings().enabledFeeds());
    }

    @Test
    void aSavedChoiceOfKeyedFeedsIsKeptAndAnOldFileWithoutThemLeavesThemOff() {
        Settings s = new Settings();
        s.setEnabledFeeds(java.util.Set.of("adsb", "traffic", "firms", "ais"));
        assertEquals(java.util.Set.of("adsb", "traffic", "firms", "ais"), Settings.fromJson(s.toJson()).enabledFeeds());
        assertEquals(java.util.Set.of("adsb", "eonet"),
                Settings.fromJson("{\"enabledFeeds\":[\"adsb\",\"eonet\"]}").enabledFeeds());
    }
}
