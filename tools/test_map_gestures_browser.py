"""Trusted touch gestures, controlled release correction and map camera state."""

import argparse
import math
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


TOUCH_ROTATION_GAIN = .85


def send_touch(cdp, kind, points, timestamp=None):
    event = {"type": kind, "touchPoints": [
        {"x": x, "y": y, "id": index, "radiusX": 5, "radiusY": 5, "force": 1}
        for index, (x, y) in enumerate(points)]}
    if timestamp is not None:
        event["timestamp"] = timestamp
    cdp.send("Input.dispatchTouchEvent", event)


def move_touches(page, cdp, start, end, steps=10):
    for step in range(1, steps + 1):
        page.wait_for_timeout(24)
        send_touch(cdp, "touchMove", [(x + (end[index][0] - x) * step / steps,
            y + (end[index][1] - y) * step / steps) for index, (x, y) in enumerate(start)])


def gesture(page, cdp, start, end):
    send_touch(cdp, "touchStart", start)
    try:
        move_touches(page, cdp, start, end)
    finally:
        send_touch(cdp, "touchEnd", [])
    page.wait_for_function("!map.isMoving()")


def camera(page):
    return page.evaluate("({center:map.getCenter().toArray(),zoom:map.getZoom(),pitch:map.getPitch(),bearing:map.getBearing()})")


def same_center(before, after):
    assert all(abs(a - b) < 1e-8 for a, b in zip(before["center"], after["center"])), (before, after)


def anchor_at(page, midpoint):
    return page.evaluate("point => map.unproject(point).toArray()", midpoint)


def assert_anchor(page, anchor, midpoint):
    pixel = page.evaluate("anchor => {const {x,y}=map.project(anchor); return [x,y]}", anchor)
    assert math.dist(pixel, midpoint) < .5, (pixel, midpoint)


# Centered pairs (also used by the rotation tests) on the 390 x 844 viewport.
def pair_at(radius, degrees, center=(195, 422)):
    radians = math.radians(degrees)
    x, y = radius * math.cos(radians), radius * math.sin(radians)
    return [(center[0] - x, center[1] - y), (center[0] + x, center[1] + y)]


def angle_delta(value):
    return (value + 180) % 360 - 180


def set_camera(page, pitch=29, bearing=37):
    page.evaluate("""([pitch,bearing]) => {
        map.jumpTo({center:[30.32,59.9],zoom:15,pitch,bearing});
    }""", [pitch, bearing])


def assert_camera_axes(before, after, *axes):
    for axis in axes:
        change = after[axis] - before[axis]
        if axis == "bearing":
            change = angle_delta(change)
        assert abs(change) < .01, (axis, before, after)


def pure_pinches(page, cdp):
    for start, end, offset in [(65, 112, (0, 0)), (113, 68, (28, 55))]:
        set_camera(page)
        before = camera(page)
        page.evaluate("""() => {
            window.gestureWork = {moves:0, writes:0, wholeStyle:0, cancels:0};
            if (window.gestureInstrumentation) return;
            window.gestureInstrumentation=true;
            map.on("moveend",()=>gestureWork.moves++);
            const write = Storage.prototype.setItem;
            Storage.prototype.setItem = function(key,value) {
              if (key==='sloi-map-camera'||key==='sloi-pitch-angle') gestureWork.writes++;
              return write.call(this,key,value);
            };
            const apply=applyMapState;
            applyMapState=(...args)=>{gestureWork.wholeStyle++;return apply(...args)};
            window.AndroidHost={cancelShadowFrame(){gestureWork.cancels++}};
        }""")
        # Projection uses canvas pixels; the contacts use client coordinates.
        midpoint = (130, 320)
        anchor = anchor_at(page, midpoint)
        client = (midpoint[0] + offset[0], midpoint[1] + offset[1])
        page.evaluate("([x,y])=>map.getContainer().style.transform=`translate(${x}px,${y}px)`", offset)
        try:
            gesture(page, cdp, pair_at(start, 37, client), pair_at(end, 37, client))
        finally:
            page.evaluate("map.getContainer().style.transform=''")
        after = camera(page)
        work = page.evaluate("gestureWork")
        assert work["moves"] > 1 and work["writes"] == 2, work
        assert work["wholeStyle"] == 0 and work["cancels"] == 0, work
        assert_anchor(page, anchor, midpoint)
        assert_camera_axes(before, after, "pitch", "bearing")
        # The SDK may discard a small span change before activating pinch.
        expected = before["zoom"] + math.log2(end / start)
        assert abs(after["zoom"] - expected) < .12, (before, after, expected)


