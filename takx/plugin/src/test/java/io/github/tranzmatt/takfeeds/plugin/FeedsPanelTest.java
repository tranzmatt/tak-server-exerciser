package io.github.tranzmatt.takfeeds.plugin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.tranzmatt.takfeeds.core.Area;
import io.github.tranzmatt.takfeeds.core.ControllerOptions;
import io.github.tranzmatt.takfeeds.core.CotEvent;
import io.github.tranzmatt.takfeeds.core.CotSink;
import io.github.tranzmatt.takfeeds.core.Feed;
import io.github.tranzmatt.takfeeds.core.FeedController;
import io.github.tranzmatt.takfeeds.core.FeedStatus;
import io.github.tranzmatt.takfeeds.core.Fix;
import io.github.tranzmatt.takfeeds.core.KeyLookup;
import io.github.tranzmatt.takfeeds.core.KeyResolver;
import io.github.tranzmatt.takfeeds.core.PositionMode;
import io.github.tranzmatt.takfeeds.core.PositionResolver;
import io.github.tranzmatt.takfeeds.core.Settings;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.swing.SwingUtilities;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(60)
class FeedsPanelTest {
    private static final class CountingFeed implements Feed {
        final String name;
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean tooManyRequests;

        CountingFeed(String name) {
            this.name = name;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Duration defaultInterval() {
            return Duration.ofSeconds(60);
        }

        @Override
        public String description() {
            return name;
        }

        @Override
        public List<CotEvent> fetch(List<Area> areas) throws java.io.IOException {
            calls.incrementAndGet();
            if (tooManyRequests) {
                throw new io.github.tranzmatt.takfeeds.core.RateLimitedException("GET https://x.example returned HTTP 429", null);
            }
            return List.of();
        }
    }

    /** A feed that, like the real keyed ones, cannot run until its key is found. */
    private static final class KeyedFeed implements Feed {
        private final String name;
        private final String keyName;
        private final java.util.function.Supplier<KeyLookup> lookup;
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        KeyedFeed(String name, String keyName, java.util.function.Supplier<KeyLookup> lookup) {
            this.name = name;
            this.keyName = keyName;
            this.lookup = lookup;
        }

        @Override
        public String name() {
            return name;
        }

        @Override
        public Duration defaultInterval() {
            return Duration.ofSeconds(60);
        }

        @Override
        public String description() {
            return name;
        }

        @Override
        public Optional<String> blocker() {
            return lookup.get().get(keyName).isPresent() ? Optional.empty() : Optional.of("needs a " + name + " key");
        }

        @Override
        public List<CotEvent> fetch(List<Area> areas) {
            calls.incrementAndGet();
            return List.of();
        }
    }

        /** A streaming feed that, like AIS, cannot run until its key is found and then holds a session open. */
    private static final class KeyedStream implements io.github.tranzmatt.takfeeds.core.StreamFeed {
        final java.util.concurrent.atomic.AtomicInteger sessions = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.function.Supplier<KeyLookup> lookup;

        KeyedStream(java.util.function.Supplier<KeyLookup> lookup) {
            this.lookup = lookup;
        }

        @Override
        public String name() {
            return "ais";
        }

        @Override
        public String description() {
            return "ais";
        }

        @Override
        public Optional<String> blocker() {
            return lookup.get().get("AISSTREAM_API_KEY").isPresent() ? Optional.empty() : Optional.of("needs an AISstream key");
        }

        @Override
        public void session(io.github.tranzmatt.takfeeds.core.StreamContext ctx) throws Exception {
            sessions.incrementAndGet();
            ctx.connected();
            while (!ctx.stopped()) {
                Thread.sleep(5);
            }
        }
    }

    private Settings settings;
    private KeyedStream ais;
    private KeyedFeed traffic;
    private KeyedFeed firms;
    private CountingFeed adsb;
    private CountingFeed eonet;
    private FeedController controller;
    private PositionResolver position;
    private FeedsPanel panel;
    private final List<String> changes = new CopyOnWriteArrayList<>();
    private final List<String> picks = new CopyOnWriteArrayList<>();
    private final List<String> gpsdChanges = new CopyOnWriteArrayList<>();
    private final List<String> keyChanges = new CopyOnWriteArrayList<>();
    private volatile String gpsdText = "";
    private final List<String> follows = new CopyOnWriteArrayList<>();
    private static final String ENV_VALUE = "env-key-123456";
    private static final String FILE_VALUE = "file-key-123456";
    private final Map<String, String> env = new java.util.HashMap<>();
    private KeyResolver keys;

    @BeforeEach
    void build() throws Exception {
        settings = new Settings();
        // never read the developer's real keys file
        settings.setKeysFile(NO_KEYS_FILE);
        adsb = new CountingFeed("adsb");
        eonet = new CountingFeed("eonet");
        position = new PositionResolver(settings, () -> Optional.of(new Fix(27.95, -82.46)), Optional::empty, m -> { });
        controller = new FeedController(List.of(adsb, eonet, traffic = new KeyedFeed("traffic", "TOMTOM_API_KEY", () -> keys),
                firms = new KeyedFeed("firms", "FIRMS_MAP_KEY", () -> keys), ais = new KeyedStream(() -> keys)), position, Map.of(), ControllerOptions.defaults(), Clock.systemUTC());
        controller.addSink(sink("local"));
        controller.addSink(sink("server"));
        keys = new KeyResolver(settings, env::get);
        SwingUtilities.invokeAndWait(() -> panel = new FeedsPanel(settings, controller, position, keys,
                new FeedsPanel.Hooks(() -> picks.add("pick"), () -> picks.add("cancel"), () -> changes.add("changed"),
                        () -> gpsdText, () -> gpsdChanges.add("gpsd"), () -> keyChanges.add("keys"),
                        () -> follows.add("pick"), () -> follows.add("cancel"), () -> follows.add("stop"))));
        // loading the settings at start-up tells the plugin once, so a restored gpsd choice gets followed
        await(() -> gpsdChanges.size() == 1, "the start-up gpsd sync");
        gpsdChanges.clear();
    }

