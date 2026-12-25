"""Exercise the optional offline skate layer through real map and settings controls."""
import argparse
import math
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import urlparse

from playwright.sync_api import sync_playwright
from test_browser import open_extension, wait_for_map
from extension_fixture import ExtensionHandler, install_packages
from test_building_info_browser import field, integer, zigzag
from test_offline_basemap_browser import varint


def stage(page, value):
    panel = page.locator(f'[data-skate-stage="{value}"]')
    panel.wait_for(state="visible")
    return panel


def action(panel, name):
    return panel.locator(f'[data-skate-action="{name}"]')


def read_segments(page):
    return page.evaluate("JSON.parse(localStorage.getItem('sloi-skate-segments'))?.segments || []")


def check_fit(page, points, panel):
    box = panel.bounding_box()
    assert box and box["x"] >= 0 and box["y"] >= 0, box
    assert box["x"] + box["width"] <= page.viewport_size["width"] + 1, box
    assert box["y"] + box["height"] <= page.viewport_size["height"] + 1, box
    view = page.evaluate("points => points.map(point => { const {x,y}=map.project(point); return [x,y]; })", points)
    for x, y in view:
        assert 0 < x < page.viewport_size["width"] and 0 < y < page.viewport_size["height"], view
        assert x < box["x"] or y < box["y"], (view, box)


