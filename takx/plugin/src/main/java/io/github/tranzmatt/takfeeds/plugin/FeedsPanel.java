package io.github.tranzmatt.takfeeds.plugin;

import io.github.tranzmatt.takfeeds.core.FeedController;
import io.github.tranzmatt.takfeeds.core.FeedStatus;
import io.github.tranzmatt.takfeeds.core.Feeds;
import io.github.tranzmatt.takfeeds.core.Fix;
import io.github.tranzmatt.takfeeds.core.Fmt;
import io.github.tranzmatt.takfeeds.core.PositionMode;
import io.github.tranzmatt.takfeeds.core.PositionResolver;
import io.github.tranzmatt.takfeeds.core.Settings;
import java.awt.Color;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JRadioButton;
import javax.swing.JSpinner;
import javax.swing.JTextField;
import javax.swing.SpinnerNumberModel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * The tak-feeds control panel. Uses only the core and Swing (no TAKX types) so it can be tested headlessly.
 * Everything that touches the {@link FeedController} runs off the event thread.
 */
@SuppressWarnings("serial") // a UI component that is never serialized
final class FeedsPanel extends JPanel {
    static final Color INVALID_COLOR = new Color(255, 200, 200);

    /**
     * What the panel asks of the rest of the plugin. {@code pick} starts picking a spot on the map (null if there
     * is no map to pick on); {@code cancelPick} abandons it; {@code pinStateChanged} runs, off the event thread,
     * after the pin, radius or position mode changes.
     */
    record Hooks(Runnable pick, Runnable cancelPick, Runnable pinStateChanged) {}

    private static final class Row {
        final JCheckBox box;
        final JLabel state = new JLabel("-");
        final JLabel sent = new JLabel("0");
        final JLabel error = new JLabel(" ");

        Row(String name) {
            box = new JCheckBox(name);
        }
    }

