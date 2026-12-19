"""Exercise the offline bookmark layer through real Chromium and MapLibre."""

import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import TimeoutError as PlaywrightTimeout, expect, sync_playwright

from test_bookmark_editor_browser import fail_write
from test_browser import QuietHandler, open_extension, open_panel, wait_for_map


CENTER = [30.314, 59.938]
GARDEN = [30.3126, 59.938]
DOCK = [30.3154, 59.938]
PIER = [30.314, 59.9373]
CATEGORY = "Прогулки"
UNGROUPED = "Без категории"
STORAGE = "sloi-saved-places"
SAVE_ERROR = "Не удалось сохранить изменения на устройстве"
PIN = "bookmark-pins"
LABEL = "bookmark-names"
CLUSTER = "bookmark-groups"
COUNT = "bookmark-counts"
LAYERS = [PIN, LABEL, CLUSTER, COUNT]


def point(coordinates, name):
    longitude, latitude = coordinates
    return {"longitude": longitude, "latitude": latitude, "name": name}


def seed_bookmarks(page):
    # Start with an existing version-1 collection without any map preferences.
    fixture = {
        STORAGE: {
            "version": 1,
            "places": [
                {**point(GARDEN, "Сад"), "id": "garden", "role": "favorite", "categoryId": "walks"},
                {**point(DOCK, "Причал"), "id": "dock", "role": "favorite", "categoryId": "walks"},
                {**point(PIER, "Мост"), "id": "pier", "role": "favorite"},
            ],
            "categories": [{"id": "walks", "name": CATEGORY}],
        },
        "sloi-saved-journeys": {
            "version": 1,
            "journeys": [{
                "id": "dock-trip", "name": "Велопрогулка", "categoryId": "walks", "mode": "bicycle",
                "from": point(GARDEN, "Сад"), "to": point(DOCK, "Причал"),
            }],
        },
    }
    page.evaluate("fixture => Object.entries(fixture).forEach(([key, value]) => localStorage.setItem(key, JSON.stringify(value)))", fixture)
    page.reload()
    wait_for_map(page)


def jump_to(page, center=CENTER, zoom=15.5):
    page.evaluate("([center, zoom]) => map.jumpTo({center, zoom, pitch: 0, bearing: 0, padding: 0})", [center, zoom])
    page.wait_for_function("!map.isMoving()")


def expect_rendered(page, layer, property_name, expected):
    try:
        page.wait_for_function("""([layer, propertyName, expected]) => {
            const values = map.getLayer(layer) ? map.queryRenderedFeatures({ layers: [layer] })
                .map(feature => feature.properties[propertyName]) : [];
            return JSON.stringify([...new Set(values)].sort()) === JSON.stringify(expected);
        }""", arg=[layer, property_name, sorted(expected)])
    except PlaywrightTimeout as error:
        actual = page.evaluate("""layers => ({
            center: map.getCenter(), zoom: map.getZoom(),
            features: map.queryRenderedFeatures({ layers: layers.filter(id => map.getLayer(id)) })
                .map(feature => [feature.layer.id, feature.properties]),
        })""", LAYERS)
        raise AssertionError(f"Expected {layer}.{property_name} = {expected}, got {actual}") from error


def expect_hidden_layer(page):
    assert page.evaluate("layers => layers.every(layer => map.getLayoutProperty(layer, 'visibility') === 'none')", LAYERS)
    for layer in LAYERS:
        expect_rendered(page, layer, "key", [])


def click_rendered(page, layer, coordinates, property_name, value):
    options = [layer, coordinates, property_name, value]
    page.wait_for_function("""([layer, coordinates, propertyName, value]) =>
        !map.isMoving() && map.queryRenderedFeatures(map.project(coordinates), { layers: [layer] })
            .some(feature => feature.properties[propertyName] === value)""", arg=options)
    position = page.evaluate("coordinates => { const { x, y } = map.project(coordinates); return { x, y }; }", coordinates)
    page.locator(".maplibregl-canvas").click(position=position)


def settings(page):
    return open_extension(page, "bookmarks", from_layers=True)


def category_switch(detail, name):
    return detail.get_by_role("checkbox", name=f"Показывать «{name}»")


def color_button(detail, name, color):
    return detail.get_by_role("button", name=f"Цвет «{name}» — {color}")


def palette(detail, name):
    return detail.get_by_role("group", name=f"Цвет категории «{name}»")


def set_color(detail, name, old_color, new_color):
    color_button(detail, name, old_color).click()
    options = palette(detail, name)
    expect(options.get_by_role("button")).to_have_count(8)
    expect(options.get_by_role("button", name=old_color)).to_have_attribute("aria-pressed", "true")
    options.get_by_role("button", name=new_color).click()
    expect(options).to_be_hidden()
    expect(color_button(detail, name, new_color)).to_be_focused()


