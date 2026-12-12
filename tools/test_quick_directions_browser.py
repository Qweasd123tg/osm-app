"""One-tap directions from real search rows with controlled GPS and OSRM."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map
from test_layout_browser import wait_for_sheet
from test_routing_browser import ROAD


def exercise(browser, origin, width, screenshots):
    requests, errors = [], []
    context = browser.new_context(viewport={"width": width, "height": 610}, is_mobile=True, has_touch=True)
    context.add_init_script("""window.gpsCalls=0;
        Object.defineProperty(navigator, "geolocation", {value:{getCurrentPosition(ok) {
          window.gpsCalls++;
          queueMicrotask(() => ok({coords:{longitude:30.32,latitude:59.85}}));
        }}});""")

    def handle(route):
        url = route.request.url
        if url.startswith(origin):
            route.continue_()
        elif "routing.openstreetmap.de/routed-" in url:
            requests.append(urlsplit(url).path.split("/")[-1])
            route.fulfill(json=ROAD)
        else:
            route.abort()

    context.route("**/*", handle)
    page = context.new_page()
    page.set_default_timeout(10000)
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    open_panel(page, "search")
    wait_for_sheet(page, "search-sheet")

    def capture(name):
        if screenshots:
            page.screenshot(path=screenshots / f"{width}-{name}.png")

    def verify_route(name, target):
        page.locator(".routing-option").first.wait_for()
        expect(page.locator("#routing-from")).to_have_value("Моё место")
        expect(page.locator("#routing-to")).to_have_value(name)
        assert page.locator("#place-card").is_hidden()
        assert requests[-1] == "30.32,59.85;" + target, requests
        assert page.evaluate("gpsCalls") == len(requests)
        assert page.evaluate("SloiApp.closeTransientUi()")
        wait_for_sheet(page, "search-sheet")

    page.evaluate("""() => {
      savedPlaces.save({name:'Эрмитаж',role:'favorite',address:'Дворцовая площадь, Санкт-Петербург',
        latitude:59.94,longitude:30.31});
      rememberSearch({kind:'query',query:'Музей'});
      rememberSearch({kind:'transport',title:'Автобус 26',query:'автобус 26',transportType:'bus',number:'26',routeId:'26'});
      rememberSearch({kind:'place',title:'Сквер',query:'Сквер',latitude:59.86,longitude:30.33});
    }""")
    recent = page.locator("#search-recent")
    expect(recent.locator(".place-directions")).to_have_count(1)
    capture("recent")
    page.locator('#search-shortcuts [data-shortcut="home"]').tap()
    expect(recent.locator(".place-directions")).to_have_count(0)
    field = page.locator("#place-query")
    field.fill("59.86, 30.33")
    results = page.locator("#place-results")
    results.locator(".place-row").first.wait_for()
    expect(results.locator(".place-directions")).to_have_count(0)
    page.locator("#search-saved-tab").tap()
    page.locator("#search-results-tab").tap()
    expect(results.locator(".place-directions")).to_have_count(1)
    page.locator("#clear-query").tap()
    expect(recent.locator(".place-directions")).to_have_count(1)
    recent.locator(".place-directions").tap()
    verify_route("Сквер", "30.33,59.86")
    assert field.input_value() == ""
    assert page.evaluate("searchHistory.list().length") == 3

    page.locator("#search-saved-tab").tap()
    saved = page.locator("#saved-places-list")
    capture("saved")
    saved.locator(".place-directions").tap()
    verify_route("Эрмитаж", "30.31,59.94")
    expect(saved).to_be_visible()
    expect(saved.get_by_role("button", name="Изменить «Эрмитаж»")).to_be_visible()
    assert page.evaluate("searchHistory.list().length") == 3
    page.locator("#search-results-tab").tap()

    # The late provider prepends another place while the pointer is down.
    page.evaluate("""() => {
      document.querySelector('#place-query').value='Невский';
      rememberSearch({kind:'query',query:'Невский'});
      window.initial = {query:'Невский',places:Array.from({length:14}, (_,i) => ({
        name:'Невский проспект, '+(i+1)+', Санкт-Петербург', longitude:30.33,latitude:(59860+i)/1000
      })),transport:[
        {id:'bus26',transportType:'bus',settings:{route:'26',routeId:'26'}},
        {id:'metro2',kind:'metro_station',name:'Невский проспект',subtitle:'Метро · Линия 2',
         latitude:59.93,longitude:30.32,lines:[{color:'#1964bb'}]},
        {id:'stop1',kind:'bus_stop',name:'Казанский собор',subtitle:'Остановка · Санкт-Петербург',
         latitude:59.92,longitude:30.32}]};
      renderSearchResults(initial);
    }""")
    assert page.evaluate("visibleSearchCount") == 17
    assert results.locator("button button, .transport-result + .place-directions").count() == 0
    expect(results.locator(".place-directions")).to_have_count(16)
    capture("results")
    panel = page.locator("#search-results-panel")
    panel.evaluate("el => el.scrollTop=250")
    target = results.locator(".place-directions").nth(7)
    target.focus()
    page.evaluate("window.focused = document.activeElement; renderSearchResults(initial)")
    assert page.evaluate("document.activeElement === focused")
    scroll = panel.evaluate("el => el.scrollTop")
    assert scroll > 0
    box = target.bounding_box()
    page.mouse.move(box["x"] + 22, box["y"] + 22)
    page.mouse.down()
    page.evaluate("""renderSearchResults({...initial, places:[
        {name:'Невская площадь',latitude:59.9,longitude:30.4}, ...initial.places]})""")
    assert page.evaluate("document.activeElement === focused")
    page.mouse.up()
    verify_route("Невский проспект, 8, Санкт-Петербург", "30.33,59.867")
    expect(field).to_have_value("Невский")
    assert panel.evaluate("el => el.scrollTop") == scroll
    assert page.evaluate("document.activeElement.classList.contains('place-directions')")
    assert page.evaluate("visibleSearchCount") == 18
    assert page.evaluate("searchHistory.list().filter(e=>e.query==='Невский').map(e=>e.kind)") == ["place"]
    results.locator(".place-row").first.tap()
    expect(page.locator("#place-title")).to_have_text("Невская площадь")
    assert len(requests) == 3
    assert page.evaluate("SloiApp.closeTransientUi()")
    wait_for_sheet(page, "search-sheet")
    panel.evaluate("el => el.scrollTop=el.scrollHeight")
    capture("stations")
    for kind, name, coords in [("metro_station", "Невский проспект", "30.32,59.93"),
                               ("bus_stop", "Казанский собор", "30.32,59.92")]:
        results.locator(f'[data-place-kind="{kind}"] + .place-directions').tap()
        verify_route(name, coords)
        assert page.evaluate("searchHistory.list()[0].placeKind") == kind
    assert len(requests) == 5
    page.locator("#search-history-tab").tap()
    history = page.locator("#search-history-list")
    history_order = page.evaluate("searchHistory.list()")
    expect(history.locator(".place-directions")).to_have_count(sum(e["kind"] == "place" for e in history_order))
    assert history.locator(".place-directions").evaluate_all("""buttons => buttons.every(button => {
      const main = button.previousElementSibling.getBoundingClientRect();
      const route = button.getBoundingClientRect(), remove = button.nextElementSibling.getBoundingClientRect();
      return route.width >= 44 && main.right <= route.left && route.right <= remove.left && remove.right <= innerWidth;
    })""")
    capture("history")
    history.get_by_role("button", name="Маршрут до «Сквер»", exact=True).tap()
    verify_route("Сквер", "30.33,59.86")
    expect(history).to_be_visible()
    assert page.evaluate("searchHistory.list()") == history_order
    assert not errors, errors
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    if args.screenshots:
        args.screenshots.mkdir(parents=True, exist_ok=True)
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                for width in (320, 390):
                    exercise(browser, f"http://127.0.0.1:{server.server_port}", width, args.screenshots)
                browser.close()
        finally:
            server.shutdown()
    print("Quick directions OK: places, recent, saved, station, stop, GPS, late results and Back")


if __name__ == "__main__":
    main()
