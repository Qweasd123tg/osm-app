"""Only selected routes have stop signs, with text-only labels for the ordinary map."""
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


def wait_for_names(page):
    page.wait_for_function("""() => map.getLayer('stop-names')
        && map.queryRenderedFeatures({layers:['stop-names']})
            .some(f => f.properties.name === 'Товарищеский проспект')""")


def wait_for_hidden_names(page):
    page.wait_for_function("""!map.getLayer('stop-names')
        || !map.queryRenderedFeatures({layers:['stop-names']}).length""")


def verify_platforms(page):
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16.5,pitch:0,bearing:0})")
    wait_for_names(page)
    assert page.evaluate("""() => {
        const layers = map.getStyle().layers.filter(layer => layer.source === 'stop-names');
        return !moduleHost.entries.has('spb-stops')
            && !map.getStyle().layers.some(layer => layer.id.startsWith('module-spb-stops:'))
            && layers.length === 1 && layers[0].type === 'symbol' && !layers[0].layout['icon-image'];
    }"""), "The ordinary map only owns a text layer for surface stops"

    assert page.evaluate("transportUI.openRoute({type:'bus',number:'11',id:'1306'})")
    page.wait_for_function("""map.getSource('module-spb-bus:route-source')
        && moduleHost.get('spb-bus').status === 'ready' && !map.isMoving()""")
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16.5,pitch:0,bearing:0})")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']})
        .some(f=>f.properties.stopId==='41000')""")
    wait_for_hidden_names(page)
    # The selected route uses its official platform. Neither nearby OSM
    # platform can contribute a sign to its source.
    visible = page.evaluate("""points => {
        const icons = map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']});
        return points.map(point => icons.filter(f =>
            map.project(f.geometry.coordinates).dist(map.project(point)) < 3)
            .map(f => f.properties.stopId));
    }""", [WEST, EAST, OFFICIAL])
    assert visible == [[], [], ["41000"]], visible
    assert not page.evaluate("map.queryRenderedFeatures({layers:['module-spb-bus:route-point']}).length")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-bus:route-label']})
        .some(f=>f.properties.stopId==='41000' && f.properties.label==='Товарищеский пр.')""")
    page.locator("[data-route-close]").tap()
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")
    wait_for_names(page)