def expect_icon(page, key, icon):
    page.wait_for_function("""([layer, key, icon]) => map.hasImage(icon) &&
        map.queryRenderedFeatures({ layers: [layer] }).some(feature =>
            feature.properties.key === key && feature.properties.icon === icon)""", arg=[PIN, key, icon])


def exercise(page, origin):
    page.goto(origin)
    wait_for_map(page)
    detail = settings(page)
    expect(detail.get_by_text("Пока нет закладок", exact=True)).to_be_visible()
    expect(detail.locator(".bookmark-map-row")).to_have_count(0)
    expect(detail.get_by_role("button", name="Показать выбранные")).to_be_hidden()
    assert page.evaluate("!map.getSource('bookmarks')")
    detail.get_by_role("button", name="Добавить место").click()
    expect(page.locator("#search-sheet")).to_have_attribute("aria-hidden", "false")
    expect(page.locator("#place-query")).to_have_attribute("placeholder", "Добавить место")

    seed_bookmarks(page)
    jump_to(page)
    expect_rendered(page, PIN, "key", ["place:garden", "place:pier"])
    expect_rendered(page, LABEL, "name", ["Сад", "Мост"])
    expect_rendered(page, CLUSTER, "point_count", [2])
    expect_rendered(page, COUNT, "point_count", [2])
    expect(page.locator("#routing-panel")).to_be_hidden()

    detail = settings(page)
    global_toggle = detail.get_by_role("checkbox", name="Показывать на карте")
    sheet_toggle = page.locator("#bookmarks-toggle")
    named = category_switch(detail, CATEGORY)
    ungrouped = category_switch(detail, UNGROUPED)
    fit = detail.get_by_role("button", name="Показать выбранные")
    expect(detail.locator(".bookmark-total")).to_have_text(["3", "1"])
    expect(global_toggle).to_be_checked()
    expect(named).to_be_checked()
    expect(ungrouped).to_be_checked()
    detail.get_by_role("button", name="Снять все").click()
    expect_hidden_layer(page)
    expect(global_toggle).to_be_checked()
    expect(fit).to_be_hidden()
    detail.get_by_role("button", name="Выбрать все").click()
    expect_rendered(page, CLUSTER, "point_count", [2])
    set_color(detail, CATEGORY, "Фиолетовый", "Зелёный")
    set_color(detail, UNGROUPED, "Синий", "Оранжевый")
    expect_icon(page, "place:garden", "bookmark-favorite-6")
    expect_icon(page, "place:pier", "bookmark-favorite-4")
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    assert detail.evaluate("node => node.scrollWidth <= node.clientWidth")

    # A failed write rolls back the control and leaves rendered data unchanged.
    fail_write(page, STORAGE)
    named.click()
    expect(detail.get_by_role("alert")).to_have_text(SAVE_ERROR)
    expect(named).to_be_checked()
    expect_rendered(page, COUNT, "point_count", [2])
    color_button(detail, CATEGORY, "Зелёный").click()
    choices = palette(detail, CATEGORY)
    fail_write(page, STORAGE)
    choices.get_by_role("button", name="Бирюзовый").click()
    expect(detail.get_by_role("alert")).to_have_text(SAVE_ERROR)
    expect(choices.get_by_role("button", name="Зелёный")).to_have_attribute("aria-pressed", "true")
    expect_icon(page, "place:garden", "bookmark-favorite-6")
    color_button(detail, CATEGORY, "Зелёный").click()
    expect(choices).to_be_hidden()

    named.uncheck()
    expect(detail.get_by_role("alert")).to_be_hidden()
    expect_rendered(page, PIN, "key", ["place:pier"])
    expect_rendered(page, LABEL, "name", ["Мост"])
    expect_rendered(page, CLUSTER, "point_count", [])
    expect_rendered(page, COUNT, "point_count", [])
    fit.click()
    expect(page.locator("#settings-page")).to_be_hidden()
    expect(page.locator("#layers-sheet")).to_have_attribute("aria-hidden", "true")
    page.wait_for_function("""coordinates => {
        const canvas = map.getCanvas();
        const { x, y } = map.project(coordinates);
        return !map.isMoving() && map.getZoom() === 16.5
            && document.elementFromPoint(x, y) === canvas;
    }""", arg=PIER)
    expect_rendered(page, PIN, "key", ["place:pier"])

    # Saved-list filtering works independently of map visibility in both directions.
    detail = settings(page)
    detail.get_by_role("button", name="Мои закладки").click()
    search = page.locator("#search-saved-panel")
    expect(search).to_be_visible()
    category_filter = search.get_by_role("combobox", name="Фильтр по категории")
    category_filter.select_option(label=CATEGORY)
    expect(search.get_by_role("button", name="Изменить «Сад»")).to_be_visible()
    expect(search.get_by_role("button", name="Изменить маршрут «Велопрогулка»")).to_be_visible()
    expect(search.get_by_role("button", name="Изменить «Мост»")).to_have_count(0)
    expect_rendered(page, PIN, "key", ["place:pier"])
    page.locator("#close-search").click()
    detail = settings(page)
    global_toggle.uncheck()
    expect(sheet_toggle).not_to_be_checked()
    expect(named).to_be_disabled()
    expect(named).not_to_be_checked()
    expect(ungrouped).to_be_disabled()
    expect(ungrouped).to_be_checked()
    expect(fit).to_be_hidden()
    expect_hidden_layer(page)

    page.reload()
    wait_for_map(page)
    jump_to(page)
    detail = settings(page)
    expect(global_toggle).not_to_be_checked()
    expect(named).not_to_be_checked()
    expect(ungrouped).to_be_checked()
    expect(ungrouped).to_be_disabled()
    expect(color_button(detail, CATEGORY, "Зелёный")).to_be_visible()
    expect(color_button(detail, UNGROUPED, "Оранжевый")).to_be_visible()
    assert page.evaluate("!map.getSource('bookmarks')")

    open_panel(page)
    fail_write(page, STORAGE)
    sheet_toggle.click()
    sheet_alert = page.locator("#bookmark-layer").get_by_role("alert")
    expect(sheet_alert).to_have_text(SAVE_ERROR)
    expect(sheet_toggle).not_to_be_checked()
    assert page.evaluate("!map.getSource('bookmarks')")
    sheet_toggle.check()
    expect(sheet_alert).to_be_hidden()
    expect_rendered(page, PIN, "key", ["place:pier"])
    expect_icon(page, "place:pier", "bookmark-favorite-4")
    detail = settings(page)
    expect(global_toggle).to_be_checked()
    expect(named).not_to_be_checked()
    expect(named).to_be_enabled()
    expect(ungrouped).to_be_checked()
    ungrouped.uncheck()
    expect(fit).to_be_hidden()
    expect_hidden_layer(page)
    named.check()
    expect_rendered(page, PIN, "key", ["place:garden"])
    expect_rendered(page, COUNT, "point_count", [2])
    expect_icon(page, "place:garden", "bookmark-favorite-6")
    page.locator("#settings-back").click()
    page.locator("#close-sheet").click()

    # Tap the actual rendered objects, then edit and delete the place in its card.
    click_rendered(page, PIN, GARDEN, "key", "place:garden")
    expect(page.locator("#place-title")).to_have_text("Сад")
    page.get_by_role("button", name="Изменить место").click()
    page.locator("#save-place-name").fill("Ботанический сад")
    page.locator("#submit-place").click()
    expect(page.locator("#place-title")).to_have_text("Ботанический сад")
    expect_rendered(page, PIN, "name", ["Ботанический сад"])
    page.locator("#place-dismiss").click()
    expect_rendered(page, LABEL, "name", ["Ботанический сад"])
    click_rendered(page, PIN, GARDEN, "key", "place:garden")
    page.get_by_role("button", name="Изменить место").click()
    page.locator("#remove-place").click()
    expect(page.locator("#remove-place")).to_have_text("Точно удалить?")
    page.locator("#remove-place").click()
    expect(page.locator("#place-feedback")).to_have_text("Закладка удалена")
    expect_rendered(page, PIN, "key", [])
    expect_rendered(page, LABEL, "name", [])
    expect_rendered(page, CLUSTER, "point_count", [2])
    page.locator("#place-dismiss").click()

    # At maximum zoom the place and trip still share one marker. Its menu opens the saved trip.
    jump_to(page, DOCK, page.evaluate("map.getMaxZoom()"))
    click_rendered(page, CLUSTER, DOCK, "point_count", 2)
    popup = page.locator(".bookmark-choices")
    expect(popup.get_by_role("button", name="Причал", exact=True)).to_be_visible()
    expect(page.locator("#routing-panel")).to_be_hidden()
    popup.get_by_role("button", name="Велопрогулка", exact=True).click()
    expect(popup).to_have_count(0)
    expect(page.locator("#routing-panel")).to_be_visible()
    expect(page.locator("#routing-from")).to_have_value("Сад")
    expect(page.locator("#routing-to")).to_have_value("Причал")
    page.get_by_role("button", name="Закрыть маршрут").click()

    # Changing the trip's category rebuilds the cluster from the filtered data.
    open_panel(page, "search")
    page.locator("#search-saved-tab").click()
    search.get_by_role("button", name="Изменить маршрут «Велопрогулка»").click()
    trip_editor = page.locator("dialog.journey-editor")
    trip_editor.get_by_label("Категория маршрута").select_option(label=UNGROUPED)
    trip_editor.locator(".journey-submit").click()
    expect(trip_editor).to_have_count(0)
    expect_rendered(page, CLUSTER, "point_count", [])
    expect_rendered(page, PIN, "key", ["place:dock"])
    expect_icon(page, "place:dock", "bookmark-favorite-6")


