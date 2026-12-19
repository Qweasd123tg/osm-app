"""Check live optional APK changes using the same stamped paths as Android."""

import argparse
from collections import Counter
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import urlparse

from playwright.sync_api import expect, sync_playwright

from extension_fixture import ExtensionHandler, install_packages
from test_browser import open_extension, open_panel, wait_for_map


RESOURCES = {
    "wind": ("wind.css", "wind-field.js", "wind-forecast.js", "wind-render.js", "wind-overlay.js", "wind.js"),
    "skate": ("skate.css", "skate.js"),
}
SURFACES = {"wind": "#wind-ui", "skate": ".skate-panel"}
BROKEN_RESOURCE = "/extensions/wind/3-9012/wind-overlay.js"


def resource_paths(package, stamp):
    return [f"/extensions/{package}/{stamp}/{name}" for name in RESOURCES[package]]


def refresh(page, requests, packages, expected_requests=()):
    before = len(requests)
    page.evaluate(
        """packages => {
            window.packages = packages;
            return window.SloiApp.refreshExtensions();
        }""",
        packages,
    )
    assert Counter(requests[before:]) == Counter(expected_requests), requests[before:]


def check_packages(page, **installed):
    for package, surface in SURFACES.items():
        present = int(package in installed)
        assert page.evaluate("id => moduleHost.entries.has(id)", package) == bool(present), package
        for selector in (
            f'#module-list [data-module="{package}"]',
            f'#module-settings-list [data-extension-open="{package}"]',
            f'#panel-extension-detail [data-extension-detail="{package}"]',
            surface,
        ):
            expect(page.locator(selector)).to_have_count(present)
        nodes = page.locator(
            f'head script[src^="/extensions/{package}/"], head link[href^="/extensions/{package}/"]'
        )
        paths = nodes.evaluate_all("nodes => nodes.map(node => node.getAttribute('src') || node.getAttribute('href'))")
        assert paths == (resource_paths(package, installed[package]) if present else []), paths


def open_distances(page):
    open_panel(page, "settings")
    page.locator("#nav-distances").click()
    panel = page.locator("#panel-distances")
    expect(panel).to_be_visible()
    return panel


def check_distances(panel, **visible):
    for package in RESOURCES:
        control = panel.locator(f'[data-layer-distance="{package}"]')
        if package in visible:
            expect(control).to_have_value(str(visible[package]))
        else:
            expect(control).to_have_count(0)


def window_listeners(session, window):
    listeners = session.send("DOMDebugger.getEventListeners", {"objectId": window})["listeners"]
    return {
        kind: sum(listener["type"] == kind for listener in listeners)
        for kind in ("online", "offline", "storage")
    }


def set_wind_settings(page):
    detail = open_extension(page, "wind")
    detail.get_by_role("button", name="Вручную").click()
    detail.get_by_role("combobox", name="Откуда дует").select_option("90")
    detail.get_by_role("slider", name="Скорость ветра").fill("8.5")
    detail.get_by_role("checkbox", name="Показывать на карте").check(force=True)
    page.wait_for_function("moduleHost.get('wind').status === 'ready'")


def check_wind_settings(page, enabled):
    detail = open_extension(page, "wind")
    expect(detail.get_by_role("button", name="Вручную")).to_have_attribute("aria-pressed", "true")
    expect(detail.get_by_role("combobox", name="Откуда дует")).to_have_value("90")
    expect(detail.get_by_role("slider", name="Скорость ветра")).to_have_value("8.5")
    assert detail.get_by_role("checkbox", name="Показывать на карте").is_checked() == enabled


