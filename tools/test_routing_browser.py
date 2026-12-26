"""Route planning UI with real app/MapLibre and synthetic provider responses; no live network."""
import argparse
from copy import deepcopy
from datetime import datetime, timezone
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import urlparse, parse_qs
from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import camera, gesture


ROAD = {"code": "Ok", "routes": [{"duration": 615, "distance": 1500,
    "geometry": {"type": "LineString", "coordinates": [[30.32, 59.85], [30.335, 59.855], [30.33, 59.86]]}},
    {"duration": 780, "distance": 1800, "geometry": {"type": "LineString", "coordinates": [[30.32, 59.85], [30.36, 59.879], [30.33, 59.86]]}}]}
TRANSIT = {"success": True, "result": [{"sumTime": 1200, "sumDistance": 4200, "numTransfers": 0, "startTime": "2026-11-18T10:00:00", "endTime": "2026-11-18T10:20:00", "stages": [
    {"type": "walk", "time": 120, "distance": 100, "path": [{"longitude": 30.32, "latitude": 59.85}, {"longitude": 30.312, "latitude": 59.845}, {"longitude": 30.321, "latitude": 59.851}]},
    {"type": "bus", "routeNumber": "26", "time": 1080, "distance": 4100,
     "stops": [{"stopName": "Начальная", "stopLongitude": 30.321, "stopLatitude": 59.851},
               {"stopName": "Промежуточная", "stopLongitude": 30.3255, "stopLatitude": 59.8555},
               {"stopName": "Конечная", "stopLongitude": 30.33, "stopLatitude": 59.86}],
     "path": [{"longitude": 30.321, "latitude": 59.851}, {"longitude": 30.33, "latitude": 59.86}]}]}]}
TRANSFER = deepcopy(TRANSIT["result"][0])
TRANSFER["stages"].append({**deepcopy(TRANSFER["stages"][1]), "type": "subway", "routeNumber": "2"})
TRANSFER["sumTime"] = 1500
# Deliberately wrong API metadata: actual second boarding must still be caught.
TRANSFER["numTransfers"] = 0
TRANSIT["result"].append(TRANSFER)


def assert_route_in_view(page):
    page.wait_for_function("!map.isMoving()")
    view = page.evaluate("""() => {
      const canvas=map.getCanvas().getBoundingClientRect();
      const panel=document.querySelector('#routing-panel').getBoundingClientRect();
      const controls=[...document.querySelectorAll('.bottom-nav,.connection.is-visible,.map-actions,.map-scale')]
        .map(node=>node.getBoundingClientRect()).filter(box=>box.width&&box.height);
      const outside=[];
      for(const feature of map.getSource('route-plan-source')._data.features) {
        if(feature.properties.kind==='stop') continue;
        const points=feature.geometry.type==='LineString'?feature.geometry.coordinates:[feature.geometry.coordinates];
        for(const location of points) {
          const point=map.project(location), x=point.x+canvas.left, y=point.y+canvas.top;
          if(x<canvas.left+2 || x>canvas.right-2 || y<canvas.top+2 || y>panel.top-2 ||
            controls.some(box=>x>=box.left&&x<=box.right&&y>=box.top&&y<=box.bottom)) outside.push({location,x,y});
        }
      }
      return {outside,panelTop:panel.top,canvasHeight:canvas.height};
    }""")
    assert not view["outside"], view


def assert_vehicle_layer_order(page):
    order = page.evaluate("map.getStyle().layers.map(layer=>layer.id)")
    route_lines = [order.index(f"route-plan-{layer}") for layer in ["casing", "line", "walk"]]
    vehicles = [
        order.index(f"module-spb-live:{kind}-{layer}")
        for kind in ["bus", "tram", "trolley"]
        for layer in ["point", "vehicle-icon", "label"]
    ]
    assert max(route_lines) < min(vehicles), "Every route line must be under the vehicles and their numbers"
    for label in ["base-dark:highway_name_other", "base-light:highway-name-major"]:
        assert max(route_lines) < order.index(label) < min(vehicles)
    assert max(route_lines) < order.index("route-plan-metro-stops") < min(vehicles)
    assert max(route_lines) < order.index("route-plan-metro-labels") < min(vehicles)
    assert max(vehicles) < order.index("route-plan-stops") < order.index("route-plan-endpoints") < order.index("selected-location")
    assert page.evaluate("""() => {
      const id = 'route-plan-endpoints';
      return map.getLayer(id).type === 'symbol' && map.getLayoutProperty(id, 'text-ignore-placement') === false
        && map.getLayoutProperty(id, 'text-padding') >= 10;
    }"""), "Station names must avoid both endpoint badges"


def assert_cards_visible(page):
    visible = page.locator(".routing-options").evaluate("""rail => {
      const clip=rail.getBoundingClientRect(), form=rail.closest('form').getBoundingClientRect();
      const card=rail.querySelector('.routing-option'), box=card.getBoundingClientRect();
      const inside=(rect,outer)=>rect.top>=outer.top-.1 && rect.bottom<=outer.bottom+.1;
      const modes=document.querySelector('.routing-modes').getBoundingClientRect();
      return {viewport:[innerWidth,innerHeight],form:{top:form.top,bottom:form.bottom,height:form.height},modesBox:{top:modes.top,bottom:modes.bottom,height:modes.height},railHeight:clip.height,cardHeight:box.height,inside:inside(box,clip),inForm:inside(box,form),
        children:[...card.querySelectorAll('.routing-option-top,.routing-option-meta,.routing-option-legs')].every(node=>{
          const rect=node.getBoundingClientRect();return inside(rect,clip) && inside(rect,form);
        }),modes:inside(modes,form),
        endpoints:[...document.querySelectorAll('.routing-field')].every(node=>inside(node.getBoundingClientRect(),form))};
    }""")
    assert all(visible[key] for key in ["inside", "inForm", "children", "modes", "endpoints"]), visible


