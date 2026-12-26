"""Navigation, sorting, bookmarks and active route ownership on a mobile viewport."""
import argparse
from copy import deepcopy
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlparse

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map
from test_map_gestures_browser import gesture
from test_routing_browser import ROAD, TRANSIT, assert_transit_requests, wait_for_route_alternatives


def trip(number, minute, seconds, walking=150, kind="bus"):
    result = deepcopy(TRANSIT["result"][0])
    vehicle = result["stages"][1]
    vehicle.update(routeNumber=str(number), routeID=str(1000 + number), type=kind)
    result.update(sumTime=seconds, startTime=f"2026-12-12T09:{minute:02}:00",
                  endTime=f"2026-12-12T09:{minute + seconds // 60:02}:00")
    result["stages"][0]["distance"] = walking
    if kind != "bus":
        vehicle["stops"][1]["stopName"] = "Другой путь"
    return result


TRIPS = {"success": True, "result": [trip(24, 1, 1300), trip(27, 2, 1200), trip(191, 3, 1140),
                                      trip(5, 0, 1400, 64, "trolley"), trip(2, 4, 900, 380, "subway")]}
WALK = deepcopy(ROAD)
WALK["routes"][0]["legs"] = [{"steps": [
    {"distance": 160, "maneuver": {"type": "depart"}},
    {"distance": 1340, "maneuver": {"type": "turn", "modifier": "right"}},
    {"distance": 0, "maneuver": {"type": "arrive"}},
]}]
GEO = """(() => {
    window.watches=[]; window.trace=[]; window.gpsStarts=0;
    Object.defineProperty(navigator,'geolocation',{configurable:true,value:{
      getCurrentPosition(ok) { gpsStarts++; ok({coords:{latitude:59.85,longitude:30.32,accuracy:5}}) },
      watchPosition(ok,error) { const id=watches.length; watches.push({ok,error});trace.push('watch:'+id); return id; },
      clearWatch(id){trace.push('clear:'+id)}
    }});
    window.position=(longitude,latitude,accuracy=5,id=watches.length-1)=>watches[id].ok({coords:{longitude,latitude,accuracy},timestamp:Date.now()});
})()"""


def set_ends(page):
    page.evaluate("""() => {
      routingUI.openForPlace({name:'Начало', longitude:30.32, latitude:59.85}, 'from');
      routingUI.openForPlace({name:'Работа', longitude:30.33, latitude:59.86}, 'to');
    }""")


def verify_navigation(page, requests):
    set_ends(page)
    page.locator(".routing-option").first.wait_for()
    assert page.evaluate("[gpsStarts, trace, routingUI.isGuiding()]") == [0, [], False]
    assert len(requests) == 1, requests
    page.locator(".routing-option").first.tap()
    expect(page.locator(".guide-title")).to_have_text("Поверните направо")
    expect(page.locator(".guide-detail")).to_have_text("Через 160 м")
    assert page.evaluate("trace") == ["watch:0"]
    page.evaluate("position(30.32,59.85)")
    page.wait_for_function("!map.isMoving() && map.getZoom()>16")
    expect(page.locator(".guide-position")).to_be_visible()
    follow = page.locator(".guide-follow")
    expect(follow).to_have_attribute("aria-pressed", "true")
    page.touchscreen.tap(110, 170)
    expect(follow).to_have_attribute("aria-pressed", "true")
    cdp = page.context.new_cdp_session(page)
    gesture(page, cdp, [(110, 170)], [(190, 205)])
    cdp.detach()
    expect(follow).to_have_attribute("aria-pressed", "false")
    follow.tap()
    expect(follow).to_have_attribute("aria-pressed", "true")
    page.evaluate("position(30.335,59.855)")
    assert page.locator(".guide-progress").evaluate("e=>e.value>0.2 && e.value<1")
    page.wait_for_function("!map.isMoving()")
    page.locator(".guide-fit").tap()
    page.wait_for_function("!map.isMoving()")
    camera = page.evaluate("map.getCenter().toArray()")
    page.evaluate("position(30.331,59.859)")
    assert page.evaluate("map.getCenter().toArray()") == camera
    expect(page.locator(".guide-follow")).to_have_attribute("aria-pressed", "false")
    page.evaluate("position(30.33,59.86,150)")
    expect(page.locator(".guide-notice")).to_contain_text("Низкая точность")
    assert len(requests) == 1
    page.evaluate("position(30.33,59.86)")
    expect(page.locator(".guide-title")).to_have_text("Вы на месте")
    assert page.evaluate("trace") == ["watch:0", "clear:0"]
    page.evaluate("position(30,59,5,0)")
    expect(page.locator(".guide-title")).to_have_text("Вы на месте")
    page.locator(".guide-back").tap()
    expect(page.locator(".guide-position")).to_have_count(0)
    expect(page.locator(".routing-form")).to_be_visible()
    page.locator(".routing-option").first.tap()
    page.evaluate("watches.at(-1).error({code:1})")
    expect(page.locator(".guide-notice")).to_contain_text("Нет доступа")
    page.locator(".guide-recovery").tap()
    page.evaluate("position(28,57)")
    expect(page.locator(".guide-notice")).to_contain_text("вне маршрута")
    page.evaluate("""() => {
        Object.defineProperty(document,'hidden',{configurable:true,value:true});
        document.dispatchEvent(new Event('visibilitychange'));
        position(30.33,59.86,5,2);
    }""")
    assert page.evaluate("trace.slice(-2)") == ["watch:2", "clear:2"]
    expect(page.locator(".guide-notice")).to_contain_text("вне маршрута")
    page.evaluate("delete document.hidden;document.dispatchEvent(new Event('visibilitychange'))")
    page.evaluate("position(30.33,59.86,5,2)")
    expect(page.locator(".guide-title")).not_to_have_text("Вы на месте")
    assert page.evaluate("SloiApp.closeTransientUi()")
    assert page.evaluate("trace.slice(-2)") == ["watch:3", "clear:3"]
    page.evaluate("position(30.33,59.86)")
    expect(page.locator(".guide-position")).to_have_count(0)


