"""Translucent buildings stop drawing/work early without dropping ready sources."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map


def assert_meter_heights(page):
    expressions = page.evaluate("""() => {
        const layers = ['buildings-3d', ...[...viewport.loaded.keys()].map(id => viewportLayerIds(id).extrusion)
            .filter(id => map.getLayer(id))];
        return Object.fromEntries(layers.map(id => [id, ['height', 'base'].map(
            key => map.getPaintProperty(id, 'fill-extrusion-' + key))]));
    }""")
    for layer, paint in expressions.items():
        assert paint == [["get", "height"], ["get", "min_height"]], (layer, paint)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844})
            context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
            page = context.new_page()
            page.goto(origin)
            wait_for_map(page)
            assert page.evaluate("state.buildingOpacity") == .65
            # Migrate an existing opaque install once. Preserve already more
            # transparent preferences and later changes after the migration.
            for previous in [.96, .4]:
                page.evaluate("""opacity=>{
                    localStorage.removeItem('sloi-building-transparency-v1');
                    localStorage.setItem('sloi-map-state',JSON.stringify({buildingOpacity:opacity}));
                }""", previous)
                page.reload()
                wait_for_map(page)
                assert page.evaluate("state.buildingOpacity") == min(previous, .65)
                assert page.evaluate("localStorage.getItem('sloi-building-transparency-v1')") == "done"
            page.evaluate("state.buildingOpacity=.85;saveState()")
            page.reload()
            wait_for_map(page)
            assert page.evaluate("state.buildingOpacity") == .85, "Migration must not override later choices"
            page.evaluate("""() => {
                window.buildingRequests=[];
                window.heightWrites=[];
                const paint=map.setPaintProperty.bind(map);
                map.setPaintProperty=(id,key,...args)=>{
                    if (key==='fill-extrusion-height' || key==='fill-extrusion-base') heightWrites.push([id,key]);
                    return paint(id,key,...args);
                };
                window.AndroidHost={requestViewportBuildings(text){buildingRequests.push(JSON.parse(text))},cancelViewportBuildings(){}};
                window.zoomForScale=meters=>Math.log2(SloiMapCamera.scaleMeters(59.9,0)/meters);
                map.jumpTo({center:[30.32,59.9],zoom:zoomForScale(100),pitch:40});
                cityPacks.set('fixture',{id:'fixture',status:'installed',revision:'1',bounds:[[30,59],[31,60.5]]});
                state.buildings=true;state.buildingOpacity=.65;refreshViewportTiles();
                const tile=[...viewport.desired.values()].find(t=>t.bounds.west<=30.32 && t.bounds.east>30.32 && t.bounds.south<=59.9 && t.bounds.north>59.9);
                window.fixtureTile=tile.id;
                addViewportTile(tile.id,{featureCount:1,buildings:{type:'FeatureCollection',features:[{
                    type:'Feature',properties:{height:24,min_height:4,house_number:'24'},geometry:{type:'Polygon',coordinates:[[
                        [30.3197,59.8998],[30.3203,59.8998],[30.3203,59.9002],[30.3197,59.9002],[30.3197,59.8998]
                    ]]}
                }]}});
                applyMapState();
                window.fixtureIds=viewportLayerIds(tile.id);
                window.originalBuildingSource=map.getSource(fixtureIds.source);
                window.missingBuildingFrames=0;
                window.distantDrawFrames=0;
                map.on('render',()=>{if(map.getSource(fixtureIds.source)!==originalBuildingSource)missingBuildingFrames++});
                map.on('render',()=>{
                    if(SloiMapCamera.scaleMeters(map.getCenter().lat,map.getZoom())>=250 && map.getLayoutProperty(fixtureIds.extrusion,'visibility')!=='none')distantDrawFrames++;
                });
            }""")
            page.wait_for_function("map.isSourceLoaded(fixtureIds.source)")
            assert page.evaluate("map.getPaintProperty(fixtureIds.extrusion,'fill-extrusion-opacity')") == .65
            assert page.evaluate("map.queryRenderedFeatures({layers:[fixtureIds.extrusion]}).length") > 0
            assert_meter_heights(page)
            # Stream adjacent tiles as separate bridge replies. They must enter
            # the active layer group in their final style, with no full style
            # serialization or reshuffling as individual chunks arrive.
            streamed = page.evaluate("""async () => {
                const original = {read:readViewportJson, apply:applyMapState, move:map.moveLayer, style:map.getStyle};
                let passes=0, moves=0, serializations=0;
                const request=viewport.requestId;
                const tiles=[...viewport.pending].filter(id=>id!==fixtureTile).slice(0,5);
                try {
                    map.getStyle=function(){serializations++;return original.style.call(this)};
                    map.moveLayer=function(...args){moves++;return original.move.apply(this,args)};
                    applyMapState=function(){passes++;return original.apply()};
                    readViewportJson=async id=>{
                        const t=parseViewportTileId(id), b=t.bounds;
                        const x=(b.west+b.east)/2, y=(b.north+b.south)/2;
                        return {schemaVersion:1,pack:{id:'fixture',revision:'1'},featureCount:1,
                            tile:{...t,bounds:[[b.west,b.south],[b.east,b.north]]},
                            buildings:{type:'FeatureCollection',features:[{type:'Feature',
                                properties:{height:18,min_height:0,house_number:'24'},
                                geometry:{type:'Polygon',coordinates:[[[x,y],[x+.0001,y],[x,y+.0001],[x,y]]]}}]}};
                    };
                    for(const id of tiles) await SloiApp.onViewportTileReady(request,id,id);
                    const visible=tiles.every(id=>{
                        const ids=viewportLayerIds(id);
                        return map.getLayoutProperty(ids.flat,'visibility')==='none'
                            && map.getLayoutProperty(ids.extrusion,'visibility')==='visible'
                            && map.getLayoutProperty(ids.numbers,'visibility')==='visible'
                            && map.getPaintProperty(ids.extrusion,'fill-extrusion-opacity')===.65;
                    });
                    original.apply();
                    return {passes,moves,serializations,visible,count:tiles.length,error:viewport.error};
                } finally {
                    map.moveLayer=original.move;map.getStyle=original.style;
                    applyMapState=original.apply;readViewportJson=original.read;
                }
            }""")
            assert streamed["count"] == 5 and streamed["visible"] and not streamed["error"], streamed
            assert streamed["passes"] == streamed["moves"] == streamed["serializations"] == 0, streamed
            # Fade changes without a visibility threshold crossing should
            # only touch opacity, even with several loaded building cells.
            fade = page.evaluate("""() => {
                const visibility = setLayerVisibility;
                let checks = 0;
                updateBuildingVisibility(true, 210);
                const before = map.getPaintProperty(fixtureIds.extrusion, 'fill-extrusion-opacity');
                try {
                    setLayerVisibility = (...args) => { checks++; return visibility(...args); };
                    updateBuildingVisibility(false, 225);
                    const after = map.getPaintProperty(fixtureIds.extrusion, 'fill-extrusion-opacity');
                    return { checks, before, after };
                } finally {
                    setLayerVisibility = visibility;
                    updateBuildingVisibility(true);
                }
            }""")
            assert fade["checks"] == 0 and 0 < fade["after"] < fade["before"], fade
            assert_meter_heights(page)
            opacity = {}
            # Animated centre round-trips can change latitude by ~1e-12°.
            # Approach the cutoff from the hidden side by one micrometre.
            for scale in [80, 175, 251, 600, 250.000001, 240, 225, 210, 200, 100]:
                requests_before = page.evaluate("buildingRequests.length")
                page.evaluate("scale=>map.zoomTo(zoomForScale(scale),{duration:180})", scale)
                page.wait_for_function("!map.isMoving()")
                page.evaluate("refreshViewportTiles()")
                page.wait_for_timeout(220)
                assert page.evaluate("map.getSource(fixtureIds.source)===originalBuildingSource")
                assert page.evaluate("map.getSource(fixtureIds.source)._data.features.length") == 1
                assert abs(page.evaluate("map.getPitch()") - 40) < .01
                assert_meter_heights(page)
                if scale >= 250:
                    actual = page.evaluate("SloiMapCamera.scaleMeters(map.getCenter().lat,map.getZoom())")
                    assert actual >= 250, actual
                    assert page.evaluate("buildingRequests.length") == requests_before, (scale, actual)
                    assert page.evaluate("viewport.requestId") is None
                    assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "none"
                    assert page.evaluate("map.queryRenderedFeatures({layers:[fixtureIds.extrusion]}).length") == 0
                else:
                    assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "visible"
                    opacity[scale] = page.evaluate("map.getPaintProperty(fixtureIds.extrusion,'fill-extrusion-opacity')")
                    effective = page.evaluate("map.getLayer(fixtureIds.extrusion).paint.get('fill-extrusion-opacity')")
                    assert abs(effective - opacity[scale]) < 1e-6, (scale, effective, opacity)
                    if scale <= 200:
                        assert abs(opacity[scale] - .65) < 1e-6, opacity
            assert 0 < opacity[240] < opacity[225] < opacity[210] < opacity[200], opacity
            assert page.evaluate("distantDrawFrames") == 0
            # A lower cutoff flattens the same scene without changing pitch
            # or physical height, then restores it on the same camera.
            pitch = page.evaluate("map.getPitch()")
            page.evaluate("distances.set('buildings',50)")
            assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "none"
            page.evaluate("distances.set('buildings',0)")
            assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "visible"
            assert page.evaluate("map.getPitch()") == pitch
            # Take the count in the same task as the switch. A previously
            # scheduled 3D refresh can otherwise fire between two RPCs.
            requests_before = page.evaluate("""() => {
                const before = buildingRequests.length;
                state.mode='2d';applyMapState();refreshViewportTiles();
                return before;
            }""")
            page.wait_for_timeout(220)
            assert page.evaluate("buildingRequests.length") == requests_before
            assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "none"
            assert page.evaluate("map.getSource(fixtureIds.source)===originalBuildingSource")
            assert page.evaluate("""() => {
                const layers = [...viewport.loaded.keys()].map(viewportLayerIds)
                    .flatMap(ids => [ids.flat, ids.numbers]).filter(id => map.getLayer(id));
                return navigator.onLine && !offlineBasemap.isUsingStreets()
                    && layers.includes(fixtureIds.flat) && layers.includes(fixtureIds.numbers)
                    && layers.every(id => map.getLayoutProperty(id, 'visibility') === 'none')
                    && !map.queryRenderedFeatures({layers}).length;
            }"""), "Local footprints or house numbers remained over the online 2D map"
            page.evaluate("state.mode='3d';applyMapState();refreshViewportTiles()")
            assert page.evaluate("map.getLayoutProperty(fixtureIds.extrusion,'visibility')") == "visible"
            page.evaluate("disableViewportForCurrentSignature('synthetic replacement failure')")
            assert page.evaluate("map.getSource(fixtureIds.source)===originalBuildingSource")
            assert page.evaluate("missingBuildingFrames") == 0
            assert not page.evaluate("heightWrites"), page.evaluate("heightWrites")
            # A 4x5 field fits the economy mode. Its 6x7 speculative
            # neighbourhood does not. A dense neighbour, broken payload
            # and out-of-order native completion must not lose good cells.
            batch = page.evaluate("""async () => {
                discardViewportTiles(true);
                viewport.signature = viewport.blockedSignature = null;
                const original = {bounds:viewportBounds, read:readViewportJson, economy:economyMode};
                const a=tileBounds(15,19142,9524), b=tileBounds(15,19145,9528);
                const box={west:a.west+.00001,north:a.north-.00001,east:b.east-.00001,south:b.south+.00001};
                try {
                    economyMode=true;
                    viewportBounds=()=>box;
                    refreshViewportTiles();
                    const request=viewport.requestId, ids=[...viewport.pending];
                    if (!request) return {error: viewport.error};
                    const visible=ids.filter(id=>boundsIntersect(parseViewportTileId(id).bounds,box));
                    const payload=id=>{
                        const t=parseViewportTileId(id), b=t.bounds;
                        return {schemaVersion:1, pack:{id:'fixture',revision:'1'},featureCount:0,
                            tile:{...t,bounds:[[b.west,b.south],[b.east,b.north]]},
                            buildings:{type:'FeatureCollection',features:[]}};
                    };
                    let release;
                    readViewportJson=async id=>id===ids[0] ? new Promise(resolve=>{release=()=>resolve(payload(id))}) :
                        id===ids.at(-2) ? {} : payload(id);
                    const initial=buildingRequests.length;
                    SloiApp.onViewportTileError(request,ids.at(-1),'TOO_DENSE','dense');
                    const delayed=SloiApp.onViewportTileReady(request,ids[0],ids[0]);
                    await Promise.all(ids.slice(1,-1).map(id=>SloiApp.onViewportTileReady(request,id,id)));
                    SloiApp.onViewportBatchComplete(request);
                    const pending=viewport.pending.size;
                    release(); await delayed;
                    refreshViewportTiles();
                    return {size:ids.length,visible:visible.length,first:visible.every((id,i)=>ids[i]===id),
                        pending, loaded:viewport.loaded.size, failures:viewport.failures.size,
                        done:viewport.requestId===null, retried:buildingRequests.length!==initial};
                } finally {
                    viewportBounds=original.bounds;readViewportJson=original.read;economyMode=original.economy;
                }
            }""")
            assert batch == dict(size=32, visible=20, first=True, pending=1, loaded=30,
                                 failures=2, done=True, retried=False), batch
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Buildings OK: fixed metric heights, 250–200m fade, opacity migration, no distant/2D work, stable camera and sources")


if __name__ == "__main__":
    main()
