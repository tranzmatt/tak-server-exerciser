package io.github.tranzmatt.takfeeds.plugin;

import gov.tak.api.location.ILocationProviderManager;
import gov.tak.api.maps.coords.GeoPoint;
import gov.tak.api.maps.coords.GeoPointMetaData;
import io.github.tranzmatt.takfeeds.core.Fix;
import io.github.tranzmatt.takfeeds.core.PositionSource;
import java.util.Optional;

/** The TAKX client's own location (whatever provider it is using: its GPS plugin, gpsd, a fixed point). */
final class ClientLocationSource implements PositionSource {
    private final ILocationProviderManager locations;

    ClientLocationSource(ILocationProviderManager locations) {
        this.locations = locations;
    }

    @Override
    public Optional<Fix> current() {
        GeoPointMetaData meta = locations.getCurrentLocation();
        GeoPoint point = meta == null ? null : meta.get();
        if (point == null) {
            return Optional.empty();
        }
        return Fix.fromReceiver(point.getLatitude(), point.getLongitude());
    }
}
