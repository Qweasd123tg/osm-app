"""Automatic route requests from confirmed points, changes and cancellation."""
import argparse
from copy import deepcopy
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import Error as PlaywrightError, expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import camera, gesture
from test_navigation_browser import GEO, TRIPS, trip
from test_routing_browser import (ROAD, TRANSFER, TRANSPORT_MODES, transit_query,
                                  wait_for_pending_route, wait_for_route_alternatives)


PLACES = {"Альфа": [30.32, 59.85], "Бета": [30.33, 59.86], "Гамма": [30.34, 59.87]}


def suggestion(page, key, name):
    page.locator("#routing-" + key).fill(name)
    option = page.get_by_role("option", name=name + " центр", exact=True)
    option.wait_for()
    return option


def quiet(page, pending, gps=0):
    # Negative assertions must outlast the coalescing interval. Positive
    # assertions always wait for a request or observable UI state instead.
    page.wait_for_timeout(550)
    assert not pending, [r.request.url for r in pending]
    assert page.evaluate("[gpsStarts, trace, routingUI.isGuiding()]") == [gps, [], False]


def next_request(page, pending):
    wait_for_pending_route(page, pending)
    assert len(pending) == 1, [r.request.url for r in pending]
    return pending.pop()


def road_request(page, pending, profile, start, end):
    request = next_request(page, pending)
    path = urlsplit(request.request.url).path
    assert f"/routed-{profile}/" in path, path
    points = [list(map(float, point.split(","))) for point in path.split("/")[-1].split(";")]
    assert points == [PLACES[start], PLACES[end]], points
    return request


def reply_road(page, request, reverse=False):
    payload = deepcopy(ROAD)
    if reverse:
        for route in payload["routes"]:
            route["geometry"]["coordinates"].reverse()
    request.fulfill(json=payload)
    expect(page.locator(".routing-option")).to_have_count(2)
    page.wait_for_function("!map.isMoving() && map.isSourceLoaded('route-plan-source')")


def hold_result(page, pending):
    # Let the real provider finish parsing, then hold its return value. A
    # cancelled network request alone would never exercise a late UI callback.
    page.evaluate("""() => {
        const original = window.SloiRouting;
        window.SloiRouting = {...original, async plan(request) {
            window.SloiRouting = original;
            // Always exercise an in-flight provider response, including on
            // the second cancellation of the same Alpha → Gamma pair.
            const routes = await original.plan({...request, refresh:true});
            await new Promise(resolve => { window.releaseResult = resolve; });
            return routes;
        }};
    }""")
    suggestion(page, "to", "Гамма").tap()
    request = road_request(page, pending, "foot", "Альфа", "Гамма")
    payload = deepcopy(ROAD)
    payload["routes"] = [{**payload["routes"][0], "duration": 3000}]
    payload["routes"][0]["geometry"]["coordinates"][-1] = PLACES["Гамма"]
    request.fulfill(json=payload)
    page.wait_for_function("typeof window.releaseResult === 'function'")


def release_result(page):
    page.evaluate("window.releaseResult(); delete window.releaseResult")


