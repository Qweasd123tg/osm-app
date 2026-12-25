"""A scheduled boarding must use the remaining approach and wall clock."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO, set_ends
from test_routing_browser import TRANSIT, wait_for_route_alternatives


CLOCK = """(() => {
  window.guideClocks = new Map();
  const start = window.setInterval, stop = window.clearInterval;
  window.setInterval = (callback, delay, ...args) => {
    const id = start(callback, delay, ...args);
    if (callback.name === 'renderTiming') guideClocks.set(id, callback);
    return id;
  };
  window.clearInterval = id => { guideClocks.delete(id); stop(id); };
})()"""


def verify(page, starts):
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    card = page.locator(".routing-option").first
    expect(card).to_be_visible()
    wait_for_route_alternatives(page)
    start = int(starts[0].timestamp() * 1000)
    page.evaluate("start => { window.guideNow = start; Date.now = () => guideNow; }", start)
    card.tap()
    countdown = page.locator(".guide-boarding")
    page.evaluate("position(30.32,59.85)")
    expect(countdown).to_contain_text("До остановки ≈ 2 мин")
    expect(countdown).to_contain_text("ждать после подхода ≈ 17 мин")
    expect(page.locator(".guide-detail")).to_contain_text("Автобус 45")
    assert page.evaluate("guideClocks.size") == 1

    # At the planned walking speed, the waiting time after the approach
    # stays constant even as we get closer to the platform.
    page.evaluate("guideNow += 60000; position(30.3205,59.8505)")
    expect(countdown).to_contain_text("ждать после подхода ≈ 17 мин")
    page.evaluate("guideNow += 60000; position(30.321,59.851)")
    expect(countdown).to_contain_text("Ждать ≈ 17 мин")
    page.evaluate("new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)))")
    page.wait_for_function("!map.isMoving()")
    center = page.evaluate("[map.getCenter().toArray(),map.getZoom()]")
    watches = page.evaluate("watches.length")

    # Fire the installed timer at a later instant with no new GPS fixes.
    page.evaluate("guideNow += 120000; [...guideClocks.values()][0]()")
    expect(countdown).to_contain_text("Ждать ≈ 15 мин")
    assert page.evaluate("watches.length") == watches
    assert page.evaluate("[map.getCenter().toArray(),map.getZoom()]") == center
    page.locator(".guide-cue").tap()
    wait_row = page.locator(".guide-stops .routing-step-wait").first
    expect(wait_row).to_contain_text("ждать 15 мин")
    assert page.locator(".guide-stops .routing-boarding-interval").count() >= 1
    page.evaluate("guideNow += 960000; [...guideClocks.values()][0]()")
    expect(countdown).to_contain_text("Проверьте отправление")
    expect(countdown).to_have_attribute("data-status", "attention")
    expect(page.locator(".guide-left")).to_have_text("Время уточняется")
    expect(wait_row).to_contain_text("проверьте отправление")

    # No ticking or location watch is kept while the WebView is hidden.
    page.evaluate("Object.defineProperty(document,'hidden',{configurable:true,value:true}); document.dispatchEvent(new Event('visibilitychange'))")
    assert page.evaluate("guideClocks.size") == 0
    page.evaluate("delete document.hidden; document.dispatchEvent(new Event('visibilitychange'))")
    assert page.evaluate("guideClocks.size") == 1
    page.locator(".guide-back").tap()
    assert page.evaluate("guideClocks.size") == 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    starts, errors = [], []

    def reply(route):
        url = route.request.url
        if url.startswith(base):
            return route.continue_()
        if "/transit-api-otp/routes" not in url:
            return route.abort()
        query = parse_qs(urlparse(url).query)
        if "bus" not in query["transports"][0].split(","):
            return route.fulfill(json={"success": True, "result": []})
        start = datetime.fromisoformat(query["startTime"][0])
        starts.append(start)
        departure = start + timedelta(minutes=17)
        trip = deepcopy(TRANSIT["result"][0])
        trip["stages"][0]["path"] = [{"longitude": 30.32, "latitude": 59.85},
                                      {"longitude": 30.321, "latitude": 59.851}]
        trip["stages"][1].update(type="bus", routeNumber="45", routeID="45")
        trip["stages"][1]["stops"][0]["stopID"] = "41000"
        trip.update(startTime=departure.isoformat(), endTime=(departure + timedelta(seconds=1200)).isoformat())
        route.fulfill(json={"success": True, "result": [trip]})

    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 780}, is_mobile=True, has_touch=True,
                                    reduced_motion="reduce")
            page.set_default_timeout(7500)
            page.set_default_navigation_timeout(30000)
            page.add_init_script(GEO)
            page.add_init_script(CLOCK)
            page.route("**/*", reply)
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.goto(base)
            wait_for_map(page)
            verify(page, starts)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Navigation timing OK: approaching, waiting, missed schedule, unchanged camera, clock lifecycle")


if __name__ == "__main__":
    main()
