"""Exercise stop labels, selected route markers and platform cards through real clicks."""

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


def click_stop_name(page, coordinates):
    # The ordinary map shows only text. A label can be offset from its
    # geographic anchor, so find a pixel that actually hits the platform.
    hit = page.wait_for_function("""coordinates => {
        const anchor = map.project(coordinates);
        if (!map.getLayer('stop-names')) return false;
        for (let radius = 0; radius <= 80; radius += 4) {
            for (const [dx, dy] of [[0, radius], [0, -radius], [radius, 0], [-radius, 0],
                    [radius, radius], [radius, -radius], [-radius, radius], [-radius, -radius]]) {
                const point = {x:anchor.x + dx, y:anchor.y + dy};
                if (map.queryRenderedFeatures([point.x, point.y], {layers:['stop-names']}).some(feature =>
                        map.project(feature.geometry.coordinates).dist(anchor) < 3)) return point;
            }
        }
        return false;
    }""", arg=coordinates).json_value()
    page.mouse.click(hit["x"], hit["y"])
    popup = page.locator(".stop-popup")
    expect(popup).to_be_visible()
    return popup


def check_stop_bounds(page, popup):
    # The map fills the screen underneath the transport sheet. Screen
    # containment alone cannot tell whether the last rows are tappable.
    inside = """() => {
        const panel = document.querySelector('#transport-route-panel');
        const card = document.querySelector('.stop-card .maplibregl-popup-content');
        if (!card || !panel) return false;
        const area = SloiMapCamera.panelViewport(map.getCanvas(), panel, 8);
        const box = card.getBoundingClientRect();
        return area && box.x >= area.left - 1 && box.y >= area.top - 1
            && box.right <= area.right + 1 && box.bottom <= area.bottom + 1;
    }"""
    for width, height in [(390, 844), (320, 568), (780, 360), (390, 844)]:
        page.set_viewport_size({"width": width, "height": height})
        page.wait_for_function(inside)
        popup.locator(".transport-route-chip").last.scroll_into_view_if_needed()
        page.wait_for_function("""() => {
            const node = document.querySelector('.stop-card .transport-route-chip:last-child');
            const r = node.getBoundingClientRect();
            return node.contains(document.elementFromPoint(r.x + r.width / 2, r.y + r.height / 2));
        }""")
        expect(page.locator(".stop-card .maplibregl-popup-close-button")).to_be_in_viewport()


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
                    requests.append("route:" + url.split("routeId=")[-1])
                    route.fulfill(json={"RouteId": 1306, "Number": "11", "TransportType": "bus", "Directions": [
                        {"Direction": 1, "Items": [{"Order": 1, "Shape": "30.3203 59.84093,30.321 59.842",
                            "StartStopId": 41000, "StartStopName": ROUTE_STOP["Name"],
                            "StartStopLongitude": ROUTE_POINT[0], "StartStopLatitude": ROUTE_POINT[1],
                            "FinishStopId": 41001, "FinishStopName": "У края карты",
                            "FinishStopLongitude": BUSY_POINT[0], "FinishStopLatitude": BUSY_POINT[1]}]},
                        {"Direction": 2, "Items": [{"Order": 1, "Shape": "30.321 59.842,30.319456 59.841115",
                            "StartStopId": 41001, "StartStopName": "У края карты",
                            "StartStopLongitude": BUSY_POINT[0], "StartStopLatitude": BUSY_POINT[1],
                            "FinishStopId": NORTH["Id"], "FinishStopName": NORTH["Name"],
                            "FinishStopLongitude": NORTH["Longitude"], "FinishStopLatitude": NORTH["Latitude"]}]}]})
                elif url.startswith(PORTAL + "content/search?"):
                    requests.append("catalog")
                    route.fulfill(json=[])
                else:
                    route.abort()

            context.route("**/*", handle)
            page = context.new_page()
            page.set_default_timeout(10000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.evaluate("map.jumpTo({center:[30.31954,59.84089],zoom:14.9,pitch:0,bearing:0})")
            assert not page.evaluate("moduleHost.entries.has('spb-stops')")
            page.evaluate("map.jumpTo({zoom:15.3})")
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate("""!map.getLayer('stop-names')
                || !map.queryRenderedFeatures({layers:['stop-names']}).length""")
            page.evaluate("map.jumpTo({zoom:17.5})")
            page.wait_for_function("""map.getLayer('stop-names')
                && map.queryRenderedFeatures({layers:['stop-names']})
                    .some(f=>f.properties.name==='улица Галстяна')""")
            assert page.evaluate("""() => {
                const layers = map.getStyle().layers.filter(layer => layer.source === 'stop-names');
                return layers.length === 1 && layers[0].type === 'symbol'
                    && !layers[0].layout['icon-image']
                    && layers[0].layout['text-field']
                    && !map.getStyle().layers.some(layer => layer.id.startsWith('module-spb-stops:'));
            }"""), "The ordinary map has text-only stop labels"
            assert requests == [], "Moving the map does not query routes through stops"

            popup = click_stop_name(page, NORTH_POINT)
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
                popup = click_stop_name(page, SOUTH_POINT)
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
            popup = click_stop_name(page, SOUTH_POINT)
            expect(popup.get_by_role("button", name="Автобус 3")).to_be_visible()
            expect(popup.get_by_role("button", name="Автобус 62")).to_be_visible()
            expect(popup.get_by_role("button", name="Автобус 11")).to_have_count(0)
            assert requests.count("39882") == 1, requests
            page.locator(".maplibregl-popup-close-button").click()

            nearby = "ambiguous"
            popup = click_stop_name(page, NORTH_POINT)
            expect(popup.get_by_role("status")).to_have_text("Выберите площадку")
            expect(popup.locator(".stop-platform")).to_have_count(2)
            expect(popup.locator(".transport-route-chip")).to_have_count(0)
            popup.locator(".stop-platform").last.click()
            expect(popup.get_by_role("button", name="Автобус 62")).to_be_visible()
            south = [SOUTH["Longitude"], SOUTH["Latitude"]]
            assert page.evaluate("popup.getLngLat().toArray()") == south
            popup.get_by_role("button", name="Сюда", exact=True).click()
            expect(page.locator("#routing-to")).to_have_value("Ул. Галстяна")
            page.wait_for_function("""point => {
                const marker=document.querySelector('.routing-draft-marker[data-endpoint=to]')?.getBoundingClientRect();
                const target=map.project(point);
                return marker && Math.hypot(target.x-marker.x-marker.width/2,target.y-marker.y-marker.height/2)<2;
            }""", arg=south)
            page.evaluate("routingUI.close()")
            # Opening the search pin again retains the resolved platform ID.
            page.evaluate("""point=>choosePlace({kind:'bus_stop',name:'улица Галстяна',
                longitude:point[0],latitude:point[1]},{move:false})""", NORTH_POINT)
            expect(popup.locator(".stop-platform")).to_have_count(2)
            popup.locator(".stop-platform").last.click()
            expect(popup.get_by_role("button", name="Автобус 62")).to_be_visible()
            assert page.evaluate("[selectedPlace.longitude,selectedPlace.latitude]") == south
            page.locator(".maplibregl-popup-close-button").click()
            page.wait_for_function("map.queryRenderedFeatures({layers:['selected-location']}).length>0")
            count = len(requests)
            popup = click_stop(page, south)
            expect(popup.get_by_role("button", name="Автобус 62")).to_be_visible()
            assert len(requests) == count, requests
            page.locator(".maplibregl-popup-close-button").click()
            page.evaluate("selectedPlace=null;restoreSelectedLocation()")
            popup = click_stop_name(page, NORTH_POINT)
            expect(popup.locator(".stop-platform")).to_have_count(2)
            popup.locator(".stop-platform").first.click()
            expect(popup.get_by_role("button", name="Автобус 11")).to_be_visible()
            popup.get_by_role("button", name="Другие площадки").click()
            expect(popup.locator(".stop-platform")).to_have_count(2)
            popup.locator(".stop-platform").first.click()
            before_route = requests.copy()
            popup.get_by_role("button", name="Автобус 11").click()
            route_panel = page.locator("#transport-route-panel")
            expect(route_panel.locator(".transport-route-title")).to_have_text("Автобус 11")
            expect(route_panel.locator('[data-route-direction="2"]')).to_have_attribute("aria-pressed", "true")
            expect(page.locator("#search-sheet")).to_have_attribute("aria-hidden", "true")
            assert requests == before_route + ["route:1306"], requests
            route_panel.locator('[data-route-direction="1"]').click()
            page.wait_for_function("!activePanel && moduleHost.get('spb-bus').status==='ready'")
            page.evaluate("point => map.jumpTo({center:point,zoom:17.5,pitch:0,bearing:0})", ROUTE_POINT)
            page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']})
                .some(f=>f.properties.stopId==='41000')""")
            assert page.evaluate("""!map.getLayer('stop-names')
                || !map.queryRenderedFeatures({layers:['stop-names']}).length"""), "The selected line owns its stop labels"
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
            # Reproduce the first post-pan frame deterministically. Rendered
            # symbols lag the line, but the platform already exists in its
            # loaded tile. Keep the real click and map projection.
            page.wait_for_function("""p => map.queryRenderedFeatures(map.project(p))
                .some(f=>f.layer.id==='module-spb-bus:route-line')""", arg=BUSY_POINT)
            page.evaluate("""() => {
                const query = map.queryRenderedFeatures;
                window.hitLineOnly = false;
                map.queryRenderedFeatures = function(point, options) {
                    const hits = query.apply(this, arguments);
                    if (options || !Number.isFinite(point?.x)
                        || !hits.some(f=>f.layer.id==='module-spb-bus:route-line')) return hits;
                    map.queryRenderedFeatures = query;
                    window.hitLineOnly = true;
                    return hits.filter(f=>f.layer.id==='module-spb-bus:route-line');
                };
            }""")
            popup = click_stop(page, BUSY_POINT)
            assert page.evaluate("hitLineOnly")
            expect(popup.locator(".transport-route-chip")).to_have_count(24)
            box = page.locator(".maplibregl-popup-content").bounding_box()
            assert box and box["y"] >= 0 and box["y"] + box["height"] <= 844, box
            expect(popup.locator("strong")).to_have_text("У края карты")
            check_stop_bounds(page, popup)
            page.locator(".maplibregl-popup-close-button").click()
            expect(popup).to_have_count(0)
            # Search -> boarding point -> line. Two Back actions collapse and
            # leave the line. A third one restores the original search list.
            route_panel.locator("[data-route-close]").click()
            page.wait_for_function("!map.getSource('module-spb-bus:route-source')")
            nearby = "good"
            page.locator("#search-button").click()
            field = page.locator("#place-query")
            field.fill("остановка Галстяна")
            matches = page.locator('[data-place-kind="bus_stop"]')
            matches.first.click()
            chips = page.locator(".stop-popup .transport-route-chip")
            chips.first.wait_for()
            number = chips.first.inner_text()
            chips.first.click()
            expect(route_panel).to_be_visible()
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.evaluate("SloiApp.closeTransientUi()")
            expect(route_panel).to_be_hidden()
            expect(chips.first).to_have_text(number)
            assert page.evaluate("SloiApp.closeTransientUi()")
            expect(matches.first).to_be_visible()
            expect(field).to_have_value("остановка Галстяна")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Stop cards OK: text-only labels, distinct platforms, retry, cancellation, exact route and direction, direct IDs and popup edge anchoring")


if __name__ == "__main__":
    main()
