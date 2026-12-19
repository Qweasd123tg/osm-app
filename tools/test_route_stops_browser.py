"""MapLibre must replace just the matching OSM platform while a line is shown."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_stop_routes_browser import PORTAL
from test_navigation_browser import GEO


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
TRAM_LINE = dict(LINE, RouteId=9001, Number="44", TransportType="tram")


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
    assert not page.evaluate("map.queryRenderedFeatures({layers:['module-spb-stops:stops-point']}).length")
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
    assert not page.evaluate("map.queryRenderedFeatures({layers:['module-spb-bus:route-point']}).length")
    labels = page.evaluate("""map.queryRenderedFeatures({layers:['module-spb-bus:route-label']})
        .filter(f=>f.properties.stopId==='41000').map(f=>f.properties.label)""")
    assert labels == ["Товарищеский пр."], labels
    page.evaluate("moduleHost.setPreview('spb-bus', null)")
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")
    page.wait_for_function(both, arg=[WEST, EAST])


def verify_preview(page):
    endpoints = page.locator(".transport-route-endpoint")
    overview = "map.jumpTo({center:[30.4904,59.9103],zoom:14,pitch:0,bearing:0})"
    assert page.evaluate("transportUI.openRoute({type:'tram',number:'44',id:'9001'})")
    page.wait_for_function("!map.isMoving()")
    page.evaluate(overview)
    assert endpoints.count() == 2 and endpoints.first.is_visible()

    assert page.evaluate("transportUI.openRoute({type:'bus',number:'11',id:'1306'})")
    page.wait_for_function("!map.isMoving()")
    page.evaluate(overview)
    page.wait_for_function("map.queryRenderedFeatures({layers:['module-spb-bus:route-line']}).length > 0")
    assert endpoints.count() == 0, "Bus previews must not show oversized endpoint badges"
    page.locator('[data-route-stop="41000"]').tap()
    page.locator(".transport-route-stop-pin.has-symbol svg").wait_for()
    page.locator("[data-route-close]").tap()
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")


def journey():
    points = [("Начальная", [30.488, 59.9086]), ("Товарищеский пр.", OFFICIAL),
              ("Без знака", [30.491, 59.9092]), ("Конечная", [30.493, 59.912])]
    return {"success": True, "result": [{"sumTime": 720, "sumDistance": 1100, "numTransfers": 0,
        "stages": [{"type": "bus", "routeNumber": "11", "time": 720, "distance": 1100,
                    "stops": [{"stopName": name, "stopLongitude": x, "stopLatitude": y}
                              for name, (x, y) in points],
                    "path": [{"longitude": x, "latitude": y} for _, (x, y) in points]}]}]}


def verify_journey(page):
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    page.evaluate("""() => {
        routingUI.openForPlace({name:'Начальная',longitude:30.488,latitude:59.9086}, 'from');
        routingUI.openForPlace({name:'Конечная',longitude:30.493,latitude:59.912}, 'to');
    }""")
    page.locator(".routing-option").first.wait_for()
    page.wait_for_function("!map.isMoving()")
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16,pitch:0,bearing:0})")
    rings = """expected => {
        const stops = map.queryRenderedFeatures({layers:['route-plan-stops']});
        const sign = stops.find(f=>f.properties.name.includes('Товарищеский'));
        const other = stops.find(f=>f.properties.name === 'Без знака');
        return sign && other && !!sign.state.covered === expected && !other.state.covered;
    }"""
    page.wait_for_function(rings, arg=True)
    # At z17 the same platform's city coordinates fall outside its OSM
    # icon. The name/position match must prevent a second marker here too.
    page.evaluate("map.jumpTo({center:[30.4906,59.9089],zoom:17,pitch:20,bearing:11})")
    page.wait_for_function(rings, arg=True)
    page.evaluate("moduleHost.disable('spb-stops')")
    page.wait_for_function(rings, arg=False)
    page.evaluate("moduleHost.enable('spb-stops')")
    page.wait_for_function(rings, arg=True)
    page.emulate_media(color_scheme="dark")
    page.wait_for_function("""document.documentElement.dataset.theme === 'dark'
        && map.queryRenderedFeatures({layers:['module-spb-stops:stops-point-icon']})
            .some(f => f.properties.labelColor === '#aac3d6')""")
    page.wait_for_function(rings, arg=True)
    assert not page.evaluate("map.queryRenderedFeatures({layers:['module-spb-stops:stops-point']}).length")
    page.locator(".routing-option").first.tap()
    page.locator(".guide-cue").tap()
    page.locator(".routing-stop-list > summary").tap()
    page.evaluate("""() => {
        map.jumpTo({zoom:16});
        distances.set('journey',50);
    }""")
    page.wait_for_function("map.getLayoutProperty('route-plan-stops','visibility') === 'none'")
    page.locator(".routing-stop").nth(1).tap()
    pin = page.locator(".routing-stop-pin.has-symbol")
    expect(pin).to_be_visible()
    page.wait_for_function("!map.isMoving() && map.getZoom() === 16")
    assert page.evaluate("map.getLayoutProperty('route-plan-stops','visibility')") == "none"
    page.evaluate("distances.set('journey',100)")
    expect(pin).to_be_visible()
    page.evaluate("distances.set('journey',50)")
    expect(pin).to_be_visible()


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
        elif "/transit-api-otp/routes" in url:
            route.fulfill(json=journey())
        elif url.startswith(PORTAL + "stop/byRoute?"):
            route.fulfill(json=TRAM_LINE if url.endswith("routeId=9001") else LINE)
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
            page.add_init_script(GEO)
            page.goto(origin)
            wait_for_map(page)
            verify_platforms(page)
            verify_preview(page)
            verify_journey(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route stops OK: bus and tram endpoints, platform signs, labels, journey fallback, theme switch and focused stop")


if __name__ == "__main__":
    main()