def explicit_endpoints(page, pending, expansion):
    page.locator("#route-open").tap()
    expect(page.locator("#routing-to")).to_have_value("")
    quiet(page, pending)
    page.locator("#routing-to").fill("Б")
    quiet(page, pending)
    suggestion(page, "from", "Бета").tap()
    target = suggestion(page, "to", "Альфа")
    quiet(page, pending)
    target.tap()
    reply_road(page, road_request(page, pending, "foot", "Бета", "Альфа"), reverse=True)
    assert page.evaluate("[gpsStarts, trace]") == [0, []]
    assert page.evaluate("searchHistory.list().map(e => e.title)") == ["Альфа центр", "Бета центр"]

    page.locator(".routing-swap").tap()
    reply_road(page, road_request(page, pending, "foot", "Альфа", "Бета"))
    page.locator('[data-mode="bicycle"]').tap()
    reply_road(page, road_request(page, pending, "bike", "Альфа", "Бета"))
    expect(page.locator(".routing-option").first).to_contain_text("На велосипеде")

    expansion["hold"] = True
    page.locator('[data-mode="transit"]').tap()
    request = next_request(page, pending)
    assert "/transit-api-otp/routes" in request.request.url
    first_query = transit_query(request.request.url)
    assert first_query["transports"] == [",".join(TRANSPORT_MODES)]
    request.fulfill(json=TRIPS)
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(3)
    # The primary cards are already visible while the first extra requests
    # are outstanding. Changing filters must not wait for their replies.
    wait_for_pending_route(page, expansion["held"])
    assert 1 <= len(expansion["held"]) <= 2
    expect(page.locator(".routing-options")).to_have_attribute("aria-busy", "true")
    page.locator(".routing-parameters > summary").tap()
    direct = page.locator("#routing-direct-only")
    position = direct.bounding_box()["y"]
    # Three actual checkbox changes in a single task, independent of CPU speed.
    page.evaluate("""() => {
        for (const id of ['tram', 'trolley']) document.getElementById('routing-transport-' + id).click();
        document.getElementById('routing-direct-only').click();
    }""")
    request = next_request(page, pending)
    assert abs(direct.bounding_box()["y"] - position) < 1, "Filter jumped while recalculating"
    query = transit_query(request.request.url)
    assert set(query["transports"][0].split(",")) == {"bus", "subway"}, query
    # Release obsolete responses after the new query has reached the provider.
    # A distinctive route number would reveal stale results in the new plan.
    expansion["hold"] = False
    held = expansion["held"][:]
    assert 1 <= len(held) <= 2
    expansion["held"].clear()
    for old in held:
        old_query = transit_query(old.request.url)
        assert old_query["startTime"] == first_query["startTime"]
        kind = old_query["transports"][0]
        stale_reply = {"success": True, "result": [trip(888, 0, 900, kind=kind)]}
        try:
            old.fulfill(json=stale_reply)
        except PlaywrightError:
            # A cancelled fetch can already have been discarded by Chromium.
            pass
    # Include a transfer in the provider response to exercise direct-only filtering.
    choices = [trip for trip in TRIPS["result"] if trip["stages"][1]["type"] in ("bus", "subway")]
    request.fulfill(json={"success": True, "result": [*choices, TRANSFER]})
    expect(cards).to_have_count(2)
    wait_for_route_alternatives(page)
    assert sorted(transit_query(url)["transports"][0] for url in expansion["answered"]) == ["bus", "subway"]
    assert all(transit_query(url)["startTime"] == query["startTime"] for url in expansion["answered"])
    expect(cards).to_have_count(2)
    assert "888" not in page.locator(".routing-options").inner_text()
    assert abs(direct.bounding_box()["y"] - position) < 1, "Filter jumped after recalculating"
    expect(page.locator(".routing-parameters")).to_have_js_property("open", True)
    expect(cards.first).to_contain_text("24, 27, 191")
    answered_count = len(expansion["answered"])
    page.locator("#routing-sort").select_option("duration")
    expect(cards.first).to_contain_text("15 мин")
    quiet(page, pending)
    assert len(expansion["answered"]) == answered_count
    expect(page.locator(".routing-parameters")).to_have_js_property("open", True)
    page.get_by_role("button", name="Выбрать конец на карте", exact=True).tap()
    assert page.evaluate("SloiApp.closeTransientUi()") is True
    expect(page.locator(".routing-parameters")).to_have_js_property("open", True)
    page.keyboard.press("Escape")
    summary = page.locator(".routing-parameters > summary")
    expect(page.locator(".routing-parameters")).to_have_js_property("open", False)
    expect(summary).to_be_focused()
    expect(cards.first).to_contain_text("15 мин")
    summary.tap()
    assert page.evaluate("SloiApp.closeTransientUi()") is True
    expect(summary).to_be_focused()
    expect(page.locator(".routing-parameters")).to_have_js_property("open", False)
    quiet(page, pending)
    summary.tap()
    cards.first.tap()
    expect(page.locator(".route-guide")).to_be_visible()
    assert len(expansion["answered"]) == answered_count
    page.locator(".guide-back").tap()
    expect(page.locator(".routing-parameters")).to_have_js_property("open", False)


