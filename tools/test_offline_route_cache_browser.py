"""Real Worker + IndexedDB across an offline reload, with a synthetic tram feed."""
import argparse
from datetime import datetime, timezone
from functools import partial
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import threading
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


PORTAL = "https://transport.orgp.spb.ru/api/visary/"


def scheme():
    directions = []
    for direction in (1, 2):
        points = list(range(17))
        if direction == 2:
            points.reverse()
        items = []
        for order, (start, end) in enumerate(zip(points, points[1:])):
            segment = {"Order": order}
            for prefix, index in [("StartStop", start), ("FinishStop", end)]:
                segment[prefix + "Id"] = direction * 100 + index
                segment[prefix + "Name"] = f"Площадка {direction}–{index}"
                segment[prefix + "Longitude"] = round(30.28 + index * .004, 4)
                segment[prefix + "Latitude"] = 59.91
            segment["Shape"] = f"{segment['StartStopLongitude']} 59.91,{segment['FinishStopLongitude']} 59.91"
            items.append(segment)
        directions.append({"Direction": direction, "Items": items})
    return {"RouteId": 1135, "Number": "45", "TransportType": "tram", "Directions": directions,
            "OperatorName": "not-part-of-scheme"}


def check_direction(page, direction):
    panel = page.locator("#transport-route-panel")
    expect(panel.locator(f'[data-route-direction="{direction}"]')).to_have_attribute("aria-pressed", "true")
    expect(panel.locator("[data-route-stop]")).to_have_count(17)
    page.wait_for_function("""longitude => moduleHost.get('spb-bus').status === 'ready'
        && map.getSource('module-spb-bus:route-source')?._data.features[0]
             .geometry.coordinates[0][0] === longitude && !map.isMoving()""",
        arg=30.28 if direction == 1 else 30.344)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    offline = False
    errors, workers, offline_requests = [], [], []

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            if not offline:
                route.continue_()
                return
            # The APK's own assets remain available in airplane mode. Fulfill
            # only files under the assets directory while Chromium is offline.
            path = (assets / (urlparse(url).path.lstrip("/") or "index.html")).resolve()
            if path.is_relative_to(assets) and path.is_file():
                route.fulfill(path=path)
            else:
                route.fulfill(status=404)
        elif not url.startswith(PORTAL):
            route.abort()
        elif offline:
            offline_requests.append(url)
            route.abort()
        elif url.startswith(PORTAL + "stop/byRoute?routeId=1135"):
            route.fulfill(json=scheme())
        elif url.startswith(PORTAL + "geometry/vehicle?"):
            route.fulfill(json=[{"VehicleId": 99881, "RouteId": 1135, "TransportType": "tram",
                                 "RouteShortName": "45", "RouteDirection": 2,
                                 "Location": {"Longitude": 30.312, "Latitude": 59.91},
                                 "DateTime": datetime.now(timezone.utc).isoformat()}])
        elif url.startswith(PORTAL + "content/search?"):
            route.fulfill(json=[{"Id": 1135, "Entity": "route", "Title": "45",
                                 "Data": json.dumps({"TransportType": "tram"})}])
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium, headless=True,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, is_mobile=True, has_touch=True)
            context.route("**/*", intercept)
            context.add_init_script("""(() => {
                window.AndroidHost = {
                  listCityPacks() {}, isDarkTheme: () => false, setSystemBarTheme() {},
                  searchPlaces(text) {
                    const {requestId} = JSON.parse(text);
                    queueMicrotask(() => SloiApp.onPlacesReady(requestId, []));
                  }, cancelPlaceSearch() {}
                };
                // Also detect a fetch attempt rejected before it reaches Playwright.
                const fetch = window.fetch.bind(window);
                window.portalRequests = [];
                window.fetch = (url, ...args) => {
                  if (String(url).startsWith('https://transport.orgp.spb.ru/')) portalRequests.push(String(url));
                  return fetch(url, ...args);
                };
            })()""")
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.on("worker", lambda worker: workers.append(worker.url))
            page.goto(origin)
            wait_for_map(page)
            panel = page.locator("#transport-route-panel")
            close = panel.locator("[data-route-close]")
            # Simulate choosing a route at a specific boarding platform.
            assert page.evaluate("openTransportRoute({type:'tram',number:'45',id:'1135',stopId:'204'})")
            check_direction(page, 2)
            page.wait_for_function("""map.getSource('module-spb-live:tram-source')?._data.features
                .some(item => item.properties.routeId === '1135')""")
            assert page.evaluate("SloiBundledModules.cachedRouteCount()") == 1
            assert any(url.endswith("/route-cache.js") for url in workers)
            stored = page.evaluate("""() => new Promise((resolve, reject) => {
                const open = indexedDB.open('sloi-route-cache');
                open.onsuccess = () => {
                  const db = open.result;
                  const request = db.transaction('routes').objectStore('routes').getAll();
                  request.onsuccess = () => { db.close(); resolve(request.result); };
                  request.onerror = () => reject(request.error);
                };
                open.onerror = () => reject(open.error);
            })""")
            assert len(stored) == 1
            assert len(json.loads(stored[0])["Directions"]) == 2
            assert "99881" not in stored[0] and "not-part-of-scheme" not in stored[0]
            close.click()

            offline = True
            workers.clear()
            context.set_offline(True)
            # Some Chromium builds report onLine=true in the new document
            # despite network emulation. Pin the WebView's airplane-mode hint
            # as well as blocking the network and counting every portal call.
            page.add_init_script("Object.defineProperty(navigator, 'onLine', {get: () => false})")
            page.reload()
            wait_for_map(page)
            assert not page.evaluate("navigator.onLine")
            open_panel(page, "search")
            page.locator("#search-history-tab").click()
            page.locator("#search-history-list").get_by_role("button", name="Трамвай 45", exact=True).click()
            check_direction(page, 2)
            assert any(url.endswith("/route-cache.js") for url in workers)
            saved = panel.locator(".transport-route-saved")
            expect(saved).to_be_visible()
            label = saved.inner_text()
            assert label.startswith("Схема от ") and "сейчас" not in label
            boarding = panel.locator('.is-boarding[data-route-stop="204"]')
            expect(boarding).to_be_in_viewport()
            assert boarding.evaluate("""row => {
                const list = row.closest('ol'), bounds = list.getBoundingClientRect(), box = row.getBoundingClientRect();
                return list.scrollTop > 0 && bounds.top <= box.top && box.bottom <= bounds.bottom;
            }""")
            panel.locator('[data-route-direction="1"]').click()
            check_direction(page, 1)
            expect(panel.locator(".is-boarding")).to_have_count(0)
            panel.locator('[data-route-direction="2"]').click()
            check_direction(page, 2)
            expect(boarding).to_be_in_viewport()
            close.click()

            open_panel(page, "search")
            page.locator("#search-results-tab").click()
            page.locator("#place-query").fill("45")
            result = page.locator('#place-results [data-search-result="transport:spb-bus:tram:1135"]')
            expect(result).to_contain_text(label)
            result.click()
            check_direction(page, 1)
            expect(saved).to_have_text(label)
            assert not page.evaluate("map.getSource('module-spb-live:tram-source') != null")
            assert not page.evaluate("portalRequests"), page.evaluate("portalRequests")
            assert not offline_requests, offline_requests
            close.click()
            # The clicked OSM point has no municipal ID. Discover platform
            # 204 and the correct boarding direction from saved schemes only.
            page.evaluate("""choosePlace({kind:'bus_stop',name:'Площадка 2–4',
                latitude:59.91, longitude:30.296}, {duration:0})""")
            popup = page.locator(".stop-popup")
            expect(popup.get_by_role("status")).to_have_text("Сохранённые маршруты")
            popup.get_by_role("button", name="Трамвай 45", exact=True).click()
            check_direction(page, 2)
            expect(boarding).to_be_in_viewport()
            assert not page.evaluate("portalRequests")
            assert not offline_requests, offline_requests
            close.click()
            open_panel(page, "offline")
            expect(page.locator("#saved-scheme-count")).to_have_text("1 маршрут")
            clear = page.locator("#clear-schemes")
            clear.click()
            assert page.evaluate("SloiBundledModules.cachedRouteCount()") == 1
            clear.click()
            expect(page.locator("#saved-schemes")).to_be_hidden()
            page.evaluate("closeSettingsPage()")
            assert page.evaluate("SloiBundledModules.cachedRouteCount()") == 0
            assert not page.evaluate("transportUI.openRoute({type:'tram',number:'45',id:'1135'})")
            expect(panel.locator("[data-route-retry]")).to_be_visible()
            assert not page.evaluate("map.getSource('module-spb-bus:route-source') != null")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Offline route OK: Worker/IndexedDB, offline reload, history, boarding, directions, search, no GPS, clear")


if __name__ == "__main__":
    main()
