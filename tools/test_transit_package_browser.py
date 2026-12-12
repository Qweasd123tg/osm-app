"""Downloaded portal catalogue, address priority and an entirely local A to B journey."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


ORIGIN = "https://appassets.androidplatform.net/transit-pack/"
HOST = """(() => {
  window.actions=[];window.queries=[];window.online=true;
  Object.defineProperty(navigator,'onLine',{get:()=>window.online});
  window.pack={version:'t-abc',routes:3,directions:3,stops:3,bytes:78912,savedAt:1796000000000};
  window.AndroidHost={
    getTransitPackState(){return JSON.stringify({record:localStorage.packed?pack:null,phase:'idle'})},
    transitPackAction(action){actions.push(action);if(action==='delete'){delete localStorage.packed;SloiApp.onTransitPack({record:null,phase:'idle'})}},
    searchPlaces(raw){
      const r=JSON.parse(raw);queries.push(r.query);
      queueMicrotask(()=>SloiApp.onPlacesReady(r.requestId,[{display_name:"Невский проспект 28",latitude:59.9358,longitude:30.326}]));
    }, cancelPlaceSearch(){}
  };
  Object.defineProperty(navigator,'geolocation',{value:{}});
})()"""
STOPS = {"1": ["Невский проспект", 30.325, 59.935], "2": ["Литейный", 30.344, 59.933],
         "3": ["Площадь Восстания", 30.359, 59.931]}
ROUTES = [{"id": str(100 + n), "number": str(n), "type": "bus", "circular": False,
           "directions": [{"id": 1, "stops": list(STOPS), "seconds": [0, 160, 420]}]} for n in [24, 27, 191]]


def route_data(route):
    items = []
    for i, (a, b) in enumerate([("1", "2"), ("2", "3")]):
        row = {"Order": i + 1, "Shape": ",".join(f"{STOPS[id][1]} {STOPS[id][2]}" for id in [a, b])}
        for key, id in [("StartStop", a), ("FinishStop", b)]:
            row[key + "Id"] = int(id)
            row[key + "Name"], row[key + "Longitude"], row[key + "Latitude"] = STOPS[id]
        items.append(row)
    return {"TransportType": "bus", "RouteId": int(route["id"]), "Number": route["number"], "Circular": False,
            "Directions": [{"Direction": 1, "Items": items}]}


def check(page, external):
    open_panel(page, "offline")
    page.locator("#transit-pack-download").click()
    assert page.evaluate("actions") == ["download"]
    page.evaluate("SloiApp.onTransitPack({record:null,phase:'build',done:22,total:100})")
    expect(page.locator("#transit-pack-status")).to_contain_text("22%")
    page.locator("#transit-pack-download").click()
    assert page.evaluate("actions.at(-1)") == "cancel"
    page.evaluate("SloiApp.onTransitPack({record:null,phase:'idle'})")
    page.locator("#transit-pack-import").click()
    assert page.evaluate("actions.at(-1)") == "import"
    page.evaluate("localStorage.packed='yes';SloiApp.onTransitPack({record:pack,phase:'idle'})")
    expect(page.locator("#transit-pack-status")).to_contain_text("3 маршрута")
    assert page.evaluate("SloiTransitCatalog.available()")
    page.locator("#transit-pack-download").click()
    page.evaluate("SloiApp.onTransitPack({record:pack,phase:'idle',error:'Архив повреждён'})")
    assert page.evaluate("SloiTransitCatalog.available()")
    assert page.locator("#panel-offline").evaluate("p=>p.scrollWidth<=p.clientWidth")
    page.reload()
    wait_for_map(page)
    open_panel(page, "search")
    query = page.locator("#place-query")
    query.fill("191")
    page.locator('.transport-result[data-search-result$=":291"]').wait_for()
    assert not page.evaluate("queries.includes('191')"), "Number from the catalogue must not trigger a geocoder request"
    page.evaluate("map.jumpTo({center:[30.325,59.935],zoom:15})")
    query.fill("Невский проспект")
    page.locator("#place-results [data-place-kind=bus_stop]").first.wait_for()
    expect(page.locator("#place-results button").first).to_contain_text("Невский проспект 28")
    query.fill("остановка Невский проспект")
    expect(page.locator("#place-results button").first).to_have_attribute("data-place-kind", "bus_stop")
    expect(page.locator("#place-results button").first).to_contain_text("24, 27, 191 → Литейный")
    expect(page.locator("#place-results")).to_have_attribute("aria-busy", "false")
    assert not page.evaluate("queries.includes('остановка Невский проспект')")
    query.fill("метро Купчино")
    expect(page.locator("#place-results button").first).to_have_attribute("data-place-kind", "metro_station")
    expect(page.locator("#place-results")).to_have_attribute("aria-busy", "false")
    assert not page.evaluate("queries.includes('метро Купчино')")
    page.evaluate("window.online=false;dispatchEvent(new Event('offline'))")
    query.fill("автобус 191")
    page.locator(".transport-result").first.click()
    expect(page.locator("#transport-route-title")).to_have_text("Автобус 191")
    expect(page.locator("[data-route-stop]")).to_have_count(3)
    page.locator("[data-route-close]").click()
    page.evaluate("window.online=true;dispatchEvent(new Event('online'))")
    page.evaluate("""() => {
      routingUI.openForPlace({name:'Невский',latitude:59.935,longitude:30.325},'from');
    }""")
    page.locator('[data-mode="transit"]').click()
    page.locator(".routing-parameters > summary").click()
    page.locator("#routing-local-only").check()
    expect(page.locator("#routing-departure")).to_be_hidden()
    for mode in ["trolley", "tram", "subway"]:
        page.locator("#routing-transport-" + mode).uncheck()
    # Select the destination only once the trip is explicitly offline.
    page.evaluate("routingUI.openForPlace({name:'Площадь Восстания',latitude:59.931,longitude:30.359},'to')")
    expect(page.locator(".routing-option")).to_have_count(1)
    expect(page.locator(".routing-option")).to_contain_text("24, 27, 191")
    expect(page.locator(".routing-option")).to_contain_text("7 мин")
    expect(page.locator(".routing-local-note")).to_contain_text("без учёта ожидания")
    assert not page.locator(".routing-option-arrival").count()
    page.locator(".routing-save").click()
    page.get_by_label("Название маршрута").fill("Невский без сети")
    page.locator(".journey-editor").get_by_label("На главный экран").check()
    page.locator(".journey-submit").click()
    page.reload()
    wait_for_map(page)
    page.locator("#quick-bookmarks").get_by_text("Невский без сети").click()
    expect(page.locator(".routing-option")).to_contain_text("24, 27, 191")
    expect(page.locator("#routing-local-only")).to_be_checked()
    page.locator(".routing-option").click()
    expect(page.locator(".guide-run strong")).to_have_text(["24", "27", "191"])
    expect(page.locator(".guide-run span")).to_have_count(0)
    expect(page.locator(".guide-left")).to_contain_text("7 мин")
    assert page.locator(".guide-runs").evaluate("row=>row.scrollWidth<=row.clientWidth")
    page.locator(".guide-run").last.click()
    expect(page.locator(".guide-title")).to_contain_text("Автобус 191")
    page.locator(".guide-stop").click()
    assert not external, external
    page.evaluate("window.online=false;dispatchEvent(new Event('offline'))")
    open_panel(page, "offline")
    expect(page.locator("#transit-pack-download")).to_be_disabled()
    expect(page.locator("#transit-pack-import")).to_be_enabled()
    page.locator("#transit-pack-remove").click()
    assert page.evaluate("SloiTransitCatalog.available()")
    page.locator("#transit-pack-remove").click()
    assert not page.evaluate("SloiTransitCatalog.available()")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    url = f"http://127.0.0.1:{server.server_port}"
    errors, calls = [], []

    def intercept(route):
        target = route.request.url
        if target.startswith(url):
            route.continue_()
        elif target.startswith(ORIGIN):
            path = target.rsplit("/", 1)[1].split(".")[0]
            result = {"stops": STOPS, "routes": ROUTES} if path == "index" else route_data(next(r for r in ROUTES if r["id"] == path))
            route.fulfill(json=result, headers={"Access-Control-Allow-Origin": "*"})
        else:
            if "transport.orgp.spb.ru" in target or "routing.openstreetmap.de" in target:
                calls.append(target)
            route.abort()

    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(is_mobile=True, has_touch=True, viewport={"width": 320, "height": 740})
            page.add_init_script(HOST)
            page.set_default_timeout(10000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.route("**/*", intercept)
            page.goto(url); wait_for_map(page)
            check(page, calls)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Transit pack OK: import, cancel, stale update, priority, three numbers on one offline card, guidance and deletion")


if __name__ == "__main__":
    main()