def dense_collection(page):
    # Maximum supported place and category counts. Movement across a scale
    # boundary should affect visibility only, never rewrite the source.
    page.evaluate("""() => {
        const categories = Array.from({length:200}, (_,i) =>
            ({id:'group-'+i, name:'Группа '+(i+1)+' '+('Я'.repeat(36))}));
        const places = categories.map(({id},i) => ({id:'p'+i, name:'Место '+(i+1),
            role:'favorite', categoryId:id, latitude:59.935+Math.floor(i/20)*.0004, longitude:30.31+(i%20)*.0005}));
        localStorage.removeItem('sloi-saved-journeys');
        localStorage.setItem('sloi-saved-places', JSON.stringify({version:1,categories,places}));
    }""")
    page.reload()
    wait_for_map(page)
    # Pagehide saves the previous live camera. Move the restored map to
    # a scale at which all 200 nearby points fit within a single cluster.
    jump_to(page, [30.315, 59.937], 10)
    expect_rendered(page, CLUSTER, "point_count", [200])
    assert page.evaluate("map.listImages().filter(id=>id.startsWith('bookmark-')).length") == 8
    updates = page.evaluate("""async () => {
        const source = map.getSource('bookmarks'), original = source.setData;
        let calls = 0;
        source.setData = function(...args) { calls++; return original.apply(this, args); };
        try {
            distances.set('bookmarks',500);
            for (let i=0; i<18; i++) {
                map.jumpTo({center:[30.314+i*.0001,59.937],zoom:12+i%4,pitch:i%2?43:0,bearing:6*i});
                await new Promise(resolve=>requestAnimationFrame(resolve));
            }
            return calls;
        } finally { source.setData = original; }
    }""")
    assert updates == 0
    detail = settings(page)
    expect(detail.locator(".bookmark-map-row")).to_have_count(200)
    assert detail.evaluate("node => node.scrollWidth <= node.clientWidth")
    detail.get_by_role("button", name="Снять все").click()
    last = detail.locator(".bookmark-map-row").last
    last.locator("input").check()
    last.locator(".bookmark-color").click()
    last.get_by_role("button", name="Красный").click()
    detail.locator(".bookmark-fit").click()
    expect_rendered(page, PIN, "key", ["place:p199"])
    expect_icon(page, "place:p199", "bookmark-favorite-3")


