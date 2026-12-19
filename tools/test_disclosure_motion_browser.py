"""Native disclosure semantics survive animated open/close, interruption and reduced motion."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, open_panel, wait_for_map


def main():
    parser=argparse.ArgumentParser();parser.add_argument('--chromium');args=parser.parse_args()
    assets=Path(__file__).resolve().parents[1]/'app/src/main/assets'
    server=ThreadingHTTPServer(('127.0.0.1',0),partial(QuietHandler,directory=str(assets)))
    threading.Thread(target=server.serve_forever,daemon=True).start()
    origin=f'http://127.0.0.1:{server.server_port}'
    errors=[]
    try:
      with sync_playwright() as p:
        browser=p.chromium.launch(executable_path=args.chromium,args=['--use-angle=swiftshader','--enable-unsafe-swiftshader'])
        context=browser.new_context(viewport={'width':390,'height':844})
        context.route('**/*',lambda r:r.continue_() if r.request.url.startswith(origin) else r.abort())
        page=context.new_page();page.on('pageerror',lambda e:errors.append(str(e)))
        page.goto(origin);wait_for_map(page)
        open_panel(page)
        page.locator('#layers-sheet').evaluate('e=>Promise.all(e.getAnimations().map(a=>a.finished))')
        disclosure=page.locator('.advanced-layer-tools')
        summary=disclosure.locator(':scope > summary')
        closed=disclosure.bounding_box()['height']
        outer=page.locator('#layers-sheet').bounding_box()
        def toggle_and_measure():
            # Sample the real animation during keyboard activation. Under load
            # even the first Playwright round trip can outlast the 190 ms motion.
            disclosure.evaluate("""element=>{
              window.motionSamples = null;
              window.addEventListener('click', () => {
                const anim = element.getAnimations().find(a => a.effect.getKeyframes().some(f => f.height));
                if (!anim || anim.playState !== 'running') return;
                const duration = anim.effect.getComputedTiming().duration;
                window.motionSamples = [0.12, 0.25, 0.50].map(fraction => {
                  anim.currentTime = duration * fraction;
                  return element.getBoundingClientRect().height;
                });
                anim.currentTime = 0;
              }, {once:true});
            }""")
            summary.focus();page.keyboard.press('Enter')
            disclosure.evaluate('e=>Promise.all(e.getAnimations().map(a=>a.finished))')
            return page.evaluate('window.motionSamples')
        motion=toggle_and_measure()
        expanded=disclosure.bounding_box()['height']
        assert expanded>closed+30,(closed,motion,expanded)
        assert motion and closed+.5<motion[0]<motion[1]<motion[2]<expanded-.5,motion
        assert disclosure.evaluate('e=>e.open')
        assert page.locator('#layers-sheet').bounding_box()==outer
        preset_name=page.locator('#preset-name')
        preset_name.fill('Набор')
        motion=toggle_and_measure()
        assert motion and closed+.5<motion[2]<motion[1]<motion[0]<expanded-.5,motion
        assert not disclosure.evaluate('e=>e.open')
        assert abs(disclosure.bounding_box()['height']-closed)<.5
        assert page.evaluate('document.activeElement.textContent')=='Свои данные и наборы'
        summary.focus();page.keyboard.press('Enter');page.keyboard.press('Enter');page.keyboard.press('Enter')
        disclosure.evaluate('e=>Promise.all(e.getAnimations().map(a=>a.finished))')
        assert disclosure.evaluate('e=>e.open')
        assert preset_name.input_value()=='Набор'
        assert disclosure.evaluate("e=>e.style.height==='' && e.style.overflow===''")

        # Leaving the page mid-collapse finishes the logical state and releases
        # its animation, so a later visit has no stale inline clipping.
        summary.focus();page.keyboard.press('Enter')
        page.locator('#nav-settings').click()
        page.wait_for_function("!document.querySelector('.advanced-layer-tools').open")
        assert disclosure.evaluate("e=>!e.getAnimations().length && e.style.height==='' && e.style.overflow===''")
        open_panel(page,'layers')
        assert not disclosure.evaluate('e=>e.open')

        # Native Back reverses the disclosure first, keeping the route alive.
        # The header close button can still close it during an expansion.
        page.locator('#close-sheet').click();page.locator('#route-open').click()
        page.locator('[data-mode=transit]').click()
        params=page.locator('.routing-parameters');params.locator('summary').click()
        assert page.evaluate('SloiApp.closeTransientUi()') is True
        page.wait_for_function("!document.querySelector('.routing-parameters').open")
        assert params.evaluate("e=>!e.getAnimations().length && e.style.overflow==='' && e.style.height===''")
        assert page.locator('#routing-panel').is_visible()
        assert params.locator('summary').evaluate('e=>document.activeElement===e')
        params.locator('summary').click()
        page.get_by_role('button',name='Закрыть маршрут',exact=True).click()
        assert page.locator('#routing-panel').is_hidden()
        assert params.evaluate("e=>e.open && !e.getAnimations().length")
        page.locator('#route-open').click()
        assert params.evaluate('e=>e.open')

        # Reduced-motion preference must change behavior, not just shorten CSS
        # decorations while a JS height animation keeps running.
        page.emulate_media(reduced_motion='reduce')
        params.locator('summary').click()
        assert params.evaluate('e=>!e.open && !e.getAnimations().length')
        params.locator('summary').click()
        assert params.evaluate('e=>e.open && !e.getAnimations().length')
        assert not errors,errors
        browser.close()
    finally:
      server.shutdown();server.server_close()
    print('Disclosure motion OK: intermediate open/close, keyboard, rapid reversal, retained controls, page/back cleanup and reduced-motion semantics')


if __name__=='__main__':main()
