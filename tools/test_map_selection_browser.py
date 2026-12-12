"""Long touch, late compatibility mouse events, cancellation and manual camera input."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import camera, move_touches, same_center, send_touch, set_camera


def exercise(page, cdp):
    wait_for_map(page)
    set_camera(page)
    start = [(130, 220)]
    original = camera(page)
    send_touch(cdp, "touchStart", start)
    send_touch(cdp, "touchCancel", [])
    page.wait_for_timeout(650)
    assert not page.evaluate("placesUI.isOpen()")
    same_center(original, camera(page))

    # Android can cancel a pointer even after the hold selected a place.
    send_touch(cdp, "touchStart", start)
    page.wait_for_function("placesUI.isOpen()")
    send_touch(cdp, "touchCancel", [])
    page.wait_for_timeout(320)
    same_center(original, camera(page))
    page.locator("#place-dismiss").click()

    # Chromium schedules compatibility mouse events on either side of the
    # next animation frame. Replay the late ordering deterministically.
    send_touch(cdp, "touchStart", start)
    page.wait_for_function("placesUI.isOpen()")
    page.evaluate("""() => {
      window.delayMouse = true;
      window.replayed = false;
      map.once("movestart", () => queueMicrotask(() => {
        for (const type of ["mousedown", "mouseup", "click"]) {
          map.getCanvas().dispatchEvent(new MouseEvent(type, {clientX:130, clientY:220,
            view:window, bubbles:true, cancelable:true, button:0, buttons:type==="mousedown"?1:0}));
        }
        window.replayed = true;
      }));
    }""")
    send_touch(cdp, "touchEnd", [])
    page.wait_for_function("window.replayed && !map.isMoving()")
    page.evaluate("window.delayMouse = false")
    assert page.evaluate("""placesUI.isOpen() && map.getCenter().distanceTo(
        {lng:selectedPlace.longitude,lat:selectedPlace.latitude}) < 1""")
    page.locator("#place-dismiss").click()

    # A long press that turns into a drag must keep the user's pan.
    set_camera(page)
    send_touch(cdp, "touchStart", start)
    page.wait_for_function("placesUI.isOpen()")
    move_touches(page, cdp, start, [(240, 260)])
    send_touch(cdp, "touchEnd", [])
    page.wait_for_timeout(350)
    page.wait_for_function("!map.isMoving()")
    assert page.evaluate("""map.getCenter().distanceTo({lng:30.32,lat:59.9}) > 5 &&
      map.getCenter().distanceTo({lng:selectedPlace.longitude,lat:selectedPlace.latitude}) > 5""")

    # A real mouse drag still starts a new interaction after the touch.
    before = camera(page)
    page.mouse.move(140, 300)
    page.mouse.down()
    page.mouse.move(225, 300, steps=7)
    page.mouse.up()
    page.wait_for_function("!map.isMoving()")
    assert abs(camera(page)["center"][0] - before["center"][0]) > 1e-5


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        origin = f"http://127.0.0.1:{server.server_port}"
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                context = browser.new_context(viewport={"width": 360, "height": 780}, is_mobile=True, has_touch=True)
                context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
                context.add_init_script("""for (const type of ["mousedown", "mouseup", "click"]) {
                  window.addEventListener(type, event => {
                    if (window.delayMouse && event.isTrusted) event.stopImmediatePropagation();
                  }, true);
                }""")
                page = context.new_page()
                page.set_default_timeout(10000)
                errors = []
                page.on("pageerror", lambda e: errors.append(str(e)))
                page.goto(origin)
                exercise(page, context.new_cdp_session(page))
                assert not errors, errors
                browser.close()
        finally:
            server.shutdown()
    print("Map selection OK: long press, delayed mouse events, pointer cancellation and manual pan")


if __name__ == "__main__":
    main()
