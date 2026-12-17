package io.github.tranzmatt.takfeeds.plugin;

import gov.nasa.worldwind.WorldWindow;
import gov.nasa.worldwind.event.InputHandler;
import gov.tak.api.maps.coords.GeoPoint;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import gov.takx.api.mapobject.IMapObject;
import gov.takx.api.mapobject.IMapObjectSelectListener;
import gov.takx.api.mapobject.IPointMapObject;
import io.github.tranzmatt.takfeeds.core.Fix;
import io.github.tranzmatt.takfeeds.core.Follow;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.util.Optional;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Waits for a click on a map item, then once a second reports its position to {@link Follow} and moves the map to
 * it if it has moved. TAKX's own "Center On" is deliberately not used: it could stay on after following ended and
 * leave the map impossible to pan. All methods are for the event thread.
 */
final class MapFollower {
    private static final Logger LOG = LoggerFactory.getLogger(MapFollower.class);

    private final IGlobeManager globes;
    private final Follow follow;
    private final Timer sample = new Timer(1000, e -> report());
    private IGlobeDelegate armed;
    private IMapObjectSelectListener clicks;
    private InputHandler input;
    private KeyAdapter keys;
    private Component component;
    private Cursor previousCursor;
    private Runnable onCancel;
    private IGlobeDelegate centred;
    private IMapObject target;

    MapFollower(IGlobeManager globes, Follow follow) {
        this.globes = globes;
        this.follow = follow;
    }

    /**
     * Waits for a click on an item with a position. {@code picked} runs once following has started, {@code cancel}
     * if the wait is abandoned. Returns false if there is no map.
     */
    boolean arm(Runnable picked, Runnable cancel) {
        disarm();
        IGlobeDelegate globe = globes.getPrimaryGlobeDelegate();
        if (globe == null) {
            return false;
        }
        armed = globe;
        onCancel = cancel;
        // TAKX may deliver this off the event thread
        clicks = event -> {
            if (event.isLeftClick() && event.hasMapObjects()) {
                SwingUtilities.invokeLater(() -> {
                    for (IMapObject item : event.getMapObjects()) {
                        if (armed != null && item instanceof IPointMapObject && start(item)) {
                            release();
                            picked.run();
                            return;
                        }
                    }
                });
            }
        };
        globe.addSelectListener(clicks);
        WorldWindow window = globe.getWorldWindow();
        if (window != null && window.getInputHandler() != null) {
            input = window.getInputHandler();
            keys = new KeyAdapter() {
                @Override
                public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                        disarm();
                    }
                }
            };
            input.addKeyListener(keys);
        }
        if (window instanceof Component c) {
            component = c;
            previousCursor = c.getCursor();
            c.setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));
            c.requestFocusInWindow();
        }
        return true;
    }

    /** Abandons a wait for a click and tells the caller. Does nothing if not waiting. */
    void disarm() {
        if (armed == null) {
            return;
        }
        Runnable cancel = onCancel;
        release();
        if (cancel != null) {
            cancel.run();
        }
    }

    /** Stops following and lets the map go. */
    void stop() {
        sample.stop();
        follow.stop();
        centred = null;
        target = null;
    }

    private boolean start(IMapObject item) {
        Optional<Fix> at = position(item);
        if (at.isEmpty()) {
            return false;
        }
        stop();
        target = item;
        centred = armed;
        String name = item.getName();
        follow.start(name == null || name.isBlank() ? "item" : name, at.get(), item.getMostRecentCommunicationTime());
        centre();
        sample.start();
        return true;
    }

    private void report() {
        try {
            if (target != null) {
                follow.update(position(target), target.getMostRecentCommunicationTime());
                centre();
            }
        } catch (RuntimeException e) {
            LOG.debug("tak-feeds: could not read the followed item: {}", e.toString());
        }
    }

    private void centre() {
        follow.takeMove().ifPresent(at -> centred.centerOn(new GeoPoint(at.lat(), at.lon()), false));
    }

    private static Optional<Fix> position(IMapObject item) {
        GeoPoint p = item.getLocation();
        return p == null ? Optional.empty() : Fix.fromReceiver(p.getLatitude(), p.getLongitude());
    }

    private void release() {
        if (armed != null) {
            armed.removeSelectListener(clicks);
        }
        if (input != null) {
            input.removeKeyListener(keys);
        }
        if (component != null) {
            component.setCursor(previousCursor);
        }
        armed = null;
        clicks = null;
        input = null;
        keys = null;
        component = null;
        onCancel = null;
    }
}