    @AfterEach
    void tearDown() throws Exception {
        controller.stop();
        SwingUtilities.invokeAndWait(() -> panel.dispose());
    }

    private static CotSink sink(String name) {
        return new CotSink() {
            @Override
            public String name() {
                return name;
            }

            @Override
            public boolean available() {
                return true;
            }

            @Override
            public void send(String xml) {
            }
        };
    }

    private static void edt(Runnable r) throws Exception {
        SwingUtilities.invokeAndWait(r);
    }

    private static void await(BooleanSupplier cond, String what) throws Exception {
        long end = System.nanoTime() + 8_000_000_000L;
        while (!cond.getAsBoolean()) {
            if (System.nanoTime() > end) {
                throw new AssertionError("timed out waiting for " + what);
            }
            Thread.sleep(10);
        }
    }

    @Test
    void choosingGpsdSelectsItAndTellsThePlugin() throws Exception {
        edt(() -> panel.gpsdMode.doClick());
        await(() -> settings.mode() == PositionMode.GPSD, "gpsd mode");
        await(() -> gpsdChanges.size() == 1, "the plugin being told");
    }

    @Test
    void leavingGpsdTellsThePluginSoItCanStopFollowing() throws Exception {
        edt(() -> panel.gpsdMode.doClick());
        await(() -> gpsdChanges.size() == 1, "told about choosing gpsd");
        edt(() -> panel.clientMode.doClick());
        await(() -> gpsdChanges.size() == 2, "told about leaving gpsd");
        edt(() -> panel.gpsdMode.doClick());
        await(() -> gpsdChanges.size() == 3, "told about choosing it again");
        edt(() -> panel.clearButton.doClick());
        await(() -> gpsdChanges.size() == 4, "told when Clear returns to the client location");
    }

    @Test
    void aValidHostAndPortAreApplied() throws Exception {
        edt(() -> {
            panel.gpsdHostField.setText("gps.example.net");
            panel.gpsdPortField.setText("2948");
            panel.gpsdPortField.postActionEvent();
        });
        await(() -> settings.gpsdPort() == 2948 && settings.gpsdHost().equals("gps.example.net"), "gpsd choice stored");
        await(() -> !gpsdChanges.isEmpty(), "the plugin being told");
    }

    @Test
    void anInvalidPortTurnsRedAndChangesNothing() throws Exception {
        for (String bad : new String[] {"0", "abc", "70000", "", "12 3", "-5"}) {
            edt(() -> {
                panel.gpsdPortField.setText(bad);
                panel.gpsdPortField.postActionEvent();
            });
            edt(() -> assertEquals(FeedsPanel.INVALID_COLOR, panel.gpsdPortField.getBackground(), "port '" + bad + "'"));
            assertEquals(2947, settings.gpsdPort());
        }
        Thread.sleep(100);
        assertEquals(List.of(), gpsdChanges);
        edt(() -> {
            panel.gpsdPortField.setText("2947");
            panel.gpsdPortField.postActionEvent();
        });
        edt(() -> assertTrue(!FeedsPanel.INVALID_COLOR.equals(panel.gpsdPortField.getBackground()), "a good port clears the red"));
    }

    @Test
    void anInvalidHostTurnsRedAndChangesNothing() throws Exception {
        for (String bad : new String[] {"", "   ", "a b"}) {
            edt(() -> {
                panel.gpsdHostField.setText(bad);
                panel.gpsdHostField.postActionEvent();
            });
            edt(() -> assertEquals(FeedsPanel.INVALID_COLOR, panel.gpsdHostField.getBackground(), "host '" + bad + "'"));
            assertEquals("127.0.0.1", settings.gpsdHost());
        }
        assertEquals(List.of(), gpsdChanges);
    }

    @Test
    void gpsdModeAndServerAreShownFromRestoredSettings() throws Exception {
        settings.setGpsd("far.example", 3000);
        settings.setMode(PositionMode.GPSD);
        edt(() -> panel.loadFromSettings());
        edt(() -> {
            assertTrue(panel.gpsdMode.isSelected());
            assertEquals("far.example", panel.gpsdHostField.getText());
            assertEquals("3000", panel.gpsdPortField.getText());
        });
    }

    @Test
    void theGpsdStatusIsShownAndLongOnesAreShortenedWithTheFullTextAsATooltip() throws Exception {
        gpsdText = "gpsd 127.0.0.1:2947: fix";
        await(() -> panel.gpsdStatusLine.getText().equals("gpsd 127.0.0.1:2947: fix"), "the status text");
        String longText = "gpsd 192.0.2.10:2947: unreachable: ConnectException: Connection refused by the remote host";
        gpsdText = longText;
        await(() -> panel.gpsdStatusLine.getText().endsWith("..."), "a shortened status");
        assertTrue(panel.gpsdStatusLine.getText().length() <= 50, panel.gpsdStatusLine.getText());
        assertEquals(longText, panel.gpsdStatusLine.getToolTipText());
    }

