"""Distance thresholds on live MapLibre layers, with local replies and real controls."""
import argparse
from datetime import datetime, timezone
from functools import partial
from http.server import ThreadingHTTPServer
import json
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_bookmark_editor_browser import fail_write
from test_browser import QuietHandler, open_advanced, open_extension, open_panel, wait_for_map
from test_route_stops_browser import GEO, LINE, OFFICIAL, PORTAL, journey

STORE = "sloi-layer-distances"
STOPS = "stop-names"
BUS = "module-spb-bus:route-line"
SIGNS = "module-spb-bus:route-point-icon"
LABELS = "module-spb-bus:route-label"
METRO = "module-spb-metro:stations-point-icon"
LIVE = "module-spb-live:bus-vehicle-icon"


def zoom(page, value, center=OFFICIAL):
    page.evaluate("([center,zoom])=>{map.jumpTo({center,zoom,bearing:0,pitch:0})}", [center, value])


def rendered(page, layer, visible=True):
    try:
        page.wait_for_function("""([layer, visible]) => map.getLayer(layer)
            && (map.queryRenderedFeatures({layers:[layer]}).length > 0) === visible""",
            arg=[layer, visible])
    except Exception as error:
        raise AssertionError(page.evaluate("""id=>({id,zoom:map.getZoom(),label:$('map-scale-label').innerText,
            visibility:map.getLayer(id)&&map.getLayoutProperty(id,'visibility'), min:map.getLayer(id)?.minzoom,
            state:moduleHost.list().map(m=>[m.id,m.status,m.error])})""", layer)) from error


def settings(page):
    # A saved range from the old stops module must have no effect on the
    # names' zoom threshold and must not remove another saved preference.
    page.evaluate("key=>appStorage.setItem(key, JSON.stringify({version:1,ranges:{'spb-stops':500,bookmarks:200}}))", STORE)
    page.reload()
    wait_for_map(page)
    zoom(page, 14)
    page.wait_for_function("moduleHost && map.getLayer('stop-names')")
    assert not page.evaluate("distances.supports('spb-stops') || moduleHost.entries.has('spb-stops')")
    rendered(page, STOPS, False)
    current = page.evaluate("map.getCenter().toArray()")
    open_panel(page, "settings")
    page.locator("#nav-distances").tap()
    panel = page.locator("#panel-distances")
    expect(panel).to_be_visible()
    assert panel.evaluate("p=>p.scrollWidth<=p.clientWidth")
    expect(panel.locator('[data-layer-distance="spb-stops"]')).to_have_count(0)
    options = {"spb-bus": "200", "spb-live": "5000", "spb-metro": "1000",
               "journey": "200", "bookmarks": "200"}
    for key, selected in options.items():
        control = panel.locator(f'[data-layer-distance="{key}"]')
        expect(control).to_have_value("200" if key == "bookmarks" else "0")
        control.select_option(selected)
    rendered(page, STOPS, False)
    assert page.evaluate("map.getCenter().toArray()") == current
    page.locator("#settings-back").tap()
    expect(page.locator("#nav-distances")).to_be_focused()
    detail = open_extension(page, "spb-bus", True)
    route_range = detail.locator('[data-layer-distance="spb-bus"]')
    expect(route_range).to_have_value("200")
    fail_write(page, STORE)
    route_range.select_option("100")
    expect(route_range).to_have_value("200")
    expect(detail.get_by_role("alert")).to_contain_text("Не удалось сохранить")
    route_range.select_option("0")
    rendered(page, STOPS, False)
    assert page.evaluate("id=>map.getLayer(id).minzoom", STOPS) == 15.5
    route_range.select_option("200")
    page.reload()
    wait_for_map(page)
    zoom(page, 14)
    rendered(page, STOPS, False)
    assert page.evaluate("ids=>ids.map(id=>distances.value(id))", list(options)) == list(map(int, options.values()))
    assert not page.evaluate("Object.hasOwn(JSON.parse(appStorage.getItem('sloi-layer-distances')).ranges,'spb-stops')")


