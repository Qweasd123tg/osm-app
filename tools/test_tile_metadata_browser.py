"""TileJSON ownership and missing-tile handling in the bundled engine."""
import argparse
from collections import Counter
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler
from test_basemap_parent_browser import tile
from test_green_continuity_browser import tiles


PROBE = """<!doctype html>
    <meta charset="utf-8">
    <link rel="stylesheet" href="/vendor/maplibre-gl.css">
    <div id="map" style="position:fixed;inset:0"></div>
    <script src="/vendor/maplibre-gl.js"></script>
    <script src="/building-info.js"></script>
    <script src="/basemap.js"></script>
    <script src="/street-preview.js"></script>
    <script src="/basemap-recovery.js"></script>"""


def check_metadata(browser, origin):
    context = browser.new_context(viewport={"width": 256, "height": 256})
    requests = Counter()
    errors = []

    def handle(route):
        path = route.request.url.removeprefix(origin)
        if path == "/probe":
            route.fulfill(body=PROBE, content_type="text/html")
        elif path.startswith("/tiles/"):
            requests[path] += 1
            route.fulfill(body=tile(4 if path.startswith("/tiles/C/") else 3),
                          content_type="application/x-protobuf")
        elif route.request.url.startswith(origin + "/"):
            route.continue_()
        else:
            route.abort()

    context.route("**/*", handle)
    page = context.new_page()
    page.set_default_timeout(10000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin + "/probe")
    page.evaluate("""() => {
        const fetchOriginal = window.fetch;
        window.delayed = new Map();
        window.fetch = (request, options) => {
            const url = new URL(request.url || request, location.href);
            if (!url.pathname.startsWith('/metadata/')) return fetchOriginal(request, options);
            // Keep the response and its cancellation independent. A callback
            // already in the event queue can arrive after a newer request.
            return new Promise((resolve, reject) => delayed.set(url.pathname.split('/').at(-1),
                {request, resolve, reject}));
        };
        window.reply = (name, bounds) => delayed.get(name).resolve(new Response(JSON.stringify({
            tilejson:'3.0.0', minzoom:0, maxzoom:11,
            tiles:[location.origin+'/tiles/'+name+'/{z}/{x}/{y}.pbf'],
            ...(bounds ? {bounds} : {})
        }), {headers:{'Content-Type':'application/json'}}));
        window.fail = name => delayed.get(name).reject(new DOMException('Aborted','AbortError'));
        window.map = new maplibregl.Map({container:'map', center:[30.33,59.93], zoom:11.75,
            fadeDuration:0, attributionControl:false, style:{version:8,
                sources:{openmaptiles:{type:'vector', url:location.origin+'/metadata/initial', maxzoom:11,
                    attribution:'Explicit attribution'}},
                layers:[{id:'water',type:'fill',source:'openmaptiles','source-layer':'water'}]}});
        window.source = () => map.getSource('openmaptiles');
        window.mapErrors = [];
        window.metadataEvents = [];
        map.on('error', event=>mapErrors.push(String(event.error)));
        map.on('sourcedata', event=>{if(event.sourceId==='openmaptiles' && event.sourceDataType==='metadata' && source())
            metadataEvents.push(source().tiles[0])});
        window.visibleIds = () => map.queryRenderedFeatures([128,128],{layers:['water']}).map(f=>f.id);
        window.nextTurn = () => new Promise(resolve=>setTimeout(resolve,0));
    }""")
    page.wait_for_function("delayed.has('initial')")
    page.evaluate("reply('initial',[30.2,59.8,30.45,60.05])")
    page.wait_for_function("visibleIds().includes(3)")
    assert page.evaluate("source().attribution") == "Explicit attribution"
    assert page.evaluate("!!source().tileBounds")

    page.evaluate("""async () => {
        source().setUrl(location.origin+'/metadata/A');
        source().setUrl(location.origin+'/metadata/B');
        fail('A');
        // Let the canceled promise unwind while B is still outstanding.
        await nextTurn(); await nextTurn();
        source().setUrl(location.origin+'/metadata/C');
        reply('C');
    }""")
    page.wait_for_function("source().loaded() && source().tiles[0].includes('/tiles/C/')")
    page.evaluate("""async () => {
        reply('B',[40,40,41,41]);
        await nextTurn(); await nextTurn();
    }""")
    page.wait_for_function("map.loaded()")
    assert page.evaluate("delayed.get('B').request.signal.aborted"), "B lost its cancellation controller"
    assert page.evaluate("source().tiles[0].includes('/tiles/C/')"), "Late B replaced C"
    assert page.evaluate("metadataEvents.length") == 2, page.evaluate("metadataEvents")
    assert page.evaluate("!source().tileBounds && source().bounds===undefined"), "Old TileJSON bounds survived"
    assert page.evaluate("source().attribution") == "Explicit attribution"
    assert not page.evaluate("mapErrors"), page.evaluate("mapErrors")
    assert not any("/tiles/B/" in path for path in requests), requests

    # Move well outside the old local package. C has no bounds, so a fresh
    # tile must be requested and drawn.
    page.evaluate("map.jumpTo({center:[32,59.93]})")
    page.wait_for_function("map.loaded() && visibleIds().includes(4)")

    # Removing a source invalidates its outstanding metadata request too.
    page.evaluate("""async () => {
        const removed = window.removed = source();
        removed.setUrl(location.origin+'/metadata/D');
        map.removeLayer('water'); map.removeSource('openmaptiles');
        reply('D',[40,40,41,41]);
        await nextTurn(); await nextTurn();
        map.addSource('bounded', {type:'vector',url:location.origin+'/metadata/explicit',
            bounds:[30,59,31,60],maxzoom:10});
        reply('explicit');
    }""")
    page.wait_for_function("map.getSource('bounded').loaded()")
    assert page.evaluate("!!map.getSource('bounded').tileBounds")
    assert page.evaluate("map.getSource('bounded').maxzoom") == 10
    assert page.evaluate("map.getSource('bounded').bounds") == [30, 59, 31, 60]
    assert page.evaluate("delayed.get('D').request.signal.aborted")
    assert page.evaluate("!removed.loaded() && removed.tiles[0].includes('/tiles/C/')")
    assert not page.evaluate("mapErrors") and not errors, (page.evaluate("mapErrors"), errors)
    context.close()


