package app.sloi.map;

import org.json.JSONException;

import java.io.IOException;

/** Foreground map lookup near the last confirmed position of the watched vehicle. */
final class VehicleWatchLocator {
    private static final int SEARCH_RADIUS_METRES = 1200;

    private VehicleWatchLocator() {}

    static VehicleWatchFeed.Position locate(VehicleWatchFeed.Request watch, double lon, double lat)
            throws IOException, JSONException {
        return select(watch, VehicleWatchFeed.fetchNear(watch, lon, lat, SEARCH_RADIUS_METRES));
    }

    // Reject a truncated or ambiguous page. Only the independently polled
    // target area can drive the arrival notification in VehicleWatchService.
    static VehicleWatchFeed.Position select(VehicleWatchFeed.Request watch, VehicleWatchFeed.Page page) {
        if (page == null || page.data().length() >= VehicleWatchFeed.PAGE_LIMIT) return null;
        VehicleWatchFeed.Position fix = VehicleWatchFeed.latest(watch, page.data(), page.referenceTime());
        return fix != null && fix.mapPosition(watch, page.referenceTime()) != null ? fix : null;
    }
}