def default_origin(page, pending):
    page.reload()
    wait_for_map(page)
    page.locator("#route-open").tap()
    # The previous transport mode persists across reloads.
    expect(page.locator('[data-mode="transit"]')).to_have_attribute("aria-pressed", "true")
    page.locator('[data-mode="bicycle"]').tap()
    expect(page.locator("#routing-from")).to_have_value("Моё место")
    target = suggestion(page, "to", "Бета")
    quiet(page, pending)
    target.tap()
    request = road_request(page, pending, "bike", "Альфа", "Бета")
    before = camera(page)
    gesture(page, page.context.new_cdp_session(page), [(110, 170)], [(210, 195)])
    moved = camera(page)
    assert moved["center"] != before["center"]
    reply_road(page, request)
    quiet(page, pending, gps=1)
    assert camera(page) == moved, "Automatic planning overrode a manual pan"
    # An immediate change of mode reuses the recent fix without starting guidance.
    page.locator('[data-mode="walk"]').tap()
    reply_road(page, road_request(page, pending, "foot", "Альфа", "Бета"))
    quiet(page, pending, gps=1)
    page.locator(".routing-option").first.tap()
    expect(page.locator(".route-guide")).to_be_visible()
    assert page.evaluate("[gpsStarts, trace]") == [1, ["watch:0"]]
    page.locator(".guide-stop").tap()
    page.locator("#route-open").tap()
    expect(page.locator("#routing-to")).to_have_value("")
    # No raw location or query from the GPS lookup has been saved.
    assert page.evaluate("searchHistory.list().map(e => e.title)") == ["Бета центр", "Альфа центр"]
    expect(page.locator(".routing-option")).to_have_count(0)
    page.wait_for_timeout(450)
    assert not pending and page.evaluate("gpsStarts") == 1


def place_directions(page, pending):
    page.evaluate("searchHistory.clear()")
    page.reload()
    wait_for_map(page)
    page.locator("#search-button").tap()
    page.locator("#place-query").fill("Бета")
    page.locator("#place-results .place-result").filter(has_text="Бета центр").tap()
    page.locator("#place-card .place-to").tap()
    reply_road(page, road_request(page, pending, "foot", "Альфа", "Бета"))
    expect(page.locator("#routing-to")).to_have_value("Бета центр")
    quiet(page, pending, gps=1)
    page.locator(".routing-close").tap()
    page.locator(".routing-clear").tap()
    page.locator("#route-open").tap()
    expect(page.locator("#routing-to")).to_have_value("")
    recent = page.locator(".routing-suggestion")
    expect(recent).to_have_count(1)
    expect(recent).to_contain_text("Бета центр")
    quiet(page, pending, gps=1)
    recent.tap()
    # Acquire GPS again after closing the panel. Only an identical fresh
    # fix can reuse the recent in-memory result.
    expect(page.locator(".routing-option")).to_have_count(2)
    quiet(page, pending, gps=2)


