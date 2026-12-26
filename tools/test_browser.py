"""Browser regression smoke. Requires Python playwright and a Chromium installation.

Run: python3 tools/test_browser.py --chromium /usr/bin/google-chrome
Uses local APK assets and a test-only scene fixture; external map tile requests are blocked.
"""

import argparse
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright


class QuietHandler(SimpleHTTPRequestHandler):
    def log_message(self, *_args):
        pass


def wait_for_map(page):
    page.wait_for_function("mapReady || document.getElementById('fatal').classList.contains('is-visible')")
    assert page.evaluate("mapReady"), page.locator("#fatal-message").inner_text()


def assert_public_stop_names(page):
    """The base map owns a single text-only stop layer outside the module host."""
    page.wait_for_function("moduleHost && map.getSource('stop-names') && map.getLayer('stop-names')")
    assert page.evaluate("""() => {
        const layers = map.getStyle().layers;
        const names = layers.filter(layer => layer.source === 'stop-names');
        return !moduleHost.entries.has('spb-stops')
            && !map.getSource('module-spb-stops:stops-source')
            && !layers.some(layer => layer.id.startsWith('module-spb-stops:'))
            && names.length === 1 && names[0].id === 'stop-names'
            && names[0].type === 'symbol' && names[0].minzoom === 15.5
            && !!names[0].layout?.['text-field'] && !names[0].layout?.['icon-image'];
    }""")


def open_panel(page, panel="layers"):
    """Use the working sheet or the separate Settings page through real controls."""
    # The outgoing page may still be fading after Back. Only its active
    # instance accepts input during that transition.
    settings = page.locator("#settings-page:not([hidden])")
    layers = page.locator("#layers-sheet")
    search = page.locator("#search-sheet")
    if panel in ["settings", "offline", "module-settings"]:
        target = settings.locator(f"#panel-{panel}")
        if target.is_visible():
            return
        for _ in range(6):
            if settings.is_hidden() or page.locator("#panel-settings").is_visible():
                break
            page.locator("#settings-back").click()
        if settings.is_hidden():
            if search.get_attribute("aria-hidden") == "false":
                page.locator("#close-search").click()
            if layers.get_attribute("aria-hidden") == "true":
                page.locator("#layers-button").click()
            page.locator("#nav-settings").click()
        if panel == "offline":
            page.locator("#nav-offline").click()
        elif panel == "module-settings":
            page.locator("#nav-module-settings").click()
    else:
        for _ in range(6):
            if settings.is_hidden():
                break
            page.locator("#settings-back").click()
        if panel == "search":
            if layers.get_attribute("aria-hidden") == "false":
                page.locator("#close-sheet").click()
            if search.get_attribute("aria-hidden") == "true":
                page.locator("#search-button").click()
        elif layers.get_attribute("aria-hidden") == "true":
            if search.get_attribute("aria-hidden") == "false":
                page.locator("#close-search").click()
            page.locator("#layers-button").click()
    page.locator(f"#panel-{panel}").wait_for(state="visible")


def open_extension(page, extension, from_layers=False):
    """Open an individual module or layer through its working navigation."""
    panel = "layers" if from_layers else "module-settings"
    open_panel(page, panel)
    page.locator(f'#panel-{panel} [data-extension-open="{extension}"]').click()
    detail = page.locator(f'#panel-extension-detail [data-extension-detail="{extension}"]')
    detail.wait_for(state="visible")
    return detail


def reveal_control(page, selector):
    """Expand the real disclosure controls enclosing a field or action."""
    for details in page.locator(selector).locator("xpath=ancestor::details").all():
        if not details.evaluate("node => node.open"):
            details.locator(":scope > summary").click()


def open_advanced(page):
    open_panel(page)
    reveal_control(page, "#preset-name")