def route_and_stops(page):
    result = page.evaluate("""moduleHost.setPreview("spb-bus",{enabled:true,settings:{
        route:"11",routeId:"1306",transportType:"bus",direction:1,stops:true,color:"#1a73f0"}})""")
    assert result["status"] == "ready", result
    rendered(page, BUS, False)
    rendered(page, SIGNS, False)
    rendered(page, STOPS, False)
    zoom(page, 14.5)
    rendered(page, BUS)
    rendered(page, SIGNS)
    rendered(page, LABELS)
    # The single line threshold controls the stops as well. In automatic
    # mode the marker and text retain their native zoom levels.
    page.evaluate("distances.set('spb-bus',0)")
    rendered(page, BUS)
    rendered(page, SIGNS, False)
    rendered(page, LABELS)
    assert page.evaluate("id=>map.getLayer(id).minzoom", LABELS) == 10
    assert page.evaluate("id=>map.getLayer(id).minzoom", SIGNS) == 15
    zoom(page, 15.25)
    rendered(page, SIGNS)
    rendered(page, LABELS)
    zoom(page, 16)
    rendered(page, SIGNS)
    rendered(page, LABELS)
    rendered(page, STOPS, False)
    page.evaluate("distances.set('spb-bus',200)")
    zoom(page, 12.5)
    for layer in [BUS, SIGNS, LABELS, STOPS]:
        rendered(page, layer, False)
    zoom(page, 16)
    rendered(page, SIGNS)
    page.evaluate("moduleHost.setPreview('spb-bus',null)")
    page.wait_for_function("!map.getSource('module-spb-bus:route-source')")
    rendered(page, STOPS)


def transport(page, requests):
    zoom(page, 11)
    page.evaluate("moduleHost.enable('spb-live')")
    rendered(page, LIVE)
    assert requests, "Farther-than-default transport needs the data as well as the icon"
    page.touchscreen.tap(*page.evaluate("p=>{const {x,y}=map.project(p);return [x,y]}", OFFICIAL))
    expect(page.locator(".vehicle-popup")).to_be_visible()
    zoom(page, 9)
    rendered(page, LIVE, False)
    expect(page.locator(".vehicle-popup")).to_have_count(0)
    page.wait_for_function("!map.getSource('module-spb-live:bus-source')._data.features.length")
    before = len(requests)
    zoom(page, 11)
    rendered(page, LIVE)
    assert len(requests) > before
    page.evaluate("moduleHost.disable('spb-live')")
    center = [30.3284, 59.934]
    zoom(page, 11, center)
    page.evaluate("moduleHost.enable('spb-metro')")
    rendered(page, "module-spb-metro:lines-line", False)
    rendered(page, METRO, False)
    zoom(page, 13, center)
    rendered(page, "module-spb-metro:lines-line")
    rendered(page, METRO)
    zoom(page, 16, center)
    rendered(page, METRO, False)
    assert page.evaluate("map.getLayer('module-spb-metro:entrances-point-icon').minzoom") == 15
    page.evaluate("moduleHost.disable('spb-metro')")


