"""Touch preview, guidance and cancellation on a compact route carousel."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import camera, gesture
from test_navigation_browser import GEO, set_ends
from test_routing_browser import ROAD, assert_route_in_view


def check_line(page, index):
    page.wait_for_function("""() => !map.isMoving() && map.isSourceLoaded('route-plan-source')
        && map.queryRenderedFeatures({layers:['route-plan-line']}).length > 0""")
    lines = page.evaluate("""map.getSource('route-plan-source')._data.features
        .filter(f => f.geometry.type === 'LineString').map(f => f.geometry)""")
    assert lines == [ROAD["routes"][index]["geometry"]], lines
    assert_route_in_view(page)


def check_preview(page, index):
    card = page.locator(".routing-option").nth(index)
    expect(card).to_be_in_viewport(ratio=.99)
    expect(card).to_have_attribute("aria-pressed", "true")
    assert card.evaluate("""el => {
        const box = el.getBoundingClientRect(), rail = el.parentElement.getBoundingClientRect();
        const sheet = el.closest('.routing-panel').getBoundingClientRect();
        return Math.abs(box.left - rail.left) <= 1 && Math.abs(box.right - rail.right) <= 1
            && Math.abs((box.left - sheet.left) - (sheet.right - box.right)) <= 1;
    }"""), "The first and last cards must align with both edges of the rail"
    expect(page.locator('.routing-option[aria-pressed="true"]')).to_have_count(1)
    duration, distance = [("11 мин", "1,5 км"), ("13 мин", "1,8 км")][index]
    for selector, label in [("strong", duration), (".routing-option-meta", distance)]:
        field = card.locator(selector)
        expect(field).to_have_text(label)
        expect(field).to_be_in_viewport(ratio=.99)
    expect(page.locator(".route-guide")).to_be_hidden()
    assert not page.evaluate("routingUI.isGuiding()")
    check_line(page, index)


def landscape(page):
    page.set_viewport_size({"width": 740, "height": 360})
    page.wait_for_function("""() => {
        const panel=document.querySelector('.routing-panel').getBoundingClientRect();
        return !map.isMoving() && map.getCanvas().clientWidth === 740 && panel.right < 410 &&
            map.getSource('route-plan-source')._data.features.every(feature => {
                const g=feature.geometry;
                return (g.type==='LineString'?g.coordinates:[g.coordinates]).every(c => {
                    const p=map.project(c);
                    return p.x > panel.right+4 && p.x < 738 && p.y > 2 && p.y < 358;
                });
            });
    }""")
    expect(page.locator('.routing-option').last).to_have_attribute("aria-pressed", "true")
    expect(page.locator('.routing-option').last).to_be_in_viewport(ratio=.99)
    assert not page.evaluate("gpsStarts || trace.length")
    page.set_viewport_size({"width": 360, "height": 740})
    page.wait_for_function("map.getCanvas().clientWidth===360")
    page.evaluate("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))")
    check_preview(page, 1)


def verify_carousel(page):
    # Leave the origin unset during the touch-edit checks. A complete pair
    # would start a real calculation before the second tap on slow devices.
    page.locator("#route-open").tap()
    page.locator("#routing-from").tap()
    page.keyboard.press("Backspace")
    page.evaluate("routingUI.openForPlace({name:'Работа', longitude:30.33, latitude:59.86}, 'to')")
    destination = page.locator("#routing-to")
    destination.tap()
    expect(destination).to_have_value("")
    expect(destination).to_have_attribute("placeholder", "Работа")
    expect(page.locator('.routing-draft-marker[data-endpoint="to"]')).to_have_count(1)
    destination.blur()
    expect(destination).to_have_value("Работа")
    expect(destination).to_have_attribute("placeholder", "Куда")
    destination.tap()
    page.keyboard.insert_text("Невский")
    expect(destination).to_have_value("Невский")
    expect(page.locator('.routing-draft-marker[data-endpoint="to"]')).to_have_count(0)
    destination.blur()
    set_ends(page)
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(2)
    check_preview(page, 0)
    assert page.evaluate("[gpsStarts, trace]") == [0, []]

    rail = page.locator(".routing-options")
    # Android hands pointer ownership to native scrolling before the first
    # scroll event reaches a busy WebView. Keep the original finger down
    # beyond the idle debounce, as when pausing before finishing a swipe.
    rail.evaluate("""async el => {
        el.dispatchEvent(new PointerEvent('pointerdown', {pointerType:'touch'}));
        el.dispatchEvent(new TouchEvent('touchstart'));
        el.dispatchEvent(new PointerEvent('pointercancel', {pointerType:'touch'}));
        await new Promise(resolve => setTimeout(resolve, 230));
        el.scrollLeft = el.scrollWidth;
        await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
        el.dispatchEvent(new TouchEvent('touchend'));
    }""")
    check_preview(page, 1)
    assert page.evaluate("[gpsStarts, trace]") == [0, []]
    cards.last.press("ArrowLeft")
    check_preview(page, 0)
    box = rail.bounding_box()
    y = box["y"] + box["height"] / 2
    cdp = page.context.new_cdp_session(page)
    gesture(page, cdp, [(box["x"] + .9 * box["width"], y)], [(box["x"] + 10, y)])
    check_preview(page, 1)
    assert page.evaluate("[gpsStarts, trace]") == [0, []]
    start = cards.last.locator(".routing-start")
    expect(start).to_have_text("В путь")
    expect(start).to_be_in_viewport(ratio=.99)
    assert start.evaluate("el => parseFloat(getComputedStyle(el).fontSize) > 0"), "Start text hidden"
    landscape(page)
    cards.last.press("ArrowLeft")
    check_preview(page, 0)
    cards.first.press("End")
    check_preview(page, 1)
    assert page.evaluate("[gpsStarts, trace]") == [0, []]

    cards.last.tap()
    expect(page.locator(".route-guide")).to_be_visible()
    assert page.evaluate("trace") == ["watch:0"]
    check_line(page, 1)
    page.locator(".guide-back").tap()
    check_preview(page, 1)
    assert page.evaluate("trace") == ["watch:0", "clear:0"]

    # Close in the same task as a pending scroll, before scrollend or a debounce can fire.
    rail.evaluate("""el => {
        el.scrollLeft = 0;
        document.querySelector('.routing-close').click();
        map.jumpTo({center:[30.4,59.955],zoom:16});
    }""")
    expect(page.locator("#routing-panel")).to_be_hidden()
    manual = camera(page)
    page.wait_for_timeout(600)
    assert camera(page) == manual, "A stale preview took over the camera after close"
    assert page.evaluate("""() => {
        const scale=document.querySelector('.map-scale').getBoundingClientRect();
        const chip=document.querySelector('.routing-chip').getBoundingClientRect();
        const dock=document.querySelector('.topbar').getBoundingClientRect();
        return scale.height>0 && scale.bottom<=chip.top && chip.bottom<=dock.top;
    }"""), "The minimized trip must fit between scale and search"
    expect(cards.last).to_have_attribute("aria-pressed", "true")
    assert page.evaluate("[gpsStarts, trace]") == [0, ["watch:0", "clear:0"]]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    requests, errors = [], []

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "routing.openstreetmap.de/" in url:
            requests.append(url)
            route.fulfill(json=ROAD)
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
            verify_carousel(page)
            assert len(requests) == 1, requests
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route carousel OK: touch preview, selected line, explicit guidance, back and close")


if __name__ == "__main__":
    main()