def scenario(page, origin):
    legacy = {
        "id": "saved-in-1_0", "kind": "sidewalk", "quality": "rough",
        "points": [[30.30974, 59.9401], [30.31, 59.9402], [30.31024, 59.94011]],
        "note": "Сохранённый в старой версии участок", "updatedAt": 1797500000000,
    }
    page.goto(origin + "/extensions/skate/1-1234/skate.css")
    page.evaluate("""segment => localStorage.setItem('sloi-skate-segments',
                   JSON.stringify({version:1,segments:[segment]}))""", legacy)
    page.goto(origin)
    wait_for_map(page)
    page.wait_for_function("skateUI && moduleHost.entries.has('skate')")
    assert page.locator("#skate-add").is_hidden()

    details = open_extension(page, "skate")
    details.locator("[data-skate-add]").click()
    panel = stage(page, "points")
    assert page.locator("#settings-page").is_hidden()
    assert page.locator(".topbar").is_hidden()
    assert action(panel, "details").is_disabled()
    page.evaluate("map.jumpTo({center:[30.31,59.94],zoom:18,pitch:0,bearing:0})")
    page.touchscreen.tap(160, 200)
    assert action(panel, "details").is_disabled()
    assert "Линия не найдена" in panel.get_by_role("alert").inner_text()
    assert not selected_line(page) and read_segments(page) == [legacy]
    action(panel, "close").click()

    details = open_extension(page, "skate")
    details.locator(".skate-list-row").click()
    panel = stage(page, "view")
    action(panel, "edit").click()
    panel = stage(page, "details")
    panel.get_by_role("radio", name="Шероховатое", exact=True).check()
    note = "Швы после поворота <b>у входа</b>"
    panel.get_by_role("textbox", name="Заметка").fill(note)
    action(panel, "points").click()
    panel = stage(page, "points")
    assert selected_line(page) == legacy["points"]

    # A geo: launch must not silently discard an edited legacy note.
    assert page.evaluate("SloiApp.openGeo('geo:59.94,30.31')")
    confirm = stage(page, "discard")
    action(confirm, "cancel-confirm").click()
    panel = stage(page, "points")
    assert selected_line(page) == legacy["points"]
    page.evaluate("pendingGeo = null")
    action(panel, "details").click()
    panel = stage(page, "details")
    assert panel.get_by_role("textbox", name="Заметка").input_value() == note
    assert panel.get_by_role("radio", name="Шероховатое", exact=True).is_checked()

    page.evaluate("""() => {
        const persist = Storage.prototype.setItem;
        Storage.prototype.setItem = function(name, value) {
            if (name === 'sloi-skate-segments') {
                Storage.prototype.setItem = persist;
                throw new Error('test write failure');
            }
            return persist.call(this, name, value);
        };
    }""")
    action(panel, "save").click()
    panel.get_by_role("alert").wait_for(state="visible")
    assert panel.get_by_role("alert").inner_text() == "Не удалось сохранить изменения. Повторите попытку"
    assert read_segments(page) == [legacy]
    action(panel, "save").click()
    panel = stage(page, "view")
    original, = read_segments(page)
    assert len(original["points"]) == 3 and original["kind"] == "sidewalk" and original["quality"] == "rough", original
    assert panel.locator(".skate-note").inner_text() == original["note"]
    assert panel.locator(".skate-note b").count() == 0
    action(panel, "close").click()
    assert panel.is_hidden()
    assert page.evaluate("!map.getSource('sloi-skate-editor') && !map.getLayer('module-skate:sidewalk-line')")

    details = open_extension(page, "skate")
    details.get_by_role("checkbox", name="Показывать на карте").check(force=True)
    page.wait_for_function("skateUI && moduleHost.get('skate').status === 'ready'")
    assert page.evaluate("map.getSource('module-skate:sidewalk-source')._data.features[0].properties.skateId") == original["id"]
    details.locator(".skate-list-row").click()
    panel = stage(page, "view")
    page.wait_for_function("!map.isMoving()")
    check_fit(page, original["points"], panel)
    action(panel, "close").click()

    first, second = original["points"][:2]
    midpoint = [(first[0] + second[0]) / 2, (first[1] + second[1]) / 2]
    x, y = page.evaluate("p => { const {x,y}=map.project(p); return [x,y]; }", midpoint)
    page.wait_for_function("""p => map.queryRenderedFeatures(map.project(p), {layers:['module-skate:sidewalk-line']}).length""", arg=midpoint)
    page.touchscreen.tap(x, y + 5)
    panel = stage(page, "view")
    action(panel, "edit").click()
    panel = stage(page, "details")
    panel.get_by_role("radio", name="Проезжая часть", exact=True).check()
    panel.get_by_role("radio", name="Плохое", exact=True).check()
    action(panel, "save").click()
    panel = stage(page, "view")
    updated, = read_segments(page)
    assert updated["id"] == original["id"] and updated["points"] == original["points"]
    assert updated["kind"] == "road" and updated["quality"] == "bad", updated
    assert page.evaluate("map.getSource('module-skate:sidewalk-source')._data.features.length") == 0
    assert page.evaluate("map.getPaintProperty('module-skate:road-line','line-dasharray')") == [2, 1.35]

    action(panel, "edit").click()
    panel = stage(page, "details")
    action(panel, "points").click()
    panel = stage(page, "points")
    action(panel, "reset").click()
    assert action(panel, "details").is_disabled()
    action(panel, "undo").click()
    assert action(panel, "details").is_enabled()
    assert page.evaluate("map.getSource('sloi-skate-editor')._data.features[0].geometry.coordinates") == original["points"]
    action(panel, "reset").click()
    page.keyboard.press("Escape")
    panel = stage(page, "discard")
    action(panel, "confirm").click()
    assert read_segments(page) == [updated]

    page.evaluate("""async () => {
        await moduleHost.setSuspended(true);
        if (map.getSource('module-skate:road-source')) throw new Error('layer remained active');
        await moduleHost.setSuspended(false);
    }""")
    page.reload()
    wait_for_map(page)
    page.wait_for_function("moduleHost.get('skate').status === 'ready'")
    assert page.locator("#skate-add").is_visible()
    assert read_segments(page) == [updated]
    page.locator("#skate-add").tap()
    panel = stage(page, "points")
    action(panel, "close").click()

    page.evaluate("distances.set('skate', 50); distances.update(2000)")
    assert page.evaluate("map.getLayoutProperty('module-skate:road-line','visibility')") == "none"
    details = open_extension(page, "skate")
    details.get_by_role("checkbox", name="Показывать на карте").uncheck(force=True)
    assert page.locator("#skate-add").is_hidden()
    assert read_segments(page) == [updated]

    page.set_viewport_size({"width": 680, "height": 360})
    page.evaluate("document.documentElement.dataset.theme = 'dark'")
    details.locator(".skate-list-row").click()
    panel = stage(page, "view")
    page.wait_for_function("!map.isMoving()")
    check_fit(page, updated["points"], panel)
    assert page.evaluate("!moduleHost.get('skate').enabled && !!map.getSource('sloi-skate-editor')")
    action(panel, "edit").click()
    panel = stage(page, "details")
    action(panel, "delete").click()
    panel = stage(page, "delete")
    action(panel, "cancel-confirm").click()
    panel = stage(page, "details")
    assert read_segments(page) == [updated]
    panel.get_by_role("textbox", name="Заметка").fill("Локальный черновик")
    other = page.context.new_page()
    other.goto(origin + "/extensions/skate/1-1234/skate.css")
    concurrent = {**updated, "note": "Изменено в другой вкладке"}
    other.evaluate("""segment => localStorage.setItem('sloi-skate-segments',
                   JSON.stringify({version:1,segments:[segment]}))""", concurrent)
    other.close()
    action(panel, "save").click()
    action(panel, "copy").wait_for(state="visible")
    assert panel.get_by_role("alert").inner_text() == "Участок изменён в другом окне"
    assert panel.get_by_role("textbox", name="Заметка").input_value() == "Локальный черновик"
    assert read_segments(page) == [concurrent]
    action(panel, "copy").click()
    panel = stage(page, "view")
    saved = read_segments(page)
    assert len(saved) == 2 and saved[0] == concurrent and saved[1]["note"] == "Локальный черновик", saved
    assert saved[0]["id"] != saved[1]["id"] and saved[0]["points"] == saved[1]["points"]
    action(panel, "edit").click()
    panel = stage(page, "details")
    action(panel, "delete").click()
    panel = stage(page, "delete")
    action(panel, "confirm").click()
    panel.wait_for(state="hidden")
    assert read_segments(page) == [concurrent]
    assert page.evaluate("!map.getSource('sloi-skate-editor')")


