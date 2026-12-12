"""Independent map panels keep controls visible on compact and keyboard-sized screens."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


def rect(page, selector):
    return page.locator(selector).evaluate("node => {const r=node.getBoundingClientRect();return [r.x,r.y,r.width,r.height]}")


def assert_rect(actual, expected):
    assert all(abs(a - b) < .1 for a, b in zip(actual, expected)), (actual, expected)


def wait_for_sheet(page, sheet_id):
    # Slow software rendering can delay the panel transition's first frame.
    page.wait_for_function("""id => {
        const sheet=document.getElementById(id);
        if (!sheet.classList.contains('is-open')) return false;
        const transform=new DOMMatrixReadOnly(getComputedStyle(sheet).transform);
        return Math.abs(transform.m41)<.01 && Math.abs(transform.m42)<.01;
    }""", arg=sheet_id)


def check_viewport(browser, origin, width, height):
    context = browser.new_context(viewport={"width": width, "height": height},
                                  is_mobile=width < 800, has_touch=True)
    context.route("**/*", lambda route: route.continue_()
                  if route.request.url.startswith(origin) else route.abort())
    page = context.new_page()
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    page.locator("#loading").wait_for(state="hidden")
    before = page.evaluate("JSON.stringify([map.getCenter(),map.getZoom(),map.getPitch(),map.getBearing(),selectedPlace])")
    if width < 800:
        page.evaluate("closeSheet();document.querySelector('.maplibregl-ctrl-attrib').classList.add('maplibregl-compact-show')")
        assert page.locator('.maplibregl-ctrl-attrib').evaluate("""node=>{
          const a=node.getBoundingClientRect();
          const overlaps=selector=>{const b=document.querySelector(selector).getBoundingClientRect();return a.left<b.right&&a.right>b.left&&a.top<b.bottom&&a.bottom>b.top};
          return a.left>=0&&a.top>=0&&a.right<=innerWidth&&!overlaps('.topbar')&&!overlaps('.bottom-nav');
        }"""), 'Expanded source credits must stay clear of map controls'
        # Source attribution is normally supplied by the remote TileJSON. This
        # fixture blocks remote requests, so add known source text to verify
        # that the existing control still exposes its credit links.
        page.evaluate("map.getSource('openmaptiles').attribution='<a href=\"https://www.openstreetmap.org/copyright\">OpenStreetMap</a>';map.fire('sourcedata',{sourceId:'openmaptiles',sourceDataType:'metadata'})")
        assert page.locator('.maplibregl-ctrl-attrib a[href*="openstreetmap"]').count() > 0
    open_panel(page, "layers")
    wait_for_sheet(page, "layers-sheet")
    assert page.locator("#search-sheet").is_hidden()
    assert page.locator("#layers-sheet").get_by_role("searchbox").count() == 0
    assert page.locator(".sheet-tabs").count() == 0
    assert page.locator("#layers-button").get_attribute("aria-controls") == "layers-sheet"
    assert page.locator("#layers-button").get_attribute("aria-expanded") == "true"
    sheet = rect(page, "#layers-sheet")
    header = rect(page, ".sheet-title")
    footer = rect(page, ".sheet-foot")
    assert sheet[1] >= -.1 and sheet[1] + sheet[3] <= height + .1
    assert page.locator("#layers-sheet").evaluate("node=>node.scrollWidth<=node.clientWidth")
    content = rect(page, "#panel-layers")
    assert content[1] >= header[1] + header[3] - .1
    assert content[1] + content[3] <= footer[1] + .1
    for row in ["[data-module='spb-bus']", "[data-layer='buildings']"]:
        title = rect(page, row + " .extension-row-title")
        toggle = rect(page, row + " .switch")
        assert title[0] + title[2] <= toggle[0] and title[2] > 180, (row, title, toggle)
        assert abs(title[1] - toggle[1]) < 8 and title[3] < 60, (row, title, toggle)

    # Long content scrolls without displacing the layer navigation.
    page.locator("#panel-layers").evaluate("""node=>{
        const fixture=document.createElement('div');fixture.id='layout-fixture';
        fixture.style.height='1800px';node.append(fixture);node.scrollTop=900;
    }""")
    assert page.locator("#panel-layers").evaluate("node=>node.scrollTop") > 0
    assert_rect(rect(page, "#layers-sheet"), sheet)
    assert_rect(rect(page, ".sheet-title"), header)
    assert_rect(rect(page, ".sheet-foot"), footer)
    open_panel(page, "search")
    wait_for_sheet(page, "search-sheet")
    assert page.locator("#layers-sheet").is_hidden()
    assert page.locator("#layers-sheet").evaluate("node=>node.inert")
    assert page.locator("#search-sheet").locator("#panel-layers").count() == 0
    assert page.locator("#search-button").get_attribute("aria-controls") == "search-sheet"
    assert page.locator("#search-button").get_attribute("aria-expanded") == "true"
    assert page.locator("#search-sheet").get_attribute("aria-hidden") == "false"
    assert page.locator("#map").evaluate("node=>node.inert")
    assert page.locator(".bottom-nav").evaluate("node=>node.inert")
    assert page.get_by_role("tab", name="Поиск", exact=True).get_attribute("aria-selected") == "true"
    assert page.get_by_role("tab", name="История", exact=True).is_visible()
    assert page.get_by_role("button", name="Моё место", exact=True).is_visible()
    assert_rect(rect(page, "#search-sheet"), [0, 0, width, height])
    search_header = rect(page, ".search-header")
    search_tabs = rect(page, "#search-tabs")
    assert page.locator("#place-query").get_attribute("placeholder") == "Поиск"
    assert page.locator("#place-query").bounding_box()["height"] >= 44
    assert page.evaluate("document.activeElement.id") == "place-query"
    focus = page.locator("#place-form").evaluate("node=>{const s=getComputedStyle(node);return {offset:s.outlineOffset,width:s.outlineWidth}}")
    assert page.locator("#place-query").evaluate("node=>getComputedStyle(node).outlineStyle") == "none"
    assert focus["offset"] == "-1px", focus
    assert focus["width"] == "1px", focus
    assert page.locator("#place-query").evaluate("node=>{const a=node.getBoundingClientRect(),b=node.closest('.search-panel').getBoundingClientRect();return a.left>=b.left&&a.right<=b.right}")
    assert page.locator("#close-search").bounding_box()["height"] >= 44

    page.locator("#place-query").evaluate("node=>node.value='Остановка'")
    page.evaluate("""renderSearchResults({query:'Остановка',places:Array.from({length:18},
        (_,i)=>({name:'Остановка '+i,latitude:59.9+i*.001,longitude:30.32})),transport:[]})""")
    assert page.locator("#place-results .place-result").count() == 18
    assert page.locator("#place-results .place-directions").count() == 18
    assert page.locator("#place-results .place-row").evaluate_all("""rows => rows.every(main => {
        const box=main.getBoundingClientRect(), direction=main.nextElementSibling;
        const route=direction.getBoundingClientRect();
        return direction.matches("button.place-directions") && box.right <= route.left &&
          route.right <= innerWidth && route.width >= 44 && route.height >= 44 && box.height >= 44;
    })""")
    assert_rect(rect(page, "#search-sheet"), [0, 0, width, height])
    form = rect(page, "#place-form")
    page.locator("#search-results-panel").evaluate("node=>node.scrollTop=node.scrollHeight")
    assert page.locator("#search-results-panel").evaluate("node=>node.scrollTop") > 0
    assert_rect(rect(page, "#place-form"), form)
    page.locator("#search-history-tab").click()
    assert page.locator("#search-history-panel").is_visible()
    assert page.locator("#search-results-panel").is_hidden()
    assert_rect(rect(page, "#search-sheet"), [0, 0, width, height])
    assert_rect(rect(page, ".search-header"), search_header)
    assert_rect(rect(page, "#search-tabs"), search_tabs)
    page.keyboard.press("Escape")
    page.locator("#search-sheet").wait_for(state="hidden")
    assert page.evaluate("document.activeElement.id") == "search-button"
    assert not page.locator("#map").evaluate("node=>node.inert")
    open_panel(page, "search")
    wait_for_sheet(page, "search-sheet")
    assert page.locator("#place-query").input_value() == "Остановка"
    assert page.locator("#place-results .place-result").count() == 18

    # Keyboard-sized viewport: scrollable results leave the input reachable.
    if width < 800 and height > 500:
        page.set_viewport_size({"width": width, "height": 330})
        page.wait_for_function("Math.abs(document.getElementById('search-sheet').offsetHeight - 330) < 1")
        reduced_sheet = rect(page, "#search-sheet")
        assert_rect(reduced_sheet, [0, 0, width, 330])
        form = rect(page, "#place-form")
        assert form[1] == search_header[1]
        assert form[1] + form[3] < 330

    assert page.evaluate("SloiApp.closeTransientUi()")
    assert page.locator("#search-sheet").get_attribute("aria-hidden") == "true"
    assert page.evaluate("document.activeElement.id") == "search-button"
    open_panel(page, "layers")
    wait_for_sheet(page, "layers-sheet")
    page.locator("#scrim").click(position={"x": 2, "y": 2}, force=True)
    # On short screens the layers panel covers the scrim. Its close button
    # remains available even when there is no uncovered map to tap.
    if page.locator("#layers-sheet").get_attribute("aria-hidden") == "false":
        page.locator("#close-sheet").click()
    assert page.evaluate("document.activeElement.id") == "layers-button"

    # The same controls and geometry work when animations are disabled.
    page.emulate_media(reduced_motion="reduce")
    open_panel(page, "search")
    wait_for_sheet(page, "search-sheet")
    assert page.evaluate("document.activeElement.id") == "place-query"
    open_panel(page, "settings")
    assert page.locator("#panel-settings").evaluate("node=>parseFloat(getComputedStyle(node).animationDuration)") < .001
    page.locator('#theme-options button[data-theme="dark"]').click()
    assert page.evaluate("document.documentElement.dataset.theme") == "dark"
    assert page.locator('#theme-options button[data-theme="dark"]').get_attribute("aria-pressed") == "true"
    assert page.evaluate("JSON.stringify([map.getCenter(),map.getZoom(),map.getPitch(),map.getBearing(),selectedPlace])") == before
    assert not errors, errors
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            for width, height in [(390, 844), (320, 568), (780, 360), (1024, 768)]:
                check_viewport(browser, f"http://127.0.0.1:{server.server_port}", width, height)
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Layout OK: full-height search, fixed input and tabs, independent scrolling, keyboard and Back focus, small viewport and reduced motion")


if __name__ == "__main__":
    main()
