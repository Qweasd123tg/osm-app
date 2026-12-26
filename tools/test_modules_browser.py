"""Module lifecycle, mocked transport, adaptive camera and bounded shadow work."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, assert_public_stop_names, open_extension, open_panel, wait_for_map
from test_map_gestures_browser import camera


BUS_SOURCE = "module-spb-bus:route-source"
BUS_LINE = "module-spb-bus:route-line"
TRANSPORT = "https://transport.orgp.spb.ru"
SHADOW_FRAME = "/generated/perf-frame.json"


def wait_for_module(page, module_id, status="ready"):
    page.wait_for_function("args => moduleHost && moduleHost.get(args.id).status === args.status",
        arg={"id": module_id, "status": status})


def assert_clean_module(page, module_id):
    assert page.evaluate("id => !map.getStyle().layers.some(layer => layer.id.startsWith('module-'+id+':'))", module_id)
    assert page.evaluate("id => !Object.keys(map.getStyle().sources).some(source => source.startsWith('module-'+id+':'))", module_id)


def frame_request(page, index):
    page.wait_for_function("index => frameRequests.at(-1)?.index===index", arg=index)
    return page.evaluate("frameRequests.at(-1)")


def deliver_frame(page, request):
    page.evaluate("r => SloiApp.onFrameReady(r.scene,r.index,r.id,r.url)", {**request, "url": SHADOW_FRAME})


def check_shadow_work(page):
    page.evaluate("""() => {
        window.sceneRequests=[];window.acceptedScenes=[];window.sceneCancellations=0;
        window.frameRequests=[];window.frameCancellations=0;
        window.AndroidHost={
            requestScene:value=>sceneRequests.push(JSON.parse(value)),
            acceptScene:id=>acceptedScenes.push(id),
            cancelScene:()=>sceneCancellations++,
            requestShadowFrame:(scene,index,id)=>frameRequests.push({scene,index,id}),
            cancelShadowFrame:()=>frameCancellations++,
        };
        map.jumpTo({center:[30.32,59.85],zoom:16.5,pitch:0,bearing:0});
    }""")
    before = camera(page)
    open_panel(page, "layers")
    shadow_toggle = page.locator('[data-module="shadows"] .switch')
    shadow_toggle.click()
    wait_for_module(page, "shadows")
    page.locator("#close-sheet").click()
    page.wait_for_function("sceneRequests.length===1")
    scene = page.evaluate("sceneRequests[0]")
    assert scene["currentTimeOnly"] is True
    assert scene["displayBounds"] == page.evaluate("SloiShadowViewport.plan(currentViewportBox())")
    assert page.evaluate("frameRequests.length") == 0

    polygon = {"type": "Polygon", "coordinates": [[[30.32, 59.85], [30.321, 59.85],
        [30.321, 59.851], [30.32, 59.851], [30.32, 59.85]]]}
    offset = scene["timezoneOffsetMinutes"]
    zone = f"{'-' if offset < 0 else '+'}{abs(offset)//60:02d}:{abs(offset)%60:02d}"
    frames = []
    first_minute = min(scene["selectedMinutes"], 1432)
    # An engine result can expose multiple lazy frames. Keep their simulated
    # clock near the current viewport job so automatic refreshes can reuse it.
    for index in range(8):
        minutes = first_minute + index
        label = f"{minutes//60:02d}:{minutes%60:02d}"
        frames.append({"label": label, "time": f'{scene["localDate"]}T{label}:00{zone}',
            "minutes": minutes, "altitude": 30, "shadow_bearing": 210,
            "geometry": polygon if index == 0 else None, "computed": index == 0})
    scene_id = "s-bbbbbbbbbbbbbbbb"
    bundle = {"schemaVersion": 1, "sceneId": scene_id, "source": "device",
        "region": {"center": [30.32, 59.85], "bounds": scene["displayBounds"], "name": "Тест кадров"},
        "buildings": {"type": "FeatureCollection", "features": [{"type": "Feature",
            "properties": {"height": 12, "min_height": 0}, "geometry": polygon}]},
        "layers": {"shadows": {"initialFrameIndex": 0, "frames": frames}}}
    page.route("**" + SHADOW_FRAME, lambda route: route.fulfill(json={"frame": {"geometry": polygon}}))
    page.route("**/generated/perf-scene.json", lambda route: route.fulfill(json=bundle))
    page.evaluate("id => SloiApp.onSceneReady(id,'/generated/perf-scene.json')", scene["requestId"])
    assert page.evaluate("acceptedScenes") == [scene_id]
    assert camera(page) == before
    assert page.evaluate("frameRequests.length") == 0
    expect(page.locator("#time-card")).to_be_hidden()

    for index in range(1, 6):
        page.evaluate("index => showFrame(index)", index)
        deliver_frame(page, frame_request(page, index))
        assert page.evaluate("frames.filter(frame=>frame.geometry!==null).length") <= 3
        assert page.evaluate("[...retainedFrames.values()].reduce((sum,size)=>sum+size,0)") <= 4 * 1024 * 1024
    assert page.evaluate("frames[1].geometry===null && frames[1].computed===false")

    frame_count = page.evaluate("frameRequests.length")
    page.evaluate("map.jumpTo({zoom:12});showFrame(6)")
    page.wait_for_timeout(700)  # Exceed both the frame and viewport debounce.
    assert page.evaluate("frameRequests.length") == frame_count
    assert page.evaluate("sceneRequests.length") == 1
    assert page.evaluate("map.getLayoutProperty('ground-shadows','visibility')") == "none"
    assert page.evaluate("map.getSource('shadows')._data.features.length") == 1
    page.evaluate("map.jumpTo({zoom:17})")
    deliver_frame(page, frame_request(page, 6))
    assert page.evaluate("map.getSource('shadows')._data.features.length") == 1
    frame_count = page.evaluate("frameRequests.length")
    page.evaluate("map.jumpTo({zoom:17.2})")
    page.wait_for_timeout(700)
    assert page.evaluate("frameRequests.length") == frame_count, "Zoom must reuse the computed frame"
    assert page.evaluate("sceneRequests.length") == 1

    # Start an actual outstanding native job before panning. The callback must
    # be invalidated and a fresh request must replace it once the map settles.
    page.evaluate("showFrame(7)")
    interrupted = frame_request(page, 7)
    frame_count = page.evaluate("frameRequests.length")
    cancel_count = page.evaluate("frameCancellations")
    # Check the whole movement in the map's own event loop. An overloaded
    # test runner can return from a 220 ms sleep after the 1200 ms ease ends.
    page.evaluate("""() => {
        window.requestsAtMoveEnd = null;
        map.once("moveend", () => { window.requestsAtMoveEnd = frameRequests.length; });
        startPlayback();
        map.easeTo({center:[30.3201,59.8501],duration:1200});
    }""")
    assert page.evaluate("playbackTimer") is None
    assert page.evaluate("frameCancellations") > cancel_count
    deliver_frame(page, interrupted)
    assert not page.evaluate("frames[7].computed")
    page.wait_for_function("count => requestsAtMoveEnd !== null && !map.isMoving() && frameRequests.length > count", arg=frame_count)
    assert page.evaluate("requestsAtMoveEnd") == frame_count, "No replacement frame may start during a pan"
    replacement = frame_request(page, 7)
    assert replacement["id"] != interrupted["id"]
    deliver_frame(page, replacement)

    frame_count = page.evaluate("frameRequests.length")
    page.evaluate("map.jumpTo({center:[-73.98,40.75]});showFrame(1)")
    page.wait_for_function("sceneRequests.length===2")
    assert page.evaluate("frameRequests.length") == frame_count, "The old viewport may not calculate more frames"
    assert page.evaluate("sceneRequests[1].displayBounds[0][0] < -73")
    assert page.evaluate("map.getSource('shadows')._data.features.length") == 1
    cancel_scene_count = page.evaluate("sceneCancellations")
    page.evaluate("showFrame(7);map.jumpTo({center:[30.3201,59.8501]})")
    page.wait_for_function("count => pendingScene===null && sceneCancellations > count", arg=cancel_scene_count)
    assert page.evaluate("sceneRequests.length") == 2
    assert page.evaluate("frameRequests.length") == frame_count
    assert page.evaluate("map.getSource('shadows')._data.features.length") == 1
    assert page.evaluate("map.getLayoutProperty('ground-shadows','visibility')") != "none"
    open_panel(page, "layers")
    shadow_toggle.click()
    wait_for_module(page, "shadows", "disabled")
    assert page.evaluate("map.getLayoutProperty('ground-shadows','visibility')") == "none"
    assert page.evaluate("pendingScene===null && frameWatchdog===null")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    transport_requests = []
    transport_online = True
    errors = []
    route_payload = {"RouteId": 77, "Number": "3", "TransportType": "bus", "Directions": [
        {"Direction": 1, "Items": [{"Order": 1, "Shape": "30.32 59.85,30.33 59.86",
            "StartStopId": 11, "StartStopName": "Первая", "StartStopLongitude": 30.32, "StartStopLatitude": 59.85,
            "FinishStopId": 12, "FinishStopName": "Вторая", "FinishStopLongitude": 30.33, "FinishStopLatitude": 59.86}]},
        {"Direction": 2, "Items": [{"Order": 1, "Shape": "30.34 59.87,30.33 59.86",
            "StartStopId": 12, "StartStopName": "Вторая", "StartStopLongitude": 30.34, "StartStopLatitude": 59.87,
            "FinishStopId": 11, "FinishStopName": "Первая", "FinishStopLongitude": 30.33, "FinishStopLatitude": 59.86}]},
    ]}

    def network(route):
        request = route.request
        if request.url.startswith(origin):
            route.continue_()
        elif request.url.startswith(TRANSPORT + "/"):
            if not transport_online:
                route.abort()
                return
            transport_requests.append({"url": request.url, "method": request.method, "body": request.post_data})
            headers = {"access-control-allow-origin": origin}
            if urlparse(request.url).path == "/api/visary/content/search":
                route.fulfill(json=[{'Id':77,'Entity':'route','Title':'3',
                    'Data':'{"LongName":"Первая — Вторая","TransportType":"bus"}'}],headers=headers)
            elif urlparse(request.url).path == "/api/visary/stop/byRoute":
                route.fulfill(json=route_payload, headers=headers)
            else:
                route.abort()
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, color_scheme="dark")
            context.route("**/*", network)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.wait_for_function("""moduleHost && ['spb-bus','spb-live','spb-metro','shadows']
                .every(id => moduleHost.entries.has(id))""")
            assert_public_stop_names(page)

            # Tabs expose one task at a time, and the modal owns keyboard input.
            open_panel(page)
            assert page.locator(".bottom-nav").evaluate("node => node.inert")
            open_panel(page, "search")
            expect(page.locator("#place-form")).to_be_visible()
            expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "true")
            open_panel(page, "offline")
            expect(page.locator("#city-pack-list")).to_be_visible()
            expect(page.locator("#search-sheet")).to_have_attribute("aria-hidden", "true")
            open_panel(page, "settings")
            assert page.locator("#economy-mode").is_visible()
            assert page.evaluate("document.documentElement.dataset.theme") == "dark"
            page.locator('#theme-options button[data-theme="light"]').click()
            assert page.evaluate("document.documentElement.dataset.theme") == "light"
            page.emulate_media(color_scheme="dark")
            assert page.evaluate("document.documentElement.dataset.theme") == "light"
            page.locator('#theme-options button[data-theme="system"]').click()
            assert page.evaluate("document.documentElement.dataset.theme") == "dark"
            page.locator('#theme-options button[data-theme="dark"]').click()

            # The base map owns the stop labels. Every optional module starts disabled.
            assert_public_stop_names(page)
            assert page.evaluate("moduleHost.list().every(module=>!module.enabled)")
            for module_id in ["spb-bus", "spb-live", "spb-metro"]:
                assert_clean_module(page, module_id)
            open_panel(page, "layers")
            assert page.locator('[data-layer="sun"]').is_hidden()
            assert page.locator('[data-layer="wind"]').is_hidden()
            assert page.locator('[data-layer="shadows"]').is_hidden()
            assert page.locator('#scene-date-form').is_hidden()
            assert page.locator('[data-module="coordinate-grid"]').count() == 0
            assert page.locator('[data-module="spb-stops"], [data-extension-open="spb-stops"]').count() == 0

            # Transport consumes the provider's bare list and nested Shape geometry.
            open_panel(page)
            bus = page.locator('[data-module="spb-bus"]')
            bus.locator(".switch").click()
            wait_for_module(page, "spb-bus")
            assert len(transport_requests) == 2, transport_requests
            catalog = urlparse(transport_requests[0]["url"])
            assert transport_requests[0]["method"] == "GET"
            assert transport_requests[0]["body"] is None
            assert catalog.path == "/api/visary/content/search"
            assert parse_qs(catalog.query)["text"] == ["3"]
            assert transport_requests[1]["method"] == "GET"
            assert parse_qs(urlparse(transport_requests[1]["url"]).query)["routeId"] == ["77"]
            assert page.evaluate("id => map.getSource(id)._data.features.filter(f=>f.geometry.type==='Point').length", BUS_SOURCE) == 2
            assert page.evaluate("id => map.getSource(id)._data.features.filter(f=>f.geometry.type==='LineString').length", BUS_SOURCE) == 1
            assert bus.locator("form").count() == 0
            settings = open_extension(page, "spb-bus")
            settings.get_by_label("Маршруты Петербурга: Направление").select_option("2")
            settings.get_by_label("Маршруты Петербурга: Показывать остановки").uncheck()
            assert settings.get_by_label("Маршруты Петербурга: Цвет маршрута").count() == 0
            settings.locator("form button[type='submit']").click()
            wait_for_module(page, "spb-bus")
            # Rendering options remain available to module configuration without
            # filling the everyday interface with styling controls.
            page.evaluate("moduleHost.configure('spb-bus',{color:'#1234ab'})")
            wait_for_module(page, "spb-bus")
            assert page.evaluate("id => map.getSource(id)._data.features.length", BUS_SOURCE) == 1
            assert page.evaluate("id => map.getSource(id)._data.features[0].geometry.coordinates[0]", BUS_SOURCE) == [30.34, 59.87]
            assert page.evaluate("id => map.getPaintProperty(id,'line-color')", BUS_LINE) == "#1234ab"
            page.evaluate("map.jumpTo({pitch:35,bearing:24})")
            settings.get_by_role("button", name="Показать модуль Маршруты Петербурга на карте").click()
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate("map.getBounds().contains([30.34,59.87]) && map.getBounds().contains([30.33,59.86])")
            assert page.evaluate("map.getPitch() === 35 && map.getBearing() === 24")
            expect(page.locator("#settings-page")).to_be_hidden()
            expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "true")
            open_panel(page)

            # Built-in stack updates keep module geometry above building overlays.
            page.evaluate("state.layerOrder=['sun','wind','buildings','shadows'];applyMapState()")
            assert page.evaluate("""id => {const ids=map.getStyle().layers.map(l=>l.id);
                return ['buildings-3d','buildings-flat'].every(layer=>ids.includes(layer) && ids.indexOf(id)>ids.indexOf(layer));}""", BUS_LINE)
            bus.locator(".switch").click()
            wait_for_module(page, "spb-bus", "disabled")
            assert_clean_module(page, "spb-bus")
            page.locator("#close-sheet").click()

            # Zoom simplifies geometry without changing the user's camera angle.
            open_panel(page, "settings")
            page.locator("#mode-3d").click()
            page.locator("#settings-back").click()
            page.wait_for_function("!map.isMoving()")
            page.evaluate("map.jumpTo({center:[30.32,59.9],zoom:15})")
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate("map.getPitch()") > 0
            assert page.evaluate("map.getPaintProperty('basemap-volumes','fill-extrusion-opacity')") > 0
            page.evaluate("map.jumpTo({pitch:45,bearing:31})")
            assert abs(page.evaluate("map.getPitch()") - 45) < .01
            assert abs(page.evaluate("map.getBearing()") - 31) < .01
            page.evaluate("map.zoomTo(12,{duration:120})")
            page.wait_for_function("!map.isMoving()")
            assert abs(page.evaluate("map.getPitch()") - 45) < .01
            assert page.evaluate("map.getPaintProperty('basemap-volumes','fill-extrusion-opacity')") == 0
            assert page.evaluate("state.mode") == "3d"
            page.evaluate("map.zoomTo(15,{duration:120})")
            page.wait_for_function("!map.isMoving()")
            assert abs(page.evaluate("map.getPitch()") - 45) < .01
            assert page.evaluate("map.getPaintProperty('basemap-volumes','fill-extrusion-opacity')") > 0
            open_panel(page, "settings")
            page.locator("#mode-2d").click()
            page.locator("#settings-back").click()
            page.wait_for_function("!map.isMoving()")
            page.evaluate("map.jumpTo({zoom:12});map.jumpTo({zoom:15})")
            assert page.evaluate("map.getPitch()") == 0, page.evaluate("({pitch:map.getPitch(),intent:pitchController.intent,mode:state.mode})")
            assert page.evaluate("state.mode") == "2d"
            assert abs(page.evaluate("map.getBearing()") - 31) < .01
            assert page.evaluate("map.getPaintProperty('basemap-volumes','fill-extrusion-opacity')") == 0
            assert page.locator(".map-scale").evaluate("node => getComputedStyle(node,'::after').width") == "100px"
            ground_distance = page.evaluate("""() => {
                const width=map.getCanvas().clientWidth, height=map.getCanvas().clientHeight;
                return map.unproject([width/2,height/2]).distanceTo(map.unproject([width/2+100,height/2]));
            }""")
            scale_label = page.locator("#map-scale-label").inner_text()
            label_distance = float(scale_label.split()[0].replace(",", ".")) * (1000 if "км" in scale_label else 1)
            assert abs(label_distance - ground_distance) / ground_distance < .02

            check_shadow_work(page)
            context.close()

            # TLS/network failure belongs to the module and leaves the map usable.
            transport_online = False
            failed_context = browser.new_context(viewport={"width": 390, "height": 844})
            failed_context.route("**/*", network)
            failed = failed_context.new_page()
            failed.on("pageerror", lambda error: errors.append(str(error)))
            failed.goto(origin)
            wait_for_map(failed)
            open_panel(failed)
            failed_bus = failed.locator('[data-module="spb-bus"]')
            failed_bus.locator(".switch").click()
            wait_for_module(failed, "spb-bus", "error")
            expect(failed_bus.locator(".module-status")).to_have_text("Не удалось загрузить")
            assert_clean_module(failed, "spb-bus")
            assert failed.evaluate("mapReady && !document.getElementById('fatal').classList.contains('is-visible')")
            failed_settings = open_extension(failed, "spb-bus", from_layers=True)
            assert "сертификат" in failed_settings.locator(".module-status").inner_text()
            retry = failed_settings.get_by_role("button", name="Повторить")
            expect(retry).to_be_visible()
            transport_online = True
            retry.click()
            wait_for_module(failed, "spb-bus")
            expect(retry).to_be_hidden()
            assert failed.evaluate("id => Boolean(map.getSource(id))", BUS_SOURCE)
            failed_context.close()
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Modules OK: settings, optional extensions, resource cleanup, mocked transport, failure isolation, adaptive 3D, bounded shadow work")


if __name__ == "__main__":
    main()
