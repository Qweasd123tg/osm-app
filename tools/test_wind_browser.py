"""Exercise weather, local geometry, projection and offline fallback with the real wind worker."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
import time
from urllib.parse import urlparse, parse_qs

from playwright.sync_api import expect, sync_playwright

from extension_fixture import ExtensionHandler, install_packages
from test_browser import open_extension, wait_for_map, load_scene_fixture


def forecast():
    start = int(time.time()) // 3600 * 3600
    units = {"time": "unixtime", "wind_speed_10m": "m/s", "wind_direction_10m": "°", "wind_gusts_10m": "m/s"}
    return {
        "utc_offset_seconds": 10800, "timezone": "Europe/Moscow",
        "current_units": units, "hourly_units": units,
        "current": {"time": int(time.time()) - 1, "wind_speed_10m": 4.3, "wind_direction_10m": 270, "wind_gusts_10m": 8.8},
        "hourly": {"time": [start + i * 3600 for i in range(25)], "wind_speed_10m": [4.3, 7, 0] + [2] * 22,
                   "wind_direction_10m": [270, 180, 0] + [220] * 22, "wind_gusts_10m": [None] * 25},
    }


def wait_for_field(page):
    page.wait_for_function("""() => {
        const text = document.querySelector('#wind-local')?.textContent || '';
        const layer = map.getLayer("wind-traces")?.implementation;
        return window.fields?.length && layer?.renderingMode === '3d' && !/Считаю|недоступна/.test(text);
    }""")


def wind_pixels(page):
    # Capture the pixels actually changed by the custom layer, in the live
    # shared framebuffer and with the map's own depth test still in effect.
    return page.evaluate("""() => new Promise(resolve=>{
        const layer = map.getLayer("wind-traces").implementation;
        const render = layer.render;
        layer.render = function(gl, ...rest) {
           layer.render = render;
           const w = gl.drawingBufferWidth, h = gl.drawingBufferHeight;
           function read(){
             const pixels = new Uint8Array(w*h*4);
             gl.readPixels(0,0,w,h,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
             return new Uint32Array(pixels.buffer);
           }
           const before = read();
           render.call(this, gl, ...rest);
           const after = read();
           let delta = 0;
           for(let i=0;i<after.length;i++) if(before[i]!==after[i]) delta++;
           resolve(delta);
        };
        map.triggerRepaint();
    })""")


def check_motion(page):
    page.evaluate("""() => {
      const layer=map.getLayer('wind-traces').implementation;
      const render=layer.render;
      window.motionSamples=[];
      layer.render=function(gl, matrix, ...rest) {
        const draw=gl.drawArrays;
        let vertices=0;
        gl.drawArrays=function(type,start,count){vertices+=count;return draw.call(gl,type,start,count)};
        const w=gl.drawingBufferWidth, h=gl.drawingBufferHeight, rows=Math.floor(h*.14);
        const band=y=>{
          const p=new Uint8Array(w*rows*4);
          gl.readPixels(0,y,w,rows,gl.RGBA,gl.UNSIGNED_BYTE,p);
          return new Uint32Array(p.buffer);
        };
        const changed=(a,b)=>a.some((v,i)=>v!==b[i]);
        try {
          const near=band(0),far=band(h-rows);
          render.call(this,gl,matrix,...rest);
          const here = map.getCenter();
          const origin = maplibregl.MercatorCoordinate.fromLngLat(here);
          const size=512*2**Math.floor(map.getZoom());
          const local=SloiWindRender.localMatrix(matrix,{origin,size});
          const x=11,y=-15;
          const projected = map.project(new maplibregl.MercatorCoordinate(origin.x+x/size,origin.y+y/size,0).toLngLat());
          const w=local[3]*x+local[7]*y+local[15];
          const sx=(1+(local[0]*x+local[4]*y+local[12])/w)*map.getCanvas().clientWidth/2;
          const sy=(1-(local[1]*x+local[5]*y+local[13])/w)*map.getCanvas().clientHeight/2;
          motionSamples.push({vertices, moving:map.isMoving(), error:Math.hypot(sx-projected.x, sy-projected.y),
            pitch:map.getPitch(), near:changed(near,band(0)), far:changed(far,band(h-rows))});
        } finally {gl.drawArrays=draw;}
      };
      window.finishWindCheck=()=>{layer.render=render;return motionSamples};
      map.easeTo({center:[30.324,59.8529],zoom:17.15,pitch:60,bearing:48,duration:1300,essential:true});
    }""")
    page.wait_for_function("motionSamples.length > 1 && !map.isMoving()")
    frames = page.evaluate("finishWindCheck()")
    moving = [f for f in frames if f["moving"]]
    assert moving and all(f["vertices"] > 0 and f["error"] < .1 for f in moving), frames
    assert all(f["near"] or f["far"] for f in moving), frames
    assert any(f["pitch"] > 58 and f["far"] for f in frames), frames
    assert wind_pixels(page) > 100


def check_layout(page):
    assert page.evaluate("""() => {
      const rect = document.querySelector('#wind-panel').getBoundingClientRect();
      const dot = document.querySelector('#wind-probe').getBoundingClientRect();
      return rect.left >= 0 && rect.top >= 0 && rect.right <= innerWidth+1 && rect.bottom <= innerHeight+1 &&
        dot.x >= 0 && dot.y >= 0 && (dot.bottom < rect.top || dot.right < rect.left) &&
        document.documentElement.scrollWidth <= innerWidth;
    }""")


def check_departure(page, target):
    # During a long flight, never carry the old district's wind beyond its
    # coverage or draw past a user-selected layer distance until moveend.
    page.evaluate("""target => {
      const layer=map.getLayer('wind-traces').implementation;
      const original=layer.render, frames=[];
      layer.render=function(gl,...args) {
        if (!map.isMoving()) return original.call(this,gl,...args);
        const draw=gl.drawArrays;
        let vertices=0;
        gl.drawArrays=function(mode,start,n) {vertices+=n;return draw.call(this,mode,start,n)};
        try {
          original.call(this,gl,...args);
          const out=target.center ? map.getCenter().lng > 30.5 : buildingScale() > 50;
          frames.push({out,vertices,hidden:document.querySelector('#wind-chip').hidden});
        } finally {gl.drawArrays=draw}
      };
      window.finishDeparture=()=>{layer.render=original;return frames};
      map.easeTo({...target,duration:1000,essential:true});
    }""", target)
    page.wait_for_function("!map.isMoving()")
    frames = page.evaluate("finishDeparture()")
    outside = [f for f in frames if f["out"]]
    assert outside and all(f["vertices"] == 0 and f["hidden"] for f in outside), frames


def scenario(page, origin, calls):
    install_packages(page, "wind")
    page.add_init_script("""
        window.fields = [];
        window.Worker = class extends Worker {
          constructor(...args) {
            super(...args);
            this.addEventListener('message', ({data}) => {
              if (data.field) fields.push({ count:data.field.blocks, width:data.field.grid.width, height:data.field.grid.height });
            });
          }
        };
    """)
    page.goto(origin)
    wait_for_map(page)
    page.wait_for_function("windUI && moduleHost.entries.has('wind')")
    load_scene_fixture(page)
    page.evaluate("""() => {
      map.jumpTo({center:[30.322918,59.852139],zoom:16.6,pitch:0,bearing:0});
      const original = map.querySourceFeatures.bind(map);
      map.querySourceFeatures = (name, options) => options?.sourceLayer === 'transportation_name' ?
        [{properties:{name:'Улица <тест>'},geometry:{type:'LineString',coordinates:[[30.31,59.852139],[30.34,59.852139]]}}] : original(name,options);
    }""")
    assert not calls and page.evaluate("!map.getLayer('wind-traces')")
    settings = open_extension(page, "wind")
    settings.locator("#wind-show").tap()
    expect(page.locator("#wind-panel")).to_be_visible()
    wait_for_field(page)
    assert page.evaluate("fields.at(-1).count > 100 && Math.max(fields.at(-1).height,fields.at(-1).width) <= 180")
    assert page.evaluate("!moduleHost.get('shadows').enabled")
    assert len(calls) == 1
    args = parse_qs(urlparse(calls[0]).query)
    assert abs(float(args["latitude"][0]) - 59.85) < .0001
    assert abs(float(args["longitude"][0]) - 30.30) < .0001
    assert "key" not in args and "30.322918" not in calls[0]
    page.touchscreen.tap(164, 370)
    expect(page.locator("#wind-reading")).to_contain_text("4,3 м/с")
    expect(page.locator("#wind-reading")).to_contain_text("порывы 8,8 м/с")
    expect(page.locator("#wind-reading")).to_contain_text("З → В")
    expect(page.locator("#wind-hours button")).to_have_count(25)
    expect(page.locator("#wind-origin a")).to_have_count(2)
    assert wind_pixels(page) > 100
    check_motion(page)
    before = page.evaluate("fields.length")
    page.locator("#wind-hours button").nth(1).tap()
    expect(page.locator("#wind-reading")).to_contain_text("7 м/с")
    expect(page.locator("#wind-reading")).to_contain_text("Ю → С")
    page.wait_for_function("n => fields.length > n", arg=before)
    page.locator("#wind-hours button").nth(2).tap()
    expect(page.locator("#wind-local")).to_have_text("Штиль")
    assert wind_pixels(page) == 0
    page.locator("#wind-hours button").first.tap()
    wait_for_field(page)
    page.evaluate("map.jumpTo({pitch:52,bearing:-39})")
    page.wait_for_function("!document.querySelector('#wind-probe').hidden && !map.isMoving()")
    check_layout(page)
    page.set_viewport_size({"width": 680, "height": 360})
    page.wait_for_function("map.getCanvas().clientWidth === 680 && !map.isMoving() && !document.querySelector('#wind-probe').hidden")
    check_layout(page)
    assert len(calls) == 1
    page.keyboard.press("Escape")
    expect(page.locator("#wind-panel")).to_be_hidden()
    expect(page.locator("#wind-chip")).to_be_visible()
    page.set_viewport_size({"width": 320, "height": 680})
    page.evaluate("map.jumpTo({pitch:0,bearing:0,zoom:17})")
    page.wait_for_function("!map.isMoving() && map.getLayer('wind-traces')")
    page.locator("#wind-chip").tap()
    check_layout(page)
    assert page.evaluate("SloiApp.closeTransientUi()")
    # A second launch with no network still reuses the matching forecast only.
    page.add_init_script("Object.defineProperty(navigator,'onLine',{configurable:true,value:false})")
    page.reload()
    wait_for_map(page)
    page.wait_for_function("windUI && moduleHost.get('wind').status === 'ready'")
    expect(page.locator("#wind-chip")).to_contain_text("4,3 м/с")
    page.locator("#wind-chip").tap()
    expect(page.locator("#wind-origin")).to_contain_text("Кэш")
    check_departure(page, {"center": [30.73, 59.829]})
    expect(page.locator("#wind-local")).to_contain_text("недоступен")
    assert wind_pixels(page) == 0
    page.locator("#wind-options").tap()
    page.get_by_role("button", name="Вручную", exact=True).tap()
    page.locator("#wind-from").select_option("90")
    page.locator("#wind-show").tap()
    expect(page.locator("#wind-reading")).to_contain_text("В → З")
    expect(page.locator("#wind-origin")).to_have_text("Задано вручную")
    expect(page.locator("#wind-hours")).to_be_hidden()
    page.locator("#wind-close").tap()
    page.evaluate("distances.set('wind',50)")
    check_departure(page, {"zoom": 13})
    expect(page.locator("#wind-chip")).to_be_hidden()
    assert wind_pixels(page) == 0
    page.evaluate("distances.set('wind',0)")
    expect(page.locator("#wind-chip")).to_be_visible()
    page.evaluate("moduleHost.setSuspended(true)")
    assert page.evaluate("!map.getLayer('wind-traces')")
    page.evaluate("moduleHost.setSuspended(false)")
    expect(page.locator("#wind-chip")).to_be_visible()
    page.evaluate("moduleHost.disable('wind')")
    assert page.evaluate("!map.getLayer('wind-traces')")
    expect(page.locator("#wind-chip")).to_be_hidden()
    assert len(calls) == 1


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(ExtensionHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    calls, errors = [], []

    def handle(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif urlparse(url).hostname == "api.open-meteo.com":
            calls.append(url)
            route.fulfill(json=forecast(), headers={"Access-Control-Allow-Origin": "*"})
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 740}, has_touch=True,
                                    is_mobile=True, reduced_motion="reduce")
            page.route("**/*", handle)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.set_default_timeout(12000)
            try:
                scenario(page, origin, calls)
            finally:
                if errors:
                    print("WebView errors", errors)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Wind browser OK: real worker, sheltered street view, motion, hourly changes, offline cache, manual mode, range and cleanup")


if __name__ == "__main__":
    main()