def personal_route(page):
    zoom(page, 14)
    page.evaluate("""() => {
        savedPlaces.save({name:"Цель",role:"favorite",latitude:59.9086438, longitude:30.49034});
        routingUI.openSaved({from:{name:"А",latitude:59.9086,longitude:30.488},
            to:{name:"Б",latitude:59.912,longitude:30.493},mode:"transit"});
    }""")
    page.locator(".routing-option").first.wait_for()
    page.wait_for_function("!map.isMoving()")
    zoom(page, 14)
    rendered(page, "route-plan-line", False)
    rendered(page, "bookmark-pins", False)
    expect(page.locator(".routing-draft-marker:visible")).to_have_count(0)
    expect(page.locator(".routing-option").first).to_be_visible()
    zoom(page, 15)
    rendered(page, "route-plan-line")
    rendered(page, "bookmark-pins")
    expect(page.locator(".routing-draft-marker:visible")).to_have_count(2)
    page.evaluate("routingUI.clear();routingUI.close()")
    zoom(page, 14)
    rendered(page, "bookmark-pins", False)
    detail = open_extension(page, "bookmarks", True)
    detail.locator("[data-layer-distance]").select_option("-1")
    rendered(page, "bookmark-pins")
    # A manual overview may need to go beyond the cutoff. It lasts until
    # the next move and must not override the persisted range.
    page.evaluate("savedPlaces.save({name:'Парк',role:'favorite',latitude:59.93,longitude:30.34})")
    detail.locator("[data-layer-distance]").select_option("100")
    detail.locator(".bookmark-fit").tap()
    page.wait_for_function("!map.isMoving() && map.getZoom()<14")
    rendered(page, "bookmark-pins")
    assert page.evaluate("distances.value('bookmarks')") == 100
    zoom(page, 13)
    rendered(page, "bookmark-pins", False)
    zoom(page, 16)
    rendered(page, "bookmark-pins")


def imported_layer(page):
    open_advanced(page)
    data = {"type": "Feature", "properties": {"name": "Пешком"},
            "geometry": {"type": "LineString", "coordinates": [[30.32, 59.92], [30.38, 59.97]]}}
    page.locator("#layer-file").set_input_files({
        "name": "Путь.geojson", "mimeType": "application/json", "buffer": json.dumps(data).encode()})
    page.wait_for_function("customLayers.size === 1 && !importBusy")
    layer = page.evaluate("[...customLayers.keys()][0]")
    detail = open_extension(page, layer, True)
    detail.locator("[data-layer-distance]").select_option("100")
    page.reload()
    wait_for_map(page)
    page.wait_for_function("libraryLoaded && customLayers.size === 1")
    zoom(page, 13, [30.32, 59.92])
    rendered(page, layer + "-line", False)
    detail = open_extension(page, layer, True)
    expect(detail.locator("[data-layer-distance]")).to_have_value("100")
    detail.get_by_role("button", name="Показать слой Путь на карте").click()
    page.wait_for_function("!map.isMoving()")
    rendered(page, layer + "-line")
    zoom(page, 13, [30.32, 59.92])
    rendered(page, layer + "-line", False)
    zoom(page, 16, [30.32, 59.92])
    rendered(page, layer + "-line")
    open_extension(page, layer, True).get_by_role("button", name="Удалить слой Путь").click()
    page.wait_for_function("customLayers.size === 0")
    assert page.evaluate("id=>distances.value(id)", layer) == 0


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    requests, errors = [], []

    def handle(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "/transit-api-otp/routes" in url:
            route.fulfill(json=journey())
        elif url.startswith(PORTAL + "stop/byRoute?"):
            route.fulfill(json=LINE)
        elif url.startswith(PORTAL + "geometry/vehicle?"):
            requests.append(url)
            route.fulfill(json=[{"VehicleId": 9, "RouteId": 1306, "RouteShortName": "11",
                "TransportType": "bus", "Direction": 45, "DateTime": datetime.now(timezone.utc).isoformat(),
                "Location": {"Longitude": OFFICIAL[0], "Latitude": OFFICIAL[1]}}])
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 320, "height": 700}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(12000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.route("**/*", handle)
            page.add_init_script(GEO)
            page.goto(origin)
            wait_for_map(page)
            settings(page)
            route_and_stops(page)
            transport(page, requests)
            personal_route(page)
            imported_layer(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Distance controls OK: removed stop preference, line and stop thresholds, names, vehicles, metro, trip, bookmarks and GeoJSON")


if __name__ == "__main__":
    main()