def uninstall_during_edit(page, requests):
    open_panel(page)
    page.locator("#close-sheet").click()
    page.locator("#skate-add").tap()
    points = page.locator('[data-skate-stage="points"]')
    expect(points).to_be_visible()
    page.evaluate("""() => {
        const original = map.querySourceFeatures.bind(map);
        const path = [[61,173],[124,214]].map(p=>map.unproject(p).toArray());
        map.querySourceFeatures = (id,opts)=>opts?.sourceLayer==='transportation'
            ? [{id:81,properties:{class:'path',subclass:'footway'},geometry:{type:'LineString',coordinates:path}}]
            : original(id,opts);
    }""")
    page.touchscreen.tap(75, 182)

    refresh(page, requests, {"wind": "4-9876"})
    check_packages(page, wind="4-9876", skate="1-1234")
    expect(points).to_be_visible()
    page.touchscreen.tap(110, 205)
    assert page.evaluate("""map.getSource('sloi-skate-editor')._data.features
        .filter(feature => feature.geometry.type === 'Point').length""") == 2
    points.locator('[data-skate-action="details"]').click()
    details = page.locator('[data-skate-stage="details"]')
    details.get_by_role("radio", name="Ровное", exact=True).check()
    details.get_by_role("textbox", name="Заметка").fill("Сохранено после удаления пакета")
    details.locator('[data-skate-action="save"]').click()
    view = page.locator('[data-skate-stage="view"]')
    expect(view).to_be_visible()
    view.locator('[data-skate-action="close"]').click()
    page.wait_for_function("!moduleHost.entries.has('skate')")
    check_packages(page, wind="4-9876")
    expect(page.locator("#skate-add")).to_be_hidden()
    assert page.evaluate("!map.getSource('sloi-skate-editor') && !map.getSource('module-skate:sidewalk-source')")

    refresh(page, requests, {"wind": "4-9876", "skate": "2-4567"}, resource_paths("skate", "2-4567"))
    check_packages(page, wind="4-9876", skate="2-4567")
    detail = open_extension(page, "skate")
    expect(detail.locator(".skate-list-row")).to_have_count(1)
    saved, = page.evaluate("JSON.parse(localStorage.getItem('sloi-skate-segments')).segments")
    assert saved["note"] == "Сохранено после удаления пакета" and len(saved["points"]) == 2, saved


