package io.github.tranzmatt.takfeeds.plugin;

import gov.nasa.worldwind.WorldWindow;
import gov.nasa.worldwind.event.InputHandler;
import gov.nasa.worldwind.geom.Position;
import gov.takx.api.globe.IGlobeDelegate;
import gov.takx.api.globe.IGlobeManager;
import io.github.tranzmatt.takfeeds.core.AreaBook;
import java.awt.Color;
import java.awt.Component;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.time.Clock;
import javax.swing.BorderFactory;
import javax.swing.JTextArea;
import javax.swing.JWindow;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * Rest the pointer inside a filled area and a small box beside it says what the area is. TAKX itself only
 * reacts to an area's outline. The listeners only watch, so the map behaves as before. Event thread only.
 */
final class AreaHoverBox {
    private static final int PAUSE_MILLIS = 250;
    private static final int WIDTH = 340;
    private static final int OFFSET = 16; // beside the pointer, never under it

    private final IGlobeManager globes;
    private final AreaBook areas;
    private final Clock clock;
    private final Timer pause = new Timer(PAUSE_MILLIS, e -> look());
    private final MouseAdapter mouse = new MouseAdapter() {
        @Override
        public void mouseMoved(MouseEvent e) {
            at = e.getLocationOnScreen();
            pause.restart();
        }

        @Override
        public void mouseDragged(MouseEvent e) {
            hide();
        }

        @Override
        public void mousePressed(MouseEvent e) {
            hide();
        }

        @Override
        public void mouseExited(MouseEvent e) {
            hide();
        }

        @Override
        public void mouseWheelMoved(MouseWheelEvent e) {
            hide();
        }
    };
    private WorldWindow window;
    private InputHandler input;
    private Point at;
    private JWindow box;
    private JTextArea text;

    AreaHoverBox(IGlobeManager globes, AreaBook areas, Clock clock) {
        this.globes = globes;
        this.areas = areas;
        this.clock = clock;
        pause.setRepeats(false);
    }

    /** Listens to the map that is showing now. The map may appear late or be replaced, so call this now and then. */
    void attach() {
        IGlobeDelegate primary = globes.getPrimaryGlobeDelegate();
        WorldWindow ww = primary == null ? null : primary.getWorldWindow();
        if (ww == window || ww == null || ww.getInputHandler() == null) {
            return;
        }
        detach();
        window = ww;
        input = ww.getInputHandler();
        input.addMouseListener(mouse);
        input.addMouseMotionListener(mouse);
        input.addMouseWheelListener(mouse);
    }

    /** Stops listening and takes the box away. */
    void detach() {
        if (input != null) {
            input.removeMouseListener(mouse);
            input.removeMouseMotionListener(mouse);
            input.removeMouseWheelListener(mouse);
        }
        input = null;
        window = null;
        hide();
        if (box != null) {
            box.dispose();
            box = null;
        }
    }

    private void hide() {
        pause.stop();
        if (box != null) {
            box.setVisible(false);
        }
    }

    private void look() {
        Position p = window == null ? null : window.getCurrentPosition();
        String found = p == null ? null
                : areas.describe(p.getLatitude().degrees, p.getLongitude().degrees, clock.instant()).orElse(null);
        if (found == null || at == null || !(window instanceof Component map)) {
            hide();
        } else {
            show(found, map);
        }
    }

    private void show(String words, Component map) {
        if (box == null) {
            text = new JTextArea();
            text.setEditable(false);
            text.setLineWrap(true);
            text.setWrapStyleWord(true);
            text.setBackground(new Color(30, 30, 30));
            text.setForeground(Color.WHITE);
            text.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Color.GRAY), BorderFactory.createEmptyBorder(6, 8, 6, 8)));
            box = new JWindow(SwingUtilities.getWindowAncestor(map));
            box.setType(Window.Type.POPUP);
            box.setFocusableWindowState(false);
            box.add(text);
        }
        text.setText(words);
        text.setSize(WIDTH, Short.MAX_VALUE); // so the preferred height allows for wrapped lines
        box.setSize(WIDTH, text.getPreferredSize().height);
        Rectangle screen = map.getGraphicsConfiguration().getBounds();
        int x = at.x + OFFSET;
        int y = at.y + OFFSET;
        if (x + box.getWidth() > screen.x + screen.width) {
            x = at.x - OFFSET - box.getWidth();
        }
        if (y + box.getHeight() > screen.y + screen.height) {
            y = at.y - OFFSET - box.getHeight();
        }
        box.setLocation(Math.max(screen.x, x), Math.max(screen.y, y));
        box.setVisible(true);
    }
}
