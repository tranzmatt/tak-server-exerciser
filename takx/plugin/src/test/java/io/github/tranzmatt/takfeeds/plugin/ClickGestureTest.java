package io.github.tranzmatt.takfeeds.plugin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ClickGestureTest {
    @Test
    void aStillLeftClickIsAClick() {
        ClickGesture g = new ClickGesture();
        g.pressed(100, 100, true);
        assertTrue(g.released(100, 100, true));
        g.pressed(100, 100, true);
        assertTrue(g.released(102, 102, true), "small wobble is still a click");
    }

    @Test
    void aDragIsNotAClick() {
        ClickGesture g = new ClickGesture();
        g.pressed(100, 100, true);
        assertFalse(g.released(110, 100, true));
        g.pressed(100, 100, true);
        assertFalse(g.released(100, 104, true), "4 px or more is a drag");
    }

    @Test
    void otherButtonsAreNeverClicks() {
        ClickGesture g = new ClickGesture();
        g.pressed(5, 5, false);
        assertFalse(g.released(5, 5, false));
    }

    @Test
    void aReleaseWithoutAPressIsNotAClick() {
        assertFalse(new ClickGesture().released(5, 5, true));
    }

    @Test
    void eachPressStartsFresh() {
        ClickGesture g = new ClickGesture();
        g.pressed(0, 0, true);
        assertFalse(g.released(50, 50, true));
        assertFalse(g.released(50, 50, true), "the earlier press is used up");
    }
}
