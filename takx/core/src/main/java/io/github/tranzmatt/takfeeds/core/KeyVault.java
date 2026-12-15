package io.github.tranzmatt.takfeeds.core;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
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
    private static final boolean POSIX = FileSystems.getDefault().supportedFileAttributeViews().contains("posix");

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
        Path dir = file.toAbsolutePath().getParent();
        Path temp = null;
        try {
            if (POSIX) {
                FileAttribute<?> dirOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
                Files.createDirectories(dir, dirOnly);
                FileAttribute<?> fileOnly = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
                temp = Files.createTempFile(dir, "custom-keys", ".tmp", fileOnly);
            } else {
                Files.createDirectories(dir);
                temp = Files.createTempFile(dir, "custom-keys", ".tmp");
                ownerOnly(temp.toFile());
            }
            Files.write(temp, text.toString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException e) {
            throw new UncheckedIOException("could not save the keys", new IOException(e.getClass().getSimpleName()));
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // nothing more can be done about a leftover temporary file
                }
            }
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

    private static void ownerOnly(File f) {
        f.setReadable(false, false);
        f.setWritable(false, false);
        f.setExecutable(false, false);
        f.setReadable(true, true);
        f.setWritable(true, true);
    }

    @Override
    public String toString() {
        return "KeyVault";
    }
}
