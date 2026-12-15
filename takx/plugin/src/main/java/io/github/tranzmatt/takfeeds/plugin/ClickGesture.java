package io.github.tranzmatt.takfeeds.plugin;

/** Tells a click from a drag: a left press and release that moved fewer than 4 pixels is a click. */
final class ClickGesture {
    private static final int DRAG_PIXELS = 4;
    private int pressX;
    private int pressY;
    private boolean down;

    void pressed(int x, int y, boolean leftButton) {
        down = leftButton;
        pressX = x;
        pressY = y;
    }

    /** True if this release completes a click. Each press can be completed only once. */
    boolean released(int x, int y, boolean leftButton) {
        boolean wasDown = down;
        down = false;
        return wasDown && leftButton && Math.abs(x - pressX) < DRAG_PIXELS && Math.abs(y - pressY) < DRAG_PIXELS;
    }
}