def pure_turn(page, cdp):
    midpoint = (130, 320)
    # Also turn without lifting after a pinch has activated the zoom handler.
    for start in (90, 65):
        set_camera(page)
        send_touch(cdp, "touchStart", pair_at(start, 0, midpoint))
        try:
            if start != 90:
                send_touch(cdp, "touchMove", pair_at(90, 0, midpoint))
                page.wait_for_function("map.getZoom() > 15.2")
            before = camera(page)
            page.wait_for_timeout(24)
            send_touch(cdp, "touchMove", pair_at(90, 24, midpoint))
        finally:
            send_touch(cdp, "touchEnd", [])
        page.wait_for_function("!mapTouchActive && !map.isMoving()")
        after = camera(page)
        same_center(before, after)
        assert_camera_axes(before, after, "zoom", "pitch")
        assert abs(angle_delta(after["bearing"] - before["bearing"])) > 10, after


def burst_inputs(page):
    # Dispatch several motion samples within a single event-loop task,
    # as can happen when the renderer falls behind hardware input.
    result = page.evaluate("""async () => {
        const target = map.getCanvas();
        const current = () => ({
            center: map.getCenter().toArray(), zoom: map.getZoom(),
            pitch: map.getPitch(), bearing: map.getBearing()
        });
        let moves = 0;
        const count = () => moves++;
        map.on("moveend", count);
        function dispatch(type, points, changed=points) {
            const convert = values => values.map(([x,y],index) => new Touch({
                identifier:index, target, clientX:x, clientY:y, pageX:x, pageY:y, screenX:x, screenY:y
            }));
            target.dispatchEvent(new TouchEvent(type, {
                bubbles:true, cancelable:true, touches:convert(points),
                targetTouches:convert(points), changedTouches:convert(changed)
            }));
        }
        function pairAt(radius,degrees,centerY=420) {
            const radians=degrees*Math.PI/180;
            const x=radius*Math.cos(radians), y=radius*Math.sin(radians);
            return [[190-x,centerY-y],[190+x,centerY+y]];
        }
        const frame = () => new Promise(resolve => requestAnimationFrame(resolve));
        async function run(burst, scenario) {
            map.jumpTo({center:[30.32,59.9],zoom:scenario.zoom ?? 15,pitch:29,bearing:175});
            const before=current();
            await frame();
            moves=0;
            dispatch("touchstart",scenario.start);
            for (const [index,points] of scenario.samples.entries()) {
                dispatch("touchmove",points);
                if (index===0 && Math.abs(current().zoom-before.zoom)<.01 &&
                    Math.abs(current().pitch-before.pitch)<.01) throw Error("First sample was delayed");
                if (!burst) await frame();
            }
            const end = scenario.samples.at(-1);
            if (scenario.cancel) dispatch("touchcancel",[],end);
            else if (scenario.third) {
                dispatch("touchstart",[...end,[310,460]]);
                dispatch("touchmove",scenario.release);
                dispatch("touchend",[],scenario.release);
            } else dispatch("touchend",[],scenario.release);
            const after=current(), count=moves;
            await frame();
            if (JSON.stringify(current())!==JSON.stringify(after) || mapTouchActive ||
                !map.dragPan.isEnabled()) throw Error("Camera changed after ending gesture");
            return {count,after};
        }
        const scenarios = [
            // Slow pinch with vertical drift must not become a tilt.
            {start:pairAt(70,0),samples:[pairAt(80,0),pairAt(82,0,416),pairAt(84,0,412),pairAt(86,0,408)],
             release:pairAt(86,0,408)},
            // A burst of incremental zoom and wrapped rotations followed by
            // a different final sample simulates a raw Android pointer-up.
            {start:pairAt(70,0,310),samples:Array.from({length:45},(_,i)=>pairAt(90+i*.7,12+i*.6,315+i)),
             release:pairAt(106,30,343)},
            // Reversing near maxZoom must lose the same excess movement
            // for every sample, even when rendering only the final pose.
            {start:pairAt(70,0),zoom:18.8,samples:[pairAt(100,10),pairAt(130,24),pairAt(92,35),pairAt(80,44)],
             release:pairAt(77,48)},
            // A transform can become a coherent pitch gesture before the next
            // frame. The new mode starts from the accumulated camera pose.
            {start:pairAt(70,0),samples:[pairAt(90,15),...Array.from({length:12},(_,i)=>pairAt(90,15,420-6*(i+1))),
                 pairAt(115,40,350),pairAt(118,43,350)],release:pairAt(116,42,350)},
            {start:pairAt(70,0),samples:Array.from({length:12},(_,i)=>pairAt(90+i,12+i)),cancel:true},
            {start:pairAt(70,0),samples:Array.from({length:12},(_,i)=>pairAt(90+i,12+i)),third:true,
             release:pairAt(80,-20)}
        ];
        try {
            const results=[];
            for (const scenario of scenarios) {
                results.push({individual:await run(false,scenario),burst:await run(true,scenario)});
            }
            return results;
        } finally { map.off("moveend",count); }
    }""")
    assert abs(result[0]["individual"]["after"]["pitch"] - 29) < .01, result[0]
    for scenario in result:
        individual, burst = scenario["individual"], scenario["burst"]
        same_center(individual["after"], burst["after"])
        assert_camera_axes(individual["after"], burst["after"], "zoom", "pitch", "bearing")
        assert burst["count"] <= 2 and burst["count"] < individual["count"], scenario
    print(f"Pair burst camera updates {result[0]['individual']['count']} -> {result[0]['burst']['count']}")


