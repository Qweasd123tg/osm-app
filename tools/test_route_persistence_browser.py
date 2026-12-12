"""Route mode and search history across WebView storage loss, with a synchronous Android bridge."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO
from test_routing_browser import ROAD


# sessionStorage stands in for the native store across reloads. Clear or
# replace localStorage independently to simulate a lost or stale WebView flush.
BRIDGE = """(() => {
    const mode = 'sloi-route-mode', history = 'sloi-search-history';
    window.nativeWrites = [];
    window.AndroidHost = {
        readExtensionState(key) { return sessionStorage.getItem(key); },
        writeExtensionState(key, value) {
            if (typeof value !== 'string') return false;
            if (key === mode || key === history) nativeWrites.push(key);
            sessionStorage.setItem(key, value);
            return true;
        },
        searchPlaces(text) {
            const {requestId} = JSON.parse(text);
            queueMicrotask(() => SloiApp.onPlacesReady(requestId, [
                {display_name:'Северный двор', longitude:30.33, latitude:59.86}
            ]));
        },
        listCityPacks() {}
    };
    window.diskState = () => [sessionStorage.getItem(mode), JSON.parse(sessionStorage.getItem(history))];
    window.oldCache = () => {
        localStorage.setItem(mode, 'transit');
        localStorage.setItem(history, JSON.stringify([{kind:'query', title:'Сад', query:'Сад'}]));
    };
    if (!sessionStorage.getItem('sloi-saved-journeys')) {
        oldCache();
        sessionStorage.setItem('sloi-saved-journeys', JSON.stringify({version:1, journeys:[{
            id:'morning', name:'Утром пешком', pinned:true, mode:'walk',
            from:{name:'Сквер', longitude:30.32, latitude:59.85},
            to:{name:'Офис', longitude:30.33, latitude:59.86}
        }]}));
    }
})()"""


def reload_with(page, cache):
    page.evaluate(cache)
    page.reload()
    wait_for_map(page)
    assert page.evaluate("nativeWrites") == [], "Existing Android records must not be migrated again"


def verify_persistence(page):
    old = {"kind": "query", "title": "Сад", "query": "Сад"}
    chosen = {"kind": "place", "title": "Северный двор", "query": "Северный",
              "longitude": 30.33, "latitude": 59.86}
    assert sorted(page.evaluate("nativeWrites")) == ["sloi-route-mode", "sloi-search-history"]
    assert page.evaluate("diskState()") == ["transit", [old]], page.evaluate("diskState()")
    page.locator("#route-open").tap()
    expect(page.locator('[data-mode="transit"]')).to_have_attribute("aria-pressed", "true")
    page.locator('[data-mode="bicycle"]').tap()
    page.locator("#routing-to").fill("Северный")
    page.get_by_role("option", name="Северный двор", exact=True).tap()
    page.locator(".routing-option").first.wait_for()
    assert page.evaluate("gpsStarts") == 1
    # The search choice belongs in history, the device's coordinates do not.
    assert page.evaluate("diskState()") == ["bicycle", [chosen, old]], page.evaluate("diskState()")

    reload_with(page, "oldCache()")
    page.locator("#route-open").tap()
    expect(page.locator('[data-mode="bicycle"]')).to_have_attribute("aria-pressed", "true")
    expect(page.get_by_role("option", name="Северный двор", exact=True)).to_be_visible()
    page.locator(".routing-close").tap()
    page.locator('#quick-bookmarks [data-bookmark="morning"]').tap()
    page.locator(".routing-option").first.wait_for()
    expect(page.locator('[data-mode="walk"]')).to_have_attribute("aria-pressed", "true")
    assert page.evaluate("[nativeWrites, gpsStarts]") == [[], 0]

    reload_with(page, "localStorage.clear()")
    page.locator("#route-open").tap()
    expect(page.locator('[data-mode="bicycle"]')).to_have_attribute("aria-pressed", "true")
    page.locator(".routing-close").tap()
    page.locator("#search-button").tap()
    page.locator("#search-history-tab").tap()
    rows = page.locator("#search-history-list .place-row")
    expect(rows).to_have_text(["Северный двор", "Сад"])
    page.locator("#clear-search-history").tap()
    assert page.evaluate("diskState()") == ["bicycle", []], page.evaluate("diskState()")

    reload_with(page, "oldCache()")
    page.locator("#search-button").tap()
    page.locator("#search-history-tab").tap()
    expect(rows).to_have_count(0)
    expect(page.locator(".search-history-empty")).to_be_visible()
    assert page.evaluate("diskState()") == ["bicycle", []], page.evaluate("diskState()")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "routing.openstreetmap.de/" in url:
            route.fulfill(json=ROAD)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 390, "height": 844}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(7500)
            page.add_init_script(BRIDGE)
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            verify_persistence(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route persistence OK: migration, stale and missing WebView state, bookmark mode, GPS and clear")


if __name__ == "__main__":
    main()