def verify_alternatives(page, requests):
    start = len(requests)
    assert start == 1, requests
    page.locator('[data-mode="transit"]').click()
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(3)
    assert "24, 27, 191" in cards.first.inner_text()
    wait_for_route_alternatives(page)
    assert_transit_requests(requests[start:])
    expect(cards).to_have_count(3)
    count = len(requests)
    page.locator(".routing-parameters > summary").click()
    for value, expected in [("walk", "64 м пешком"), ("duration", "15 мин"), ("transfers", "15 мин"),
                            ("recommended", "24, 27, 191")]:
        page.locator("#routing-sort").select_option(value)
        expect(cards.first).to_contain_text(expected)
        expect(page.locator(".routing-parameters")).to_have_js_property("open", True)
    page.locator(".routing-parameters > summary").click()
    expect(page.locator(".routing-parameters")).to_have_js_property("open", False)
    assert len(requests) == count
    page.evaluate("""() => {
        const source = map.getSource('route-plan-source');
        const upload = source.setData.bind(source);
        window.guideUploads = 0;
        source.setData = data => { window.guideUploads++; return upload(data); };
    }""")
    cards.first.tap()
    expect(page.locator(".guide-run")).to_have_count(3)
    assert page.evaluate("guideUploads") == 0, "Starting the previewed trip must not rebuild the route source"
    expect(page.locator(".guide-run span")).to_have_count(3)
    page.locator(".guide-run").last.tap()
    expect(page.locator(".guide-run").last).to_have_attribute("aria-pressed", "true")
    assert page.evaluate("guideUploads") == 0, "Equal displayed paths should keep the current source"
    expect(page.locator(".guide-total")).to_contain_text("09:22")
    expect(page.locator(".guide-detail")).to_contain_text("Автобус 191")
    # The middle departure is grouped with the others but serves a
    # slightly shifted platform. Its actual sign must still move.
    page.locator(".guide-run").nth(1).tap()
    expect(page.locator(".guide-detail")).to_contain_text("Автобус 27")
    assert page.evaluate("guideUploads") == 1
    middle_lat = """map.getSource('route-plan-source')._data.features.find(
        f=>f.properties.kind==='stop' && f.properties.name==='Промежуточная').geometry.coordinates[1]"""
    assert abs(page.evaluate(middle_lat) - 59.85551) < 1e-9
    page.locator(".guide-run").last.tap()
    expect(page.locator(".guide-detail")).to_contain_text("Автобус 191")
    assert page.evaluate("guideUploads") == 2
    assert abs(page.evaluate(middle_lat) - 59.8555) < 1e-9
    page.evaluate("position(30.3255,59.8555)")
    expect(page.locator(".guide-title")).to_contain_text("Автобус 191 → Конечная")
    expect(page.locator(".guide-detail")).to_contain_text("до выхода")
    expect(page.locator(".guide-detail")).not_to_contain_text("Конечная")
    page.locator(".guide-cue").tap()
    expect(page.locator(".routing-steps")).to_contain_text("Автобус 191")
    page.wait_for_function("""() => {
        const pin = document.querySelector('.guide-position').getBoundingClientRect();
        return !map.isMoving() && pin.bottom < document.querySelector('#routing-panel').getBoundingClientRect().top;
    }""")
    assert page.evaluate("map.getZoom()") >= 15.29, "Expanding the panel must not interrupt the first GPS zoom"
    assert page.evaluate("SloiApp.closeTransientUi()")
    assert page.evaluate("routingUI.isGuiding()")
    page.locator(".guide-back").click()
    assert not page.evaluate("routingUI.isGuiding()")
    assert len(requests) == count


