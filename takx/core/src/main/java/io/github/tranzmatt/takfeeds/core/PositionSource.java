package io.github.tranzmatt.takfeeds.core;

import java.util.Optional;

/** Where the user is right now, if known (for example the TAKX client's own location). */
public interface PositionSource {
    Optional<Fix> current();
}
