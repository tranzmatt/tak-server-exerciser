package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Finds an API key: a custom value typed by the user (kept in memory only) first, then the environment, then
 * the keys file named in the {@link Settings}; with {@link Settings#customKeysOnly()} only the custom values count.
 * Reports where a key came from, never the key itself in any text form. A value returned by {@link #get} is registered with
 * {@link Secrets} so it is masked in logs and errors.
 */
public final class KeyResolver implements KeyLookup {
    /** Where a key was found. */
    public enum Source { CUSTOM, ENVIRONMENT, FILE, MISSING }

    private static final System.Logger LOG = System.getLogger("tak-feeds");

    private final Settings settings;
    private final Function<String, String> env;
    private final Map<String, String> custom = new java.util.concurrent.ConcurrentHashMap<>();
    private Path cachedPath;
    private long cachedMillis = Long.MIN_VALUE;
    private long cachedSize = -1;
    private Map<String, String> cachedValues = Map.of();

    public KeyResolver(Settings settings, Function<String, String> env) {
        this.settings = settings;
        this.env = env;
    }

    /** The key's value, or empty if it is in neither the environment nor the keys file. */
    @Override
    public Optional<String> get(String name) {
        requireKnown(name);
        String typed = custom.get(name);
        if (typed != null) {
            return Optional.of(typed);
        }
        if (settings.customKeysOnly()) {
            return Optional.empty();
        }
        String fromEnv = env.apply(name);
        if (fromEnv != null && !fromEnv.isBlank()) {
            Secrets.register(fromEnv);
            return Optional.of(fromEnv);
        }
        String fromFile = fileValues().get(name);
        if (fromFile != null) {
            Secrets.register(fromFile);
            return Optional.of(fromFile);
        }
        return Optional.empty();
    }

    /** Where the key was found, without reading its value into any text. */
    public Source source(String name) {
        requireKnown(name);
        if (custom.containsKey(name)) {
            return Source.CUSTOM;
        }
        if (settings.customKeysOnly()) {
            return Source.MISSING;
        }
        String fromEnv = env.apply(name);
        if (fromEnv != null && !fromEnv.isBlank()) {
            return Source.ENVIRONMENT;
        }
        return fileValues().containsKey(name) ? Source.FILE : Source.MISSING;
    }

    /**
     * Sets a key typed by the user. The value is trimmed; blank or null clears it. A value with a line break or any
     * other control character is rejected, and the message does not repeat it. The value is registered for redaction.
     */
    public void setCustom(String name, String value) {
        requireKnown(name);
        String v = value == null ? "" : value.strip();
        if (v.isEmpty()) {
            custom.remove(name);
            return;
        }
        for (int i = 0; i < v.length(); i++) {
            if (Character.isISOControl(v.charAt(i))) {
                throw new IllegalArgumentException("a key cannot contain a line break or other control character");
            }
        }
        custom.put(name, v);
        Secrets.register(v);
    }

    /** Forgets the typed value for a key, so the environment and the keys file apply again. */
    public void clearCustom(String name) {
        requireKnown(name);
        custom.remove(name);
    }

    /** A copy of the typed values, for saving them to a {@link KeyVault}. Treat it as secret. */
    public Map<String, String> customValues() {
        return new java.util.LinkedHashMap<>(custom);
    }

    private static void requireKnown(String name) {
        if (!KeyNames.ALL.contains(name)) {
            throw new IllegalArgumentException("not a key this plugin uses");
        }
    }

    /** The keys file's values, re-read only when the path, modification time or size change. */
    private synchronized Map<String, String> fileValues() {
        Path path = KeysFile.expand(settings.keysFile());
        long millis = Long.MIN_VALUE;
        long size = -1;
        try {
            BasicFileAttributes a = Files.readAttributes(path, BasicFileAttributes.class);
            millis = a.lastModifiedTime().toMillis();
            size = a.size();
        } catch (IOException e) {
            // missing or unreadable: cached as "no file" below
        }
        if (!path.equals(cachedPath) || millis != cachedMillis || size != cachedSize) {
            cachedPath = path;
            cachedMillis = millis;
            cachedSize = size;
            cachedValues = size < 0 ? Map.of()
                    : KeysFile.parse(path, Set.copyOf(KeyNames.ALL), w -> LOG.log(System.Logger.Level.WARNING, w));
        }
        return cachedValues;
    }

    @Override
    public String toString() {
        return "KeyResolver";
    }
}
