"""A delayed online viewport must remain navigable using installed city streets."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
import json
import math
from pathlib import Path
import threading

from playwright.sync_api import Error, TimeoutError, expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_building_info_browser import feature, field, integer
from test_offline_basemap_browser import camera


PLANET = "https://tiles.openfreemap.org/planet"
ONLINE = PLANET + "/fixture/"
CITY = "https://appassets.androidplatform.net/city-map/v1-" + "c" * 32 + "/"
BOUNDS = [[30.042, 59.796], [30.63, 60.071]]
CORS = {"Access-Control-Allow-Origin": "*"}
LOCAL_NAME = "Улица из пакета"
ONLINE_NAME = "Сетевой проспект"


def street(name):
    # At the target centre the road is at y=1/2 of the z14 tile and y=3/4
    # of its z13 parent. The z10 overview crosses the same point at 23/32.
    rows = (2944,) if name == "Обзорная" else (1024, 2048, 3072)
    data = b"".join(field(2, feature(2, [9, 200, y * 2, 10, 7792, 0], [0, 0, 1, 1]))
                    for y in rows)
    data += field(3, b"class") + field(3, b"name")
    data += field(4, field(1, b"primary")) + field(4, field(1, name.encode()))
    return b"".join(field(3, field(1, layer) + data + integer(5, 4096) + integer(15, 2))
                    for layer in [b"transportation", b"transportation_name"])


def center(x):
    return [(x + .5) / 16384 * 360 - 180,
            math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * 4763.5 / 16384))))]


def verify(browser, origin):
    installed = dict(phase="ready", streetPhase="ready", rows=200, streetMap=dict(
        id="spb", bounds=BOUNDS, tileJsonUrl=CITY + "tilejson.json", name="Санкт-Петербург", bytes=58036224))
    initial = dict(center=center(9565), zoom=14.5, pitch=0, bearing=0)
    context = browser.new_context(viewport={"width": 390, "height": 844}, has_touch=True, is_mobile=True,
                                  reduced_motion="reduce")
    context.add_init_script(f"""
        localStorage.setItem('sloi-map-camera', JSON.stringify({json.dumps(initial)}));
        window.cityFixture = {json.dumps(installed)};
        window.AndroidHost = {{
            getOfflinePlacesState() {{ return JSON.stringify(cityFixture); }},
            listOfflinePlaces() {{ queueMicrotask(()=>SloiApp.onOfflinePlacesState(cityFixture)); }}
        }};
    """)
    pending, local, errors = [], [], []
    local_pending = []
    hold_detail = False
    delayed = False

    def online_tile(route):
        route.fulfill(body=street(ONLINE_NAME), content_type="application/x-protobuf", headers=CORS)

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif url == PLANET or url == CITY + "tilejson.json":
            prefix = ONLINE if url == PLANET else CITY + "tiles/"
            route.fulfill(json={"tilejson": "3.0.0", "tiles": [prefix + "{z}/{x}/{y}.pbf"],
                "bounds": BOUNDS[0] + BOUNDS[1], "minzoom": 8, "maxzoom": 14}, headers=CORS)
        elif url.startswith(CITY + "tiles/"):
            local.append(url)
            if hold_detail:
                local_pending.append(route)
            else:
                route.fulfill(body=street(LOCAL_NAME), content_type="application/x-protobuf", headers=CORS)
        elif url.startswith(CITY + "overview/10/"):
            local.append(url)
            route.fulfill(body=street("Обзорная"), content_type="application/x-protobuf", headers=CORS)
        elif url.startswith(ONLINE):
            if delayed:
                pending.append(route)
            else:
                online_tile(route)
        else:
            route.abort()

    def release():
        nonlocal delayed
        delayed = False
        for route in pending:
            try:
                online_tile(route)
            except Error:
                # MapLibre can discard requests when changing zoom or theme.
                if not route.request.failure:
                    raise
        pending.clear()

    context.route("**/*", intercept)
    page = context.new_page()
    page.set_default_timeout(15000)
    page.set_default_navigation_timeout(30000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    page.evaluate("""() => {
        window.visibleRoads = () => {
            const canvas = map.getCanvas(), x = canvas.clientWidth / 2, y = canvas.clientHeight / 2;
            const features = map.queryRenderedFeatures([[x-8,y-8],[x+8,y+8]]);
            return [...new Set(features.filter(f => f.sourceLayer === 'transportation'
                && f.layer.type === 'line' && f.layer.paint['line-opacity'] !== 0)
                .map(f => f.properties.name))];
        };
    }""")
    page.wait_for_function("name => visibleRoads().includes(name)", arg=ONLINE_NAME)
    original_layers = page.evaluate("map.getStyle().layers.map(layer=>layer.id)")
    delayed = True

    # Cross seven whole tiles, then change the requested tile zoom without
    # resolving the online requests. A cached neighbour cannot fill this gap.
    for zoom, tile in [(14.5, "14/9572/4763.pbf"), (13.5, "13/4786/2381.pbf")]:
        with page.expect_request(ONLINE + tile):
            page.evaluate("view=>{ map.jumpTo(view); }", dict(center=center(9572), zoom=zoom))
        before = camera(page)
        try:
            # Shorter than the old 3.2s fallback, which waited for a failure.
            page.wait_for_function("name => visibleRoads().includes(name)", arg=LOCAL_NAME, timeout=2000)
        except TimeoutError as error:
            raise AssertionError(dict(zoom=zoom, rendered=page.evaluate("visibleRoads()"),
                pending=[r.request.url for r in pending], local=local)) from error
        assert any(r.request.url == ONLINE + tile for r in pending)
        assert ONLINE_NAME not in page.evaluate("visibleRoads()")
        assert camera(page) == before
        expect(page.locator("#connection")).to_be_hidden()

    page.evaluate("""() => {
        window.blankFrames = 0;
        window.checkRoads = () => { if (!visibleRoads().length) blankFrames++; };
        map.on('render', checkRoads);
    }""")
    release()
    only_online = "name => visibleRoads().length === 1 && visibleRoads()[0] === name"
    page.wait_for_function(only_online, arg=ONLINE_NAME)
    page.evaluate("map.off('render',checkRoads); void 0")
    assert not page.evaluate("blankFrames"), "A frame lost all roads during handover"
    assert camera(page) == before
    assert page.evaluate("map.getStyle().layers.map(layer=>layer.id)") == original_layers
    expect(page.locator("#connection")).to_be_hidden()

    # Move to a third uncached area and change the system theme while local
    # roads are visible. Locate the preview by its revision URL, not a layer ID.
    delayed = True
    hold_detail = True
    overview = CITY + "overview/10/598/297.pbf"
    assert local.count(overview) == 1
    with page.expect_request(ONLINE + "14/9579/4763.pbf"):
        page.evaluate("point=>{map.jumpTo({center:point,zoom:14.5})}", center(9579))
    # Without either set of detailed tiles, the already-parsed parent still
    # supplies the road. The worker should not issue another overview request.
    page.wait_for_function(only_online, arg="Обзорная", timeout=2000)
    assert local_pending and local.count(overview) == 1
    hold_detail = False
    for route in local_pending:
        route.fulfill(body=street(LOCAL_NAME), content_type="application/x-protobuf", headers=CORS)
    page.wait_for_function(only_online, arg=LOCAL_NAME, timeout=2000)
    before = camera(page)
    preview = page.evaluate("""prefix => {
        const {sources, layers} = map.getStyle();
        const ids = Object.keys(sources).filter(id => sources[id].tiles?.some(url => url.startsWith(prefix)));
        const roads = layers.filter(l => ids.includes(l.source) && l['source-layer'] === 'transportation');
        return {ids, roads:roads.map(l=>l.id), layers:layers.filter(l=>ids.includes(l.source)).map(l=>l.id)};
    }""", CITY)
    assert len(preview["ids"]) == len(preview["roads"]) == 2, preview
    assert any(url.startswith(CITY + "overview/10/") for url in local)
    road = preview["roads"][-1]
    light = page.evaluate("id => map.getPaintProperty(id, 'line-color')", road)
    page.emulate_media(color_scheme="dark")
    page.wait_for_function("name => state.basemap === 'dark' && visibleRoads().includes(name)", arg=LOCAL_NAME)
    assert page.evaluate("id => map.getPaintProperty(id, 'line-color')", road) != light
    assert camera(page) == before
    assert page.evaluate("map.getStyle().layers.map(layer=>layer.id)") == original_layers

    # Remove the active revision while connected, before the online response.
    assert page.evaluate("navigator.onLine")
    page.evaluate("""() => {
        cityFixture.streetMap = null;
        cityFixture.streetPhase = 'empty';
        SloiApp.onOfflinePlacesState(cityFixture);
    }""")
    page.wait_for_function("ids => ids.every(id => !map.getSource(id))", arg=preview["ids"])
    remaining = [layer for layer in original_layers if layer not in preview["layers"]]
    assert page.evaluate("map.getStyle().layers.map(layer=>layer.id)") == remaining
    release()
    page.wait_for_function(only_online, arg=ONLINE_NAME)
    previous = len(local)
    page.emulate_media(color_scheme="light")
    page.wait_for_function("name => state.basemap === 'light' && visibleRoads().includes(name)", arg=ONLINE_NAME)
    assert camera(page) == before
    assert page.evaluate("map.getStyle().layers.map(layer=>layer.id)") == remaining
    assert len(local) == previous, "A removed package was requested again"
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
                verify(browser, f"http://127.0.0.1:{server.server_port}")
                browser.close()
        finally:
            server.shutdown()
    print("Basemap continuity OK: installed roads across pan and zoom, stable online recovery, theme and removal")


if __name__ == "__main__":
    main()