def scenario(page, origin, requests):
    page.goto(origin)
    wait_for_map(page)
    page.wait_for_function("extensionLoader && moduleHost.get('spb-stops').status === 'ready'")
    assert not requests, requests
    check_packages(page)
    expect(page.locator("#skate-add")).to_be_hidden()
    open_panel(page, "settings")
    page.locator('#theme-options [data-theme="dark"]').click()
    # At this zoom Wind renders its manual reading without starting a field worker.
    page.evaluate("map.jumpTo({center:[30.31,59.94],zoom:14,pitch:0,bearing:34})")
    read_camera = """() => [map.getCenter().lng, map.getCenter().lat, map.getZoom(), map.getBearing(), map.getPitch()]"""
    initial_camera = page.evaluate(read_camera)
    session = page.context.new_cdp_session(page)
    window = session.send("Runtime.evaluate", {"expression": "window"})["result"]["objectId"]
    initial_listeners = window_listeners(session, window)

    distances = open_distances(page)
    check_distances(distances)
    distances.locator('[data-layer-distance="bookmarks"]').select_option("300")
    refresh(page, requests, {"wind": False, "skate": "version-two", "unknown": "1-1234"})
    check_packages(page)
    check_distances(distances)

    both = {"wind": "1-1234", "skate": "1-1234"}
    refresh(page, requests, both, resource_paths("wind", "1-1234") + resource_paths("skate", "1-1234"))
    check_packages(page, **both)
    check_distances(distances, wind=0, skate=0)
    distances.locator('[data-layer-distance="wind"]').select_option("1000")
    distances.locator('[data-layer-distance="skate"]').select_option("500")
    set_wind_settings(page)
    open_extension(page, "skate").get_by_role("checkbox", name="Показывать на карте").check(force=True)
    page.wait_for_function("moduleHost.get('skate').status === 'ready'")
    installed_listeners = window_listeners(session, window)
    assert installed_listeners == {kind: count + 1 for kind, count in initial_listeners.items()}, installed_listeners
    refresh(page, requests, both)
    check_packages(page, **both)

    updated = {**both, "wind": "2-5678"}
    refresh(page, requests, updated, resource_paths("wind", "2-5678"))
    check_packages(page, **updated)
    check_wind_settings(page, enabled=True)
    check_distances(open_distances(page), wind=1000, skate=500)
    assert window_listeners(session, window) == installed_listeners

    broken_paths = resource_paths("wind", "3-9012")
    refresh(page, requests, {**both, "wind": "3-9012"}, broken_paths[:broken_paths.index(BROKEN_RESOURCE) + 1])
    check_packages(page, skate="1-1234")
    check_distances(distances, skate=500)
    assert page.evaluate("""!window.SloiWind && !window.SloiWindField && !window.SloiWindForecast &&
        !window.SloiWindRender && !window.SloiWindOverlay && moduleHost.get('skate').status === 'ready'""")
    open_panel(page, "module-settings")
    warning = page.locator("#extension-package-warning")
    expect(warning).to_be_visible()
    expect(warning).to_contain_text("Ветер")

    recovered = {**both, "wind": "4-9876"}
    # A broken release may register with the host but fail in UI setup.
    page.evaluate("""() => {
        const original = moduleHost.register.bind(moduleHost);
        moduleHost.register = (manifest, factory) => {
            original(manifest, factory);
            if (manifest.id === "wind") {
                moduleHost.register = original;
                throw new Error("incompatible package");
            }
        };
    }""")
    refresh(page, requests, {**both, "wind": "3-9013"}, resource_paths("wind", "3-9013"))
    check_packages(page, skate="1-1234")
    refresh(page, requests, recovered, resource_paths("wind", "4-9876"))
    expect(warning).to_be_hidden()
    check_wind_settings(page, enabled=True)
    assert window_listeners(session, window) == installed_listeners
    assert page.evaluate(read_camera) == initial_camera

    uninstall_during_edit(page, requests)
    check_distances(open_distances(page), wind=1000, skate=500)
    check_wind_settings(page, enabled=True)
    refresh(page, requests, {"wind": "bad-stamp"})
    check_packages(page)
    expect(page.locator("#panel-module-settings")).to_be_visible()
    check_distances(open_distances(page))
    expect(distances.locator('[data-layer-distance="bookmarks"]')).to_have_value("300")
    expect(page.locator("html")).to_have_attribute("data-theme", "dark")
    assert page.evaluate(read_camera) == initial_camera
    assert window_listeners(session, window) == initial_listeners

    refresh(page, requests, {"wind": "5-12345"}, resource_paths("wind", "5-12345"))
    check_packages(page, wind="5-12345")
    check_wind_settings(page, enabled=False)
    check_distances(open_distances(page), wind=1000)

    # Removal with a stopped process should agree with hot removal.
    page.evaluate("moduleHost.enable('wind')")
    page.reload()
    wait_for_map(page)
    page.wait_for_function("extensionLoader && moduleHost.get('spb-stops').status === 'ready'")
    refresh(page, requests, {"wind": "6-12345"}, resource_paths("wind", "6-12345"))
    check_wind_settings(page, enabled=False)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(ExtensionHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    requests, weather_requests, errors = [], [], []

    def handle(route):
        url = route.request.url
        address = urlparse(url)
        path = address.path
        if url.startswith(origin + "/"):
            if path.startswith("/extensions/"):
                requests.append(path)
            if path == BROKEN_RESOURCE:
                route.fulfill(status=404, body="Missing extension resource")
            else:
                route.continue_()
        else:
            if address.hostname == "api.open-meteo.com":
                weather_requests.append(url)
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 390, "height": 780}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.route("**/*", handle)
            page.set_default_timeout(8000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            install_packages(page)
            scenario(page, origin, requests)
            assert not errors, errors
            assert not weather_requests, weather_requests
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Extension packages OK: installation, replacement, failure recovery, deferred removal and reinstall")


if __name__ == "__main__":
    main()
