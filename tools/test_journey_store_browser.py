"""Journey storage in real Chromium IndexedDB, isolated from the map and remote providers."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler


def verify(page, origin):
    page.goto(origin)
    key = "walk:30.32,59.85/30.33,59.86"
    saved = page.evaluate("""async key => {
        const savedAt = Date.now();
        const value = {routes:[{mode:'walk', duration:615, geometry:{
            type:'LineString', coordinates:[[30.32,59.85],[30.33,59.86]]}}],
            savedAt, expiresAt:savedAt+7*86400000};
        return await SloiJourneyStore.put(key,value) && value;
    }""", key)
    assert saved
    page.reload()
    assert page.evaluate("key=>SloiJourneyStore.get(key)", key) == saved
    assert page.evaluate("SloiJourneyStore.count()") == 1
    assert page.evaluate("SloiJourneyStore.get('other')") is None

    page.evaluate("""() => {
        window.store = SloiJourneyStore;
        window.entry = (offset = 0, text = 'Маршрут') => ({
            savedAt:Date.now()-60000+offset, expiresAt:Date.now()+3600000, routes:[{text}]
        });
        window.openStore = version => new Promise((resolve,reject) => {
            const req = indexedDB.open('sloi-journey-store',version);
            req.onsuccess = () => resolve(req.result);
            req.onerror = () => reject(req.error);
        });
    }""")
    invalid = page.evaluate("""async () => {
        const now = Date.now(), value = entry();
        return Promise.all([
            store.put('',value), store.put('k'.repeat(2049),value),
            store.put('bad',{...value,routes:[]}), store.put('bad',{...value,routes:[null]}),
            store.put('bad',{...value,routes:Array(1)}), store.put('bad',{...value,routes:[new Date()]}),
            store.put('bad',{...value,expiresAt:now-1}), store.put('bad',{...value,savedAt:now+10000}),
            store.put('bad',{...value,expiresAt:value.savedAt+7*86400000+1}),
            store.put('bad',entry(0,'Я'.repeat(1024*1024))),
        ]);
    }""")
    assert invalid == [False] * len(invalid), invalid
    assert page.evaluate("store.count()") == 1
    assert page.evaluate("store.put('k'.repeat(2048),entry())")

    # Damage a payload but keep its declared byte count, and expire a separate
    # directory row without waiting for a timer. Other entries must survive.
    page.evaluate("""async () => {
        await store.put('damaged',entry());
        await store.put('expired',entry());
        const db = await openStore(1);
        const tx = db.transaction(['directory','journeys'],'readwrite');
        const bodies = tx.objectStore('journeys'), rows = tx.objectStore('directory');
        const read = bodies.get('damaged');
        read.onsuccess = () => bodies.put(read.result.fill(255),'damaged');
        const row = rows.get('expired');
        row.onsuccess = () => rows.put({...row.result,expiresAt:Date.now()-1});
        await new Promise((resolve,reject)=>{tx.oncomplete=resolve;tx.onabort=()=>reject(tx.error)});
        db.close();
    }""")
    assert page.evaluate("store.get('damaged')") is None
    assert page.evaluate("store.get('expired')") is None
    assert page.evaluate("key=>store.get(key)", key) == saved
    assert page.evaluate("store.count()") == 2
    assert page.evaluate("store.clear()")

    # Issue writes without waiting in between. The quota and eviction must be
    # atomic, and replacing a key must not count it twice.
    assert page.evaluate("""async () => (await Promise.all(
        Array.from({length:34},(_,i)=>store.put('key'+i,entry(i))))).every(Boolean)""")
    assert page.evaluate("store.count()") == 32
    assert page.evaluate("store.get('key0')") is None
    assert page.evaluate("store.get('key1')") is None
    assert page.evaluate("store.put('key33',entry(100,'Обновлено'))")
    assert page.evaluate("store.put('key33',entry(-100,'Устарело'))") is False
    assert page.evaluate("store.count()") == 32
    assert page.evaluate("store.get('key33')")["routes"] == [{"text": "Обновлено"}]

    assert page.evaluate("store.clear()")
    # Seven 1.9 MB UTF-8 values exceed 12 MiB. Six fit.
    assert page.evaluate("""async () => {
        for (let i=0;i<7;i++) if (!await store.put('big'+i,entry(i,'Я'.repeat(950000)))) return false;
        return true;
    }""")
    assert page.evaluate("store.count()") == 6
    assert page.evaluate("store.get('big0')") is None
    assert page.evaluate("async ()=>(await store.get('big6')).routes[0].text.length") == 950000
    assert page.evaluate("Promise.all([store.put('last',entry()),store.clear(),store.count()])") == [True, True, 0]
    page.reload()
    assert page.evaluate("SloiJourneyStore.count()") == 0

    # A second connection holds up a version upgrade. A cold cache open
    # queues behind that upgrade and must time out before the worker watchdog.
    page.reload()
    assert page.evaluate("""async () => {
        const open = version => indexedDB.open('sloi-journey-store', version);
        const ready = request => new Promise((resolve,reject) => {
            request.onsuccess = () => resolve(request.result);
            request.onerror = () => reject(request.error);
        });
        const blocker = await ready(open(1)), upgrade = open(2);
        await new Promise(resolve => {upgrade.onblocked = resolve});
        const upgraded = ready(upgrade);
        const result = await Promise.race([SloiJourneyStore.clear(), new Promise(r=>setTimeout(()=>r('timeout'),2500))]);
        blocker.close();
        (await upgraded).close();
        return result;
    }""") is False
    # A future database version is inaccessible to this build. Every method
    # must resolve with a neutral result instead of breaking route planning.
    assert page.evaluate("""() => {
        const s = SloiJourneyStore, savedAt = Date.now();
        return Promise.all([s.get('k'),s.put('k',{routes:[{}],savedAt,expiresAt:savedAt+100000}),s.count(),s.clear()]);
    }""") == [None, False, 0, False]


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
                browser = playwright.chromium.launch(executable_path=args.chromium)
                page = browser.new_page()
                errors = []
                page.on("pageerror", lambda error: errors.append(str(error)))
                page.route(origin + "/", lambda route: route.fulfill(content_type="text/html",
                    body='<meta charset="utf-8"><script src="/journey-store.js"></script>'))
                verify(page, origin)
                assert not errors, errors
                browser.close()
        finally:
            server.shutdown()
    print("Journey store OK: persistence, corruption, expiration, count and byte budgets, clear and unavailable storage")


if __name__ == "__main__":
    main()
