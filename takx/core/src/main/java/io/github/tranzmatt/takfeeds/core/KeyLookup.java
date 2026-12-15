package io.github.tranzmatt.takfeeds.core;

import java.util.Optional;

/** Finds an API key by its name (such as {@code TOMTOM_API_KEY}); empty when no source has it. Never log the result. */
@FunctionalInterface
public interface KeyLookup {
    Optional<String> get(String name);
}
