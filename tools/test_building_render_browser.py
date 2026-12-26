"""Rendered building colours, buffered footprint bounds and asynchronous 3D handover."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
import math
from pathlib import Path
import threading
from urllib.parse import urlsplit

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_building_info_browser import feature, integer, layer, zigzag
from test_street_labels_browser import wait_for_idle


# A z14 vector polygon whose interior point belongs to z15 cell 19144/9527.
# The east wing crosses into 19145/9527, beyond the z18 worker tile buffer.
X, Y = 9572, 4763
WEST, NORTH, EAST, SOUTH = 1856, 2848, 2176, 3040


def point(x, y):
    lon = (X + x / 4096) / 16384 * 360 - 180
    lat = math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * (Y + y / 4096) / 16384))))
    return [lon, lat]


def vector_tile():
    dx, dy = EAST - WEST, SOUTH - NORTH
    ring = [26, zigzag(dx), 0, 0, zigzag(dy), zigzag(-dx), 0, 15]
    # A second wing outside the installed cell's geometry tests release.
    polygon = feature(3, [9, zigzag(WEST), zigzag(NORTH), *ring,
                          9, zigzag(-900), zigzag(-dy), *ring], [0, 0])
    # The same address can have a different estimate in the city pack.
    return layer(b"building", polygon, b"render_height", integer(5, 6))


def sample(page, layer_id):
    # Confirm that the precise sample point is over geometry. Read immediately
    # after the WebGL draw, not from an already discarded drawing buffer.
    page.wait_for_function("id => map.queryRenderedFeatures([195,422], {layers:[id]}).length > 0", arg=layer_id)
    wait_for_idle(page)
    return page.evaluate("""() => new Promise(resolve => {
        map.once('render', () => {
            const gl=map.painter.context.gl, rgba=new Uint8Array(4);
            gl.readPixels(gl.drawingBufferWidth/2,gl.drawingBufferHeight/2,1,1,gl.RGBA,gl.UNSIGNED_BYTE,rgba);
            resolve([...rgba].slice(0,3));
        });
        map.triggerRepaint();
    })""")


def check_rgb(actual, expected, label):
    assert max(abs(a-b) for a,b in zip(actual, expected)) <= 4, (label, actual, expected)


def check_colours(page):
    colours = {}
    for theme, expected in [("light", [214, 219, 223]), ("dark", [50, 58, 68])]:
        page.evaluate("""theme => {
            map.jumpTo({pitch:0});
            themePreference=theme;
            state.buildings=true; state.confidence=false; state.buildingOpacity=.65;
            applyTheme();
        }""", theme)
        assert page.evaluate("state.mode") == "2d"
        flat = sample(page, f"base-{theme}:building")
        check_rgb(flat, expected, theme + " footprint")
        page.evaluate("map.jumpTo({pitch:35})")
        assert page.evaluate("state.mode") == "3d"
        roof = sample(page, "basemap-volumes")
        check_rgb(roof, flat, theme + " vector roof")
        colours[theme] = {"flat": flat, "vector": roof}
    return colours


def check_sources(page, colours):
    ring = [point(x, y) for x, y in [(WEST, NORTH), (WEST, SOUTH), (EAST, SOUTH),
                                      (EAST, NORTH), (WEST, NORTH)]]
    page.evaluate("""ring => {
        window.AndroidHost={requestViewportBuildings(){}, cancelViewportBuildings(){}};
        cityPacks.set('fixture',{id:'fixture',status:'installed',revision:'1',bounds:[[30,59],[31,60.5]]});
        // Request local provenance explicitly. Ordinary browsing uses the
        // existing vector roofs and no longer duplicates the city tiles.
        state.confidence = true;
        refreshViewportTiles();
        window.baseVisible = () => map.getLayoutProperty('basemap-volumes','visibility') !== 'none'
            && map.getPaintProperty('basemap-volumes','fill-extrusion-opacity') > 0;
        window.addCell = (id, coords) => {
            const features = coords ? [{type:'Feature', properties:{height:12,min_height:0},
                geometry:{type:'Polygon',coordinates:[coords]}}] : [];
            addViewportTile(id, {featureCount:features.length, buildings:{type:'FeatureCollection',features}});
            updateBuildingVisibility(true);
            return viewportLayerIds(id);
        };
        window.emptyCell = addCell('15/19145/9527', null);
        window.farCell = addCell('15/19154/9527', ring.map(([x,y])=>[x+10*360/32768,y]));
        window.farRequests = 0;
        const far = map.getSource(farCell.source), load = far.loadTile.bind(far);
        far.loadTile = (...args) => { farRequests++; return load(...args); };
    }""", ring)
    wait_for_idle(page)
    assert page.evaluate("""baseVisible() && !map.getSource(emptyCell.source)
        && !map.getLayer(emptyCell.extrusion) && !map.getLayer(emptyCell.flat)
        && !map.getLayer(emptyCell.numbers) && !farRequests""")
    assert page.evaluate("map.queryRenderedFeatures([195,422],{layers:['basemap-volumes']}).length > 0")
    assert page.evaluate("""() => {
        const previous = data, bounds = viewportBounds();
        try {
            const corner = [[bounds.west, bounds.south], [(bounds.west + bounds.east) / 2, bounds.north]];
            data = { buildings: {features:[{}]}, region: {bounds:corner} };
            const partial = buildingView();
            corner[1][0] = bounds.east;
            const full = buildingView();
            const gap = { _tiles: { a:{hasData:()=>true, buckets:{"basemap-volumes":{}}},
                b:{hasData:()=>false} }, getRenderableIds:()=>['a'], hasRenderableParent:()=>false };
            const keepWhileLoading = !hasVectorRoofs(gap) && hasVectorRoofs(gap,true);
            gap._tiles.b.state = 'errored';
            return partial.base && partial.holdScene && !full.base && !full.holdScene
                && keepWhileLoading && !hasVectorRoofs(gap,true);
        } finally { data = previous; }
    }"""), "A partial shadow scene or vector tile must not hide the remaining buildings"

    # The initially empty neighbour has not arrived in this new batch. The
    # west cell must not remove the fallback for the rest of the screen.
    page.evaluate("""() => {
        viewport.loaded.delete('15/19145/9527');
        window.baseReloads = 0;
        const source = map.getSource('openmaptiles'), load = source.loadTile.bind(source);
        source.loadTile = (...args) => { baseReloads++; return load(...args); };
    }""")
    # Hold real GeoJSON tile requests, allowing metadata to finish first.
    # The east wing will become renderable before the central and west parts.
    result = page.evaluate("""ring => {
        window.owner = '15/19144/9527';
        window.homeCell = addCell(owner,ring);
        const src = map.getSource(homeCell.source), load = src.loadTile.bind(src);
        const east = new Promise(resolve => {window.releaseEast=resolve});
        const west = new Promise(resolve => {window.releaseWest=resolve});
        window.homeRequests = {east:0, west:0};
        src.loadTile = async (tile,...args) => {
            const {x,z} = tile.tileID.canonical;
            const side = x < 19145 * 2**(z-15) ? 'west' : 'east';
            homeRequests[side]++;
            await (side === 'west' ? west : east);
            return load(tile,...args);
        };
        const has = (x,y) => src.hasTile({canonical:{z:18,x:9572*16+x,y:4763*16+y}});
        return {west:has(7,11), east:has(8,11), buffered:has(8,10),
            unrelated:has(5,11), beyond:has(9,11), north:has(8,9)};
    }""", ring)
    assert result == dict(west=True, east=True, buffered=True, unrelated=False, beyond=False, north=False), result
    page.wait_for_function("homeRequests.west > 0 && homeRequests.east > 0")
    assert page.evaluate("""!viewport.loaded.get(owner).ready && baseVisible()
        && map.queryRenderedFeatures([195,422], {layers:['basemap-volumes']}).length > 0""")
    page.evaluate("releaseEast()")
    page.wait_for_function("""p => map.queryRenderedFeatures(map.project(p),
        {layers:[homeCell.extrusion]}).length > 0""", arg=point(2120, 2944))
    assert page.evaluate("""() => {
        const centre = [195,422];
        return !map.isSourceLoaded(homeCell.source) && baseVisible()
            && !map.queryRenderedFeatures(centre, {layers:[homeCell.extrusion]}).length
            && map.queryRenderedFeatures(centre, {layers:['basemap-volumes']}).length > 0;
    }"""), "The first non-empty tile hid the fallback before the west wing loaded"
    page.evaluate("releaseWest()")
    page.wait_for_function("map.isSourceLoaded(homeCell.source) && viewport.loaded.get(owner).ready")
    wait_for_idle(page)
    assert page.evaluate("baseVisible()"), "A single ready cell hid 3D buildings in a pending neighbour"
    assert page.evaluate("map.getPaintProperty(homeCell.extrusion,'fill-extrusion-opacity')") == 0, \
        "Two overlapping translucent roofs would be darker than either source"
    page.evaluate("""() => {
        mapTouchActive = true;
        const bounds = viewportBounds();
        for (const cell of viewport.desired.values()) {
            if (!viewport.loaded.has(cell.id) && boundsIntersect(cell.bounds, bounds)) addCell(cell.id, null);
        }
    }""")
    wait_for_idle(page)
    assert page.evaluate("baseVisible() && !map.getPaintProperty(homeCell.extrusion,'fill-extrusion-opacity')"), \
        "Late geometry changed the roof under the user's finger"
    page.evaluate("() => {mapTouchActive = false; updateMapDetail()}")
    page.wait_for_function("""map.isSourceLoaded(homeCell.source) && viewport.loaded.get(owner).ready && !baseVisible()
        && map.queryRenderedFeatures([195,422],{layers:[homeCell.extrusion]}).length > 0""")
    wait_for_idle(page)
    assert page.evaluate("baseReloads") == 0, "Switching roofs should not reload the whole vector basemap"
    page.evaluate("() => {state.confidence = false; applyMapState()}")
    local = page.evaluate("homeCell.extrusion")
    # The north edge enters a new z15 row. The owner building remains on
    # screen and has a 12 m local roof and a 6 m roof in the base map.
    page.evaluate("""p => {
        window.heightFrames = [];
        window.watchHeight = () => {
            const roofs = [homeCell.extrusion, 'basemap-volumes'].filter(id =>
                map.getLayoutProperty(id,'visibility')!=='none' &&
                map.getLayer(id).paint.get('fill-extrusion-opacity') > 0);
            const heights = roofs.map(id => {
                const feature = map.queryRenderedFeatures(map.project(p), {layers:[id]})[0];
                return feature?.properties[id===homeCell.extrusion?'height':'render_height'] ?? 0;
            });
            const height = heights.join('+');
            if (heightFrames.at(-1) !== height) heightFrames.push(height);
        };
        map.on('render', watchHeight);
        watchHeight();
    }""", point(2016, 2944))
    page.evaluate("center => {map.jumpTo({center})}", point(2016, 2600))
    wait_for_idle(page)
    assert page.evaluate("""() => {
        const bounds = viewportBounds();
        return [...viewport.desired.values()].some(t => !viewport.loaded.has(t.id) && boundsIntersect(t.bounds,bounds));
    }"""), "Pan did not expose a pending neighbour"
    assert page.evaluate("""p => map.queryRenderedFeatures(map.project(p),{layers:[homeCell.extrusion]})
        .some(f=>f.properties.height===12)""", point(2016, 2944))
    page.evaluate("""() => {
        const bounds = viewportBounds();
        for (const cell of viewport.desired.values()) {
            if (!viewport.loaded.has(cell.id) && boundsIntersect(cell.bounds, bounds)) addCell(cell.id, null);
        }
    }""")
    wait_for_idle(page)
    page.evaluate("center => {map.jumpTo({center})}", point(2016, 2944))
    wait_for_idle(page)
    page.evaluate("() => {map.off('render', watchHeight);watchHeight()}")
    assert page.evaluate("heightFrames") == ["12"], page.evaluate("heightFrames")
    # At these street scales the source already has full geometry. A
    # closer look must not start a new worker request for the same roofs.
    before = page.evaluate("({...homeRequests})")
    for zoom in [18.25, 19, 17]:
        page.evaluate("zoom=>{map.jumpTo({zoom})}", zoom)
        check_rgb(sample(page, local), colours["dark"]["flat"], "overzoomed local roof")
        assert page.evaluate("homeRequests") == before, "Overzoom rebuilt local geometry"
        assert not page.evaluate("baseVisible()")
    for theme in ["dark", "light"]:
        page.evaluate("theme => {themePreference=theme; applyTheme()}", theme)
        roof = sample(page, local)
        check_rgb(roof, colours[theme]["flat"], theme + " local roof")
        colours[theme]["local"] = roof
        assert page.evaluate("""p => map.queryRenderedFeatures(map.project(p), {layers:[homeCell.extrusion]})
            .some(f=>f.properties.height===12)""", point(2120, 2944)), "East wing missing in adjacent cell"
    assert page.evaluate("farRequests") == 0, "An offscreen GeoJSON source scheduled unnecessary worker tiles"
    page.evaluate("center => {map.jumpTo({center})}", point(1116, 2944))
    wait_for_idle(page)
    assert page.evaluate("""baseVisible() && map.queryRenderedFeatures([195,422],
        {layers:['basemap-volumes']}).some(f=>f.properties.render_height===6)"""), "Old roofs masked the new area"
    page.wait_for_function("""viewport.loaded.size===0 && !map.getSource(homeCell.source) &&
        !map.getLayer(homeCell.extrusion) && !map.getSource(farCell.source)""")
    # Start a fresh local session to test failure recovery independently of
    # the released sources.
    page.evaluate("""({centre, ring}) => {
        state.confidence = true;
        map.jumpTo({center:centre});
        refreshViewportTiles();
        const bounds = viewportBounds();
        for (const tile of viewport.desired.values()) {
            if (boundsIntersect(tile.bounds, bounds)) addCell(tile.id, tile.id===owner ? ring : null);
        }
    }""", {"centre": point(2016, 2944), "ring": ring})
    page.wait_for_function("!baseVisible() && viewport.loaded.get(owner).ready")
    # A failed new cell must release the lock even with no further camera
    # or source events. A failure outside the screen must not.
    page.evaluate("""() => {
        for (const tile of viewport.desired.values()) {
            if (tile.y === 9526) viewport.loaded.delete(tile.id);
        }
        viewport.signature = null;
    }""")
    page.evaluate("center => {map.jumpTo({center})}", point(2016, 2600))
    page.wait_for_function("""[...viewport.pending].some(id =>
        boundsIntersect(viewport.desired.get(id)?.bounds, viewportBounds()))""")
    assert page.evaluate("""() => {
        const ids = [...viewport.pending];
        const visible = id => boundsIntersect(viewport.desired.get(id)?.bounds, viewportBounds());
        const failed = id => SloiApp.onViewportTileError(viewport.requestId,id,'TOO_DENSE','dense');
        if (baseVisible() || !ids.some(id => !visible(id))) return false;
        failed(ids.find(id => !visible(id)));
        if (baseVisible()) return false;
        failed(ids.find(visible));
        return baseVisible() && map.getPaintProperty(homeCell.extrusion,'fill-extrusion-opacity')===0;
    }"""), "A failed visible cell left an incomplete city pack over the base map"
    page.evaluate("center => {map.jumpTo({center})}", point(2016, 2944))
    page.evaluate("state.confidence=false; discardViewportTiles(true); applyMapState()")
    page.wait_for_function("baseVisible() && !map.getSource(homeCell.source) && !map.getSource(farCell.source)")
    check_rgb(sample(page, "basemap-volumes"), colours["light"]["flat"], "restored vector roof")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        origin = f"http://127.0.0.1:{server.server_port}"
        errors = []

        def intercept(route):
            url = route.request.url
            if url.startswith(origin + "/fixture/"):
                body = vector_tile() if urlsplit(url).path == f"/fixture/14/{X}/{Y}.pbf" else b""
                route.fulfill(body=body, content_type="application/x-protobuf")
            elif url.startswith(origin + "/"):
                route.continue_()
            elif url == "https://tiles.openfreemap.org/planet":
                route.fulfill(json={"tilejson":"3.0.0","minzoom":0,"maxzoom":14,
                    "tiles":[origin + "/fixture/{z}/{x}/{y}.pbf"]}, headers={"Access-Control-Allow-Origin":"*"})
            else:
                route.abort()

        try:
            with sync_playwright() as playwright:
                browser = playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                page = browser.new_page(viewport={"width":390,"height":844}, reduced_motion="reduce")
                page.set_default_timeout(15000)
                page.set_default_navigation_timeout(30000)
                page.route("**/*", intercept)
                page.on("pageerror", lambda error: errors.append(str(error)))
                page.goto(origin)
                wait_for_map(page)
                page.evaluate("center => {map.jumpTo({center,zoom:17,pitch:0,bearing:0})}", point(2016, 2944))
                colours = check_colours(page)
                check_sources(page, colours)
                assert not errors, errors
                browser.close()
        finally:
            server.shutdown()
    print("Building render OK: stable 12 m roof over a 6 m fallback during pan, late loads, failures, distant view, RGB", colours)


if __name__ == "__main__":
    main()
