"""Real screen projection follows trusted touches; no native/phone proof implied."""
import argparse
import math
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading

from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map
from test_map_gestures_browser import (
    TOUCH_ROTATION_GAIN, angle_delta, assert_camera_axes, camera, pair_at, same_center, send_touch, set_camera,
)


def begin(page, cdp, bearing=37):
    page.evaluate("""bearing => {
      closeSheet();
      map.jumpTo({center:[30.32,59.9],zoom:15,pitch:0,bearing,
        padding:{top:0,right:0,bottom:0,left:0}});
      window.rotationScreenSamples=[];window.rotationTrusted=[];
      window.rotationScreenState=()=>{
        const a=map.project([30.32,59.9]),b=map.project([30.323,59.9]);
        return {angle:Math.atan2(b.y-a.y,b.x-a.x)*180/Math.PI,
          span:Math.hypot(b.x-a.x,b.y-a.y),
          zoom:map.getZoom(),pitch:map.getPitch(),center:map.getCenter().toArray()};
      };
      window.rotationScreenRecord=()=>rotationScreenSamples.push(rotationScreenState());
      window.rotationTouchRecord=event=>rotationTrusted.push(event.isTrusted);
      map.on('move',rotationScreenRecord);
      window.addEventListener('touchstart',rotationTouchRecord,true);
    }""", bearing)
    initial=page.evaluate('rotationScreenState()')
    send_touch(cdp,'touchStart',pair_at(70,0))
    return initial


def move(page, cdp, radius, angle):
    page.wait_for_timeout(24)
    send_touch(cdp,'touchMove',pair_at(radius,angle))
    page.wait_for_timeout(24)
    return page.evaluate('rotationScreenState()')


def finish(page, cdp):
    try:
        send_touch(cdp,'touchEnd',[])
        page.wait_for_function('!mapTouchActive && !map.isMoving() && map.dragPan.isEnabled()')
        result=page.evaluate('({samples:rotationScreenSamples,trusted:rotationTrusted,final:rotationScreenState()})')
        assert result['trusted'] and all(result['trusted']),result
        return result
    finally:
        page.evaluate("""() => {
          map.off('move',rotationScreenRecord);
          window.removeEventListener('touchstart',rotationTouchRecord,true);
        }""")


def projected_travel(initial, samples):
    previous=initial['angle'];travel=0;increments=[]
    for state in samples:
        step=angle_delta(state['angle']-previous)
        travel+=step;increments.append(step);previous=state['angle']
    return travel,increments


def unchanged_axes(initial, states):
    for state in states:
        assert abs(state['zoom']-initial['zoom'])<.01,(initial,state)
        assert abs(state['pitch']-initial['pitch'])<.01,(initial,state)
        assert all(abs(a-b)<1e-8 for a,b in zip(state['center'],initial['center'])),(initial,state)


def assert_projected_step(before, after, radius_ratio, finger_turn):
    zoom_step = math.log2(radius_ratio)
    screen_turn = finger_turn * TOUCH_ROTATION_GAIN
    assert abs(after['zoom'] - before['zoom'] - zoom_step) < .01, (before, after, zoom_step)
    assert abs(math.log2(after['span'] / before['span']) - zoom_step) < .01, (before, after, zoom_step)
    assert abs(angle_delta(after['angle'] - before['angle'] - screen_turn)) < .2, (before, after, screen_turn)
    assert abs(after['pitch'] - before['pitch']) < .01, (before, after)
    same_center(before, after)


def short_live_turn(page, cdp, direction):
    initial=begin(page,cdp)
    try:
        moving=[move(page,cdp,70,direction*degrees) for degrees in range(2,11,2)]
        live=angle_delta(moving[-1]['angle']-initial['angle'])
    finally:
        result=finish(page,cdp)
    travel,increments=projected_travel(initial,result['samples'])
    # Small adjustments must be visible before finger-up, in finger direction.
    assert live*direction>1,{'direction':direction,'live':live,'samples':result['samples']}
    # Only the first two-degree sample can be discarded before activation.
    assert 8 * TOUCH_ROTATION_GAIN - .2 <= travel * direction <= 10 * TOUCH_ROTATION_GAIN + .2, (
        direction, travel)
    for previous, current in zip(moving[1:], moving[2:]):
        assert_projected_step(previous, current, 1, direction * 2)
    assert max(map(abs,increments),default=0)<=8,{'direction':direction,'increments':increments}
    assert abs(angle_delta(result['final']['angle']-moving[-1]['angle']))<1,result
    unchanged_axes(initial,result['samples'])
    return {'direction':direction,'live':live,'screenTravel':travel,'maxUpdate':max(map(abs,increments),default=0)}


