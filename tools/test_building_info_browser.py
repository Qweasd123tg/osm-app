"""House numbers and popup details on real MapLibre with bounded local fixtures."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
import math
from pathlib import Path
import threading
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_offline_basemap_browser import field, varint


def integer(number, value):
    return varint(number * 8) + varint(value)


def zigzag(value):
    return value * 2 if value >= 0 else -value * 2 - 1


def feature(kind, commands, tags):
    return integer(1, 1) + field(2, bytes(tags)) + integer(3, kind) + field(4, b"".join(map(varint, commands)))


def layer(name, geometry, key, value):
    return field(3, field(1, name) + field(2, geometry) + field(3, key) + field(4, value)
                 + integer(5, 4096) + integer(15, 2))


def fixture_tile(center):
    longitude, latitude = center
    x = (longitude + 180) / 360 * 2**14
    y = (1 - math.asinh(math.tan(math.radians(latitude))) / math.pi) / 2 * 2**14
    tx, ty = int(x), int(y)
    cx, cy = round((x - tx) * 4096), round((y - ty) * 4096)
    poly = feature(3, [9, zigzag(cx - 32), zigzag(cy - 28), 26, 128, 0, 0, 112, 127, 0, 15], [0, 0])
    point = feature(1, [9, zigzag(cx), zigzag(cy)], [0, 0])
    tile = layer(b"building", poly, b"render_height", integer(5, 27))
    tile += layer(b"housenumber", point, b"housenumber", field(1, b"46"))
    return f"/fixture-tiles/14/{tx}/{ty}.pbf", tile


def fixture_glyphs():
    # Layout needs glyph metrics and the bitmap border, with no font server.
    glyphs = b""
    for character in "0123456789":
        glyph = integer(1, ord(character)) + field(2, bytes([255] * (12 * 16)))
        glyph += integer(3, 6) + integer(4, 10) + integer(5, 0) + integer(6, 20) + integer(7, 7)
        glyphs += field(3, glyph)
    return field(1, glyphs)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    center = [30.32, 59.9]
    fixture_path, tile = fixture_tile(center)
    reverse_requests = []
    errors = []

    def network(route):
        url = urlparse(route.request.url)
        headers = {"Access-Control-Allow-Origin": "*"}
        if url.path.startswith("/fixture-tiles/"):
            route.fulfill(body=tile if url.path == fixture_path else b"", content_type="application/x-protobuf")
        elif route.request.url.startswith(origin):
            route.continue_()
        elif url.netloc == "tiles.openfreemap.org" and url.path == "/planet":
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                                "tiles": [origin + "/fixture-tiles/{z}/{x}/{y}.pbf"]}, headers=headers)
        elif url.path.startswith("/fonts/"):
            route.fulfill(body=fixture_glyphs(), content_type="application/x-protobuf", headers=headers)
        elif url.netloc == "photon.komoot.io" and url.path == "/reverse":
            reverse_requests.append(route.request.url)
            route.fulfill(json={"features": [{"geometry": {"type": "Point", "coordinates": center},
                "properties": {"street": "Лесной проспект", "housenumber": "46"}}]}, headers=headers)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, color_scheme="light")
            context.route("**/*", network)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.locator("#loading").wait_for(state="hidden")
            page.evaluate("center => {closeSheet(); map.jumpTo({center, zoom: 15.75, pitch: 0, bearing: 0});}", center)
            page.wait_for_function("map.queryRenderedFeatures({layers:['base-light:building']}).length > 0")
            assert page.evaluate("map.queryRenderedFeatures({layers:['base-light:housenumber']}).length") == 0
            page.evaluate("map.jumpTo({zoom: 16.25})")
            page.wait_for_function("map.queryRenderedFeatures({layers:['base-light:housenumber']}).some(f => f.properties.housenumber==='46')")
            page.evaluate("map.jumpTo({zoom: 17.5})")
            page.wait_for_function("map.queryRenderedFeatures({layers:['base-light:housenumber']}).some(f => f.properties.housenumber==='46')")
            page.mouse.click(195, 422)
            popup = page.locator(".maplibregl-popup")
            popup.get_by_text("Дом 46", exact=True).wait_for()
            assert popup.get_by_text("Высота: ≈ 27 м", exact=True).is_visible()
            popup.get_by_text("Рядом: Лесной проспект 46", exact=True).wait_for()
            assert len(reverse_requests) == 1
            popup.locator(".maplibregl-popup-close-button").click()

            # A local building retains its exact tagged address and details.
            page.evaluate("""() => {
                map.getSource('buildings').setData({type:'FeatureCollection',features:[{
                    type:'Feature', properties:{house_number:'12', street:'Лесной проспект',
                        building_type:'apartments', levels:9, height:27, height_source:'levels'},
                    geometry:{type:'Polygon', coordinates:[[[30.3197,59.89985],[30.3203,59.89985],
                        [30.3203,59.90015],[30.3197,59.90015],[30.3197,59.89985]]]}
                }]});
                state.buildings=true;
                updateBuildingVisibility();
            }""")
            page.wait_for_function("map.queryRenderedFeatures({layers:['building-numbers']}).some(f => f.properties.house_number==='12')")
            page.mouse.click(195, 422)
            popup.get_by_text("Лесной проспект, 12", exact=True).wait_for()
            assert popup.get_by_text("Многоквартирный дом", exact=True).is_visible()
            assert popup.get_by_text("Этажей: 9", exact=True).is_visible()
            assert popup.get_by_text("Высота: ≈ 27 м", exact=True).is_visible()
            assert len(reverse_requests) == 1
            popup.locator(".maplibregl-popup-close-button").click()
            page.locator("#route-open").click()
            page.get_by_role("button", name="Выбрать начало на карте", exact=True).click()
            page.mouse.click(195, 422)
            assert not popup.is_visible()
            assert len(reverse_requests) == 1
            page.keyboard.press("Escape")
            page.evaluate("routingUI.close()")

            # Numbers keep their draw order above extruded buildings.
            page.evaluate("map.jumpTo({pitch:40}); themePreference='dark'; applyTheme()")
            page.wait_for_function("map.queryRenderedFeatures({layers:['building-numbers']}).length > 0")
            order = page.evaluate("map.getStyle().layers.map(l=>l.id)")
            for label in ["building-numbers", "base-dark:housenumber"]:
                assert order.index("buildings-3d") < order.index(label) < order.index("route-lines-anchor")

            page.evaluate("""() => {
                // The fixture supplies a tile directly, without a city-pack
                // manifest or a native tile request running in the background.
                map.off('moveend', scheduleViewportTiles);
                clearTimeout(viewport.timer);
                // Explicit local height provenance selects the local layer
                // even when the vector basemap contains its own buildings.
                state.confidence = true;
                const buildings = map.getSource('buildings')._data;
                addViewportTile('15/19147/9528', {buildings, featureCount:buildings.features.length});
                // Finish the visible grid before the viewport can take
                // ownership of labels from the already rendered scene.
                const bounds = viewportBounds();
                for (const cell of desiredViewportTiles(bounds, bounds, 15).values()) {
                    if (!viewport.loaded.has(cell.id)) addViewportTile(cell.id, {
                        buildings:{type:'FeatureCollection',features:[]},featureCount:0
                    });
                }
                applyMapState();
            }""")
            page.wait_for_function("""() => {
                const {numbers} = viewportLayerIds('15/19147/9528');
                return map.queryRenderedFeatures({layers:[numbers]}).some(f => f.properties.house_number==='12');
            }""")
            layer_state = page.evaluate("""() => {
                const {extrusion,numbers} = viewportLayerIds('15/19147/9528');
                const order = map.getStyle().layers.map(l=>l.id);
                return {extrusion:order.indexOf(extrusion), numbers:order.indexOf(numbers), route:order.indexOf('route-lines-anchor'),
                    sceneVisibility:map.getLayoutProperty('building-numbers','visibility')};
            }""")
            assert 0 <= layer_state['extrusion'] < layer_state['numbers'] < layer_state['route'], layer_state
            assert layer_state['sceneVisibility'] == 'none', layer_state
            page.evaluate("""() => {
                discardViewportTiles(true);
                applyMapState();
            }""")
            assert page.evaluate("""() => {
                const {source,numbers} = viewportLayerIds('15/19147/9528');
                return !map.getSource(source) && !map.getLayer(numbers);
            }""")
            page.wait_for_function("map.queryRenderedFeatures({layers:['building-numbers']}).length > 0")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Building info OK: number visibility at zoom 16+, vector and local details, routing click ownership")


if __name__ == "__main__":
    main()
