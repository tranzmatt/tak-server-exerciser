package io.github.tranzmatt.takfeeds.plugin;

import gov.nasa.worldwind.WorldWindow;
import gov.nasa.worldwind.event.InputHandler;
import gov.nasa.worldwind.geom.Position;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import io.github.tranzmatt.takfeeds.core.Fix;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;
import javax.swing.SwingUtilities;

/**
 * One-shot "click the map to choose a spot". While armed the pointer is a crosshair and the next left click
 * (not a drag) reports where it landed. The listeners only watch: dragging still pans the map. Always removed
 * again on a pick, on Esc, and on {@link #disarm()}.
 */
final class MapPicker {
    private final IGlobeManager globes;
    private final ClickGesture gesture = new ClickGesture();
    private InputHandler input;
    private WorldWindow window;
    private Component component;
    private Cursor previousCursor;
    private MouseAdapter mouse;
    private KeyAdapter keys;
    private Consumer<Fix> onPick;
    private Runnable onCancel;

    MapPicker(IGlobeManager globes) {
        this.globes = globes;
    }

    /** Starts listening. Returns false if there is no map to pick on. Call on the event thread. */
    synchronized boolean arm(Consumer<Fix> pick, Runnable cancel) {
        disarm();
        IGlobeDelegate primary = globes.getPrimaryGlobeDelegate();
        WorldWindow ww = primary == null ? null : primary.getWorldWindow();
        if (ww == null || ww.getInputHandler() == null) {
            return false;
        }
        window = ww;
        input = ww.getInputHandler();
        onPick = pick;
        onCancel = cancel;
        mouse = new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                gesture.pressed(e.getX(), e.getY(), SwingUtilities.isLeftMouseButton(e));
            }

            @Override
            public void mouseReleased(MouseEvent e) {
                if (gesture.released(e.getX(), e.getY(), SwingUtilities.isLeftMouseButton(e))) {
                    picked();
                }
            }
        };
        keys = new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                    disarm();
                }
            }
        };
        input.addMouseListener(mouse);
        input.addKeyListener(keys);
        if (ww instanceof Component c) {
            component = c;
            previousCursor = c.getCursor();
            c.setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
            c.requestFocusInWindow();
        }
        return true;
    }

    private synchronized void picked() {
        Position p = window == null ? null : window.getCurrentPosition();
        if (p == null) {
            return; // the click was off the globe; stay armed
        }
        Consumer<Fix> deliver = onPick;
        Fix fix;
        try {
            fix = new Fix(p.getLatitude().degrees, p.getLongitude().degrees);
        } catch (IllegalArgumentException e) {
            return;
        }
        release();
        if (deliver != null) {
            deliver.accept(fix);
        }
    }

    /** Stops listening and tells the caller it was cancelled. Does nothing if not armed. */
    synchronized void disarm() {
        if (input == null) {
            return;
        }
        Runnable cancel = onCancel;
        release();
        if (cancel != null) {
            cancel.run();
        }
    }

    private void release() {
        if (input != null) {
            input.removeMouseListener(mouse);
            input.removeKeyListener(keys);
        }
        if (component != null) {
            component.setCursor(previousCursor);
        }
        input = null;
        window = null;
        component = null;
        mouse = null;
        keys = null;
        onPick = null;
        onCancel = null;
    }
}
