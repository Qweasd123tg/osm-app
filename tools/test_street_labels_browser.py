"""Measure actual street glyphs rendered by MapLibre from a local vector tile."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
import math
from pathlib import Path
import statistics
import threading
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_building_info_browser import field, integer, zigzag
from test_offline_basemap_browser import varint


LABEL = "Н" * 18
CENTER = [30.32, 59.9]
LAYERS = {"light": "base-light:highway-name-major", "dark": "base-dark:highway_name_other"}


def fixture_tile(parallel=False):
    zoom = 14
    x = (CENTER[0] + 180) / 360 * 2**zoom
    y = (1 - math.asinh(math.tan(math.radians(CENTER[1]))) / math.pi) / 2 * 2**zoom
    tx, ty = int(x), int(y)
    cx, cy = round((x - tx) * 4096), round((y - ty) * 4096)
    # One straight diagonal road, deep enough in perspective to expose a
    # viewport-aligned label being stretched along its projected screen line.
    roads = [(LABEL, cx - 120, cy - 240, 240, 480)]
    if parallel:
        # Two nearby names overlap at the initial scale and separate on zoom.
        roads = [("Н" * 5, cx - 80, cy, 160, 0), ("П" * 5, cx - 80, cy + 12, 160, 0)]
    features, names = [], []
    for index, (name, x, y, dx, dy) in enumerate(roads, 1):
        commands = [9, zigzag(x), zigzag(y), 10, zigzag(dx), zigzag(dy)]
        feature = (integer(1, index) + field(2, bytes([0, 0, 1, index])) + integer(3, 2)
                   + field(4, b"".join(map(varint, commands))))
        features.append(field(2, feature))
        names.append(field(4, field(1, name.encode())))

    def layer(name):
        return field(3, field(1, name) + b"".join(features) + field(3, b"class")
                     + field(3, b"name") + field(4, field(1, b"primary"))
                     + b"".join(names) + integer(5, 4096) + integer(15, 2))

    path = f"/street-tile/{zoom}/{tx}/{ty}.pbf"
    return path, layer(b"transportation") + layer(b"transportation_name")


def fixture_glyphs():
    # Each letter has one isolated filled rectangle with known dimensions and
    # advance. It can be identified by color even on the projected road.
    bitmap = bytes(255 if 3 <= x < 9 and 3 <= y < 13 else 0
                   for y in range(16) for x in range(12))
    metrics = field(2, bitmap) + integer(3, 6) + integer(4, 10) + integer(5, 0) + integer(6, 8) + integer(7, 9)
    return field(1, b"".join(field(3, integer(1, ord(character)) + metrics) for character in "НП"))


def glyph_centers(page):
    return page.evaluate("""() => new Promise(resolve => {
      map.once('render', () => {
        const gl = map.painter.context.gl;
        const width = gl.drawingBufferWidth, height = gl.drawingBufferHeight;
        const rgba = new Uint8Array(width * height * 4);
        gl.readPixels(0, 0, width, height, gl.RGBA, gl.UNSIGNED_BYTE, rgba);
        const mask = new Set();
        for (let i = 0; i < rgba.length; i += 4) {
          if (rgba[i] < 25 && rgba[i + 1] > 110 && rgba[i + 2] < 70) mask.add(i / 4);
        }
        const centers = [];
        for (const start of mask) {
          const queue = [start];
          let x = 0, y = 0;
          mask.delete(start);
          for (let i = 0; i < queue.length; i++) {
            const pixel = queue[i], column = pixel % width;
            x += column + .5;
            y += height - Math.floor(pixel / width) - .5;
            const neighbors = [pixel - width, pixel + width];
            if (column) neighbors.push(pixel - 1);
            if (column < width - 1) neighbors.push(pixel + 1);
            for (const neighbor of neighbors) if (mask.delete(neighbor)) queue.push(neighbor);
          }
          if (queue.length >= 3) centers.push([x / queue.length, y / queue.length]);
        }
        centers.sort((a, b) => a[1] - b[1]);
        resolve(centers.map(center => map.unproject(center).toArray()));
      });
      map.triggerRepaint();
    })""")


def measure_spacing(page, layer, zoom, pitch):
    page.evaluate("([zoom,pitch]) => map.jumpTo({zoom,pitch})", [zoom, pitch])
    page.wait_for_function("layer => map.queryRenderedFeatures({layers:[layer]}).length > 0", arg=layer)
    wait_for_idle(page)
    points = glyph_centers(page)
    assert len(points) == len(LABEL), (layer, zoom, pitch, len(points))
    lon_scale = 111319 * math.cos(math.radians(CENTER[1]))
    return statistics.median(math.hypot((right[0] - left[0]) * lon_scale, (right[1] - left[1]) * 111319)
                             for left, right in zip(points, points[1:]))


def wait_for_idle(page):
    page.evaluate("""() => new Promise((resolve, reject) => {
      const complete = () => { clearTimeout(timer); resolve(); };
      const timer = setTimeout(() => { map.off('idle', complete); reject(Error('Map did not settle')); }, 8000);
      map.once('idle', complete);
      map.triggerRepaint();
    })""")


def zoom_reveals_name(page):
    layer = LAYERS["dark"]
    page.evaluate("center => map.jumpTo({center, zoom:16.3, pitch:0, bearing:0})", CENTER)
    page.wait_for_function("layer => map._idleTriggered && map.queryRenderedFeatures({layers:[layer]}).length === 1", arg=layer)
    initially_visible = page.evaluate("layer => map.queryRenderedFeatures({layers:[layer]})[0].properties.name", layer)
    incoming = "П" * 5 if initially_visible == "Н" * 5 else "Н" * 5
    page.evaluate("""([layer,incoming]) => {
      map.setPaintProperty(layer, 'text-color', ['case', ['==', ['get','name'], incoming], '#00ff00', '#ffffff']);
      map.setPaintProperty(layer, 'text-halo-width', 0);
    }""", [layer, incoming])
    wait_for_idle(page)
    green = page.evaluate("""() => new Promise(resolve => {
      const samples = [];
      const sample = () => {
        const gl = map.painter.context.gl;
        const pixels = new Uint8Array(gl.drawingBufferWidth * 84 * 4);
        gl.readPixels(0, gl.drawingBufferHeight / 2 - 42,
          gl.drawingBufferWidth, 84, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
        let peak = 0;
        for (let i = 0; i < pixels.length; i += 4) {
          peak = Math.max(peak, pixels[i + 1] - Math.max(pixels[i], pixels[i + 2]));
        }
        samples.push(peak);
      };
      map.once('render', () => {
        sample();
        map.on('render', sample);
        map.easeTo({zoom:18.2, duration:240});
        map.once('idle', () => { map.off('render', sample); resolve(samples); });
      });
      map.triggerRepaint();
    })""")
    assert green[0] < 20 and green[-1] >= 230, green
    assert sum(30 < sample < 200 for sample in green) >= 2, green
    print(f"zooming in: new street name faded through {sum(30 < sample < 200 for sample in green)} partial-color frames")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    tile_path, tile = fixture_tile()

    def network(route):
        url = urlparse(route.request.url)
        cors = {"Access-Control-Allow-Origin": "*"}
        if url.path.startswith("/street-tile/"):
            route.fulfill(body=tile if url.path == tile_path else b"", content_type="application/x-protobuf")
        elif url.path.startswith(("/vendor/map-fonts/", "/fonts/")):
            # Match the bundled Cyrillic range as well as a remote fallback.
            # The pixel test requires isolated synthetic rectangles, not real letters.
            route.fulfill(body=fixture_glyphs(), content_type="application/x-protobuf", headers=cors)
        elif route.request.url.startswith(origin):
            route.continue_()
        elif url.path == "/planet":
            route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                                "tiles": [origin + "/street-tile/{z}/{x}/{y}.pbf"]}, headers=cors)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            for theme, layer in LAYERS.items():
                context = browser.new_context(viewport={"width": 390, "height": 844}, color_scheme=theme)
                context.route("**/*", network)
                page = context.new_page()
                page.goto(origin)
                wait_for_map(page)
                # Recolor only the test label to isolate it from roads and UI.
                page.evaluate("""([center, layer]) => {
                  map.jumpTo({center, zoom:16, pitch:0, bearing:20});
                  map.setPaintProperty(layer, 'text-color', '#00ff1e');
                  map.setPaintProperty(layer, 'text-halo-width', 0);
                }""", [CENTER, layer])
                assert page.evaluate("map._fadeDuration") == 180, "Ordinary zooms use a short symbol fade"
                for zoom in (16, 16.4):
                    flat = measure_spacing(page, layer, zoom, 0)
                    tilted = measure_spacing(page, layer, zoom, 58)
                    assert abs(tilted / flat - 1) < .12, (theme, zoom, flat, tilted)
                    print(f"{theme} z{zoom}: glyph spacing {flat:.2f} m flat, {tilted:.2f} m tilted")
                if theme == "dark":
                    # The previous style should fail the same measurement.
                    flat = measure_spacing(page, layer, 16, 0)
                    page.evaluate("layer => map.setLayoutProperty(layer,'text-pitch-alignment','viewport')", layer)
                    old_tilted = measure_spacing(page, layer, 16, 58)
                    assert old_tilted / flat > 1.2, (flat, old_tilted)
                context.close()
            tile_path, tile = fixture_tile(parallel=True)
            zoom = browser.new_context(viewport={"width": 390, "height": 650}, color_scheme="dark")
            zoom.route("**/*", network)
            page = zoom.new_page()
            page.goto(origin)
            wait_for_map(page)
            zoom_reveals_name(page)
            zoom.close()
            reduced = browser.new_context(reduced_motion="reduce")
            reduced.route("**/*", network)
            page = reduced.new_page()
            page.goto(origin)
            wait_for_map(page)
            assert page.evaluate("map._fadeDuration") == 0, "Reduced motion switches labels immediately"
            browser.close()
    finally:
        server.shutdown()
        server.server_close()


if __name__ == "__main__":
    main()
