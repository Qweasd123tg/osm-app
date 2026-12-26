"""Reuse an off-screen cached parent while a more detailed vector tile loads."""
import argparse
from collections import Counter
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler
from test_offline_basemap_browser import field, varint


def tile(feature_id):
    # Full-tile polygon, with a distinct feature ID for each level of detail.
    geometry = b"".join(varint(v) for v in [9, 0, 0, 26, 8192, 0, 0, 8192, 8191, 0, 15])
    feature = varint(8) + varint(feature_id) + varint(24) + varint(3) + field(4, geometry)
    layer = field(1, b"water") + field(2, feature) + varint(40) + varint(4096) + varint(120) + varint(2)
    return field(3, layer)


def check_source(browser, origin, source, missing=False):
    context = browser.new_context(viewport={"width": 256, "height": 256})
    parent = "/tiles/11/1196/595.pbf"
    away = "/tiles/11/1200/595.pbf"
    child = "/tiles/12/2392/1190.pbf"
    requests, pending, errors = Counter(), [], []

    def respond(route):
        url = route.request.url
        path = url.removeprefix(origin)
        if path == "/probe":
            route.fulfill(content_type="text/html", body="""<!doctype html>
                <link rel="stylesheet" href="/vendor/maplibre-gl.css">
                <div id="map" style="position:fixed;inset:0"></div>
                <script src="/vendor/maplibre-gl.js"></script>""")
        elif path.startswith("/vendor/"):
            route.continue_()
        elif path.startswith("/tiles/"):
            requests[path] += 1
            if path == child:
                pending.append(route)
            else:
                route.fulfill(body=tile(1 if path == parent else 2), content_type="application/x-protobuf")
        else:
            route.abort()

    context.route("**/*", respond)
    page = context.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin + "/probe")
    page.evaluate("""source => {
        // The camera stays inside one XYZ at all three viewpoints.
        window.centerAt = x => new maplibregl.MercatorCoordinate((x + .25) / 2048, 595.25 / 2048).toLngLat();
        window.map = new maplibregl.Map({
          container:'map', center:centerAt(1196), zoom:11.5, fadeDuration:0,
          cancelPendingTileRequestsWhileZooming:false, attributionControl:false,
          style:{version:8, sources:{[source]:{type:'vector', minzoom:10, maxzoom:14,
            tiles:[location.origin+'/tiles/{z}/{x}/{y}.pbf']}},
            layers:[{id:'water',type:'fill',source,'source-layer':'water'}]}
        });
        window.cache = () => map.style.sourceCaches[source];
        window.visibleIds = () => map.queryRenderedFeatures([128,128],{layers:['water']}).map(f=>f.id);
        window.mapErrors = [];
        map.on('error', event=>mapErrors.push(String(event.error)));
    }""", source)
    page.wait_for_function("map.loaded() && visibleIds().includes(1)")
    page.evaluate("""() => {
        window.parentId = cache().getTileByID(cache().getRenderableIds()[0]).tileID;
        map.jumpTo({center:centerAt(1200)});
    }""")
    page.wait_for_function("map.loaded() && visibleIds().includes(2)")
    assert page.evaluate("!cache().getTile(parentId) && cache()._cache.has(parentId)")
    with page.expect_request(origin + child):
        page.evaluate("() => { map.jumpTo({center:centerAt(1196),zoom:12}); }")
    page.wait_for_function("""() => Object.values(cache()._tiles)
        .some(t => t.tileID.canonical.z===12 && t.state==='loading')""")
    assert len(pending) == 1
    expected = [1] if source in ("openmaptiles", "city-street-preview") else []
    during = page.evaluate("visibleIds()")
    assert during == expected, (source, "while child is loading", during, requests)
    if missing:
        pending.pop().fulfill(status=404, body=b"")
        page.wait_for_function("""map.loaded() && Object.values(cache()._tiles)
            .some(t => t.tileID.canonical.z===12 && t.state==='errored')""")
        assert page.evaluate("visibleIds()") == [1]
    else:
        pending.pop().fulfill(body=tile(3), content_type="application/x-protobuf")
        page.wait_for_function("map.loaded() && visibleIds().includes(3)")
        assert page.evaluate("visibleIds()") == [3]
    assert requests == Counter({parent: 1, away: 1, child: 1}), requests
    assert not page.evaluate("mapErrors") and not errors, (page.evaluate("mapErrors"), errors)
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
                for source in ["openmaptiles", "city-street-preview", "control"]:
                    check_source(browser, f"http://127.0.0.1:{server.server_port}", source)
                check_source(browser, f"http://127.0.0.1:{server.server_port}", "openmaptiles", missing=True)
                browser.close()
        finally:
            server.shutdown()
    print("Basemap parent OK: cached coverage during child load, detail replacement, exact requests, scoped to base map and city preview")


if __name__ == "__main__":
    main()
