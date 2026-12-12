"""Map buttons remain tappable with a rotated map, a pin and Android-style insets."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, load_scene_fixture, open_panel, wait_for_map


def check_controls(page, extra):
    # A bounding box alone misses buttons whose taps go to the Layers badge.
    result = page.evaluate("""extra => {
      const selectors = ['#layers-button','#compass','#locate','#recenter', ...extra];
      const boxes = [], problems = [];
      for (const selector of selectors) {
        const element = document.querySelector(selector);
        const box = element.getBoundingClientRect();
        if (getComputedStyle(element).visibility !== 'visible' || !box.width || !box.height || box.top < 32 || box.left < 0 ||
            box.bottom > innerHeight - 32 || box.right > innerWidth) problems.push([selector,box.toJSON()]);
        if (element.matches('button')) {
          const hit = document.elementFromPoint(box.x + box.width/2, box.y + box.height/2);
          if (!element.contains(hit)) problems.push([selector, 'covered by', hit?.id || hit?.className]);
        }
        for (const [other, r] of boxes) {
          if (box.left < r.right && box.right > r.left && box.top < r.bottom && box.bottom > r.top)
            problems.push([selector, 'overlaps', other]);
        }
        boxes.push([selector, box]);
      }
      return problems;
    }""", extra)
    assert not result, (page.viewport_size, result)


def check_viewport(browser, origin, width, height, theme):
    context = browser.new_context(viewport={"width": width, "height": height}, is_mobile=True,
                                  has_touch=True, color_scheme=theme, reduced_motion="reduce")
    context.route("**/*", lambda route: route.continue_()
                  if route.request.url.startswith(origin) else route.abort())
    page = context.new_page()
    page.goto(origin)
    wait_for_map(page)
    page.locator("#loading").wait_for(state="hidden")
    context.new_cdp_session(page).send("Emulation.setSafeAreaInsetsOverride", {"insets": {"top": 32}})
    page.evaluate("""() => {
      document.documentElement.style.setProperty('--native-navigation-inset', '32px');
      map.jumpTo({bearing:48, zoom:15, center:[30.32,59.9]});
      showBasemapStatus('Подложка недоступна');
      selectedPlace = {name:'Двор', latitude:59.86, longitude:30.33};
      updateRecenter();
      savedPlaces.save({name:'Дом', role:'home', address:'Дом', latitude:59.86, longitude:30.33, pinned:true});
      renderQuickBookmarks();
    }""")
    dock = ['#search-button', '#route-open', '#transport-open', '.map-scale']
    check_controls(page, dock + ['#quick-bookmarks button'])
    page.locator("#transport-open").tap()
    check_controls(page, ['#transport-panel', '.map-scale', '#connection'])
    page.evaluate("map.jumpTo({zoom:6,center:[31,61]}); updateRecenter()")
    check_controls(page, ['#transport-panel', '.map-scale', '#connection'])
    page.locator(".transport-close").tap()
    open_panel(page, "layers")
    for selector in ["#close-sheet", "#nav-settings"]:
        assert page.locator(selector).bounding_box()["y"] >= 32
    page.locator("#close-sheet").tap()
    load_scene_fixture(page)
    page.evaluate("map.jumpTo({bearing:44}); showBasemapStatus('Подложка недоступна')")
    check_controls(page, dock + ['#time-card', '#connection'])
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        origin = f"http://127.0.0.1:{server.server_port}"
        try:
            with sync_playwright() as playwright:
                browser = playwright.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                for viewport in [(568, 320, "dark"), (320, 568, "light"), (390, 844, "dark"), (740, 360, "light")]:
                    check_viewport(browser, origin, *viewport)
                browser.close()
        finally:
            server.shutdown()
    print("Map controls OK: pinned places, rotated map, transport, layers, scene and safe insets")


if __name__ == "__main__":
    main()
