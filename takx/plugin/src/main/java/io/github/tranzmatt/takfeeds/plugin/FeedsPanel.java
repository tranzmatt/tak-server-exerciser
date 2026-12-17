package io.github.tranzmatt.takfeeds.plugin;

import io.github.tranzmatt.takfeeds.core.FeedController;
import io.github.tranzmatt.takfeeds.core.FeedStatus;
import io.github.tranzmatt.takfeeds.core.Feeds;
import io.github.tranzmatt.takfeeds.core.Fix;
import io.github.tranzmatt.takfeeds.core.Fmt;
import io.github.tranzmatt.takfeeds.core.KeyNames;
import io.github.tranzmatt.takfeeds.core.KeyResolver;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.function.Supplier;
import java.util.concurrent.Executors;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.ButtonGroup;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JPasswordField;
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
     * after the pin, radius or position mode changes. {@code gpsdStatus} gives the one-line gpsd state to show (it
     * must not block); {@code gpsdChanged} runs, off the event thread, after the position mode or the gpsd host or
     * port changes, so gpsd can be started, restarted or stopped. {@code keysChanged} runs, off the event thread,
     * after the user sets or clears a typed key or changes the custom-only or remember choice (never when settings
     * are merely loaded), so the plugin can save or delete the remembered keys. {@code follow} waits for a click on
     * the item to follow (null if that cannot be done), {@code cancelFollow} abandons the wait and
     * {@code stopFollow} stops following.
     */
    record Hooks(Runnable pick, Runnable cancelPick, Runnable pinStateChanged, Supplier<String> gpsdStatus,
            Runnable gpsdChanged, Runnable keysChanged, Runnable follow, Runnable cancelFollow, Runnable stopFollow) {}

    private static final class Row {
        final JCheckBox box;
        final JLabel state = new JLabel("-");
        final JLabel sent = new JLabel("0");
        final JLabel note = new JLabel(" ");

        Row(String name) {
            box = new JCheckBox(name);
        }
    }

    /** Red used for real errors only. */
    static final Color ERROR_COLOR = new Color(180, 30, 30);

    private volatile Map<String, FeedStatus> lastStatus = Map.of();
    private final Settings settings;
    private final FeedController controller;
    private final PositionResolver position;
    private final KeyResolver keys;
    private final Hooks hooks;
    private String pickPrompt;
    private String followPrompt;
    private boolean following;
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
    final JRadioButton gpsdMode = new JRadioButton("gpsd");
    final JTextField gpsdHostField = new JTextField(10);
    final JTextField gpsdPortField = new JTextField(4);
    final JLabel gpsdStatusLine = new JLabel(" ");
    final JTextField keysFileField = new JTextField(14);
    private final Map<String, JLabel> keyLabels = new LinkedHashMap<>();
    private final Map<String, JPasswordField> keyFields = new LinkedHashMap<>();
    private final char defaultEcho = new JPasswordField().getEchoChar();
    private final Map<String, JButton> keyApplyButtons = new LinkedHashMap<>();
    private final Map<String, JButton> keyClearButtons = new LinkedHashMap<>();
    final JCheckBox customOnlyBox = new JCheckBox("<html>Use my custom keys instead<br>of the environment and file</html>");
    final JCheckBox rememberBox = new JCheckBox("<html>Remember custom keys on<br>this computer</html>");
    final JLabel keyMessage = new JLabel(" ");
    final JCheckBox showKeysBox = new JCheckBox("Show typed keys");
    final JTextField latField = new JTextField(9);
    final JTextField lonField = new JTextField(9);
    final JButton pickButton = new JButton("Pick on map");
    final JButton followButton = new JButton("Follow item");
    final JButton clearButton = new JButton("Clear");
    final JButton applyPinButton = new JButton("Apply");
    final JButton applyGpsdButton = new JButton("Apply");
    final JButton applyKeysButton = new JButton("Apply");
    final JSpinner radius = new JSpinner(new SpinnerNumberModel(Settings.DEFAULT_RADIUS_KM, Settings.MIN_RADIUS_KM,
            Settings.MAX_RADIUS_KM, 10.0));
    final JLabel positionLine = new JLabel(" ");

    FeedsPanel(Settings settings, FeedController controller, PositionResolver position, KeyResolver keys, Hooks hooks) {
        this.settings = settings;
        this.controller = controller;
        this.position = position;
        this.keys = keys;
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
        group.add(gpsdMode);
        group.add(pinnedMode);
        JPanel modes = flow();
        modes.add(clientMode);
        modes.add(pinnedMode);
        where.add(modes);
        JPanel gpsdRow = flow();
        gpsdRow.add(gpsdMode);
        gpsdRow.add(gpsdHostField);
        gpsdRow.add(new JLabel(":"));
        gpsdRow.add(gpsdPortField);
        where.add(gpsdRow);
        JPanel gpsdApplyRow = flow();
        gpsdApplyRow.add(applyGpsdButton);
        where.add(gpsdApplyRow);
        where.add(gpsdStatusLine);
        JPanel coords = flow();
        coords.add(new JLabel("Lat"));
        coords.add(latField);
        coords.add(new JLabel("Lon"));
        coords.add(lonField);
        where.add(coords);
        JPanel buttons = flow();
        buttons.add(applyPinButton);
        buttons.add(pickButton);
        buttons.add(clearButton);
        where.add(buttons);
        JPanel followRow = flow();
        followRow.add(followButton);
        where.add(followRow);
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
            feedsPanel.add(row.note, c);
            row.box.addActionListener(e -> feedToggled(name, row.box.isSelected()));
        }
        add(feedsPanel);

        JPanel keysPanel = titled("API keys");
        keysPanel.add(new JLabel("Typed here, then environment, then file:"));
        JPanel fileRow = flow();
        fileRow.add(keysFileField);
        fileRow.add(applyKeysButton);
        keysPanel.add(fileRow);
        customOnlyBox.setAlignmentX(LEFT_ALIGNMENT);
        customOnlyBox.setToolTipText("Ignore the environment and the keys file for every key");
        keysPanel.add(customOnlyBox);
        rememberBox.setAlignmentX(LEFT_ALIGNMENT);
        rememberBox.setToolTipText("Saved in ~/.tak-feeds/custom-keys, readable only by you. Off by default: typed keys are then forgotten when TAKX closes.");
        keysPanel.add(rememberBox);
        showKeysBox.setAlignmentX(LEFT_ALIGNMENT);
        showKeysBox.setToolTipText("Show the keys you typed so you can check or edit them. Keys from the environment or the keys file are never shown. Not saved.");
        keysPanel.add(showKeysBox);
        for (String name : KeyNames.ALL) {
            JLabel label = new JLabel(" ");
            keyLabels.put(name, label);
            label.setAlignmentX(LEFT_ALIGNMENT);
            keysPanel.add(label);
            JPasswordField field = new JPasswordField(10);
            JButton apply = new JButton("Apply");
            JButton clear = new JButton("Clear");
            keyFields.put(name, field);
            keyApplyButtons.put(name, apply);
            keyClearButtons.put(name, clear);
            field.setToolTipText("Type a key for " + displayName(name) + " and press Apply");
            field.addActionListener(e -> applyKey(name));
            apply.addActionListener(e -> applyKey(name));
            clear.setToolTipText("Forget the typed key");
            clear.addActionListener(e -> clearKey(name));
            JPanel row = flow();
            row.add(field);
            row.add(apply);
            row.add(clear);
            keysPanel.add(row);
        }
        keyMessage.setForeground(ERROR_COLOR);
        keyMessage.setAlignmentX(LEFT_ALIGNMENT);
        keysPanel.add(keyMessage);
        add(keysPanel);
        add(javax.swing.Box.createVerticalGlue());
        customOnlyBox.addActionListener(e -> keyOptionsChanged());
        showKeysBox.addActionListener(e -> showKeysChanged());
        rememberBox.addActionListener(e -> keyOptionsChanged());
        keysFileField.addActionListener(e -> applyKeysFile());
        applyKeysButton.setToolTipText("Use this keys file");
        applyKeysButton.addActionListener(e -> applyKeysFile());
        applyGpsdButton.setToolTipText("Use this gpsd host and port");
        applyGpsdButton.addActionListener(e -> applyGpsd());
        applyPinButton.setToolTipText("Pin the latitude and longitude typed above");
        applyPinButton.addActionListener(e -> applyPin());
        keysFileField.addFocusListener(new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                applyKeysFile();
            }
        });

        pickButton.setEnabled(hooks.pick() != null);
        pickButton.addActionListener(e -> {
            if (pickPrompt != null) {
                if (hooks.cancelPick() != null) {
                    hooks.cancelPick().run();
                }
            } else if (hooks.pick() != null) {
                if (followPrompt != null) {
                    run(hooks.cancelFollow());
                }
                hooks.pick().run();
            }
        });
        followButton.setEnabled(hooks.follow() != null);
        followButton.addActionListener(e -> {
            if (followPrompt != null) {
                run(hooks.cancelFollow());
            } else if (following) {
                run(hooks.stopFollow());
            } else {
                if (pickPrompt != null) {
                    run(hooks.cancelPick());
                }
                run(hooks.follow());
            }
        });
        clearButton.addActionListener(e -> clearPin());
        startStop.addActionListener(e -> toggleRunning());
        showLocal.addActionListener(e -> outputToggled("local", showLocal.isSelected()));
        sendServer.addActionListener(e -> outputToggled("server", sendServer.isSelected()));
        clientMode.addActionListener(e -> modeChosen(PositionMode.CLIENT));
        pinnedMode.addActionListener(e -> modeChosen(PositionMode.PINNED));
        gpsdMode.addActionListener(e -> modeChosen(PositionMode.GPSD));
        DocumentListener recolorGpsd = new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                recolorGpsdFields();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                recolorGpsdFields();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                recolorGpsdFields();
            }
        };
        gpsdHostField.getDocument().addDocumentListener(recolorGpsd);
        gpsdPortField.getDocument().addDocumentListener(recolorGpsd);
        gpsdHostField.addActionListener(e -> applyGpsd());
        gpsdPortField.addActionListener(e -> applyGpsd());
        FocusAdapter applyGpsdOnLeave = new FocusAdapter() {
            @Override
            public void focusLost(FocusEvent e) {
                applyGpsd();
            }
        };
        gpsdHostField.addFocusListener(applyGpsdOnLeave);
        gpsdPortField.addFocusListener(applyGpsdOnLeave);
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

    /** A panel that never grows taller than it needs to, so spare height in a tall window is left empty below. */
    @SuppressWarnings("serial") // a UI component that is never serialized
    private static final class Compact extends JPanel {
        Compact(java.awt.LayoutManager layout) {
            super(layout);
        }

        @Override
        public java.awt.Dimension getMaximumSize() {
            return new java.awt.Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }
    }

    private static JPanel flow() {
        JPanel p = new Compact(new FlowLayout(FlowLayout.LEFT, 4, 2));
        p.setAlignmentX(LEFT_ALIGNMENT);
        return p;
    }

    private static JPanel titled(String title) {
        JPanel p = new Compact(null);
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
            (switch (settings.mode()) {
                case PINNED -> pinnedMode;
                case GPSD -> gpsdMode;
                case CLIENT -> clientMode;
            }).setSelected(true);
            gpsdHostField.setText(settings.gpsdHost());
            gpsdPortField.setText(String.valueOf(settings.gpsdPort()));
            keysFileField.setText(settings.keysFile());
            customOnlyBox.setSelected(settings.customKeysOnly());
            rememberBox.setSelected(settings.rememberKeys());
            keysFileField.setBackground(normalFieldColor);
            latField.setText(settings.pinLat() == null ? "" : Fmt.fixed(settings.pinLat(), 6));
            lonField.setText(settings.pinLon() == null ? "" : Fmt.fixed(settings.pinLon(), 6));
            radius.setValue(settings.radiusKm());
            Set<String> enabled = settings.enabledFeeds();
            rows.forEach((name, row) -> row.box.setSelected(enabled.contains(name)));
            recolorFields();
            recolorGpsdFields();
        } finally {
            loading = false;
        }
        refreshPosition();
        pinStateChanged();
        gpsdChanged();
    }

    /** Updates the one-line description of where feeds are looking. */
    void refreshPosition() {
        positionLine.setText(pickPrompt != null ? pickPrompt : followPrompt != null ? followPrompt : position.describe());
    }

    /** Shows (or hides) the "click the map" prompt and turns the pick button into a cancel button. Event thread. */
    void setPicking(boolean picking) {
        pickPrompt = picking ? "Click the map to choose the spot (Esc cancels)" : null;
        pickButton.setText(picking ? "Cancel pick" : "Pick on map");
        refreshPosition();
    }

    /** Shows (or hides) the "click an item" prompt. Event thread. */
    void setFollowPicking(boolean picking) {
        followPrompt = picking ? "Click the item to follow (Esc cancels)" : null;
        labelFollowButton();
        refreshPosition();
    }

    /** Whether an item is being followed, so the button offers to stop. Event thread. */
    void setFollowing(boolean on) {
        following = on;
        labelFollowButton();
        refreshPosition();
    }

    private void labelFollowButton() {
        followButton.setText(followPrompt != null ? "Cancel follow" : following ? "Stop following" : "Follow item");
    }

    /** Choosing where to look in any other way ends following. */
    private void leaveFollow() {
        if (following) {
            run(hooks.stopFollow());
        }
    }

    private static void run(Runnable hook) {
        if (hook != null) {
            hook.run();
        }
    }

    private void pinStateChanged() {
        if (hooks.pinStateChanged() != null) {
            off(hooks.pinStateChanged());
        }
    }

    private void gpsdChanged() {
        if (hooks.gpsdChanged() != null) {
            off(hooks.gpsdChanged());
        }
    }

    private void refreshGpsdStatus() {
        String text = hooks.gpsdStatus() == null ? "" : hooks.gpsdStatus().get();
        if (text == null || text.isBlank()) {
            gpsdStatusLine.setText(" ");
            gpsdStatusLine.setToolTipText(null);
            return;
        }
        gpsdStatusLine.setText(text.length() > 50 ? text.substring(0, 47) + "..." : text);
        gpsdStatusLine.setToolTipText(text);
    }

    private static String displayName(String key) {
        return switch (key) {
            case "TOMTOM_API_KEY" -> "TomTom";
            case "FIRMS_MAP_KEY" -> "FIRMS";
            case "AISSTREAM_API_KEY" -> "AISstream";
            default -> key;
        };
    }

    JPasswordField keyField(String key) {
        return keyFields.get(key);
    }

    JButton applyKeyButton(String key) {
        return keyApplyButtons.get(key);
    }

    JButton clearKeyButton(String key) {
        return keyClearButtons.get(key);
    }

    private void keysChanged(String keyName) {
        if (hooks.keysChanged() != null) {
            off(hooks.keysChanged());
        }
        pollFeedsUsing(keyName);
    }

    /** Polls the feeds that use this key (every keyed feed when {@code keyName} is null) so they notice it at once. */
    private void pollFeedsUsing(String keyName) {
        List<String> names = new ArrayList<>(rows.keySet());
        off(() -> {
            for (String feed : names) {
                String needs;
                try {
                    needs = Feeds.requiredKey(feed);
                } catch (IllegalArgumentException e) {
                    continue;
                }
                if (needs != null && (keyName == null || keyName.equals(needs))) {
                    controller.pollFeed(feed);
                }
            }
        });
    }

    /** Takes the typed key out of the field at once and gives it to the resolver. Blank does nothing. */
    private void applyKey(String name) {
        JPasswordField field = keyFields.get(name);
        char[] typed = field.getPassword();
        boolean shown = showKeysBox.isSelected();
        if (!shown) {
            field.setText("");
        }
        try {
            String value = new String(typed);
            if (value.isBlank()) {
                return;
            }
            keys.setCustom(name, value);
            keyMessage.setText(" ");
        } catch (IllegalArgumentException e) {
            field.setText("");
            keyMessage.setText("Not a valid key: remove control characters");
            return;
        } finally {
            java.util.Arrays.fill(typed, '\0');
        }
        if (shown) {
            field.setText(keys.customValues().getOrDefault(name, ""));
        }
        refreshKeys();
        keysChanged(name);
    }

    /** Fills the boxes with the typed keys (and shows their characters), or empties and masks them again. */
    private void showKeysChanged() {
        boolean show = showKeysBox.isSelected();
        Map<String, String> typed = show ? keys.customValues() : Map.of();
        for (Map.Entry<String, JPasswordField> e : keyFields.entrySet()) {
            JPasswordField f = e.getValue();
            f.setEchoChar(show ? (char) 0 : defaultEcho);
            f.setText(typed.getOrDefault(e.getKey(), ""));
        }
    }

    private void clearKey(String name) {
        keyFields.get(name).setText("");
        keyMessage.setText(" ");
        keys.clearCustom(name);
        refreshKeys();
        keysChanged(name);
    }

    private void keyOptionsChanged() {
        if (loading) {
            return;
        }
        boolean customOnlyChanged = settings.customKeysOnly() != customOnlyBox.isSelected();
        settings.setCustomKeysOnly(customOnlyBox.isSelected());
        settings.setRememberKeys(rememberBox.isSelected());
        refreshKeys();
        if (hooks.keysChanged() != null) {
            off(hooks.keysChanged());
        }
        if (customOnlyChanged) { // only this changes which key a feed sees; "remember" does not
            pollFeedsUsing(null);
        }
    }

    /** What the row for {@code key} says, for example {@code TomTom: environment}. Never the key itself. */
    String keyStatusText(String key) {
        return keyLabels.get(key).getText();
    }

    private void refreshKeys() {
        for (Map.Entry<String, JLabel> e : keyLabels.entrySet()) {
            String where = switch (keys.source(e.getKey())) {
                case CUSTOM -> "custom";
                case ENVIRONMENT -> "environment";
                case FILE -> "keys file";
                case MISSING -> "missing";
            };
            e.getValue().setText(displayName(e.getKey()) + ": " + where);
        }
        renderFeedRows();
    }

    /** Applies the typed keys-file path: blank goes back to the default, a path with a control character is refused. */
    private void applyKeysFile() {
        if (loading) {
            return;
        }
        try {
            settings.setKeysFile(keysFileField.getText());
            keysFileField.setText(settings.keysFile());
            keysFileField.setBackground(normalFieldColor);
        } catch (IllegalArgumentException e) {
            keysFileField.setBackground(INVALID_COLOR);
            return;
        }
        refreshKeys();
        pollFeedsUsing(null);
    }

    private void refreshLive() {
        refreshPosition();
        refreshGpsdStatus();
        refreshKeys();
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
        lastStatus = Map.copyOf(status);
        renderFeedRows();
        refreshLive();
    }

    /** Draws every feed row from the latest status and the keys: state, count, note, and whether it can be ticked. */
    private void renderFeedRows() {
        rows.forEach((name, row) -> {
            FeedStatus s = lastStatus.get(name);
            String needs = missingKeyNote(name);
            boolean hasKey = needs == null;
            // a keyed feed can be switched on only when its key is found; one already on can always be switched off
            row.box.setEnabled(hasKey || row.box.isSelected());
            if (s == null) {
                row.note.setText(needs == null ? " " : needs);
                row.note.setToolTipText(needs);
                row.note.setForeground(row.state.getForeground());
                return;
            }
            row.state.setText(switch (s.state()) {
                case IDLE -> controller.running() ? "ok" : "stopped";
                case POLLING -> "polling";
                case WAITING_FOR_POSITION -> "waiting for position";
                case ERROR -> "error";
                case DISABLED -> "off";
                case NEEDS_KEY -> "needs key";
                case STREAMING -> "streaming";
                case RATE_LIMITED -> "rate limited";
            });
            row.sent.setText(String.valueOf(s.eventsSent()));
            boolean error = s.lastError() != null && s.state() != FeedStatus.State.NEEDS_KEY;
            String text = error ? s.lastError() : needs != null ? needs : s.lastError(); // a reason is not an error
            row.note.setText(text == null ? " " : text.length() > 60 ? text.substring(0, 57) + "..." : text);
            row.note.setToolTipText(text);
            row.note.setForeground(error ? ERROR_COLOR : row.state.getForeground());
        });
    }

    /** "needs TomTom key" when this feed needs a key that no source has, else null. */
    private String missingKeyNote(String feed) {
        String key = Feeds.requiredKey(feed);
        return key != null && keys.source(key) == KeyResolver.Source.MISSING ? "needs " + displayName(key) + " key" : null;
    }

    String noteText(String name) {
        return rows.get(name).note.getText();
    }

    Color noteColor(String name) {
        return rows.get(name).note.getForeground();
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
        renderFeedRows();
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
        leaveFollow();
        settings.setMode(mode);
        refreshPosition();
        off(controller::pollNow);
        pinStateChanged();
        gpsdChanged();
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

    private static boolean validGpsdHost(String host) {
        try {
            new Settings().setGpsd(host, Settings.DEFAULT_GPSD_PORT);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /** The typed port, or -1 if it is not a plain whole number from 1 to 65535. */
    private static int parseGpsdPort(String text) {
        String t = text.strip();
        if (!t.matches("\\d{1,5}")) {
            return -1;
        }
        int port = Integer.parseInt(t);
        return port >= 1 && port <= 65535 ? port : -1;
    }

    private void recolorGpsdFields() {
        gpsdHostField.setBackground(validGpsdHost(gpsdHostField.getText().strip()) ? normalFieldColor : INVALID_COLOR);
        gpsdPortField.setBackground(parseGpsdPort(gpsdPortField.getText()) > 0 ? normalFieldColor : INVALID_COLOR);
    }

    /** Applies the typed gpsd host and port if both are valid; otherwise leaves them alone and shows which is wrong. */
    private void applyGpsd() {
        if (loading) {
            return;
        }
        recolorGpsdFields();
        String host = gpsdHostField.getText().strip();
        int port = parseGpsdPort(gpsdPortField.getText());
        if (!validGpsdHost(host) || port < 0 || (host.equals(settings.gpsdHost()) && port == settings.gpsdPort())) {
            return;
        }
        settings.setGpsd(host, port);
        refreshPosition();
        gpsdChanged();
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
        leaveFollow();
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
        leaveFollow();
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
        gpsdChanged();
    }

    private void clearPin() {
        leaveFollow();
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
        gpsdChanged();
    }

    /** Stops the panel's timer and worker. Call on the event thread when the panel is taken down. */
    void dispose() {
        disposed = true;
        tick.stop();
        actions.shutdownNow();
    }
}
