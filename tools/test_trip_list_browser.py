"""A limited mixed response must not hide other tram runs or transfers."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_navigation_browser import GEO, set_ends
from test_routing_browser import TRANSIT


def trip(start, kind, number, delay=5, connection=False):
    route = deepcopy(TRANSIT["result"][0])
    departure = start + timedelta(minutes=delay)
    ride = route["stages"][1]
    ride.update(type=kind, routeNumber=str(number))
    if connection:
        route["stages"].append({**deepcopy(ride), "type": "trolley", "routeNumber": "26"})
        route.update(numTransfers=1, sumTime=route["sumTime"] + ride["time"])
    route.update(startTime=departure.isoformat(), endTime=(departure + timedelta(seconds=route["sumTime"])).isoformat())
    return route


def verify(page, queries, delayed):
    page.locator("#route-open").tap()
    page.locator('[data-mode="transit"]').tap()
    set_ends(page)
    button = page.locator(".routing-all")
    expect(button).to_be_visible()
    expect(page.locator(".routing-option").nth(1)).to_contain_text("29")
    expect(page.locator(".routing-options")).to_have_attribute("aria-busy", "true")
    assert button.evaluate("""el => {
        const r=el.getBoundingClientRect();
        return r.left>=0 && r.right<=document.querySelector('.routing-header-actions').getBoundingClientRect().left
            && el.contains(document.elementFromPoint(r.x+r.width/2,r.y+r.height/2));
    }""")
    button.tap()
    modal = page.locator(".trip-list-dialog")
    expect(modal).to_be_visible()
    search = modal.get_by_role("searchbox")
    search.fill("трамвай 45")
    expect(modal.locator(".trip-list-item")).to_have_count(0)
    assert len(delayed) == 1
    request, answer = delayed[0]
    request.fulfill(json=answer)
    rows = modal.locator(".trip-list-route")
    expect(rows).to_have_count(2, timeout=12000)
    expect(modal.locator(".trip-list-loading")).to_be_hidden()
    expect(search).to_be_focused()
    assert len(queries) == len(set(queries)) == 15, queries
    expect(modal.locator(".trip-list-warning")).to_be_visible()
    search.fill("")
    expect(rows).to_have_count(4)
    expect(modal.locator(".trip-list-timeline .trip-timeline")).to_have_count(4)
    expect(rows.first.locator(".trip-list-distance")).to_have_text("4,2 км")
    assert rows.first.evaluate("""row => {
        const inner = row.querySelector(".trip-list-timeline .trip-timeline").getBoundingClientRect();
        const style = getComputedStyle(row);
        const width = row.clientWidth - parseFloat(style.paddingLeft) - parseFloat(style.paddingRight);
        return Math.abs(inner.width - width) < 1 && inner.height > 0;
    }""")
    search.fill("45")
    rows.first.tap()
    expect(modal).to_be_hidden()
    assert not page.evaluate("routingUI.isGuiding() || gpsStarts")
    expect(page.locator(".routing-option[aria-pressed=true]")).to_contain_text("45")
    expect(page.locator(".routing-run-select")).to_have_value("1")
    button.tap()
    expect(modal).to_be_visible()
    page.evaluate("SloiApp.closeTransientUi()")
    expect(modal).to_be_hidden()
    expect(button).to_be_focused()
    assert len(queries) == 15
    page.locator(".routing-option[aria-pressed=true]").tap()
    expect(page.locator(".guide-detail")).to_contain_text("Трамвай 45")


def verify_large_list(page):
    """Keep the same row nodes across a 150-route search and status updates."""
    page.evaluate("""() => {
        const makeRoute = number => ({
            mode: "transit", provider: "spb-transit", duration: 2040, distance: 5100,
            walkingDistance: 500, transfers: 0, waitSeconds: 120,
            departureTime: Date.UTC(2026, 11, 25, 20, 0),
            arrivalTime: Date.UTC(2026, 11, 25, 20, 34),
            legs: [
                { mode: "walk", duration: 420, distance: 500 },
                { mode: "transit", type: "bus", routeNumber: String(number), duration: 1500, distance: 4600,
                  waitSeconds: 120, boardingTime: Date.UTC(2026, 11, 25, 20, 9), stops: [] },
            ],
        });
        const sample = Array.from({ length: 150 }, (_, i) => makeRoute(i + 100));
        window.largeTripList = SloiTripList.install({ onChoose: () => {}, onClose: () => largeTripList.close() });
        largeTripList.update(sample, { busy: true });
        largeTripList.open();
        const dialog = [...document.querySelectorAll(".trip-list-dialog")].at(-1);
        dialog.id = "large-trip-list";
        const list = dialog.querySelector(".trip-list-results");
        const scroll = dialog.querySelector(".trip-list-scroll");
        const anchor = list.children[100];
        scroll.scrollTop += anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top;
        anchor.firstElementChild.focus({ preventScroll: true });
        const offset = anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top;
        const mutations = new MutationObserver(() => {});
        mutations.observe(list, { childList: true, subtree: true, attributes: true });
        let reads = 0;
        const rectangles = new Map();
        for (const element of [scroll, ...list.children]) {
            const read = element.getBoundingClientRect;
            rectangles.set(element, read);
            element.getBoundingClientRect = function () { reads++; return read.call(this); };
        }
        largeTripList.update(sample.slice(), { busy: false });
        window.listPerfStatus = { reads, mutations: mutations.takeRecords().length,
            focused: document.activeElement === anchor.firstElementChild };
        mutations.disconnect();
        for (const [element, read] of rectangles) element.getBoundingClientRect = read;
        // The array can be updated in place by the route producer. A single
        // insertion above the viewport should preserve the old row and focus.
        sample.unshift(makeRoute(9000));
        largeTripList.update(sample, { busy: false });
        window.listPerfInsert = {
            same: list.children[101] === anchor,
            offset: Math.abs(anchor.getBoundingClientRect().top - scroll.getBoundingClientRect().top - offset),
            focused: document.activeElement === anchor.firstElementChild,
        };
        window.listPerfRows = [...list.children];
        // A supplemental batch should enter the live list together while
        // keeping all previously rendered rows in place.
        mutations.observe(list, { childList: true });
        const extra = Array.from({ length: 12 }, (_, i) => makeRoute(i + 20000));
        largeTripList.update([...sample, ...extra], { busy: false });
        window.listPerfBatch = mutations.takeRecords().map(record => record.addedNodes.length);
        mutations.disconnect();
        largeTripList.update(sample, { busy: false });
    }""")
    modal = page.locator("#large-trip-list")
    rows = modal.locator(".trip-list-route")
    expect(rows).to_have_count(151)
    assert page.evaluate("listPerfStatus") == {"reads": 0, "mutations": 0, "focused": True}
    assert page.evaluate("listPerfBatch") == [12]
    inserted = page.evaluate("listPerfInsert")
    assert inserted["same"] and inserted["focused"] and inserted["offset"] < 1, inserted
    search = modal.get_by_role("searchbox")
    search.fill("автобус 194")
    expect(rows).to_have_count(1)
    expect(rows.first).to_contain_text("194")
    search.fill("")
    expect(rows).to_have_count(151)
    assert page.evaluate("""() => [...document.querySelector("#large-trip-list .trip-list-results").children]
        .every((row, i) => row === listPerfRows[i])""")
    # Check the card's complete width in both themes and orientations.
    for theme, viewport in [("light", {"width": 320, "height": 568}), ("dark", {"width": 568, "height": 320})]:
        page.set_viewport_size(viewport)
        page.evaluate("(theme) => { document.documentElement.dataset.theme = theme; }", theme)
        expect(rows.first.locator(".trip-list-timeline .trip-timeline")).to_be_visible()
        assert rows.first.evaluate("""row => {
            const box = row.getBoundingClientRect();
            const distance = row.querySelector(".trip-list-distance").getBoundingClientRect();
            const bar = row.querySelector(".trip-timeline").getBoundingClientRect();
            return row.scrollWidth <= row.clientWidth + 1 && distance.right <= box.right && bar.right <= box.right
                && box.left >= 0 && box.right <= innerWidth;
        }""")
    page.evaluate("largeTripList.close(); largeTripList.update([])")
    expect(rows).to_have_count(0)
    page.evaluate("largeTripList.dispose(); delete window.largeTripList; delete window.listPerfRows")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    queries, delayed, errors = [], [], []

    def intercept(route):
        url = urlsplit(route.request.url)
        if route.request.url.startswith(origin + "/"):
            return route.continue_()
        if url.path != "/transit-api-otp/routes":
            return route.abort()
        query = parse_qs(url.query)
        start = datetime.fromisoformat(query["startTime"][0])
        types = query["transports"][0]
        queries.append(types)
        tram = trip(start, "tram", 29)
        if types == "tram":
            delayed.append((route, {"success": True, "result": [tram, trip(start, "tram", 45, 8)]}))
            return
        if types == "bus,subway":
            return route.fulfill(status=503)
        options = {
            "bus,tram,trolley,subway": [trip(start, "bus", 281), tram],
            "tram,trolley": [trip(start, "tram", 45, 12, connection=True)],
        }
        return route.fulfill(json={"success": True, "result": options.get(types, [])})

    try:
        with sync_playwright() as driver:
            browser = driver.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            page = browser.new_page(viewport={"width": 320, "height": 568}, has_touch=True, reduced_motion="reduce")
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.add_init_script(GEO)
            page.route("**/*", intercept)
            page.goto(origin)
            wait_for_map(page)
            verify(page, queries, delayed)
            verify_large_list(page)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("All trips OK: tram 45, combinations, timeline, distance, live filter, partial failure, Back, exact departure and 150 stable rows")


if __name__ == "__main__":
    main()