# Keep all paths inside the single supplied tile. MapLibre clips its
# buffer at the tile boundary even though querySourceFeatures can see it.
CENTER = [30.32, 59.905]


def skate_tile():
    zoom = 14
    x = (CENTER[0] + 180) / 360 * 2**zoom
    y = (1 - math.asinh(math.tan(math.radians(CENTER[1]))) / math.pi) / 2 * 2**zoom
    tx, ty = int(x), int(y)
    cx, cy = round((x - tx) * 4096), round((y - ty) * 4096)
    assert 64 <= cx <= 4096 - 65 and 65 <= cy <= 4096 - 49

    def line(index, tags, offsets):
        points = [(cx + dx, cy + dy) for dx, dy in offsets]
        commands = [9, zigzag(points[0][0]), zigzag(points[0][1]), (len(points) - 1) << 3 | 2]
        for (prev_x, prev_y), (next_x, next_y) in zip(points, points[1:]):
            commands.extend((zigzag(next_x - prev_x), zigzag(next_y - prev_y)))
        return field(2, integer(1, index) + field(2, bytes(tags)) + integer(3, 2)
                     + field(4, b"".join(map(varint, commands))))

    curved = line(1, [0, 0], [(-64, 10), (-34, -18), (-12, -12), (20, 10), (65, 5)])
    cross = line(2, [0, 1], [(-12, -65), (-12, -12)])
    sidewalk = line(3, [0, 2, 1, 3], [(-56, 49), (-20, 27), (0, 43), (50, 46)])
    long_road = b"".join(line(10 + i, [0, 1], [(-2100 + 80 * i, 400), (-2020 + 80 * i, 400)])
                         for i in range(25))
    layer = field(1, b"transportation") + curved + cross + sidewalk + long_road
    layer += field(3, b"class") + field(3, b"subclass")
    layer += b"".join(field(4, field(1, name)) for name in (b"primary", b"minor", b"path", b"footway"))
    return f"/skate-tiles/{zoom}/{tx}/{ty}.pbf", field(3, layer + integer(5, 4096) + integer(15, 2))


def tap_geo(page, coordinates):
    x, y = page.evaluate("p => {const {x,y}=map.project(p); return [x,y];}", coordinates)
    page.touchscreen.tap(x, y)


def interpolate(first, second, fraction):
    return [a + (b - a) * fraction for a, b in zip(first, second)]


def selected_line(page):
    return page.evaluate("""map.getSource('sloi-skate-editor')._data.features
        .find(feature => feature.geometry.type === 'LineString')?.geometry.coordinates || []""")


