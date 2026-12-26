"""Real MapLibre source/rendered positions interpolate without rebuilding sprites."""
import argparse
from functools import partial
from http.server import ThreadingHTTPServer
from pathlib import Path
import threading
from playwright.sync_api import sync_playwright
from test_browser import QuietHandler, wait_for_map


def verify_partial_motion(page):
    # Step the interpolator manually. MapLibre still processes each change in
    # its real worker, so this never relies on hitting a specific frame rate.
    page.evaluate("""() => {
      const original = window.SloiGeoJsonMotion;
      let time = 0, next;
      window.stepMotion = ms => { time = ms; const tick = next; next = null; tick(); };
      window.SloiGeoJsonMotion = { create(opts) {
        return original.create({...opts, now: () => time,
          requestFrame(tick) { next = tick; return 1; }, cancelFrame() { next = null; }});
      }};
      window.fleet = (name, lon, heading, second, reverse=false) => {
        const frame = fix(lon, heading, '2026-11-24T12:00:0' + second + 'Z');
        for (let i=2; i<=80; i++) {
          const still=fix(30.35+i/10000, 0, '2026-11-24T12:00:00Z').features[0];
          still.id = 'bus:' + i;
          frame.features.push(still);
        }
        if (reverse) frame.features.reverse();
        motionProof.setGeoJson(name, frame, motionOptions);
      };
      try { fleet('fleet', 30.3297, 359, 0); }
      finally { window.SloiGeoJsonMotion = original; }
      window.fleetSource=map.getSource('module-motion-proof:fleet-source');
      window.patches=[]; window.snapshots=0;
      const set=fleetSource.setData.bind(fleetSource), patch=fleetSource.updateData.bind(fleetSource);
      fleetSource.setData=data=>{ snapshots++; return set(data); };
      fleetSource.updateData=diff=>{ patches.push(diff); return patch(diff); };
    }""")
    page.wait_for_function("fleetSource.loaded()")
    page.evaluate("fleet('fleet',30.3303,1,1)")
    page.wait_for_function("fleetSource.loaded()")
    page.evaluate("stepMotion(600)")
    page.wait_for_function("fleetSource.loaded()")
    middle = page.evaluate("""async () => {
        const {features} = await fleetSource.getData();
        const {geometry, properties} = features[0];
        return {size:features.length, lon:geometry.coordinates[0], heading:properties.__moduleVehicleHeading,
          label:properties.label, still:features[79].id, patches, snapshots};
    }""")
    assert middle["size"] == 80 and middle["still"] == "bus:80" and middle["label"] == "49"
    assert abs(middle["lon"] - 30.33) < 1e-9 and middle["heading"] % 360 == 0, middle
    assert middle["snapshots"] == 1 and len(middle["patches"]) == 1, middle
    assert [row["id"] for row in middle["patches"][0]["update"]] == ["bus:1"]
    # A busy worker can miss the start of a new, reordered snapshot.
    # Its first accepted frame must include the new order before any patches.
    page.evaluate("""() => {
      const loaded = fleetSource.loaded.bind(fleetSource);
      fleetSource.loaded=()=>false;
      stepMotion(800); fleet('fleet',30.3306,5,2,true); stepMotion(1100);
      fleetSource.loaded=loaded;
      map.fire('sourcedata',{sourceId:fleetSource.id});
    }""")
    page.wait_for_function("fleetSource.loaded()")
    assert page.evaluate("snapshots===2 && patches.length===1")
    assert page.evaluate("async()=> (await fleetSource.getData()).features.at(-1).id") == "bus:1"
    page.evaluate("stepMotion(1400)")
    page.wait_for_function("fleetSource.loaded()")
    assert page.evaluate("patches.length===2 && patches.at(-1).update[0].id==='bus:1'")
    page.evaluate("stepMotion(2000)")
    page.wait_for_function("fleetSource.loaded()")
    assert page.evaluate("snapshots===3 && fleetSource._data.features.at(-1).geometry.coordinates[0]===30.3306")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--chromium')
    args = parser.parse_args()
    assets = Path(__file__).resolve().parents[1] / 'app/src/main/assets'
    server = ThreadingHTTPServer(('127.0.0.1', 0), partial(QuietHandler, directory=str(assets)))
    threading.Thread(target=server.serve_forever, daemon=True).start()
    origin = f'http://127.0.0.1:{server.server_port}'
    try:
        with sync_playwright() as p:
            browser = p.chromium.launch(executable_path=args.chromium, args=['--use-angle=swiftshader', '--enable-unsafe-swiftshader'])
            context = browser.new_context(viewport={'width': 390, 'height': 844}, color_scheme='light', device_scale_factor=1)
            def network(route):
                url = route.request.url
                if '/motion-fixture/' in url:
                    route.fulfill(body=b'', content_type='application/x-protobuf')
                elif url.startswith(origin):
                    route.continue_()
                elif url == 'https://tiles.openfreemap.org/planet':
                    route.fulfill(json={'tilejson': '3.0.0', 'tiles': [origin + '/motion-fixture/{z}/{x}/{y}.pbf']},
                                  headers={'Access-Control-Allow-Origin': '*'})
                else:
                    route.abort()
            context.route('**/*', network)
            page = context.new_page()
            errors = []
            page.on('pageerror', lambda error: errors.append(str(error)))
            page.goto(origin)
            wait_for_map(page)
            page.evaluate("""async () => {
              closeSheet();map.jumpTo({center:[30.33,59.93],zoom:17,pitch:40,bearing:30});
              moduleHost.register({id:'motion-proof',apiVersion:1,version:'1',title:'Motion',capabilities:['geojson'],defaults:{}},ctx=>{window.motionProof=ctx});
              await moduleHost.enable('motion-proof');
              // Isolate the marker's rendered pixels from nearby stop captions.
              map.setLayoutProperty('stop-names','visibility','none');
              window.motionOptions={pointMarker:'vehicle',pointHeading:'heading',pointType:'vehicleType',pointLabel:'label',pointLabelStyle:'vehicle',pointLabelColorProperty:'labelColor',pointTransitionMs:1200,color:'#1a73f0',opacity:1};
              window.fix=(lon,heading,time)=>({type:'FeatureCollection',features:[{type:'Feature',id:'bus:1',properties:{route:'49',label:'49',labelColor:'#436abd',vehicleType:'bus',heading,rawTimestamp:time},geometry:{type:'Point',coordinates:[lon,59.93]}}]});
              motionProof.setGeoJson('positions',fix(30.3297,359,'2026-11-24T12:00:00Z'),motionOptions);
              window.motionSource=map.getSource('module-motion-proof:positions-source');
              window.uploads=[];const original=motionSource.setData.bind(motionSource);
              motionSource.setData=data=>{uploads.push({time:performance.now(),lon:data.features[0]?.geometry.coordinates[0]});return original(data)};
              window.initialSprites=map.listImages().filter(id=>id.startsWith('module-motion-proof:'));
              window.beforeCamera={center:map.getCenter().toArray(),zoom:map.getZoom(),pitch:map.getPitch(),bearing:map.getBearing()};
              map.setPaintProperty('base-light:background','background-color','#ff00ff');
            }""")
            page.wait_for_function("map._idleTriggered && map.queryRenderedFeatures({layers:['module-motion-proof:positions-point']}).length > 0")
            page.evaluate("() => new Promise(resolve => { map.once('idle', resolve); map.triggerRepaint(); })")
            # Sample opaque body and number pixels over an isolated backdrop.
            # Geometry queries alone also report symbols that are still fading.
            page.evaluate("""() => {
              window.markerFrames = [];
              window.sampleMarker = () => {
                const layer = 'module-motion-proof:positions-point';
                const vehicle = map.queryRenderedFeatures({layers:[layer]})[0];
                if (!vehicle) { markerFrames.push(null); return; }
                const anchor = map.project(vehicle.geometry.coordinates);
                const gl = map.painter.context.gl;
                const pixels = new Uint8Array(52 * 52 * 4);
                gl.readPixels(Math.round(anchor.x) - 36, gl.drawingBufferHeight - Math.round(anchor.y) - 16,
                  52, 52, gl.RGBA, gl.UNSIGNED_BYTE, pixels);
                let blue = 0, white = 0;
                for (let i = 0; i < pixels.length; i += 4) {
                  const r = pixels[i], g = pixels[i + 1], b = pixels[i + 2];
                  if (r === 26 && g === 115 && b === 240) blue++;
                  // Only count white in the badge area, above/left of the body.
                  const pixel = i / 4;
                  if (r === 255 && g === 255 && b === 255 && pixel % 52 < 25 && Math.floor(pixel / 52) >= 28) white++;
                }
                markerFrames.push({lon:vehicle.geometry.coordinates[0],blue,white});
              };
              map.on('render', sampleMarker);
              motionProof.setGeoJson('positions',fix(30.3303,1,'2026-11-24T12:00:01Z'),motionOptions);
            }""")
            assert page.evaluate("map.getLayoutProperty('module-motion-proof:positions-label','icon-anchor')") == 'bottom-right'
            assert page.evaluate("map.getLayoutProperty('module-motion-proof:positions-label','icon-pitch-alignment')") == 'viewport'
            assert page.evaluate("map.getLayer('module-motion-proof:positions-label').metadata['sloi:place-on-reload']") is True
            assert page.evaluate("map.getLayoutProperty('module-motion-proof:positions-label','icon-allow-overlap')") is False
            assert page.evaluate("(()=>{const id=motionSource._data.features[0].properties.__moduleLabelImage;const image=map.getImage(id);return image.data.height/image.pixelRatio})()") == 15
            # A real source must expose intermediate positions, not just an end
            # timer followed by a teleport. This includes the first rendered GPU update.
            page.wait_for_function("motionSource._data.features[0].geometry.coordinates[0]>30.32975 && motionSource._data.features[0].geometry.coordinates[0]<30.33025")
            mid = page.evaluate("motionSource._data.features[0]")
            assert mid['properties']['__moduleVehicleHeading'] < 3 or mid['properties']['__moduleVehicleHeading'] > 357, mid
            page.wait_for_function("map.queryRenderedFeatures({layers:['module-motion-proof:positions-point']}).some(f=>f.geometry.coordinates[0]>30.32975&&f.geometry.coordinates[0]<30.33029)")
            page.wait_for_function("Math.abs(motionSource._data.features[0].geometry.coordinates[0]-30.3303)<1e-10")
            frames = page.evaluate("() => { map.off('render', sampleMarker); return markerFrames; }")
            bad = [frame for frame in frames if not frame or frame['blue'] < 25 or frame['white'] < 20]
            assert not bad, (len(bad), bad[:3])
            assert len({frame['lon'] for frame in frames}) >= 4, 'Opacity must hold across distinct rendered positions'
            result = page.evaluate("""() => ({uploads:[...uploads],sprites:map.listImages().filter(id=>id.startsWith('module-motion-proof:')),
              initialSprites, camera:{center:map.getCenter().toArray(),zoom:map.getZoom(),pitch:map.getPitch(),bearing:map.getBearing()},beforeCamera})""")
            assert 4 <= len(result['uploads']) <= 38, result['uploads']
            assert result['sprites'] == result['initialSprites'], 'Frames must reuse all existing sprite IDs'
            assert result['camera'] == result['beforeCamera'], 'Moving a vehicle must never move the camera'
            before = len(result['uploads'])
            page.wait_for_timeout(150)
            assert page.evaluate('uploads.length') == before, 'Stop uploading after reaching the latest GPS fix'
            # A repeated observation carries style changes but no backwards move.
            page.evaluate("motionProof.setGeoJson('positions',fix(30.3303,1,'2026-11-24T12:00:01Z'),motionOptions)")
            assert abs(page.evaluate('motionSource._data.features[0].geometry.coordinates[0]') - 30.3303) < 1e-10
            page.evaluate("motionProof.setGeoJson('positions',fix(30.3306,5,'2026-11-24T12:00:02Z'),motionOptions)")
            page.emulate_media(reduced_motion='reduce')
            page.wait_for_function("Math.abs(motionSource._data.features[0].geometry.coordinates[0]-30.3306)<1e-10")
            page.emulate_media(reduced_motion='no-preference')
            page.evaluate("""() => {
              const originalLoaded=motionSource.loaded.bind(motionSource);window.workerBusy=true;
              motionSource.loaded=()=>workerBusy?false:originalLoaded();window.beforeBusy=uploads.length;
              motionProof.setGeoJson('positions',fix(30.3309,10,'2026-11-24T12:00:03Z'),motionOptions);
            }""")
            page.wait_for_timeout(1400)
            # The test runner's wall clock can advance while Chromium is
            # waiting for the compositor. Let the final interpolation tick
            # run while the simulated worker is still busy.
            page.evaluate("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))")
            assert page.evaluate('uploads.length===beforeBusy'), 'A busy tile worker must not queue old animation frames'
            page.evaluate("workerBusy=false;map.fire('sourcedata',{sourceId:'module-motion-proof:positions-source'})")
            page.wait_for_function("Math.abs(motionSource._data.features[0].geometry.coordinates[0]-30.3309)<1e-10")
            assert page.evaluate('uploads.length===beforeBusy+1'), page.evaluate('uploads.slice(beforeBusy)')
            page.evaluate("""() => {
              const data = fix(30.3294, 90, '2026-11-24T12:00:03Z');
              const second = fix(30.329405, 90, '2026-11-24T12:00:03Z').features[0];
              second.id = 'bus:2'; second.properties.label = '51';
              data.features.push(second);
              motionProof.setGeoJson('crowded', data, motionOptions);
            }""")
            page.wait_for_function("map.queryRenderedFeatures({layers:['module-motion-proof:crowded-point']}).length===2")
            page.evaluate("() => new Promise(resolve => { map.once('idle', resolve); map.triggerRepaint(); })")
            assert page.evaluate("map.queryRenderedFeatures({layers:['module-motion-proof:crowded-label']}).length") == 1, \
                'Neighboring vehicles keep their markers while only one overlapping number is placed'
            verify_partial_motion(page)
            page.evaluate("motionProof.setGeoJson('positions',fix(30.3312,15,'2026-11-24T12:00:04Z'),motionOptions);window.oldUploads=uploads.length;moduleHost.disable('motion-proof')")
            page.wait_for_timeout(150)
            assert page.evaluate('uploads.length===oldUploads'), 'Disable must cancel all pending frames'
            assert page.evaluate("!map.getSource('module-motion-proof:positions-source')&&!map.listImages().some(id=>id.startsWith('module-motion-proof:'))")
            assert not errors, errors
            browser.close()
            print('Vehicle motion browser OK: opaque body and badge on moving frames, intermediate positions, shortest heading turn, bounded uploads, stable sprites/camera, reduced motion and cleanup')
    finally:
        server.shutdown()
        server.server_close()


if __name__ == '__main__':
    main()
