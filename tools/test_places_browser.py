"""Verify real mobile interactions with all external HTTP blocked, including a process-style reload."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


def main():
    args = argparse.ArgumentParser()
    args.add_argument("--chromium")
    chromium = args.parse_args().chromium
    root = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(root)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 360, "height": 780}, is_mobile=True, has_touch=True)
            context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
            context.add_init_script("""
                window.queries=[];window.shares=[];window.copies=[];
                window.AndroidHost={
                  copyCoordinates:(...args)=>copies.push(args), sharePlace:(...args)=>shares.push(args),
                  listCityPacks(){},isDarkTheme:()=>false,setSystemBarTheme(){},haptic(){},
                  searchPlaces(raw){const r=JSON.parse(raw); queries.push(r.query);
                   setTimeout(()=>SloiApp.onPlacesError(r.requestId,'Нет соединения'),20)},
                  cancelPlaceSearch(){}
                };
            """)
            errors = []
            page = context.new_page()
            page.set_default_timeout(10000)
            page.on("pageerror", lambda e: errors.append(str(e)))
            page.goto(origin)
            wait_for_map(page)
            page.evaluate("map.jumpTo({center:[30.332,59.934],zoom:16,pitch:20,bearing:18}) && null")
            open_panel(page, "search")
            field = page.locator("#place-query")
            field.fill("м. Невский")
            station = page.locator("#place-results [data-place-kind=metro_station]").first
            station.wait_for()
            page.wait_for_function("!searchLoading")
            assert page.locator("#place-status").inner_text() == ""
            station.click()
            page.wait_for_function("!map.isMoving()")
            assert "Московско-Петроградская" in page.locator("#place-subtitle").inner_text()
            assert page.locator("#place-entrances button").count() >= 4
            page.locator("#place-entrances").get_by_role("button", name="Вход/выход №1", exact=True).click()
            page.wait_for_function("!map.isMoving()")
            assert "№1" in page.locator("#place-subtitle").inner_text()
            # A temporary overlay must preserve the selected entrance, its
            # navigation trail and the camera, not just the map pin.
            pos = page.evaluate("[...map.getCenter().toArray(), map.getZoom(), map.getPitch(), map.getBearing()]")
            for overlay in ["settings", "layers"]:
                page.evaluate("panel => openSheet(panel)", overlay)
                assert page.locator("#place-card").is_hidden()
                assert page.evaluate("SloiApp.closeTransientUi()")
                page.locator("#place-card").wait_for(state="visible")
                assert "№1" in page.locator("#place-subtitle").inner_text()
                assert page.evaluate("[...map.getCenter().toArray(), map.getZoom(), map.getPitch(), map.getBearing()]") == pos
            # Android Back retraces entrance -> station -> original results.
            # It should not fire the remote geocoder or pop up the keyboard.
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#place-entrances button").count() >= 4
            assert "Московско-Петроградская" in page.locator("#place-subtitle").inner_text()
            page.keyboard.press("Escape")
            assert page.locator("#search-sheet").get_attribute("aria-hidden") == "false"
            assert field.input_value() == "м. Невский"
            assert page.evaluate("document.activeElement.id !== 'place-query' && queries.length === 0")
            station.click()
            page.locator("#place-entrances").get_by_role("button", name="Вход/выход №1", exact=True).click()
            page.wait_for_function("!map.isMoving()")
            point = page.evaluate("[selectedPlace.latitude,selectedPlace.longitude]")
            assert point == [59.9345848, 30.3306897]
            assert page.evaluate("map.getBearing()") == 18
            page.locator("#place-coordinates").click()
            page.get_by_role("button", name="Поделиться местом").click()
            assert page.evaluate("copies[0]") == point
            assert page.evaluate("shares[0].slice(1)") == point
            assert "№1" in page.evaluate("shares[0][0]")
            page.locator("#place-actions .place-bookmark").click()
            page.locator("#save-place-roles [data-role=home]").click()
            page.locator("#submit-place").click()
            assert page.locator("#place-title").inner_text() == "Дом"
            assert "№1" in page.locator("#place-subtitle").inner_text()
            page.reload()
            wait_for_map(page)
            open_panel(page, "search")
            page.locator('#search-shortcuts [data-shortcut="home"]').click()
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate("queries.length") == 0
            assert page.evaluate("[selectedPlace.latitude,selectedPlace.longitude]") == point
            page.locator("#place-actions .place-to").click()
            assert page.locator("#routing-to").input_value() == "Дом"
            assert page.evaluate("map.getLayoutProperty('selected-location','visibility')") == "none"
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.evaluate("map.getLayoutProperty('selected-location','visibility')") == "visible"
            open_panel(page, "search")
            page.locator('#search-shortcuts [data-shortcut="work"]').click()
            page.get_by_role("button", name="Выбрать на карте").click()
            assert page.locator("#point-picker").is_visible()
            page.evaluate("map.jumpTo({center:[30.308,59.923]}) && null")
            page.locator("#picker-confirm").click()
            assert page.locator('#save-place-roles [data-role="work"]').get_attribute("aria-pressed") == "true"
            page.locator("#submit-place").click()
            assert page.locator("#place-title").inner_text() == "Работа"
            assert page.evaluate("savedPlaces.list().length") == 2
            page.locator("#place-dismiss").click()
            assert page.evaluate("selectedPlace===null")
            open_panel(page, "search")
            field.fill("59.92, 30.28")
            # Android WebView can finish restoring its height during flyTo.
            page.set_viewport_size({"width": 360, "height": 382})
            page.locator("#place-results button").first.click()
            page.set_viewport_size({"width": 360, "height": 780})
            page.wait_for_function("!map.isMoving() && map.getCenter().distanceTo({lng:30.28,lat:59.92}) < 1")
            assert page.evaluate("queries.length") == 0
            page.locator("#place-actions").get_by_role("button", name="Отсюда").click()
            assert page.locator("#routing-from").input_value() != "Моё место"
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#place-card").is_visible()
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#search-results-panel").is_visible() and field.input_value() == "59.92, 30.28"
            open_panel(page, "search")
            page.locator("#search-saved-tab").click()
            page.get_by_role("button", name="Изменить «Работа»").click()
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#search-saved-panel").is_visible()
            assert not page.locator("#place-card").is_visible()
            page.get_by_role("button", name="Изменить «Работа»").click()
            page.set_viewport_size({"width": 320, "height": 330})
            page.locator('#save-place-roles [data-role="favorite"]').click()
            page.locator("#save-place-name").fill("Точка <метка>")
            assert page.locator("#place-card").evaluate("n=>n.scrollWidth<=n.clientWidth")
            page.locator("#submit-place").click()
            page.set_viewport_size({"width": 360, "height": 780})
            assert "Точка <метка>" in page.locator("#place-title").inner_text()
            assert page.locator("#place-title *").count() == 0
            page.locator("#place-actions .place-bookmark").click()
            page.locator("#remove-place").click()
            assert page.evaluate("savedPlaces.list().length") == 2
            page.locator("#remove-place").click()
            assert page.evaluate("savedPlaces.list().length") == 1
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#search-saved-panel").is_visible()
            # Android's geo: external intent must supersede a pending assignment.
            page.locator("#search-results-tab").click()
            assert field.input_value() == "59.92, 30.28"
            page.locator("#clear-query").click()
            page.locator('#search-shortcuts [data-shortcut="work"]').click()
            page.get_by_role("button", name="Выбрать на карте").click()
            assert page.evaluate("SloiApp.openGeo('geo:0,0?q=59.925,30.311(Садовая)')")
            page.wait_for_function("!map.isMoving()")
            assert not page.locator("#save-place-form").is_visible()
            assert page.locator("#place-title").inner_text() == "Садовая"
            page.locator("#place-dismiss").click()
            # A long touch works even when WebView never supplies contextmenu.
            cdp = context.new_cdp_session(page)
            points = [{"x": 130, "y": 220, "id": 3}]
            cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": points})
            # WebView may dispatch a control's blur right after the map received
            # pointerdown. Only losing the window or the gesture may cancel it.
            page.evaluate("document.querySelector('#place-dismiss').dispatchEvent(new FocusEvent('blur'))")
            page.wait_for_function("placesUI.isOpen()")
            cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})
            page.wait_for_function("!map.isMoving() && selectedPlace && Math.abs(map.getCenter().lat-selectedPlace.latitude)<1e-5")
            assert page.locator("#place-card").is_visible()
            assert page.locator(".maplibregl-popup").count() == 0
            selected = page.evaluate("({camera:map.getCenter(),point:selectedPlace,pointer:map.project([selectedPlace.longitude,selectedPlace.latitude]),insets:map.getPadding()})")
            assert abs(selected["camera"]["lat"]-selected["point"]["latitude"]) < 1e-5, selected
            page.locator("#place-dismiss").click()
            cdp.send("Input.dispatchTouchEvent", {"type": "touchStart", "touchPoints": points})
            cdp.send("Input.dispatchTouchEvent", {"type": "touchMove", "touchPoints": [{"x": 190, "y": 200, "id": 3}]})
            page.wait_for_timeout(620)
            cdp.send("Input.dispatchTouchEvent", {"type": "touchEnd", "touchPoints": []})
            assert not page.locator("#place-card").is_visible(), "Pan must not select a point"
            # Test a category without any places first. It may already contain trips.
            page.set_viewport_size({"width": 320, "height": 650})
            open_panel(page, "search")
            page.locator("#search-saved-tab").click()
            saved = page.locator("#saved-places-list")
            saved.get_by_role("button", name="Создать категорию").click()
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert saved.is_visible() and saved.locator("input").count() == 0
            saved.get_by_role("button", name="Создать категорию").click()
            name = saved.get_by_role("textbox", name="Название категории")
            name.fill("Прогулки")
            name.press("Enter")
            categories = page.locator("#bookmark-category-filter")
            group = categories.input_value()
            assert group and group != "*"
            assert saved.locator(".place-row").count() == 0
            page.locator("#add-saved-place").click()
            field.fill("59.93, 30.3")
            page.locator("#place-results button").first.click()
            assert page.locator("#save-place-category").input_value() == group
            page.locator("#save-place-form").get_by_role("button", name="Создать категорию").click()
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#save-place-category").input_value() == group
            page.locator("#save-place-name").fill("Сквер")
            page.locator("#save-place-pinned").check()
            page.locator("#submit-place").click()
            page.wait_for_function("savedPlaces.list().some(p => p.name === 'Сквер' && p.pinned)")
            page.reload()
            wait_for_map(page)
            open_panel(page, "search")
            page.locator("#search-saved-tab").click()
            categories.select_option(label="Без категории")
            assert saved.locator(".place-row strong").all_text_contents() == ["Дом"]
            categories.select_option(value=group)
            assert saved.locator(".place-row strong").all_text_contents() == ["Сквер"]
            saved.get_by_role("button", name="Изменить категорию").click()
            name.fill("Выходные <парк>")
            assert saved.evaluate("n => n.scrollWidth <= n.clientWidth")
            saved.get_by_role("button", name="Сохранить категорию").click()
            # Дом was saved at «Вход/выход №1», so the prefix also matches its address.
            assert page.evaluate("savedPlaces.matching('выход').map(p => p.name)") == ["Дом", "Сквер"]
            assert page.evaluate("savedPlaces.matching('выходные парк').map(p => p.name)") == ["Сквер"]
            assert page.evaluate("savedPlaces.matching('прогулки').length") == 0
            saved.get_by_role("button", name="Изменить категорию").click()
            saved.get_by_role("button", name="Удалить категорию").click()
            saved.get_by_role("button", name="Подтвердить удаление категории").click()
            assert saved.locator(".place-row strong").all_text_contents() == ["Дом", "Сквер"]
            assert page.evaluate("savedPlaces.list().some(p => p.name === 'Сквер' && p.pinned && !p.categoryId)")
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Places OK: offline metro and entrances, saved points, native actions, both route endpoints, IME, intents and long touch")


if __name__ == "__main__":
    main()
