package io.github.tranzmatt.takfeeds.core;

import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.regex.Pattern;

/**
 * Keeps API keys out of logs and error messages. Values are registered when they are read; {@link #redact}
 * then masks them wherever they appear, and masks the value of any key-like query parameter regardless.
 */
public final class Secrets {
    private static final int MIN_LENGTH = 6;
    private static final Pattern SECRET_PARAM = Pattern.compile("([?&](?:key|api_?key|token|access_token)=)[^&\\s]+", Pattern.CASE_INSENSITIVE);
    private static final Set<String> REGISTERED = new CopyOnWriteArraySet<>();

    private Secrets() {}

    /** Remembers a secret so {@link #redact} can hide it. Values shorter than 6 characters are ignored. */
    public static void register(String value) {
        if (value != null && value.length() >= MIN_LENGTH) {
            REGISTERED.add(value);
        }
    }

    /** The text with every registered secret and every key-like query parameter value replaced by {@code ***}. */
    public static String redact(String text) {
        if (text == null) {
            return null;
        }
        String out = text;
        for (String secret : REGISTERED) {
            out = out.replace(secret, "***");
        }
        return SECRET_PARAM.matcher(out).replaceAll("$1***");
    }
}