    private final Settings settings;
    private final FeedController controller;
    private final PositionResolver position;
    private final Hooks hooks;
    private String pickPrompt;
    private final ExecutorService actions = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "tak-feeds-ui");
        t.setDaemon(true);
        return t;
    });
    private final Timer tick = new Timer(1000, e -> refreshLive());
    private final Map<String, Row> rows = new LinkedHashMap<>();
    private final Color normalFieldColor;
    private boolean loading;
    private volatile boolean disposed;

    final JButton startStop = new JButton("Start");
    final JCheckBox showLocal = new JCheckBox("Show on my map");
    final JCheckBox sendServer = new JCheckBox("Send to server");
    final JRadioButton clientMode = new JRadioButton("Client location");
    final JRadioButton pinnedMode = new JRadioButton("Pinned spot");
    final JTextField latField = new JTextField(9);
    final JTextField lonField = new JTextField(9);
    final JButton pickButton = new JButton("Pick on map");
    final JButton clearButton = new JButton("Clear");
    final JSpinner radius = new JSpinner(new SpinnerNumberModel(Settings.DEFAULT_RADIUS_KM, Settings.MIN_RADIUS_KM,
            Settings.MAX_RADIUS_KM, 10.0));
    final JLabel positionLine = new JLabel(" ");

    FeedsPanel(Settings settings, FeedController controller, PositionResolver position, Hooks hooks) {
        this.settings = settings;
        this.controller = controller;
        this.position = position;
        this.hooks = hooks;
        this.normalFieldColor = latField.getBackground();

        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setBorder(BorderFactory.createEmptyBorder(6, 6, 6, 6));

        JPanel top = flow();
        top.add(startStop);
        add(top);

        JPanel outputs = titled("Outputs");
        outputs.add(showLocal);
        outputs.add(sendServer);
        add(outputs);

        JPanel where = titled("Position");
        ButtonGroup group = new ButtonGroup();
        group.add(clientMode);
        group.add(pinnedMode);
        JPanel modes = flow();
        modes.add(clientMode);
        modes.add(pinnedMode);
        where.add(modes);
        JPanel coords = flow();
        coords.add(new JLabel("Lat"));
        coords.add(latField);
        coords.add(new JLabel("Lon"));
        coords.add(lonField);
        where.add(coords);
        JPanel buttons = flow();
        buttons.add(pickButton);
        buttons.add(clearButton);
        where.add(buttons);
        JPanel radiusRow = flow();
        radiusRow.add(new JLabel("Radius km"));
        radiusRow.add(radius);
        where.add(radiusRow);
        where.add(positionLine);
        add(where);

        JPanel feedsPanel = titled("Feeds");
        feedsPanel.setLayout(new GridBagLayout());
        int r = 0;
        for (String name : Feeds.names()) {
            Row row = new Row(name);
            rows.put(name, row);
            GridBagConstraints c = new GridBagConstraints();
            c.gridy = r++;
            c.anchor = GridBagConstraints.WEST;
            c.insets = new Insets(1, 4, 1, 4);
            c.gridx = 0;
            feedsPanel.add(row.box, c);
            c.gridx = 1;
            feedsPanel.add(row.state, c);
            c.gridx = 2;
            feedsPanel.add(row.sent, c);
            c.gridx = 3;
            c.weightx = 1;
            feedsPanel.add(row.error, c);
            row.box.addActionListener(e -> feedToggled(name, row.box.isSelected()));
        }
        add(feedsPanel);

        pickButton.setEnabled(hooks.pick() != null);
        pickButton.addActionListener(e -> {
            if (pickPrompt != null) {
                if (hooks.cancelPick() != null) {
                    hooks.cancelPick().run();
                }
            } else if (hooks.pick() != null) {
                hooks.pick().run();
            }
        });
        clearButton.addActionListener(e -> clearPin());
        startStop.addActionListener(e -> toggleRunning());
        showLocal.addActionListener(e -> outputToggled("local", showLocal.isSelected()));
        sendServer.addActionListener(e -> outputToggled("server", sendServer.isSelected()));
        clientMode.addActionListener(e -> modeChosen(PositionMode.CLIENT));
        pinnedMode.addActionListener(e -> modeChosen(PositionMode.PINNED));
        radius.addChangeListener(e -> radiusChanged());
        DocumentListener recolor = new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                recolorFields();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                recolorFields();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                recolorFields();
            }
        };
        latField.getDocument().addDocumentListener(recolor);
        lonField.getDocument().addDocumentListener(recolor);
        latField.addActionListener(e -> applyPin());
        lonField.addActionListener(e -> applyPin());
        FocusAdapter applyOnLeave = new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                applyPin();
            }
        };
        latField.addFocusListener(applyOnLeave);
        lonField.addFocusListener(applyOnLeave);

        controller.addStatusListener(m -> SwingUtilities.invokeLater(() -> applyStatus(m)));
        loadFromSettings();
        applyStatus(controller.status());
        refreshLive();
        tick.start();
    }

    private static JPanel flow() {
        JPanel p = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        p.setAlignmentX(LEFT_ALIGNMENT);
        return p;
    }

    private static JPanel titled(String title) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setBorder(BorderFactory.createTitledBorder(title));
        p.setAlignmentX(LEFT_ALIGNMENT);
        return p;
    }

    // ---- reading and showing settings ----------------------------------------------------------------------------

    /** Shows what is in the settings (also used after TAKX restores saved settings). Call on the event thread. */
    void loadFromSettings() {
        loading = true;
        try {
            showLocal.setSelected(settings.localOutput());
            sendServer.setSelected(settings.serverOutput());
            (settings.mode() == PositionMode.PINNED ? pinnedMode : clientMode).setSelected(true);
            latField.setText(settings.pinLat() == null ? "" : Fmt.fixed(settings.pinLat(), 6));
            lonField.setText(settings.pinLon() == null ? "" : Fmt.fixed(settings.pinLon(), 6));
            radius.setValue(settings.radiusKm());
            Set<String> enabled = settings.enabledFeeds();
            rows.forEach((name, row) -> row.box.setSelected(enabled.contains(name)));
            recolorFields();
        } finally {
            loading = false;
        }
        refreshPosition();
        pinStateChanged();
    }

    /** Updates the one-line description of where feeds are looking. */
    void refreshPosition() {
        positionLine.setText(pickPrompt != null ? pickPrompt : position.describe());
    }

    /** Shows (or hides) the "click the map" prompt and turns the pick button into a cancel button. Event thread. */
    void setPicking(boolean picking) {
        pickPrompt = picking ? "Click the map to choose the spot (Esc cancels)" : null;
        pickButton.setText(picking ? "Cancel pick" : "Pick on map");
        refreshPosition();
    }

    private void pinStateChanged() {
        if (hooks.pinStateChanged() != null) {
            off(hooks.pinStateChanged());
        }
    }

    private void refreshLive() {
        refreshPosition();
        startStop.setText(controller.running() ? "Stop" : "Start");
    }

    JCheckBox feedBox(String name) {
        return rows.get(name).box;
    }

    String stateText(String name) {
        return rows.get(name).state.getText();
    }

    private void applyStatus(Map<String, FeedStatus> status) {
        if (disposed) {
            return;
        }
        status.forEach((name, s) -> {
            Row row = rows.get(name);
            if (row == null) {
                return;
            }
            row.state.setText(switch (s.state()) {
                case IDLE -> controller.running() ? "ok" : "stopped";
                case POLLING -> "polling";
                case WAITING_FOR_POSITION -> "waiting for position";
                case ERROR -> "error";
                case DISABLED -> "off";
            });
            row.sent.setText(String.valueOf(s.eventsSent()));
            String err = s.lastError();
            row.error.setText(err == null ? " " : err.length() > 60 ? err.substring(0, 57) + "..." : err);
            row.error.setToolTipText(err);
            row.error.setForeground(err == null ? row.state.getForeground() : new Color(180, 30, 30));
        });
        refreshLive();
    }

    // ---- user actions ----------------------------------------------------------------------------------------------

    private void off(Runnable r) {
        try {
            actions.execute(r);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // disposed
        }
    }

    private void toggleRunning() {
        off(() -> {
            if (controller.running()) {
                controller.stop();
            } else {
                controller.start();
            }
            SwingUtilities.invokeLater(this::refreshLive);
        });
    }

    private void outputToggled(String sink, boolean on) {
        if (loading) {
            return;
        }
        if (sink.equals("local")) {
            settings.setLocalOutput(on);
        } else {
            settings.setServerOutput(on);
        }
        off(() -> controller.setSinkEnabled(sink, on));
    }

    private void feedToggled(String name, boolean on) {
        if (loading) {
            return;
        }
        Set<String> now = new LinkedHashSet<>(settings.enabledFeeds());
        if (on) {
            now.add(name);
        } else {
            now.remove(name);
        }
        settings.setEnabledFeeds(now);
        off(() -> {
            try {
                controller.setFeedEnabled(name, on);
            } catch (IllegalArgumentException e) {
                // the controller was built without this feed
            }
        });
    }

    private void modeChosen(PositionMode mode) {
        if (loading) {
            return;
        }
        settings.setMode(mode);
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
    }

    private void radiusChanged() {
        if (loading) {
            return;
        }
        settings.setRadiusKm(((Number) radius.getValue()).doubleValue());
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
    }

    private boolean latOk() {
        return Fix.parse(latField.getText(), "0").isPresent();
    }

    private boolean lonOk() {
        return Fix.parse("0", lonField.getText()).isPresent();
    }

    private void recolorFields() {
        boolean emptyLat = latField.getText().isBlank();
        boolean emptyLon = lonField.getText().isBlank();
        boolean both = emptyLat && emptyLon;
        latField.setBackground(both || latOk() ? normalFieldColor : INVALID_COLOR);
        lonField.setBackground(both || lonOk() ? normalFieldColor : INVALID_COLOR);
    }

    /** Applies typed coordinates if both are valid; otherwise leaves the pin alone and shows which field is wrong. */
    private void applyPin() {
        if (loading) {
            return;
        }
        recolorFields();
        Fix fix = Fix.parse(latField.getText(), lonField.getText()).orElse(null);
        if (fix == null || (settings.pinLat() != null && settings.pinLat() == fix.lat() && settings.pinLon() == fix.lon())) {
            return;
        }
        settings.setPin(fix.lat(), fix.lon());
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
    }

    /** Pins a spot and switches to it; called by the map picker, from any thread. */
    void setPin(double lat, double lon) {
        if (!SwingUtilities.isEventDispatchThread()) {
            SwingUtilities.invokeLater(() -> setPin(lat, lon));
            return;
        }
        settings.setPin(lat, lon);
        settings.setMode(PositionMode.PINNED);
        loading = true;
        try {
            latField.setText(Fmt.fixed(lat, 6));
            lonField.setText(Fmt.fixed(lon, 6));
            pinnedMode.setSelected(true);
        } finally {
            loading = false;
        }
        recolorFields();
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
    }

    private void clearPin() {
        settings.clearPin();
        settings.setMode(PositionMode.CLIENT);
        loading = true;
        try {
            latField.setText("");
            lonField.setText("");
            clientMode.setSelected(true);
        } finally {
            loading = false;
        }
        recolorFields();
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
    }

    /** Stops the panel's timer and worker. Call on the event thread when the panel is taken down. */
    void dispose() {
        disposed = true;
        tick.stop();
        actions.shutdownNow();
    }
}
