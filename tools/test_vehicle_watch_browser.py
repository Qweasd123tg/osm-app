"""Exercise vehicle selection, the Android message contract and scheduled wait display."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta, timezone
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO, set_ends
from test_route_stops_browser import LINE
from test_routing_browser import TRANSIT


BRIDGE = """window.watchMessages = [];
window.VehicleWatchHost = {postMessage(json) {
  const value = JSON.parse(json);
  watchMessages.push(value);
  const detail = value.action === 'start' ? {active:true,watch:value.watch} : {active:false};
  queueMicrotask(() => dispatchEvent(new CustomEvent('sloi-vehicle-watch',{detail})));
}};"""


def verify(page):
    page.evaluate("map.jumpTo({center:[30.33,59.93],zoom:16,pitch:0,bearing:0})")
    page.evaluate("moduleHost.enable('spb-live')")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']}).length > 0""")
    point = page.evaluate("map.project([30.33,59.93])")
    page.touchscreen.tap(point["x"], point["y"])
    page.locator(".watch-action").tap()
    dialog = page.locator(".watch-dialog")
    expect(dialog).to_contain_text("машина 730")
    dialog.get_by_role("button", name="Конечная", exact=True).tap()
    expect(dialog).to_contain_text("перестанет передавать координаты")
    assert page.evaluate("watchMessages") == [{"action": "state"}]
    dialog.locator(".primary-button").tap()
    expect(dialog).to_contain_text("Наблюдение включено")
    assert page.evaluate("watchMessages.at(-1)") == {"action": "start", "watch": {
        "vehicleId": "730", "number": "11", "routeId": "1306", "type": "bus",
        "coordinates": [30.4904, 59.912], "name": "Конечная"}}
    dialog.locator(".watch-close").tap()
    page.locator("#transport-open").tap()
    page.locator(".watch-status").tap()
    dialog.get_by_text("Остановить наблюдение").tap()
    expect(dialog).to_be_hidden()
    expect(page.locator(".watch-status")).to_be_hidden()
    assert page.evaluate("watchMessages.at(-1)") == {"action": "stop"}
    page.locator(".transport-close").tap()
    page.touchscreen.tap(point["x"], point["y"])
    page.locator(".watch-action").tap()
    dialog.get_by_text("Выбрать точку на карте").tap()
    expect(page.locator(".watch-picker")).to_be_visible()
    page.touchscreen.tap(150, 250)
    expect(dialog).to_contain_text("Точка на карте")
    page.evaluate("SloiApp.closeTransientUi()")
    expect(dialog).to_contain_text("Или выберите остановку")
    page.keyboard.press("Escape")
    expect(dialog).to_be_hidden()
    assert len(page.evaluate("watchMessages")) == 3
    assert not page.evaluate("gpsStarts")
    page.evaluate("moduleHost.disable('spb-live')")
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    card = page.locator(".routing-option").first
    expect(card).to_contain_text("37 мин")
    expect(card).to_contain_text("ждать 17 мин")
    expect(page.locator(".routing-boarding")).to_contain_text("ждать 17 мин · интервал ≈ 20 мин")
    expect(page.locator(".routing-local-note")).to_contain_text("Часть машин не передаёт координаты")
    page.locator(".routing-run-select").select_option("1")
    expect(card).to_contain_text("43 мин")
    expect(page.locator(".routing-boarding")).to_contain_text("ждать 23 мин")
    page.locator(".routing-run-select").select_option("0")
    card.tap()
    page.locator(".guide-cue").tap()
    expect(page.locator(".guide-stops")).to_contain_text("ждать 17 мин · интервал ≈ 20 мин")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    schedule = {"RouteId": "1306", "RouteNumber": "11", "TransportType": "bus",
                "ServiceId": "432", "Direction": False}
    errors = []

    def intercept(route):
        url = urlsplit(route.request.url)
        if route.request.url.startswith(origin + "/"):
            return route.continue_()
        if url.path == "/api/visary/geometry/vehicle":
            return route.fulfill(json=[{"VehicleId": 730, "RouteId": 1306, "RouteShortName": "11",
                "Location": {"Longitude": 30.33, "Latitude": 59.93}, "TransportType": "bus",
                "RouteDirection": 0, "DateTime": datetime.now(timezone.utc).isoformat()}])
        if url.path == "/api/visary/stop/byRoute":
            return route.fulfill(json=LINE)
        if url.path == "/transit-api-otp/routes":
            query = parse_qs(url.query)
            if query["transports"] == ["subway"]:
                return route.fulfill(json={"success": True, "result": []})
            start = datetime.fromisoformat(query["startTime"][0]) + timedelta(minutes=17)
            schedule["Departure"] = (start + timedelta(minutes=2)).strftime("%H:%M:%S")
            trip = deepcopy(TRANSIT["result"][0])
            trip.update(startTime=start.isoformat(), endTime=(start + timedelta(minutes=20)).isoformat())
            trip["stages"][1].update(routeID="1306", routeNumber="11")
            trip["stages"][1]["stops"][0]["stopID"] = "41000"
            later = deepcopy(trip)
            later.update(startTime=(start + timedelta(minutes=6)).isoformat(),
                         endTime=(start + timedelta(minutes=26)).isoformat())
            later["stages"][1]["routeNumber"] = "12"
            later["stages"][1]["routeID"] = "1307"
            return route.fulfill(json={"success": True, "result": [trip, later]})
        if url.path == "/api/visary/stop/plan":
            return route.fulfill(json=[schedule])
        if url.path == "/api/visary/stop/frequency":
            return route.fulfill(json=[dict(schedule, StopId="41000", StartTime="00:00:00",
                                            EndTime="24:00:00", HeadwaySecs=1200)])
        return route.abort()

    try:
        with sync_playwright() as driver:
            browser = driver.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 740}, reduced_motion="reduce", has_touch=True)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.add_init_script(GEO)
            page.add_init_script(BRIDGE)
            page.route("**/*", intercept)
            page.goto(origin)
            wait_for_map(page)
            verify(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
    print("Vehicle watch OK: exact vehicle, stop and map selection, cancellation, 17-minute wait, interval and guidance")


if __name__ == "__main__":
    main()
