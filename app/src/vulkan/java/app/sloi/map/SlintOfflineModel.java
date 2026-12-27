package app.sloi.map;

import android.view.View;
import android.widget.Button;
import android.widget.ProgressBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.Map;

/** A snapshot of the existing offline controller. Slint owns how the groups
 * are laid out and tapped; the original callbacks retain ownership of jobs. */
final class SlintOfflineModel {
    enum Kind { TEXT, TITLE, INPUT, BUTTONS, PROGRESS, AREA }
    private final JSONArray groups=new JSONArray();
    private final Map<Integer,Runnable> actions=new LinkedHashMap<>();
    private JSONArray rows;

    void group(String title,boolean card){
        rows=new JSONArray();
        groups.put(object("title",title,"card",card,"rows",rows));
    }
    void label(TextView view,boolean title){
        if(view.getVisibility()==View.VISIBLE && view.length()!=0)
            rows.put(object("kind",title?Kind.TITLE.ordinal():Kind.TEXT.ordinal(),"title",view.getText().toString()));
    }
    void input(TextView view,int id,Runnable callback){
        if(view.getVisibility()!=View.VISIBLE)return;
        if(view.isEnabled())actions.put(id,()->{ if(view.isEnabled() && view.getVisibility()==View.VISIBLE)callback.run(); });
        rows.put(object("kind",Kind.INPUT.ordinal(),"title",view.getText().toString(),"action",view.isEnabled()?id:0));
    }
    JSONObject button(Button view,int id,int tone){
        if(view.getVisibility()!=View.VISIBLE)return null;
        int action=view.isEnabled()?id:0;
        if(action!=0)actions.put(action,()->{ if(view.isEnabled() && view.getVisibility()==View.VISIBLE)view.performClick(); });
        return object("title",view.getText().toString(),"action",action,"tone",tone);
    }
    void buttons(JSONObject... buttons){
        JSONArray data=new JSONArray();
        for(JSONObject button:buttons)if(button!=null)data.put(button);
        if(data.length()>0)rows.put(object("kind",Kind.BUTTONS.ordinal(),"buttons",data));
    }
    void progress(ProgressBar view){
        if(view.getVisibility()!=View.VISIBLE)return;
        rows.put(object("kind",Kind.PROGRESS.ordinal(),"progress",view.isIndeterminate()?-1:
            view.getProgress()/(double)Math.max(1,view.getMax())));
    }
    void area(String title,String detail,int open,Runnable callback,JSONObject refresh,JSONObject remove){
        actions.put(open,callback);
        JSONArray buttons=new JSONArray();
        if(refresh!=null)buttons.put(refresh);
        if(remove!=null)buttons.put(remove);
        rows.put(object("kind",Kind.AREA.ordinal(),"title",title,"detail",detail,"action",open,"buttons",buttons));
    }
    void on(int id,Runnable callback){actions.put(id,callback);}
    void dispatch(int id){
        Runnable callback=actions.get(id);
        if(callback!=null)callback.run();
    }
    String json(){return object("groups",groups).toString();}

    private static JSONObject object(Object... values){
        JSONObject result=new JSONObject();
        try {
            for(int i=0;i<values.length;i+=2)result.put((String)values[i],values[i+1]);
        }catch(JSONException invalid){throw new IllegalArgumentException(invalid);}
        return result;
    }
}
