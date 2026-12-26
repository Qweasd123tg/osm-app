"""Sample the map framebuffer during real vector tile loading and camera motion."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler
from test_building_info_browser import feature, field, integer, zigzag


PLANET = "https://tiles.openfreemap.org/planet"
ONLINE = PLANET + "/fixture/"
CITY = "https://appassets.androidplatform.net/city-map/v1-" + "b" * 32 + "/"
CORS = {"Access-Control-Allow-Origin": "*"}
Z, X, Y = 14, 9572, 4763


def polygon(bounds, index):
    x, y, right, bottom = bounds
    return field(2, feature(3, [9, zigzag(x), zigzag(y),
        26, zigzag(right - x), 0, 0, zigzag(bottom - y), zigzag(x - right), 0, 15], [0, index]))


def areas(name, items):
    entries = b"".join(polygon(bounds, index) for index, (_, bounds) in enumerate(items))
    values = b"".join(field(4, field(1, kind.encode())) for kind, _ in items)
    return field(3, field(1, name.encode()) + entries + field(3, b"class") + values
                 + integer(5, 4096) + integer(15, 2))


def tiles(offline=False):
    # The installed snapshot has a larger park than the current online map.
    # A loaded online tile has a park, adjacent residential land, grass and water.
    full = (0, 0, 4096, 4096)
    uses = [("park", full)] if offline else [
        ("residential", full), ("park", (1536, 1024, 2560, 3072)),
        ("garden", (1024, 1536, 1536, 2560)), ("meadow", (2560, 1024, 2816, 3072)),
    ]
    covers = [] if offline else [("grass", (2560, 3072, 3584, 4096)), ("wood", (0, 0, 1024, 1024))]
    water = [("lake", (1792, 1024, 2304, 1536))]
    return areas("landuse", uses) + (areas("landcover", covers) if covers else b"") + areas("water", water)


def check(browser, origin, theme):
    context = browser.new_context(viewport={"width": 512, "height": 440}, color_scheme=theme,
                                  reduced_motion="no-preference")
    delayed = []
    errors = []
    hold_east = False
    hold_all = False
    east_url = f"{ONLINE}{Z}/{X+1}/{Y}.pbf"
    online_tile, local_tile = tiles(), tiles(True)

    def will_delay(url):
        return hold_all or (hold_east and url == east_url)

    def reply(route):
        url = route.request.url
        if url == origin + "/probe":
            route.fulfill(content_type="text/html", body="""<!doctype html>
                <link rel="stylesheet" href="/vendor/maplibre-gl.css">
                <div id="map" style="position:fixed;inset:0"></div>
                <script src="/vendor/maplibre-gl.js"></script>
                <script src="/building-info.js"></script>
                <script src="/basemap.js"></script>
                <script src="/street-preview.js"></script>""")
        elif url.startswith(origin + "/"):
            route.continue_()
        elif url == PLANET:
            route.fulfill(json={"tilejson":"3.0.0", "tiles":[ONLINE + "{z}/{x}/{y}.pbf"],
                                "minzoom":14,"maxzoom":14}, headers=CORS)
        elif url.startswith(ONLINE):
            if will_delay(url):
                delayed.append(route)
            else:
                route.fulfill(body=online_tile, content_type="application/x-protobuf", headers=CORS)
        elif url.startswith(CITY):
            route.fulfill(body=local_tile, content_type="application/x-protobuf", headers=CORS)
        else:
            route.abort()

    context.route("**/*", reply)
    page = context.new_page()
    page.set_default_timeout(15000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin + "/probe")
    page.evaluate("""({theme, x, y, z, city}) => {
        window.position = (fractionX,fractionY=.5,dx=0) =>
            new maplibregl.MercatorCoordinate((x+dx+fractionX)/2**z,(y+fractionY)/2**z).toLngLat();
        window.map = new maplibregl.Map({container:'map', center:position(.6), zoom:15.3,
            pitch:0,bearing:0,fadeDuration:180, attributionControl:false,
            cancelPendingTileRequestsWhileZooming:false,
            style:SloiBasemap.createStyle(theme), transformRequest:SloiBasemap.transformRequest});
        window.mainIds = () => map.style.sourceCaches.openmaptiles?.getRenderableIds() || [];
        window.previewReady = () => map.style.sourceCaches['city-street-preview']?.getRenderableIds().length > 0;
        map.once('load', () => {
            window.preview = SloiStreetPreview.install(map,theme);
            preview.setRecord({tileJsonUrl:city+'tilejson.json', bounds:[[30,59.5],[31,60.5]]});
        });
        // Every reading must follow an actual draw. Sample a point anchored to
        // the map using device pixel coordinates, including while easing.
        window.sample = location => {
            const gl=map.painter.context.gl, canvas=map.getCanvas(), pixel=map.project(location);
            const px=Math.round(pixel.x*gl.drawingBufferWidth/canvas.clientWidth);
            const py=Math.round(pixel.y*gl.drawingBufferHeight/canvas.clientHeight);
            if(px<0||px>=gl.drawingBufferWidth||py<0||py>=gl.drawingBufferHeight) return null;
            const rgba=new Uint8Array(4);
            gl.readPixels(px,gl.drawingBufferHeight-1-py,1,1,gl.RGBA,gl.UNSIGNED_BYTE,rgba);
            return [...rgba].slice(0,3);
        };
        window.nextSample = location => new Promise(resolve => {
            map.once('render', () => resolve(sample(location)));
            map.triggerRepaint();
        });
        window.samplePosition = position(.75);
    }""", dict(theme=theme, x=X, y=Y, z=Z, city=CITY))
    page.wait_for_function("map.loaded() && previewReady() && mainIds().length > 0")
    original = page.evaluate("nextSample(samplePosition)")
    page.evaluate("""() => {
        window.frames=[];
        window.record=()=>{const rgb=sample(samplePosition);if(rgb) frames.push(rgb);};
        map.on('render',record);
    }""")
    hold_east = True
    with page.expect_request(east_url):
        page.evaluate("map.easeTo({center:position(.9),duration:400})")
    page.wait_for_function("!map.isMoving() && mainIds().length > 0")
    assert any(r.request.url == east_url for r in delayed), "Expected an outstanding adjacent tile"
    page.evaluate("nextSample(samplePosition)")
    during = page.evaluate("frames")
    hold_east = False
    for route in delayed:
        route.fulfill(body=online_tile, content_type="application/x-protobuf", headers=CORS)
    delayed.clear()
    page.wait_for_function("map.loaded()")
    page.evaluate("nextSample(samplePosition)")
    samples = page.evaluate("map.off('render',record);frames")

    # At the stable point the current online data has only residential land.
    # Edges of older local parks must not appear there for one frame.
    assert during and len(samples) >= 2
    assert all(max(abs(a-b) for a,b in zip(original,pixel)) <= 2 for pixel in samples), (
        f"{theme} green flash during adjacent tile load", original, sorted(set(map(tuple, samples))))
    print(f"{theme} stable online point over {len(samples)} frames", original)

    expected = [32,54,46] if theme == "dark" else [216,234,215]
    water = [20,56,80] if theme == "dark" else [180,216,237]
    for zoom in [15.75,16.25]:
        for point, rgb in [([.5,.5],expected),([.5,.315],water),([.32,.5],expected),
                           ([.66,.5],expected),([.8,.85],expected),([.13,.15],expected)]:
            page.evaluate("({point,zoom})=>map.jumpTo({center:position(...point),zoom})",
                          dict(point=point,zoom=zoom))
            page.wait_for_function("map.loaded()")
            color = page.evaluate("point=>nextSample(position(...point))", point)
            assert max(abs(a-b) for a,b in zip(rgb,color)) <= 2, (theme, zoom, point, rgb, color)

    # Residential land disappears at z16 in the light theme. A park remains
    # the same colour across this boundary, also on intermediate frames.
    page.evaluate("""() => {
        map.jumpTo({center:position(.5),zoom:15.75});
    }""")
    page.wait_for_function("map.loaded()")
    page.evaluate("""() => {
        frames=[];
        samplePosition=position(.5);
        map.on('render',record);
        map.easeTo({zoom:16.25,duration:350});
    }""")
    page.wait_for_function("!map.isMoving() && map.loaded()")
    page.evaluate("nextSample(samplePosition)")
    zoom_frames = page.evaluate("map.off('render',record);frames")
    assert len(zoom_frames) > 2 and all(max(abs(a-b) for a,b in zip(expected,pixel)) <= 2
        for pixel in zoom_frames), (theme, "park zoom", expected, sorted(set(map(tuple,zoom_frames))))

    # Enter a new uncached area. With no online parent or child available,
    # the locally installed park must appear while the online response waits.
    hold_all = True
    page.evaluate("map.jumpTo({center:position(.5,.5,5),zoom:15.3})")
    page.wait_for_function("!mainIds().length && previewReady()")
    page.wait_for_function("map.getPaintProperty('city-street-preview:landuse','fill-opacity') === 1")
    assert delayed
    local = page.evaluate("nextSample(position(.5,.5,5))")
    assert max(abs(a-b) for a,b in zip(expected,local)) <= 2, (theme, "fallback", expected, local)
    hold_all = False
    for route in delayed:
        route.fulfill(body=online_tile, content_type="application/x-protobuf", headers=CORS)
    page.wait_for_function("map.loaded()")
    assert not errors, errors
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--assets", type=Path,
        default=Path(__file__).resolve().parents[1] / "app/src/main/assets")
    args = parser.parse_args()
    with ThreadingHTTPServer(("127.0.0.1",0), partial(QuietHandler,directory=str(args.assets))) as server:
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            with sync_playwright() as playwright:
                browser=playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader","--enable-unsafe-swiftshader"])
                for theme in ["light","dark"]:
                    check(browser,f"http://127.0.0.1:{server.server_port}",theme)
                browser.close()
        finally:
            server.shutdown()
    print("Green continuity OK: stable pixels during a delayed tile, consistent park classes, water and local fallback")


if __name__ == "__main__":
    main()
