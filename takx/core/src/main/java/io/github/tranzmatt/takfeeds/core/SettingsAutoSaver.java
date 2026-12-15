package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Keeps the {@link Settings} in the user's own file, so a choice survives even when the host program is killed
 * or crashes instead of closing normally. The text is the same JSON as {@link Settings#toJson()}, which never holds
 * a key or password. The file is owner-only because it holds the pinned position.
 */
public final class SettingsAutoSaver {
    private static final System.Logger LOG = System.getLogger("tak-feeds");

    private final Settings settings;
    private final Path file;
    private String lastSaved;

    public SettingsAutoSaver(Settings settings, Path file) {
        this.settings = settings;
        this.file = file;
    }

    /** Applies the saved file, if there is a readable one. Returns whether anything was loaded. */
    public synchronized boolean loadInto() {
        try {
            if (!Files.isRegularFile(file)) {
                lastSaved = settings.toJson();
                return false;
            }
            String text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
            settings.apply(Settings.fromJson(text));
            lastSaved = settings.toJson();
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "saved settings could not be read: {0}", e.getClass().getSimpleName());
            lastSaved = settings.toJson();
            return false;
        }
    }

    /** Writes the settings if they differ from what was last loaded or written. Never throws. */
    public synchronized boolean saveIfChanged() {
        String now = settings.toJson();
        if (Objects.equals(now, lastSaved)) {
            return false;
        }
        try {
            OwnerOnlyFile.write(file, now.getBytes(StandardCharsets.UTF_8));
            lastSaved = now;
            return true;
        } catch (IOException | RuntimeException e) {
            LOG.log(System.Logger.Level.WARNING, "settings could not be saved: {0}", e.getClass().getSimpleName());
            return false;
        }
    }

    @Override
    public String toString() {
        return "SettingsAutoSaver";
    }
}
