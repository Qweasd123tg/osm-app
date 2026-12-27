"""Exercise the adaptive buffer in the packaged MapLibre renderer with deterministic slow frames."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_basemap_cache_browser import PLANET, TILES, CORS, water_tile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []

    def route_request(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif url == PLANET:
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                                "tiles": [TILES + "{z}/{x}/{y}.pbf"]}, headers=CORS)
        elif url.startswith(TILES):
            route.fulfill(body=water_tile(), content_type="application/x-protobuf", headers=CORS)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=parser.parse_args().chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 360, "height": 720}, device_scale_factor=2)
            context.route("**/*", route_request)
            context.add_init_script("""
              localStorage.setItem('sloi-map-camera', JSON.stringify({
                center:[30.31864,59.8981], zoom:16.2, bearing:0, pitch:0
              }));
              let resolution, time = 0;
              window.frameMs=32;
              Object.defineProperty(window, "SloiMapResolution", {
                get() { return resolution; },
                set(api) { resolution={install:(m,t)=>api.install(m,t,()=>time+=window.frameMs)}; }
              });
            """)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.wait_for_function("""map.loaded() && map.getSource('stop-names')._data.features.length &&
                map.queryRenderedFeatures([180,360], {layers:['base-light:water']}).length""")
            assert page.evaluate("map.getLayoutProperty('buildings-flat','visibility')==='none'")
            assert page.evaluate("map.getLayoutProperty('buildings-3d','visibility')==='none'")
            page.evaluate("""() => {
              const canvas=map.getCanvas(), gl=map.painter.context.gl;
              window.measure = async ms => {
                window.frameMs=ms;
                const sizes=[], pixels=[];
                let starts=0, ends=0, resizes=0, bad=false;
                const start=()=>starts++, end=()=>ends++, resize=()=>resizes++;
                function render(){
                  const size=canvas.width;
                  if (sizes.at(-1)===size) return;
                  sizes.push(size);
                  const point=map.project(map.getCenter()), rgba=new Uint8Array(4);
                  if (Math.abs(point.x-180)>.001 || Math.abs(point.y-360)>.001 || canvas.height!==2*size ||
                      canvas.clientWidth!==360 || canvas.clientHeight!==720 ||
                      map.getPixelRatio()!==2 || gl.drawingBufferWidth!==size) bad=true;
                  gl.readPixels(Math.floor(size/2), Math.floor(size*.8), 1, 1, gl.RGBA, gl.UNSIGNED_BYTE, rgba);
                  pixels.push([...rgba]);
                }
                map.on('movestart', start).on('moveend',end).on('resize',resize).on('render',render);
                const before=map.getCenter().lng;
                const done=new Promise(resolve=>map.once('moveend',resolve));
                map.easeTo({center:[before+.0002,59.8981], duration:1650, essential:true});
                await done;
                await new Promise(resolve=>{map.once('render',resolve);map.triggerRepaint()});
                map.off('movestart',start).off('moveend',end).off('resize',resize).off('render',render);
                return {sizes,pixels,starts,ends,resizes,bad,delta:map.getCenter().lng-before};
              };
            }""")
            for ms, sizes in [(32, [720, 518, 720]), (16, [720])]:
                stats = page.evaluate("ms=>measure(ms)", ms)
                assert stats['sizes'] == sizes and not stats['bad'], stats
                assert stats['starts'] == stats['ends'] == 1 and not stats['resizes'], stats
                assert abs(stats['delta'] - .0002) < 1e-7, stats
                assert all(px[-1] == 255 for px in stats['pixels']), stats
            hover = page.evaluate("""() => {
              const query=map.queryRenderedFeatures.bind(map);
              let calls=0;
              map.queryRenderedFeatures=(...args)=>{calls++;return query(...args)};
              map.fire('mousemove',{point:map.project(map.getCenter())});
              const idle=calls;
              map.fire('mousemove',{point:map.project(map.getCenter()),originalEvent:{buttons:1}});
              return {idle,drag:calls-idle};
            }""")
            assert hover == dict(idle=1, drag=0), hover
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Adaptive buffer OK: stable projection and opaque frames, one camera motion, full resolution at rest, single hover query")


if __name__ == "__main__":
    main()
