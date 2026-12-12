"""Offline walking and cycling in the real app, with a synthetic Android route bridge."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


HOST = """(() => {
  Object.defineProperty(navigator, 'onLine', {get: () => false});
  const mb = 1048576;
  const city = {id:'spb', name:'Петербург', bounds:[[30,59],[31,60]], status:'installed',
    revision:'r1', installedBytes:100*mb};
  const state = {phase:'ready', rows:150, revision:'places-1',
    packs:[{id:'spb', bytes:12*mb}, {id:'other', bytes:80*mb}]};
  window.publishGraph = patch => SloiApp.onOfflinePlacesState({...state, ...patch});
  window.readyGraph = version => publishGraph({routePhase:'ready',
    routeGraph:{id:city.id, version, bounds:city.bounds, bytes:25*mb}});
  window.routeCalls = [];
  window.cancelledRoutes = [];
  window.retries = 0;
  window.AndroidHost = {
    listCityPacks() { queueMicrotask(() => SloiApp.onCityPacks({packs:[city]})); },
    listOfflinePlaces() { queueMicrotask(() => publishGraph({})); },
    prepareOfflinePlaces() { ++window.retries; },
    requestViewportBuildings() {}, cancelViewportBuildings() {},
    planOfflineRoute(id, payload) { routeCalls.push({id, request:JSON.parse(payload)}); },
    cancelOfflineRoute(id) { cancelledRoutes.push(id); }
  };
})()"""

START, END = [30.32, 59.93], [30.34, 59.94]
WALK = dict(coordinates=[[30.3204, 59.93], [30.33, 59.936], [30.3394, 59.94]],
            distance=1500, startGap=22, endGap=34, drawbridge=True)
BIKE = dict(coordinates=[START, [30.334, 59.934], END], distance=1680, startGap=0, endGap=0)


def check_package(page):
    open_panel(page, "offline")
    size = page.locator("#city-pack-list .city-pack-copy span")
    status = page.locator("#offline-route-status")
    retry = page.locator("#offline-route-retry")
    expect(size).to_contain_text("На устройстве · 112 МБ")
    expect(page.locator("#city-pack-list .city-pack-actions button").first).to_be_disabled()
    expect(status).to_be_hidden()
    page.evaluate("publishGraph({routePhase:'indexing',routeCurrent:2,routeTotal:5})")
    expect(status).to_have_text("Готовлю маршруты · 40%")
    page.evaluate("publishGraph({routePhase:'error',routeError:'Ошибка чтения'})")
    expect(status).to_contain_text("Ошибка чтения")
    retry.click()
    assert page.evaluate("window.retries") == 1
    # Only the graph changes. The places revision and city catalogue stay put.
    page.evaluate("readyGraph('v1')")
    expect(retry).to_be_hidden()
    expect(status).to_have_text("Пешком и на велосипеде без сети · 25 МБ")
    expect(size).to_contain_text("На устройстве · 137 МБ")
    page.evaluate("publishGraph({routeGraph:null})")
    expect(status).to_be_hidden()
    expect(size).to_contain_text("На устройстве · 112 МБ")
    page.evaluate("readyGraph('v2')")
    page.evaluate("closeSettingsPage()")


def deliver(page, request_id, result):
    page.evaluate("([id, data]) => SloiLocalRouting.deliver(id, data, null)", [request_id, result])


def check_routes(page):
    assert page.evaluate("""([a,b]) =>
      routingUI.openForPlace({name:'Дом',longitude:a[0],latitude:a[1]},'from') &&
      routingUI.openForPlace({name:'Парк',longitude:b[0],latitude:b[1]},'to')""", [START, END])
    submit = page.locator(".routing-submit")
    card = page.locator(".routing-option")
    markers = page.locator(".routing-draft-marker")
    expect(markers).to_have_count(2)
    expect(page.locator('.routing-draft-marker[data-endpoint="from"]')).to_have_text("А")
    expect(page.locator('.routing-draft-marker[data-endpoint="to"]')).to_have_text("Б")

    page.wait_for_function("routeCalls.length===1")
    expect(submit).to_be_disabled()
    stale = page.evaluate("routeCalls.at(-1).id")
    page.locator(".routing-cancel").click()
    expect(submit).to_be_enabled()
    assert page.evaluate("cancelledRoutes") == [stale]
    submit.click()
    replaced = page.evaluate("routeCalls.at(-1).id")
    page.evaluate("readyGraph('v3')")
    expect(page.locator(".routing-status")).to_contain_text("Пакет города изменился")
    assert page.evaluate("cancelledRoutes") == [stale, replaced]

    for mode, result, label, duration, distance in [
        ("walk", WALK, "Пешком", "≈ 19 мин", "1,5 км"),
        ("bicycle", BIKE, "На велосипеде", "≈ 7 мин", "1,7 км"),
    ]:
        count = page.evaluate("routeCalls.length")
        if mode == "walk":
            # Retry after the graph was replaced, then switch modes without
            # another submit for the bicycle leg.
            submit.click()
        else:
            page.locator(f'.routing-modes [data-mode="{mode}"]').click()
        page.wait_for_function("n=>routeCalls.length===n+1", arg=count)
        call = page.evaluate("routeCalls.at(-1)")
        assert call["request"] == {"from": START, "to": END, "mode": mode}
        deliver(page, stale, BIKE)
        deliver(page, replaced, BIKE)
        expect(card).to_have_count(0)
        expect(submit).to_be_disabled()
        deliver(page, call["id"], result)
        expect(card).to_have_count(1)
        expect(card.locator(".routing-option-top strong")).to_have_text(duration)
        expect(card.locator(".routing-start")).to_have_text("В путь")
        expect(card.locator(".routing-option-meta")).to_have_text(f"{distance} · Офлайн")
        expect(card.locator(".routing-leg-badge")).to_have_text(label)
        expect(page.locator(".routing-attribution a")).to_have_text("© OpenStreetMap")
        expect(page.locator(".routing-header .routing-submit")).to_have_accessible_name("Обновить маршрут")
        assert page.locator(".routing-actions").is_hidden()
        notes = page.locator(".routing-local-note")
        if mode == "walk":
            expect(notes).to_have_count(2)
            expect(notes.first).to_have_text("До начала пути 22 м · От конца пути до цели 34 м")
            expect(notes.last).to_contain_text("разводной мост")
            assert notes.last.evaluate("node=>node.getBoundingClientRect().bottom<=node.closest('form').getBoundingClientRect().bottom+1")
        else:
            expect(notes).to_have_count(0)
        # Keep the original pins even when the graph snapped the line to a street.
        features = page.evaluate("map.getSource('route-plan-source')._data.features")
        assert [f["properties"]["kind"] for f in features] == [mode, "endpoint", "endpoint"]
        assert [f["geometry"]["coordinates"] for f in features] == [result["coordinates"], START, END]
        page.locator(".routing-close").click()
        expect(markers).to_have_count(2)
        expect(page.locator(".routing-resume")).to_have_text(f"{duration} · {distance}")
        page.locator(".routing-resume").click()

    assert page.evaluate("routingUI.openForPlace({name:'Далеко',longitude:31.1,latitude:59.9},'to')")
    expect(page.locator(".routing-status")).to_contain_text("за пределами скачанного города")
    assert page.evaluate("routeCalls.length") == 4
    expect(card).to_have_count(0)
    assert page.evaluate("map.getSource('route-plan-source')._data.features") == []
    page.locator(".routing-close").click()
    expect(markers).to_have_count(0)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    remote, errors = [], []

    def intercept(route):
        if route.request.url.startswith(origin + "/"):
            route.continue_()
        else:
            remote.append(route.request.url)
            route.abort()

    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, has_touch=True, is_mobile=True)
            context.route("**/*", intercept)
            context.add_init_script(HOST)
            page = context.new_page()
            page.set_default_timeout(16000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            check_package(page)
            check_routes(page)
            assert not remote, remote
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Local routing UI OK: package size, offline cards, pins, bridge cancellation and coverage")


if __name__ == "__main__":
    main()
