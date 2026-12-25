"""Schedule loading keeps the panel stable and run selection keeps camera ownership."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO, set_ends
from test_routing_browser import TRANSIT


def check_timeline(page, number, wait):
    card = page.locator(".routing-option").first
    line = card.locator(".trip-timeline")
    expect(card.locator(".routing-option-distance")).to_have_text("4,2 км")
    expect(line.locator(".trip-number")).to_have_text(number)
    expect(line).to_have_attribute("role", "img")
    parts = line.evaluate("""line => {
        const r = line.getBoundingClientRect();
        const parent = line.parentElement;
        const style = getComputedStyle(parent);
        const inner = parent.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
        return { full: Math.abs(r.width - inner) < 1, width:r.width, parts:[...line.children].map(el =>
          [el.dataset.kind, el.getBoundingClientRect().width]) };
    }""")
    assert parts["full"] and parts["width"] > 190
    assert [kind for kind, _ in parts["parts"]] == ["walk", "wait", "transit"]
    for (_, width), mins in zip(parts["parts"], [2, wait, 18]):
        assert abs(width - parts["width"] * mins / (20 + wait)) < .7, parts
    expect(card.locator(".routing-wait-badge")).to_contain_text(f"ждать {wait} мин")
    expect(page.locator(".routing-approach")).to_contain_text("Пешком 2 мин · на остановке в")


def run(page, pending, schedules):
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    row = page.locator(".routing-boarding")
    expect(row).to_contain_text("интервал уточняется")
    check_timeline(page, "11", 17)
    select = page.locator(".routing-run-select")
    assert select.evaluate("""el => {
        const style = getComputedStyle(el);
        return style.opacity === "1" && style.position !== "absolute"
            && el.getBoundingClientRect().height >= 44;
    }""")
    page.wait_for_function("!map.isMoving()")
    page.wait_for_timeout(250)
    before = page.locator("#routing-panel").bounding_box()
    first_row = row.bounding_box()
    for delayed in pending:
        route_id = parse_qs(urlsplit(delayed.request.url).query)["routeId"][0]
        delayed.fulfill(json=[dict(schedules[route_id], StopId="41000",
                                   StartTime="00:00:00", EndTime="24:00:00", HeadwaySecs=1200)])
    expect(row).to_contain_text("ждать 17 мин · интервал ≈ 20 мин")
    assert page.locator("#routing-panel").bounding_box() == before
    assert row.bounding_box() == first_row
    page.evaluate("map.jumpTo({center:[30.345,59.85],zoom:14})")
    camera = page.evaluate("[map.getCenter().toArray(), map.getZoom()]")
    select.select_option("1")
    expect(page.locator(".routing-option").first).to_contain_text("43 мин")
    expect(row).to_contain_text("ждать 23 мин")
    check_timeline(page, "12", 23)
    expect(row).to_contain_text("интервал неизвестен")
    select.select_option("0")
    select.select_option("1")
    expect(row).to_contain_text("интервал ≈ 12 мин")
    assert page.evaluate("[map.getCenter().toArray(), map.getZoom()]") == camera
    assert page.evaluate("!map.isMoving() && !routingUI.isGuiding() && gpsStarts === 0")
    expect(page.locator(".routing-run-select")).to_be_focused()
    assert page.locator(".routing-boarding").evaluate("el=>getComputedStyle(el).animationName") == "none"
    for size in [{"width": 320, "height": 600}, {"width": 640, "height": 320}]:
        page.set_viewport_size(size)
        check_timeline(page, "12", 23)
        select.scroll_into_view_if_needed()
        expect(select).to_be_visible()
        assert page.locator("#routing-panel").evaluate("el=>el.scrollWidth===el.clientWidth")
        assert page.locator(".routing-boarding").evaluate("el=>el.scrollWidth===el.clientWidth")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    pending, schedules, errors = [], {}, []
    failed_once = False

    def intercept(route):
        nonlocal failed_once
        url = urlsplit(route.request.url)
        query = parse_qs(url.query)
        if route.request.url.startswith(origin + "/"):
            return route.continue_()
        if url.path == "/transit-api-otp/routes":
            if query["transports"] == ["subway"]:
                return route.fulfill(json={"success": True, "result": []})
            requested = datetime.fromisoformat(query["startTime"][0])
            trips = []
            for number, wait in [(11, 17), (12, 23)]:
                trip = deepcopy(TRANSIT["result"][0])
                departure = requested + timedelta(minutes=wait)
                trip.update(startTime=departure.isoformat(), endTime=(departure + timedelta(minutes=20)).isoformat())
                route_id = str(1306 + number - 11)
                stage = trip["stages"][1]
                stage.update(routeID=route_id, routeNumber=str(number))
                stage["stops"][0]["stopID"] = "41000"
                schedules[route_id] = {"RouteId": route_id, "RouteNumber": str(number),
                                       "TransportType": "bus", "ServiceId": "432", "Direction": False,
                                       "Departure": (departure + timedelta(minutes=2)).strftime("%H:%M:%S")}
                trips.append(trip)
            return route.fulfill(json={"success": True, "result": trips})
        if url.path == "/api/visary/stop/plan":
            return route.fulfill(json=[schedules[query["routeId"][0]]])
        if url.path == "/api/visary/stop/frequency":
            if query["routeId"] == ["1306"]:
                pending.append(route)
                return
            if not failed_once:
                failed_once = True
                return route.fulfill(status=503)
            return route.fulfill(json=[dict(schedules["1307"], StopId="41000",
                                            StartTime="00:00:00", EndTime="24:00:00", HeadwaySecs=720)])
        return route.abort()

    try:
        with sync_playwright() as driver:
            browser = driver.chromium.launch(executable_path=args.chromium,
                                              args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 740}, has_touch=True, reduced_motion="reduce")
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.goto(origin)
            wait_for_map(page)
            run(page, pending, schedules)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Routing polish OK: visible run selector, stable async headway, manual camera, narrow and landscape layout, reduced motion")


if __name__ == "__main__":
    main()