def overview_continuation(page):
    places = [{**point(coords, name), "id": name, "role": "favorite"} for name, coords in
              [("east", [30.32, 59.94]), ("west", [30.314, 59.94]), ("far", [30.47, 59.94])]]
    page.evaluate("""places => {
        localStorage.removeItem('sloi-saved-journeys');
        localStorage.setItem('sloi-saved-places', JSON.stringify({version:1, places}));
    }""", places)
    page.reload()
    wait_for_map(page)
    jump_to(page, [30.32, 59.94], 15)
    detail = settings(page)
    detail.locator('[data-layer-distance="bookmarks"]').select_option("50")
    detail.locator(".bookmark-fit").click()
    expect_rendered(page, CLUSTER, "point_count", [2])
    coordinates = page.evaluate("""() => map.queryRenderedFeatures({layers:['bookmark-groups']})
        .find(f=>f.properties.point_count === 2).geometry.coordinates""")
    click_rendered(page, CLUSTER, coordinates, "point_count", 2)
    expect_rendered(page, PIN, "key", ["place:east", "place:west"])
    assert page.evaluate("buildingScale() > 50 && distances.inOverview('bookmarks')")
    page.evaluate("map.panBy([7,0],{duration:0})")
    expect_hidden_layer(page)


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
                context = browser.new_context(viewport={"width": 320, "height": 700}, is_mobile=True,
                    has_touch=True, device_scale_factor=1, reduced_motion="reduce")
                context.route("**/*", lambda route: route.continue_()
                              if route.request.url.startswith(origin + "/") else route.abort())
                page = context.new_page()
                page.set_default_timeout(15000)
                errors = []
                page.on("pageerror", lambda error: errors.append(str(error)))
                exercise(page, origin)
                dense_collection(page)
                overview_continuation(page)
                assert not errors, errors
                browser.close()
        finally:
            server.shutdown()
    print("Bookmark layer OK: offline pins, labels, clusters, actions, storage recovery and 200 categories")


if __name__ == "__main__":
    main()
