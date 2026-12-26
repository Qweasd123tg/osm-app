"""Fast zoom keeps the first 3D roofs and does not retain redundant city tiles."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_building_render_browser import EAST, NORTH, SOUTH, WEST, X, Y, point, vector_tile
from test_street_labels_browser import wait_for_idle


def prepare_zoom(page):
    centre = point(2016, 2944)
    ring = [point(x, y) for x, y in [(WEST, NORTH), (WEST, SOUTH), (EAST, SOUTH),
                                      (EAST, NORTH), (WEST, NORTH)]]
    page.evaluate("""({centre, ring}) => {
        window.requests = [];
        window.cancels = 0;
        window.reads = 0;
        window.owner = '15/19144/9527';
        window.AndroidHost = {
            requestViewportBuildings(text) { requests.push(JSON.parse(text)); },
            cancelViewportBuildings() { cancels++; }
        };
        cityPacks.set('fixture', {id:'fixture', status:'installed', revision:'1',
            bounds:[[30,59],[31,60.5]]});
        state.buildings = true;
        state.confidence = false;
        map.jumpTo({center:centre, zoom:11, pitch:35, bearing:0});
        updateBuildingVisibility(true);
        window.roofHeights = () => {
            const position = map.project(centre);
            const sources = ['basemap-volumes', viewportLayerIds(owner).extrusion];
            return sources.filter(id => map.getLayer(id) &&
                map.getLayoutProperty(id, 'visibility') !== 'none' &&
                map.getLayer(id).paint.get('fill-extrusion-opacity') > 0)
                .flatMap(id => {
                    const feature = map.queryRenderedFeatures(position, {layers:[id]})[0];
                    return feature ? [feature.properties[id === 'basemap-volumes' ? 'render_height' : 'height']] : [];
                });
        };
        readViewportJson = async key => {
            reads++;
            const t = parseViewportTileId(key), b = t.bounds;
            const features = key === owner ? [{type:'Feature', properties:{height:12, min_height:0},
                geometry:{type:'Polygon', coordinates:[ring]}}] : [];
            return {schemaVersion:1, pack:{id:'fixture',revision:'1'},
                tile:{...t,bounds:[[b.west,b.south],[b.east,b.north]]},
                featureCount:features.length, buildings:{type:'FeatureCollection',features}};
        };
        window.deliverCells = async () => {
            const requestId = viewport.requestId;
            for (const id of [...viewport.pending]) {
                await SloiApp.onViewportTileReady(requestId, id, id);
            }
            SloiApp.onViewportBatchComplete(requestId);
        };
        window.deliverOldCallbacks = async () => {
            for (const request of requests.slice()) {
                for (const tile of request.tiles) {
                    const key = viewportTileId(tile.z, tile.x, tile.y);
                    await SloiApp.onViewportTileReady(request.requestId, key, key);
                }
                SloiApp.onViewportBatchComplete(request.requestId);
            }
        };
        window.heightFrames = [];
        window.watchHeights = () => {
            const heights = roofHeights().join('+');
            if (!heightFrames.length && !heights) return;
            if (heightFrames.at(-1) !== heights) heightFrames.push(heights);
        };
        window.startZoom = () => {
            map.on('render', watchHeights);
            map.easeTo({zoom:17, duration:180, essential:true});
        };
    }""", {"centre": centre, "ring": ring})
    wait_for_idle(page)
    assert page.evaluate("roofHeights()") == [], "The distant map should be flat"
    assert page.evaluate("requests.length") == 0


def assert_unused_city(page):
    assert page.evaluate("""() => !viewport.requestId && !viewport.pending.size &&
        !viewport.loaded.size && !viewport.reads.size &&
        !map.getSource(viewportLayerIds(owner).source)"""), page.evaluate("""() => ({
            request:viewport.requestId, pending:[...viewport.pending], loaded:[...viewport.loaded.keys()],
            reads:[...viewport.reads.keys()]
        })""")


def check_vector(page, release_vector=None):
    prepare_zoom(page)
    # Record actual render frames from the first visible extruded roof. Keep
    # listening across moveend and late native delivery.
    page.evaluate("startZoom()")
    if release_vector:
        page.wait_for_function("!map.isMoving() && requests.length && viewport.pending.has(owner)")
        assert page.evaluate("roofHeights()") == []

        # Start an owner-file read before the first vector roof appears.
        # Simulate an underlying file read which can resolve even after its
        # AbortController has been signalled.
        page.evaluate("""() => {
            const read = readViewportJson;
            readViewportJson = async (key, controller) => {
                if (key === owner && !window.lateReadStarted) {
                    window.lateReadStarted = true;
                    window.lateReadController = controller;
                    await new Promise(resolve => {window.releaseRead = resolve});
                }
                return read(key);
            };
            window.lateRead = SloiApp.onViewportTileReady(viewport.requestId, owner, owner);
        }""")
        page.wait_for_function("lateReadStarted && viewport.reads.has(owner)")
        release_vector()

    page.wait_for_function("!map.isMoving() && heightFrames[0] === '6' && roofHeights().join('+') === '6'")
    wait_for_idle(page)
    if release_vector:
        # The basemap callback itself must release the obsolete read even
        # if no further motion or explicit refresh ever occurs.
        page.wait_for_function("cancels > 0 && lateReadController.signal.aborted && !viewport.pending.size")
        assert_unused_city(page)
    page.evaluate("refreshViewportTiles()")
    assert_unused_city(page)
    if release_vector:
        assert page.evaluate("cancels > 0 && lateReadController.signal.aborted"), "The obsolete native batch was not cancelled"
        page.evaluate("async () => {releaseRead(); await lateRead}")
    # Native replies from a cancelled request may still be queued at the
    # bridge. They must be rejected without reading the files or adding layers.
    read_count = page.evaluate("reads")
    page.evaluate("deliverOldCallbacks()")
    wait_for_idle(page)
    assert page.evaluate("reads") == read_count
    assert_unused_city(page)
    assert page.evaluate("heightFrames") == ["6"], page.evaluate("heightFrames")

    page.evaluate("""() => {
        map.off('render', watchHeights);
        map.jumpTo({zoom:11});
    }""")
    wait_for_idle(page)
    assert page.evaluate("roofHeights()") == []
    page.evaluate("() => {heightFrames.length = 0; startZoom()}")
    page.wait_for_function("!map.isMoving() && roofHeights().join('+') === '6'")
    wait_for_idle(page)
    page.evaluate("() => {refreshViewportTiles(); watchHeights(); map.off('render', watchHeights)}")
    assert_unused_city(page)
    assert page.evaluate("heightFrames") == ["6"], page.evaluate("heightFrames")


def check_empty_vector(page):
    prepare_zoom(page)
    page.evaluate("startZoom()")
    page.wait_for_function("!map.isMoving() && requests.length && viewport.pending.has(owner)")
    wait_for_idle(page)
    assert page.evaluate("roofHeights()") == []
    page.evaluate("deliverCells()")
    page.wait_for_function("""() => {
        const entry = viewport.loaded.get(owner);
        return !viewport.pending.size && entry?.ready && map.isSourceLoaded(entry.layers.source) &&
            roofHeights().join('+') === '12';
    }""")
    wait_for_idle(page)
    page.evaluate("() => {watchHeights(); map.off('render', watchHeights)}")
    assert page.evaluate("heightFrames") == ["12"], page.evaluate("heightFrames")


def check_city_first(page, release_vector):
    prepare_zoom(page)
    page.evaluate("startZoom()")
    page.wait_for_function("!map.isMoving() && viewport.pending.has(owner)")
    # The house is already visible from one cell. Neighbours are still
    # pending when the vector response arrives with a different estimate.
    page.evaluate("SloiApp.onViewportTileReady(viewport.requestId, owner, owner)")
    page.wait_for_function("viewport.pending.size && roofHeights().join('+') === '12'")
    page.evaluate("mapTouchActive = true")
    release_vector()
    wait_for_idle(page)
    page.evaluate("() => {mapTouchActive = false; refreshViewportTiles()}")
    page.evaluate("deliverCells()")
    wait_for_idle(page)
    page.evaluate("() => {watchHeights(); map.off('render', watchHeights)}")
    assert page.evaluate("heightFrames") == ["12"], page.evaluate("heightFrames")
    # When the city roof is no longer visible, its extra geometry can go.
    page.evaluate("() => {map.jumpTo({zoom:11}); refreshViewportTiles()}")
    wait_for_idle(page)
    assert_unused_city(page)
    page.evaluate("startZoom()")
    page.wait_for_function("!map.isMoving() && roofHeights().length===1")
    wait_for_idle(page)
    page.evaluate("refreshViewportTiles()")
    assert_unused_city(page)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--assets", type=Path, default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    parser.add_argument("--scenario", choices=("all", "vector", "delayed", "empty", "city"), default="all")
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(args.assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        origin = f"http://127.0.0.1:{server.server_port}"
        try:
            with sync_playwright() as playwright:
                browser = playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                scenarios = ("vector", "delayed", "empty", "city") if args.scenario == "all" else (args.scenario,)
                for scenario in scenarios:
                    errors = []
                    delayed = []
                    # Delay the relevant z14 response once, allowing the same
                    # canonical tile to be fetched normally on later visits.
                    released = False

                    def intercept(route):
                        nonlocal released
                        url = route.request.url
                        if url.startswith(origin + "/fixture/"):
                            is_building = urlsplit(url).path == f"/fixture/14/{X}/{Y}.pbf"
                            if scenario in ("delayed", "city") and is_building and not released:
                                delayed.append(route)
                                return
                            body = vector_tile() if is_building and scenario != "empty" else b""
                            route.fulfill(body=body, content_type="application/x-protobuf")
                        elif url.startswith(origin + "/"):
                            route.continue_()
                        elif url == "https://tiles.openfreemap.org/planet":
                            route.fulfill(json={"tilejson":"3.0.0", "minzoom":0, "maxzoom":14,
                                "tiles":[origin + "/fixture/{z}/{x}/{y}.pbf"]},
                                headers={"Access-Control-Allow-Origin":"*"})
                        else:
                            route.abort()

                    def release_routes():
                        nonlocal released
                        assert delayed, "The native request did not start while the vector tile was blocked"
                        released = True
                        for route in delayed:
                            route.fulfill(body=vector_tile(), content_type="application/x-protobuf")
                        delayed.clear()

                    page = browser.new_page(viewport={"width":390, "height":844}, reduced_motion="reduce")
                    page.set_default_timeout(15000)
                    page.set_default_navigation_timeout(30000)
                    page.route("**/*", intercept)
                    page.on("pageerror", lambda error: errors.append(str(error)))
                    page.goto(origin)
                    wait_for_map(page)
                    if scenario == "empty":
                        check_empty_vector(page)
                    elif scenario == "city":
                        check_city_first(page, release_routes)
                    else:
                        check_vector(page, release_routes if scenario == "delayed" else None)
                    assert not errors, errors
                    page.close()
                browser.close()
        finally:
            server.shutdown()
    print("Building zoom OK: stable first roof, no duplicate city cells or late reads, empty-vector fallback")


if __name__ == "__main__":
    main()
