package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class SecretsTest {
    @Test
    void aRegisteredValueIsMaskedWhereverItAppears() {
        Secrets.register("sec-path-value-1");
        assertEquals("GET https://h/api/***/x failed: ***", Secrets.redact("GET https://h/api/sec-path-value-1/x failed: sec-path-value-1"));
    }

    @Test
    void shortOrMissingValuesAreNotRegistered() {
        Secrets.register("abcde");
        Secrets.register(null);
        Secrets.register("");
        assertEquals("abcde is fine", Secrets.redact("abcde is fine"));
    }

    @Test
    void keyLikeQueryParametersAreMaskedEvenWhenNothingWasRegistered() {
        assertEquals("https://h/p?key=***&x=1", Secrets.redact("https://h/p?key=SOMETHING&x=1"));
        assertEquals("https://h/p?a=1&API_KEY=***", Secrets.redact("https://h/p?a=1&API_KEY=ZZZ"));
        assertEquals("https://h/p?apikey=***", Secrets.redact("https://h/p?apikey=ZZZ"));
        assertEquals("https://h/p?token=*** done", Secrets.redact("https://h/p?token=ZZZ done"));
        assertEquals("https://h/p?access_token=***", Secrets.redact("https://h/p?access_token=ZZZ"));
        assertEquals("https://h/p?other=ZZZ", Secrets.redact("https://h/p?other=ZZZ"));
    }

    @Test
    void nullStaysNull() {
        assertNull(Secrets.redact(null));
    }
}
