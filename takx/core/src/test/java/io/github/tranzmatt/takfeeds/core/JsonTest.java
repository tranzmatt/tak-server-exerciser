package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JsonTest {
    @Test
    void parsesNestedObjectsAndArrays() {
        Object v = Json.parse("{\"a\":[1,2,{\"b\":null}],\"c\":true,\"d\":\"x\"}");
        Map<?, ?> m = assertInstanceOf(Map.class, v);
        List<?> a = assertInstanceOf(List.class, m.get("a"));
        assertEquals(3, a.size());
        assertNull(((Map<?, ?>) a.get(2)).get("b"));
        assertEquals(Boolean.TRUE, m.get("c"));
        assertEquals("x", m.get("d"));
        assertEquals(List.of("a", "c", "d"), List.copyOf(m.keySet()), "insertion order is kept");
    }

    @Test
    void distinguishesLongFromDouble() {
        assertEquals(1L, Json.parse("1"));
        assertEquals(1.0, Json.parse("1.0"));
        assertEquals(1000.0, Json.parse("1e3"));
        assertEquals(-5L, Json.parse("-5"));
    }

    @Test
    void handlesUnicodeAndEscapes() {
        String original = "\u00e9\n\"\\ \u6f22 \ud83d\ude80";
        assertEquals(original, Json.parse(Json.write(original)));
        assertEquals("\u00e9", Json.parse("\"\\u00e9\""));
    }

    @Test
    void rejectsGarbage() {
        for (String bad : new String[] {"{", "", "nope", "[1,]", "{\"a\":}", "[1 2]", "\"unterminated", "1 2"}) {
            assertThrows(IllegalArgumentException.class, () -> Json.parse(bad), bad);
        }
    }

    @Test
    void rejectsHostileDepth() {
        String deep = "[".repeat(5000) + "]".repeat(5000);
        assertThrows(IllegalArgumentException.class, () -> Json.parse(deep));
    }

    @Test
    void parsesRealFixtures() throws Exception {
        Path dir = Path.of(System.getProperty("fixtures.dir"));
        for (String name : new String[] {"adsb.json", "eonet.json"}) {
            Object v = Json.parse(Files.readString(dir.resolve(name), StandardCharsets.UTF_8));
            assertTrue(v instanceof Map, name);
        }
    }

    @Test
    void writeParseRoundTrip() {
        Object v = Json.parse("{\"a\":[1,2.5,\"s\",null,true],\"b\":{\"c\":\"d\"}}");
        assertEquals(v, Json.parse(Json.write(v)));
    }

    @Test
    void numConvertsNumbersOnly() {
        assertEquals(3.0, Json.num(3L));
        assertEquals(2.5, Json.num(2.5));
        assertNull(Json.num("3"));
        assertNull(Json.num(null));
    }
}
