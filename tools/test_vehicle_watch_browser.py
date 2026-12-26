"""Exercise vehicle selection, the Android message contract and scheduled wait display."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta, timezone
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO, set_ends
from test_offline_streets_browser import drag
from test_route_stops_browser import LINE
from test_routing_browser import TRANSIT


BRIDGE = """window.watchMessages = [];
window.VehicleWatchHost = {postMessage(json) {
  const value = JSON.parse(json);
  watchMessages.push(value);
  const detail = value.action === 'start' ? {active:true,watch:value.watch} : {active:false};
  queueMicrotask(() => dispatchEvent(new CustomEvent('sloi-vehicle-watch',{detail})));
}};"""


def swipe_panel(page, cdp, panel):
    grip = panel.locator(".transport-grip")
    expect(grip).to_be_visible()
    # Start on the final grip position, after the compositor presents the
    # panel. A fast tap can return before the click handler has expanded it.
    panel.evaluate("""async el => {
        await Promise.all(el.getAnimations().map(a => a.finished));
        await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
    }""")
    drag(page, cdp, "#" + panel.get_attribute("id") + " .transport-grip", 110)


def route_camera_settled(page, route):
    route.evaluate("""async el => {
        await Promise.allSettled(el.getAnimations().map(a => a.finished));
        await new Promise(done => requestAnimationFrame(() => requestAnimationFrame(done)));
    }""")
    page.wait_for_function("!map.isMoving()")


def verify_route_overlays(page, route):
    direction = route.locator('[data-route-direction="2"]')
    direction.tap()
    expect(direction).to_have_attribute("aria-pressed", "true")
    page.wait_for_function("""moduleHost.get('spb-bus').status === 'ready'
        && map.getSource('module-spb-bus:route-source') && !map.isMoving()""")
    route_camera_settled(page, route)
    page.evaluate("""() => {
        window.savedRouteSource = map.getSource('module-spb-bus:route-source');
        window.savedRouteSession = moduleHost.entries.get('spb-bus').session;
        window.savedRouteGeometry = JSON.stringify(savedRouteSource._data);
        window.savedRouteStops = document.querySelector('.transport-route-stops').textContent;
        window.routeCamera = () => [...map.getCenter().toArray(), map.getZoom(), map.getPitch(), map.getBearing()];
        window.savedRouteCamera = routeCamera();
        window.routeCameraMoves = [];
        window.recordRouteCamera = () => routeCameraMoves.push(routeCamera());
        map.on('move', recordRouteCamera);
    }""")

    def same_route():
        expect(route).to_be_visible()
        expect(route.locator(".transport-route-summary")).to_have_attribute("aria-expanded", "true")
        expect(direction).to_have_attribute("aria-pressed", "true")
        assert page.evaluate("""() => savedRouteSource === map.getSource('module-spb-bus:route-source')
            && savedRouteSession === moduleHost.entries.get('spb-bus').session
            && savedRouteGeometry === JSON.stringify(savedRouteSource._data)
            && savedRouteStops === document.querySelector('.transport-route-stops').textContent
            && !document.getElementById('transport-route-panel').inert""")

    try:
        page.evaluate("openSettingsPage('settings')")
        expect(page.locator("#settings-page")).to_be_visible()
        page.locator("#settings-back").tap()
        expect(page.locator("#settings-page")).to_be_hidden()
        same_route()

        page.evaluate("openSettingsPage('settings')")
        expect(page.locator("#settings-page")).to_be_visible()
        page.keyboard.press("Escape")
        expect(page.locator("#settings-page")).to_be_hidden()
        same_route()

        page.locator("#layers-button").tap()
        expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "false")
        assert page.evaluate("SloiApp.closeTransientUi()")
        expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "true")
        same_route()

        page.locator("#layers-button").tap()
        page.locator("#nav-settings").tap()
        expect(page.locator("#settings-page")).to_be_visible()
        assert page.evaluate("SloiApp.closeTransientUi()")
        expect(page.locator("#settings-page")).to_be_hidden()
        if page.locator("#layers-sheet").get_attribute("aria-hidden") == "false":
            page.keyboard.press("Escape")
            expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "true")
        same_route()
        route_camera_settled(page, route)
        assert page.evaluate("""() => !map.isMoving()
            && routeCamera().every((value, axis) => Math.abs(value - savedRouteCamera[axis]) < 1e-8)
            && routeCameraMoves.length === 0"""), page.evaluate("routeCameraMoves")
    finally:
        page.evaluate("map.off('move', recordRouteCamera)")


def verify_route_swipe_camera(page, cdp, route):
    summary = route.locator(".transport-route-summary")
    # Focus a stop immediately before dragging, so the route still has an
    # automatic camera target that would otherwise be reapplied on collapse.
    page.evaluate("map.jumpTo({pitch:25,bearing:25})")
    route.locator(".transport-route-stop").first.tap()
    route_camera_settled(page, route)
    page.evaluate("""() => {
        savedRouteCamera = routeCamera();
        routeCameraMoves = [];
        map.on('move', recordRouteCamera);
    }""")
    try:
        swipe_panel(page, cdp, route)
        expect(summary).to_have_attribute("aria-expanded", "false")
        route_camera_settled(page, route)
        assert page.evaluate("""() => !map.isMoving()
            && routeCamera().every((value, axis) => Math.abs(value - savedRouteCamera[axis]) < 1e-8)
            && routeCameraMoves.length === 0"""), page.evaluate("routeCameraMoves")
        summary.tap()
        expect(summary).to_have_attribute("aria-expanded", "true")
        route_camera_settled(page, route)
        assert page.evaluate("""() => !map.isMoving()
            && routeCamera().every((value, axis) => Math.abs(value - savedRouteCamera[axis]) < 1e-8)
            && routeCameraMoves.length === 0"""), page.evaluate("routeCameraMoves")
        # Leave the route collapsed for the existing return-to-workspace
        # assertion, and also exercise one more swipe on the expanded panel.
        swipe_panel(page, cdp, route)
        expect(summary).to_have_attribute("aria-expanded", "false")
        route_camera_settled(page, route)
        assert page.evaluate("""() => !map.isMoving()
            && routeCamera().every((value, axis) => Math.abs(value - savedRouteCamera[axis]) < 1e-8)
            && routeCameraMoves.length === 0"""), page.evaluate("routeCameraMoves")
    finally:
        page.evaluate("map.off('move', recordRouteCamera)")


def verify(page):
    page.evaluate("map.jumpTo({center:[30.33,59.93],zoom:16,pitch:0,bearing:0})")
    page.evaluate("moduleHost.enable('spb-live')")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']}).length > 0""")
    point = page.evaluate("map.project([30.33,59.93])")
    page.touchscreen.tap(point["x"], point["y"])
    expect(page.locator(".vehicle-popup")).to_contain_text("7052")
    expect(page.locator(".vehicle-popup")).to_contain_text("Р677ТО198")
    page.locator(".watch-action").tap()
    dialog = page.locator(".watch-dialog")
    expect(dialog).to_contain_text("Бортовой № 7052")
    expect(dialog).to_contain_text("Госномер Р677ТО198")
    expect(dialog).to_contain_text("Направление")
    inputs = dialog.get_by_role("searchbox", name="Поиск остановки")
    inputs.fill("неверное название")
    expect(dialog.get_by_text("Остановки не найдены")).to_be_visible()
    dialog.get_by_role("button", name="Очистить поиск").tap()
    expect(inputs).to_have_value("")
    inputs.fill("КОНЕЧНАЯ")
    expect(dialog.locator(".watch-stops li")).to_have_count(1)
    expect(dialog.locator(".watch-stops")).to_contain_text("Конечная")
    assert page.evaluate("document.activeElement === document.querySelector('.watch-search input')")
    second_direction = dialog.locator(".watch-direction").nth(1)
    second_direction.tap()
    expect(second_direction).to_have_attribute("aria-pressed", "true")
    expect(dialog.get_by_text("Остановки не найдены")).to_be_visible()
    dialog.locator(".watch-direction").first.tap()
    expect(dialog.locator(".watch-stops li")).to_have_count(1)
    dialog.get_by_role("button", name="Конечная", exact=True).tap()
    expect(dialog).to_contain_text("перестанет передавать координаты")
    assert page.evaluate("document.activeElement === document.querySelector('.watch-dialog .primary-button')")
    page.set_viewport_size({"width": 320, "height": 590})
    page.evaluate("document.documentElement.dataset.theme = 'dark'")
    assert page.evaluate("""(() => {
      const dialog = document.querySelector('.watch-dialog').getBoundingClientRect();
      const footer = document.querySelector('.watch-footer').getBoundingClientRect();
      return dialog.left >= 0 && dialog.right <= innerWidth && dialog.top >= 0
        && dialog.bottom <= innerHeight && footer.bottom <= dialog.bottom;
    })()""")
    page.set_viewport_size({"width": 590, "height": 320})
    assert page.evaluate("""(() => {
      const dialog = document.querySelector('.watch-dialog').getBoundingClientRect();
      const footer = document.querySelector('.watch-footer').getBoundingClientRect();
      return dialog.top >= 0 && dialog.bottom <= innerHeight && footer.bottom <= dialog.bottom;
    })()""")
    expect(dialog.locator(".primary-button")).to_be_in_viewport()
    page.evaluate("document.documentElement.dataset.theme = 'light'")
    page.set_viewport_size({"width": 360, "height": 740})
    assert page.evaluate("watchMessages") == [{"action": "state"}]
    dialog.locator(".primary-button").tap()
    expect(dialog).to_contain_text("Наблюдение включено")
    assert page.evaluate("watchMessages.at(-1)") == {"action": "start", "watch": {
        "vehicleId": "730", "number": "11", "routeId": "1306", "type": "bus",
        "fleetNumber": "7052", "plateNumber": "Р677ТО198",
        "coordinates": [30.4904, 59.912], "name": "Конечная"}}
    dialog.locator(".watch-close").tap()
    marker = page.locator(".watch-map-marker")
    expect(marker).to_have_count(1)
    expect(marker).to_contain_text("Автобус 11")
    expect(marker.locator(".watch-marker-badge")).to_have_attribute("aria-label", "Наблюдение · Автобус 11 · Бортовой № 7052 · Госномер Р677ТО198")
    expect(marker).to_contain_text("7052")
    expect(marker).to_contain_text("Р677ТО198")
    assert marker.evaluate("""el => {
      const {x,y,width,height} = el.getBoundingClientRect();
      const point = map.project([30.33,59.93]);
      return Math.hypot(x+width/2-point.x,y+height/2-point.y) < 2;
    }""")
    # Verify the dialog really reopened. It retains its previous text and
    # button state even when the click has fallen through to the canvas.
    for _ in range(2):
        marker.locator(".watch-marker-badge").tap()
        expect(dialog).to_be_visible()
        dialog.locator(".watch-close").tap()
        expect(dialog).to_be_hidden()
    marker.locator(".watch-marker-badge").tap()
    expect(dialog).to_be_visible()
    expect(dialog).to_contain_text("Наблюдение включено")
    expect(dialog.locator(".watch-locate")).to_be_enabled()
    dialog.locator(".watch-locate").tap()
    expect(dialog).to_be_hidden()
    # The watched bus survives a route filter that hides its normal sprite.
    page.evaluate("moduleHost.configure('spb-live', {route:'99'})")
    expect(marker).to_have_count(1)
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']}).length === 0""")
    expect(marker).to_contain_text("7052")
    page.evaluate("moduleHost.configure('spb-live', {route:''})")
    page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-live:bus-vehicle-icon']}).length > 0""")
    # A stale frame cannot recreate the live mark after the tracked GPS fix
    # has been explicitly invalidated. The last point can only locate the map.
    page.evaluate("""() => {
        vehicleWatch.updatePosition(null);
        const feature = {properties: {vehicleId: '730', vehicleType: 'bus', routeId: '1306', route:'11',
            observationTime: new Date(Date.now()-90000).toISOString(), receivedAt:Date.now()},
            geometry: {coordinates: [30.33,59.93]}};
        vehicleWatch.updateVehicleFrame('module-spb-live:bus-source', feature);
    }""")
    expect(marker).to_have_count(0)
    page.locator("#transport-open").tap()
    page.locator(".watch-status").tap()
    expect(dialog.locator(".watch-locate")).to_have_text("К последней позиции")
    expect(dialog.locator(".watch-feedback")).to_contain_text("Сейчас координат нет")
    dialog.locator(".watch-locate").tap()
    expect(dialog).to_be_hidden()
    expect(page.locator("#transport-panel")).to_be_hidden()
    page.evaluate("moduleHost.refresh('spb-live')")
    expect(marker).to_have_count(1)
    page.locator("#transport-open").tap()
    expect(page.locator(".watch-status")).to_contain_text("7052")
    page.locator(".watch-status").tap()
    dialog.get_by_text("Остановить наблюдение").tap()
    expect(dialog).to_be_hidden()
    expect(page.locator(".watch-status")).to_be_hidden()
    expect(marker).to_have_count(0)
    assert page.evaluate("watchMessages.at(-1)") == {"action": "stop"}
    page.locator(".transport-close").tap()
    page.touchscreen.tap(point["x"], point["y"])
    page.locator(".watch-action").tap()
    dialog.get_by_text("Выбрать точку на карте").tap()
    expect(page.locator(".watch-picker")).to_be_visible()
    page.touchscreen.tap(150, 250)
    expect(dialog).to_contain_text("Точка на карте")
    page.evaluate("SloiApp.closeTransientUi()")
    expect(dialog).to_contain_text("Остановки маршрута")
    inputs.fill("Конечная")
    dialog.get_by_role("button", name="Конечная", exact=True).tap()
    page.keyboard.press("Escape")
    expect(inputs).to_have_value("Конечная")
    expect(dialog.locator(".watch-stops li")).to_have_count(1)
    page.emulate_media(reduced_motion="no-preference")
    assert page.evaluate("getComputedStyle(document.querySelector('.watch-dialog')).transitionDuration !== '0s'")
    page.keyboard.press("Escape")
    expect(dialog).to_be_hidden()
    page.emulate_media(reduced_motion="reduce")
    assert len(page.evaluate("watchMessages")) == 3
    assert not page.evaluate("gpsStarts")
    page.evaluate("""rememberSearch({kind:'transport',title:'Автобус 11',query:'автобус 11',
        transportType:'bus',number:'11',routeId:'1306'})""")
    page.locator("#transport-open").tap()
    transport = page.locator("#transport-panel")
    transport.locator(".transport-search").tap()
    query = page.locator("#place-query")
    expect(query).to_be_focused()
    expect(query).to_have_attribute("placeholder", "Номер маршрута или остановка")
    page.evaluate("SloiApp.closeTransientUi()")
    expect(transport).to_be_visible()
    transport.locator(".transport-recent").get_by_role("button", name="Автобус 11").tap()
    route = page.locator("#transport-route-panel")
    expect(route.locator(".transport-route-stop").first).to_be_visible()
    verify_route_overlays(page, route)
    page.evaluate("SloiApp.closeTransientUi()")
    expect(route.locator(".transport-route-stop").first).to_be_hidden()
    expect(route).to_be_visible()
    page.emulate_media(reduced_motion="no-preference")
    cdp = page.context.new_cdp_session(page)
    route.locator(".transport-route-summary").tap()
    expect(route.locator(".transport-route-summary")).to_have_attribute("aria-expanded", "true")
    verify_route_swipe_camera(page, cdp, route)
    expect(route.locator(".transport-route-summary")).to_have_attribute("aria-expanded", "false")
    page.evaluate("SloiApp.closeTransientUi()")
    expect(transport).to_be_visible()
    swipe_panel(page, cdp, transport)
    expect(transport).to_be_hidden()
    assert transport.evaluate("el => el.inert && !el.style.translate")
    page.locator("#transport-open").tap()
    expect(transport).to_be_visible()
    expect(transport.locator(".transport-search")).to_be_enabled()
    assert not transport.evaluate("el => el.inert")
    transport.locator(".transport-close").tap()
    page.emulate_media(reduced_motion="reduce")
    page.locator("#search-button").tap()
    expect(query).to_have_attribute("placeholder", "Поиск")
    page.evaluate("SloiApp.closeTransientUi()")
    expect(transport).to_be_hidden()
    page.evaluate("moduleHost.disable('spb-live')")
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    card = page.locator(".routing-option").first
    expect(card).to_contain_text("37 мин")
    expect(card).to_contain_text("ждать 17 мин")
    expect(page.locator(".routing-boarding")).to_contain_text("ждать 17 мин · интервал ≈ 20 мин")
    expect(page.locator(".routing-local-note")).to_contain_text("Часть машин не передаёт координаты")
    page.locator(".routing-run-select").select_option("1")
    expect(card).to_contain_text("43 мин")
    expect(page.locator(".routing-boarding")).to_contain_text("ждать 23 мин")
    page.locator(".routing-run-select").select_option("0")
    card.tap()
    page.locator(".guide-cue").tap()
    expect(page.locator(".guide-stops")).to_contain_text("ждать 17 мин · интервал ≈ 20 мин")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    schedule = {"RouteId": "1306", "RouteNumber": "11", "TransportType": "bus",
                "ServiceId": "432", "Direction": False}
    errors = []

    def intercept(route):
        url = urlsplit(route.request.url)
        if route.request.url.startswith(origin + "/"):
            return route.continue_()
        if url.path == "/api/visary/geometry/vehicle":
            return route.fulfill(json=[{"VehicleId": 730, "RouteId": 1306, "RouteShortName": "11",
                "VehicleLabel": "7052", "LicencePlate": "Р677ТО198",
                "Location": {"Longitude": 30.33, "Latitude": 59.93}, "TransportType": "bus",
                "RouteDirection": 0, "DateTime": datetime.now(timezone.utc).isoformat()},
                {"VehicleId": 731, "RouteId": 1306, "RouteShortName": "11",
                 "VehicleLabel": "7053", "LicencePlate": "Р678ТО198", "TransportType": "bus",
                 "Location": {"Longitude": 30.332, "Latitude": 59.93}, "RouteDirection": 0,
                 "DateTime": datetime.now(timezone.utc).isoformat()}])
        if url.path == "/api/visary/stop/byRoute":
            watch_line = deepcopy(LINE)
            reverse = deepcopy(watch_line["Directions"][0])
            reverse["Direction"] = 2
            item = reverse["Items"][0]
            item.update(StartStopName="Зелёная улица", FinishStopName="Товарищеский проспект")
            watch_line["Directions"].append(reverse)
            return route.fulfill(json=watch_line)
        if url.path == "/transit-api-otp/routes":
            query = parse_qs(url.query)
            if query["transports"] == ["subway"]:
                return route.fulfill(json={"success": True, "result": []})
            start = datetime.fromisoformat(query["startTime"][0]) + timedelta(minutes=17)
            schedule["Departure"] = (start + timedelta(minutes=2)).strftime("%H:%M:%S")
            trip = deepcopy(TRANSIT["result"][0])
            trip.update(startTime=start.isoformat(), endTime=(start + timedelta(minutes=20)).isoformat())
            trip["stages"][1].update(routeID="1306", routeNumber="11")
            trip["stages"][1]["stops"][0]["stopID"] = "41000"
            later = deepcopy(trip)
            later.update(startTime=(start + timedelta(minutes=6)).isoformat(),
                         endTime=(start + timedelta(minutes=26)).isoformat())
            later["stages"][1]["routeNumber"] = "12"
            later["stages"][1]["routeID"] = "1307"
            return route.fulfill(json={"success": True, "result": [trip, later]})
        if url.path == "/api/visary/stop/plan":
            return route.fulfill(json=[schedule])
        if url.path == "/api/visary/stop/frequency":
            return route.fulfill(json=[dict(schedule, StopId="41000", StartTime="00:00:00",
                                            EndTime="24:00:00", HeadwaySecs=1200)])
        return route.abort()

    try:
        with sync_playwright() as driver:
            browser = driver.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 740}, reduced_motion="reduce", has_touch=True)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.add_init_script(GEO)
            page.add_init_script(BRIDGE)
            page.route("**/*", intercept)
            page.goto(origin)
            wait_for_map(page)
            verify(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
    print("Vehicle watch OK: exact vehicle, stop and map selection, cancellation, 17-minute wait, interval and guidance")


if __name__ == "__main__":
    main()