def check_missing_tiles(browser, origin, status):
    # The city preview is already rendered while the online map responds.
    # A real 404 must preserve that coverage. A valid empty 200 is authoritative.
    planet = "https://tiles.openfreemap.org/planet"
    online = planet + "/fixture/"
    city = "https://appassets.androidplatform.net/city-map/v1-" + "a" * 32 + "/"
    context = browser.new_context(viewport={"width": 256, "height": 256}, reduced_motion="reduce")
    requests = Counter()
    errors, pending = [], []
    hold = True

    def handle(route):
        url = route.request.url
        cors = {"Access-Control-Allow-Origin": "*"}
        if url == origin + "/probe":
            route.fulfill(body=PROBE, content_type="text/html")
        elif url.startswith(origin + "/"):
            route.continue_()
        elif url == planet:
            requests[url] += 1
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": 14, "maxzoom": 14,
                                "tiles": [online + "{z}/{x}/{y}.pbf"]}, headers=cors)
        elif url.startswith(online):
            requests[url] += 1
            if hold:
                pending.append(route)
            else:
                route.fulfill(status=status, body=b"", headers=cors,
                              content_type="application/x-protobuf")
        elif url.startswith(city):
            route.fulfill(body=tiles(True), headers=cors, content_type="application/x-protobuf")
        else:
            route.abort()

    context.route("**/*", handle)
    page = context.new_page()
    page.set_default_timeout(10000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin + "/probe")
    page.evaluate("""city => {
        window.map = new maplibregl.Map({container:'map',center:[30.33,59.93],zoom:14.75,
            fadeDuration:0, attributionControl:false, style:SloiBasemap.createStyle('light')});
        window.main = () => map.style.sourceCaches.openmaptiles;
        window.previewReady = () => map.style.sourceCaches['city-street-preview']?.getRenderableIds().length > 0;
        window.parkOpacity = ()=> map.getPaintProperty('city-street-preview:landuse','fill-opacity');
        window.warnings = [];
        window.mapErrors = [];
        map.on('error', event=>mapErrors.push(String(event.error)));
        // The main source metadata can finish with its tile outstanding.
        const install = event => {
            if(event.sourceId==='openmaptiles' && event.sourceDataType==='metadata'){
                map.off('sourcedata',install);
                SloiStreetPreview.install(map,'light').setRecord(
                    {tileJsonUrl:city+'tilejson.json',bounds:[[30,59.5],[31,60.5]]});
                SloiBasemapRecovery.install({map,onStatusChange:text=>warnings.push(text)});
            }
        };
        map.on('sourcedata',install);
    }""", city)
    page.wait_for_function("previewReady() && parkOpacity()===1")
    # Let all other source updates finish before releasing the final tiles.
    page.wait_for_function("Object.entries(map.style.sourceCaches).filter(([id])=>id!=='openmaptiles').every(([,cache])=>cache.loaded())")
    page.wait_for_timeout(350)
    assert pending
    hold = False
    for route in pending:
        route.fulfill(status=status, body=b"", headers={"Access-Control-Allow-Origin":"*"},
                      content_type="application/x-protobuf")
    page.wait_for_function("""map.loaded() && Object.values(main()._tiles).length>0 &&
        Object.values(main()._tiles).every(t=>t.state!=='loading')""")
    # This camera uses the canonical zoom and has no lower parent configured.
    # Compare the request counts after the warning and retry delays.
    settled_requests = requests.copy()
    if status == 404:
        page.wait_for_function("warnings.includes('Подложка недоступна')")
    page.wait_for_timeout(2200)
    assert page.evaluate("main().getRenderableIds().length>0") == (status == 200)
    assert page.evaluate("parkOpacity()") == (1 if status == 404 else 0), (status, page.evaluate("parkOpacity()"))
    expected_state = "errored" if status == 404 else "loaded"
    assert page.evaluate("state=>Object.values(main()._tiles).every(t=>t.state===state)", expected_state)
    # 404 is a permanent absence, not a transient failure with metadata retries.
    assert requests == settled_requests, (settled_requests, requests)
    assert requests and all(count == 1 for count in requests.values()), requests
    if status == 200:
        assert not page.evaluate("warnings"), page.evaluate("warnings")
    assert not page.evaluate("mapErrors") and not errors, (page.evaluate("mapErrors"), errors)
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--assets", type=Path,
                        default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    parser.add_argument("--case", choices=["metadata","404","200","all"], default="all")
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1",0), partial(QuietHandler,directory=str(args.assets))) as server:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            with sync_playwright() as playwright:
                browser=playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader","--enable-unsafe-swiftshader"])
                origin=f"http://127.0.0.1:{server.server_port}"
                if args.case in ("metadata","all"):
                    check_metadata(browser,origin)
                for status in (404,200):
                    if args.case in (str(status),"all"):
                        check_missing_tiles(browser,origin,status)
                browser.close()
        finally:
            server.shutdown()
    print("Tile metadata OK: latest source, bounds and cancellation, missing and empty tiles")


if __name__ == "__main__":
    main()
