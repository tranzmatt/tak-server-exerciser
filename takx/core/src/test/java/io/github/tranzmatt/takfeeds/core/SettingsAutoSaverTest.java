package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SettingsAutoSaverTest {
    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve(".tak-feeds").resolve("settings.json");
    }

    @Test
    void aChangeIsWrittenAndALaterRunLoadsIt() {
        Settings first = new Settings();
        SettingsAutoSaver saver = new SettingsAutoSaver(first, file());
        saver.loadInto();
        first.setMode(PositionMode.GPSD);
        first.setGpsd("gps.example.net", 2948);
        assertTrue(saver.saveIfChanged());

        Settings second = new Settings();
        assertTrue(new SettingsAutoSaver(second, file()).loadInto());
        assertEquals(PositionMode.GPSD, second.mode());
        assertEquals("gps.example.net", second.gpsdHost());
        assertEquals(2948, second.gpsdPort());
    }

    @Test
    void nothingIsWrittenWhenNothingChanged() throws IOException {
        Settings s = new Settings();
        SettingsAutoSaver saver = new SettingsAutoSaver(s, file());
        saver.loadInto();
        assertFalse(saver.saveIfChanged(), "defaults that were never changed are not written");
        assertFalse(Files.exists(file()));
        s.setMode(PositionMode.GPSD);
        assertTrue(saver.saveIfChanged());
        long before = Files.getLastModifiedTime(file()).toMillis();
        assertFalse(saver.saveIfChanged(), "same content again is not rewritten");
        assertEquals(before, Files.getLastModifiedTime(file()).toMillis());
    }

    @Test
    void loadingWithNoFileChangesNothing() {
        Settings s = new Settings();
        s.setMode(PositionMode.CLIENT);
        assertFalse(new SettingsAutoSaver(s, file()).loadInto());
        assertEquals(PositionMode.CLIENT, s.mode());
    }

    @Test
    void whatWasJustLoadedIsNotWrittenBack() throws IOException {
        Settings a = new Settings();
        SettingsAutoSaver first = new SettingsAutoSaver(a, file());
        first.loadInto();
        a.setMode(PositionMode.GPSD);
        first.saveIfChanged();
        long before = Files.getLastModifiedTime(file()).toMillis();
        SettingsAutoSaver second = new SettingsAutoSaver(new Settings(), file());
        second.loadInto();
        assertFalse(second.saveIfChanged());
        assertEquals(before, Files.getLastModifiedTime(file()).toMillis());
    }

    @Test
    void aDamagedFileIsIgnoredAndTheDefaultsStay() throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "{ this is not json");
        Settings s = new Settings();
        new SettingsAutoSaver(s, file()).loadInto();
        assertEquals(new Settings().mode(), s.mode());
    }

    @Test
    void theFileAndFolderAreOwnerOnlyAndHoldNoKeyValues() throws IOException {
        Assumptions.assumeTrue(FileSystems.getDefault().supportedFileAttributeViews().contains("posix"));
        Settings s = new Settings();
        SettingsAutoSaver saver = new SettingsAutoSaver(s, file());
        saver.loadInto();
        s.setCustomKeysOnly(true);
        s.setRememberKeys(true);
        assertTrue(saver.saveIfChanged());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file().getParent())));
        String text = Files.readString(file()).toLowerCase();
        for (String bad : new String[] {"password", "secret", "token", "api_key", "map_key"}) {
            assertFalse(text.contains(bad), bad);
        }
    }

    @Test
    void anUnwritableLocationDoesNotThrow() throws IOException {
        Path blocker = dir.resolve("a-file");
        Files.writeString(blocker, "x");
        Settings s = new Settings();
        SettingsAutoSaver saver = new SettingsAutoSaver(s, blocker.resolve("sub").resolve("settings.json"));
        saver.loadInto();
        s.setMode(PositionMode.GPSD);
        assertFalse(saver.saveIfChanged());
    }
}