def long_turn(page, cdp, direction):
    # Projected geometry, not normalized bearing, defines actual screen motion.
    initial=begin(page,cdp,bearing=170*direction)
    try:
        for degrees in range(5,271,5):move(page,cdp,70,direction*degrees)
    finally:
        result=finish(page,cdp)
    travel,increments=projected_travel(initial,result['samples'])
    assert abs(travel - direction * 270 * TOUCH_ROTATION_GAIN) < .3, {'direction':direction,'travel':travel}
    assert all(step*direction>=-.1 for step in increments),{'direction':direction,'increments':increments}
    assert max(map(abs,increments),default=0)<=12,{'direction':direction,'increments':increments}
    unchanged_axes(initial,result['samples'])
    return {'direction':direction,'screenTravel':travel,'maxUpdate':max(map(abs,increments),default=0)}


def turn_then_pinch(page, cdp, direction):
    initial=begin(page,cdp)
    try:
        for degrees in range(5,36,5):turned=move(page,cdp,70,direction*degrees)
        before_handover=angle_delta(turned['angle']-initial['angle'])
        assert abs(before_handover - direction * 35 * TOUCH_ROTATION_GAIN) < .3, (
            direction, before_handover)
        zooming=[move(page,cdp,radius,direction*35) for radius in [76,85,100,115,100]]
    finally:
        result=finish(page,cdp)
    # Radial motion after a turn keeps the current camera orientation.
    for state in [*zooming,result['final']]:
        assert abs(angle_delta(state['angle']-turned['angle']))<1,{'direction':direction,'turned':turned,'after':state}
        assert abs(state['pitch']-initial['pitch'])<.01,(initial,state)
        assert all(abs(a-b)<1e-8 for a,b in zip(state['center'],initial['center'])),(initial,state)
    assert result['final']['zoom'] > turned['zoom'] + .3, result
    return {'direction':direction,'screenTravelBeforePinch':before_handover,
      'screenTravelAfterPinch':angle_delta(result['final']['angle']-initial['angle']),
      'zoomBefore':turned['zoom'],'zoomAfter':result['final']['zoom']}


def combined_motion(page, cdp, direction):
    initial = begin(page, cdp)
    # Change span and angle on the same samples, then reverse both together.
    path = [(77, 6), (84, 13), (97, 23), (108, 31), (96, 24), (85, 13)]
    try:
        rendered = [move(page, cdp, radius, direction * angle) for radius, angle in path]
        # Past the SDK's small initial activation thresholds, every move must
        # update both axes on screen while the fingers are still down.
        for index in range(2, len(path)):
            last_radius, last_angle = path[index - 1]
            radius, angle = path[index]
            assert_projected_step(rendered[index - 1], rendered[index], radius / last_radius,
                                  direction * (angle - last_angle))
        assert rendered[3]['zoom'] > initial['zoom'] + .5, rendered
        assert_projected_step(initial, rendered[3], 108 / 70, direction * 31)
    finally:
        result = finish(page, cdp)
    assert_projected_step(rendered[-1], result['final'], 1, 0)
    return {'direction': direction, 'liveZoom': rendered[3]['zoom'],
            'liveScreenTurn': angle_delta(rendered[3]['angle'] - initial['angle'])}


def pinch_turn_pinch(page, cdp, direction):
    initial = begin(page, cdp)
    first_pinch = [77, 88, 103] if direction > 0 else [64, 58, 52]
    radius = first_pinch[-1]
    try:
        zoomed = [move(page, cdp, span, 0) for span in first_pinch][-1]
        assert (zoomed['zoom'] - initial['zoom']) * direction > .3, (initial, zoomed)
        assert abs(angle_delta(zoomed['angle'] - initial['angle'])) < .2, (initial, zoomed)
        previous_angle, previous = 0, zoomed
        for degrees in [8, 15, 23, 17, 9]:
            angle = direction * degrees
            turned = move(page, cdp, radius, angle)
            assert_projected_step(previous, turned, 1, angle - previous_angle)
            previous_angle, previous = angle, turned

        # Return to pinch at the current bearing without touching up. The
        # first pinch already activated zoom, so even the first new span
        # change must be visible without a second activation dead zone.
        spans = [98, 90, 81, 88] if direction > 0 else [55, 62, 71, 65]
        previous_radius = radius
        for span in spans:
            pinched = move(page, cdp, span, previous_angle)
            assert_projected_step(previous, pinched, span / previous_radius, 0)
            previous_radius, previous = span, pinched
    finally:
        result = finish(page, cdp)
    assert_projected_step(previous, result['final'], 1, 0)
    return {'direction': direction, 'zoomAfterFirstPinch': zoomed['zoom'],
            'zoomAfterSecondPinch': previous['zoom'],
            'screenTurn': angle_delta(previous['angle'] - initial['angle'])}