def mapped_scenario(page, origin):
    page.goto(origin)
    wait_for_map(page)
    page.wait_for_function("skateUI && moduleHost.entries.has('skate')")
    page.evaluate("center => map.jumpTo({center,zoom:18,pitch:0,bearing:0})", CENTER)
    page.wait_for_function("""new Set(map.querySourceFeatures('openmaptiles', {sourceLayer:'transportation'})
        .map(feature => feature.id)).size === 28""")
    road, cross, sidewalk = page.evaluate("""() => [1,2,3].map(id =>
        map.querySourceFeatures('openmaptiles', {sourceLayer:'transportation'})
          .find(feature => feature.id === id).geometry.coordinates)""")

    details = open_extension(page, "skate")
    details.locator("[data-skate-add]").click()
    panel = stage(page, "points")
    assert "Коснитесь дороги или тротуара" in panel.inner_text()
    assert page.evaluate("!map.doubleClickZoom.isEnabled()")
    page.wait_for_function("""new Set(map.queryRenderedFeatures({layers:['sloi-skate-editor-guides']})
        .map(feature => feature.id)).size === 3""")
    assert action(panel, "details").is_disabled()
    first = interpolate(road[0], road[1], .45)
    end = interpolate(road[1], road[2], .55)
    tap_geo(page, first)
    assert action(panel, "details").is_enabled()
    assert page.evaluate("map.getPaintProperty('sloi-skate-editor-guides','line-opacity') < .4")
    natural = selected_line(page)
    rounded = lambda points: [[round(value, 6) for value in point] for point in points]
    assert natural == rounded(road[:3]) or natural == rounded(road[:3][::-1]), (natural, road)
    assert "Проезжая часть" in panel.locator(".skate-progress").inner_text()

    tap_geo(page, interpolate(cross[0], cross[1], .3))
    assert selected_line(page) == natural
    assert panel.get_by_role("alert").is_visible()
    tap_geo(page, end)
    trimmed = selected_line(page)
    assert len(trimmed) == 3 and trimmed[1] == rounded(road)[1], trimmed
    for actual, expected in zip(trimmed, [first, road[1], end]):
        assert math.dist(actual, expected) < 0.000004, (actual, expected)
    action(panel, "undo").click()
    assert selected_line(page) == natural
    tap_geo(page, end)
    assert selected_line(page) == trimmed, (selected_line(page), trimmed, panel.inner_text())

    action(panel, "details").click()
    panel = stage(page, "details")
    assert page.evaluate("map.doubleClickZoom.isEnabled()")
    assert page.evaluate("!map.getLayer('sloi-skate-editor-guides')")
    panel.get_by_role("radio", name="Ровное", exact=True).check()
    action(panel, "save").click()
    panel = stage(page, "view")
    stored, = read_segments(page)
    assert stored["kind"] == "road" and stored["points"] == trimmed
    action(panel, "close").click()

    details = open_extension(page, "skate")
    details.locator("[data-skate-add]").click()
    panel = stage(page, "points")
    tap_geo(page, interpolate(sidewalk[0], sidewalk[1], .6))
    path = selected_line(page)
    assert path == rounded(sidewalk) or path == rounded(sidewalk[::-1]), (path, sidewalk)
    assert "Тротуар" in panel.locator(".skate-progress").inner_text()
    assert "Проезжая часть" not in panel.locator(".skate-progress").inner_text()
    assert read_segments(page) == [stored]
    action(panel, "close").click()
    panel = stage(page, "discard")
    action(panel, "confirm").click()
    assert page.evaluate("!map.getLayer('sloi-skate-editor-guides')")

    # A saved shape stays available for edits and can be explicitly replaced
    # by a different road or footway without creating a new mark.
    details = open_extension(page, "skate")
    details.locator(".skate-list-row").click()
    panel = stage(page, "view")
    action(panel, "edit").click()
    panel = stage(page, "details")
    action(panel, "points").click()
    panel = stage(page, "points")
    assert selected_line(page) == trimmed
    page.evaluate("center => map.jumpTo({center, zoom:18, pitch:0, bearing:0})", CENTER)
    tap_geo(page, interpolate(sidewalk[0], sidewalk[1], .6))
    assert selected_line(page) == path
    action(panel, "details").click()
    panel = stage(page, "details")
    action(panel, "save").click()
    stage(page, "view")
    replaced, = read_segments(page)
    assert replaced["id"] == stored["id"] and replaced["kind"] == "sidewalk"
    assert replaced["points"] == path and replaced["quality"] == "smooth"
    action(stage(page, "view"), "close").click()

    # Select a whole long street from two map taps after panning, despite
    # its segmentation into separate features with distinct way IDs.
    pieces = page.evaluate("""() => Array.from({length:25}, (_, i) =>
        map.querySourceFeatures('openmaptiles', {sourceLayer:'transportation'})
          .find(feature => feature.id === 10+i).geometry.coordinates)""")
    first = interpolate(*pieces[0], .5)
    last = interpolate(*pieces[-1], .5)
    details = open_extension(page, "skate")
    details.locator("[data-skate-add]").click()
    panel = stage(page, "points")
    page.evaluate("center => map.jumpTo({center,zoom:18,pitch:0,bearing:0})", first)
    page.wait_for_function("!map.isMoving() && map.isSourceLoaded('openmaptiles')")
    tap_geo(page, first)
    assert action(panel, "details").is_enabled()
    # An animated unrelated overlay can repeatedly trigger idle without
    # changing the transportation tiles. Only a dirty road snapshot may
    # query the source again.
    repeat_reads = page.evaluate("""() => {
        map.fire('idle');
        const query = map.querySourceFeatures;
        let reads = 0;
        map.querySourceFeatures = function(source, options) {
            if (source === 'openmaptiles' && options?.sourceLayer === 'transportation') reads++;
            return query.call(this, source, options);
        };
        try {
            for (let i = 0; i < 5; i++) map.fire('idle');
            return reads;
        } finally { map.querySourceFeatures = query; }
    }""")
    assert repeat_reads == 0, repeat_reads
    page.evaluate("center => map.jumpTo({center,zoom:18,pitch:0,bearing:0})", last)
    page.wait_for_function("!map.isMoving() && map.isSourceLoaded('openmaptiles')")
    tap_geo(page, last)
    selected = selected_line(page)
    assert len(selected) == 26, (selected, panel.inner_text())
    assert math.dist(selected[0], first) < 0.000004 and math.dist(selected[-1], last) < 0.000004, selected
    assert panel.get_by_role("alert").is_hidden()
    assert "м" in panel.locator(".skate-progress").inner_text()
    action(panel, "details").click()
    panel = stage(page, "details")
    panel.get_by_role("radio", name="Ровное", exact=True).check()
    action(panel, "save").click()
    stage(page, "view")
    assert any(segment["points"] == selected for segment in read_segments(page))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(ExtensionHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 320, "height": 700}, is_mobile=True, has_touch=True)
            context.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin) else route.abort())
            page = context.new_page()
            install_packages(page, "skate")
            errors = []
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.set_default_timeout(8000)
            page.set_default_navigation_timeout(30000)
            scenario(page, origin)
            assert not errors, errors
            context.close()

            tile_path, tile = skate_tile()

            def vector_routes(route):
                url = urlparse(route.request.url)
                if url.path == "/planet":
                    route.fulfill(json={"tilejson": "3.0.0", "minzoom": 0, "maxzoom": 14,
                                        "tiles": [origin + "/skate-tiles/{z}/{x}/{y}.pbf"]},
                                  headers={"Access-Control-Allow-Origin": "*"})
                elif url.path.startswith("/skate-tiles/"):
                    route.fulfill(content_type="application/x-protobuf", body=tile if url.path == tile_path else b"")
                elif route.request.url.startswith(origin):
                    route.continue_()
                else:
                    route.abort()

            context = browser.new_context(viewport={"width": 320, "height": 700}, is_mobile=True, has_touch=True)
            context.route("**/*", vector_routes)
            page = context.new_page()
            install_packages(page, "skate")
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.set_default_timeout(10000)
            page.set_default_navigation_timeout(30000)
            mapped_scenario(page, origin)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Skate browser OK: mapped roads and paths, intersection and curved refinement, legacy marks, offline gaps and durable storage")


if __name__ == "__main__":
    main()
