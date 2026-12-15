package io.github.tranzmatt.takfeeds.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads API keys from a plain {@code NAME=value} file such as {@code ~/.bashrc.keys}. The file is <em>parsed</em>,
 * never executed, and only the names asked for are read. Same rules as the Python tool's {@code keys.py}.
 */
public final class KeysFile {
    private static final Pattern LINE = Pattern.compile("^\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)=(.*)$");
    private static final Pattern COMMENT = Pattern.compile("\\s+#");

    private KeysFile() {}

    /**
     * The values for the {@code wanted} names. Supports {@code NAME=value} and {@code export NAME=value}, single or
     * double quotes (text after the closing quote is dropped) and a trailing {@code  # comment}. Empty values,
     * values needing shell expansion and unterminated quotes are skipped. Problems go to {@code warn}, which gets
     * names and reasons but never a value.
     */
    public static Map<String, String> parse(Path file, Set<String> wanted, Consumer<String> warn) {
        Map<String, String> found = new HashMap<>();
        String text;
        try {
            text = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn.accept("keys file " + file + " unreadable: " + e.getClass().getSimpleName());
            return found;
        }
        for (String line : text.split("\\R")) {
            Matcher m = LINE.matcher(line);
            if (!m.matches() || !wanted.contains(m.group(1))) {
                continue;
            }
            String name = m.group(1);
            String raw = m.group(2).strip();
            String value;
            if (raw.startsWith("'") || raw.startsWith("\"")) {
                int end = raw.indexOf(raw.charAt(0), 1);
                if (end < 0) {
                    warn.accept("keys file: " + name + " has an unterminated quote; ignoring it");
                    continue;
                }
                value = raw.substring(1, end);
            } else {
                value = COMMENT.split(raw, 2)[0].strip();
            }
            if (value.contains("$(") || value.contains("`") || value.contains("${") || value.startsWith("$")) {
                warn.accept("keys file: " + name + " uses shell expansion, which is not supported; ignoring it");
                continue;
            }
            if (!value.isEmpty()) {
                found.put(name, value);
            }
        }
        return found;
    }

    /** A path as typed by the user: a leading {@code ~} means the home folder. */
    public static Path expand(String path) {
        String home = System.getProperty("user.home");
        if (path.equals("~")) {
            return Path.of(home);
        }
        if (path.startsWith("~/") || path.startsWith("~\\")) {
            return Path.of(home, path.substring(2));
        }
        return Path.of(path);
    }
}