def coincident_contacts(page, cdp):
    # A transient zero span has no angle or scale. Continue from the last
    # valid pair, or wait for the first valid pair if contacts started together.
    for start, baseline, radii in [(70, 70, [40, 8, 0, 2, 8, 40]),
                                   (0, 20, [0, 20, 30, 40])]:
        set_camera(page)
        before = camera(page)
        previous = before
        send_touch(cdp, "touchStart", pair_at(start, 0))
        try:
            for radius in radii:
                page.wait_for_timeout(24)
                send_touch(cdp, "touchMove", pair_at(radius, 0))
                current = camera(page)
                same_center(before, current)
                assert_camera_axes(before, current, "pitch", "bearing")
                assert math.isfinite(current["zoom"]), current
                zoom = previous["zoom"] if not radius else before["zoom"] + math.log2(radius / baseline)
                assert abs(current["zoom"] - zoom) < .12, (start, radius, current, zoom)
                previous = current
        finally:
            send_touch(cdp, "touchEnd", [])
        page.wait_for_function("!mapTouchActive && !map.isMoving() && map.dragPan.isEnabled()")
        assert_camera_axes(previous, camera(page), "zoom", "pitch", "bearing")


def tilt_two_fingers(page, cdp):
    set_camera(page, pitch=0)
    before = camera(page)
    page.evaluate("""() => {
        window.trustedPitch=false;
        map.once('pitchstart',event=>{trustedPitch=event.originalEvent?.isTrusted===true});
    }""")
    gesture(page, cdp, [(140, 460), (240, 460)], [(140, 370), (240, 370)])
    after = camera(page)
    assert page.evaluate("trustedPitch"), after
    assert 15 < after["pitch"] <= 60, after
    assert page.evaluate("state.mode") == "3d"
    same_center(before, after)
    assert_camera_axes(before, after, "zoom", "bearing")

    # Vertically offset contacts can join at different times. A small lead
    # from the first finger should not prevent their common tilt.
    set_camera(page, pitch=0)
    start = [(120, 370), (240, 470)]
    send_touch(cdp, "touchStart", start[:1])
    try:
        page.wait_for_timeout(40)
        send_touch(cdp, "touchStart", start)
        lead = [(120, 368), start[1]]
        send_touch(cdp, "touchMove", lead)
        move_touches(page, cdp, lead, [(120, 295), (240, 395)])
    finally:
        send_touch(cdp, "touchEnd", [])
    page.wait_for_function("!mapTouchActive && !map.isMoving()")
    after = camera(page)
    assert after["pitch"] > 25, after
    same_center(before, after)
    assert_camera_axes(before, after, "zoom", "bearing")


