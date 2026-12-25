"""Live vehicles follow the selected transport journey without changing the user's preset."""
import argparse
from copy import deepcopy
from datetime import datetime, timezone
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import TimeoutError, expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import gesture
from test_navigation_browser import GEO, TRIPS, set_ends
from test_routing_browser import ROAD, assert_route_in_view


GROUP = ["bus:24", "bus:27", "bus:191"]
TRANSFER = ["trolley:5", "tram:24"]
PRESET = ["bus:71"]


def journeys():
    payload = deepcopy(TRIPS)
    # Split the trolley journey at its intermediate stop and continue by tram.
    journey = payload["result"][3]
    trolley = journey["stages"][1]
    tram = deepcopy(trolley)
    connection = {"longitude": 30.3255, "latitude": 59.8555}
    trolley.update(time=480, distance=1800, stops=trolley["stops"][:2], path=[trolley["path"][0], connection])
    tram.update(type="tram", routeNumber="24", routeID="2024", time=800, distance=2300,
                stops=tram["stops"][1:], path=[connection, tram["path"][-1]])
    journey["stages"].append(tram)
    journey["numTransfers"] = 1
    return payload


def vehicles():
    # OTP's routeID for bus 24 is 1024. In the position feed that ID belongs
    # to an unrelated bus. Other rows deliberately reuse numbers across modes.
    rows = [("bus", 24, 5024), ("bus", 27, 5027), ("bus", 191, 5191),
            ("trolley", 5, 6005), ("tram", 24, 7024), ("bus", 71, 5071),
            ("bus", 5, 5005), ("bus", 404, 1024), ("tram", 191, 7191)]
    now = datetime.now(timezone.utc).isoformat()
    return [{"VehicleId": 700 + i, "RouteId": route_id, "RouteShortName": str(number),
             "TransportType": kind, "RouteDirection": 0, "Direction": 45, "DateTime": now,
             "Location": {"Longitude": 30.322 + i % 3 * .003, "Latitude": 59.852 + i // 3 * .002}}
            for i, (kind, number, route_id) in enumerate(rows)]


PRESET_STATE = """() => {
    const {enabled, settings} = moduleHost.get('spb-live');
    return {enabled, settings, active:transportPresets.activeId(),
        saved:JSON.parse(localStorage.getItem('sloi-modules-state')).modules['spb-live'],
        presets:localStorage.getItem('sloi-transport-presets')};
}"""


def check_vehicles(page, expected, baseline, min_zoom=12):
    # Wait for both worker uploads and symbol placement. Stale symbols may
    # remain in the previous frame briefly after a preview is replaced.
    try:
        page.wait_for_function("""([expected, minZoom]) => {
            const state = journeyVehicles();
            if (map.isMoving() || state.zoom < minZoom) return false;
            if (!expected.length) return !state.sources && !state.layers && state.status === 'disabled';
            return state.status === 'ready' && state.source.join() === expected.join()
                && state.rendered.join() === expected.join() && state.icons.join() === expected.join();
        }""", arg=[sorted(expected), min_zoom])
    except TimeoutError as error:
        raise AssertionError((expected, page.evaluate("journeyVehicles()"))) from error
    assert page.evaluate(PRESET_STATE) == baseline, "Preview changed the user's transport settings"


def verify_overview(page, baseline):
    locator = page.locator(".routing-vehicle-locator")
    # Zoom around the visible map area. The center of the whole canvas can
    # fall under the sheet when the active trip has additional details.
    page.evaluate("""() => {
        map.jumpTo({zoom:9.4});
        const area = SloiMapCamera.panelViewport(map.getCanvas(), document.querySelector('#routing-panel'));
        map.panBy([0, map.project([30.325,59.852]).y - (area.top + area.bottom) / 2], {duration:0});
    }""")
    check_vehicles(page, GROUP, baseline, min_zoom=9)
    assert abs(page.evaluate("map.getZoom()") - 9.4) < .01
    expect(locator).to_be_hidden()

    # A symbol can still be rendered by MapLibre underneath the opaque sheet.
    page.evaluate("""() => {
        const y = map.project([30.325,59.852]).y;
        const panel = document.querySelector('#routing-panel').getBoundingClientRect();
        map.panBy([0, y - panel.top - 50], {duration:0});
    }""")
    check_vehicles(page, GROUP, baseline, min_zoom=9)
    expect(locator).to_be_visible()
    box = locator.bounding_box()
    assert box["y"] + box["height"] < page.locator("#routing-panel").bounding_box()["y"]
    page.locator(".routing-fit").tap()
    check_vehicles(page, GROUP, baseline)
    expect(locator).to_be_hidden()
    assert_route_in_view(page)


def verify_compact_locator(page, baseline):
    def resize(width, height):
        page.set_viewport_size({"width": width, "height": height})
        page.wait_for_function("""([w,h]) => map.getCanvas().clientWidth === w
            && map.getCanvas().clientHeight === h && !map.isMoving()""", arg=[width, height])
        # Let the route panel's resize handler finish its deferred fit first.
        page.evaluate("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))")

    resize(320, 568)
    check_vehicles(page, GROUP, baseline, min_zoom=8)
    page.evaluate("map.jumpTo({zoom:8.15,center:[30.32,59.94],pitch:0,bearing:0})")
    locator = page.locator(".routing-vehicle-locator")
    expect(locator).to_be_visible()
    number = locator.inner_text().strip()
    assert "bus:" + number in GROUP, number
    locator.tap()
    page.wait_for_function("!map.isMoving()")
    assert page.evaluate("map.getZoom()") >= 8, "Locating the bus zoomed below its layer's minimum"
    check_vehicles(page, GROUP, baseline, min_zoom=8)
    expect(locator).to_be_hidden()
    page.wait_for_function("""number => {
        const bus = map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']})
            .find(f => f.properties.route === number);
        if (!bus) return false;
        const p = map.project(bus.geometry.coordinates);
        const panel = document.querySelector('#routing-panel').getBoundingClientRect();
        const canvas = map.getCanvas().getBoundingClientRect();
        return p.x > 10 && p.x < canvas.width-10 && p.y > 10 && p.y+canvas.top < panel.top-10;
    }""", arg=number)
    page.evaluate("""() => {
        distances.set('spb-live',50);
        map.jumpTo({zoom:12.5,center:[30.33,59.874]});
    }""")
    expect(locator).to_be_visible()
    assert page.evaluate("distances.visible('spb-live')") is False
    number = locator.inner_text().strip()
    locator.tap()
    page.wait_for_function("""number => !map.isMoving() && distances.visible('spb-live')
        && map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']})
            .some(f => f.properties.route === number)""", arg=number)
    expect(locator).to_be_hidden()
    page.evaluate("distances.set('spb-live',0)")
    resize(390, 844)
    page.locator(".routing-fit").tap()
    check_vehicles(page, GROUP, baseline)
    assert_route_in_view(page)


def verify_locator(page, baseline, requests):
    locator = page.locator(".routing-vehicle-locator")
    expect(locator).to_be_hidden()
    page.evaluate("position(30.32,59.85)")
    page.wait_for_function("!map.isMoving() && map.getZoom() > 16")
    expect(page.locator(".guide-follow")).to_have_attribute("aria-pressed", "true")
    expect(locator).to_be_visible()
    expect(locator).to_have_text("191")
    assert not page.evaluate("map.getBounds().contains([30.328,59.852])")
    # Nearby vehicles should remain available even on the walking approach.
    east, north, west, south = map(float, parse_qs(urlsplit(requests[-1]).query)["bbox"][0].split(","))
    assert west < 30.328 < east and south < 59.852 < north
    assert east - west >= .145 and north - south >= .073, requests[-1]

    watch = page.evaluate("trace")
    locator.tap()
    check_vehicles(page, ["bus:191"], baseline)
    expect(locator).to_be_hidden()
    expect(page.locator(".guide-follow")).to_have_attribute("aria-pressed", "false")
    expect(page.locator(".route-guide")).to_be_visible()
    assert page.evaluate("routingUI.isGuiding()") and page.evaluate("trace") == watch
    page.wait_for_function("""() => {
        const pin = document.querySelector('.guide-position').getBoundingClientRect();
        const panel = document.querySelector('#routing-panel').getBoundingClientRect();
        const canvas = map.getCanvas().getBoundingClientRect();
        const bus = map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']})
            .find(f => f.properties.route === '191');
        if (!bus) return false;
        const point = map.project(bus.geometry.coordinates);
        const controls = [...document.querySelectorAll('.map-actions,.map-scale,.connection.is-visible,.maplibregl-ctrl-attrib')]
            .map(el => el.getBoundingClientRect()).filter(rect => rect.width && rect.height);
        const inside = (x,y) => x > canvas.left+10 && x < canvas.right-10
            && y > canvas.top+10 && y < panel.top-10
            && !controls.some(r => x >= r.left && x <= r.right && y >= r.top && y <= r.bottom);
        return inside(point.x+canvas.left,point.y+canvas.top)
            && inside(pin.left+pin.width/2,pin.top+pin.height/2);
    }""")
    # Tapping a vehicle during guidance only opens its time/heading, never
    # the full line viewer which would replace the current journey.
    x, y = page.evaluate("""() => {
        const point = map.project([30.328, 59.852]);
        const canvas = map.getCanvas().getBoundingClientRect();
        return [point.x+canvas.left, point.y+canvas.top];
    }""")
    page.touchscreen.tap(x, y)
    popup = page.locator(".vehicle-popup")
    expect(popup).to_contain_text("191 · Автобус")
    expect(popup).to_contain_text("Получено")
    expect(popup.locator(".popup-route")).to_have_count(0)
    assert page.evaluate("routingUI.isGuiding()") and page.evaluate("trace") == watch


def verify_editor_override(page, baseline):
    set_ends(page)
    expect(page.locator(".routing-option")).to_have_count(3)
    page.locator(".routing-close").tap()
    expect(page.locator(".routing-chip")).to_be_visible()
    check_vehicles(page, GROUP, baseline)

    page.locator("#transport-open").tap()
    page.locator("#transport-panel [data-transport-edit]").tap()
    page.locator("[data-create-transport-preset]").tap()
    form = page.locator(".transport-preset-form")
    form.get_by_label("Название набора", exact=True).fill("Вечерний автобус")
    form.get_by_label("Тип транспорта 1", exact=True).select_option("bus")
    form.get_by_label("Номер маршрута 1", exact=True).fill("71")
    # Differentiate the new set from the pre-existing preset for the same bus.
    form.get_by_label("Цвет маршрута 1", exact=True).fill("#3974d5")
    form.get_by_role("button", name="Сохранить", exact=True).tap()
    saved = page.locator("[data-edit-transport-preset]").filter(has_text="Вечерний автобус")
    expect(saved).to_be_visible()
    current = page.evaluate(PRESET_STATE)
    assert current["enabled"] and current["active"] == saved.get_attribute("data-edit-transport-preset")
    assert current["active"] != baseline["active"]
    page.locator("#settings-back").tap()
    page.locator("#settings-back").tap()
    expect(page.locator(".routing-chip")).to_be_visible()
    check_vehicles(page, PRESET, current)
    assert page.evaluate("map.getSource('module-spb-live:bus-source')._data.features[0].properties.color") == "#3974d5"
    page.locator(".routing-clear").tap()
    expect(page.locator(".routing-chip")).to_be_hidden()
    check_vehicles(page, PRESET, current)


def verify_journeys(page, requests):
    page.evaluate("""() => {
        window.journeyVehicles = () => {
            const ids = ['bus','tram','trolley'].map(t=>'module-spb-live:'+t);
            const keys = features => features.map(f=>f.properties.vehicleType+':'+f.properties.route).sort();
            const sources = ids.map(id=>map.getSource(id+'-source')).filter(Boolean);
            const layers = ids.map(id=>id+'-point').filter(id=>map.getLayer(id));
            const symbols = ids.map(id=>id+'-vehicle-icon').filter(id=>map.getLayer(id));
            return {status:moduleHost.get('spb-live').status, zoom:map.getZoom(),
                source:keys(sources.flatMap(s=>s._data.features)),
                rendered:layers.length ? keys(map.queryRenderedFeatures({layers})) : [],
                icons:symbols.length ? keys(map.queryRenderedFeatures({layers:symbols})) : [],
                sources:sources.length, layers:layers.length};
        };
        const routes = [{type:'bus',number:'71',color:'#8a357d'}];
        const preset = transportPresets.save({name:'Обычный автобус', routes});
        window.savedPresetId = preset.id;
        return moduleHost.configure('spb-live', {routes:JSON.stringify(routes)});
    }""")
    baseline = page.evaluate(PRESET_STATE)
    assert not baseline["enabled"] and not requests
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(3)
    expect(cards.first).to_contain_text("24, 27, 191")
    check_vehicles(page, GROUP, baseline)
    assert requests and page.evaluate("[gpsStarts, trace]") == [0, []]

    verify_overview(page, baseline)
    verify_compact_locator(page, baseline)
    cards.first.press("ArrowRight")
    expect(cards.nth(1)).to_have_attribute("aria-pressed", "true")
    check_vehicles(page, TRANSFER, baseline)
    cards.nth(1).tap()
    expect(page.locator(".route-guide")).to_be_visible()
    check_vehicles(page, TRANSFER, baseline)
    page.locator(".guide-back").tap()
    expect(cards.nth(1)).to_be_in_viewport(ratio=.99)
    rail = page.locator(".routing-options").bounding_box()
    y = rail["y"] + rail["height"] / 2
    gesture(page, page.context.new_cdp_session(page),
            [(rail["x"] + .9 * rail["width"], y)], [(rail["x"] + 10, y)])
    expect(cards.last).to_have_attribute("aria-pressed", "true")
    expect(cards.last).to_contain_text("15 мин")
    check_vehicles(page, [], baseline)
    before = len(requests)
    for mode in ["walk", "bicycle"]:
        page.locator(f'[data-mode="{mode}"]').tap()
        expect(cards).to_have_count(2)
        check_vehicles(page, [], baseline)
    assert len(requests) == before, "Non-transit plans requested vehicles"

    page.locator('[data-mode="transit"]').tap()
    expect(cards).to_have_count(3)
    check_vehicles(page, GROUP, baseline)
    cards.first.tap()
    runs = page.locator(".guide-run")
    expect(runs).to_have_count(3)
    expect(runs.first).to_have_attribute("aria-pressed", "true")
    check_vehicles(page, ["bus:24"], baseline)
    runs.last.tap()
    expect(page.locator(".guide-detail")).to_contain_text("Автобус 191")
    check_vehicles(page, ["bus:191"], baseline)
    verify_locator(page, baseline, requests)
    page.locator(".guide-back").tap()
    expect(page.locator(".vehicle-popup")).to_have_count(0)
    expect(cards.first).to_have_attribute("aria-pressed", "true")
    check_vehicles(page, GROUP, baseline)
    page.locator(".routing-close").tap()
    expect(page.locator(".routing-chip")).to_be_visible()
    check_vehicles(page, GROUP, baseline)
    page.locator(".routing-clear").tap()
    check_vehicles(page, [], baseline)

    # A previously enabled preset must come back without a manual layer toggle.
    page.evaluate("transportPresets.select(savedPresetId)")
    baseline = page.evaluate(PRESET_STATE)
    assert baseline["enabled"] and baseline["active"]
    check_vehicles(page, PRESET, baseline)
    set_ends(page)
    expect(cards).to_have_count(3)
    check_vehicles(page, GROUP, baseline)
    cards.first.tap()
    page.locator(".guide-stop").tap()
    check_vehicles(page, PRESET, baseline)
    verify_editor_override(page, baseline)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    requests, errors = [], []

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "/transit-api-otp/routes" in url:
            route.fulfill(json=journeys())
        elif "/api/visary/geometry/vehicle?" in url:
            requests.append(url)
            route.fulfill(json=vehicles())
        elif "routing.openstreetmap.de/" in url:
            route.fulfill(json=ROAD)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 390, "height": 844}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(15000)
            page.set_default_navigation_timeout(30000)
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            verify_journeys(page, requests)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Journey vehicles OK: overview, off-screen bus, typed routes, alternatives, guidance and preset restoration")


if __name__ == "__main__":
    main()
