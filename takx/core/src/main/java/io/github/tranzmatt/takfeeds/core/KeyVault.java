package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Keeps typed API keys on this computer for the user who runs TAKX, only when the user asks for it. The folder
 * is readable by the owner only and so is the file, from the moment it is created (the file is written under a
 * temporary name with those permissions and then moved into place). On systems without POSIX permissions the
 * owner-only setting is best effort. Nothing here ever logs or prints a value.
 */
public final class KeyVault {
    private static final System.Logger LOG = System.getLogger("tak-feeds");

    private final Path file;

    public KeyVault(Path file) {
        this.file = file;
    }

    /** Replaces the saved keys with {@code values}. Unknown names and values containing control characters are skipped. */
    public void save(Map<String, String> values) {
        StringBuilder text = new StringBuilder();
        for (String name : KeyNames.ALL) {
            String v = values.get(name);
            if (v != null && !v.isBlank() && v.chars().noneMatch(Character::isISOControl)) {
                text.append(name).append('=').append(v).append('\n');
            }
        }
        try {
            OwnerOnlyFile.write(file, text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("could not save the keys", new IOException(e.getClass().getSimpleName()));
        }
    }

    /** The saved keys, known names only. Empty if there is no file or it cannot be read. */
    public Map<String, String> load() {
        Map<String, String> found = new LinkedHashMap<>();
        String text;
        try {
            if (!Files.exists(file)) {
                return found;
            }
            text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "saved keys could not be read: {0}", e.getClass().getSimpleName());
            return found;
        }
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if (KeyNames.ALL.contains(name) && !value.isBlank()) {
                found.put(name, value);
            }
        }
        return found;
    }

    /** Removes the saved keys. Does nothing if there are none. */
    public void delete() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            LOG.log(System.Logger.Level.WARNING, "saved keys could not be deleted: {0}", e.getClass().getSimpleName());
        }
    }

    @Override
    public String toString() {
        return "KeyVault";
    }
}