def tilt_after_a_longer_lead(page, cdp):
    # One finger can initially move far enough to start a transform before
    # the other joins it in a coherent vertical motion.
    set_camera(page, pitch=0)
    anchor = anchor_at(page, (170, 435))
    start = [(120, 370), (220, 500)]
    send_touch(cdp, "touchStart", start[:1])
    try:
        page.wait_for_timeout(40)
        send_touch(cdp, "touchStart", start)
        lead = [(120, 340), start[1]]
        send_touch(cdp, "touchMove", lead)
        page.wait_for_timeout(150)
        before_tilt = camera(page)
        assert_anchor(page, anchor, (170, 420))
        # The lead zoomed. Keep the span fixed from here to isolate tilt.
        move_touches(page, cdp, lead, [(120, 250), (220, 410)])
    finally:
        send_touch(cdp, "touchEnd", [])
    page.wait_for_function("!mapTouchActive && !map.isMoving()")
    after = camera(page)
    assert after["pitch"] > 25, after
    same_center(before_tilt, after)
    assert_camera_axes(before_tilt, after, "zoom", "bearing")


def pan_one_finger(page, cdp):
    before = camera(page)
    gesture(page, cdp, [(150, 410)], [(215, 440)])
    after = camera(page)
    assert any(abs(a - b) > 1e-5 for a, b in zip(before["center"], after["center"])), (before, after)
    assert_camera_axes(before, after, "pitch", "zoom", "bearing")


def capture_and_cancel(page, cdp):
    set_camera(page)
    before = camera(page)
    # Pair translation never pans, even after one of the two fingers lifts.
    gesture(page, cdp, [(120, 400), (230, 430)], [(170, 400), (280, 430)])
    assert camera(page) == before
    send_touch(cdp, "touchStart", [(140, 400), (240, 400)])
    try:
        send_touch(cdp, "touchEnd", [(140, 400)])
        move_touches(page, cdp, [(140, 400)], [(220, 470)])
    finally:
        send_touch(cdp, "touchEnd", [])
    assert camera(page) == before

    # Three contacts never control the camera, including after the third
    # finger joins an active pair and then leaves.
    gesture(page, cdp, [(100, 380), (190, 420), (280, 460)], [(70, 290), (190, 330), (310, 370)])
    assert camera(page) == before
    pair = pair_at(70, 0)
    changed = pair_at(100, 25)
    send_touch(cdp, "touchStart", pair)
    try:
        move_touches(page, cdp, pair, changed, steps=4)
        frozen = camera(page)
        assert abs(frozen["zoom"] - before["zoom"]) > .2, frozen
        assert abs(angle_delta(frozen["bearing"] - before["bearing"])) > 10, frozen
        send_touch(cdp, "touchStart", [*changed, (300, 460)])
        send_touch(cdp, "touchEnd", changed)
        move_touches(page, cdp, changed, pair_at(70, -20), steps=4)
    finally:
        send_touch(cdp, "touchEnd", [])
    page.wait_for_function("!mapTouchActive && !map.isMoving() && map.dragPan.isEnabled()")
    assert camera(page) == frozen, (frozen, camera(page))
    pan_one_finger(page, cdp)

    send_touch(cdp, "touchStart", pair)
    page.wait_for_function("mapTouchActive && !map.dragPan.isEnabled()")
    send_touch(cdp, "touchCancel", [])
    page.wait_for_function("!mapTouchActive && map.dragPan.isEnabled()")
    pan_one_finger(page, cdp)


