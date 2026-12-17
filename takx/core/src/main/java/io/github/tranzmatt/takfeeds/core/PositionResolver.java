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

    private enum Source { CLIENT, GPSD, PIN_FALLBACK, PIN_FALLBACK_GPSD, PIN, NONE_CLIENT_MODE, NONE_GPSD_MODE, NONE_PINNED_MODE, FOLLOW }

    private record Resolution(Source source, Fix fix, Follow.Target target) {
        Resolution(Source source, Fix fix) {
            this(source, fix, null);
        }
    }

    /** A followed item quieter than this is said to be so. */
    private static final long QUIET_MINUTES = 2;

    private final Settings settings;
    private final PositionSource client;
    private final PositionSource gpsd;
    private final Consumer<String> onChange;
    private final Supplier<Optional<Follow.Target>> follow;
    private Source last;
    private Fix anchor;

    public PositionResolver(Settings settings, PositionSource client, PositionSource gpsd, Consumer<String> onChange) {
        this(settings, client, gpsd, onChange, Optional::empty);
    }

    /** @param follow the item being followed, which while present is used whatever the position mode. */
    public PositionResolver(Settings settings, PositionSource client, PositionSource gpsd, Consumer<String> onChange,
            Supplier<Optional<Follow.Target>> follow) {
        this.follow = follow;
        this.settings = settings;
        this.client = client;
        this.gpsd = gpsd;
        this.onChange = onChange;
    }

    /** The areas to poll now: one, or none when there is no position. */
    public List<Area> areas() {
        Area area;
        String message = null;
        synchronized (this) {
            Resolution r = resolve(true);
            area = r.fix() == null ? null
                    : new Area(areaName(r.source()), r.fix().lat(), r.fix().lon(), settings.radiusKm());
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

    /** Whether an item is being followed. */
    public boolean following() {
        return follow.get().isPresent();
    }

    /** One line for the panel, e.g. {@code Client location 27.95, -82.46 (150 km)}. Does not change any state. */
    public synchronized String describe() {
        Resolution r = resolve(false);
        String where = r.fix() == null ? "" : Fmt.fixed(r.fix().lat(), 2) + ", " + Fmt.fixed(r.fix().lon(), 2) + " ("
                + radiusText(settings.radiusKm()) + ")";
        return switch (r.source()) {
            case FOLLOW -> "Following " + shortName(r.target().name()) + " " + where
                    + (r.target().quiet().toMinutes() > QUIET_MINUTES
                            ? ": last report " + r.target().quiet().toMinutes() + " min ago" : "");
            case CLIENT -> "Client location " + where;
            case GPSD -> "gpsd " + where;
            case PIN_FALLBACK_GPSD -> "Pinned spot " + where + ": gpsd has no fix";
            case PIN_FALLBACK -> "Pinned spot " + where + ": client has no fix";
            case PIN -> "Pinned spot " + where;
            case NONE_CLIENT_MODE -> "No position: client has no fix and no spot is pinned";
            case NONE_GPSD_MODE -> "No position: gpsd has no fix and no spot is pinned";
            case NONE_PINNED_MODE -> "No position: no spot is pinned";
        };
    }

    private static String areaName(Source s) {
        return switch (s) {
            case FOLLOW -> "followed";
            case CLIENT -> "client";
            case GPSD -> "gpsd";
            default -> "pinned";
        };
    }

    private static String sentence(Source s) {
        return switch (s) {
            case FOLLOW -> "Following the picked item"; // no name: this goes to the log
            case CLIENT -> "Using the client location";
            case GPSD -> "Using gpsd";
            case PIN_FALLBACK_GPSD -> "Using the pinned spot: gpsd has no fix";
            case NONE_GPSD_MODE -> "No position: gpsd has no fix and no spot is pinned";
            case PIN_FALLBACK -> "Using the pinned spot: client has no fix";
            case PIN -> "Using the pinned spot";
            case NONE_CLIENT_MODE -> "No position: client has no fix and no spot is pinned";
            case NONE_PINNED_MODE -> "No position: no spot is pinned";
        };
    }

    private static String shortName(String name) {
        return name.length() <= 40 ? name : name.substring(0, 39) + "…";
    }

    private static String radiusText(double km) {
        return (km == Math.rint(km) ? Fmt.fixed(km, 0) : Fmt.fixed(km, 1)) + " km";
    }

    /** The area centre to use for a moving position: the last one unless it has really moved. */
    private Fix smoothed(Fix now, boolean commit) {
        double threshold = Math.max(MIN_MOVE_KM, MOVE_FRACTION * settings.radiusKm());
        if (anchor != null && Geo.distanceKm(anchor.lat(), anchor.lon(), now.lat(), now.lon()) <= threshold) {
            return anchor;
        }
        if (commit) {
            anchor = now;
        }
        return now;
    }

    /** Chooses the source and fix; with {@code commit} also remembers the area centre for jitter smoothing. */
    private Resolution resolve(boolean commit) {
        PositionMode mode = settings.mode();
        Optional<Fix> pin = settings.pin();
        Optional<Follow.Target> target = follow.get();
        if (target.isPresent()) {
            return new Resolution(Source.FOLLOW, smoothed(target.get().fix(), commit), target.get());
        }
        if (mode == PositionMode.CLIENT || mode == PositionMode.GPSD) {
            Optional<Fix> fix = liveFix(mode == PositionMode.GPSD ? gpsd : client);
            if (fix.isPresent()) {
                return new Resolution(mode == PositionMode.GPSD ? Source.GPSD : Source.CLIENT, smoothed(fix.get(), commit));
            }
        }
        if (commit) {
            anchor = null;
        }
        if (pin.isPresent()) {
            return new Resolution(switch (mode) {
                case CLIENT -> Source.PIN_FALLBACK;
                case GPSD -> Source.PIN_FALLBACK_GPSD;
                case PINNED -> Source.PIN;
            }, pin.get());
        }
        return new Resolution(switch (mode) {
            case CLIENT -> Source.NONE_CLIENT_MODE;
            case GPSD -> Source.NONE_GPSD_MODE;
            case PINNED -> Source.NONE_PINNED_MODE;
        }, null);
    }

    private static Optional<Fix> liveFix(PositionSource source) {
        try {
            Optional<Fix> f = source.current();
            return f == null ? Optional.empty() : f;
        } catch (RuntimeException e) {
            return Optional.empty(); // a broken position source is the same as no fix
        }
    }
}
