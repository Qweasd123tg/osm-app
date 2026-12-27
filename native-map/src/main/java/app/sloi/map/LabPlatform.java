package app.sloi.map;

import android.content.Intent;
import android.widget.FrameLayout;

import org.maplibre.android.geometry.LatLng;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.Style;

import java.io.IOException;
import java.util.List;
import java.util.function.Consumer;
import okhttp3.Interceptor;
import okhttp3.Response;

/** Features supplied by the full app. The standalone renderer tests have no app stores. */
interface LabPlatform {
    interface Dock {
        android.view.View view();
        void update(boolean dark,boolean watching,String place,boolean enabled);
    }
    Dock dock(java.util.function.IntConsumer action,Runnable fallback);
    interface Provider {
        default void opening(NativeMapActivity activity) {}
        LabPlatform create(NativeMapActivity activity, FrameLayout root, MapLibreMap map, LabMobility mobility);
    }

    void attach(Style style, boolean dark);
    void detach();
    void resume();
    void pause();
    void idle();
    void stateChanged();
    default void topToolReserved(boolean reserved) {}
    void overview(boolean show);
    void close();
    void result(int request, int result, Intent data);
    void permissions(int request, String[] names, int[] results);
    void open(Intent intent);
    boolean back();
    boolean tap(LatLng point);
    default boolean inspectVehicle(LabTransit.Vehicle vehicle,LabTransit.Line line,boolean navigating) { return false; }
    default void vehicles(List<LabTransit.Vehicle> rows) {}
    default boolean dismissPopup() { return false; }
    boolean pick(LatLng point);
    void place(LatLng point);
    default void stop(LatLng point,String name,String type) { place(point); }
    default void stop(LabTransit.Stop stop,String type){
        stop(new LatLng(stop.lat(),stop.lon()),stop.name(),type);
    }
    void search();
    boolean transport();
    interface PointResult {
        void accept(LatLng point,String name,boolean currentLocation);
        default void accept(LatLng point,String name) { accept(point,name,false); }
    }
    void pickPoint(boolean origin,PointResult selected);
    void searchPoint(boolean origin,PointResult selected);
    void locate();
    default void cancelMapLocate() {}
    default void beforeTrip() { cancelMapLocate(); }
    default void addSkateMark() {}
    void origin(Consumer<LatLng> action);
    void bookmarks();
    void layers();
    List<LabControls.QuickChoice> quick();
    void fallback();
    int buildingLimit();
    void saveJourney(LatLng a,String fromLabel,LatLng b,String toLabel,String mode);
    default boolean journeySaved(LatLng a, LatLng b, String mode) { return false; }
    void navigate(LabRouter.Route route, LatLng destination);
    void stopNavigation();
    void watch(LabTransit.Vehicle vehicle, LabTransit.Line line, int direction);
    void watches();
    void stops(LabTransit.Line line);
    LabTransit.Line line(LabTransit lines, String id) throws IOException;
    void options();
    void sortOptions();
    float buildingOpacity();
    void alternatives(long plan,List<LabRouter.Route> routes,int selected,java.util.function.IntConsumer select,
                      Runnable reopen);
    void presets();
    String sourceUrl();
    Response intercept(Interceptor.Chain chain) throws IOException;
    List<LabRouter.Route> plan(LabRouter router, String mode, LatLng a, LatLng b) throws IOException;
    default List<LabRouter.Route> orderRoutes(List<LabRouter.Route> original){return original;}
    void benchmark(boolean running);
}