def load_scene_fixture(page):
    """Inject test geometry from outside the APK through the normal bundle renderer."""
    page.wait_for_function("libraryLoaded")
    page.add_script_tag(path=Path(__file__).resolve().parent / "fixtures/map-data.js")
    page.evaluate("""() => {
        const {region, buildings, shadeFrames} = window.SLOI_MAP_DATA;
        delete window.SLOI_MAP_DATA;
        state.mode = "3d";
        applyBundle({
            schemaVersion: 1, source: "city-pack:fixture", region: {...region, id: ""}, buildings,
            layers: {shadows: {
                frames: shadeFrames,
                initialFrameIndex: shadeFrames.findIndex(frame => frame.label === "15:00"),
            }},
        }, region.name);
    }""")
    page.wait_for_function("!map.isMoving()")
    assert page.evaluate("activeSceneId === null && data.buildings.features.length > 0 && frames.length > 0")
    assert page.evaluate("map.getLayoutProperty('buildings-3d', 'visibility') !== 'none'")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--screenshot", help="Optional screenshot of the mobile layer controls")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(
                executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"],
            )
            context = browser.new_context(viewport={"width": 390, "height": 844}, device_scale_factor=1)
            context.route("**/*", lambda route: route.continue_()
                          if route.request.url.startswith(origin) else route.abort())
            page = context.new_page()
            errors = []
            page.on("pageerror", lambda error: (errors.append(str(error)), print(f"Page error: {error}", flush=True)))
            page.goto(origin)
            wait_for_map(page)
            load_scene_fixture(page)
            assert_public_stop_names(page)
            assert page.locator("#active-count").inner_text() == "1"
            assert page.locator("#layers-sheet").evaluate("node => node.inert")
            open_panel(page)
            assert page.locator("#map").evaluate("node => node.inert")
            assert page.locator(".bottom-nav").evaluate("node => node.inert")

            page.evaluate("map.jumpTo({bearing: 37, pitch: 43})")
            camera_before_style = page.evaluate("[map.getBearing(), map.getPitch()]")
            buildings = open_extension(page, "buildings", from_layers=True)
            page.locator("#building-opacity").evaluate("node => {node.value = '42'; node.dispatchEvent(new Event('input'))}")
            page.evaluate("() => new Promise(resolve => requestAnimationFrame(resolve))")
            assert page.evaluate("map.getPaintProperty('buildings-3d', 'fill-extrusion-opacity')") == .42
            assert page.evaluate("[map.getBearing(), map.getPitch()]") == camera_before_style
            page.locator("#confidence-toggle").check()
            assert page.locator("#height-legend").is_visible()
            assert page.locator("#active-count").inner_text() == "1"
            enabled = buildings.get_by_role("checkbox", name="Показывать на карте")
            enabled.uncheck(force=True)
            assert page.locator("#active-count").inner_text() == "0"
            assert page.locator("#confidence-toggle").is_disabled()
            assert not page.locator("#height-legend").is_visible()
            enabled.check(force=True)

            # Dynamic offline layers must inherit the same style and stack as scene buildings.
            assert page.evaluate("""() => {
                addViewportTile('15/19147/9528', {buildings: data.buildings, featureCount: data.buildings.features.length});
                applyMapState();
                const ids = viewportLayerIds('15/19147/9528');
                const order = map.getStyle().layers.map(layer => layer.id);
                const ok = map.getPaintProperty(ids.extrusion, 'fill-extrusion-opacity') === .42
                    && order.at(-1) === 'selected-location';
                discardViewportTiles(true);
                applyMapState();
                return ok;
            }""")

            page.evaluate("showFrame(36)")
            open_advanced(page)
            page.locator("#preset-name").fill("Вечер <дома>")
            page.locator("#preset-form button").click()
            assert page.locator(".preset-name").inner_text() == "Вечер <дома>"
            page.evaluate("state.buildingOpacity = .9; state.confidence = false; showFrame(20); applyMapState()")
            page.get_by_role("button", name="Применить набор «Вечер <дома>»", exact=True).click()
            assert page.evaluate("[state.buildingOpacity, state.confidence, frames[state.frame].label]") == [.42, True, "18:00"]
            assert page.evaluate("[map.getBearing(), map.getPitch()]") == camera_before_style
            page.reload()
            wait_for_map(page)
            load_scene_fixture(page)
            open_advanced(page)
            assert page.locator(".preset-name").inner_text() == "Вечер <дома>"
            assert page.evaluate("state.buildingOpacity") == .42
            # Hidden panel controls stay out of keyboard navigation; focus stays in the modal.
            page.locator("#nav-settings").focus()
            page.keyboard.press("Shift+Tab")
            assert page.evaluate("document.getElementById('panel-layers').contains(document.activeElement)"), page.evaluate("({tag:document.activeElement.tagName,id:document.activeElement.id,html:document.activeElement.outerHTML})")
            page.keyboard.press("Tab")
            assert page.evaluate("document.activeElement.id") == "nav-settings"
            if args.screenshot:
                page.locator("[data-layer=buildings]").scroll_into_view_if_needed()
                page.screenshot(path=args.screenshot)
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            open_advanced(page)
            page.get_by_role("button", name="Удалить набор «Вечер <дома>»", exact=True).click()
            assert page.locator(".preset-row").count() == 0
            page.keyboard.press("Escape")
            assert page.locator("#layers-sheet").evaluate("node => node.inert")
            assert not page.locator("#map").evaluate("node => node.inert")
            assert not page.locator(".bottom-nav").evaluate("node => node.inert")
            page.set_viewport_size({"width": 320, "height": 568})
            open_panel(page)
            assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
            assert page.locator("#layers-sheet").evaluate("node => node.scrollWidth <= node.clientWidth")
            page.set_viewport_size({"width": 1280, "height": 800})
            assert page.locator("#layers-sheet").evaluate("node => node.scrollWidth <= node.clientWidth")

            # A blocked/full localStorage must not prevent map startup or style changes.
            broken = context.new_page()
            broken.on("pageerror", lambda error: errors.append(str(error)))
            broken.add_init_script("Storage.prototype.setItem = function() { throw new Error('quota') }")
            broken.goto(origin)
            wait_for_map(broken)
            load_scene_fixture(broken)
            open_panel(broken)
            open_extension(broken, "buildings", from_layers=True)
            broken.locator("#building-opacity").evaluate("node => {node.value = '55'; node.dispatchEvent(new Event('input'))}")
            broken.evaluate("() => new Promise(resolve => requestAnimationFrame(resolve))")
            assert broken.evaluate("map.getPaintProperty('buildings-3d', 'fill-extrusion-opacity')") == .55
            open_advanced(broken)
            assert broken.locator("#preset-status").inner_text().startswith("Настройки действуют")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Browser OK: controls, camera, dynamic layers, presets, keyboard, storage failure")


if __name__ == "__main__":
    main()
