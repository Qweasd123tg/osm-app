"""Exercise local cell reuse, pending reads and the memory budget with deterministic pans."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map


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
            result = page.evaluate("""async () => {
                const requests = [];
                window.AndroidHost = {
                    requestViewportBuildings(text) { requests.push(JSON.parse(text).tiles); },
                    cancelViewportBuildings() {}
                };
                map.jumpTo({center:[30.32,59.9],zoom:17.5,pitch:30});
                clearTimeout(viewport.timer);
                cityPacks.set('fixture',{id:'fixture',status:'installed',revision:'1',bounds:[[30,59],[31,60.5]]});
                state.buildings = true;
                const X = Math.floor(longitudeToTileX(30.32,15)), Y = Math.floor(latitudeToTileY(59.9,15));
                const id = (x,y=0) => viewportTileId(15,X+x,Y+y);
                const move = x => {
                    const b = tileBounds(15,X+x,Y);
                    viewportBounds = () => ({west:b.west+.0001, east:b.east-.0001,
                        north:b.north-.0001, south:b.south+.0001});
                    refreshViewportTiles();
                };
                const reset = () => {
                    discardViewportTiles(true);
                    viewport.signature = viewport.blockedSignature = null;
                };
                const payload = key => {
                    const t = parseViewportTileId(key), b = t.bounds;
                    const x = (b.west+b.east)/2, y = (b.north+b.south)/2;
                    return {schemaVersion:1,pack:{id:'fixture',revision:'1'},featureCount:1,
                        tile:{...t,bounds:[[b.west,b.south],[b.east,b.north]]},
                        buildings:{type:'FeatureCollection',features:[{type:'Feature',
                            properties:{height:18,min_height:0},
                            geometry:{type:'Polygon',coordinates:[[[x,y],[x+.0001,y],[x,y+.0001],[x,y]]]}}]}};
                };
                const read = readViewportJson;
                readViewportJson = async key => payload(key);
                const deliver = () => Promise.all([...viewport.pending].map(key =>
                    SloiApp.onViewportTileReady(viewport.requestId,key,key)));
                move(0);
                await deliver();
                const sourceId = viewportLayerIds(id(-1)).source;
                const source = map.getSource(sourceId);
                for (let i=1; i<=8; i++) { move(i%2); await deliver(); }
                const pans = {requests:requests.map(batch => batch.length),
                    reused:!!source && map.getSource(sourceId)===source,
                    count:viewport.loaded.size, status:elements.dataStatus.textContent};
                reset();

                // Delay both URL responses across the pan. Even a fetch implementation
                // ignoring abort must never let an old callback own a new request.
                readViewportJson = read;
                const fetchBefore = window.fetch;
                const delayed = [];
                window.fetch = (url,{signal}) => new Promise(resolve => {
                    const key = new URL(url).pathname.slice('/viewport/'.length);
                    delayed.push({signal, finish:()=>resolve(new Response(JSON.stringify(payload(key))))});
                });
                const begin = key => SloiApp.onViewportTileReady(viewport.requestId,key,'/viewport/'+key);
                move(0);
                const common = begin(id(0)), obsolete = begin(id(-1));
                move(1);
                const kept = !delayed[0].signal.aborted && delayed[1].signal.aborted;
                const dedup = requests.at(-1).every(tile=>tile.x!==X || tile.y!==Y);
                delayed[0].finish();
                delayed[1].finish();
                await Promise.all([common, obsolete]);
                const installed = viewport.loaded.has(id(0)) && !viewport.loaded.has(id(-1));
                const stale = begin(id(1));
                cityPacks.get('fixture').revision = '2';
                move(1);
                delayed[2].finish();
                await stale;
                const revised = delayed[2].signal.aborted && !viewport.loaded.size && viewport.pending.has(id(1));
                window.fetch = fetchBefore;
                reset();

                // A retained URL can be pruned by the next native batch.
                // Wait for its remaining callbacks before retrying once.
                cityPacks.get('fixture').revision = '1';
                move(0);
                let rejectRead;
                readViewportJson = () => new Promise((_,reject) => { rejectRead = reject; });
                const pruned = begin(id(0));
                move(1);
                const before = requests.length;
                rejectRead(new Error("HTTP 404"));
                await pruned;
                const waited = requests.length === before;
                readViewportJson = async key => payload(key);
                await deliver();
                const retried = requests.length === before+1 && requests.at(-1).length===1 &&
                    viewport.pending.size===1 && viewport.pending.has(id(0));
                readViewportJson = async () => { throw new Error("HTTP 404"); };
                await deliver();
                const stopped = requests.length === before+1 && !viewport.pending.size &&
                    viewport.failures.has(id(0)) && viewport.loaded.size===8;
                reset();

                economyMode = true;
                move(0);
                readViewportJson = async key => ({...payload(key), _byteSize:4*1024*1024});
                for (const key of [id(-1),id(1),id(0)]) await SloiApp.onViewportTileReady(viewport.requestId,key,key);
                const budget = viewport.loaded.has(id(0)) && viewport.loaded.size===2 &&
                    [...viewport.loaded.values()].reduce((n,e)=>n+e.byteSize,0)===viewportBudget().bytes;
                reset();
                return {pans,kept,dedup,installed,revised,waited,retried,stopped,budget};
            }""")
            pans = result.pop("pans")
            assert pans["requests"] == [9, 3] and pans["reused"], pans
            assert pans["count"] == 12 and "9/9" in pans["status"], pans
            assert all(result.values()), result
            browser.close()
            print("Building reuse OK: 12 cells for eight pans, shared reads, revision changes, bounded retry, visible cells first")
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