def corrected_release(page, cdp, release):
    """Use trusted moves and inject raw ends to model Android resampling."""
    set_camera(page)
    page.evaluate("""() => {
        window.lastPairMove=[];
        window.recordPairMove=event=>{
            if(event.isTrusted && event.touches.length===2)lastPairMove=Array.from(event.touches,
                touch=>({id:touch.identifier,x:touch.clientX,y:touch.clientY}));
        };
        window.addEventListener('touchmove',recordPairMove,true);
    }""")
    before = camera(page)
    samples = [(70, 0, (135, 335)), (80, 12, (146, 340)), (95, 26, (157, 345)), (110, 40, (168, 350))]
    anchor = anchor_at(page, samples[0][2])
    send_touch(cdp, "touchStart", pair_at(*samples[0]))
    try:
        for sample in samples[1:]:
            page.wait_for_timeout(24)
            send_touch(cdp, "touchMove", pair_at(*sample))
        page.wait_for_function("""expected=>lastPairMove.length===2 &&
            lastPairMove.every((point,index)=>Math.abs(point.x-expected[index][0])<.1 &&
                Math.abs(point.y-expected[index][1])<.1)""", arg=pair_at(*samples[-1]))
        predicted = camera(page)
        assert_anchor(page, anchor, samples[-1][2])
        assert predicted["zoom"] > before["zoom"] + .4, predicted
        expected_turn = -(samples[-1][1] - samples[0][1]) * TOUCH_ROTATION_GAIN
        assert abs(angle_delta(predicted["bearing"] - before["bearing"] - expected_turn)) < .1, predicted
        actual_radius, actual_angle, midpoint = 100, 34, (172, 350)
        raw = pair_at(actual_radius, actual_angle, midpoint)
        states = page.evaluate("""({points,release})=>{
            const target=map.getCanvas();
            const touch=(index,[x,y])=>new Touch({identifier:lastPairMove[index].id,target,
                clientX:x,clientY:y,pageX:x,pageY:y,screenX:x,screenY:y});
            const snapshot=()=>({center:map.getCenter().toArray(),zoom:map.getZoom(),
                pitch:map.getPitch(),bearing:map.getBearing()});
            const trusted=[];
            const dispatch=(type,touches,changedTouches)=>{
                const event=new TouchEvent(type,{bubbles:true,cancelable:true,touches,
                    targetTouches:touches,changedTouches});
                if (release === 'late' && type === 'touchend' && !touches.length)
                    Object.defineProperty(event, 'timeStamp', {value:event.timeStamp + 250});
                target.dispatchEvent(event);
                trusted.push(event.isTrusted);
            };
            const raw=points.map((point,index)=>touch(index,point));
            if(release==='simultaneous') {
                dispatch('touchend',[],raw);
                return {first:snapshot(),final:snapshot(),trusted};
            }
            // When one finger lifts, the survivor can still carry its previous
            // predicted position until its own raw pointer-up event arrives.
            dispatch('touchend',[touch(0,[lastPairMove[0].x,lastPairMove[0].y])],[raw[1]]);
            const first=snapshot();
            let survivor=raw[0];
            if(release==='survivor-moved') {
                survivor=touch(0,[points[0][0]+60,points[0][1]+25]);
                dispatch('touchmove',[survivor],[survivor]);
            }
            dispatch('touchend',[],[survivor]);
            return {first,final:snapshot(),trusted};
        }""", {"points": raw, "release": release})
        assert not any(states["trusted"]), states
        final = states["final"]
        assert_camera_axes(before, final, "pitch")
        if release in ("survivor-moved", "late"):
            predicted_first = pair_at(*samples[-1])[0]
            midpoint = tuple((a + b) / 2 for a, b in zip(predicted_first, raw[1]))
            assert final == states["first"], states
        else:
            assert abs(final["zoom"] - predicted["zoom"] - math.log2(actual_radius / samples[-1][0])) < .01, (release, predicted, states)
            corrected_turn = -(actual_angle - samples[-1][1]) * TOUCH_ROTATION_GAIN
            assert abs(angle_delta(final["bearing"] - predicted["bearing"] - corrected_turn)) < .1, (
                release, predicted, states, corrected_turn)
            if release == "staged":
                assert abs(final["zoom"] - states["first"]["zoom"]) > .02, states
                assert abs(angle_delta(final["bearing"] - states["first"]["bearing"])) > 1, states
        assert_anchor(page, anchor, midpoint)
    finally:
        send_touch(cdp, "touchEnd", [])
        page.wait_for_function("!mapTouchActive && !map.isMoving() && map.dragPan.isEnabled()")
        page.evaluate("window.removeEventListener('touchmove',recordPairMove,true)")
    settled = camera(page)
    same_center(final, settled)
    assert_camera_axes(final, settled, "zoom", "bearing", "pitch")