def wait_for_pending_route(page, pending):
    # The UI shows "Строю маршрут…" before the intercepted fetch arrives.
    for _ in range(100):
        if pending:
            return
        page.wait_for_timeout(50)
    raise AssertionError("No routing request reached the delayed provider")


TRANSPORT_MODES = ("bus", "tram", "trolley", "subway")


def transit_query(url):
    return parse_qs(urlparse(url).query)


def wait_for_route_alternatives(page):
    """All intercepted route fixtures answer immediately unless a test holds them."""
    page.wait_for_function("document.querySelector('.routing-options')?.getAttribute('aria-busy') !== 'true'")


def assert_transit_requests(urls, types=TRANSPORT_MODES):
    """One combined plan and the independent single-type queries share one trip."""
    queries = [transit_query(url) for url in urls]
    assert queries and queries[0]["transports"] == [",".join(types)], queries
    expected = sorted(types) if len(types) > 1 else []
    assert sorted(query["transports"][0] for query in queries[1:]) == expected, queries
    common = ("fromLat", "fromLon", "toLat", "toLon", "startTime")
    assert all(
        all(query.get(field) == queries[0].get(field) for field in common)
        for query in queries
    ), queries


def assert_place_inputs(page, requested, pending, block, editor_screenshot):
    page.evaluate("""() => {
      const saved = [
        {id:'h',name:'Дом',address:'Варшавская улица, 71',role:'home',longitude:30.32,latitude:59.85},
        {id:'w',name:'Работа',address:'Московский проспект, 185',role:'work',longitude:30.34,latitude:59.86},
        {id:'f',name:'Библиотека',address:'Невский проспект, 20',role:'favorite',longitude:30.33,latitude:59.87},
      ];
      window.routeAvailability = [];
      window.routingTestUI = SloiRoutingUI.install({
        map, getCurrentPosition, getDestination: () => selectedPlace,
        searchPlaces: queryPlaceSuggestions, getSavedPlaces: () => saved.map(value=>({...value})),
        placeProviders: [{moduleId:'test-local-stops', search: async query => query.startsWith('Мо') ? [
          {kind:'metro_station',name:'Московская',display_name:'Московская, линия 2',longitude:30.33,latitude:59.86},
        ] : []}],
        onRouteChange: value => routeAvailability.push(value),
      });
    }""")
    start, end = page.locator("#routing-from"), page.locator("#routing-to")
    gps_before = page.evaluate("locationCalls")
    assert page.evaluate("routingTestUI.openForPlace({name:'Нет координат',longitude:'',latitude:59.86})") is False
    assert not page.evaluate("routingTestUI.isActive()")
    assert page.evaluate("""() => {
        const ok=routingTestUI.openForPlace({name:'Парк',longitude:30.33,latitude:59.86});
        document.querySelector('#routing-from').focus();
        return ok;
    }""") is True
    assert start.get_attribute("placeholder") == "Моё место" and end.input_value() == "Парк"
    assert page.evaluate("locationCalls") == gps_before

    # WebView's adjustResize cuts the layout viewport above the Android IME.
    page.set_viewport_size({"width": 320, "height": 345})
    start.tap()
    expect(page.locator(".routing-suggestion")).to_have_count(3)
    visible = page.evaluate("""() => {
      const box = selector => document.querySelector(selector).getBoundingClientRect().toJSON();
      return { panel: box('#routing-panel'), form: box('.routing-form'), list: box('.routing-suggestions'),
        last: box('.routing-suggestion:last-child'), viewportHeight: innerHeight, focused: document.activeElement.id };
    }""")
    if editor_screenshot:
        page.locator("#routing-panel").evaluate("node=>Promise.all(node.getAnimations().map(a=>a.finished))")
        page.screenshot(path=editor_screenshot)
    assert visible["panel"]["bottom"] <= visible["viewportHeight"], visible
    assert visible["list"]["top"] >= visible["form"]["top"] - .1, visible
    assert visible["last"]["bottom"] <= min(visible["list"]["bottom"], visible["form"]["bottom"]) + .1, visible
    expect(page.locator(".routing-controls")).to_be_hidden()
    page.keyboard.press("ArrowDown")
    assert start.get_attribute("aria-activedescendant") == "routing-match-0"
    page.keyboard.press("Enter")
    assert start.input_value() == "Дом" and end.input_value() == "Парк"
    expect(page.locator(".routing-controls")).to_be_visible()
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(2)
    assert page.evaluate("locationCalls") == gps_before
    page.set_viewport_size({"width": 390, "height": 844})

    page.locator(".routing-swap").click()
    assert start.input_value() == "Парк" and end.input_value() == "Дом"
    expect(cards).to_have_count(2)
    reverse_requests = len(requested)
    page.locator(".routing-swap").click()
    expect(cards).to_have_count(2)
    assert len(requested) == reverse_requests, "Returning to the original direction should reuse both options"
    end.fill("Мос")
    expect(page.locator(".routing-suggestion strong").first).to_have_text("Работа")
    local_metro = page.get_by_role("option", name="Московская линия 2", exact=True)
    local_metro.wait_for()
    assert local_metro.locator("svg path").first.get_attribute("d") == page.evaluate("SloiRouteSymbols.create('subway').querySelector('path').getAttribute('d')")
    local_metro.tap()
    assert start.input_value() == "Дом" and end.input_value() == "Московская"
    expect(cards).to_have_count(2)

    # An external action replacing A with B must keep the requested A and
    # clear B. Clearing A in the inverse operation falls back to optional GPS.
    assert page.evaluate("routingTestUI.openForPlace({name:'Московская',longitude:30.33,latitude:59.86}, 'from')")
    assert start.input_value() == "Московская" and end.input_value() == ""
    assert page.locator(".routing-draft-marker").count() == 1
    assert page.evaluate("routeAvailability.splice(0)") == [True, False] * 4
    requests_before = len(requested)
    page.evaluate("window.locationFailure=1")
    assert page.evaluate("routingTestUI.openForPlace({name:'Московская',longitude:30.33,latitude:59.86})")
    assert start.input_value() == "Моё место" and end.input_value() == "Московская"
    assert page.locator(".routing-draft-marker").count() == 1
    expect(page.locator(".routing-status")).to_contain_text("Разрешите приложению доступ")
    assert page.locator(".routing-submit").inner_text() == "Повторить"
    assert start.get_attribute("aria-invalid") == "true"
    assert len(requested) == requests_before and page.evaluate("locationCalls") == gps_before + 1
    page.evaluate("window.locationFailure=0")
    block["value"] = True
    # Same label but a different entrance. The first Дом → Московская
    # result is already cached and must not answer this request.
    page.evaluate("routingTestUI.openForPlace({name:'Дом',longitude:30.3209,latitude:59.85}, 'from')")
    expect(start).not_to_have_attribute("aria-invalid", "true")
    page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
    wait_for_pending_route(page, pending)
    page.set_viewport_size({"width": 320, "height": 568})
    for route in pending:
        route.fulfill(json=ROAD)
    pending.clear()
    block["value"] = False
    expect(page.locator(".routing-option")).to_have_count(2)
    assert_route_in_view(page)
    page.set_viewport_size({"width": 390, "height": 844})
    assert page.evaluate("locationCalls") == gps_before + 1
    assert page.evaluate("routeAvailability") == [True]

    old_geometry = page.evaluate("JSON.stringify(map.getSource('route-plan-source')._data)")
    block["value"] = True
    page.locator(".routing-submit").click()
    page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
    wait_for_pending_route(page, pending)
    for route in pending:
        route.fulfill(status=503, body="")
    pending.clear()
    expect(page.locator(".routing-submit")).to_have_text("Повторить")
    assert page.evaluate("JSON.stringify(map.getSource('route-plan-source')._data)") == old_geometry
    assert page.locator(".routing-option").count() == 2

    # Editing an endpoint from the place card invalidates in-flight
    # refreshes and the old line, independently of the selected map pin.
    page.locator(".routing-submit").click()
    page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
    wait_for_pending_route(page, pending)
    page.evaluate("selectedPlace={name:'Устаревший маркер',longitude:31,latitude:60}")
    assert page.evaluate("routingTestUI.openForPlace({name:'Работа',longitude:30.34,latitude:59.86}, 'from')")
    for route in pending:
        try:
            route.fulfill(json=ROAD)
        except Exception:
            pass
    pending.clear()
    assert page.evaluate("routeAvailability") == [True, False]
    assert page.locator(".routing-option").count() == 0
    assert start.input_value() == "Работа" and end.input_value() == "Московская"
    page.locator(".routing-close").click()
    block["value"] = False
    assert not page.evaluate("routingTestUI.isActive()")
    page.evaluate("routingTestUI.open()")
    assert end.input_value() == "Московская"
    page.evaluate("routingTestUI.dispose()")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--screenshot")
    parser.add_argument("--editor-screenshot")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors, requested, pending = [], [], []
    block = {"value": False}
    transit_reply = {"value": TRANSIT}
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            device = {**playwright.devices["Pixel 7"], "viewport": {"width": 390, "height": 844}}
            context = browser.new_context(**device)
            context.add_init_script("""(() => {
              window.locationCalls=0;
              Object.defineProperty(navigator,'geolocation',{configurable:true,value:{getCurrentPosition(resolve,reject){
                locationCalls++;queueMicrotask(() => window.locationFailure ? reject({code:window.locationFailure})
                  : resolve({coords:{longitude:30.32,latitude:59.85}}));
              }}});
            })()""")
            def handle(route):
                url = route.request.url
                if url.startswith(origin): route.continue_()
                elif "routing.openstreetmap.de/" in url or "/transit-api-otp/routes" in url:
                    requested.append(url)
                    if block["value"]: pending.append(route)
                    else: route.fulfill(json=transit_reply["value"] if "/transit-api-otp/routes" in url else ROAD)
                elif "photon.komoot.io/api/" in url:
                    from urllib.parse import urlparse, parse_qs
                    query = parse_qs(urlparse(url).query)["q"][0]
                    route.fulfill(json={"features":[{"type":"Feature","geometry":{"type":"Point","coordinates":[30.34,59.87]},"properties":{"name":query+" выбран","city":"Петербург"}}]})
                elif "/api/visary/geometry/vehicle?" in url:
                    route.fulfill(json=[{
                        "VehicleId": 26, "RouteId": 1, "RouteShortName": "26", "TransportType": "bus", "Direction": 90,
                        "Location": {"Longitude": 30.3275, "Latitude": 59.8525},
                        "DateTime": datetime.now(timezone.utc).isoformat(),
                    }])
                else: route.abort()
            context.route("**/*", handle)
            page = context.new_page(); page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin); wait_for_map(page)
            page.evaluate("""() => {
              selectedPlace={name:'Конечная',longitude:30.33,latitude:59.86};
              window.routingTestUI=routingUI;
              map.jumpTo({center:[30.325,59.855],zoom:15,pitch:37,bearing:20,padding:{top:12,right:8,bottom:40,left:4}});
            }""")
            # The route's first render must stack below vehicles already on the map.
            page.evaluate("moduleHost.enable('spb-live')")
            page.wait_for_function("map.getSource('module-spb-live:bus-source')._data.features.length > 0")
            pin = page.evaluate("selectedPlace")
            original_padding = page.evaluate("map.getPadding()")
            page.locator("#route-open").click()
            page.locator("#routing-panel").evaluate("element=>Promise.all(element.getAnimations().map(animation=>animation.finished))")
            assert page.locator("#routing-to").input_value() == "Конечная"
            assert page.evaluate("routingTestUI.isOpen()")
            assert not page.locator("#map").evaluate("node=>node.inert"), "Routing is a nonmodal map workspace"
            assert page.locator(".routing-modes button svg[aria-hidden=true]").count() == 3
            assert page.locator('[data-mode="transit"] svg path').get_attribute('d') == page.evaluate("SloiRouteSymbols.create('bus').querySelector('path').getAttribute('d')")
            assert page.locator(".routing-parameters").is_hidden()
            rect = page.locator("#routing-panel").bounding_box()
            page.locator(".routing-option").first.wait_for()
            assert page.evaluate("locationCalls") == 1, "A selected map destination is enough for a preview"
            assert page.locator(".routing-option").count() == 2
            assert "11 мин" in page.locator(".routing-option").first.inner_text()
            assert "routed-foot" in requested[-1]
            assert_route_in_view(page)
            assert abs(page.evaluate("map.getPitch()") - 37) < .01
            assert abs(page.evaluate("map.getBearing()") - 20) < .01
            assert page.evaluate("map.getPadding()") == original_padding
            assert page.evaluate("selectedPlace") == pin
            assert page.locator("#routing-panel").bounding_box() == rect, "Results must not move or resize the panel"
            page.wait_for_function("map.queryRenderedFeatures({layers:['route-plan-line']}).some(f=>f.properties.kind==='walk'&&f.properties.routeColor==='#23b34b')")
            assert_vehicle_layer_order(page)
            assert page.evaluate("map.getStyle().sources['route-plan-source'].tolerance") == 0
            assert page.evaluate("map.getSource('route-plan-source').maxzoom") == 19
            # Recreating vehicle layers while the route is active must preserve the order.
            page.evaluate("moduleHost.disable('spb-live')")
            assert not page.evaluate("map.getLayer('module-spb-live:bus-point') !== undefined")
            page.evaluate("moduleHost.enable('spb-live')")
            page.wait_for_function("map.getSource('module-spb-live:bus-source')._data.features.length > 0")
            assert_vehicle_layer_order(page)
            page.evaluate("moduleHost.disable('spb-live')")
            assert page.evaluate("map.queryRenderedFeatures({layers:['route-plan-walk']}).length") == 0
            assert page.evaluate("map.getPaintProperty('route-plan-line','line-dasharray')") is None
            rail = page.locator(".routing-options")
            assert rail.evaluate("node=>node.scrollWidth>node.clientWidth")
            cards = page.locator(".routing-option")
            first, second = cards.nth(0).bounding_box(), cards.nth(1).bounding_box()
            assert first["y"] == second["y"]
            assert first["width"] == second["width"] == rail.bounding_box()["width"]
            assert second["x"] >= first["x"] + first["width"], "Adjacent alternatives must not peek through"
            card_camera = camera(page)
            request_count = len(requested)
            cards.nth(1).click()
            assert page.locator(".route-guide").is_visible() and page.locator(".routing-form").is_hidden()
            assert cards.nth(1).get_attribute("aria-pressed") == "true"
            assert cards.nth(0).get_attribute("aria-pressed") == "false"
            assert page.evaluate("map.getSource('route-plan-source')._data.features[0].geometry.coordinates[1]") == [30.36, 59.879]
            assert_route_in_view(page)
            assert camera(page)["zoom"] < card_camera["zoom"], "Fit the wider detour, including its middle point"
            assert abs(page.evaluate("map.getPitch()") - 37) < .01
            assert abs(page.evaluate("map.getBearing()") - 20) < .01
            cdp = context.new_cdp_session(page)
            before_pan = camera(page)
            gesture(page, cdp, [(120, 170)], [(187, 201)])
            manual_camera = camera(page)
            assert manual_camera["center"] != before_pan["center"]
            page.wait_for_timeout(500)
            assert camera(page) == manual_camera, "A manual pan must never trigger another route fit"
            assert len(requested) == request_count, "Switching an alternative uses its current geometry without an HTTP request"
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator(".routing-form").is_visible()
            page.locator(".routing-close").click()
            assert page.locator("#routing-panel").is_hidden()
            assert page.locator(".routing-chip").is_visible()
            assert not page.locator("#map").evaluate("element=>element.inert")
            page.locator(".routing-resume").click()
            page.locator('[data-mode="bicycle"]').click()
            page.wait_for_function("document.querySelector('.routing-submit').disabled===false")
            assert "routed-bike" in requested[-1]
            page.wait_for_function("map.queryRenderedFeatures({layers:['route-plan-line']}).some(f=>f.properties.kind==='bicycle'&&f.properties.routeColor==='#168a85')")
            assert page.evaluate("map.getPaintProperty('route-plan-line','line-color')") == ['get', 'routeColor']
            transit_start = len(requested)
            page.locator('[data-mode="transit"]').click()
            page.locator(".routing-option").first.wait_for()
            wait_for_route_alternatives(page)
            assert_transit_requests(requested[transit_start:])
            assert_route_in_view(page)
            assert page.get_by_text("Поездка по шагам", exact=True).count() == 0
            assert_cards_visible(page)
            assert page.evaluate("map.getLayer('route-plan-stops').minzoom") == 15
            assert page.evaluate("map.getSource('route-plan-source')._data.features.find(f=>f.properties.kind==='stop').geometry.coordinates") == [30.321, 59.851]
            assert page.locator(".routing-option").count() == 2
            page.wait_for_function("map.queryRenderedFeatures({layers:['route-plan-walk']}).some(f=>f.properties.walkConnector&&f.properties.routeColor==='#23b34b')")
            assert page.evaluate("map.getPaintProperty('route-plan-walk','line-dasharray')") == [1, 1.4]
            assert page.evaluate("""() => {
              const segments = map.queryRenderedFeatures({layers:['route-plan-line','route-plan-casing']});
              return segments.length > 0 && segments.every(f=>f.properties.transportType==='bus'&&f.properties.routeColor==='#1a73f0');
            }""")
            badge_colors = page.locator('.routing-option').first.locator('.routing-leg-badge svg').evaluate_all("nodes=>nodes.map(n=>getComputedStyle(n).color)")
            assert badge_colors == ['rgb(35, 179, 75)', 'rgb(26, 115, 240)']
            assert "Без пересадок" in page.locator(".routing-option").first.inner_text()
            assert "1 пересадка" in page.locator(".routing-option").nth(1).inner_text()
            assert "К 10:20" in page.locator(".routing-option").first.inner_text()
            assert page.locator(".routing-option").nth(1).locator(".routing-leg-badge svg").count() == 3
            assert page.locator(".routing-option").nth(1).locator(".routing-leg-badge").last.evaluate(
                "n=>n.style.getPropertyValue('--route-color')") == page.evaluate("SloiMetro.lines[1].color")
            page.locator(".routing-option").first.click()
            assert page.locator(".routing-stop").count() == 0
            page.locator(".guide-cue").click()
            assert "Автобус 26" in page.locator(".routing-steps").inner_text()
            assert "Начальная → Конечная" in page.locator(".routing-steps").inner_text()
            page.locator(".routing-stop-list > summary").click()
            rows = page.locator(".routing-stop")
            expect(rows).to_have_text(["Начальная", "Промежуточная", "Конечная"])
            rows.nth(1).click()
            page.wait_for_function("!map.isMoving() && map.getZoom() >= 16")
            assert rows.nth(1).get_attribute("aria-pressed") == "true"
            stop_pin = page.locator(".routing-stop-pin").bounding_box()
            assert stop_pin["y"] > 0 and stop_pin["y"] < page.locator("#routing-panel").bounding_box()["y"]
            page.locator(".guide-fit").click()
            assert_route_in_view(page)
            assert not page.locator(".routing-stop-pin").count()
            assert rows.nth(1).get_attribute("aria-pressed") == "false"
            page.locator(".guide-back").click()
            page.locator(".routing-form").evaluate("node=>{node.scrollTop=0}")
            # Cards must be visible in full, not merely present under a clipped
            # grid row. Keep this geometric check alongside the screenshot.
            assert_cards_visible(page)
            geometry_failures = []
            for width, height in [(320, 740), (320, 568), (411, 683)]:
                page.set_viewport_size({"width": width, "height": height})
                try: assert_cards_visible(page)
                except AssertionError as failure: geometry_failures.append(failure.args[0])
                if (width, height) == (320, 568):
                    page.emulate_media(reduced_motion="reduce")
                    page.evaluate("map.jumpTo({pitch:55,bearing:43});document.querySelector('.routing-option').click()")
                    assert not page.evaluate("map.isMoving()"), "Reduced motion should fit without animation"
                    assert_route_in_view(page)
                    page.locator(".guide-back").click()
                    page.emulate_media(reduced_motion="no-preference")
            page.set_viewport_size({"width": 390, "height": 844})
            assert_cards_visible(page)
            assert not geometry_failures, geometry_failures
            if args.screenshot:
                page.wait_for_function("!map.isMoving()")
                page.locator("#routing-panel").evaluate("node=>Promise.all(node.getAnimations().map(a=>a.finished))")
                page.screenshot(path=args.screenshot)
            page.locator(".routing-parameters > summary").click()
            assert page.locator(".routing-now").get_attribute("aria-pressed") == "true"
            page.locator("#routing-departure").fill("07:40")
            assert "07:40" in page.locator(".routing-parameters > summary").inner_text()
            assert page.locator(".routing-now").get_attribute("aria-pressed") == "false"
            assert page.locator('.routing-transport-options input:checked').count() == 4
            assert page.locator('.routing-transport-type svg').count() == 4
            assert page.locator('.routing-transport-type:has(#routing-transport-subway) svg path').get_attribute('d') == page.evaluate("SloiRouteSymbols.create('subway').querySelector('path').getAttribute('d')")
            page.locator("#routing-direct-only").check()
            page.locator(".routing-option").wait_for()
            wait_for_route_alternatives(page)
            assert "T07:40:" in transit_query(requested[-1])["startTime"][0]
            assert page.locator(".routing-option").count() == 1
            assert_cards_visible(page)
            # On a tall phone revealing the controls must not push the
            # origin out of view, even if the disclosure animation finished
            # after the result arrived.
            assert page.locator(".routing-form").evaluate(
                "form => form.scrollHeight <= form.clientHeight + 1")
            assert page.locator(".routing-option").get_attribute("aria-pressed") == "true"
            assert "Без пересадок" in page.locator(".routing-option").inner_text()
            assert page.locator(".routing-parameters").evaluate("e=>e.open"), "A response must not collapse filters being edited"
            assert "maxTransfers" not in requested[-1], "Do not send an unverified generic OTP parameter to the city wrapper"
            page.locator('[data-mode="walk"]').click()
            assert page.locator(".routing-parameters").is_hidden()
            # A provider result with a real transfer is never presented as direct.
            transit_reply["value"] = {"success": True, "result": [TRANSFER]}
            page.locator('[data-mode="transit"]').click()
            assert page.locator("#routing-direct-only").is_checked()
            page.wait_for_function("document.querySelector('.routing-submit').disabled===false")
            assert "нет маршрута без пересадок" in page.locator(".routing-status").inner_text()
            assert page.locator(".routing-option").count() == 0
            assert page.evaluate("map.getSource('route-plan-source')._data.features.length") == 0
            transit_reply["value"] = TRANSIT
            page.locator(".routing-parameters > summary").click()
            page.locator(".routing-now").click()
            assert page.locator("#routing-departure").input_value() == ""
            assert page.locator(".routing-parameters > summary").inner_text() == "Фильтры"
            page.locator("#routing-direct-only").uncheck()

            # Vehicle choices are sent using the official transports argument;
            # even a server fixture returning a mixed journey cannot bypass them.
            request_start = len(requested)
            page.evaluate("""() => {
              for (const kind of ['tram', 'trolley', 'subway']) document.getElementById('routing-transport-' + kind).click();
            }""")
            assert page.locator('#routing-from').input_value() == 'Моё место'
            page.locator('.routing-option').wait_for()
            wait_for_route_alternatives(page)
            assert page.locator('.routing-option').count() == 1
            # The previous combined search may already have populated the bus-only cache.
            if requested[request_start:]:
                assert_transit_requests(requested[request_start:], ("bus",))
            assert page.evaluate("map.getSource('route-plan-source')._data.features.filter(f=>f.geometry.type==='LineString').every(f=>f.properties.kind==='walk'||f.properties.transportType==='bus')")
            page.locator('.routing-close').click(); page.locator('.routing-resume').click()
            assert page.locator('#routing-transport-bus').is_checked()
            assert not page.locator('#routing-transport-subway').is_checked()
            page.locator('[data-mode="walk"]').click(); page.locator('[data-mode="transit"]').click()
            assert not page.locator('#routing-transport-subway').is_checked()
            page.locator('.routing-option').wait_for()
            wait_for_route_alternatives(page)
            page.locator(".routing-parameters > summary").click()
            prior_requests, prior_gps = len(requested), page.evaluate('locationCalls')
            page.locator('#routing-transport-bus').uncheck()
            assert 'хотя бы один вид транспорта' in page.locator('.routing-status').inner_text()
            page.wait_for_timeout(400)
            assert len(requested) == prior_requests and page.evaluate('locationCalls') == prior_gps
            block["value"] = True
            page.evaluate("""() => {
              for (const kind of ['bus', 'tram', 'trolley', 'subway']) {
                const checkbox = document.getElementById('routing-transport-' + kind);
                if (!checkbox.checked) checkbox.click();
              }
            }""")

            # The exposed map remains interactive during planning. A late route
            # may draw its line but must not reclaim a manually moved camera.
            page.wait_for_function("document.querySelector('.routing-cancel').hidden===false")
            page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
            assert page.locator(".routing-cancel").is_visible()
            page.locator(".routing-parameters > summary").click()
            page.wait_for_function("!document.querySelector('.routing-parameters').open")
            wait_for_pending_route(page, pending)
            assert len(pending) == 1, [route.request.url for route in pending]
            assert transit_query(pending[0].request.url)["transports"] == [",".join(TRANSPORT_MODES)]
            cdp = context.new_cdp_session(page)
            before_pan = camera(page)
            gesture(page, cdp, [(120, 180)], [(220, 205)])
            manually_moved = camera(page)
            assert manually_moved["center"] != before_pan["center"]
            for route in pending:
                route.fulfill(json=TRANSIT)
            pending.clear(); block["value"] = False
            page.locator(".routing-option").first.wait_for()
            wait_for_route_alternatives(page)
            assert camera(page) == manually_moved

            page.locator(".routing-option").nth(1).click()
            page.locator(".guide-back").click()
            page.wait_for_function("!map.isMoving()")
            old_route_data = page.evaluate("JSON.stringify(map.getSource('route-plan-source')._data)")
            block["value"] = True
            page.locator(".routing-submit").click()
            page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
            wait_for_pending_route(page, pending)
            camera_before_close = camera(page)
            page.locator(".routing-close").click()
            for route in pending:
                try: route.fulfill(json=TRANSIT)
                except Exception: pass
            pending.clear(); block["value"] = False
            page.wait_for_timeout(500)
            assert not page.evaluate("routingTestUI.isOpen()")
            assert page.evaluate("routingTestUI.isActive()")
            assert page.locator(".routing-option").nth(1).get_attribute("aria-pressed") == "true"
            assert page.evaluate("JSON.stringify(map.getSource('route-plan-source')._data)") == old_route_data
            assert camera(page) == camera_before_close, "A late response cannot move a closed route panel's map"
            page.locator(".routing-resume").click()
            assert page.locator(".routing-option").nth(1).get_attribute("aria-pressed") == "true"

            # Editing an endpoint invalidates its coordinates until a live suggestion is selected.
            page.locator("#routing-to").fill("Новая")
            block["value"] = True
            page.get_by_role("option", name="Новая выбран Петербург", exact=True).click()
            assert page.locator("#routing-to").input_value() == "Новая выбран"
            page.wait_for_function("document.querySelector('.routing-cancel').hidden===false")
            page.wait_for_function("document.querySelector('.routing-status').textContent==='Строю маршрут…'")
            wait_for_pending_route(page, pending)
            page.locator(".routing-parameters > summary").click()
            block["value"] = False
            page.locator("#routing-direct-only").check()
            assert page.locator(".routing-submit").is_disabled()
            assert page.locator(".routing-cancel").is_visible()
            for route in pending:
                try: route.fulfill(json=TRANSIT)
                except Exception: pass
            pending.clear()
            assert page.locator(".routing-option").count() == 0, "Preference changes invalidate in-flight itineraries"
            page.locator(".routing-option").wait_for()
            wait_for_route_alternatives(page)
            assert page.locator(".routing-option").count() == 1
            prior_requests = len(requested)
            assert page.evaluate("SloiApp.closeTransientUi()") is True
            assert page.evaluate("routingTestUI.isOpen()")
            page.wait_for_function("!document.querySelector('.routing-parameters').open")
            assert page.locator("#routing-direct-only").is_checked()
            assert page.locator(".routing-option").count() == 1
            assert page.evaluate("SloiApp.closeTransientUi()") is True
            assert not page.evaluate("routingTestUI.isOpen()")
            assert page.evaluate("SloiApp.closeTransientUi()") is False
            page.locator(".routing-resume").click()
            assert page.locator("#routing-to").input_value() == "Новая выбран", "Reopening keeps the route endpoint instead of restoring the old map pin"
            assert page.locator("#routing-direct-only").is_checked()
            assert len(requested) == prior_requests, "Back and reopening must reuse the completed search"

            # A genuinely new map selection replaces the endpoint and clears
            # the previous route, rather than relabelling its old cards/line.
            origin_text = page.locator("#routing-from").input_value()
            previous_requests = len(requested)
            block["value"] = True
            page.locator(".routing-close").click()
            page.evaluate("selectedPlace={name:'Новый пункт карты',longitude:30.4,latitude:59.91}")
            page.locator("#route-open").click()
            assert page.locator("#routing-to").input_value() == "Новый пункт карты"
            assert page.locator("#routing-from").input_value() == origin_text
            assert page.locator("#routing-direct-only").is_checked()
            assert page.locator(".routing-option").count() == 0
            assert page.evaluate("map.getSource('route-plan-source')._data.features.length") == 0
            assert page.locator(".routing-chip").is_hidden()
            wait_for_pending_route(page, pending)
            assert len(requested) > previous_requests
            page.wait_for_function("document.querySelector('.routing-cancel').hidden===false")
            page.locator(".routing-cancel").click()
            assert page.locator(".routing-submit").is_enabled()
            assert page.locator(".routing-cancel").is_hidden()
            for route in pending:
                route.fulfill(json=TRANSIT)
            pending.clear()
            assert page.locator(".routing-option").count() == 0
            # Cancellation keeps the draft. Retrying restores a selected route
            # and its compact map chip before explicit removal.
            block["value"] = False
            page.locator(".routing-submit").click(); page.locator(".routing-option").wait_for()
            page.locator(".routing-close").click(); page.locator(".routing-clear").click()
            assert page.locator(".routing-chip").is_hidden()
            assert page.evaluate("map.getSource('route-plan-source')._data.features.length") == 0
            for width, height in [(320, 568), (780, 360)]:
                page.set_viewport_size({"width": width, "height": height}); page.evaluate("routingTestUI.open()")
                page.locator("#routing-panel").evaluate("element=>Promise.all(element.getAnimations().map(animation=>animation.finished))")
                box = page.locator("#routing-panel").bounding_box()
                assert box["x"] >= 0 and box["y"] >= 0
                assert box["x"] + box["width"] <= width
                assert box["y"] + box["height"] <= height
                assert page.locator("#routing-panel").evaluate("element=>element.scrollWidth===element.clientWidth")
                page.locator(".routing-close").click()
            # Confirmed draft endpoints remain visible while picking the next
            # point. Optional reverse names may change labels, never coordinates.
            page.set_viewport_size({"width": 390, "height": 844})
            page.evaluate("""() => {
              window.previousPlaceNames=window.SloiPlaceNames;window.pendingPlaceNames=[];
              window.SloiPlaceNames={resolve(point,{signal}){return new Promise(resolve=>pendingPlaceNames.push({point,signal,resolve}))}};
              map.jumpTo({center:[30.325,59.855],zoom:16,pitch:0,bearing:0});routingTestUI.open();
            }""")
            page.locator('[aria-label="Выбрать начало на карте"]').click()
            start = page.evaluate("(()=>{const c=map.getCanvas(),p=map.unproject([c.clientWidth/2,c.clientHeight/2]);return [p.lng,p.lat]})()")
            page.locator('.routing-picker-confirm').click()
            assert page.locator('#routing-from').input_value() == 'Точка на карте'
            assert page.locator('.routing-draft-marker[data-endpoint=from]').count() == 1
            page.locator('[aria-label="Выбрать конец на карте"]').click()
            assert page.locator('.routing-draft-marker[data-endpoint=from]').is_visible()
            marker_point = page.locator('.routing-draft-marker[data-endpoint=from]').evaluate("""(element,point)=>{
              const box=element.getBoundingClientRect(),expected=map.project(point);
              return [box.x+box.width/2-expected.x,box.y+box.height/2-expected.y];
            }""", start)
            assert all(abs(delta)<1 for delta in marker_point), marker_point
            cdp = context.new_cdp_session(page)
            gesture(page, cdp, [(120, 180)], [(190, 205)])
            end = page.evaluate("(()=>{const c=map.getCanvas(),p=map.unproject([c.clientWidth/2,c.clientHeight/2]);return [p.lng,p.lat]})()")
            page.locator('.routing-picker-confirm').click()
            assert start != end
            assert page.locator('.routing-draft-marker').count() == 2
            page.evaluate("pendingPlaceNames[0].resolve({name:'Невский проспект 12',latitude:1,longitude:2})")
            page.wait_for_function("document.querySelector('#routing-from').value==='Невский проспект 12'")
            page.locator('[aria-label="Выбрать конец на карте"]').click()
            page.locator('.routing-picker-confirm').click()
            assert page.evaluate('pendingPlaceNames[1].signal.aborted')
            page.evaluate("pendingPlaceNames[1].resolve({name:'Устаревшее название'})")
            page.wait_for_timeout(20)
            assert page.locator('#routing-to').input_value() == 'Точка на карте'
            page.evaluate("pendingPlaceNames[2].resolve({name:'Московский проспект 185'})")
            page.wait_for_function("document.querySelector('#routing-to').value==='Московский проспект 185'")
            page.locator('[aria-label="Выбрать конец на карте"]').click()
            page.keyboard.press('Escape')
            assert page.locator('#routing-to').input_value() == 'Московский проспект 185'
            assert page.locator('.routing-draft-marker').count() == 2
            before_gps = page.evaluate('locationCalls')
            page.locator('[data-mode="walk"]').click()
            page.locator('.routing-option').first.wait_for()
            sent = parse_qs(urlparse(requested[-1]).query) if '/transit-api-otp/' in requested[-1] else None
            path = urlparse(requested[-1]).path.split('/')[-1]
            route_points = [[float(value) for value in point.split(',')] for point in path.split(';')]
            for actual, expected in zip(route_points, [start, end]):
                assert all(abs(a-b)<1e-8 for a,b in zip(actual,expected)), (route_points,start,end)
            assert page.evaluate('locationCalls') == before_gps
            page.wait_for_function('!map.isMoving()')
            page.locator('[aria-label="Выбрать начало на карте"]').click()
            # Close before the plan resolves. An already completed plan keeps
            # its markers on the map, as verified by the chip tests above.
            block["value"] = True
            page.locator('.routing-picker-confirm').click()
            assert page.locator('#routing-from').input_value() == 'Точка на карте'
            wait_for_pending_route(page, pending)
            page.locator('.routing-close').click()
            block["value"] = False
            for route in pending:
                route.fulfill(json=ROAD)
            pending.clear()
            assert page.evaluate('pendingPlaceNames[3].signal.aborted')
            page.evaluate("pendingPlaceNames[3].resolve({name:'Ответ после закрытия'})")
            page.wait_for_timeout(20)
            assert page.locator('#routing-from').input_value() == 'Точка на карте'
            assert page.locator('.routing-draft-marker').count() == 0
            assert page.locator('.routing-chip').is_hidden()
            page.evaluate('window.SloiPlaceNames=previousPlaceNames')
            page.evaluate("routingTestUI.dispose()")
            assert page.locator("#routing-panel").count() == 0
            assert not page.evaluate("Boolean(map.getSource('route-plan-source'))")
            assert_place_inputs(page, requested, pending, block, args.editor_screenshot)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown(); server.server_close()
    print("Routing browser OK: transport filters and cards, route fit and manual pan, draft points, saved places and local metro search, narrow IME-size layout, GPS recovery, and reopen/cancel guards")


if __name__ == "__main__": main()
