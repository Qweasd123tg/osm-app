"""MapLibre must replace just the matching OSM platform while a line is shown."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_stop_routes_browser import PORTAL


# Two separate platforms in the bundled OSM catalogue. The city feed places
# the western one about 7 metres east and abbreviates its name.
WEST = [30.4902166, 59.9086438]
EAST = [30.4920611, 59.9087441]
OFFICIAL = [30.49034, 59.9086438]
LINE = {"RouteId": 1306, "Number": "11", "TransportType": "bus", "Directions": [
    {"Direction": 1, "Items": [
        {"Order": 1, "Shape": "30.49034 59.9086438,30.4904 59.912",
         "StartStopId": 41000, "StartStopName": "ТОВАРИЩЕСКИЙ ПР.",
         "StartStopLongitude": OFFICIAL[0], "StartStopLatitude": OFFICIAL[1],
         "FinishStopId": 41001, "FinishStopName": "Конечная",
         "FinishStopLongitude": 30.4904, "FinishStopLatitude": 59.912}]}]}


def verify_platforms(page):
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16,pitch:0,bearing:0})")
    page.wait_for_function("moduleHost.get('spb-stops').status === 'ready'")
    both = """([west, east]) => {
        const icons = map.queryRenderedFeatures({layers:['module-spb-stops:stops-point-icon']})
            .filter(f => f.properties.name === 'Товарищеский проспект');
        return icons.length === 2 && [west, east].every(point =>
            icons.some(f => map.project(f.geometry.coordinates).dist(map.project(point)) < 3));
    }"""
    page.wait_for_function(both, arg=[WEST, EAST])
    # Keep the camera stationary so opening or closing the line itself must
    # refresh the nearby stops even without a subsequent map move.
    result = page.evaluate("""moduleHost.setPreview('spb-bus', {enabled:true, settings:{
        route:'11', routeId:'1306', transportType:'bus', direction:1, stops:true, color:'#1a73f0'
    }})""")
    assert result["status"] == "ready", result
    page.wait_for_function("""() => map.isSourceLoaded('module-spb-stops:stops-source')
        && map.isSourceLoaded('module-spb-bus:route-source')
        && map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']})
            .some(f=>f.properties.stopId==='41000')""")
    # The icons overlap, so a point hit-test alone cannot tell the platforms apart.
    visible = page.evaluate("""points => {
        const icons = map.queryRenderedFeatures({layers:[
            'module-spb-stops:stops-point-icon', 'module-spb-bus:route-point-icon']});
        return points.map(point => icons.filter(f =>
            map.project(f.geometry.coordinates).dist(map.project(point)) < 3)
            .map(f => f.properties.stopId || f.properties.name));
    }""", [WEST, EAST, OFFICIAL])
    assert visible == [[], ["Товарищеский проспект"], ["41000"]], visible
    labels = page.evaluate("""map.queryRenderedFeatures({layers:['module-spb-bus:route-label']})
        .filter(f=>f.properties.stopId==='41000').map(f=>f.properties.label)""")
    assert labels == ["Товарищеский пр."], labels
    page.evaluate("moduleHost.setPreview('spb-bus', null)")
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")
    page.wait_for_function(both, arg=[WEST, EAST])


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
        elif url.startswith(PORTAL + "stop/byRoute?"):
            route.fulfill(json=LINE)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 390, "height": 844}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(8000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.route("**/*", intercept)
            page.goto(origin)
            wait_for_map(page)
            verify_platforms(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route stops OK: matched platform, visible opposite platform, normalized label and restoration")


if __name__ == "__main__":
    main()
