"""Bookmark editor actions, keyboard clearance and inline category persistence."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import expect, sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


def check_actions(page, selectors):
    # Playwright click() scrolls first, which can conceal a clipped action.
    page.wait_for_function("""selectors => selectors.every(selector => {
      const node = document.querySelector(selector);
      const r = node.getBoundingClientRect();
      return r.height >= 44 && r.top >= 0 && r.bottom <= innerHeight &&
        [r.top + 1, r.bottom - 1].every(y => node.contains(document.elementFromPoint(r.x + r.width / 2, y)));
    })""", arg=selectors)


def fail_write(page, storage_key, skip=0):
    page.evaluate("""([target, skip]) => {
      const write = Storage.prototype.setItem;
      Storage.prototype.setItem = function (key, text) {
        if (key === target && skip-- === 0) {
          Storage.prototype.setItem = write;
          throw new Error("Storage full");
        }
        return write.call(this, key, text);
      };
    }""", [storage_key, skip])


def exercise(browser, origin, width, screenshots):
    context = browser.new_context(viewport={"width": width, "height": 700}, is_mobile=True, has_touch=True)
    context.route("**/*", lambda r: r.continue_() if r.request.url.startswith(origin) else r.abort())
    page = context.new_page()
    page.set_default_timeout(10000)
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))

    def capture(name):
        if screenshots:
            page.screenshot(path=screenshots / f"{width}-{name}.png")

    page.goto(origin)
    wait_for_map(page)
    open_panel(page, "search")
    page.locator("#search-saved-tab").click()
    page.locator("#add-saved-place").click()
    page.get_by_role("button", name="Выбрать на карте").click()
    page.locator("#picker-confirm").click()
    page.set_viewport_size({"width": width, "height": 300})
    editor = page.locator("#save-place-form")
    name = editor.locator("#save-place-name")
    submit = editor.locator("#submit-place")
    actions = ["#place-dismiss", "#submit-place"]
    check_actions(page, actions)
    name.fill("")
    submit.click()
    expect(page.locator("#place-feedback")).to_have_text("Введите название")
    expect(name).to_be_focused()
    name.fill("Сквер")
    page.set_viewport_size({"width": width, "height": 700})
    editor.locator(".bookmark-style-summary").click()
    editor.locator(".bookmark-style-input").fill("🌳БЦ")
    editor.locator(".bookmark-style-color[aria-label='Зелёный']").click()
    expect(editor.locator(".bookmark-style-preview")).to_have_text("🌳БЦ")
    capture("place-style")
    editor.locator(".bookmark-style-summary").click()
    page.set_viewport_size({"width": width, "height": 300})
    editor.get_by_role("button", name="Создать категорию").click()
    category = editor.get_by_role("textbox", name="Название категории")
    alert = editor.get_by_role("alert")
    category.fill("   ")
    submit.click()
    expect(alert).to_have_text("Введите название категории")
    expect(category).to_be_focused()
    check_actions(page, actions)
    capture("category-error")
    assert page.evaluate("!savedPlaces.list().length && !savedPlaces.categories().length")
    category.fill("Друзья")
    check_actions(page, actions + [".bookmark-pin"])
    capture("category-ready")
    if width == 320:
        # Reject the place write once, after the category itself was stored.
        fail_write(page, "sloi-saved-places", skip=1)
        submit.click()
        expect(page.locator("#place-feedback")).to_contain_text("Не удалось сохранить")
        assert page.evaluate("!savedPlaces.list().length && savedPlaces.categories().length === 1")
        check_actions(page, actions)
    submit.click()
    expect(editor).to_be_hidden()
    page.set_viewport_size({"width": width, "height": 700})
    page.reload()
    wait_for_map(page)
    groups, places = page.evaluate("[savedPlaces.categories(), savedPlaces.list()]")
    assert len(groups) == len(places) == 1
    assert groups[0]["name"] == "Друзья" and places[0]["name"] == "Сквер"
    assert places[0]["categoryId"] == groups[0]["id"]
    assert places[0]["marker"] == {"text": "🌳БЦ", "color": "#25824d"}
    page.wait_for_function("map.hasImage('bookmark-text-1f333_411_426-6')")
    open_panel(page, "search")
    page.locator("#search-saved-tab").click()
    page.get_by_role("button", name="Изменить «Сквер»").click()
    page.set_viewport_size({"width": width, "height": 300})
    editor.get_by_role("button", name="Создать категорию").click()
    category.fill("друзья")
    submit.click()
    expect(alert).to_have_text("Это название уже занято")
    assert page.evaluate("SloiApp.closeTransientUi()")
    expect(editor.locator("#save-place-category")).to_have_value(groups[0]["id"])
    check_actions(page, actions + ["#remove-place"])
    capture("edit-place")
    page.set_viewport_size({"width": width, "height": 250})
    check_actions(page, actions + ["#remove-place"])
    submit.click()
    assert page.evaluate("savedPlaces.categories().length === 1 && savedPlaces.list().length === 1")

    page.set_viewport_size({"width": width, "height": 300})
    assert page.evaluate("""journeyBookmarks.edit({mode:'walk',from:null,
        to:{name:'Сквер', latitude:59.93, longitude:30.31}})""")
    modal = page.locator("dialog.journey-editor")
    journey = modal.get_by_label("Название маршрута")
    journey.fill(" ")
    modal.locator(".journey-submit").click()
    expect(modal.get_by_role("alert")).to_have_text("Введите название маршрута")
    expect(journey).to_be_focused()
    journey.fill("Прогулка")
    modal.locator(".bookmark-style-summary").click()
    modal.locator(".bookmark-style-icon[aria-label='Парк']").click()
    modal.locator(".bookmark-style-summary").click()
    modal.get_by_label("Категория маршрута").select_option(label="Друзья")
    check_actions(page, [".journey-buttons .text-action", ".journey-submit"])
    capture("edit-journey")
    modal.locator(".journey-submit").click()
    assert page.evaluate("savedJourneys.list()[0].categoryId") == groups[0]["id"]

    assert page.evaluate("journeyBookmarks.edit(savedJourneys.list()[0])")
    add = modal.get_by_role("button", name="Создать категорию")
    category_input = modal.get_by_label("Название категории")
    category_select = modal.get_by_label("Категория маршрута")
    save_trip = modal.locator(".journey-submit")
    trip_actions = [".journey-buttons .text-action", ".journey-submit"]
    for cancel in ("back", "button", "escape", "discard"):
        add.click()
        category_input.fill("Не сохранять")
        if cancel == "back":
            assert page.evaluate("SloiApp.closeTransientUi()")
        elif cancel == "button":
            modal.get_by_role("button", name="Отмена", exact=True).click()
        elif cancel == "escape":
            category_input.press("Escape")
        else:
            modal.get_by_role("button", name="Отменить изменение категории").click()
        expect(category_select).to_have_value(groups[0]["id"])
        expect(journey).to_have_value("Прогулка")
        assert page.evaluate("savedPlaces.categories().length") == 1
    add.click()
    save_trip.click()
    expect(modal.get_by_role("alert")).to_have_text("Введите название категории")
    expect(category_input).to_be_focused()
    category_input.fill("друзья")
    category_input.press("Enter")
    expect(modal.get_by_role("alert")).to_have_text("Это название уже занято")
    check_actions(page, trip_actions)
    capture("journey-category-error")
    category_input.fill("Выходные")
    check_actions(page, trip_actions + [".journey-category-controls .icon-button"])
    capture("journey-category")
    if width == 320:
        fail_write(page, "sloi-saved-journeys")
        save_trip.click()
        expect(modal.get_by_role("alert")).to_contain_text("Не удалось сохранить")
        expect(category_select.locator("option:checked")).to_have_text("Выходные")
        assert page.evaluate("savedJourneys.list()[0].categoryId") == groups[0]["id"]
        assert page.evaluate("savedPlaces.categories().length") == 2
    elif width == 360:
        modal.get_by_role("button", name="Сохранить категорию").click()
    else:
        fail_write(page, "sloi-saved-places")
        save_trip.click()
        expect(modal.get_by_role("alert")).to_contain_text("Не удалось сохранить")
        expect(category_input).to_have_value("Выходные")
        assert page.evaluate("savedPlaces.categories().length") == 1
    save_trip.click()
    expect(modal).to_have_count(0)
    page.reload()
    wait_for_map(page)
    categories, trips = page.evaluate("[savedPlaces.categories(), savedJourneys.list()]")
    assert len(categories) == 2 and len(trips) == 1
    assert categories[1]["name"] == "Выходные" and trips[0]["categoryId"] == categories[1]["id"]
    assert trips[0]["marker"] == {"icon": "park"}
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
                for width in (320, 360, 390):
                    exercise(browser, f"http://127.0.0.1:{server.server_port}", width, args.screenshots)
                browser.close()
        finally:
            server.shutdown()
    print("Bookmark editors OK: keyboard, categories, validation, storage retry and reload")


if __name__ == "__main__":
    main()
