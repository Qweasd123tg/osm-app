package app.sloi.map;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.PointF;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;

import org.maplibre.android.camera.CameraPosition;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapView;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Debug-only, dependency-free instrumented gesture check.
 *
 * Run with the separately installed Android test APK:
 * am instrument -w -r app.sloi.map.test/app.sloi.map.NativeMapGestureInstrumentation
 *
 * Touch sequences use MotionEvent.dispatchTouchEvent directly on the real
 * MapView, including its installed listener and MapLibre's recognizers.
 */
public final class NativeMapGestureInstrumentation extends Instrumentation {
    private record Contact(int id, float x, float y) {}
    private MapView view;
    private MapLibreMap map;
    private Activity activity;
    private CameraPosition original;
    private float density;
    private float cx;
    private float cy;
    private long downTime;
    private boolean verifyScenes, windOnly, windPoint;
    private final StringBuilder report = new StringBuilder();

    @Override public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        windOnly=arguments!=null && "true".equals(arguments.getString("wind"));
        windPoint=arguments!=null && "true".equals(arguments.getString("windPoint"));
        verifyScenes=arguments!=null && "true".equals(arguments.getString("scenes"));
        start();
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        int code = Activity.RESULT_CANCELED;
        try {
            runGestureChecks();
            report.append(windPoint ? "Native wind point checks passed.\n" : windOnly
                ? "Native wind checks passed.\n" : "Native MapView gesture checks passed.\n");
            code = Activity.RESULT_OK;
        } catch (Throwable problem) {
            StringWriter trace = new StringWriter();
            problem.printStackTrace(new PrintWriter(trace));
            report.append(trace);
        } finally {
            try {
                if (map != null && original != null) runOnMainSync(() -> {
                    map.cancelAllVelocityAnimations();
                    map.cancelTransitions();
                    map.moveCamera(CameraUpdateFactory.newCameraPosition(original));
                });
                if (activity != null) runOnMainSync(activity::finish);
            } catch (Throwable cleanup) {
                report.append("Cleanup: ").append(cleanup).append('\n');
            }
        }
        result.putString("stream", "\n" + report);
        finish(code, result);
    }

    private void runGestureChecks() throws Exception {
        Intent intent = new Intent().setComponent(new ComponentName(getTargetContext(), "app.sloi.map.NativeMapActivity"))
                .setAction("app.sloi.map.OPEN_VULKAN")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        activity = startActivitySync(intent);
        view = ui(() -> findMap(activity.getWindow().getDecorView()));
        require(view != null, "MapView not found");
        CountDownLatch ready = new CountDownLatch(1);
        ui(() -> {
            view.getMapAsync(renderer -> {
                map = renderer;
                ready.countDown();
            });
            return null;
        });
        require(ready.await(30, TimeUnit.SECONDS), "MapLibre renderer did not initialize");
        long deadline = SystemClock.uptimeMillis() + 5000;
        while (ui(() -> view.getWidth() == 0 || view.getHeight() == 0) && SystemClock.uptimeMillis() < deadline)
            SystemClock.sleep(30);
        density = ui(() -> view.getResources().getDisplayMetrics().density);
        cx = ui(() -> view.getWidth() / 2f);
        cy = ui(() -> view.getHeight() / 2f);
        require(cx >= 125 * density && cy >= 145 * density, "Map viewport too small for paired test contacts");
        original = camera();
        if (windPoint) {
            new NativeWindPointChecks(this, (NativeMapActivity) activity, map, view, report).run();
            return;
        }
        if (windOnly) {
            new NativeWindMapChecks(this, map, view, report).run();
            new NativeWindEngineChecks(this, map, report).run();
            return;
        }
        // Ensure earlier app demonstrations do not interfere with clicks on
        // this isolated map location outside of the transport service area.
        float panThreshold = ui(() -> map.getGesturesManager().getMoveGestureDetector().getMoveThreshold());
        close(panThreshold / density, 3, .05, "pan threshold (dp)");
        report.append("Pan threshold ").append(panThreshold / density).append(" dp\n");
        pinchAndRotate();
        pitchAndTransform();
        releasedSurvivorAndCancellation();
        panAndInertia();
        tapAndQuickZoom();
        if(verifyScenes){
            classicSymbols();
            NativeTransportPanelChecks.run();
            report.append("Transport symbol contrast on M3 surfaces and metro badges OK\n");
            sceneInteraction();
            NativeSearchPageChecks.run(this,activity);
            report.append("Native search focus, accessible actions and scroll restoration OK\n");
            NativeLinePanelChecks.run(this,activity);
            report.append("Slint line scrolling, cancellation, direction offsets and selection OK\n");
            nestedEditorSheet();
            NativeWindPanelChecks.check(this,(NativeMapActivity)activity);
            report.append("Wind chip, probe, hourly scroll, cancellation and accessible controls OK\n");
            NativeWatchPickerChecks.run(this,activity);
            report.append("Watch picker direction, filtered platform, compact layout and Back OK\n");
        }
        pointSelection();
        if(verifyScenes){ stopFocusAndRecenter(); guideInteraction(); }
    }

    private void stopFocusAndRecenter() throws Exception {
        LatLng point = pose(0,0).target;
        int cover = Math.round(cy*.78f);
        ui(() -> { NativeMapActivity.focusStop(map,view,point,cover); return null; });
        SystemClock.sleep(750);
        PointF location = ui(() -> map.getProjection().toScreenLocation(point));
        close(location.y,cy-cover/2f,4*density,"Station above sheet");
        CameraPosition focused = camera();
        if (focused.padding != null) for (double edge : focused.padding)
            close(edge, 0, .01, "Station focus left camera padding");
        PointF actualCenter = ui(() -> map.getProjection().toScreenLocation(focused.target));
        close(actualCenter.x,cx,density,"Unpadded horizontal centre");
        close(actualCenter.y,cy,density,"Unpadded vertical centre");
        ui(() -> { map.moveCamera(NativeMapActivity.centerPoint(map,point,16.25)); return null; });
        SystemClock.sleep(150);
        PointF centered = ui(() -> map.getProjection().toScreenLocation(point));
        close(centered.x,cx,3*density,"Recenter horizontal");
        close(centered.y,cy,3*density,"Recenter vertical");
        report.append("Station focus above sheet and recenter after closing OK\n");
    }

    private void nestedEditorSheet() throws Exception {
        SlintAlert page=ui(()->{
            SlintAlert dialog=new SlintAlert.Builder(activity,false).setFullScreen(true)
                .setView(new View(activity)).setScrollContent(false).create();
            dialog.show();
            return dialog;
        });
        AtomicReference<SlintAlert> modal=new AtomicReference<>();
        try{
            waitForIdleSync();
            ViewGroup host=ui(()->(ViewGroup)((ViewGroup)page.findViewById(android.R.id.content)).getChildAt(0));
            int initial=ui(host::getChildCount);
            ui(()->{
                SlintAlert dialog=new SlintAlert.Builder(activity,false).setTitle("Цвет маршрута")
                    .setNegativeButton("Отмена",null).create();
                modal.set(dialog);
                dialog.show();
                return null;
            });
            waitForIdleSync();
            require(ui(host::getChildCount)==initial+1,"Sheet shade was hidden behind the full-screen editor");
            ui(()->{modal.get().dismiss();return null;});
            waitForIdleSync();
            require(ui(host::getChildCount)==initial,"Editor retained a shade after closing its sheet");
            report.append("Modal shade and dismissal above the active full-screen editor OK\n");
        }finally{
            ui(()->{
                if(modal.get()!=null&&modal.get().isShowing())modal.get().dismiss();
                page.dismiss();
                return null;
            });
        }
    }

    private void guideInteraction() throws Exception {
        NativeMapActivity screen=(NativeMapActivity)activity;
        var root=(android.widget.FrameLayout)ui(()->activity.findViewById(android.R.id.content));
        var route=LabRouter.route("15 мин · 3 км","",new org.json.JSONArray("""
            [{"type":"Feature","geometry":{"type":"LineString","coordinates":[[30.34,59.93],[30.35,59.94]]},
            "properties":{"mode":"tram","number":"45","duration":900,"distance":3000,"color":"#eb5a2b",
            "stops":[{"name":"А","latitude":59.93,"longitude":30.34},{"name":"Б","latitude":59.94,"longitude":30.35}]}}]
            """));
        var snapshot=new NativeGuidanceProgress.Snapshot(NativeGuidanceProgress.State.ON_ROUTE,.4,1800,540,"tram","45");
        AtomicInteger command=new AtomicInteger();
        var guide=ui(()->{
            NativeGuidePanel card=new NativeGuidePanel(screen,map,root,command::set,()->command.set(-1));
            require(card.available(),"Guide scene unavailable");
            card.update(route,false,true,"Трамвай 45\nОсталось 1,8 км · ≈ 9 мин",snapshot);
            return card;
        });
        try {
            waitForIdleSync();
            var sheet=ui(()->(ViewGroup)root.getChildAt(root.getChildCount()-1));
            View scene=ui(()->sheet.getChildAt(0));
            require(scene instanceof SlintScene,"Guide switched to fallback");
            sceneTouch(scene,MotionEvent.ACTION_DOWN,115,96);
            sceneTouch(scene,MotionEvent.ACTION_UP,115,96);
            waitForIdleSync();
            require(ui(()->sheet.getChildAt(1).getVisibility())==View.VISIBLE,"Missing journey details");
            require(ui(guide::collapse),"Back could not collapse navigation details");
            require(!ui(guide::collapse),"Collapsed guide consumed a second Back");
            sceneTouch(scene,MotionEvent.ACTION_DOWN,22,22);
            sceneTouch(scene,MotionEvent.ACTION_UP,22,22);
            require(command.get()==1,"Return to route alternatives");
            float close=ui(()->scene.getWidth()/density)-22;
            sceneTouch(scene,MotionEvent.ACTION_DOWN,close,22);
            sceneTouch(scene,MotionEvent.ACTION_UP,close,22);
            require(command.get()==4,"Finish journey");
            report.append("Guide cue, itinerary expansion, Back, variants and finish OK\n");
        } finally {ui(()->{guide.close();return null;});}

        // Use the same accessible panel as a large system font or touch
        // exploration without modifying Android settings in the test.
        AtomicReference<NativeGuidePanel> alternate=new AtomicReference<>();
        try {
            var nativeSheet=ui(()->{
                NativeGuidePanel card=new NativeGuidePanel(screen,map,root,command::set,()->command.set(-1));
                alternate.set(card);
                card.update(route,true,true,"Трамвай 45",snapshot);
                card.useAndroidHeader();
                return (ViewGroup)root.getChildAt(root.getChildCount()-1);
            });
            waitForIdleSync();
            ui(()->{
                View header=nativeSheet.getChildAt(0);
                require(header instanceof android.widget.LinearLayout,"Missing accessible guidance panel");
                java.util.List<View> clickable=new java.util.ArrayList<>();
                collectActions(header,clickable);
                require(clickable.size()>=5,"Guidance fallback lost an action");
                int flags=0;
                for(View control:clickable){
                    CharSequence name=control.getContentDescription();
                    if(name==null || name.length()==0)continue;
                    if(control instanceof android.widget.ImageButton){
                        require(control.getWidth()>=Math.round(48*density)&&control.getHeight()>=Math.round(48*density),
                            "Small guidance action "+name);
                        command.set(0);
                        require(control.performClick(),"Unavailable guidance control");
                        int selected=command.get();
                        require(selected>=1 && selected<=4,"Invalid guidance action");
                        flags|=1<<selected;
                    }else if(name.toString().contains("Развернуть этапы")){
                        require(control.performClick(),"Unable to open accessible steps");
                        flags|=1<<5;
                    }
                }
                require(flags==62,"Accessible cue, back, fit, locate or finish missing "+flags);
                require(nativeSheet.getChildAt(1).getVisibility()==View.VISIBLE,"Accessible steps invisible");
                require(alternate.get().collapse(),"Accessible steps ignored Back");
                return null;
            });
            report.append("Android guidance fallback, touch bounds, labeled actions and steps OK\n");
        } finally {
            ui(()->{
                if(alternate.get()!=null)alternate.get().close();
                return null;
            });
        }
    }

    private static void collectActions(View view,java.util.List<View> actions){
        if(view.getVisibility()!=View.VISIBLE)return;
        if(view.isClickable())actions.add(view);
        if(view instanceof ViewGroup group)for(int i=0;i<group.getChildCount();i++)
            collectActions(group.getChildAt(i),actions);
    }

    private void classicSymbols() throws Exception {
        ui(() -> {
            android.graphics.Bitmap image=android.graphics.Bitmap.createBitmap(96,96,android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas canvas=new android.graphics.Canvas(image);
            int[] pixels=new int[96*96];
            java.util.Set<Integer> shapes=new java.util.HashSet<>();
            for(String symbol : new String[]{"MAP_BUS","MAP_TRAM","MAP_TROLLEY","MAP_BUS_STOP",
                    "MAP_METRO_DAY","MAP_METRO_NIGHT","BUS","TRAM_ROUTE","TROLLEY_ROUTE","SUBWAY",
                    "CITYBUS","TRAM","TROLLEY","METRO","METROTAB","INFO","HOME","WORK","BOOKMARK",
                    "BOOKMARK_ADD","PIN","LIST","WALK","TRANSFER","CLOCK","BIKE","SKATE"}) {
                image.eraseColor(0);
                require(ClassicMapIcons.draw(canvas,symbol,0xff64828c,0,0,96),"Missing "+symbol);
                image.getPixels(pixels,0,96,0,0,96,96);
                int painted=0;
                for(int color:pixels) if((color >>> 24)>100) painted++;
                require(painted>80 && painted<96*96,"Invalid SVG bounds "+symbol);
                require(shapes.add(java.util.Arrays.hashCode(pixels)),"Repeated glyph "+symbol);
            }
            image.recycle();
            return null;
        });
        report.append("Classic map, transport, route and bookmark vectors render distinctly OK\n");
    }

    private void sceneInteraction() throws Exception {
        AtomicInteger chosen=new AtomicInteger();
        String routes="{\"metro\":false,\"live\":false}";
        String metro="{\"metro\":true,\"live\":false,\"loading\":false}";
        ViewGroup host=ui(()->activity.findViewById(android.R.id.content));
        SlintScene scene=ui(()->{
            SlintScene panel=SlintScene.create(activity,SlintScene.TRANSPORT,chosen::set,()->chosen.set(-1));
            require(panel!=null,"Native Slint disabled");
            panel.update(routes,false);
            host.addView(panel,new ViewGroup.LayoutParams(Math.round(density*320),Math.round(density*218)));
            return panel;
        });
        try {
            SystemClock.sleep(350);
            require(ui(scene::generation)!=0,"Missing Slint surface");
            sceneTouch(scene,MotionEvent.ACTION_DOWN,190,42);
            sceneTouch(scene,MotionEvent.ACTION_CANCEL,190,42);
            require(chosen.get()==0,"Cancelled tab press invoked an action");
            sceneTouch(scene,MotionEvent.ACTION_DOWN,190,42);
            sceneTouch(scene,MotionEvent.ACTION_UP,190,42);
            require(chosen.get()==2,"Metro tab event "+chosen.get());
            int start=ui(()->{scene.update(metro,false);return scene.generation();});
            SystemClock.sleep(650);
            int end=ui(scene::generation);
            if(android.animation.ValueAnimator.areAnimatorsEnabled())
                require(start!=end,"The Slint animation did not advance");
            else require(start==end,"Slint animated despite reduced motion");
            SystemClock.sleep(220);
            require(!ui(scene::pendingFrame)&&ui(scene::generation)==end,"Idle panel still rendering");
            ui(()->{scene.update(metro,false);return null;});
            require(ui(scene::generation)==end,"An unchanged model repainted");
            sceneTouch(scene,MotionEvent.ACTION_DOWN,120,90);
            sceneTouch(scene,MotionEvent.ACTION_UP,120,90);
            require(chosen.get()==10,"Metro content hit testing failed");
            require(SlintMotion.dismissDrag(38,520,55) && !SlintMotion.dismissDrag(38,520,200)
                    && SlintMotion.dismissDrag(48,200,300) && !SlintMotion.dismissDrag(47,200,300),
                    "Sheet drag thresholds");
            report.append("Slint tabs, hit tests, cancellation, animation, idle and sheet thresholds OK\n");
        } finally {
            ui(()->{ host.removeView(scene);return null; });
        }
        require(ui(scene::generation)==0&&!ui(scene::pendingFrame),"Detached Slint scene still owns a frame");

        // The bookmark form's parent owns vertical scrolling, while a tap
        // on a role is delivered by the child Slint panel.
        chosen.set(0);
        android.widget.ScrollView form=ui(()->{
            android.widget.ScrollView scroller=new android.widget.ScrollView(activity);
            SlintScene editor=SlintScene.create(activity,SlintScene.BOOKMARK_EDITOR,chosen::set,()->chosen.set(-1));
            require(editor!=null,"Missing bookmark editor");
            editor.update("{\"nameVisible\":true,\"expanded\":true}",false);
            // Mirror BookmarkForm. ScrollView measures its immediate child
            // with an unbounded height, and FrameLayout sizes the scene.
            android.widget.FrameLayout content=new android.widget.FrameLayout(activity);
            content.addView(editor,new android.widget.FrameLayout.LayoutParams(-1,Math.round(800*density)));
            scroller.addView(content,new android.widget.FrameLayout.LayoutParams(-1,-2));
            host.addView(scroller,new ViewGroup.LayoutParams(Math.round(320*density),Math.round(190*density)));
            return scroller;
        });
        try {
            SystemClock.sleep(280);
            require(ui(()->form.getChildAt(0).getHeight())>700*density,"Bookmark form was not measured");
            sceneTouch(form,MotionEvent.ACTION_DOWN,150,22);
            sceneTouch(form,MotionEvent.ACTION_UP,150,22);
            require(chosen.get()==11,"Role tap was lost. Action "+chosen.get());
            chosen.set(0);
            sceneTouch(form,MotionEvent.ACTION_DOWN,110,173);
            for(int i=1;i<9;i++){
                SystemClock.sleep(16);
                sceneTouch(form,MotionEvent.ACTION_MOVE,110,173-18*i);
            }
            sceneTouch(form,MotionEvent.ACTION_UP,110,24);
            require(ui(form::getScrollY)>40*density && chosen.get()==0,"Form failed to scroll or fired a tap");
            report.append("Bookmark editor role tap and parent scroll OK\n");
        } finally {ui(()->{host.removeView(form);return null;});}
    }

    private void sceneTouch(View scene,int type,float x,float y) throws Exception {
        ui(()->{
            long now=SystemClock.uptimeMillis();
            if(type==MotionEvent.ACTION_DOWN)downTime=now;
            MotionEvent event=MotionEvent.obtain(downTime,now,type,x*density,y*density,0);
            try {require(scene.dispatchTouchEvent(event),"Scene rejected motion");}
            finally {event.recycle();}
            return null;
        });
    }

    private static PointF midpoint(Contact[] pair) {
        return new PointF((pair[0].x() + pair[1].x()) / 2, (pair[0].y() + pair[1].y()) / 2);
    }

    private LatLng anchorAt(Contact[] pair) throws Exception {
        return ui(() -> map.getProjection().fromScreenLocation(midpoint(pair)));
    }

    private void checkAnchor(LatLng anchor, Contact[] pair) throws Exception {
        PointF expected = midpoint(pair);
        PointF actual = ui(() -> map.getProjection().toScreenLocation(anchor));
        close(actual.x, expected.x, density, "pinch anchor x");
        close(actual.y, expected.y, density, "pinch anchor y");
    }

    private void pinchAndRotate() throws Exception {
        CameraPosition initial = pose(29, 37);
        CameraPosition before = ui(() -> {
            map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder(initial)
                    .padding(0, 0, Math.round(24 * density), Math.round(96 * density)).build()));
            return map.getCameraPosition();
        });
        Contact[] start = translated(pair(65, 0, 0), -24, 0);
        LatLng anchor = anchorAt(start);
        begin(start);
        Contact[] predicted = translated(pair(105, 40, 20), 5, 0);
        // Force two pending samples behind the first immediate camera update.
        CountDownLatch frame = new CountDownLatch(1);
        ui(() -> {
            long now = SystemClock.uptimeMillis();
            dispatch(MotionEvent.ACTION_MOVE, translated(pair(80, 15, 5), -18, 0), downTime, now);
            dispatch(MotionEvent.ACTION_MOVE, translated(pair(90, 25, 12), -12, 0), downTime, now);
            dispatch(MotionEvent.ACTION_MOVE, predicted, downTime, now);
            view.postOnAnimation(frame::countDown);
            return null;
        });
        require(frame.await(3, TimeUnit.SECONDS), "No frame after pinch");
        checkAnchor(anchor, predicted);
        // Android resampling can leave a stale predicted position as the first
        // finger lifts. Both raw pointer-up samples must correct it.
        Contact[] actual = translated(pair(95, 32, 13), 12, 0);
        Contact[] lifted = {predicted[0], actual[1]};
        send(MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), lifted);
        checkAnchor(anchor, lifted);
        send(MotionEvent.ACTION_UP, new Contact[]{actual[0]});
        CameraPosition after = camera();
        checkAnchor(anchor, actual);
        close(after.zoom, before.zoom + log2(95. / 65), .025, "pinch scale including release correction");
        angle(after.bearing, before.bearing - 32 * .85, .2, "combined rotation");
        close(after.tilt, before.tilt, .1, "combined pinch pitch");
        report.append("Padded pinch, rotation and raw release anchors OK\n");
    }

    private void pitchAndTransform() throws Exception {
        CameraPosition before = pose(0, 13);
        begin(pair(70, 24, 0));
        move(pair(70, 24, -35));
        move(pair(70, 24, -70));
        CameraPosition tilted = camera();
        sameCenter(before, tilted);
        close(tilted.tilt, 31.5, .3, "two-finger pitch");
        close(tilted.zoom, before.zoom, .02, "pitch zoom");
        angle(tilted.bearing, before.bearing, .1, "pitch bearing");
        LatLng anchor = anchorAt(pair(70, 24, -70));
        Contact[] next = pair(95, 54, -70);
        move(next);
        CameraPosition transformed = camera();
        checkAnchor(anchor, next);
        close(transformed.zoom, before.zoom + log2(95. / 70), .025, "pitch to pinch");
        angle(transformed.bearing, before.bearing - 30 * .85, .2, "pitch to rotation");
        close(transformed.tilt, tilted.tilt, .2, "pitch retained after transform");
        Contact[] turn = pair(95, 34, -70);
        move(turn);
        endPair(turn);
        CameraPosition rotated = camera();
        sameCenter(transformed, rotated);
        angle(rotated.bearing, transformed.bearing + 20 * .85, .2, "centered turn after pinch");
        close(rotated.zoom, transformed.zoom, .02, "turn zoom");
        close(rotated.tilt, transformed.tilt, .2, "turn tilt");
        report.append("Two-finger pitch, anchored pinch and centered turn OK\n");
    }

    private void releasedSurvivorAndCancellation() throws Exception {
        CameraPosition before = pose(20, 0);
        Contact[] initial = pair(60, 0, 0);
        begin(initial);
        move(translated(initial, 40, 0));
        endPair(translated(initial, 40, 0));
        samePose(before, camera());

        begin(initial);
        Contact[] transformed = pair(86, 20, 0);
        move(transformed);
        send(MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), transformed);
        CameraPosition released = camera();
        Contact survivor = new Contact(transformed[0].id(), transformed[0].x() + 75 * density,
                transformed[0].y() - 40 * density);
        move(new Contact[]{survivor});
        send(MotionEvent.ACTION_UP, new Contact[]{survivor});
        samePose(released, camera());

        // The final single-contact UP can arrive late without an intervening MOVE.
        begin(initial);
        move(transformed);
        send(MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), transformed);
        CameraPosition held = camera();
        SystemClock.sleep(160);
        send(MotionEvent.ACTION_UP, new Contact[]{survivor});
        samePose(held, camera());

        begin(initial);
        move(transformed);
        CameraPosition captured = camera();
        Contact third = new Contact(19, cx, cy + 85 * density);
        send(MotionEvent.ACTION_POINTER_DOWN | (2 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                new Contact[]{transformed[0], transformed[1], third});
        send(MotionEvent.ACTION_POINTER_UP | (2 << MotionEvent.ACTION_POINTER_INDEX_SHIFT),
                new Contact[]{transformed[0], transformed[1], third});
        move(initial);
        endPair(initial);
        samePose(captured, camera());

        begin(initial);
        move(transformed);
        send(MotionEvent.ACTION_CANCEL, transformed);
        CameraPosition cancelled = camera();
        singlePan(false);
        require(centerDistance(cancelled, camera()) > 1e-6, "pan did not resume after pair cancellation");
        report.append("Translation, blocked survivor, third contact, cancel and subsequent pan OK\n");
    }

    private void panAndInertia() throws Exception {
        pose(0, 0);
        CameraPosition before = camera();
        singlePan(false);
        CameraPosition dragged = camera();
        require(centerDistance(before, dragged) > 1e-6, "single-finger pan did not move camera");
        close(before.zoom, dragged.zoom, .01, "pan zoom");
        close(before.tilt, dragged.tilt, .01, "pan pitch");
        angle(before.bearing, dragged.bearing, .01, "pan bearing");
        SystemClock.sleep(280);
        samePose(dragged, camera());

        pose(0, 0);
        long base = SystemClock.uptimeMillis() - 140;
        Contact start = contact(-60, 0);
        // Deliver a predetermined fast motion trace in one UI task. Event
        // timestamps reproduce a rapid swipe independently of host CPU load.
        LatLng releaseCenter = ui(() -> {
            dispatch(MotionEvent.ACTION_DOWN, new Contact[]{start}, base, base);
            for (int i = 1; i <= 5; i++) {
                dispatch(MotionEvent.ACTION_MOVE, new Contact[]{contact(-60 + i * 22, 0)},
                        base, base + i * 20);
            }
            LatLng center = map.getProjection().fromScreenLocation(new PointF(cx, cy));
            dispatch(MotionEvent.ACTION_UP, new Contact[]{contact(50, 0)}, base, base + 112);
            return center;
        });
        SystemClock.sleep(1400);
        LatLng finalCenter = ui(() -> map.getProjection().fromScreenLocation(new PointF(cx, cy)));
        require(Math.abs(finalCenter.getLongitude() - releaseCenter.getLongitude()) > 1e-6,
                "classic kinetic continuation did not move map after release");
        report.append("Slow pan settles and fast pan continues after release OK\n");
    }

    private void tapAndQuickZoom() throws Exception {
        pose(0, 0);
        double zoomBefore = camera().zoom;
        doubleTap(false);
        SystemClock.sleep(650);
        close(camera().zoom, zoomBefore + 1, .12, "double-tap zoom");
        pose(0, 0);
        doubleTap(true);
        SystemClock.sleep(650);
        require(Math.abs(camera().zoom - zoomBefore) > .1, "quick zoom did not move scale");
        report.append("Double tap and quick zoom OK\n");
    }

    private void pointSelection() throws Exception {
        pose(0, 0);
        AtomicInteger clicks = new AtomicInteger();
        MapLibreMap.OnMapClickListener listener = point -> {
            clicks.incrementAndGet();
            return true;
        };
        ui(() -> {
            map.addOnMapClickListener(listener);
            return null;
        });
        try {
            tap(contact(0, 0));
            SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 150);
            require(clicks.get() == 1, "confirmed short tap not received exactly once: " + clicks.get());
        } finally {
            ui(() -> {
                map.removeOnMapClickListener(listener);
                return null;
            });
        }
        Contact hold = contact(0, 0);
        begin(new Contact[]{hold});
        SystemClock.sleep(ViewConfiguration.getLongPressTimeout() + 300);
        boolean overlay = ui(() -> SlintPointCard.isShowing(activity));
        require(overlay || !ui(view::hasWindowFocus), "long press did not open the place selection");
        send(overlay ? MotionEvent.ACTION_UP : MotionEvent.ACTION_CANCEL, new Contact[]{hold});
        sendKeyDownUpSync(KeyEvent.KEYCODE_BACK);
        waitForIdleSync();
        require(!ui(() -> SlintPointCard.isShowing(activity)), "Back left the place card open");
        report.append("Confirmed short tap, long-press place and Back OK\n");
    }

    private void singlePan(boolean fast) throws Exception {
        begin(new Contact[]{contact(-50, 0)});
        for (int i = 1; i <= 5; i++) {
            SystemClock.sleep(fast ? 20 : 55);
            move(new Contact[]{contact(-50 + i * 20, 0)});
        }
        if (!fast) SystemClock.sleep(220);
        send(MotionEvent.ACTION_UP, new Contact[]{contact(50, 0)});
    }

    private void doubleTap(boolean quick) throws Exception {
        Contact center = contact(0, 0);
        tap(center);
        SystemClock.sleep(70);
        begin(new Contact[]{center});
        if (quick) {
            for (int i = 1; i <= 6; i++) {
                SystemClock.sleep(22);
                move(new Contact[]{contact(0, 16 * i)});
            }
        } else {
            SystemClock.sleep(30);
        }
        send(MotionEvent.ACTION_UP, new Contact[]{quick ? contact(0, 96) : center});
    }

    private void tap(Contact one) throws Exception {
        begin(new Contact[]{one});
        SystemClock.sleep(25);
        send(MotionEvent.ACTION_UP, new Contact[]{one});
    }

    private CameraPosition pose(double tilt, double bearing) throws Exception {
        ui(() -> {
            map.cancelAllVelocityAnimations();
            map.cancelTransitions();
            map.setPadding(0, 0, 0, 0);
            map.moveCamera(CameraUpdateFactory.newCameraPosition(new CameraPosition.Builder()
                    .target(new LatLng(57, 25)).zoom(15).tilt(tilt).bearing(bearing).build()));
            return null;
        });
        // Separate single-contact tests from the previous recognizer's tap
        // window, and allow pending frames to publish the initial camera.
        SystemClock.sleep(ViewConfiguration.getDoubleTapTimeout() + 80);
        return camera();
    }

    private Contact[] pair(double radius, double degrees, double y) {
        double radians = Math.toRadians(degrees);
        float dx = (float) (radius * Math.cos(radians) * density);
        float dy = (float) (radius * Math.sin(radians) * density);
        float midY = cy + (float) y * density;
        return new Contact[]{new Contact(2, cx - dx, midY - dy), new Contact(7, cx + dx, midY + dy)};
    }

    private Contact[] translated(Contact[] points, float x, float y) {
        return new Contact[]{new Contact(points[0].id(), points[0].x() + x * density, points[0].y() + y * density),
                new Contact(points[1].id(), points[1].x() + x * density, points[1].y() + y * density)};
    }

    private Contact contact(float x, float y) {
        return new Contact(2, cx + x * density, cy + y * density);
    }

    private void begin(Contact[] points) throws Exception {
        downTime = SystemClock.uptimeMillis();
        send(MotionEvent.ACTION_DOWN, new Contact[]{points[0]});
        if (points.length == 2) {
            SystemClock.sleep(12);
            send(MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), points);
        }
    }

    private void move(Contact[] points) throws Exception {
        send(MotionEvent.ACTION_MOVE, points);
        SystemClock.sleep(45);
    }

    private void endPair(Contact[] points) throws Exception {
        send(MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), points);
        send(MotionEvent.ACTION_UP, new Contact[]{points[0]});
    }

    private void send(int action, Contact[] points) throws Exception {
        ui(() -> {
            dispatch(action, points, downTime, SystemClock.uptimeMillis());
            return null;
        });
    }

    private void dispatch(int action, Contact[] points, long down, long event) {
        MotionEvent.PointerProperties[] properties = new MotionEvent.PointerProperties[points.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[points.length];
        for (int i = 0; i < points.length; i++) {
            properties[i] = new MotionEvent.PointerProperties();
            properties[i].id = points[i].id();
            properties[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = points[i].x();
            coords[i].y = points[i].y();
            coords[i].pressure = 1;
            coords[i].size = .1f;
        }
        MotionEvent motion = MotionEvent.obtain(down, event, action, points.length,
                properties, coords, 0, 0, 1, 1, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0);
        try {
            boolean consumed = view.dispatchTouchEvent(motion);
            // A native detector can legitimately discard an inactive motion
            // sample or a cancellation after a popup has taken focus. Pose and
            // click assertions verify the actual effects of those sequences.
            if ((action & MotionEvent.ACTION_MASK) == MotionEvent.ACTION_DOWN)
                require(consumed, "MapView did not accept touch DOWN");
        } finally {
            motion.recycle();
        }
    }

    private CameraPosition camera() throws Exception { return ui(map::getCameraPosition); }

    private <T> T ui(Callable<T> callable) throws Exception {
        AtomicReference<T> value = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        runOnMainSync(() -> {
            try {
                value.set(callable.call());
            } catch (Throwable problem) {
                failure.set(problem);
            }
        });
        if (failure.get() != null) throw new AssertionError("UI operation failed", failure.get());
        return value.get();
    }

    private static MapView findMap(View root) {
        if (root instanceof MapView map) return map;
        if (root instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                MapView map = findMap(group.getChildAt(i));
                if (map != null) return map;
            }
        }
        return null;
    }

    private static double log2(double value) { return Math.log(value) / Math.log(2); }

    private static double centerDistance(CameraPosition a, CameraPosition b) {
        return Math.hypot(a.target.getLatitude() - b.target.getLatitude(),
                a.target.getLongitude() - b.target.getLongitude());
    }

    private static void sameCenter(CameraPosition expected, CameraPosition actual) {
        require(centerDistance(expected, actual) < 1e-6, "Map center changed: " + expected + " -> " + actual);
    }

    private static void samePose(CameraPosition expected, CameraPosition actual) {
        sameCenter(expected, actual);
        close(actual.zoom, expected.zoom, .02, "zoom preserved");
        close(actual.tilt, expected.tilt, .1, "pitch preserved");
        angle(actual.bearing, expected.bearing, .15, "bearing preserved");
    }

    private static void angle(double actual, double expected, double tolerance, String message) {
        close(((actual - expected + 180) % 360 + 360) % 360 - 180, 0, tolerance, message);
    }

    private static void close(double actual, double expected, double tolerance, String message) {
        require(Double.isFinite(actual) && Math.abs(actual - expected) <= tolerance,
                message + ": expected " + expected + ", got " + actual);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
