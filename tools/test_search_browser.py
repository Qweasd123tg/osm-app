"""Integrated search UI: real controller, mocked native/provider responses; no live network."""
import argparse
from datetime import datetime, timezone
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
import json
from urllib.parse import parse_qs, urlparse
from playwright.sync_api import Error, sync_playwright
from test_browser import QuietHandler, open_extension, open_panel, wait_for_map


def shared_suggestions(page, context):
    # Run at a fixed bias without selecting an address or submitting a form.
    # Read the DOM in the input event's own task, before any debounce/timers.
    def type_now(selector, value):
        return page.locator(selector).evaluate("""(field, value) => {
            field.focus(); field.value = value;
            field.dispatchEvent(new Event('input', {bubbles:true}));
            const list = field.id === 'place-query' ? '#place-results' : '.routing-suggestions';
            return document.querySelector(list).textContent;
        }""", value)

    def count(query):
        return page.evaluate("query => searchRequests.filter(r=>r.query===query).length", query)

    page.locator("#place-query").fill("Малая 45")
    page.locator(".place-result").filter(has_text="Малая 45 · результат").wait_for()
    assert count("Малая 45") == 1
    page.evaluate("closeSheet()")
    page.locator("#route-open").click()
    assert "Малая 45 · результат" in type_now("#routing-from", "Малая 45")
    assert "Малая 45 · результат" in type_now("#routing-to", "Малая")
    assert "Малая 45" not in type_now("#routing-to", "45")
    assert "Малая 45 · результат" in type_now("#routing-to", "Малая 45")
    page.wait_for_timeout(260)
    assert count("Малая 45") == 1
    type_now("#routing-to", "Обратная")
    page.locator(".routing-suggestion").filter(has_text="Обратная · результат").wait_for()
    page.locator(".routing-close").click()
    open_panel(page, "search")
    assert "Обратная · результат" in type_now("#place-query", "Обратная")
    page.wait_for_timeout(260)
    assert count("Обратная") == 1
    page.evaluate("closeSheet()")
    page.locator("#route-open").click()
    context.set_offline(True)
    type_now("#routing-to", "Возврат сети")
    page.wait_for_function("searchRequests.some(r=>r.query==='Возврат сети')")
    page.wait_for_function("!document.querySelector('.routing-suggestions').textContent")
    context.set_offline(False)
    page.locator(".routing-suggestion").filter(has_text="Возврат сети · результат").wait_for()
    assert count("Возврат сети") == 2
    assert not page.evaluate("searchHistory.list().length")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    server = ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f"http://127.0.0.1:{server.server_port}"
    errors = []
    try:
        with sync_playwright() as playwright:
            browser = playwright.chromium.launch(executable_path=args.chromium,
                args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
            context = browser.new_context(viewport={"width": 390, "height": 844}, is_mobile=True, has_touch=True)
            context.add_init_script("""(() => {
                window.searchRequests=[];window.cancelSearchCalls=0;
                window.AndroidHost={
                  listCityPacks:()=>{},isDarkTheme:()=>false,setSystemBarTheme:()=>{},
                  searchPlaces:text=>{const r=JSON.parse(text);searchRequests.push(r);
                    if(r.query==='Возврат сети'&&!navigator.onLine)queueMicrotask(()=>SloiApp.onPlacesReady(r.requestId,[]));
                    else if(r.query==='Ошибка')queueMicrotask(()=>SloiApp.onPlacesError(r.requestId,'Нет соединения'));
                    else if(!['Поздний','Невс'].includes(r.query))queueMicrotask(()=>SloiApp.onPlacesReady(r.requestId,[{display_name:r.query+' · результат',latitude:59.9,longitude:30.3}]));
                  },cancelPlaceSearch:()=>cancelSearchCalls++
                };
            })()""")
            delayed_routes, catalog_requests = [], []
            tram_point = [30.31, 59.91]

            def route(request):
                url = request.request.url
                if url.startswith(origin):
                    request.continue_()
                elif "/api/visary/content/search" in url:
                    query = parse_qs(urlparse(url).query)['text'][0]
                    catalog_requests.append(query)
                    if query == "26" and catalog_requests.count("26") == 1:
                        request.abort()
                        return
                    rows = [(26, '26', 'bus'), (3, '3', 'bus')]
                    if query == '45':
                        # Exact matches must survive many prefix suggestions,
                        # and equal numbers on different modes stay separate.
                        rows = [(4500+i, '450'+str(i), 'bus') for i in range(10)] + [
                            (1680, '45', 'bus'), (1103, '45', 'trolley'), (1135, '45', 'tram')]
                    request.fulfill(json=[{'Id': id, 'Entity': 'route', 'Title': number,
                        'Data': json.dumps({'LongName': 'Вокзал — метро', 'TransportType': kind})}
                        for id, number, kind in rows])
                elif "/api/visary/stop/byRoute" in url:
                    id = parse_qs(urlparse(url).query)['routeId'][0]
                    if id == '1680':
                        delayed_routes.append(request)
                        return
                    outbound = {"Order": 1, "Shape": "30.3 59.9,30.32 59.92",
                        "StartStopId": 16267, "StartStopName": "Купчино",
                        "StartStopLongitude": 30.3, "StartStopLatitude": 59.9,
                        "FinishStopId": 17004, "FinishStopName": "Проспект Юрия Гагарина",
                        "FinishStopLongitude": 30.32, "FinishStopLatitude": 59.92}
                    backward = {**outbound, "Shape": "30.32 59.92,30.3 59.9",
                        "StartStopId": 17004, "StartStopName": "Проспект Юрия Гагарина",
                        "StartStopLongitude": 30.32, "StartStopLatitude": 59.92,
                        "FinishStopId": 16267, "FinishStopName": "Купчино",
                        "FinishStopLongitude": 30.3, "FinishStopLatitude": 59.9}
                    directions = [{"Direction": 1, "Items": [outbound]}]
                    if id == "1135":
                        directions.append({"Direction": 2, "Items": [backward]})
                    request.fulfill(json={'RouteId': id, 'Number': '45' if id == '1135' else id,
                        'TransportType': 'tram' if id == '1135' else 'bus', 'Directions': directions})
                elif "/api/visary/geometry/vehicle?" in url:
                    date = datetime.now(timezone.utc).isoformat()
                    request.fulfill(json=[{"VehicleId": 100 + index, "RouteId": id, "TransportType": kind,
                        "Location": {"Longitude": longitude, "Latitude": tram_point[1] if id == 1135 else 59.91},
                        "RouteShortName": number, "RouteDirection": 1, "DateTime": date}
                        for index, (id, kind, number, longitude) in enumerate([
                            (26, "bus", "26", 30.309), (1135, "tram", "45", tram_point[0]), (999, "tram", "45", 30.311)])])
                else:
                    request.abort()
            context.route("**/*", route)
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin);wait_for_map(page)
            page.wait_for_function("moduleHost && moduleHost.list().some(m=>m.id==='spb-bus')")
            open_panel(page, "search")
            field = page.locator("#place-query")
            field.fill("Невский")
            page.locator(".place-result").filter(has_text="Невский · результат").wait_for()
            assert page.evaluate("searchRequests.length") == 1
            assert page.evaluate("searchRequests[0].limit") == 6
            assert not page.locator("#place-submit").is_disabled()
            assert page.locator("#place-query").input_value() == "Невский"

            # Backspacing shows a matching received place even if the new native
            # query never answers. Returning to the exact spelling bypasses its
            # debounce/network instead of clearing a perfectly usable response.
            field.fill("Невс")
            page.wait_for_function("searchRequests.some(r=>r.query==='Невс')")
            assert page.locator(".place-result").filter(has_text="Невский · результат").count() == 1
            field.fill("Невский")
            assert page.locator(".place-result").filter(has_text="Невский · результат").count() == 1
            page.wait_for_timeout(220)
            assert page.evaluate("searchRequests.filter(r=>r.query==='Невский').length") == 1

            field.fill("Поздний")
            page.wait_for_function("searchRequests.some(r=>r.query==='Поздний')")
            stale_id = page.evaluate("searchRequests.at(-1).requestId")
            field.fill("Париж")
            page.locator(".place-result").filter(has_text="Париж · результат").wait_for()
            page.evaluate("id=>SloiApp.onPlacesReady(id,[{display_name:'Нельзя показывать',latitude:0,longitude:0}])", stale_id)
            assert page.get_by_text("Нельзя показывать").count() == 0
            assert page.evaluate("cancelSearchCalls") >= 1
            field.fill("")
            assert page.locator("#place-results button").count() == 0
            field.fill("Поздний")
            page.wait_for_function("searchRequests.filter(r=>r.query==='Поздний').length===2")
            cleared_id = page.evaluate("searchRequests.at(-1).requestId")
            field.fill("")
            page.evaluate("id=>SloiApp.onPlacesReady(id,[{display_name:'Очистка не должна воскресить результат',latitude:0,longitude:0}])", cleared_id)
            assert page.locator("#place-results button").count() == 0

            before = page.evaluate("searchRequests.length")
            field.evaluate("node=>node.dispatchEvent(new CompositionEvent('compositionstart',{bubbles:true}))")
            field.fill("Составляется")
            page.wait_for_timeout(340)
            assert page.evaluate("searchRequests.length") == before
            field.evaluate("node=>node.dispatchEvent(new CompositionEvent('compositionend',{bubbles:true}))")
            page.locator(".place-result").filter(has_text="Составляется · результат").wait_for()

            # Installed transport provider is searchable while its map layer is off.
            assert not page.evaluate("moduleHost.get('spb-bus').enabled")
            field.fill("26")
            # A transport timeout used to be masked by successful geocoding.
            page.locator("#place-results").get_by_text("26 · результат", exact=True).wait_for()
            page.locator("#place-status").get_by_role("button", name="Повторить").click()
            route_button = page.get_by_role("button", name="Автобус 26", exact=True)
            route_button.wait_for()
            assert catalog_requests.count("26") == 2
            assert page.evaluate("searchRequests.filter(r=>r.query==='26').length") == 1
            assert not page.locator("#place-status button").count()
            assert page.locator("#place-results").inner_text().find("Транспорт") >= 0
            selected_before = page.evaluate("selectedPlace")
            route_button.click()
            page.wait_for_function("moduleHost.get('spb-bus').status==='ready'")
            panel = page.locator('#transport-route-panel')
            assert panel.locator('.transport-route-title').inner_text() == 'Автобус 26'
            assert page.evaluate("moduleHost.get('spb-bus').settings.route") == '3'
            assert not page.evaluate("moduleHost.get('spb-bus').enabled")
            assert page.evaluate("selectedPlace") == selected_before
            assert page.locator("#layers-sheet").evaluate("node=>node.inert")
            # Collapse first, then return to the same catalogue choices. A
            # provider failure on a new network call must not lose this list.
            counts = (len(catalog_requests), page.evaluate("searchRequests.length"))
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert panel.locator("[data-route-summary]").get_attribute("aria-expanded") == "false"
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert panel.is_hidden() and field.input_value() == "26"
            route_button.wait_for()
            assert counts == (len(catalog_requests), page.evaluate("searchRequests.length"))
            route_button.click()
            page.wait_for_function("moduleHost.get('spb-bus').status==='ready'")
            panel.locator('[data-route-close]').click()
            assert not page.evaluate("map.getSource('module-spb-bus:route-source')")
            assert not page.evaluate("map.getSource('module-spb-live:bus-source')")

            preset_id = page.evaluate("""async () => {
                await moduleHost.configure('spb-live',{bus:true,tram:false,trolley:false});
                const preset = transportPresets.save({name:'Утром',routes:[{type:'bus',number:'26',color:'#346156'}]});
                await transportPresets.select(preset.id);
                return preset.id;
            }""")

            open_panel(page, "search")
            field.fill("3")
            page.get_by_role("button", name="Автобус 3", exact=True).wait_for()
            assert not page.evaluate("searchRequests.some(r=>r.query==='3')"), "One-digit route doesn't invoke place provider"
            field.fill('45')
            tram = page.get_by_role('button', name='Трамвай 45', exact=True)
            tram.wait_for()
            assert page.get_by_role('button', name='Автобус 45', exact=True).count() == 1
            assert page.get_by_role('button', name='Троллейбус 45', exact=True).count() == 1
            assert page.locator('#place-results button').first.get_attribute('data-search-result').startswith('transport:'), 'Transport appears above place results'
            assert tram.locator('svg path').first.get_attribute('d') == page.evaluate("SloiTransportSymbols.get('tram').paths[0].d")
            tram.click()
            page.wait_for_function("moduleHost.get('spb-bus').status==='ready' && !map.isMoving()")
            assert panel.locator('.transport-route-title').inner_text() == 'Трамвай 45'
            project_y = page.evaluate("[[30.3,59.9],[30.32,59.92]].map(point=>map.project(point).y)")
            assert all(0 < y < panel.bounding_box()['y'] for y in project_y), project_y
            # In landscape the line and both ends belong to the right-hand
            # part of the map. The former bottom sheet covered most of it.
            page.set_viewport_size({"width": 740, "height": 360})
            page.wait_for_function("""() => {
              const p = document.querySelector('#transport-route-panel').getBoundingClientRect();
              const dock = document.querySelector('.topbar').getBoundingClientRect();
              const controls = document.querySelector('.map-actions').getBoundingClientRect();
              return !map.isMoving() && map.getCanvas().clientWidth === 740 &&
                p.right < 400 && p.bottom <= dock.top && p.top >= 0 && controls.top > 54 &&
                [[30.3,59.9],[30.32,59.92]].every(coord=>{
                  const pos=map.project(coord);
                  return pos.x > p.right + 3 && pos.x < innerWidth-3 && pos.y > 3 && pos.y < innerHeight-3;
                });
            }""")
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_function("""() => map.getCanvas().clientWidth === 390 && !map.isMoving() &&
                [[30.3,59.9],[30.32,59.92]].every(coord => {
                  const point=map.project(coord);
                  return point.x>0 && point.x<390 && point.y>0 && point.y<document.querySelector('#transport-route-panel').offsetTop;
                })""")
            page.wait_for_function("""map.getSource('module-spb-live:tram-source')?._data.features
                .some(vehicle=>vehicle.properties.routeId==='1135')""")
            assert page.evaluate("""map.getSource('module-spb-live:tram-source')._data.features
                .map(vehicle=>vehicle.properties.routeId)""") == ['1135']
            assert page.evaluate("transportPresets.activeId()") == preset_id
            assert page.evaluate("moduleHost.get('spb-live').settings.tram") is False
            assert page.evaluate("JSON.parse(moduleHost.get('spb-live').settings.routes)[0].number") == '26'
            assert page.evaluate("map.getLayoutProperty('module-spb-bus:route-line','line-join')") == 'round'
            assert page.evaluate("map.getStyle().sources['module-spb-bus:route-source'].tolerance") == 0
            assert page.evaluate("map.getSource('module-spb-bus:route-source').maxzoom") == 19
            assert panel.locator('[data-route-stop]').all_text_contents() == ['Купчино', 'Проспект Юрия Гагарина']
            point = page.evaluate("""() => {
                map.jumpTo({ center:[30.31,59.91], zoom:16, pitch:0, bearing:0 });
                return map.project([30.31,59.91]);
            }""")
            page.wait_for_function("""map.queryRenderedFeatures({layers:['module-spb-live:tram-vehicle-icon']})
                .some(vehicle=>vehicle.properties.routeId==='1135')""")
            # The GPS feed can advance between press and release. Hold the
            # stationary pointer at the old coordinate until the icon moves.
            page.mouse.move(point['x'], point['y'])
            page.mouse.down()
            # A periodic provider poll must not put the tram back under the
            # pointer while the map worker is publishing the new position.
            tram_point = [30.312, 59.911]
            page.evaluate("""coords => {
                const source=map.getSource('module-spb-live:tram-source');
                const updated=structuredClone(source._data);
                updated.features[0].geometry.coordinates=coords;
                source.setData(updated);
            }""", tram_point)
            page.wait_for_function("""p => !map.queryRenderedFeatures([p.x,p.y],{layers:['module-spb-live:tram-vehicle-icon']})
                .some(f=>f.properties.routeId==='1135')""", arg=point)
            page.mouse.up()
            before_catalog = catalog_requests.copy()
            page.locator('.maplibregl-popup [data-open-route="1135"]').click()
            page.wait_for_function("!map.isMoving() && moduleHost.get('spb-bus').status==='ready'")
            assert panel.locator('[data-route-direction="2"]').get_attribute('aria-pressed') == 'true'
            assert catalog_requests == before_catalog, 'The vehicle chooses the route and direction directly'
            panel.locator('[data-route-direction="1"]').click()
            assert panel.locator('[data-route-stop]').all_text_contents() == ['Купчино', 'Проспект Юрия Гагарина']
            panel.locator('[data-route-direction="2"]').click()
            assert panel.locator('[data-route-stop]').all_text_contents() == ['Проспект Юрия Гагарина', 'Купчино']
            page.wait_for_function("""map.getSource('module-spb-bus:route-source')?._data.features[0]
                ?.geometry.coordinates[0][0]===30.32""")
            panel.locator('[data-route-stop="16267"]').click()
            page.locator('.transport-route-stop-pin').wait_for()
            page.wait_for_function("!map.isMoving()")
            stop_y = page.evaluate("map.project([30.3,59.9]).y")
            assert 0 < stop_y < panel.bounding_box()['y'], stop_y
            page.set_viewport_size({"width": 640, "height": 320})
            page.wait_for_function("""() => {
                const r = document.querySelector('.transport-route-stop-pin').getBoundingClientRect();
                return !map.isMoving() && map.getCanvas().clientWidth===640 && r.top>0 && r.bottom<320 &&
                    r.left > document.querySelector('#transport-route-panel').getBoundingClientRect().right && r.right<640;
            }""")
            page.set_viewport_size({"width": 390, "height": 844})
            page.wait_for_function("map.getCanvas().clientWidth === 390 && !map.isMoving()")
            page.keyboard.press("Escape")
            assert panel.locator('[data-route-summary]').get_attribute('aria-expanded') == 'false'
            assert page.evaluate("Boolean(map.getSource('module-spb-bus:route-source'))")
            panel.locator('[data-route-summary]').click()
            assert panel.locator('[data-route-direction="2"]').get_attribute('aria-pressed') == 'true'
            panel.locator('[data-route-close]').click()
            assert panel.is_hidden()
            assert page.locator('.transport-route-stop-pin').count() == 0
            assert page.evaluate("transportPresets.activeId()") == preset_id
            assert not page.evaluate("map.getSource('module-spb-bus:route-source')")

            # A canceled exact-route response must neither replace the current map nor reopen its card.
            with page.expect_request("**/byRoute?routeId=1680"):
                page.evaluate("void transportUI.openRoute({ type:'bus', number:'45', id:'1680' })")
            assert panel.get_by_role('status').inner_text() == 'Загрузка маршрута…'
            panel.locator('[data-route-close]').click()
            for delayed in delayed_routes:
                try:
                    delayed.fulfill(json={'RouteId': 1680, 'Number': '45', 'TransportType': 'bus',
                        'Directions': [{'Direction': 1, 'Items': [{'Order': 1, 'Shape': '30.3 59.9,30.32 59.92'}]}]})
                except Error:
                    pass
            assert panel.is_hidden()
            assert not page.evaluate("map.getSource('module-spb-bus:route-source')")
            assert page.evaluate("transportPresets.activeId()") == preset_id
            # Editing a selected route must clear its old provider ID so the
            # next activation does not first fetch the unrelated old route.
            page.evaluate("moduleHost.configure('spb-bus',{route:'45',routeId:'1135',transportType:'tram'})")
            settings = open_extension(page, 'spb-bus')
            settings.get_by_label('Маршруты Петербурга: Вид транспорта').select_option('bus')
            settings.get_by_label('Маршруты Петербурга: Номер маршрута').fill('26')
            settings.locator('button[type="submit"]').click()
            page.wait_for_function("moduleHost.get('spb-bus').settings.route==='26' && moduleHost.get('spb-bus').settings.routeId===''")
            open_panel(page, 'search')
            field.fill("Ошибка")
            page.wait_for_function("document.querySelector('#place-status').textContent.includes('Нет соединения')")

            # Independently owned search controllers share a latest-only native
            # bridge. A must settle promptly when B replaces it; a later abort
            # from A must not cancel the native request now owned by B.
            ownership = page.evaluate("""async () => {
                const search=AndroidHost.searchPlaces,cancel=AndroidHost.cancelPlaceSearch;
                const a=new AbortController(),b=new AbortController(),already=new AbortController();
                let active=null;
                const held=[];
                AndroidHost.searchPlaces=text=>{const r=JSON.parse(text);held.push(r);active=r.requestId};
                AndroidHost.cancelPlaceSearch=()=>{cancelSearchCalls++;active=null};
                const settle=promise=>promise.then(value=>({status:'ready',value}),error=>({status:error.name}));
                const deadline=promise=>Promise.race([promise,new Promise(resolve=>setTimeout(()=>resolve({status:'timeout'}),300))]);
                try {
                    const first=settle(queryPlaceSuggestions('Независимый A',{signal:a.signal}));
                    const second=settle(queryPlaceSuggestions('Независимый B',{signal:b.signal}));
                    const newest=held.at(-1).requestId;
                    const firstResult=await deadline(first);
                    const before=cancelSearchCalls;
                    a.abort();
                    already.abort();
                    const abortedResult=await settle(queryPlaceSuggestions('Уже отменён',{signal:already.signal}));
                    const stillOwns=active===newest;
                    const cancellations=cancelSearchCalls-before;
                    // A stale native reply must not complete or supersede B.
                    SloiApp.onPlacesReady(held[0].requestId,[{name:'Старый A',longitude:0,latitude:0}]);
                    if(active===newest)SloiApp.onPlacesReady(newest,[{name:'Текущий B',longitude:30.3,latitude:59.9}]);
                    return {firstResult,secondResult:await deadline(second),abortedResult,stillOwns,cancellations,
                        calls:held.length,pending:nativePlaceRequests.size};
                } finally {
                    a.abort();b.abort();
                    AndroidHost.searchPlaces=search;AndroidHost.cancelPlaceSearch=cancel;
                }
            }""")
            assert ownership["firstResult"]["status"] == "AbortError", ownership
            assert ownership["secondResult"]["status"] == "ready", ownership
            assert ownership["secondResult"]["value"][0]["name"] == "Текущий B", ownership
            assert ownership["abortedResult"]["status"] == "AbortError", ownership
            assert ownership["stillOwns"] and ownership["cancellations"] == 0, ownership
            assert ownership["calls"] == 2 and ownership["pending"] == 0, ownership

            # The surface stays at the top at a fixed height while results and
            # history change. Submitted queries persist; selected places can be
            # reopened without asking any server, including after a restart.
            field.fill('История')
            page.locator('#place-submit').click()
            place = page.get_by_role('button', name='История · результат', exact=True)
            place.wait_for()
            place.click()
            page.wait_for_function("!map.isMoving()")
            open_panel(page, 'search')
            page.locator('#search-history-tab').click()
            history = page.locator('#search-history-list')
            assert history.get_by_role('button', name='История · результат', exact=True).count() == 1
            assert history.get_by_role('button', name='Трамвай 45', exact=True).count() == 1
            assert not page.locator('#search-results-panel').is_visible()
            before_history = page.evaluate('searchRequests.length')
            history.get_by_role('button', name='История · результат', exact=True).click()
            page.wait_for_function("!map.isMoving()")
            assert page.evaluate('searchRequests.length') == before_history, 'Saved place opens offline without another search'
            assert page.evaluate('selectedPlace.name') == 'История · результат'
            assert page.evaluate("SloiApp.closeTransientUi()")
            assert page.locator("#search-history-panel").is_visible() and page.evaluate('searchRequests.length') == before_history
            page.reload()
            wait_for_map(page)
            open_panel(page, 'search')
            page.locator('#search-history-tab').click()
            assert history.get_by_role('button', name='История · результат', exact=True).count() == 1
            page.locator('#clear-search-history').click()
            assert history.get_by_role('button').count() == 0
            page.reload()
            wait_for_map(page)
            open_panel(page, 'search')
            page.locator('#search-history-tab').click()
            assert history.get_by_role('button').count() == 0
            assert page.locator('#clear-search-history').is_hidden()
            page.evaluate("() => { navigator.geolocation.getCurrentPosition=(_ok,fail)=>fail({code:1}); }")
            page.locator('#my-location').click()
            page.wait_for_function("document.querySelector('#place-status').textContent.includes('Разрешите')")
            assert page.locator('#search-results-panel').is_visible(), 'Location errors must leave the hidden History tab'
            shared_suggestions(page, context)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown();server.server_close()
    print("Search browser OK: immediate cached suggestions, IME, transport, stale suppression and latest native ownership across independent controllers")


if __name__ == "__main__":
    main()