def verify_preview(page):
    endpoints = page.locator(".transport-route-endpoint")
    overview = "map.jumpTo({center:[30.4904,59.9103],zoom:14,pitch:0,bearing:0})"
    assert page.evaluate("transportUI.openRoute({type:'tram',number:'44',id:'9001'})")
    page.wait_for_function("!map.isMoving()")
    page.evaluate(overview)
    assert endpoints.count() == 2 and endpoints.first.is_visible()
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16.5,pitch:0,bearing:0})")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-bus:route-point-icon']})
        .some(f=>f.properties.stopId==='41000' && f.properties.transportType==='tram')""")
    wait_for_hidden_names(page)

    assert page.evaluate("transportUI.openRoute({type:'bus',number:'11',id:'1306'})")
    page.wait_for_function("!map.isMoving()")
    page.evaluate(overview)
    page.wait_for_function("map.queryRenderedFeatures({layers:['module-spb-bus:route-line']}).length > 0")
    assert endpoints.count() == 0, "Bus previews must not show oversized endpoint badges"
    page.locator('[data-route-stop="41000"]').tap()
    page.locator(".transport-route-stop-pin.has-symbol svg").wait_for()
    page.locator("[data-route-close]").tap()
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")


METRO_POINTS = [("Ладожская", [30.4424369, 59.9315257]),
                ("Проспект Большевиков", [30.4640063, 59.9210336]),
                ("Улица Дыбенко", [30.481764, 59.9090092])]


def journey(metro=False):
    points = METRO_POINTS if metro else [
        ("Начальная", [30.488, 59.9086]), ("Товарищеский пр.", OFFICIAL),
        ("Без знака", [30.491, 59.9092]), ("Конечная", [30.493, 59.912])]
    return {"success": True, "result": [{"sumTime": 720, "sumDistance": 1100, "numTransfers": 0,
        "stages": [{"type": "subway" if metro else "bus", "routeNumber": "4" if metro else "11",
                    "time": 720, "distance": 1100,
                    "stops": [{"stopName": name, "stopLongitude": x, "stopLatitude": y}
                              for name, (x, y) in points],
                    "path": [{"longitude": x, "latitude": y} for _, (x, y) in points]}]}]}


def verify_no_redundant_ring_checks(page):
    checks = page.evaluate("""async () => {
        const query = map.queryRenderedFeatures;
        let calls = 0;
        map.queryRenderedFeatures = function(...args) {
            if (args[0]?.layers?.some(id => id === 'route-plan-stops' ||
                id === 'route-plan-metro-stops')) calls++;
            return query.apply(this, args);
        };
        try {
            for (let frame = 0; frame < 20; frame++) {
                map.fire('styledata', {});
                map.triggerRepaint();
                await new Promise(resolve => map.once('render', resolve));
            }
            return calls;
        } finally {
            map.queryRenderedFeatures = query;
        }
    }""")
    assert checks == 0, f"{checks} redundant journey stop queries during 20 style updates"


def verify_ring_visibility(page, rings):
    # Stand in for a competing sign on the same platform. Visibility and
    # zoom changes must reveal the journey ring without leaving stale state.
    page.evaluate("""point => {
        map.addSource('module-spb-bus:route-source', {type:'geojson', data:{
            type:'FeatureCollection', features:[{type:'Feature',
                properties:{kind:'stop',name:'Товарищеский пр.',transportType:'bus'},
                geometry:{type:'Point',coordinates:point}}]
        }});
        map.addLayer({id:'module-spb-bus:route-point-icon',type:'circle',
            source:'module-spb-bus:route-source',paint:{'circle-radius':4}});
    }""", OFFICIAL)
    covered = """() => map.queryRenderedFeatures({layers:['route-plan-stops']})
        .some(f => f.properties.name.includes('Товарищеский') && f.state.covered)"""
    page.wait_for_function(covered)
    page.evaluate("map.setLayoutProperty('module-spb-bus:route-point-icon','visibility','none')")
    page.wait_for_function(rings)
    verify_no_redundant_ring_checks(page)
    page.evaluate("map.setLayoutProperty('module-spb-bus:route-point-icon','visibility','visible')")
    page.wait_for_function(covered)
    page.evaluate("map.setLayerZoomRange('module-spb-bus:route-point-icon',18,24)")
    page.wait_for_function(rings)
    verify_no_redundant_ring_checks(page)
    page.evaluate("map.setLayerZoomRange('module-spb-bus:route-point-icon',0,24)")
    page.wait_for_function(covered)
    page.evaluate("""() => {
        map.removeLayer('module-spb-bus:route-point-icon');
        map.removeSource('module-spb-bus:route-source');
    }""")
    page.wait_for_function(rings)
    verify_no_redundant_ring_checks(page)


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
    rings = """() => {
        const stops = map.queryRenderedFeatures({layers:['route-plan-stops']});
        const sign = stops.find(f=>f.properties.name.includes('Товарищеский'));
        const other = stops.find(f=>f.properties.name === 'Без знака');
        return sign && other && !sign.state.covered && !other.state.covered;
    }"""
    page.wait_for_function(rings)
    wait_for_hidden_names(page)
    verify_no_redundant_ring_checks(page)
    verify_ring_visibility(page, rings)
    # Changing the camera and theme must preserve the planned stops and
    # keep the unrelated text labels hidden.
    page.evaluate("map.jumpTo({center:[30.4906,59.9089],zoom:17,pitch:20,bearing:11})")
    page.wait_for_function(rings)
    wait_for_hidden_names(page)
    page.emulate_media(color_scheme="dark")
    page.wait_for_function("document.documentElement.dataset.theme === 'dark'")
    page.wait_for_function(rings)
    wait_for_hidden_names(page)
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
    page.evaluate("routingUI.close(); routingUI.clear()")
    page.wait_for_function("""!map.getSource('route-plan-source')
        || map.getSource('route-plan-source')._data.features.length === 0""")
    page.evaluate("map.jumpTo({center:[30.4911,59.9087],zoom:16.5,pitch:0,bearing:0})")
    wait_for_names(page)


def verify_metro_rings(page):
    page.evaluate("distances.set('journey',0); moduleHost.enable('spb-metro')")
    page.wait_for_function("moduleHost.get('spb-metro').status === 'ready'")
    page.locator("#route-open").tap()
    page.evaluate("""points => {
        const place = ([name, [longitude, latitude]]) => ({name, longitude, latitude});
        routingUI.openForPlace(place(points[0]), 'from');
        routingUI.openForPlace(place(points.at(-1)), 'to');
    }""", METRO_POINTS)
    page.locator(".routing-option").first.wait_for()
    page.wait_for_function("!map.isMoving()")
    page.evaluate("point => map.jumpTo({center:point,zoom:13,pitch:0,bearing:0})", METRO_POINTS[1][1])
    station = """() => map.queryRenderedFeatures({layers:['route-plan-metro-stops']})
        .find(f => f.properties.name === 'Проспект Большевиков')"""
    page.wait_for_function(f"Boolean(({station})()?.state?.covered)")
    page.evaluate("map.jumpTo({zoom:9.25})")
    page.wait_for_function(f"Boolean(({station})() && !({station})().state?.covered)")
    verify_no_redundant_ring_checks(page)
    page.evaluate("map.jumpTo({zoom:13})")
    page.wait_for_function(f"Boolean(({station})()?.state?.covered)")
    page.evaluate("moduleHost.disable('spb-metro')")
    page.wait_for_function(f"Boolean(({station})() && !({station})().state?.covered)")
    verify_no_redundant_ring_checks(page)
    page.evaluate("moduleHost.enable('spb-metro')")
    page.wait_for_function(f"Boolean(({station})()?.state?.covered)")
    page.evaluate("moduleHost.disable('spb-metro'); routingUI.close(); routingUI.clear()")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []
    metro_fixture = False

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "/transit-api-otp/routes" in url:
            route.fulfill(json=journey(metro_fixture))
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
            metro_fixture = True
            verify_metro_rings(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Route stops OK: bus and tram endpoints, platform signs, labels, journey rings, metro collisions, theme and focus")


if __name__ == "__main__":
    main()
