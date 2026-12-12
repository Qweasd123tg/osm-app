"""Trusted map input keeps control over late asynchronous navigation.

Runs the real UI and MapLibre with controlled geolocation/module replies.
It does not exercise a physical Android device or external services.
"""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import Error, expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map
from test_map_gestures_browser import camera, gesture


LOCATION_STUB = """(() => {
    window.locationCallbacks=[];
    Object.defineProperty(navigator,'geolocation',{value:{
        getCurrentPosition(success,error){locationCallbacks.push({success,error})}
    }});
})()"""
TRANSPORT = "https://transport.orgp.spb.ru/api/visary/"
ROUTE_IDS = {"26": "6026", "27": "6027"}
ROUTE_SHAPE = {
    "RouteId": 6026, "Number": "26", "TransportType": "bus",
    "Directions": [{"Direction": 1, "Items": [{
        "Order": 1, "Shape": "30.30 59.84,30.34 59.86",
        "StartStopId": 1001, "StartStopName": "Первая",
        "StartStopLongitude": 30.30, "StartStopLatitude": 59.84,
        "FinishStopId": 1002, "FinishStopName": "Вторая",
        "FinishStopLongitude": 30.34, "FinishStopLatitude": 59.86,
    }]}],
}


def assert_camera_equal(expected, actual):
    for key in ["zoom", "pitch", "bearing"]:
        assert abs(expected[key] - actual[key]) < 1e-7, (expected, actual)
    assert all(abs(a - b) < 1e-7 for a, b in zip(expected["center"], actual["center"])), (expected, actual)


def trusted_pan(page, cdp):
    # Modal scrims stay visible during their short closing transition. Start
    # the gesture only once its actual hit target is the interactive map.
    page.wait_for_function("!!document.elementFromPoint(145,390)?.closest('#map') && !document.getElementById('map').inert")
    before = camera(page)
    gesture(page, cdp, [(145, 390)], [(245, 425)])
    after = camera(page)
    assert any(abs(a - b) > 1e-5 for a, b in zip(before["center"], after["center"])), (before, after)
    return after