def cancellation(page, pending):
    page.reload()
    wait_for_map(page)
    page.locator("#route-open").tap()
    target = suggestion(page, "to", "Бета")
    # Cancel in the same task as the confirmed choice, before deferred GPS.
    assert target.evaluate("""button => {
        button.click();
        const cancel = document.querySelector('.routing-cancel');
        if (!cancel.getClientRects().length) return false;
        cancel.click();
        return true;
    }""")
    expect(page.locator(".routing-submit")).to_be_visible()
    expect(page.locator(".routing-cancel")).to_be_hidden()
    page.get_by_role("button", name="Выбрать начало на карте", exact=True).tap()
    assert page.evaluate("SloiApp.closeTransientUi()") is True
    expect(page.locator(".routing-submit")).to_be_visible()
    quiet(page, pending)

    page.reload()
    wait_for_map(page)
    page.locator("#route-open").tap()
    suggestion(page, "from", "Альфа").tap()
    hold_result(page, pending)
    suggestion(page, "to", "Бета").tap()
    # The explicit Alpha → Beta direction survived the WebView reload.
    expect(page.locator(".routing-option")).to_have_count(2)
    release_result(page)
    quiet(page, pending)
    expect(page.locator(".routing-option").first).to_contain_text("11 мин")
    expect(page.locator("#routing-to")).to_have_value("Бета центр")

    hold_result(page, pending)
    page.locator(".routing-close").tap()
    release_result(page)
    quiet(page, pending)
    expect(page.locator("#routing-panel")).to_be_hidden()
    expect(page.locator(".routing-option")).to_have_count(0)
    expect(page.locator(".routing-chip")).to_be_hidden()
    assert not page.evaluate("map.getSource('route-plan-source')._data.features.length")


def picker_during_planning(page, pending):
    page.reload()
    wait_for_map(page)
    page.evaluate("""() => {
        navigator.geolocation.getCurrentPosition = ok => {
            gpsStarts++;
            window.sendFix = () => ok({coords:{latitude:59.85,longitude:30.32}});
        };
        const original = window.SloiRouting;
        window.attempts = [];
        window.SloiRouting = {...original, async plan(request) {
            const attempt = {refresh:request.refresh, signal:request.signal, resolved:false};
            attempts.push(attempt);
            const routes = await original.plan(request);
            attempt.resolved = true;
            return routes;
        }};
        map.jumpTo({center:[30.32,59.85],zoom:15});
    }""")
    page.locator("#route-open").tap()
    page.locator('[data-mode="bicycle"]').tap()
    target = suggestion(page, "to", "Гамма")
    target.evaluate("""button => {
        button.click();
        document.querySelector('.routing-map-point').click();
    }""")
    expect(page.locator("#routing-picker")).to_be_visible()
    quiet(page, pending)
    assert page.evaluate("SloiApp.closeTransientUi()") is True
    page.wait_for_function("gpsStarts === 1")

    pick_destination = page.get_by_role("button", name="Выбрать конец на карте", exact=True)
    pick_destination.tap()
    page.evaluate("sendFix()")
    quiet(page, pending, gps=1)
    cdp = page.context.new_cdp_session(page)
    before = camera(page)
    gesture(page, cdp, [(110, 170)], [(190, 205)])
    moved = camera(page)
    assert moved != before
    page.keyboard.press("Escape")
    reply_road(page, road_request(page, pending, "bike", "Альфа", "Гамма"))
    assert camera(page) == moved
    expect(page.locator("#routing-to")).to_have_value("Гамма центр")
    quiet(page, pending, gps=1)

    refresh = page.get_by_role("button", name="Обновить маршрут", exact=True)
    refresh.tap()
    page.wait_for_function("gpsStarts === 2")
    page.evaluate("sendFix()")
    request = road_request(page, pending, "bike", "Альфа", "Гамма")
    pick_destination.tap()
    payload = deepcopy(ROAD)
    payload["routes"][0]["duration"] = 2700
    request.fulfill(json=payload)
    page.wait_for_function("attempts[1]?.resolved")
    assert "11 мин" in page.locator(".routing-option").first.text_content()
    assert page.evaluate("attempts.map(a => [a.refresh,a.signal.aborted])") == [[False, False], [True, False]]
    gesture(page, cdp, [(110, 170)], [(190, 205)])
    moved = camera(page)
    page.locator(".routing-picker-cancel").tap()
    expect(page.locator(".routing-option").first).to_contain_text("45 мин")
    page.wait_for_function("!map.isMoving()")
    assert camera(page) == moved
    quiet(page, pending, gps=2)

    # Leaving the journey while a provider result waits behind the picker
    # invalidates it, even though the provider has already returned successfully.
    refresh.tap()
    page.wait_for_function("gpsStarts === 3")
    page.evaluate("sendFix()")
    request = road_request(page, pending, "bike", "Альфа", "Гамма")
    pick_destination.tap()
    request.fulfill(json=ROAD)
    page.wait_for_function("attempts[2]?.resolved")
    page.locator("#layers-button").tap()
    expect(page.locator("#routing-picker")).to_be_hidden()
    assert page.evaluate("attempts[2].signal.aborted")
    page.locator("#close-sheet").tap()
    page.locator(".routing-resume").tap()
    expect(page.locator(".routing-option").first).to_contain_text("45 мин")
    quiet(page, pending, gps=3)
    cdp.detach()


