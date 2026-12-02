"""Exercise stop markers and platform routes through actual MapLibre map clicks."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import Error, expect, sync_playwright
from test_browser import QuietHandler, wait_for_map


NORTH_POINT = [30.3194262, 59.8411465]
SOUTH_POINT = [30.319661, 59.8406279]
NORTH = {"Id": 39881, "Name": "УЛ. ГАЛСТЯНА", "Latitude": 59.841115,
         "Longitude": 30.319456, "TransportType": "bus"}
SOUTH = {"Id": 39882, "Name": "УЛ. ГАЛСТЯНА", "Latitude": 59.840687,
         "Longitude": 30.319708, "TransportType": "bus"}
ROUTE_POINT = [30.3203, 59.84093]
BUSY_POINT = [30.321, 59.842]
ROUTE_STOP = {"Id": 41000, "Name": "Площадка маршрута", "Latitude": ROUTE_POINT[1],
              "Longitude": ROUTE_POINT[0], "TransportType": "bus", "Routes": []}
PORTAL = "https://transport.orgp.spb.ru/api/visary/"


def bus(route_id, number):
    return {"Id": str(route_id), "ShortName": str(number), "TransportType": "bus"}


def click_stop(page, coordinates):
    point = page.evaluate("coordinates => map.project(coordinates)", coordinates)
    page.mouse.click(point["x"], point["y"])
    popup = page.locator(".stop-popup")
    expect(popup).to_be_visible()
    return popup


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
            nearby = "fail"
            requests, delayed, errors = [], [], []

            def handle(route):
                url = route.request.url
                if url.startswith(origin):
                    route.continue_()
                elif url == PORTAL + "stop/all":
                    requests.append("nearby")
                    if nearby == "fail":
                        route.fulfill(status=503)
                    elif nearby == "hold":
                        delayed.append(route)
                    elif nearby == "ambiguous":
                        route.fulfill(json=[NORTH, {**SOUTH, "Latitude": 59.84102}])
                    else:
                        route.fulfill(json=[NORTH, SOUTH])
                elif url == PORTAL + "stop/39881":
                    requests.append("39881")
                    route.fulfill(json={**NORTH, "Routes": [None, bus(1306, 11), None]})
                elif url == PORTAL + "stop/39882":
                    requests.append("39882")
                    route.fulfill(json={**SOUTH, "Routes": [bus(1693, 62), None, bus(1329, 3)]})
                elif url == PORTAL + "stop/41000":
                    requests.append("41000")
                    route.fulfill(json=ROUTE_STOP)
                elif url == PORTAL + "stop/41001":
                    requests.append("41001")
                    route.fulfill(json={**ROUTE_STOP, "Id": 41001, "Name": "У края карты",
                        "Longitude": BUSY_POINT[0], "Latitude": BUSY_POINT[1],
                        "Routes": [bus(1000 + n, n) for n in range(1, 25)]})
                elif url.startswith(PORTAL + "stop/byRoute?"):
                    route.fulfill(json={"RouteId": 1306, "Number": "11", "TransportType": "bus", "Directions": [
                        {"Direction": 1, "Items": [{"Order": 1, "Shape": "30.3203 59.84093,30.321 59.842",
                            "StartStopId": 41000, "StartStopName": ROUTE_STOP["Name"],
                            "StartStopLongitude": ROUTE_POINT[0], "StartStopLatitude": ROUTE_POINT[1],
                            "FinishStopId": 41001, "FinishStopName": "У края карты",
                            "FinishStopLongitude": BUSY_POINT[0], "FinishStopLatitude": BUSY_POINT[1]}]}]})
                elif url.startswith(PORTAL + "content/search?"):
                    route.fulfill(json=[{"Id": 1306, "Title": "11", "Entity": "route",
                        "Data": '{"TransportType":"bus","LongName":"Маршрут 11"}'}])
                else:
                    route.abort()

            context.route("**/*", handle)
            page = context.new_page()
            page.set_default_timeout(10000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.evaluate("map.jumpTo({center:[30.31954,59.84089],zoom:14.9,pitch:0,bearing:0})")
            page.wait_for_function("moduleHost.get('spb-stops').status==='ready'")
            assert page.evaluate("map.queryRenderedFeatures({layers:['module-spb-stops:stops-point-icon']}).length") == 0
            page.evaluate("map.jumpTo({zoom:15.3})")
            page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-stops:stops-point-icon']})
                .some(f=>f.properties.name==='улица Галстяна')""")
            assert page.evaluate("map.queryRenderedFeatures({layers:['module-spb-stops:stops-label']}).length") == 0
            page.evaluate("map.jumpTo({zoom:17.5})")
            page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-stops:stops-label']})
                .some(f=>f.properties.name==='улица Галстяна')""")
            assert requests == [], "Moving the map does not query routes through stops"

            popup = click_stop(page, NORTH_POINT)
            expect(popup.locator("strong")).to_have_text("улица Галстяна")
            expect(popup.get_by_role("status")).to_have_text("Не удалось загрузить маршруты")
            nearby = "ready"
            popup.get_by_role("button", name="Повторить").click()
            expect(popup.get_by_role("button", name="Автобус 11")).to_be_visible()
            expect(popup.locator(".transport-route-chip svg")).to_have_count(1)
            assert requests == ["nearby", "nearby", "39881"]
            page.locator(".maplibregl-popup-close-button").click()

            nearby = "hold"
            with page.expect_request(PORTAL + "stop/all"):
                popup = click_stop(page, SOUTH_POINT)
            expect(popup.get_by_role("status")).to_have_text("Загружаю маршруты…")
            page.locator(".maplibregl-popup-close-button").click()
            assert page.locator(".stop-popup").count() == 0
            for route in delayed:
                try:
                    route.fulfill(json=[SOUTH])
                except Error:
                    # Chromium can dispose an intercepted request once the popup aborts it.
                    pass
            nearby = "ready"
            popup = click_stop(page, SOUTH_POINT)
            expect(popup.get_by_role("button", name="Автобус 3")).to_be_visible()
            expect(popup.get_by_role("button", name="Автобус 62")).to_be_visible()
            expect(popup.get_by_role("button", name="Автобус 11")).to_have_count(0)
            assert requests.count("39882") == 1, requests
            page.locator(".maplibregl-popup-close-button").click()

            nearby = "ambiguous"
            popup = click_stop(page, NORTH_POINT)
            expect(popup.get_by_role("status")).to_have_text("Выберите площадку")
            expect(popup.locator(".stop-platform")).to_have_count(2)
            expect(popup.locator(".transport-route-chip")).to_have_count(0)
            popup.locator(".stop-platform").first.click()
            expect(popup.get_by_role("button", name="Автобус 11")).to_be_visible()
            popup.get_by_role("button", name="Другие площадки").click()
            expect(popup.locator(".stop-platform")).to_have_count(2)
            popup.locator(".stop-platform").first.click()
            popup.get_by_role("button", name="Автобус 11").click()
            expect(page.locator("#place-query")).to_have_value("Автобус 11")
            expect(page.locator("#search-sheet")).to_have_attribute("aria-hidden", "false")
            found = page.locator("#place-results").get_by_role("button", name="Автобус 11")
            expect(found).to_be_visible()
            found.click()
            page.wait_for_function("!activePanel && moduleHost.get('spb-bus').status==='ready'")
            page.evaluate("point => map.jumpTo({center:point,zoom:17.5,pitch:0,bearing:0})", ROUTE_POINT)
            page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']})
                .some(f=>f.properties.stopId==='41000')""")
            previous_requests = requests.copy()
            popup = click_stop(page, ROUTE_POINT)
            expect(popup.locator("strong")).to_have_text(ROUTE_STOP["Name"])
            expect(popup.get_by_role("status")).to_have_text("Портал не указал маршруты")
            assert requests == previous_requests + ["41000"], "A route stop uses its official ID directly"
            page.locator(".maplibregl-popup-close-button").click()
            page.evaluate("""point => {
                map.jumpTo({center:point});
                map.panBy([0,map.getCanvas().clientHeight/2-110],{duration:0});
            }""", BUSY_POINT)
            projected = page.evaluate("point => map.project(point).y", BUSY_POINT)
            assert 109 <= projected <= 111, projected
            popup = click_stop(page, BUSY_POINT)
            expect(popup.locator(".transport-route-chip")).to_have_count(24)
            box = page.locator(".maplibregl-popup-content").bounding_box()
            assert box and box["y"] >= 0 and box["y"] + box["height"] <= 844, box
            expect(popup.locator("strong")).to_have_text("У края карты")
            page.locator(".maplibregl-popup-close-button").click()
            expect(popup).to_have_count(0)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Stop cards OK: real markers, distinct platforms, retry, cancellation, route search, direct IDs and popup edge anchoring")


if __name__ == "__main__":
    main()