def compass_reset(page, reduced_motion):
    page.emulate_media(reduced_motion="reduce" if reduced_motion else "no-preference")
    set_camera(page, pitch=29, bearing=-171 if reduced_motion else 68)
    before = camera(page)
    button = page.get_by_role("button", name="Север вверху", exact=True)
    needle_matches_camera = """() => {
      const node = document.getElementById("compass-needle");
      const matrix = new DOMMatrixReadOnly(getComputedStyle(node).transform);
      const bearing = -map.getBearing() * Math.PI / 180;
      return Math.abs(matrix.b - Math.sin(bearing)) < .002
        && Math.abs(matrix.a - Math.cos(bearing)) < .002;
    }"""
    page.wait_for_function(needle_matches_camera)
    page.evaluate("""() => {
      window.compassRotationSamples = [];
      window.recordCompassRotation = () => compassRotationSamples.push({
        bearing: map.getBearing(), pitch: map.getPitch(), zoom: map.getZoom(),
        center: map.getCenter().toArray(),
      });
      map.on('rotate', recordCompassRotation);
    }""")
    try:
        button.tap()
        page.wait_for_function("!map.isMoving() && Math.abs(map.getBearing()) < .01")
        samples = page.evaluate("compassRotationSamples")
    finally:
        page.evaluate("map.off('rotate', recordCompassRotation)")
    assert samples, before
    after = camera(page)
    for sample in [*samples, after]:
        same_center(before, sample)
        assert_camera_axes(before, sample, "zoom", "pitch")
    intermediate = [sample for sample in samples if .1 < abs(sample["bearing"]) < abs(before["bearing"]) - .1]
    assert bool(intermediate) != reduced_motion, (reduced_motion, samples)
    page.wait_for_function(needle_matches_camera)
    return {"reducedMotion": reduced_motion, "initialBearing": before["bearing"], "updates": len(samples)}


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--chromium');args=parser.parse_args()
    assets=Path(__file__).resolve().parents[1]/'app/src/main/assets'
    server=ThreadingHTTPServer(('127.0.0.1',0),partial(QuietHandler,directory=str(assets)))
    threading.Thread(target=server.serve_forever,daemon=True).start()
    origin=f'http://127.0.0.1:{server.server_port}'
    errors=[];failures=[]
    try:
        with sync_playwright() as p:
            browser=p.chromium.launch(executable_path=args.chromium,
              args=['--use-angle=swiftshader','--enable-unsafe-swiftshader'])
            context=browser.new_context(viewport={'width':390,'height':844},is_mobile=True,has_touch=True)
            context.route('**/*',lambda route:route.continue_() if route.request.url.startswith(origin) else route.abort())
            page=context.new_page();page.on('pageerror',lambda error:errors.append(str(error)))
            page.goto(origin);wait_for_map(page);cdp=context.new_cdp_session(page)
            page.locator('#loading').wait_for(state='hidden')
            for test in [short_live_turn,long_turn,turn_then_pinch,combined_motion,pinch_turn_pinch]:
                for direction in [1,-1]:
                    try:print(test.__name__,test(page,cdp,direction),flush=True)
                    except AssertionError as error:
                        failures.append((test.__name__,direction,str(error)))
                        print('FAIL',test.__name__,direction,str(error),flush=True)
            for reduced_motion in [False, True]:
                print("compass_reset", compass_reset(page, reduced_motion), flush=True)
            assert not errors,errors
            assert not failures,failures
            browser.close()
    finally:
        server.shutdown();server.server_close()
    print('Rotation motion OK: damped live turns in both directions, continuous arcs, concurrent pinch and turn, and compass reset')


if __name__=='__main__':main()
