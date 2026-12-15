package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

class DevRunTest {
    @Test
    void parsesArguments() {
        DevRun.Args a = DevRun.parse(new String[] {"--lat", "27.9506", "--lon", "-82.4572", "--radius-km", "60",
            "--feeds", "adsb,eonet", "--seconds", "20"});
        assertEquals(27.9506, a.lat());
        assertEquals(-82.4572, a.lon());
        assertEquals(60.0, a.radiusKm());
        assertEquals(List.of("adsb", "eonet"), a.feeds());
        assertEquals(20, a.seconds());
    }

    @Test
    void defaultsAndRejections() {
        DevRun.Args a = DevRun.parse(new String[] {"--lat", "1", "--lon", "2"});
        assertEquals(25.0, a.radiusKm());
        assertEquals(Feeds.names(), a.feeds());
        assertEquals(20, a.seconds());
        assertThrows(IllegalArgumentException.class, () -> DevRun.parse(new String[] {"--lon", "2"}), "lat is required");
        assertThrows(IllegalArgumentException.class, () -> DevRun.parse(new String[] {"--lat", "1", "--lon", "2", "--bogus", "x"}));
        assertThrows(IllegalArgumentException.class, () -> DevRun.parse(new String[] {"--lat", "1", "--lon", "2", "--feeds", "nope"}));
        assertThrows(IllegalArgumentException.class, () -> DevRun.parse(new String[] {"--lat", "abc", "--lon", "2"}));
    }
}