    @Test
    void eachKeyShowsWhereItWasFound() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("keys", ".txt");
        try {
            java.nio.file.Files.writeString(file, "FIRMS_MAP_KEY=" + FILE_VALUE + "\n");
            env.put("TOMTOM_API_KEY", ENV_VALUE);
            settings.setKeysFile(file.toString());
            await(() -> panel.keyStatusText("TOMTOM_API_KEY").endsWith("environment")
                    && panel.keyStatusText("FIRMS_MAP_KEY").endsWith("keys file")
                    && panel.keyStatusText("AISSTREAM_API_KEY").endsWith("missing"), "the three sources");
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test
    void typingAKeysFileAppliesItAndTheRowsFollow() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("keys", ".txt");
        try {
            java.nio.file.Files.writeString(file, "AISSTREAM_API_KEY=" + FILE_VALUE + "\n");
            edt(() -> {
                panel.keysFileField.setText(file.toString());
                panel.keysFileField.postActionEvent();
            });
            assertEquals(file.toString(), settings.keysFile());
            await(() -> panel.keyStatusText("AISSTREAM_API_KEY").endsWith("keys file"), "the row following the file");
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    @Test
    void aBlankKeysFileGoesBackToTheDefaultAndABadOneIsRefused() throws Exception {
        settings.setKeysFile("/somewhere");
        edt(() -> panel.loadFromSettings());
        edt(() -> {
            panel.keysFileField.setText("   ");
            panel.keysFileField.postActionEvent();
        });
        assertEquals(Settings.DEFAULT_KEYS_FILE, settings.keysFile());
        edt(() -> assertEquals(Settings.DEFAULT_KEYS_FILE, panel.keysFileField.getText()));
        edt(() -> {
            panel.keysFileField.setText("bad\u0007path");
            panel.keysFileField.postActionEvent();
        });
        edt(() -> assertEquals(FeedsPanel.INVALID_COLOR, panel.keysFileField.getBackground()));
        assertEquals(Settings.DEFAULT_KEYS_FILE, settings.keysFile());
    }

    @Test
    void noKeyValueAppearsAnywhereInThePanel() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("keys", ".txt");
        try {
            java.nio.file.Files.writeString(file, "FIRMS_MAP_KEY=" + FILE_VALUE + "\n");
            env.put("TOMTOM_API_KEY", ENV_VALUE);
            settings.setKeysFile(file.toString());
            keys.get("TOMTOM_API_KEY");
            keys.get("FIRMS_MAP_KEY");
            await(() -> panel.keyStatusText("FIRMS_MAP_KEY").endsWith("keys file"), "the rows to refresh");
            StringBuilder everything = new StringBuilder();
            edt(() -> collectText(panel, everything));
            assertTrue(everything.length() > 100, "the walk found the panel's text");
            assertTrue(!everything.toString().contains(ENV_VALUE) && !everything.toString().contains(FILE_VALUE), everything.toString());
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }

    private static void collectText(java.awt.Component c, StringBuilder out) {
        if (c instanceof javax.swing.JLabel l) {
            out.append(l.getText()).append('|');
        }
        if (c instanceof javax.swing.text.JTextComponent t) {
            out.append(t.getText()).append('|');
        }
        if (c instanceof javax.swing.AbstractButton b) {
            out.append(b.getText()).append('|');
        }
        if (c instanceof javax.swing.JComponent jc) {
            out.append(jc.getToolTipText()).append('|');
            if (jc.getAccessibleContext() != null) {
                out.append(jc.getAccessibleContext().getAccessibleName()).append('|')
                        .append(jc.getAccessibleContext().getAccessibleDescription()).append('|');
            }
        }
        if (c instanceof java.awt.Container k) {
            for (java.awt.Component child : k.getComponents()) {
                collectText(child, out);
            }
        }
    }

    @Test
    void theApplyButtonsDoWhatEnterDoes() throws Exception {
        edt(() -> {
            panel.latField.setText("28.5");
            panel.lonField.setText("-81.4");
            panel.applyPinButton.doClick();
        });
        await(() -> settings.pinLat() != null && settings.pinLat() == 28.5 && settings.pinLon() == -81.4, "the pin applied");

        edt(() -> {
            panel.gpsdHostField.setText("gps.example.net");
            panel.gpsdPortField.setText("2948");
            panel.applyGpsdButton.doClick();
        });
        await(() -> settings.gpsdPort() == 2948 && settings.gpsdHost().equals("gps.example.net"), "the gpsd choice applied");
        await(() -> !gpsdChanges.isEmpty(), "the plugin being told about gpsd");

        edt(() -> {
            panel.keysFileField.setText("/some/keys");
            panel.applyKeysButton.doClick();
        });
        assertEquals("/some/keys", settings.keysFile());
    }

    @Test
    void anApplyButtonWithABadEntryChangesNothingAndShowsWhichFieldIsWrong() throws Exception {
        edt(() -> {
            panel.latField.setText("95");
            panel.lonField.setText("-81.4");
            panel.applyPinButton.doClick();
            panel.gpsdPortField.setText("70000");
            panel.applyGpsdButton.doClick();
            panel.keysFileField.setText("bad\u0007path");
            panel.applyKeysButton.doClick();
        });
        edt(() -> {
            assertEquals(FeedsPanel.INVALID_COLOR, panel.latField.getBackground());
            assertEquals(FeedsPanel.INVALID_COLOR, panel.gpsdPortField.getBackground());
            assertEquals(FeedsPanel.INVALID_COLOR, panel.keysFileField.getBackground());
        });
        assertEquals(null, settings.pinLat());
        assertEquals(2947, settings.gpsdPort());
        assertEquals(NO_KEYS_FILE, settings.keysFile());
        assertEquals(List.of(), gpsdChanges);
    }

    /** In a tall docked window the spare height must stay below the sections, not be handed to them. */
    @Test
    void sectionsKeepTheirOwnHeightInATallPanel() throws Exception {
        int[] worst = {0};
        String[] which = {""};
        edt(() -> {
            panel.setSize(300, 1400);
            layoutAll(panel);
            for (java.awt.Component c : panel.getComponents()) {
                int extra = c.getHeight() - c.getPreferredSize().height;
                if (c instanceof javax.swing.JPanel && extra > worst[0]) {
                    worst[0] = extra;
                    which[0] = c instanceof javax.swing.JComponent jc && jc.getBorder() instanceof javax.swing.border.TitledBorder tb
                            ? tb.getTitle() : c.getClass().getSimpleName();
                }
            }
        });
        assertTrue(worst[0] <= 2, "'" + which[0] + "' was stretched by " + worst[0] + " px in a tall panel");
    }

    private static void layoutAll(java.awt.Container c) {
        c.doLayout();
        for (java.awt.Component k : c.getComponents()) {
            if (k instanceof java.awt.Container sub) {
                layoutAll(sub);
            }
        }
    }

    // ---- custom keys typed into the panel ----------------------------------------------------------------------

    private static final String NO_KEYS_FILE =
            java.nio.file.Path.of(System.getProperty("java.io.tmpdir"), "tak-feeds-test-no-such-keys-file").toString();
    private static final String TYPED = "typed-key-123456";

    private void type(String key, String value) throws Exception {
        edt(() -> panel.keyField(key).setText(value));
    }

    @Test
    void applyingATypedKeySetsItAndEmptiesTheField() throws Exception {
        type("TOMTOM_API_KEY", TYPED);
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        await(() -> keys.source("TOMTOM_API_KEY") == KeyResolver.Source.CUSTOM, "the key being set");
        assertEquals(java.util.Optional.of(TYPED), keys.get("TOMTOM_API_KEY"));
        edt(() -> {
            assertEquals(0, panel.keyField("TOMTOM_API_KEY").getPassword().length, "the field is emptied at once");
            assertTrue(panel.keyStatusText("TOMTOM_API_KEY").endsWith("custom"), panel.keyStatusText("TOMTOM_API_KEY"));
        });
        await(() -> keyChanges.size() == 1, "the plugin being told");
    }

    @Test
    void enterInTheKeyFieldAppliesToo() throws Exception {
        type("FIRMS_MAP_KEY", TYPED);
        edt(() -> panel.keyField("FIRMS_MAP_KEY").postActionEvent());
        await(() -> keys.source("FIRMS_MAP_KEY") == KeyResolver.Source.CUSTOM, "the key being set");
    }

    @Test
    void clearingATypedKeyBringsBackWhereverItWasBefore() throws Exception {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        type("TOMTOM_API_KEY", TYPED);
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        await(() -> keys.source("TOMTOM_API_KEY") == KeyResolver.Source.CUSTOM, "the typed key");
        edt(() -> panel.clearKeyButton("TOMTOM_API_KEY").doClick());
        await(() -> keys.source("TOMTOM_API_KEY") == KeyResolver.Source.ENVIRONMENT, "the environment again");
        await(() -> panel.keyStatusText("TOMTOM_API_KEY").endsWith("environment"), "the row to say so");
        await(() -> keyChanges.size() == 2, "the plugin being told twice");
    }

    @Test
    void aBlankApplyChangesNothing() throws Exception {
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        type("TOMTOM_API_KEY", "   ");
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        Thread.sleep(150);
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
        assertEquals(List.of(), keyChanges);
    }

    @Test
    void aRejectedKeyIsNotStoredAndTheMessageDoesNotEchoIt() throws Exception {
        type("TOMTOM_API_KEY", "distinctive\u0007value");
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        edt(() -> {
            assertTrue(!panel.keyMessage.getText().isBlank(), "the user is told why");
            assertTrue(!panel.keyMessage.getText().contains("distinctive"), panel.keyMessage.getText());
            assertEquals(0, panel.keyField("TOMTOM_API_KEY").getPassword().length, "the rejected value is not left in the field either");
        });
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
        assertEquals(List.of(), keyChanges);
    }

    @Test
    void theCustomOnlyAndRememberBoxesChangeTheSettingsAndTellThePlugin() throws Exception {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        await(() -> panel.keyStatusText("TOMTOM_API_KEY").endsWith("environment"), "the environment row");
        edt(() -> panel.customOnlyBox.doClick());
        await(() -> settings.customKeysOnly(), "custom only");
        await(() -> panel.keyStatusText("TOMTOM_API_KEY").endsWith("missing"), "the row ignoring the environment");
        edt(() -> panel.rememberBox.doClick());
        await(() -> settings.rememberKeys(), "remember");
        await(() -> keyChanges.size() == 2, "the plugin being told for each box");
        edt(() -> panel.customOnlyBox.doClick());
        await(() -> !settings.customKeysOnly(), "custom only off");
    }

    @Test
    void theBoxesShowRestoredSettings() throws Exception {
        settings.setCustomKeysOnly(true);
        settings.setRememberKeys(true);
        edt(() -> panel.loadFromSettings());
        edt(() -> {
            assertTrue(panel.customOnlyBox.isSelected());
            assertTrue(panel.rememberBox.isSelected());
        });
    }

    @Test
    void noTypedValueAppearsAnywhereInThePanelOnceApplied() throws Exception {
        type("AISSTREAM_API_KEY", TYPED);
        edt(() -> panel.applyKeyButton("AISSTREAM_API_KEY").doClick());
        await(() -> panel.keyStatusText("AISSTREAM_API_KEY").endsWith("custom"), "the row");
        StringBuilder everything = new StringBuilder();
        edt(() -> collectText(panel, everything));
        assertTrue(everything.length() > 100);
        assertTrue(!everything.toString().contains(TYPED), "the typed value must not be shown anywhere");
    }

    // ---- revealing typed keys ---------------------------------------------------------------------------------

    @Test
    void showRevealsOnlyTheKeysTheUserTypedAndHidingEmptiesTheBoxesAgain() throws Exception {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        type("AISSTREAM_API_KEY", TYPED);
        edt(() -> panel.applyKeyButton("AISSTREAM_API_KEY").doClick());
        await(() -> keys.source("AISSTREAM_API_KEY") == KeyResolver.Source.CUSTOM, "the typed key");
        edt(() -> {
            assertEquals(0, panel.keyField("AISSTREAM_API_KEY").getPassword().length, "hidden until asked for");
            panel.showKeysBox.doClick();
        });
        edt(() -> {
            assertEquals(TYPED, new String(panel.keyField("AISSTREAM_API_KEY").getPassword()));
            assertEquals((char) 0, panel.keyField("AISSTREAM_API_KEY").getEchoChar(), "the characters are readable");
            assertEquals(0, panel.keyField("TOMTOM_API_KEY").getPassword().length, "an environment value is never revealed");
            assertEquals(0, panel.keyField("FIRMS_MAP_KEY").getPassword().length);
            panel.showKeysBox.doClick();
        });
        edt(() -> {
            assertEquals(0, panel.keyField("AISSTREAM_API_KEY").getPassword().length, "hidden again");
            assertTrue(panel.keyField("AISSTREAM_API_KEY").getEchoChar() != 0, "masked again");
        });
        assertEquals(java.util.Optional.of(TYPED), keys.get("AISSTREAM_API_KEY"), "hiding does not forget the key");
    }

    @Test
    void aShownKeyCanBeEditedAndAppliedAndStaysVisible() throws Exception {
        type("FIRMS_MAP_KEY", TYPED);
        edt(() -> panel.applyKeyButton("FIRMS_MAP_KEY").doClick());
        await(() -> keys.source("FIRMS_MAP_KEY") == KeyResolver.Source.CUSTOM, "the typed key");
        edt(() -> panel.showKeysBox.doClick());
        edt(() -> panel.keyField("FIRMS_MAP_KEY").setText("  " + TYPED + "-fixed "));
        edt(() -> panel.applyKeyButton("FIRMS_MAP_KEY").doClick());
        await(() -> keys.get("FIRMS_MAP_KEY").equals(java.util.Optional.of(TYPED + "-fixed")), "the edited key");
        edt(() -> assertEquals(TYPED + "-fixed", new String(panel.keyField("FIRMS_MAP_KEY").getPassword()), "shown, trimmed"));
    }

    @Test
    void clearingWhileShownEmptiesTheBoxAndForgetsTheKey() throws Exception {
        type("FIRMS_MAP_KEY", TYPED);
        edt(() -> panel.applyKeyButton("FIRMS_MAP_KEY").doClick());
        await(() -> keys.source("FIRMS_MAP_KEY") == KeyResolver.Source.CUSTOM, "the typed key");
        edt(() -> panel.showKeysBox.doClick());
        edt(() -> panel.clearKeyButton("FIRMS_MAP_KEY").doClick());
        await(() -> keys.source("FIRMS_MAP_KEY") == KeyResolver.Source.MISSING, "the key forgotten");
        edt(() -> assertEquals(0, panel.keyField("FIRMS_MAP_KEY").getPassword().length));
    }

    @Test
    void aRejectedKeyIsNotLeftVisibleEither() throws Exception {
        edt(() -> panel.showKeysBox.doClick());
        type("TOMTOM_API_KEY", "distinctive\u0007value");
        edt(() -> panel.applyKeyButton("TOMTOM_API_KEY").doClick());
        edt(() -> {
            assertEquals(0, panel.keyField("TOMTOM_API_KEY").getPassword().length);
            assertTrue(!panel.keyMessage.getText().contains("distinctive"));
        });
    }

    @Test
    void theShowChoiceIsNeverASavedSetting() throws Exception {
        String before = settings.toJson();
        edt(() -> panel.showKeysBox.doClick());
        assertEquals(before, settings.toJson());
        assertTrue(!panel.showKeysBox.getText().isBlank());
    }

    // ---- keyed feeds follow their keys ----------------------------------------------------------------------

    private void applyTyped(String key) throws Exception {
        type(key, TYPED);
        edt(() -> panel.applyKeyButton(key).doClick());
        await(() -> keys.source(key) == KeyResolver.Source.CUSTOM, "the typed key");
    }

    @Test
    void aKeyedFeedIsGreyedOutWithTheMissingKeyNamedUntilTheKeyIsFound() throws Exception {
        edt(() -> {
            assertTrue(!panel.feedBox("traffic").isEnabled());
            assertTrue(!panel.feedBox("firms").isEnabled());
            assertEquals("needs TomTom key", panel.noteText("traffic"));
            assertEquals("needs FIRMS key", panel.noteText("firms"));
        });
        applyTyped("TOMTOM_API_KEY");
        await(() -> panel.feedBox("traffic").isEnabled() && panel.noteText("traffic").isBlank(), "traffic switchable once typed");
        edt(() -> assertTrue(!panel.feedBox("firms").isEnabled(), "FIRMS still has no key"));
        env.put("FIRMS_MAP_KEY", ENV_VALUE); // found in the environment: the next refresh picks it up
        await(() -> panel.feedBox("firms").isEnabled() && panel.noteText("firms").isBlank(), "firms switchable once found");
    }

    /** Both keyed feeds working (keys in the environment), ticked, and polled once; then the poll counts are 1 and 1. */
    private void keyedFeedsRunning() throws Exception {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        env.put("FIRMS_MAP_KEY", ENV_VALUE);
        controller.setFeedEnabled("traffic", true);
        controller.setFeedEnabled("firms", true);
        controller.start();
        await(() -> traffic.calls.get() == 1 && firms.calls.get() == 1, "one first poll each");
    }

    @Test
    void applyingATypedKeyPollsOnlyTheFeedThatUsesIt() throws Exception {
        keyedFeedsRunning();
        applyTyped("TOMTOM_API_KEY");
        await(() -> traffic.calls.get() == 2, "traffic polled again with the new key");
        Thread.sleep(300);
        assertEquals(1, firms.calls.get(), "firms does not use that key");
    }

    @Test
    void clearingATypedKeyPollsTheFeedAgain() throws Exception {
        keyedFeedsRunning();
        applyTyped("FIRMS_MAP_KEY");
        await(() -> firms.calls.get() == 2, "polled after apply");
        edt(() -> panel.clearKeyButton("FIRMS_MAP_KEY").doClick());
        await(() -> firms.calls.get() == 3, "polled after clear");
        assertEquals(1, traffic.calls.get());
    }

    @Test
    void switchingToCustomKeysOnlyPollsEveryKeyedFeed() throws Exception {
        keyedFeedsRunning();
        applyTyped("TOMTOM_API_KEY");
        applyTyped("FIRMS_MAP_KEY");
        await(() -> traffic.calls.get() == 2 && firms.calls.get() == 2, "one poll each for the typed keys");
        edt(() -> panel.customOnlyBox.doClick()); // typed keys stay valid, so the feeds can fetch
        await(() -> traffic.calls.get() == 3 && firms.calls.get() == 3, "both keyed feeds polled again");
        edt(() -> panel.rememberBox.doClick()); // remembering changes no key
        Thread.sleep(300);
        assertEquals(3, traffic.calls.get());
    }

    // ---- the ship stream ------------------------------------------------------------------------------------

    @Test
    void theShipFeedIsGreyedOutNamingTheAISstreamKeyUntilItIsFound() throws Exception {
        edt(() -> {
            assertTrue(!panel.feedBox("ais").isEnabled());
            assertEquals("needs AISstream key", panel.noteText("ais"));
        });
        applyTyped("AISSTREAM_API_KEY");
        await(() -> panel.feedBox("ais").isEnabled() && panel.noteText("ais").isBlank(), "switchable once the key is typed");
    }

    @Test
    void aFeedTheServerIsRateLimitingShowsAsRateLimited() throws Exception {
        adsb.tooManyRequests = true;
        controller.start();
        await(() -> panel.stateText("adsb").equals("rate limited"), "state shown: " + panel.stateText("adsb"));
        await(() -> panel.noteText("adsb").contains("next try in"), "note shown: " + panel.noteText("adsb"));
    }

    @Test
    void aRunningShipStreamShowsAsStreaming() throws Exception {
        env.put("AISSTREAM_API_KEY", ENV_VALUE);
        controller.setFeedEnabled("ais", true);
        settings.setEnabledFeeds(java.util.Set.of("adsb", "eonet", "ais"));
        edt(() -> panel.loadFromSettings());
        controller.start();
        await(() -> panel.stateText("ais").equals("streaming"), "state shown: " + panel.stateText("ais"));
    }

    @Test
    void applyingTheAisKeyRestartsOnlyTheShipStream() throws Exception {
        env.put("AISSTREAM_API_KEY", ENV_VALUE);
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        controller.setFeedEnabled("ais", true);
        controller.setFeedEnabled("traffic", true);
        controller.start();
        await(() -> ais.sessions.get() == 1 && traffic.calls.get() == 1, "the stream is up and traffic polled once");
        applyTyped("AISSTREAM_API_KEY");
        await(() -> ais.sessions.get() == 2, "the stream reconnected with the new key");
        Thread.sleep(300);
        assertEquals(1, traffic.calls.get(), "traffic does not use that key");
    }

    @Test
    void tickingTheShipFeedEnablesItInTheControllerAndSavesTheChoice() throws Exception {
        applyTyped("AISSTREAM_API_KEY");
        await(() -> panel.feedBox("ais").isEnabled(), "enabled");
        edt(() -> panel.feedBox("ais").doClick());
        await(() -> settings.enabledFeeds().contains("ais"), "the choice saved");
        await(() -> controller.status().get("ais").state() != FeedStatus.State.DISABLED, "the controller enabled it");
    }

    @Test
    void aKeylessFeedIsAlwaysSwitchable() throws Exception {
        edt(() -> {
            assertTrue(panel.feedBox("adsb").isEnabled());
            assertTrue(panel.feedBox("eonet").isEnabled());
            assertTrue(panel.noteText("adsb").isBlank());
        });
    }

    @Test
    void aTickedFeedWhoseKeyVanishedCanStillBeUntickedButNotTickedAgain() throws Exception {
        applyTyped("TOMTOM_API_KEY");
        await(() -> panel.feedBox("traffic").isEnabled(), "enabled");
        edt(() -> panel.feedBox("traffic").doClick());
        edt(() -> assertTrue(panel.feedBox("traffic").isSelected()));
        edt(() -> panel.clearKeyButton("TOMTOM_API_KEY").doClick());
        await(() -> panel.noteText("traffic").equals("needs TomTom key"), "the note comes back");
        edt(() -> {
            assertTrue(panel.feedBox("traffic").isSelected(), "the choice is kept");
            assertTrue(panel.feedBox("traffic").isEnabled(), "and can be undone");
            panel.feedBox("traffic").doClick();
        });
        await(() -> !panel.feedBox("traffic").isEnabled(), "greyed out again once unticked");
        assertTrue(!settings.enabledFeeds().contains("traffic"));
    }

    @Test
    void tickingAKeyedFeedEnablesItInTheControllerAndSavesTheChoice() throws Exception {
        applyTyped("TOMTOM_API_KEY");
        await(() -> panel.feedBox("traffic").isEnabled(), "enabled");
        edt(() -> panel.feedBox("traffic").doClick());
        await(() -> settings.enabledFeeds().contains("traffic"), "the choice saved");
        await(() -> controller.status().get("traffic").state() != FeedStatus.State.DISABLED, "the controller enabled it");
        assertTrue(!settings.enabledFeeds().contains("firms"));
    }

    @Test
    void theNeedsKeyStateShowsAsWaitingForAKeyNotAsAnError() throws Exception {
        controller.setFeedEnabled("traffic", true);
        settings.setEnabledFeeds(java.util.Set.of("adsb", "eonet", "traffic"));
        edt(() -> panel.loadFromSettings());
        controller.start();
        await(() -> panel.stateText("traffic").equals("needs key"), "state shown: " + panel.stateText("traffic"));
        edt(() -> {
            assertEquals("needs TomTom key", panel.noteText("traffic"));
            assertTrue(!panel.noteColor("traffic").equals(FeedsPanel.ERROR_COLOR), "not styled as an error");
        });
    }

    /** A docked TAKX panel is narrow; a row wider than that is clipped and its controls can't be reached. */
    @Test
    void everyRowFitsANarrowDockedPanel() throws Exception {
        int[] widest = {0};
        String[] offender = {""};
        edt(() -> scanRows(panel, widest, offender));
        assertTrue(widest[0] <= 300, "row too wide for a docked panel: " + widest[0] + "px: " + offender[0]);
    }

    private static void scanRows(java.awt.Container c, int[] widest, String[] offender) {
        for (java.awt.Component k : c.getComponents()) {
            if (k instanceof javax.swing.JPanel jp && jp.getLayout() instanceof java.awt.FlowLayout) {
                int w = jp.getPreferredSize().width;
                if (w > widest[0]) {
                    widest[0] = w;
                    StringBuilder b = new StringBuilder();
                    for (java.awt.Component x : jp.getComponents()) {
                        b.append(x.getClass().getSimpleName()).append(' ');
                    }
                    offender[0] = b.toString();
                }
            }
            if (k instanceof java.awt.Container sub) {
                scanRows(sub, widest, offender);
            }
        }
    }

    @Test
    void startsFromTheSettings() throws Exception {
        Settings custom = new Settings();
        custom.setLocalOutput(false);
        custom.setMode(PositionMode.PINNED);
        custom.setPin(10.5, -20.25);
        custom.setRadiusKm(40);
        custom.setEnabledFeeds(List.of("eonet"));
        FeedsPanel[] p = new FeedsPanel[1];
        edt(() -> p[0] = new FeedsPanel(custom, controller, position, new KeyResolver(custom, env::get), new FeedsPanel.Hooks(null, null, null, null, null, null, null, null, null)));
        assertFalse(p[0].showLocal.isSelected());
        assertTrue(p[0].sendServer.isSelected());
        assertTrue(p[0].pinnedMode.isSelected());
        assertEquals("10.500000", p[0].latField.getText());
        assertEquals("-20.250000", p[0].lonField.getText());
        assertEquals(40.0, ((Number) p[0].radius.getValue()).doubleValue());
        assertFalse(p[0].feedBox("adsb").isSelected());
        assertTrue(p[0].feedBox("eonet").isSelected());
        assertFalse(p[0].pickButton.isEnabled(), "no picker supplied, so the button is off");
        edt(p[0]::dispose);
    }

    @Test
    void outputCheckboxesChangeSettings() throws Exception {
        edt(() -> panel.showLocal.doClick());
        edt(() -> panel.sendServer.doClick());
        assertFalse(settings.localOutput());
        assertFalse(settings.serverOutput());
        edt(() -> panel.showLocal.doClick());
        assertTrue(settings.localOutput());
    }

    @Test
    void startStopButtonRunsTheController() throws Exception {
        assertEquals("Start", panel.startStop.getText());
        edt(() -> panel.startStop.doClick());
        await(controller::running, "controller running");
        await(() -> "Stop".equals(panel.startStop.getText()), "button says Stop");
        await(() -> adsb.calls.get() >= 1, "first poll");
        edt(() -> panel.startStop.doClick());
        await(() -> !controller.running(), "controller stopped");
        await(() -> "Start".equals(panel.startStop.getText()), "button says Start");
    }

    @Test
    void invalidCoordinatesTurnRedAndAreNotApplied() throws Exception {
        edt(() -> {
            panel.latField.setText("91");
            panel.lonField.setText("10");
            panel.latField.postActionEvent();
        });
        assertNull(settings.pinLat(), "an invalid pin is not applied");
        assertEquals(FeedsPanel.INVALID_COLOR, panel.latField.getBackground());
        edt(() -> {
            panel.latField.setText("27.5");
            panel.latField.postActionEvent();
        });
        assertEquals(27.5, settings.pinLat());
        assertNotEquals(FeedsPanel.INVALID_COLOR, panel.latField.getBackground());
    }

    @Test
    void validPinIsAppliedAndAreaIsRefreshed() throws Exception {
        controller.start();
        await(() -> adsb.calls.get() >= 1, "first poll");
        int before = adsb.calls.get();
        edt(() -> {
            panel.latField.setText("28.5");
            panel.lonField.setText("-81.5");
            panel.pinnedMode.doClick();
            panel.lonField.postActionEvent();
        });
        assertEquals(PositionMode.PINNED, settings.mode());
        assertEquals(28.5, settings.pinLat());
        assertEquals(-81.5, settings.pinLon());
        await(() -> adsb.calls.get() > before, "a new poll for the new place");
    }

    @Test
    void changingRadiusUpdatesSettingsAndPolls() throws Exception {
        controller.start();
        await(() -> adsb.calls.get() >= 1, "first poll");
        int before = adsb.calls.get();
        edt(() -> panel.radius.setValue(75));
        assertEquals(75.0, settings.radiusKm());
        await(() -> adsb.calls.get() > before, "poll after radius change");
    }

    @Test
    void setPinFromThePickerSelectsPinnedSpot() throws Exception {
        panel.setPin(27.123456789, -82.987654321);
        await(() -> settings.mode() == PositionMode.PINNED, "pinned mode");
        edt(() -> { });
        assertEquals(27.123456789, settings.pinLat(), 1e-9);
        assertEquals("27.123457", panel.latField.getText());
        assertEquals("-82.987654", panel.lonField.getText());
        assertTrue(panel.pinnedMode.isSelected());
    }

    @Test
    void clearRemovesThePinAndFallsBackToTheClient() throws Exception {
        panel.setPin(27.0, -82.0);
        await(() -> settings.pinLat() != null, "pin set");
        edt(() -> panel.clearButton.doClick());
        assertNull(settings.pinLat());
        assertEquals(PositionMode.CLIENT, settings.mode());
        assertEquals("", panel.latField.getText());
        assertTrue(panel.clientMode.isSelected());
        await(() -> !changes.isEmpty(), "the plugin was told the pin changed");
    }

    @Test
    void pickOnMapCallsTheCallbackAndThenBecomesCancel() throws Exception {
        edt(() -> panel.pickButton.doClick());
        assertEquals(List.of("pick"), picks);
        edt(() -> panel.setPicking(true));
        assertEquals("Cancel pick", panel.pickButton.getText());
        assertTrue(panel.positionLine.getText().startsWith("Click the map"), panel.positionLine.getText());
        edt(() -> panel.pickButton.doClick());
        assertEquals(List.of("pick", "cancel"), picks);
        edt(() -> panel.setPicking(false));
        assertEquals("Pick on map", panel.pickButton.getText());
        assertTrue(panel.positionLine.getText().startsWith("Client location"), panel.positionLine.getText());
    }

    @Test
    void thePluginHearsAboutEveryPinRadiusAndModeChange() throws Exception {
        int n0 = changes.size();
        edt(() -> panel.radius.setValue(80));
        await(() -> changes.size() > n0, "radius change reported");
        int n1 = changes.size();
        edt(() -> panel.pinnedMode.doClick());
        await(() -> changes.size() > n1, "mode change reported");
        int n2 = changes.size();
        panel.setPin(27, -82);
        await(() -> changes.size() > n2, "pin change reported");
    }

    @Test
    void feedCheckboxDisablesTheFeedAndRemembersIt() throws Exception {
        edt(() -> panel.feedBox("adsb").doClick());
        assertFalse(settings.enabledFeeds().contains("adsb"));
        await(() -> controller.status().get("adsb").state() == FeedStatus.State.DISABLED, "feed disabled");
        edt(() -> panel.feedBox("adsb").doClick());
        assertTrue(settings.enabledFeeds().contains("adsb"));
    }

    @Test
    void statusRowsFollowTheController() throws Exception {
        controller.start();
        await(() -> adsb.calls.get() >= 1, "first poll");
        await(() -> panel.stateText("adsb").contains("ok"), "state shown: " + panel.stateText("adsb"));
        edt(() -> panel.feedBox("eonet").doClick());
        await(() -> panel.stateText("eonet").contains("off"), "disabled shown: " + panel.stateText("eonet"));
    }

    @Test
    void positionLineDescribesTheSource() throws Exception {
        edt(panel::refreshPosition);
        assertTrue(panel.positionLine.getText().startsWith("Client location 27.95, -82.46"), panel.positionLine.getText());
    }

    @Test
    void reloadingSettingsUpdatesTheControls() throws Exception {
        Settings other = new Settings();
        other.setLocalOutput(false);
        other.setPin(1, 2);
        other.setMode(PositionMode.PINNED);
        settings.apply(other);
        edt(panel::loadFromSettings);
        assertFalse(panel.showLocal.isSelected());
        assertTrue(panel.pinnedMode.isSelected());
        assertEquals("1.000000", panel.latField.getText());
    }

    @Test
    void disposeStopsItsThreads() throws Exception {
        List<String> before = new ArrayList<>();
        Thread.getAllStackTraces().keySet().stream().filter(t -> t.getName().startsWith("tak-feeds-ui")).forEach(t -> before.add(t.getName()));
        FeedsPanel[] p = new FeedsPanel[1];
        edt(() -> p[0] = new FeedsPanel(new Settings(), controller, position, new KeyResolver(new Settings(), env::get), new FeedsPanel.Hooks(null, null, null, null, null, null, null, null, null)));
        edt(() -> p[0].startStop.doClick());
        await(controller::running, "started by the second panel");
        controller.stop();
        edt(p[0]::dispose);
        await(() -> Thread.getAllStackTraces().keySet().stream().filter(t -> t.isAlive() && t.getName().startsWith("tak-feeds-ui")).count()
                <= before.size(), "no extra ui threads");
    }

    @Test
    void theFollowButtonAsksThenCancelsThenStops() throws Exception {
        edt(() -> panel.followButton.doClick());
        edt(() -> panel.setFollowPicking(true));
        assertEquals("Cancel follow", panel.followButton.getText());
        assertEquals("Click the item to follow (Esc cancels)", panel.positionLine.getText());
        edt(() -> panel.followButton.doClick());
        edt(() -> {
            panel.setFollowPicking(false);
            panel.setFollowing(true);
        });
        assertEquals("Stop following", panel.followButton.getText());
        edt(() -> panel.followButton.doClick());
        assertEquals(List.of("pick", "cancel", "stop"), follows);
        edt(() -> panel.setFollowing(false));
        assertEquals("Follow item", panel.followButton.getText());
    }

    @Test
    void choosingAnotherPositionStopsFollowing() throws Exception {
        List<Runnable> choices = List.of(() -> panel.gpsdMode.doClick(), () -> panel.pinnedMode.doClick(),
                () -> panel.clientMode.doClick(), () -> panel.setPin(27.0, -82.0), () -> panel.clearButton.doClick());
        for (Runnable choice : choices) {
            follows.clear();
            edt(() -> panel.setFollowing(true));
            edt(choice);
            await(() -> follows.equals(List.of("stop")), "following to stop");
        }
    }

    @Test
    void pickingASpotAndPickingAnItemCancelEachOther() throws Exception {
        edt(() -> panel.setPicking(true));
        edt(() -> panel.followButton.doClick());
        assertEquals(List.of("cancel"), picks);
        picks.clear();
        follows.clear();
        edt(() -> {
            panel.setPicking(false);
            panel.setFollowPicking(true);
        });
        edt(() -> panel.pickButton.doClick());
        assertEquals(List.of("cancel"), follows);
        assertEquals(List.of("pick"), picks);
    }
}
