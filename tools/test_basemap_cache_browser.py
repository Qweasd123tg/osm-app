"""Full client: ordinary movement should preserve OpenMapTiles and its cached views."""
import argparse
from collections import Counter
from functools import partial
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_offline_basemap_browser import water_tile


PLANET = "https://tiles.openfreemap.org/planet"
TILES = PLANET + "/fixture/"
CORS = {"Access-Control-Allow-Origin": "*"}
A, B = 59.93, 59.97
NO_INVALIDATION = dict(reloads=0, resets=0, heights=0)
VOLUME_METERS = [
    ["max", 0, ["min", 850, ["to-number", ["get", field], 0]]]
    for field in ("render_height", "render_min_height")
]


def move(page, latitude, zoom, pitch=0):
    page.evaluate("""camera => {
        window.viewSettled = false;
        map.once('idle', () => {window.viewSettled = true});
        map.jumpTo(camera);
    }""", dict(center=[30.33, latitude], zoom=zoom, pitch=pitch))
    page.wait_for_function("viewSettled")
    assert page.evaluate("map.queryRenderedFeatures([195,422], {layers:['base-light:water']}).length > 0")


def check_cache(browser, origin):
    context = browser.new_context(viewport={"width": 390, "height": 844}, reduced_motion="reduce")
    start = dict(center=[30.33, A], zoom=14.25, pitch=0, bearing=0)
    context.add_init_script(f"localStorage.setItem('sloi-map-camera', JSON.stringify({json.dumps(start)}))")
    requests, errors = Counter(), []

    def handle(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif url == PLANET:
            requests[url] += 1
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                                "tiles": [TILES + "{z}/{x}/{y}.pbf"]}, headers=CORS)
        elif url.startswith(TILES):
            requests[url] += 1
            route.fulfill(body=water_tile(), content_type="application/x-protobuf", headers=CORS)
        else:
            route.abort()

    context.route("**/*", handle)  # Disables browser HTTP caching. Reuse must come from MapLibre.
    page = context.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    page.wait_for_function("""map.loaded() && !map.isMoving() &&
        map.queryRenderedFeatures([195,422], {layers:['base-light:water']}).length > 0""")
    page.evaluate("""() => {
        const cache = map.style.sourceCaches.openmaptiles;
        const reload = cache.reload.bind(cache), reset = cache._cache.reset.bind(cache._cache);
        const paint = map.setPaintProperty.bind(map);
        window.stats = {reloads:0, resets:0, heights:0};
        cache.reload = (...args) => {stats.reloads++; return reload(...args)};
        cache._cache.reset = (...args) => {stats.resets++; return reset(...args)};
        map.setPaintProperty = (layer, key, ...args) => {
            if (layer === 'basemap-volumes' && ['fill-extrusion-height','fill-extrusion-base'].includes(key))
                stats.heights++;
            return paint(layer, key, ...args);
        };
        window.volumeMeters = () => ['height','base'].map(key =>
            map.getPaintProperty('basemap-volumes', 'fill-extrusion-' + key));
    }""")
    assert page.evaluate("state.mode") == "2d"
    initial = requests.copy()
    move(page, B, 14.25)
    assert requests - initial, "B must expose previously unseen tiles"
    warmed = requests.copy()
    move(page, A, 14.25)
    first_return = requests - warmed
    # The first overscaled z15 visits may fetch the same canonical z14 URLs
    # with different overscaled tile IDs. Revisiting the warm z14 views must not.
    move(page, B, 15.25)
    move(page, A, 15.25)
    warmed = requests.copy()
    move(page, B, 14.25)
    move(page, A, 14.25)
    assert page.evaluate("stats") == NO_INVALIDATION, page.evaluate("stats")
    assert not first_return and requests == warmed, (first_return, requests - warmed)
    assert requests[PLANET] == 1

    move(page, A, 16, 40)
    assert page.evaluate("state.mode==='3d' && map.getLayoutProperty('basemap-volumes','visibility')!=='none'")
    assert page.evaluate("volumeMeters()") == VOLUME_METERS, page.evaluate("volumeMeters()")
    page.evaluate("window.stats = {reloads:0, resets:0, heights:0}")
    # Moving far enough to change the ground scale used to replace both
    # expressions, invalidating all cached vector tiles during a pan.
    for latitude, zoom in [(A + .001, 16), (45, 16), (45, 15), (A, 15), (A, 16)]:
        move(page, latitude, zoom, 40)
        assert page.evaluate("stats") == NO_INVALIDATION, (latitude, zoom, page.evaluate("stats"))
        assert page.evaluate("volumeMeters()") == VOLUME_METERS
        assert abs(page.evaluate("map.getPitch()") - 40) < .01
    # The transition to full opacity must not invalidate the source either.
    full = page.evaluate("state.buildingOpacity")
    previous = 0
    for scale in [240, 225, 210, 200]:
        zoom = page.evaluate("([lat, meters]) => Math.log2(SloiMapCamera.scaleMeters(lat,0)/meters)", [A, scale])
        move(page, A, zoom, 40)
        assert page.evaluate("volumeMeters()") == VOLUME_METERS
        assert page.evaluate("stats") == NO_INVALIDATION, page.evaluate("stats")
        alpha = page.evaluate("map.getLayer('basemap-volumes').paint.get('fill-extrusion-opacity')")
        assert previous < alpha <= full, (scale, previous, alpha, full)
        previous = alpha
    assert abs(previous - full) < 1e-6
    # Panning or changing the pitch used to invalidate the shared source at
    # the 3D threshold, even when no building data had changed.
    page.evaluate("window.stats = {reloads:0, resets:0, heights:0}")
    opacity = "map.getLayer('basemap-volumes').paint.get('fill-extrusion-opacity')"
    for zoom, pitch, shown in [(15, 0, False), (15, 40, True), (12, 40, False),
                               (15, 40, True), (15, 0, False)]:
        move(page, A, zoom, pitch)
        assert (page.evaluate(opacity) > 0) == shown, (zoom, pitch, page.evaluate(opacity))
    assert page.evaluate("stats") == NO_INVALIDATION, page.evaluate("stats")
    assert requests[PLANET] == 1
    assert not errors, errors
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with sync_playwright() as playwright:
                browser = playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                check_cache(browser, f"http://127.0.0.1:{server.server_port}")
                browser.close()
        finally:
            server.shutdown()
    print("Basemap cache OK: warm returns, six 2D pans with zoom, fixed 3D metres and no resets across latitudes")


if __name__ == "__main__":
    main()
