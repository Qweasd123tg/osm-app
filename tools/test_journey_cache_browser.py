"""A→B route reuse in the real app. Only the timetable, GPS and OSRM are fixtures."""
import argparse
from copy import deepcopy
from datetime import datetime, timedelta
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from urllib.parse import parse_qs, urlsplit

from playwright.sync_api import expect, sync_playwright

from test_browser import QuietHandler, open_panel, wait_for_map
from test_routing_browser import ROAD, TRANSIT

A = [30.32, 59.85]
B = [30.33, 59.86]


def verify(browser, origin):
    context = browser.new_context(viewport={"width": 360, "height": 756}, reduced_motion="reduce")
    context.add_init_script("""window.connected = true;
        Object.defineProperty(navigator, "onLine", { get: () => connected });
        window.trip = {from:{name:"Дом",longitude:30.32,latitude:59.85},
            to:{name:"Парк",longitude:30.33,latitude:59.86},mode:"walk"};
        window.plan = (opts={}) => SloiRouting.plan({from:[30.32,59.85],to:[30.33,59.86],mode:"walk",...opts});
    """)
    requests, errors = [], []
    network = True
    empty = False
    surface_only = False

    def intercept(route):
        url = urlsplit(route.request.url)
        if route.request.url.startswith(origin + "/"):
            return route.continue_()
        if url.netloc == "routing.openstreetmap.de" or url.path == "/transit-api-otp/routes":
            requests.append(route.request.url)
            if not network:
                return route.abort()
            if url.netloc == "routing.openstreetmap.de":
                return route.fulfill(json=ROAD, headers={"Access-Control-Allow-Origin": "*"})
            params = parse_qs(url.query)
            tp = params["transports"][0]
            answer = deepcopy(TRANSIT)
            stages = answer["result"][0]
            start = datetime.fromisoformat(params["startTime"][0]) + timedelta(minutes=5)
            stages.update(startTime=start.isoformat(), endTime=(start + timedelta(minutes=20)).isoformat())
            numbers = {"bus": "26", "tram": "45", "trolley": "17", "subway": "2"}
            if tp in numbers:
                stages["stages"][-1].update(type=tp, routeNumber=numbers[tp])
            elif tp == "tram,trolley":
                leg = stages["stages"][-1]
                leg.update(type="tram", routeNumber=numbers["tram"])
                stages["stages"].append({**deepcopy(leg), "type": "trolley", "routeNumber": numbers["trolley"]})
                stages.update(sumTime=2280, sumDistance=8300, numTransfers=1,
                              endTime=(start + timedelta(minutes=38)).isoformat())
            answer["result"] = [] if empty or (surface_only and "subway" in tp) else [stages]
            return route.fulfill(json=answer, headers={"Access-Control-Allow-Origin": "*"})
        return route.abort()

    context.route("**/*", intercept)
    page = context.new_page()
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.goto(origin)
    wait_for_map(page)
    page.set_default_timeout(10000)
    def count():
        return page.evaluate("SloiJourneyStore.count()")
    # A dynamic journey is never persisted, including on a successful response.
    assert len(page.evaluate("plan({dynamicLocation:true})")) == 2
    assert len(page.evaluate("plan({dynamicLocation:true})")) == 2
    assert len(requests) == 1 and count() == 0
    assert page.evaluate("routingUI.openSaved(trip)")
    cards = page.locator(".routing-option")
    expect(cards).to_have_count(2)
    assert len(requests) == 2 and count() == 1
    page.locator(".routing-submit").click()
    page.wait_for_function("!document.querySelector('.routing-cancel').offsetWidth")
    assert len(requests) == 3 and count() == 1
    # Reload with no network, road graph, restored controller or GPS fix.
    network = False
    page.reload()
    wait_for_map(page)
    assert page.evaluate("connected=false; routingUI.openSaved(trip)")
    expect(cards).to_have_count(2)
    assert len(requests) == 3
    assert page.evaluate("""map.getSource('route-plan-source')._data.features.some(f=>
        f.geometry.type==='LineString' && f.geometry.coordinates.length>=2)""")
    for variant in [{"mode": "bicycle"}, {"to": A, "from": B}, {"to": [30.331, 59.86]}]:
        assert page.evaluate("opts => plan(opts).then(()=>false,()=>true)", variant)
    assert len(requests) == 3
    page.evaluate("routingUI.close();routingUI.clear();connected=true")
    network = True
    # Background requests provide all four modes. The same bus is returned
    # by the full and single-mode queries, while tram 45 is only on its own.
    mixed = """async opts => {
      let more;
      const routes=await plan({mode:'transit',...opts,offerAlternatives:f=>more=f});
      const merged=SloiTransitGroups.group([...routes,...(await more())]).flat();
      return merged.map(r=>[r.legs.at(-1).type,r.legs.at(-1).routeNumber,!!r.arrivalTime])
        .sort((a,b)=>a[0].localeCompare(b[0]));
    }"""
    expected = [["bus", "26", True], ["subway", "2", True], ["tram", "45", True], ["trolley", "17", True]]
    # A primary GPS journey and all four alternatives fit in memory
    # together. They must never occupy the persistent store.
    before_dynamic = len(requests)
    dynamic = {"dynamicLocation": True}
    assert page.evaluate(mixed, dynamic) == expected
    assert len(requests) == before_dynamic + 5 and count() == 1
    assert page.evaluate(mixed, dynamic) == expected
    assert len(requests) == before_dynamic + 5 and count() == 1
    before_mixed = len(requests)
    assert page.evaluate(mixed) == expected
    expanded = requests[before_mixed:]
    assert len(expanded) == 5 and count() == 6
    assert sorted(parse_qs(urlsplit(url).query)["transports"][0] for url in expanded) == [
        "bus", "bus,tram,trolley,subway", "subway", "tram", "trolley"]
    assert len({parse_qs(urlsplit(url).query)["startTime"][0] for url in expanded}) == 1
    page.reload()
    wait_for_map(page)
    assert page.evaluate(mixed) == expected
    assert len(requests) == before_mixed + 5
    # A specific combination may have been fetched from the full list of
    # variants. It must also be recoverable without using foreign modes.
    pair = {"mode": "transit", "preferences": {"transportTypes": ["tram", "trolley"]}}
    assert page.evaluate("""opts=>plan(opts).then(routes=>routes.map(r=>r.legs
        .filter(l=>l.mode==='transit').map(l=>l.routeNumber)))""", pair) == [["45", "17"]]
    before_direct = len(requests)
    assert before_direct == before_mixed + 6
    direct = {"mode": "transit", "preferences": {"transportTypes": ["bus"], "directOnly": True}}
    # Replaying the same departure twenty seconds later shortens only
    # the first wait. The route cache must retain the original timetable.
    assert page.evaluate("""async opts => {
        const saved = Date;
        const start = saved.now();
        let clock = start;
        window.Date = class extends saved {
            constructor(...args) { super(...(args.length ? args : [clock])); }
            static now() { return clock; }
        };
        try {
            const [first] = await plan(opts);
            clock += 20000;
            const [again] = await plan(opts);
            return first.waitSeconds >= 300 && first.waitSeconds - again.waitSeconds === 20
                && first.duration - again.duration === 20
                && first.legs[1].boardingTime === again.legs[1].boardingTime;
        } finally { window.Date = saved; }
    }""", direct)
    assert len(requests) == before_direct + 1
    # A provider's explicit no-service reply always wins over cached results.
    empty = True
    assert page.evaluate("opts=>plan({...opts,refresh:true}).catch(e=>e.name)", direct) == "NoJourneyError"
    assert len(requests) == before_direct + 2
    empty = False
    assert len(page.evaluate("opts=>plan(opts)", direct)) == 1
    assert len(requests) == before_direct + 3, "NoJourneyError did not invalidate the prior schedule"
    # Fixed departure times are separate from 'now'. No live vehicle positions
    # or yesterday's departure/arrival estimates are part of an offline path.
    timed = deepcopy(direct)
    timed["preferences"]["departureTime"] = "12:30"
    assert len(page.evaluate("opts=>plan(opts)", timed)) == 1
    assert len(requests) == before_direct + 4
    page.evaluate("connected=false")
    before = len(requests)
    offline_variants = """async opts=>(await plan(opts)).map(r=>[
        r.legs.filter(l=>l.mode==='transit').map(l=>l.type+' '+l.routeNumber).join(' → '),
        r.cachedPath && r.local && r.arrivalTime===null && r.departureTime===null
          && r.waitSeconds==null && r.legs.every(l=>l.waitSeconds==null && l.waitAfter==null
            && l.boardingTime==null && l.headwaySeconds==null)
        ]).sort((a,b)=>a[0].localeCompare(b[0]))"""
    assert page.evaluate(offline_variants, {"mode": "transit"}) == [
        ["bus 26", True], ["subway 2", True], ["tram 45", True], ["tram 45 → trolley 17", True], ["trolley 17", True]]
    assert page.evaluate(offline_variants, pair) == [
        ["tram 45", True], ["tram 45 → trolley 17", True], ["trolley 17", True]]
    assert page.evaluate(offline_variants, {"mode": "transit", "preferences": {"transportTypes": ["tram"]}}) == [
        ["tram 45", True]]
    assert page.evaluate("""opts=>plan(opts).then(routes=>routes.every(r=>r.cachedPath && r.local
        && r.arrivalTime===null && r.departureTime===null && r.legs.at(-1).routeNumber==='26'
        && r.duration===1200 && r.waitSeconds==null && r.legs.every(l=>l.waitSeconds==null
            && l.waitAfter==null && l.boardingTime==null && l.headwaySeconds==null)))""", direct)
    assert page.evaluate("opts=>plan(opts).then(()=>false,()=>true)", timed)
    direct["preferences"]["localOnly"] = True
    assert page.evaluate("opts=>plan(opts).then(()=>false,()=>true)", direct)
    assert len(requests) == before
    # All-mode direct search can be answered only by its second request.
    surface_only = True
    page.evaluate("connected=true")
    both = {"mode": "transit", "preferences": {"directOnly": True}}
    assert len(page.evaluate("opts=>plan(opts)", both)) == 1
    assert len(requests) == before + 2
    page.evaluate("connected=false")
    assert page.evaluate("opts=>plan(opts).then(routes=>routes[0].cachedPath)", both)
    assert len(requests) == before + 2
    surface_only = False
    # A network change or cancellation during the first database read must
    # take effect before calling the provider.
    race = page.evaluate("""async () => {
      const store=SloiJourneyStore;
      const controller=new AbortController();
      try {
        connected=true;
        window.SloiJourneyStore={...store,async get(){connected=false;return null}};
        const request={mode:'transit',preferences:{transportTypes:['tram']}};
        const offline=await plan(request).then(()=>false,()=>true);
        connected=true;
        window.SloiJourneyStore={...store,async get(){controller.abort();return null}};
        const cancelled=await plan({...request,signal:controller.signal}).catch(e=>e.name);
        return [offline,cancelled];
      } finally { window.SloiJourneyStore=store;connected=false; }
    }""")
    assert race == [True, "AbortError"] and len(requests) == before + 2, (race, requests)
    # A graph replacement must invalidate a local result even at identical coordinates.
    graph = page.evaluate("""async () => {
      const calls=[];
      window.AndroidHost={planOfflineRoute(id,query){
        const {from,to}=JSON.parse(query);calls.push(id);
        queueMicrotask(()=>SloiLocalRouting.deliver(id,{coordinates:[from,to],
            distance:100*calls.length,startGap:0,endGap:0}));
      }};
      const result=[];
      for(const version of ['one','one','two']){
        SloiLocalRouting.update({id:'sample',version,bounds:[[30,59],[31,60]]});
        result.push((await plan())[0].distance);
      }
      return {calls:calls.length,result};
    }""")
    assert graph == {"calls": 2, "result": [100, 100, 200]}, graph
    # Feed replacement persists across process-local revision counters. A
    # working metro must not hide a temporarily unavailable surface planner.
    complete = page.evaluate("""async () => {
      const sources = {SloiTransitCatalog,SloiOfflineTransit,SloiOfflineMetro};
      let version = 'feed-1', attempts = 0;
      window.SloiTransitCatalog = {available:()=>true, get version(){return version}, revision:1};
      const route = type => ({provider:type==='bus'?'spb-gtfs':'spb-metro-local', mode:'transit',local:true,
          walkingDistance:0,transfers:0,distance:100,duration:200,attribution:[],legs:[{type,mode:'transit',
              label:type, routeNumber:'1', distance:100,duration:200,stops:[],geometry:{
                type:'LineString',coordinates:[[30.32,59.85],[30.33,59.86]]}}]});
      window.SloiOfflineMetro = {plan:async()=>[route('subway')]};
      window.SloiOfflineTransit = {plan:async()=>{
        if(++attempts===1) throw new Error('Feed busy');
        return [route('bus')];
      }};
      // Version 1 predates the more diverse GTFS planner. A persisted
      // result under its key must no longer mask the updated algorithm.
      const oldKey=JSON.stringify([1,'local','transit',[30.32,59.85],[30.33,59.86],
        false,['bus','tram','trolley','subway'],true,'',SloiLocalRouting.revision,version]);
      const now=Date.now();
      const oldEntrySaved=await SloiJourneyStore.put(oldKey,{savedAt:now,expiresAt:now+60000,routes:[route('bus')]});
      const get = async () => (await plan({mode:'transit',preferences:{localOnly:true}})).length;
      const sizes = [await get(), await get(), await get()];
      version = 'feed-2'; sizes.push(await get());
      Object.assign(window, sources);
      return {sizes,attempts,oldEntrySaved};
    }""")
    assert complete == {"sizes": [1, 2, 2, 2], "attempts": 3, "oldEntrySaved": True}, complete
    # The explicit clear action doesn't delete bookmarks or saved map packages.
    open_panel(page, "offline")
    clear = page.locator("#clear-journeys")
    expect(clear).to_be_visible()
    assert count() > 0
    clear.click()
    assert count() > 0
    clear.click()
    expect(page.locator("#cached-journeys")).to_be_hidden()
    assert count() == 0 and not errors, errors
    context.close()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--chromium")
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / "app/src/main/assets"
    with ThreadingHTTPServer(("127.0.0.1", 0), partial(QuietHandler, directory=str(assets))) as server:
        threading.Thread(target=server.serve_forever, daemon=True).start()
        try:
            with sync_playwright() as p:
                browser = p.chromium.launch(executable_path=args.chromium,
                    args=["--use-angle=swiftshader", "--enable-unsafe-swiftshader"])
                verify(browser, f"http://127.0.0.1:{server.server_port}")
                browser.close()
        finally:
            server.shutdown()
    print("Journey cache OK: cold restart, offline geometry, GPS, filters, refresh, alternatives, graph changes and clear")


if __name__ == "__main__":
    main()
