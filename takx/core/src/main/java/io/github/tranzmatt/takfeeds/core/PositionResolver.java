package io.github.tranzmatt.takfeeds.core;

import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Decides where feeds should look: the client's location, or a pinned spot, per {@link Settings}.
 *
 * <p>Small GPS jitter keeps returning an <em>equal</em> {@link Area}, so the controller does not treat every
 * tiny move as a new place and throw away work in flight. The area only moves once the client is more than
 * 5% of the radius (at least 0.25 km) from where the area is centred.
 */
public final class PositionResolver implements Supplier<List<Area>> {
    private static final double MIN_MOVE_KM = 0.25;
    private static final double MOVE_FRACTION = 0.05;

    private enum Source { CLIENT, PIN_FALLBACK, PIN, NONE_CLIENT_MODE, NONE_PINNED_MODE }

    private record Resolution(Source source, Fix fix) {}

    private final Settings settings;
    private final PositionSource client;
    private final Consumer<String> onChange;
    private Source last;
    private Fix anchor;

    public PositionResolver(Settings settings, PositionSource client, Consumer<String> onChange) {
        this.settings = settings;
        this.client = client;
        this.onChange = onChange;
    }

    /** The areas to poll now: one, or none when there is no position. */
    public List<Area> areas() {
        Area area;
        String message = null;
        synchronized (this) {
            Resolution r = resolve(true);
            area = r.fix() == null ? null
                    : new Area(r.source() == Source.CLIENT ? "client" : "pinned", r.fix().lat(), r.fix().lon(), settings.radiusKm());
            if (r.source() != last) {
                last = r.source();
                message = sentence(r.source());
            }
        }
        if (message != null) {
            try {
                onChange.accept(message);
            } catch (RuntimeException e) {
                System.getLogger("tak-feeds").log(System.Logger.Level.WARNING, "position message listener failed: {0}", e.toString());
            }
        }
        return area == null ? List.of() : List.of(area);
    }

    @Override
    public List<Area> get() {
        return areas();
    }

    /** One line for the panel, e.g. {@code Client location 27.95, -82.46 (150 km)}. Does not change any state. */
    public synchronized String describe() {
        Resolution r = resolve(false);
        String where = r.fix() == null ? "" : Fmt.fixed(r.fix().lat(), 2) + ", " + Fmt.fixed(r.fix().lon(), 2) + " ("
                + radiusText(settings.radiusKm()) + ")";
        return switch (r.source()) {
            case CLIENT -> "Client location " + where;
            case PIN_FALLBACK -> "Pinned spot " + where + ": client has no fix";
            case PIN -> "Pinned spot " + where;
            case NONE_CLIENT_MODE -> "No position: client has no fix and no spot is pinned";
            case NONE_PINNED_MODE -> "No position: no spot is pinned";
        };
    }

    private static String sentence(Source s) {
        return switch (s) {
            case CLIENT -> "Using the client location";
            case PIN_FALLBACK -> "Using the pinned spot: client has no fix";
            case PIN -> "Using the pinned spot";
            case NONE_CLIENT_MODE -> "No position: client has no fix and no spot is pinned";
            case NONE_PINNED_MODE -> "No position: no spot is pinned";
        };
    }

    private static String radiusText(double km) {
        return (km == Math.rint(km) ? Fmt.fixed(km, 0) : Fmt.fixed(km, 1)) + " km";
    }

    /** Chooses the source and fix; with {@code commit} also remembers the area centre for jitter smoothing. */
    private Resolution resolve(boolean commit) {
        PositionMode mode = settings.mode();
        Optional<Fix> pin = settings.pin();
        if (mode == PositionMode.CLIENT) {
            Optional<Fix> fix = clientFix();
            if (fix.isPresent()) {
                Fix use = fix.get();
                double threshold = Math.max(MIN_MOVE_KM, MOVE_FRACTION * settings.radiusKm());
                if (anchor != null && Geo.distanceKm(anchor.lat(), anchor.lon(), use.lat(), use.lon()) <= threshold) {
                    use = anchor;
                } else if (commit) {
                    anchor = use;
                }
                return new Resolution(Source.CLIENT, use);
            }
        }
        if (commit) {
            anchor = null;
        }
        if (pin.isPresent()) {
            return new Resolution(mode == PositionMode.CLIENT ? Source.PIN_FALLBACK : Source.PIN, pin.get());
        }
        return new Resolution(mode == PositionMode.CLIENT ? Source.NONE_CLIENT_MODE : Source.NONE_PINNED_MODE, null);
    }

    private Optional<Fix> clientFix() {
        try {
            Optional<Fix> f = client.current();
            return f == null ? Optional.empty() : f;
        } catch (RuntimeException e) {
            return Optional.empty(); // a broken location provider is the same as no fix
        }
    }
}
