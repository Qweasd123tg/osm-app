"""MapLibre routing overview with a delayed canvas resize and close station labels."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_routing_browser import ROAD, assert_route_in_view


# Simplified fixture with two adjacent stations near the destination badge.
STATIONS = [
    ("Невский пр.", 30.3284, 59.93397), ("Сенная площадь", 30.32004, 59.92597),
    ("Технологический институт-2", 30.3184, 59.91604), ("Московские ворота", 30.31788, 59.89134),
    ("Электросила", 30.31857, 59.87915), ("Московская", 30.32238, 59.85139),
    ("Звёздная", 30.34939, 59.8332), ("Купчино", 30.3755, 59.82967),
]
METRO = {"success": True, "result": [{
    "sumTime": 1260, "sumDistance": 13500, "numTransfers": 0,
    "startTime": "2026-11-18T09:30:00", "endTime": "2026-11-18T09:51:00",
    "stages": [{"type": "subway", "routeNumber": "2", "time": 1260, "distance": 13500,
                "stops": [{"stopName": name, "stopLongitude": x, "stopLatitude": y} for name, x, y in STATIONS],
                "path": [{"longitude": x, "latitude": y} for _, x, y in STATIONS]}],
}]}


def open_route(page, start, end, mode):
    page.evaluate("""([start, end, mode]) => {
      routingUI.clear();
      routingUI.open();
      document.querySelector(`[data-mode="${mode}"]`).click();
      routingUI.openForPlace({name:'Начало',longitude:start[0],latitude:start[1]}, 'from');
      routingUI.openForPlace({name:'Конец',longitude:end[0],latitude:end[1]}, 'to');
    }""", [start, end, mode])
    page.locator(".routing-option").first.wait_for()
    assert_route_in_view(page)


def delayed_canvas_resize(page):
    open_route(page, [30.32, 59.85], [30.33, 59.86], "walk")
    # The keyboard can resize the DOM before MapLibre's throttled observer
    # gets a turn. Click Fit in that exact interval without waiting for a frame.
    sizes = page.evaluate("""() => {
      const box = map.getContainer();
      map.jumpTo({center:[30.4,59.955],zoom:16});
      box.style.height = '844px';
      map.resize();
      box.style.removeProperty('height');
      const sizes = [box.clientHeight, map.getCanvas().clientHeight];
      document.querySelector('.routing-fit').click();
      return sizes;
    }""")
    assert sizes == [568, 844], sizes
    assert_route_in_view(page)


def metro_overview(page):
    page.set_viewport_size({"width": 400, "height": 820})
    page.wait_for_function("map.getCanvas().clientHeight===820")
    open_route(page, [30.3259, 59.93587], [30.3751, 59.8297], "transit")
    # The first label can render while placement is still settling in
    # adjacent tiles. Check the complete set once it has reached the screen.
    page.wait_for_function("""count => !map.isMoving() && map.isSourceLoaded('route-plan-source')
      && new Set(map.queryRenderedFeatures({layers:['route-plan-metro-labels']})
        .map(f=>f.properties.name)).size >= count""", arg=len(STATIONS))
    result = page.evaluate("""() => {
      const stops = map.getSource('route-plan-source')._data.features.filter(f=>f.properties.metro);
      const lowest = Math.max(...stops.map(f => map.project(f.geometry.coordinates).y));
      const visible = map.queryRenderedFeatures({layers:['route-plan-metro-labels']}).map(f=>f.properties.name);
      return {visible, room:document.querySelector('#routing-panel').offsetTop - lowest, zoom:map.getZoom()};
    }""")
    assert result["room"] >= 40, result
    assert set(result["visible"]) == {name for name, _, _ in STATIONS}, result
    # No route ID and only straight links in the timetable reply. The map
    # itself must receive the detailed line, not just the station markers.
    geometry = page.evaluate("""() => {
      const source = map.getSource('route-plan-source');
      const line = source._data.features.find(f => f.geometry.type==='LineString' &&
        f.properties.transportType==='subway');
      const points = line.geometry.coordinates;
      window.beforeSettings = {source, line, camera:[...map.getCenter().toArray(),map.getZoom(),map.getPitch(),map.getBearing()]};
      return {first:points[0],last:points.at(-1),length:points.length};
    }""")
    assert geometry["first"] == list(STATIONS[0][1:]) and geometry["last"] == list(STATIONS[-1][1:]), geometry
    assert geometry["length"] > 50, geometry
    for panel in ["settings", "layers"]:
        page.evaluate("panel => openSheet(panel)", panel)
        assert page.locator("#routing-panel").is_hidden()
        assert page.evaluate("SloiApp.closeTransientUi()")
        page.locator("#routing-panel").wait_for(state="visible")
        assert page.evaluate("""() => {
          const {source, line, camera} = beforeSettings;
          return source === map.getSource('route-plan-source') && source._data.features.includes(line) &&
            [...map.getCenter().toArray(),map.getZoom(),map.getPitch(),map.getBearing()].every((n,i)=>Math.abs(n-camera[i])<1e-7);
        }""")
    print("Metro path vertices on the map", geometry["length"])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"

    def intercept(route):
        url = route.request.url
        if url.startswith(origin):
            route.continue_()
        elif "routing.openstreetmap.de/" in url:
            route.fulfill(json=ROAD)
        elif "/transit-api-otp/routes" in url:
            route.fulfill(json=METRO)
        else:
            route.abort()

    errors = []
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 320, "height": 568}, is_mobile=True,
                                    has_touch=True, device_scale_factor=1.8)
            page.route("**/*", intercept)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            delayed_canvas_resize(page)
            page.emulate_media(reduced_motion="reduce")
            delayed_canvas_resize(page)
            metro_overview(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route viewport OK: same-frame resize, compact screen, eight metro labels and station clearance")


if __name__ == "__main__":
    main()
