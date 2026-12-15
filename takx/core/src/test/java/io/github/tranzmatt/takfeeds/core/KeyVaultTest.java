package io.github.tranzmatt.takfeeds.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class KeyVaultTest {
    private static final String ONE = "vault-key-one-1234";
    private static final String TWO = "vault-key-two-5678";

    @TempDir
    Path dir;

    private Path file() {
        return dir.resolve(".tak-feeds").resolve("custom-keys");
    }

    private static boolean posix() {
        return FileSystems.getDefault().supportedFileAttributeViews().contains("posix");
    }

    @Test
    void savedKeysComeBack() {
        KeyVault vault = new KeyVault(file());
        Map<String, String> in = new LinkedHashMap<>();
        in.put("TOMTOM_API_KEY", ONE);
        in.put("AISSTREAM_API_KEY", TWO);
        vault.save(in);
        assertEquals(in, vault.load());
    }

    @Test
    void aMissingFileLoadsAsNothing() {
        assertEquals(Map.of(), new KeyVault(file()).load());
    }

    @Test
    void theFileAndItsFolderAreOwnerOnly() throws IOException {
        Assumptions.assumeTrue(posix(), "needs POSIX permissions");
        new KeyVault(file()).save(Map.of("TOMTOM_API_KEY", ONE));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file().getParent())));
    }

    @Test
    void aSecondSaveReplacesTheFirstAndLeavesNothingElseBehind() throws IOException {
        KeyVault vault = new KeyVault(file());
        vault.save(Map.of("TOMTOM_API_KEY", ONE));
        vault.save(Map.of("FIRMS_MAP_KEY", TWO));
        assertEquals(Map.of("FIRMS_MAP_KEY", TWO), vault.load());
        try (Stream<Path> files = Files.list(file().getParent())) {
            assertEquals(List.of("custom-keys"), files.map(f -> f.getFileName().toString()).toList());
        }
        if (posix()) {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file())));
        }
    }

    @Test
    void deleteRemovesTheFileAndIsHarmlessWhenThereIsNone() {
        KeyVault vault = new KeyVault(file());
        vault.delete();
        vault.save(Map.of("TOMTOM_API_KEY", ONE));
        assertTrue(Files.exists(file()));
        vault.delete();
        assertFalse(Files.exists(file()));
        assertEquals(Map.of(), vault.load());
    }

    @Test
    void unknownNamesAndForeignLinesAreIgnoredOnLoad() throws IOException {
        Files.createDirectories(file().getParent());
        Files.writeString(file(), "# a comment\nSOME_OTHER=whatever-value\nnot an assignment\nTOMTOM_API_KEY=" + ONE + "\n=nothing\n");
        assertEquals(Map.of("TOMTOM_API_KEY", ONE), new KeyVault(file()).load());
    }

    @Test
    void onlyKnownNamesAreWritten() throws IOException {
        new KeyVault(file()).save(Map.of("TOMTOM_API_KEY", ONE, "SOME_OTHER", "whatever-value"));
        assertFalse(Files.readString(file()).contains("SOME_OTHER"));
    }

    @Test
    void aValueWithALineBreakIsNotWritten() throws IOException {
        new KeyVault(file()).save(Map.of("TOMTOM_API_KEY", "bad\nvalue", "FIRMS_MAP_KEY", TWO));
        assertEquals(Map.of("FIRMS_MAP_KEY", TWO), new KeyVault(file()).load());
    }

    @Test
    void noTextFormOfTheVaultShowsAValue() {
        KeyVault vault = new KeyVault(file());
        vault.save(Map.of("TOMTOM_API_KEY", ONE));
        assertFalse(vault.toString().contains(ONE));
        assertFalse(vault.toString().contains("vault-key"));
    }
}
