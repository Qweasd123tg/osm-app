"""Exercise the basemap warning through actual MapLibre tile requests."""
import argparse
from collections import Counter
import json
import math
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from time import monotonic

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_offline_basemap_browser import camera, water_tile


def check_partial_tile_retry(browser, origin, metadata, tiles, cors):
    # Two adjacent z11 tiles at fractional zoom over Petersburg. The centre is
    # in the west tile, 104 CSS px from the seam. No lower zoom can mask a gap.
    z, x, y = 11, 1196, 595
    center = [(x + .875) / 2**z * 360 - 180,
              math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * (y + .5) / 2**z))))]
    west = f"{tiles}{z}/{x}/{y}.pbf"
    east = f"{tiles}{z}/{x+1}/{y}.pbf"
    requests, pending, errors = Counter(), [], []
    context = browser.new_context(viewport={"width": 640, "height": 480}, reduced_motion="reduce")
    saved = json.dumps(dict(center=center, zoom=11.7, pitch=0, bearing=0))
    context.add_init_script(f"localStorage.setItem('sloi-map-camera', JSON.stringify({saved}))")

    def respond(route):
        url = route.request.url
        if url.startswith(origin):
            route.continue_()
        elif url == metadata:
            requests[url] += 1
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": z, "maxzoom": 14,
                                "tiles": [tiles + "{z}/{x}/{y}.pbf"]}, headers=cors)
        elif url.startswith(tiles):
            requests[url] += 1
            if url == west and requests[url] == 1:
                pending.append(route)
            else:
                route.fulfill(body=water_tile(), content_type="application/x-protobuf", headers=cors)
        else:
            route.abort()

    context.route("**/*", respond)
    page = context.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    page.evaluate("""() => {
      window.hasWater = x => map.queryRenderedFeatures([x,240], {layers:['base-light:water']}).length > 0;
      window.falseWarnings = [];
      const banner = document.getElementById('connection');
      new MutationObserver(() => {
        if (banner.classList.contains('is-visible')) falseWarnings.push(banner.textContent);
      }).observe(banner, {attributes:true, childList:true});
    }""")
    page.wait_for_function("hasWater(540) && !hasWater(320)")
    assert pending and requests == Counter({metadata: 1, west: 1, east: 1}), requests
    original = camera(page)
    expect(page.locator("#connection")).to_be_hidden()
    page.evaluate("window.lostNeighbor=false; map.on('render', () => {if (!hasWater(540)) lostNeighbor=true})")
    with page.expect_request(west, timeout=8000):
        failed_at = monotonic()
        pending.pop().fulfill(status=503, body="Unavailable", headers=cors)
    assert monotonic() - failed_at >= 1.8, "A tile failure should respect the first retry delay"
    page.wait_for_function("hasWater(320) && hasWater(540)")
    assert requests == Counter({metadata: 1, west: 2, east: 1}), requests
    assert camera(page) == original
    assert not page.evaluate("lostNeighbor"), "A valid neighbor disappeared during the retry"
    assert page.evaluate("falseWarnings") == []
    expect(page.locator("#connection")).to_be_hidden()
    assert not errors, errors
    context.close()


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
            context.close()
            check_partial_tile_retry(browser, origin, metadata, tiles, cors)
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Basemap warning OK: quiet during tile loading, visible during an outage, clears on real partial recovery")


if __name__ == "__main__":
    main()
