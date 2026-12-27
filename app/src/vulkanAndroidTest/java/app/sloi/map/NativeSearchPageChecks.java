package app.sloi.map;

import android.app.Activity;
import android.app.Dialog;
import android.app.Instrumentation;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.EditText;
import android.widget.ListView;

import org.json.JSONArray;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static app.sloi.map.NativePlacesStore.object;

/** Exercises native search controls with a temporary model, without touching
 * the user's places, history, routes, camera or accessibility preferences. */
final class NativeSearchPageChecks {
    private NativeSearchPageChecks(){}

    static void run(Instrumentation instrumentation,Activity activity) throws Exception {
        AtomicReference<Dialog> window=new AtomicReference<>();
        AtomicReference<NativeSearchPage> page=new AtomicReference<>();
        AtomicReference<EditText> field=new AtomicReference<>();
        AtomicInteger action=new AtomicInteger();
        AtomicInteger scrollEvents=new AtomicInteger();
        float density=activity.getResources().getDisplayMetrics().density;
        JSONArray rows=new JSONArray()
            .put(object("kind",2,"title","Транспорт"))
            .put(object("kind",8,"title","45","subtitle","Трамвай","icon","TRAM","action",100))
            .put(object("kind",0,"title","Девяткино","subtitle","Метро · Кировско-Выборгская",
                "icon","METRO","color",0xffd9534f,"action",101,
                "secondary",102,"secondaryIcon","DIRECTIONS","tertiary",103,"tertiaryIcon","CLOSE"));
        for(int i=0;i<36;i++)rows.put(object("kind",0,"title","Остановка "+i,"subtitle","Санкт-Петербург",
            "icon","CITYBUS","action",200+i));
        JSONArray bookmarks=new JSONArray()
            .put(object("kind",4,"title","Все категории","action",301,"tertiary",302,"tertiaryIcon","PLUS"))
            .put(object("kind",0,"title","Дом","subtitle","Невский проспект","badge","👨‍👩‍👧‍👦","badgeCount",1,
                "color",0xff3272dc,"action",303,"secondary",304,"secondaryIcon","DIRECTIONS","tertiary",305,"tertiaryIcon","EDIT"));
        try{
            ui(instrumentation,()->{
                EditText input=new EditText(activity);
                input.setHint("Поиск");
                input.setText("45");
                field.set(input);
                NativeSearchPage view=new NativeSearchPage(activity,false,input,new NativeSearchPage.Listener(){
                    @Override public void action(int id){action.set(id);}
                    @Override public void scroll(int revision,NativeSearchPage.Anchor anchor,int offset){scrollEvents.incrementAndGet();}
                    @Override public void touch(int value){}
                });
                page.set(view);
                Dialog dialog=new Dialog(activity);
                window.set(dialog);
                dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
                dialog.setContentView(view);
                dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    |WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
                dialog.show();
                dialog.getWindow().setLayout(Math.round(340*density),Math.round(440*density));
                view.update(0,true,false,rows,1,0,NativeSearchPage.Anchor.TOP);
            });
            instrumentation.waitForIdleSync();
            ui(instrumentation,()->{
                NativeSearchPage view=page.get();
                EditText input=field.get();
                require(input.requestFocus()&&input.hasFocus(),"Search EditText did not receive focus");
                require("45".contentEquals(input.getText()),"Query text was lost");
                view.update(0,true,true,rows,1,0,null);
                require(view.findViewWithTag("search-tab-0").isSelected(),"Search tab should announce selected");
                click(view,"search-action-3",action,3);
                click(view,"search-action-100",action,100);
                View station=view.findViewWithTag("search-action-101");
                AccessibilityNodeInfo info=station.createAccessibilityNodeInfo();
                require("android.widget.Button".contentEquals(info.getClassName()),"Result must announce a button role");
                require(info.getContentDescription().toString().contains("Девяткино"),"Station title missing for TalkBack");
                info.recycle();
                click(view,"search-action-102",action,102);
                click(view,"search-action-103",action,103);
                ListView list=view.findViewWithTag("search-results");
                list.setSelectionFromTop(18,-Math.round(10*density));
            });
            instrumentation.waitForIdleSync();
            AtomicReference<NativeSearchPage.Anchor> saved=new AtomicReference<>();
            ui(instrumentation,()->{
                NativeSearchPage view=page.get();
                saved.set(view.currentAnchor());
                require(saved.get().row()>=17,"Native list failed to scroll");
                click(view,"search-tab-1",action,11);
                view.update(1,true,false,bookmarks,2,0,NativeSearchPage.Anchor.TOP);
            });
            instrumentation.waitForIdleSync();
            ui(instrumentation,()->{
                NativeSearchPage view=page.get();
                require(view.findViewWithTag("search-tab-1").isSelected(),"Bookmark tab should announce selected");
                click(view,"search-action-302",action,302);
                click(view,"search-action-303",action,303);
                click(view,"search-action-304",action,304);
                click(view,"search-action-305",action,305);
                view.update(0,true,false,rows,3,1000,saved.get());
            });
            instrumentation.waitForIdleSync();
            ui(instrumentation,()->{
                NativeSearchPage view=page.get();
                require(Math.abs(view.currentAnchor().row()-saved.get().row())<=1,"Native search scroll was not restored");
                require(scrollEvents.get()>0,"Native list did not publish scroll state");
                click(view,"search-action-1",action,1);
            });
        }finally{
            ui(instrumentation,()->{
                Dialog dialog=window.get();
                if(dialog!=null)dialog.dismiss();
            });
            instrumentation.waitForIdleSync();
        }
    }

    private static void click(NativeSearchPage page,String tag,AtomicInteger action,int expected){
        View view=page.findViewWithTag(tag);
        require(view!=null&&view.isShown(),"Missing native search control "+tag);
        action.set(0);
        require(view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,null),"Control not accessibility-clickable: "+tag);
        require(action.get()==expected,"Incorrect native search action "+tag);
    }

    private static void require(boolean passed,String message){
        if(!passed)throw new AssertionError(message);
    }

    private static void ui(Instrumentation instrumentation,Runnable command) throws Exception {
        AtomicReference<Throwable> failure=new AtomicReference<>();
        instrumentation.runOnMainSync(()->{
            try{command.run();}
            catch(Throwable problem){failure.set(problem);}
        });
        if(failure.get()!=null)throw new AssertionError("Native search UI check failed",failure.get());
    }
}