def bookmark_filters(page, pending):
    page.reload()
    wait_for_map(page)
    page.locator("#route-open").tap()
    # The first tap must hit the mode button, even when the field loses
    # focus and the suggestions disappear between mousedown and mouseup.
    expect(page.locator(".routing-suggestion").first).to_be_visible()
    page.locator('[data-mode="transit"]').tap()
    expect(page.locator('[data-mode="transit"]')).to_have_attribute("aria-pressed", "true")
    page.locator(".routing-parameters > summary").tap()
    page.locator("#routing-transport-tram").uncheck()
    page.locator("#routing-sort").select_option("duration")
    # This journey is bus-only. A later ordinary search should use the
    # original settings, including the user's deliberate tram exclusion.
    # Reverse the endpoints so this plan needs its own bus-only request
    # instead of reusing the singleton query cached earlier in the test.
    assert page.evaluate("""routingUI.openSaved({
        from:{name:"Бета",latitude:59.86,longitude:30.33},to:{name:"Альфа",latitude:59.85,longitude:30.32},
        mode:"transit",preferences:{transportTypes:["bus"],directOnly:true,sort:"walk"}
    })""")
    request = next_request(page, pending)
    query = transit_query(request.request.url)
    assert query["transports"] == ["bus"]
    assert [float(query["fromLon"][0]), float(query["fromLat"][0])] == PLACES["Бета"]
    assert [float(query["toLon"][0]), float(query["toLat"][0])] == PLACES["Альфа"]
    bus = deepcopy([trip for trip in TRIPS["result"] if trip["stages"][1]["type"] == "bus"])
    for journey in bus:
        journey["stages"].reverse()
        for stage in journey["stages"]:
            stage["path"].reverse()
            if "stops" in stage:
                stage["stops"].reverse()
    request.fulfill(json={"success": True, "result": bus})
    expect(page.locator(".routing-option")).to_have_count(1)
    expect(page.locator(".routing-options")).not_to_have_attribute("aria-busy", "true")
    quiet(page, pending)
    assert page.locator("#routing-direct-only").is_checked()
    page.locator(".routing-close").tap()
    page.locator(".routing-clear").tap()
    page.locator("#route-open").tap()
    assert not page.locator("#routing-direct-only").is_checked()
    assert page.locator("#routing-sort").input_value() == "duration"
    assert page.locator("#routing-transport-subway").is_checked()
    assert not page.locator("#routing-transport-tram").is_checked()
    page.locator('[data-mode="walk"]').tap()
    quiet(page, pending)