def deliver_location(page, index, latitude=59.8521, longitude=30.3229):
    page.evaluate("""value => locationCallbacks[value.index].success({coords:{
        latitude:value.latitude,longitude:value.longitude,accuracy:12
    }})""", {"index": index, "latitude": latitude, "longitude": longitude})
    page.wait_for_function("!map.isMoving()")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844},
                is_mobile=True, has_touch=True)
            context.add_init_script(LOCATION_STUB)
            delayed_route = {}
            routes_to_hold = set(ROUTE_IDS.values())

            def route_request(route):
                url = route.request.url
                if url.startswith(origin):
                    route.continue_()
                elif url.startswith(TRANSPORT + "content/search?"):
                    query = parse_qs(urlparse(url).query).get("text", [""])[0]
                    route.fulfill(json=[{"Id": ROUTE_IDS[query], "Entity": "route", "Title": query,
                        "Data": '{"LongName":"Первая — Вторая","TransportType":"bus"}'}] if query in ROUTE_IDS else [])
                elif url.startswith(TRANSPORT + "stop/byRoute?"):
                    route_id = parse_qs(urlparse(url).query)["routeId"][0]
                    if route_id in routes_to_hold:
                        delayed_route[route_id] = route
                    else:
                        route.fulfill(json=ROUTE_SHAPE)
                else:
                    route.abort()

            context.route("**/*", route_request)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.wait_for_function("moduleHost && libraryLoaded")
            page.evaluate("""() => {
                map.jumpTo({center:[30.32,59.9],zoom:15,pitch:23,bearing:17});
                window.trustedMapStarts=0;
                map.getCanvasContainer().addEventListener('touchstart',event=>{
                    if(event.isTrusted)trustedMapStarts++;
                },true);
            }""")
            cdp = context.new_cdp_session(page)

            # A delayed fix must not reclaim the map after a real user's pan.
            page.locator("#locate").click()
            page.wait_for_function("locationCallbacks.length===1")
            assert page.locator("#place-status").text_content() == "Определяю местоположение…"
            pin = page.evaluate("selectedPlace")
            dragged = trusted_pan(page, cdp)
            assert page.locator("#place-status").inner_text() == ""
            deliver_location(page, 0)
            assert_camera_equal(dragged, camera(page))
            assert page.evaluate("selectedPlace") == pin
            assert page.locator("#locate").is_enabled()
            assert page.locator("#place-status").inner_text() == ""

            # Cancelling GPS must leave an unrelated search error intact.
            page.evaluate("elements.locate.setAttribute('aria-busy','true');setPlaceStatus('Ошибка поиска',true);invalidateLocation()")
            assert page.locator("#place-status").text_content() == "Ошибка поиска"
            assert page.locator("#place-status").evaluate("node=>node.classList.contains('is-error')")

            # A new explicit location request still navigates when the user waits.
            page.locator("#locate").click()
            page.wait_for_function("locationCallbacks.length===2")
            deliver_location(page, 1, 59.91, 30.35)
            center = camera(page)["center"]
            assert abs(center[0] - 30.35) < 1e-6 and abs(center[1] - 59.91) < 1e-6, center
            assert page.evaluate("selectedPlace.name") == "Рядом со мной"

            # Programmatic camera work must not count as a user's cancellation.
            page.locator("#locate").click()
            page.evaluate("map.zoomTo(14,{duration:120})")
            page.wait_for_function("locationCallbacks.length===3 && !map.isMoving()")
            deliver_location(page, 2, 59.92, 30.36)
            center = camera(page)["center"]
            assert abs(center[0] - 30.36) < 1e-6 and abs(center[1] - 59.92) < 1e-6, center

            pin = page.evaluate("JSON.stringify(selectedPlace)")
            # A late route can draw its line but may not reclaim the camera
            # after the user has panned with its preview still open.
            open_panel(page, "search")
            page.locator("#place-query").fill("26")
            with page.expect_request(TRANSPORT + "stop/byRoute?routeId=6026"):
                page.get_by_role("button", name="Автобус 26", exact=True).click()
            preview = page.locator("#transport-route-panel")
            search = page.locator("#search-sheet")
            layers = page.locator("#layers-sheet")
            expect(preview.get_by_role("status")).to_have_text("Загрузка маршрута…")
            expect(search).to_have_attribute("aria-hidden", "true")
            dragged = trusted_pan(page, cdp)
            routes_to_hold.remove(ROUTE_IDS["26"])
            delayed_route.pop(ROUTE_IDS["26"]).fulfill(json=ROUTE_SHAPE)
            page.wait_for_function("moduleHost.get('spb-bus').status==='ready' && !map.isMoving()")
            assert_camera_equal(dragged, camera(page))
            assert page.evaluate("JSON.stringify(selectedPlace)") == pin
            expect(preview.locator("[data-route-stop]")).to_have_count(2)
            assert page.evaluate("Boolean(map.getSource('module-spb-bus:route-source'))")
            preview.locator("[data-route-close]").click()

            # Dismissing a different preview before its request settles also
            # keeps any late reply from restoring the line or its card.
            open_panel(page, "search")
            page.locator("#place-query").fill("27")
            with page.expect_request(TRANSPORT + "stop/byRoute?routeId=6027"):
                page.get_by_role("button", name="Автобус 27", exact=True).click()
            expect(preview.get_by_role("status")).to_have_text("Загрузка маршрута…")
            preview.locator("[data-route-close]").click()
            dragged = trusted_pan(page, cdp)
            routes_to_hold.remove(ROUTE_IDS["27"])
            try:
                delayed_route.pop(ROUTE_IDS["27"]).fulfill(json={**ROUTE_SHAPE, "RouteId": 6027, "Number": "27"})
            except Error:
                # An intercepted request can already be gone after its signal aborts.
                pass
            page.wait_for_timeout(550)  # Exceed the stale fitBounds animation duration.
            page.wait_for_function("!map.isMoving()")
            assert_camera_equal(dragged, camera(page))
            assert page.evaluate("JSON.stringify(selectedPlace)") == pin
            expect(preview).to_be_hidden()
            assert not page.evaluate("Boolean(map.getSource('module-spb-bus:route-source'))")

            # Reopen the saved route without starting another query after GPS.
            # The route takes ownership while a location permission/fix is pending.
            open_panel(page, "search")
            page.locator("#my-location").click()
            page.wait_for_function("locationCallbacks.length===4")
            page.locator("#search-history-tab").click()
            page.locator("#search-history-panel").get_by_role("button", name="Автобус 26", exact=True).click()
            page.wait_for_function("moduleHost.get('spb-bus').status==='ready' && !map.isMoving()")
            expect(preview.locator(".transport-route-title")).to_have_text("Автобус 26")
            route_camera = camera(page)
            deliver_location(page, 3, 59.95, 30.4)
            assert_camera_equal(route_camera, camera(page))
            assert page.evaluate("JSON.stringify(selectedPlace)") == pin
            assert page.evaluate("Boolean(map.getSource('module-spb-bus:route-source'))")
            expect(preview).to_be_visible()
            expect(search).to_have_attribute("aria-hidden", "true")
            preview.locator("[data-route-close]").click()

            # The trip planner is another entry point that takes camera ownership.
            page.locator("#locate").click()
            page.wait_for_function("locationCallbacks.length===5")
            page.locator("#route-open").click()
            planner = page.locator("#routing-panel")
            expect(planner).to_be_visible()
            planner_camera = camera(page)
            deliver_location(page, 4, 59.95, 30.4)
            assert_camera_equal(planner_camera, camera(page))
            assert page.evaluate("JSON.stringify(selectedPlace)") == pin
            expect(planner).to_be_visible()
            expect(search).to_have_attribute("aria-hidden", "true")
            planner.get_by_role("button", name="Закрыть маршрут").click()

            # A late fix or rejection must not steal the open Layers sheet.
            for index in (5, 6):
                open_panel(page, "search")
                page.locator("#my-location").click()
                page.wait_for_function("length => locationCallbacks.length===length", arg=index + 1)
                page.locator("#close-search").click()
                open_panel(page, "layers")
                before_fix = camera(page)
                if index == 5:
                    deliver_location(page, index, 59.95, 30.4)
                else:
                    page.evaluate("index => locationCallbacks[index].error({code:1})", index)
                assert_camera_equal(before_fix, camera(page))
                assert page.evaluate("JSON.stringify(selectedPlace)") == pin
                expect(layers).to_have_attribute("aria-hidden", "false")
                expect(search).to_have_attribute("aria-hidden", "true")
                expect(preview).to_be_hidden()
                assert page.locator("#place-status").text_content() == ""
                assert page.locator("#locate").get_attribute("aria-busy") is None
                page.locator("#close-sheet").click()

            # The user can pan while the native engine calculates shadows.
            # Accept the requested result without fitting its old viewport.
            page.evaluate("""() => {
                map.jumpTo({zoom: 16, pitch: 0});
                window.AndroidHost = {
                    requestScene: text => { window.sceneRequest = JSON.parse(text); },
                    acceptScene: id => { window.acceptedScene = id; },
                };
                void loadViewportScene("Расчёт до сдвига", {background: false});
            }""")
            request = page.evaluate("sceneRequest")
            bundle = {
                "schemaVersion": 1, "sceneId": "s-1111111111111111", "source": "night",
                "region": {"center": camera(page)["center"], "bounds": request["displayBounds"]},
                "buildings": {"type": "FeatureCollection", "features": []},
                "layers": {"shadows": {"frames": [
                    {"label": "00:00", "altitude": -10, "shadow_bearing": 0, "geometry": None},
                ]}},
            }
            dragged = trusted_pan(page, cdp)
            page.route("**/generated/late.json", lambda route: route.fulfill(json=bundle))
            page.evaluate("id => SloiApp.onSceneReady(id, '/generated/late.json')", request["requestId"])
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate("acceptedScene") == bundle["sceneId"]
            assert_camera_equal(dragged, camera(page))
            assert page.evaluate("trustedMapStarts") >= 4
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Camera ownership OK: trusted pan suppresses late GPS, shadow and transport navigation; route and Layers keep ownership after late GPS; fresh fixes still work")


if __name__ == "__main__":
    main()