def visible_basemap_layers(page, theme):
    return page.evaluate("""theme => map.getStyle().layers
        .filter(layer=>layer.id.startsWith('base-'+theme+':') && map.getLayoutProperty(layer.id,'visibility')!=='none').length""", theme)


def persistent_camera_and_theme(page):
    set_camera(page, pitch=45, bearing=0)
    page.evaluate("map.zoomTo(12,{duration:240})")
    page.wait_for_function("!map.isMoving()")
    assert abs(page.evaluate("map.getPitch()") - 45) < .01
    page.reload()
    wait_for_map(page)
    assert page.evaluate("state.mode") == "3d"
    assert abs(page.evaluate("map.getPitch()") - 45) < .01
    page.evaluate("map.zoomTo(15,{duration:240})")
    page.wait_for_function("!map.isMoving()")
    assert abs(page.evaluate("map.getPitch()") - 45) < .1

    # Both themes reuse the vector source and leave the camera untouched.
    assert page.evaluate("map.getStyle().sources.openmaptiles.type") == "vector"
    assert visible_basemap_layers(page, "light") > 20
    assert visible_basemap_layers(page, "dark") == 0
    assert page.evaluate("map.getStyle().layers.some(layer=>layer.type==='symbol' && (JSON.stringify(layer.layout?.['text-field'])||'').includes('name:ru'))")
    before = camera(page)
    page.evaluate("window.originalVectorSource=map.getSource('openmaptiles')")
    open_panel(page, "settings")
    assert page.locator("#base-dark").is_hidden()
    assert page.locator("#base-light").is_hidden()
    for theme, other in [("dark", "light"), ("light", "dark")]:
        page.locator(f'#theme-options button[data-theme="{theme}"]').click()
        assert page.evaluate("document.documentElement.dataset.theme") == theme
        assert visible_basemap_layers(page, theme) > 20
        assert visible_basemap_layers(page, other) == 0
        assert page.evaluate("map.getSource('openmaptiles')===originalVectorSource")
        assert camera(page) == before

    page.locator("#mode-2d").click()
    page.locator("#settings-back").click()
    page.wait_for_function("!map.isMoving()")
    for zoom in [12, 15]:
        page.evaluate("zoom=>map.zoomTo(zoom,{duration:120})", zoom)
        page.wait_for_function("!map.isMoving()")
        assert page.evaluate("map.getPitch()") < .01
        assert page.evaluate("state.mode") == "2d"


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
            context = browser.new_context(viewport={"width": 390, "height": 844},
                is_mobile=True, has_touch=True, device_scale_factor=2)
            context.route("**/*", lambda route: route.continue_() if route.request.url.startswith(origin) else route.abort())
            page = context.new_page()
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.evaluate("closeSheet()")
            # mapReady precedes removal of the loading overlay's hit target.
            page.locator("#loading").wait_for(state="hidden")
            page.wait_for_function("map.getCanvasContainer().contains(document.elementFromPoint(140,460))")
            assert page.evaluate("state.mode") == "2d"
            assert page.evaluate("!map.touchPitch.isEnabled() && !map.touchZoomRotate.isEnabled()")
            cdp = context.new_cdp_session(page)
            tilt_two_fingers(page, cdp)
            tilt_after_a_longer_lead(page, cdp)
            pure_pinches(page, cdp)
            pure_turn(page, cdp)
            burst_inputs(page)
            coincident_contacts(page, cdp)
            capture_and_cancel(page, cdp)
            for release in ["simultaneous", "staged", "survivor-moved", "late"]:
                corrected_release(page, cdp, release)
            persistent_camera_and_theme(page)
            page.evaluate("map.remove()")
            page.wait_for_timeout(50)
            assert not errors, errors
            browser.close()
    finally:
        server.shutdown()
        server.server_close()
    print("Map gestures OK: centered tilt and turn, anchored pinch, coincident contacts, single-finger pan, three-finger block, cancellation and release correction")


if __name__ == "__main__":
    main()
