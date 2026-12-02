"""Exercise the basemap warning through actual MapLibre tile requests."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_offline_basemap_browser import water_tile


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    metadata = "https://tiles.openfreemap.org/planet"
    tiles = metadata + "/fixture/"
    cors = {"Access-Control-Allow-Origin": "*"}

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844})
            pending = []
            mode = "loading"
            successful_requests = 0
            metadata_requests = 0

            def route_request(route):
                nonlocal successful_requests, metadata_requests
                url = route.request.url
                if url.startswith(origin):
                    route.continue_()
                elif url == metadata:
                    metadata_requests += 1
                    route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                        "attribution": "OpenFreeMap © OpenStreetMap contributors",
                        "tiles": [tiles + "{z}/{x}/{y}.pbf"]}, headers=cors)
                elif url.startswith(tiles):
                    if mode == "loading":
                        pending.append(route)
                    elif mode == "recovering" and not successful_requests:
                        successful_requests += 1
                        route.fulfill(body=water_tile(), content_type="application/x-protobuf", headers=cors)
                    else:
                        route.fulfill(status=503, body="Unavailable", headers=cors)
                else:
                    route.abort()

            context.route("**/*", route_request)
            page = context.new_page()
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            warning = page.locator("#connection")
            attribution = page.locator('.maplibregl-ctrl-attrib')
            info = page.get_by_label('Сведения о карте', exact=True)
            info.wait_for()
            assert not attribution.evaluate('node => node.open'), 'Map credits start behind the compact information button'
            info.click()
            expect(attribution.locator('.maplibregl-ctrl-attrib-inner')).to_be_visible()
            info.click()
            assert not attribution.evaluate('node => node.open')

            # Waiting for real tiles and a failed glyph request are ordinary
            # conditions during startup, while no usable basemap is known yet.
            page.evaluate("""map.fire('error', {error: Object.assign(new Error('Request failed loading font'),
                {url:'https://tiles.openfreemap.org/fonts/Noto/0-255.pbf'})})""")
            assert warning.is_hidden(), "An unrelated glyph error must not announce a basemap outage"
            for _ in range(40):
                if pending:
                    break
                page.wait_for_timeout(50)
            assert pending, "Tile requests must remain outstanding for this test"

            mode = "failed"
            for route in pending:
                route.fulfill(status=503, body="Unavailable", headers=cors)
            expect(warning).to_have_text("Подложка недоступна", timeout=5000)
            expect(warning).to_be_visible()
            page.evaluate("map.fire('sourcedata', {sourceId:'selected-location'}); map.fire('idle')")
            expect(warning).to_be_visible()

            # The retry delivers one real MVT. The rest of the viewport's tile
            # requests still fail. The outage should clear as the map reappears.
            mode = "recovering"
            page.wait_for_function("map.queryRenderedFeatures({layers:['base-light:water']}).length > 0")
            expect(warning).to_be_hidden(timeout=1000)
            assert successful_requests == 1
            partial_metadata_count = metadata_requests
            page.wait_for_timeout(6500)  # Exceed the next automatic retry delay.
            assert metadata_requests == partial_metadata_count, "Partial recovery must preserve the good tile instead of reloading the entire source"
            assert page.evaluate("map.queryRenderedFeatures({layers:['base-light:water']}).length > 0")
            expect(warning).to_be_hidden()
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Basemap warning OK: quiet during tile loading, visible during an outage, clears on real partial recovery")


if __name__ == "__main__":
    main()
