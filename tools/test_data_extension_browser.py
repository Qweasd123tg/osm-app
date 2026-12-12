"""Install, configure and uninstall a local data layer without an Internet connection."""
import argparse
import json
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, open_extension, open_advanced, wait_for_map


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--chromium")
    chrome = args.parse_args().chromium
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []
    package_file = assets / 'catalog/spb-drinking-water.sloi.json'
    raw = json.loads(package_file.read_text())
    layer_id = 'custom-extension-' + raw['id']
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=chrome, args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 360, "height": 720}, is_mobile=True, has_touch=True, color_scheme="dark")
            context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
            page = context.new_page()
            page.set_default_timeout(9000)
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.goto(origin)
            wait_for_map(page)
            open_panel(page, "module-settings")
            page.locator("#install-water").click()
            detail = page.locator(f'[data-extension-detail="{layer_id}"]')
            detail.wait_for(state="visible")
            assert page.evaluate("customLayers.size") == 1
            assert page.evaluate("id=>customLayers.get(id).data.features.length", layer_id) == 179
            assert page.evaluate("id=>map.getSource(id+'-source').attribution", layer_id) == raw['attribution']
            form = detail.locator(".data-extension-settings")
            zoom = form.locator('select')
            assert zoom.input_value() == '13'
            zoom.select_option('16')
            form.locator('input').check()
            form.locator('button').click()
            page.wait_for_function("id=>customLayers.get(id).extension.minZoom===16", arg=layer_id)
            assert page.evaluate("id=>customLayers.get(id).extension.filterEnabled", layer_id)
            assert page.evaluate("id=>map.getLayer(id+'-point').minzoom", layer_id) == 16
            assert page.evaluate("id=>JSON.stringify(map.getFilter(id+'-point')).includes('Бесплатно')", layer_id)
            detail.get_by_role("button", name="Показать слой " + raw['name'] + " на карте").click()
            page.wait_for_function("!map.isMoving()")
            page.wait_for_function("id=>map.queryRenderedFeatures({layers:[id+'-point']}).length>0", arg=layer_id)
            assert page.evaluate("id=>map.queryRenderedFeatures({layers:[id+'-point']}).every(f=>f.properties['Оплата']==='Бесплатно')", layer_id)
            page.reload()
            wait_for_map(page)
            page.wait_for_function("libraryLoaded && customLayers.size===1")
            detail = open_extension(page, layer_id)
            assert detail.locator('select').input_value() == '16'
            assert detail.locator('.data-extension-settings input').is_checked()
            page.locator("#settings-back").click()
            assert page.locator("#extension-catalog").is_hidden()
            open_advanced(page)
            page.locator("#layer-file").set_input_files(str(package_file))
            page.wait_for_function("!importBusy && document.querySelector('#import-status').classList.contains('is-error')")
            assert page.evaluate("customLayers.size") == 1
            assert page.evaluate("id=>customLayers.get(id).extension.filterEnabled", layer_id)
            detail = open_extension(page, layer_id, True)
            detail.locator('.extension-enable input').uncheck()
            assert not page.evaluate("id=>!!map.getSource(id+'-source')", layer_id)
            detail.locator('.extension-enable input').check()
            assert page.evaluate("id=>map.getLayer(id+'-point').minzoom", layer_id) == 16
            detail.get_by_role("button", name="Удалить слой " + raw['name'], exact=True).click()
            page.wait_for_function("customLayers.size===0")
            assert not page.evaluate("id=>!!map.getSource(id+'-source')", layer_id)
            page.reload()
            wait_for_map(page)
            page.wait_for_function("libraryLoaded")
            assert page.evaluate("customLayers.size") == 0
            open_panel(page, "module-settings")
            assert page.locator("#install-water").is_visible()
            assert page.locator("#installed-data-layers button").count() == 0
            # SAF uses the same callback as an external desktop file. Metadata
            # must be inert text, including attribution passed through MapLibre.
            raw["id"] = "from-file"
            raw["name"] = "Точки <пример>"
            raw["attribution"] = "Отметки <em>автора</em>"
            raw["description"] = "<b>Пример</b>"
            raw["data"]["features"] = raw["data"]["features"][:1]
            open_advanced(page)
            page.evaluate("raw=>SloiApp.onGeoJsonImported('file.sloi.json',JSON.stringify(raw))", raw)
            page.wait_for_function("customLayers.size===1 && !importBusy")
            imported = open_extension(page, 'custom-extension-from-file')
            assert imported.locator('.extension-description').locator('b,em').count() == 0
            assert "<b>Пример</b>" in imported.locator('.extension-description').inner_text()
            assert "&lt;em&gt;" in page.evaluate("map.getSource('custom-extension-from-file-source').attribution")
            assert page.locator(".maplibregl-ctrl-attrib em").count() == 0
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Data extensions OK: offline catalog, controls, map filters, persistence, removal, Android file callback and plain text")


if __name__ == "__main__":
    main()
