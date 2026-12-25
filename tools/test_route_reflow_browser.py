"""A late metro alternative during touch scrolling and a selected stop across rotation."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import camera, gesture, move_touches, same_center, send_touch
from test_navigation_browser import GEO, set_ends, trip


def swipe_during_update(page, cdp, delayed):
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    with page.expect_request(lambda r: "/transit-api-otp/routes" in r.url
                             and parse_qs(urlparse(r.url).query)["transports"] == ["subway"]):
        set_ends(page)
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(2)
    expect(cards.first).to_have_attribute("aria-pressed", "true")
    box = page.locator(".routing-options").bounding_box()
    y = box["y"] + box["height"] / 2
    start = [(box["x"] + .9 * box["width"], y)]
    end = [(box["x"] + 10, y)]
    send_touch(cdp, "touchStart", start)
    try:
        move_touches(page, cdp, start, end)
        # The finger has dragged ~85% of a full-width page. It should only
        # snap to the full width (asserted below) after the finger lifts.
        expect(cards.nth(1)).to_be_in_viewport(ratio=.75)
        # Deliver the supplement before lifting the finger. Allow the UI to
        # defer rebuilding the rail until the native scroll has finished.
        assert len(delayed) == 1
        delayed[0].fulfill(json={"success": True, "result": [trip(2, 4, 900, 380, "subway")]})
        page.wait_for_timeout(200)
    finally:
        send_touch(cdp, "touchEnd", [])

    expect(cards).to_have_count(3)
    trolley = cards.nth(1)
    assert trolley.evaluate("el=>getComputedStyle(el).scrollSnapStop==='always'"), "A fling must not skip a route"
    expect(trolley).to_have_attribute("aria-pressed", "true")
    expect(page.locator('.routing-option[aria-pressed="true"]')).to_have_count(1)
    expect(trolley).to_be_in_viewport(ratio=.99)
    expect(trolley).to_contain_text("64 м пешком")
    expect(trolley.locator(".routing-leg-badge").last).to_have_text("5")
    page.wait_for_function("""() => !map.isMoving() && map.isSourceLoaded('route-plan-source')
        && map.queryRenderedFeatures({layers:['route-plan-line']}).some(f=>f.properties.transportType==='trolley')""")
    assert page.evaluate("[gpsStarts, trace, routingUI.isGuiding()]") == [0, [], False]


def rotate_with_stop(page, cdp):
    page.locator(".routing-option").nth(1).tap()
    page.locator(".guide-cue").tap()
    page.locator(".routing-stop-list > summary").tap()
    stop = page.locator(".routing-stop").nth(1)
    stop.tap()
    expect(stop).to_have_attribute("aria-pressed", "true")
    pin = page.locator(".routing-stop-pin")
    expect(pin).to_be_in_viewport(ratio=.99)
    page.set_viewport_size({"width": 640, "height": 320})
    page.wait_for_function("map.getCanvas().clientWidth === 640 && !map.isMoving()")
    expect(pin).to_be_in_viewport(ratio=.99)
    expect(stop).to_have_attribute("aria-pressed", "true")
    panel = page.locator("#routing-panel").bounding_box()
    assert pin.bounding_box()["x"] > panel["x"] + panel["width"], "Selected stop under the route panel"

    before = camera(page)
    gesture(page, cdp, [(425, 115)], [(505, 137)])
    moved = camera(page)
    assert before["center"] != moved["center"]
    page.set_viewport_size({"width": 360, "height": 740})
    page.wait_for_function("map.getCanvas().clientWidth === 360")
    page.wait_for_timeout(600)
    same_center(moved, camera(page))


def finish_with_other_controls(page, delayed):
    # A second input method can finish browsing before scrollend fires.
    # A delayed trip must remain available for both reordering and keyboard focus.
    cards = page.locator(".routing-option")
    for method in ("keyboard", "sort"):
        with page.expect_request(lambda r: "/transit-api-otp/routes" in r.url
                                 and parse_qs(urlparse(r.url).query)["transports"] == ["subway"]):
            page.locator(".routing-submit").tap()
        expect(cards).to_have_count(2)
        cards.first.focus()
        page.locator(".routing-options").dispatch_event("pointerdown")
        delayed[-1].fulfill(json={"success": True, "result": [trip(2, 4, 900, 380, "subway")]})
        page.wait_for_timeout(200)
        expect(cards).to_have_count(2)
        if method == "keyboard":
            page.keyboard.press("End")
            expect(cards.nth(1)).to_be_focused()
            expect(cards.nth(1)).to_have_attribute("aria-pressed", "true")
        else:
            page.locator("#routing-sort").select_option("duration")
            expect(cards.first).to_contain_text("15 мин")
        expect(cards).to_have_count(3)
        assert page.evaluate("[gpsStarts, trace, routingUI.isGuiding()]") == [0, [], False]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    delayed, errors = [], []

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "/transit-api-otp/routes" in url:
            if parse_qs(urlparse(url).query)["transports"] == ["subway"]:
                delayed.append(route)
            else:
                route.fulfill(json={"success": True, "result": [
                    trip(24, 1, 1300), trip(5, 0, 1400, 64, "trolley")]})
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 740}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(7500)
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            cdp = page.context.new_cdp_session(page)
            swipe_during_update(page, cdp, delayed)
            finish_with_other_controls(page, delayed)
            page.locator("#routing-sort").select_option("recommended")
            rotate_with_stop(page, cdp)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route reflow OK: late alternative on swipe, keyboard and sort, focused stop and manual camera on rotation")


if __name__ == "__main__":
    main()
