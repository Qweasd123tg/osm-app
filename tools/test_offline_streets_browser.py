"""Real MapLibre source hand-over, local Cyrillic glyphs, and mobile sheet gestures."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
import json
import math
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map
from test_building_info_browser import feature, field, integer
from test_layout_browser import wait_for_sheet


def street_tile():
    line = feature(2, [9, 200, 4096, 10, 7792, 0], [0, 0, 1, 1])
    data = field(2, line) + field(3, b"class") + field(3, b"name")
    data += field(4, field(1, b"primary")) + field(4, field(1, "Улица Садовая".encode()))
    return b"".join(field(3, field(1, layer) + data + integer(5, 4096) + integer(15, 2))
                    for layer in [b"transportation", b"transportation_name"])


def drag(page, cdp, selector, distance, cancel=False):
    rect = page.locator(selector).bounding_box()
    x = rect["x"] + 24
    y = rect["y"] + rect["height"] / 2
    def touch(event, delta):
        cdp.send("Input.dispatchTouchEvent", {"type": event, "touchPoints": []
                 if delta is None else [{"x": x, "y": y + delta, "id": 1}]})
    touch("touchStart", 0)
    for step in range(1, 5):
        touch("touchMove", distance * step / 4)
    touch("touchCancel" if cancel else "touchEnd", None)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    prefix = "https://appassets.androidplatform.net/city-map/v1-" + "c"*32 + "/"
    box = [[30.042, 59.796], [30.63, 60.071]]
    record = dict(id="sample", bounds=box, tileJsonUrl=prefix+"tilejson.json", name="Город", bytes=58036224)
    initial = dict(phase="ready", streetPhase="ready", rows=200, streetMap=record)
    center = [(9572.5 / 16384) * 360 - 180, math.degrees(math.atan(math.sinh(math.pi*(1-2*4763.5/16384))))]
    requests, errors, fonts, remote = [], [], [], []
    def handle(route):
        url = route.request.url
        headers = {"Access-Control-Allow-Origin": "*"}
        if url.startswith(origin + "/"):
            if "/vendor/map-fonts/" in url:
                fonts.append(url)
            route.continue_()
        elif url == prefix + "tilejson.json":
            requests.append(url)
            route.fulfill(json={"tilejson": "3.0.0", "tiles": [prefix + "tiles/{z}/{x}/{y}.pbf"],
                                "minzoom": 8, "maxzoom": 14, "bounds": box[0] + box[1]}, headers=headers)
        elif url.startswith(prefix + "tiles/"):
            requests.append(url)
            route.fulfill(body=street_tile() if url.endswith("14/9572/4763.pbf") else b"",
                          content_type="application/x-protobuf", headers=headers)
        elif url.startswith(prefix + "overview/10/"):
            route.fulfill(body=b"", content_type="application/x-protobuf", headers=headers)
        else:
            remote.append(url)
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, has_touch=True, is_mobile=True)
            context.route("**/*", handle)
            context.add_init_script("window.sample=" + json.dumps(initial) + """;
                window.connected=false;
                Object.defineProperty(navigator,'onLine',{get:()=>connected});
                window.viewportRequests=[];
                window.AndroidHost={getOfflinePlacesState(){return JSON.stringify(sample)},
                  requestViewportBuildings(q){viewportRequests.push(JSON.parse(q))},cancelViewportBuildings(){},
                  listOfflinePlaces(){queueMicrotask(()=>SloiApp.onOfflinePlacesState(sample))}};
            """)
            page = context.new_page()
            page.set_default_timeout(16000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.wait_for_function("map.queryRenderedFeatures({layers:['overview-land']}).length > 0")
            assert page.locator("#locate").evaluate("button=>button.classList.contains('is-overview')")
            page.evaluate("center=>map.jumpTo({center,zoom:14.5}) && null", center)
            page.wait_for_function("""map.queryRenderedFeatures({layers:['base-light:highway-name-major']})
              .some(f=>f.properties.name==='Улица Садовая')""")
            assert page.evaluate("offlineBasemap.isUsingStreets()")
            assert any(url.endswith("1024-1279.pbf") for url in fonts), fonts
            assert not remote, remote
            assert not page.locator("#connection").is_visible()
            assert page.locator("#compass").is_hidden()
            page.evaluate("""() => {
                cityPacks.set('sample',{id:'sample',status:'installed',revision:'sample',bounds:sample.streetMap.bounds});
                map.jumpTo({zoom:16.2}); refreshViewportTiles();
            }""")
            assert page.evaluate("state.mode==='2d' && viewportRequests.length > 0")
            assert page.evaluate("viewportRequests.at(-1).tiles.length") < 32
            # A live network can still be unreachable for map tiles. Return to
            # streets on a confirmed failure without moving the camera.
            page.evaluate("window.connected=true;dispatchEvent(new Event('online'))")
            page.wait_for_function("offlineBasemap.isUsingStreets() && map.isSourceLoaded('openmaptiles')")
            assert "https://tiles.openfreemap.org/planet" in remote
            assert not page.locator("#connection").is_visible()
            assert abs(page.evaluate("map.getCenter().lng") - center[0]) < 1e-6
            page.evaluate("window.connected=false;dispatchEvent(new Event('offline'))")
            page.evaluate("map.jumpTo({center:[10,50]})")
            page.wait_for_function("outsideSavedMap")
            page.locator("#connection button").click()
            page.wait_for_function("!map.isMoving() && !outsideSavedMap")
            assert 30 < page.evaluate("map.getCenter().lng") < 31
            open_panel(page, "offline")
            assert "55 МБ" in page.locator("#street-map-status").inner_text()
            assert page.locator("#street-map-open").is_visible()
            page.evaluate("closeSettingsPage()")
            page.evaluate("SloiApp.onOfflinePlacesState({...sample, streetMap:null})")
            assert not page.evaluate("offlineBasemap.isUsingStreets()")
            assert page.locator("#street-map-open").is_hidden()
            cdp = context.new_cdp_session(page)
            open_panel(page, "layers")
            wait_for_sheet(page, "layers-sheet")
            drag(page, cdp, "#layers-title", 106, cancel=True)
            assert page.evaluate("activePanel") == "layers"
            page.wait_for_timeout(220)
            drag(page, cdp, "#layers-title", 115)
            page.wait_for_function("!activePanel")
            page.wait_for_timeout(240)
            page.evaluate("choosePlace({name:'Здесь',longitude:30.33,latitude:59.94},{duration:0})")
            page.locator("#place-card").evaluate("e=>Promise.all(e.getAnimations().map(a=>a.finished))")
            drag(page, cdp, "#place-title", 70)
            page.wait_for_function("!placesUI.isOpen() && !selectedPlace")
            # Simulate a busy frame where all intermediate moves are coalesced.
            # The release still carries the final finger position.
            page.evaluate("choosePlace({name:'Здесь',longitude:30.33,latitude:59.94},{duration:0})")
            page.locator("#place-card").evaluate("e=>Promise.all(e.getAnimations().map(a=>a.finished))")
            page.evaluate("""() => {
              window.swallowMove = e => e.stopImmediatePropagation();
              window.addEventListener('pointermove', window.swallowMove, true);
            }""")
            try:
                drag(page, cdp, "#place-title", 70)
                assert page.evaluate("!placesUI.isOpen() && !selectedPlace"), "Swipe lost at pointer release"
            finally:
                page.evaluate("window.removeEventListener('pointermove',window.swallowMove,true)")
            page.locator("#route-open").click()
            page.locator("#routing-panel").evaluate("e=>Promise.all(e.getAnimations().map(a=>a.finished))")
            drag(page, cdp, "#routing-title", 110)
            page.wait_for_function("!routingUI.isOpen()")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Offline streets OK: world, local glyphs & XYZ, recovery, city removal, cancel and dismiss swipes")


if __name__ == "__main__":
    main()