def slow_providers(page, pending):
    page.reload()
    wait_for_map(page)
    page.evaluate("""() => {
      savedPlaces.save({name:"Бета дом",role:"favorite",latitude:59.86,longitude:30.33});
      navigator.geolocation.getCurrentPosition=(ok, fail)=>{
        gpsStarts++; window.sendFix=()=>ok({coords:{latitude:59.85,longitude:30.32}});
        window.denyFix=()=>fail({code:1});
      };
    }""")
    answers = []
    page.route("https://photon.komoot.io/api/**", lambda route: answers.append(route))
    page.locator("#route-open").tap()
    page.locator("#routing-to").fill("Бет")
    saved = page.get_by_role("option", name="Бета дом", exact=True)
    saved.wait_for()
    wait_for_pending_route(page, answers)
    saved.hover()
    page.mouse.down()
    saved.evaluate("el => {window.pressed = el}")
    answers.pop().fulfill(json={"features": [{"type": "Feature", "properties": {"name": "Бетонный завод"},
        "geometry": {"type": "Point", "coordinates": PLACES["Гамма"]}}]})
    page.wait_for_timeout(180)
    assert saved.evaluate("el => el === pressed")
    page.mouse.up()
    expect(page.locator("#routing-to")).to_have_value("Бета дом")
    page.wait_for_function("gpsStarts === 1")
    page.locator('[data-mode="bicycle"]').tap()
    quiet(page, pending, gps=1)
    page.evaluate("denyFix()")
    expect(page.locator(".routing-status")).to_contain_text("Разрешите")
    page.locator('[data-mode="walk"]').tap()
    quiet(page, pending, gps=1)
    page.locator(".routing-submit").tap()
    page.wait_for_function("gpsStarts === 2")
    page.evaluate("sendFix()")
    reply_road(page, road_request(page, pending, "foot", "Альфа", "Бета"))
    quiet(page, pending, gps=2)
    page.unroute("https://photon.komoot.io/api/**")


def composing_endpoint(page, pending):
    page.reload()
    wait_for_map(page)
    page.locator("#route-open").tap()
    field = page.locator("#routing-to")
    old = suggestion(page, "to", "Альфа")
    field.press("ArrowDown")
    expect(field).to_have_attribute("aria-activedescendant", old.get_attribute("id"))
    field.evaluate("""input => {
        const stale = document.getElementById(input.getAttribute('aria-activedescendant'));
        input.dispatchEvent(new CompositionEvent('compositionstart', {bubbles:true}));
        input.value = 'Гамма';
        input.dispatchEvent(new InputEvent('input', {bubbles:true, isComposing:true}));
        stale.click();
    }""")
    expect(field).to_have_value("Гамма")
    expect(field).to_have_attribute("aria-expanded", "false")
    assert field.get_attribute("aria-activedescendant") is None
    expect(page.locator(".routing-suggestion")).to_have_count(0)
    quiet(page, pending)
    field.evaluate("input => input.dispatchEvent(new CompositionEvent('compositionend', {bubbles:true}))")
    expect(page.get_by_role("option", name="Гамма центр", exact=True)).to_be_visible()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    pending, errors = [], []
    expansion = {"hold": False, "held": [], "answered": [], "single_primary": False}

    def intercept(route):
        url = route.request.url
        if url.startswith(origin + "/"):
            route.continue_()
        elif "photon.komoot.io/api/" in url:
            name = parse_qs(urlsplit(url).query)["q"][0]
            route.fulfill(json={"features": [{"type": "Feature", "properties": {"name": name + " центр"},
                "geometry": {"type": "Point", "coordinates": PLACES[name]}}] if name in PLACES else []})
        elif "/transit-api-otp/routes" in url:
            types = transit_query(url)["transports"][0].split(",")
            if len(types) == 1 and not expansion["single_primary"]:
                if expansion["hold"]:
                    expansion["held"].append(route)
                else:
                    expansion["answered"].append(url)
                    choices = [trip for trip in TRIPS["result"] if trip["stages"][1]["type"] in types]
                    route.fulfill(json={"success": True, "result": choices})
            else:
                pending.append(route)
        elif "routing.openstreetmap.de/" in url:
            pending.append(route)
        else:
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 390, "height": 844}, is_mobile=True,
                                    has_touch=True, reduced_motion="reduce")
            page.set_default_timeout(7500)
            page.set_default_navigation_timeout(30000)
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            explicit_endpoints(page, pending, expansion)
            default_origin(page, pending)
            place_directions(page, pending)
            cancellation(page, pending)
            picker_during_planning(page, pending)
            expansion["single_primary"] = True
            bookmark_filters(page, pending)
            expansion["single_primary"] = False
            slow_providers(page, pending)
            composing_endpoint(page, pending)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Automatic routes OK: confirmed points, recent places, GPS retry, mode, swap, stable filters, delayed replies and picker return")


if __name__ == "__main__":
    main()
