package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeyResolverTest {
    private static final String ENV_VALUE = "env-key-123456";
    private static final String FILE_VALUE = "file-key-123456";
    private static final String FIRST_VALUE = "first-value-1";
    private static final String SECOND_VALUE = "second-value-22222";
    private static final String OTHER_VALUE = "other-key-123456";

    @TempDir
    Path dir;

    private final Settings settings = new Settings();
    private final Map<String, String> env = new HashMap<>();
    private final KeyResolver keys = new KeyResolver(settings, env::get);

    /** Never read the developer's real keys file: unless a test sets its own, the keys file does not exist. */
    @org.junit.jupiter.api.BeforeEach
    void noRealKeysFile() {
        settings.setKeysFile(dir.resolve("no-keys-file-here").toString());
    }

    private Path keysFile(String content) throws IOException {
        Path f = dir.resolve("keys");
        Files.writeString(f, content);
        settings.setKeysFile(f.toString());
        return f;
    }

    @Test
    void theThreeKeyNamesAreKnown() {
        assertEquals(java.util.List.of("TOMTOM_API_KEY", "FIRMS_MAP_KEY", "AISSTREAM_API_KEY"), KeyNames.ALL);
    }

    @Test
    void theEnvironmentIsUsedWhenSet() {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        assertEquals(Optional.of(ENV_VALUE), keys.get("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.ENVIRONMENT, keys.source("TOMTOM_API_KEY"));
    }

    @Test
    void theKeysFileIsUsedWhenTheEnvironmentHasNothing() throws IOException {
        keysFile("FIRMS_MAP_KEY=" + FILE_VALUE + "\n");
        assertEquals(Optional.of(FILE_VALUE), keys.get("FIRMS_MAP_KEY"));
        assertEquals(KeyResolver.Source.FILE, keys.source("FIRMS_MAP_KEY"));
    }

    @Test
    void theEnvironmentBeatsTheFile() throws IOException {
        keysFile("TOMTOM_API_KEY=" + FILE_VALUE + "\n");
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        assertEquals(Optional.of(ENV_VALUE), keys.get("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.ENVIRONMENT, keys.source("TOMTOM_API_KEY"));
    }

    @Test
    void aBlankEnvironmentValueFallsThroughToTheFile() throws IOException {
        keysFile("TOMTOM_API_KEY=" + FILE_VALUE + "\n");
        env.put("TOMTOM_API_KEY", "   ");
        assertEquals(Optional.of(FILE_VALUE), keys.get("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.FILE, keys.source("TOMTOM_API_KEY"));
    }

    @Test
    void aKeyInNeitherPlaceIsMissing() {
        settings.setKeysFile(dir.resolve("no-such-file").toString());
        assertEquals(Optional.empty(), keys.get("AISSTREAM_API_KEY"));
        assertEquals(KeyResolver.Source.MISSING, keys.source("AISSTREAM_API_KEY"));
    }

    @Test
    void anEditedKeysFileIsPickedUp() throws IOException {
        Path f = keysFile("TOMTOM_API_KEY=" + FIRST_VALUE + "\n");
        assertEquals(Optional.of(FIRST_VALUE), keys.get("TOMTOM_API_KEY"));
        Files.writeString(f, "TOMTOM_API_KEY=" + SECOND_VALUE + "\n");
        assertEquals(Optional.of(SECOND_VALUE), keys.get("TOMTOM_API_KEY"));
        Files.delete(f);
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
    }

    @Test
    void pointingAtAnotherFileTakesEffectAtOnce() throws IOException {
        keysFile("TOMTOM_API_KEY=" + FILE_VALUE + "\n");
        assertEquals(KeyResolver.Source.FILE, keys.source("TOMTOM_API_KEY"));
        Path other = dir.resolve("other");
        Files.writeString(other, "FIRMS_MAP_KEY=" + OTHER_VALUE + "\n");
        settings.setKeysFile(other.toString());
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
        assertEquals(Optional.of(OTHER_VALUE), keys.get("FIRMS_MAP_KEY"));
    }

    @Test
    void anUnknownKeyNameIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> keys.get("HOME"));
        assertThrows(IllegalArgumentException.class, () -> keys.source("HOME"));
    }

    @Test
    void aResolvedValueIsRegisteredForRedaction() {
        env.put("FIRMS_MAP_KEY", "registered-key-98765");
        keys.get("FIRMS_MAP_KEY");
        assertEquals("saw *** here", Secrets.redact("saw registered-key-98765 here"));
    }

    @Test
    void noTextFormOfAnythingShowsAValue() throws IOException {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        keysFile("FIRMS_MAP_KEY=" + FILE_VALUE + "\n");
        keys.get("TOMTOM_API_KEY");
        keys.get("FIRMS_MAP_KEY");
        String all = keys + " " + keys.source("TOMTOM_API_KEY") + " " + keys.source("FIRMS_MAP_KEY") + " " + settings.toJson();
        assertFalse(all.contains(ENV_VALUE) || all.contains(FILE_VALUE), all);
    }

    @Test
    void theKeysFileSettingDefaultsRoundTripsAndFallsBackWhenBlank() {
        assertEquals("~/.bashrc.keys", new Settings().keysFile());
        settings.setKeysFile("/somewhere/keys");
        assertEquals("/somewhere/keys", Settings.fromJson(settings.toJson()).keysFile());
        settings.setKeysFile("   ");
        assertEquals("~/.bashrc.keys", settings.keysFile());
        assertEquals("~/.bashrc.keys", Settings.fromJson("{\"keysFile\":\"\"}").keysFile());
        assertEquals("~/.bashrc.keys", Settings.fromJson("{\"keysFile\":42}").keysFile());
        assertThrows(IllegalArgumentException.class, () -> settings.setKeysFile("bad\npath"));
        Settings other = new Settings();
        other.setKeysFile("/copied");
        settings.apply(other);
        assertEquals("/copied", settings.keysFile());
    }

    // ---- custom keys (typed by the user, kept in memory) ----------------------------------------------------

    private static final String CUSTOM_VALUE = "custom-key-123456";

    @Test
    void aCustomKeyBeatsTheEnvironmentAndTheFile() throws IOException {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        keysFile("TOMTOM_API_KEY=" + FILE_VALUE + "\n");
        keys.setCustom("TOMTOM_API_KEY", CUSTOM_VALUE);
        assertEquals(Optional.of(CUSTOM_VALUE), keys.get("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.CUSTOM, keys.source("TOMTOM_API_KEY"));
    }

    @Test
    void clearingACustomKeyBringsBackTheEnvironment() {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        keys.setCustom("TOMTOM_API_KEY", CUSTOM_VALUE);
        keys.clearCustom("TOMTOM_API_KEY");
        assertEquals(KeyResolver.Source.ENVIRONMENT, keys.source("TOMTOM_API_KEY"));
        assertEquals(Optional.of(ENV_VALUE), keys.get("TOMTOM_API_KEY"));
    }

    @Test
    void customOnlyIgnoresTheEnvironmentAndTheFileForEveryKey() throws IOException {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        keysFile("FIRMS_MAP_KEY=" + FILE_VALUE + "\n");
        keys.setCustom("AISSTREAM_API_KEY", CUSTOM_VALUE);
        settings.setCustomKeysOnly(true);
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
        assertEquals(Optional.empty(), keys.get("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.MISSING, keys.source("FIRMS_MAP_KEY"));
        assertEquals(KeyResolver.Source.CUSTOM, keys.source("AISSTREAM_API_KEY"));
        settings.setCustomKeysOnly(false);
        assertEquals(KeyResolver.Source.ENVIRONMENT, keys.source("TOMTOM_API_KEY"));
        assertEquals(KeyResolver.Source.FILE, keys.source("FIRMS_MAP_KEY"));
    }

    @Test
    void aCustomValueIsTrimmedAndABlankOneClears() {
        keys.setCustom("FIRMS_MAP_KEY", "  " + CUSTOM_VALUE + " \t");
        assertEquals(Optional.of(CUSTOM_VALUE), keys.get("FIRMS_MAP_KEY"));
        keys.setCustom("FIRMS_MAP_KEY", "   ");
        assertEquals(KeyResolver.Source.MISSING, keys.source("FIRMS_MAP_KEY"));
        keys.setCustom("FIRMS_MAP_KEY", CUSTOM_VALUE);
        keys.setCustom("FIRMS_MAP_KEY", null);
        assertEquals(KeyResolver.Source.MISSING, keys.source("FIRMS_MAP_KEY"));
    }

    @Test
    void aCustomValueWithALineBreakIsRejectedWithoutEchoingIt() {
        for (String bad : new String[] {"distinctive\nvalue", "distinctive\rvalue", "distinctive\u0007value"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> keys.setCustom("TOMTOM_API_KEY", bad));
            assertFalse(e.getMessage().contains("distinctive"), e.getMessage());
        }
        assertEquals(KeyResolver.Source.MISSING, keys.source("TOMTOM_API_KEY"));
        assertThrows(IllegalArgumentException.class, () -> keys.setCustom("HOME", CUSTOM_VALUE));
        assertThrows(IllegalArgumentException.class, () -> keys.clearCustom("HOME"));
    }

    @Test
    void customValuesAreACopyForTheVaultAndAreRedactedWhenSet() {
        keys.setCustom("TOMTOM_API_KEY", CUSTOM_VALUE);
        Map<String, String> copy = keys.customValues();
        assertEquals(Map.of("TOMTOM_API_KEY", CUSTOM_VALUE), copy);
        copy.clear();
        assertEquals(Optional.of(CUSTOM_VALUE), keys.get("TOMTOM_API_KEY"));
        assertEquals("a *** b", Secrets.redact("a " + CUSTOM_VALUE + " b"));
        assertFalse((keys + " " + keys.source("TOMTOM_API_KEY") + " " + settings.toJson()).contains(CUSTOM_VALUE));
    }

    @Test
    void theTwoNewSettingsDefaultToOffRoundTripAndAreCopiedByApply() {
        assertFalse(settings.customKeysOnly());
        assertFalse(settings.rememberKeys());
        settings.setCustomKeysOnly(true);
        settings.setRememberKeys(true);
        Settings back = Settings.fromJson(settings.toJson());
        assertEquals(true, back.customKeysOnly());
        assertEquals(true, back.rememberKeys());
        Settings mine = new Settings();
        mine.apply(settings);
        assertEquals(true, mine.customKeysOnly());
        assertEquals(true, mine.rememberKeys());
        assertEquals(false, Settings.fromJson("{\"customKeysOnly\":\"yes\",\"rememberKeys\":1}").customKeysOnly());
    }

    @Test
    void theResolverIsAKeyLookup() {
        env.put("TOMTOM_API_KEY", ENV_VALUE);
        keys.setCustom("FIRMS_MAP_KEY", CUSTOM_VALUE);
        KeyLookup lookup = keys;
        assertEquals(Optional.of(ENV_VALUE), lookup.get("TOMTOM_API_KEY"));
        assertEquals(Optional.of(CUSTOM_VALUE), lookup.get("FIRMS_MAP_KEY"));
        assertEquals(Optional.empty(), lookup.get("AISSTREAM_API_KEY"));
    }
}