def verify_bookmarks(page, requests):
    page.evaluate("""() => {
      const c=savedPlaces.createCategory("Дела");
      savedPlaces.save({name:'Дом',role:'home',address:'Дом',latitude:59.86,longitude:30.33,categoryId:c.id,pinned:true});
      placesUI.renderSaved(); renderSavedJourneys(); renderQuickBookmarks();
    }""")
    page.locator(".routing-parameters > summary").click()
    start = len(requests)
    with page.expect_request(lambda r: "/transit-api-otp/routes" in r.url):
        page.locator("#routing-direct-only").check()
    page.locator(".routing-option").first.wait_for()
    wait_for_route_alternatives(page)
    assert_transit_requests(requests[start:])
    expect(page.locator(".routing-parameters")).to_have_js_property("open", True)
    page.locator("#routing-sort").select_option("walk")
    page.locator(".routing-parameters > summary").click()
    page.locator(".routing-save").tap()
    modal = page.locator("dialog.journey-editor")
    modal.get_by_label("Название маршрута").fill("В офис")
    modal.get_by_label("Категория маршрута").select_option(label="Дела")
    modal.get_by_label("На главный экран").check()
    modal.locator(".journey-submit").click()
    expect(modal).to_have_count(0)
    assert page.evaluate("savedJourneys.list()[0].pinned")
    assert page.locator(".routing-save").evaluate("e=>e.classList.contains('is-saved')")
    page.reload()
    wait_for_map(page)
    rail = page.locator("#quick-bookmarks")
    expect(rail.locator("button")).to_have_count(2)
    assert rail.bounding_box()["y"] + rail.bounding_box()["height"] <= page.locator(".topbar").bounding_box()["y"] + 1
    rail.get_by_text("В офис").tap()
    page.locator(".routing-option").first.wait_for()
    expect(page.locator("#routing-from")).to_have_value("Начало")
    expect(page.locator("#routing-to")).to_have_value("Работа")
    assert page.locator("#routing-direct-only").is_checked()
    assert page.locator("#routing-sort").input_value() == "walk"
    assert page.evaluate("gpsStarts") == 0
    page.locator(".routing-option").first.tap()
    page.locator(".guide-stop").click()
    assert not page.evaluate("routingUI.isActive()")
    assert page.locator("#routing-panel").is_hidden()
    rail.get_by_text("Дом").click()
    page.locator(".routing-option").first.wait_for()
    assert page.evaluate("gpsStarts") == 1
    expect(page.locator("#routing-from")).to_have_value("Моё место")
    assert not page.locator("#routing-direct-only").is_checked()
    assert page.locator("#routing-sort").input_value() == "recommended"
    page.locator(".routing-close").click()
    page.locator(".routing-clear").click()
    open_panel(page, "search")
    page.locator("#search-saved-tab").tap()
    page.locator("#bookmark-category-filter").select_option(label="Дела")
    expect(page.locator("[data-journey-id]")).to_have_count(1)
    page.locator("#bookmark-category-filter").select_option(label="Без категории")
    expect(page.locator("[data-journey-id]")).to_have_count(0)
    page.locator("#bookmark-category-filter").select_option(label="Дела")
    page.locator("[data-journey-id] .icon-button").click()
    modal.get_by_role("button", name="Удалить маршрут").click()
    modal.get_by_role("button", name="Удалить", exact=True).click()
    assert not page.evaluate("savedJourneys.list().length")
    assert page.evaluate("savedPlaces.list()[0].pinned")


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--chromium")
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    requests, errors = [], []
    trips = deepcopy(TRIPS["result"])
    trips[1]["stages"][1]["stops"][1]["stopLatitude"] = 59.85551

    def reply(route):
        url = route.request.url
        if url.startswith(base):
            route.continue_()
        elif "routing.openstreetmap.de/" in url:
            requests.append(url)
            route.fulfill(json=WALK)
        elif "/transit-api-otp/routes" in url:
            requests.append(url)
            types = parse_qs(urlparse(url).query)["transports"][0].split(",")
            route.fulfill(json={"success": True, "result": [
                t for t in trips if t["stages"][1]["type"] in types]})
        else:
            route.abort()

    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=args.parse_args().chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 360, "height": 780}, is_mobile=True, has_touch=True,
                                    reduced_motion="reduce")
            page.set_default_timeout(7500)
            page.set_default_navigation_timeout(30000)
            page.add_init_script(GEO)
            page.route("**/*", reply)
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.goto(base); wait_for_map(page)
            verify_navigation(page, requests)
            verify_alternatives(page, requests)
            page.set_viewport_size({"width": 320, "height": 680})
            verify_bookmarks(page, requests)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Navigation OK: GPS, decisions and cleanup, same corridor trips, live sort, named and pinned A/B, dynamic origin")


if __name__ == "__main__":
    main()
