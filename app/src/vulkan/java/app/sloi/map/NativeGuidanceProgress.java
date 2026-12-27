package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Projects GPS fixes onto the route in ordered blocks. Coordinates are local metres. */
final class NativeGuidanceProgress {
    private static final double LAT = 111195;
    private static final int BLOCK = 32;
    private static final int MAX_POINTS = 80_000;
    enum State { ON_ROUTE, OFF_ROUTE, UNCERTAIN, ARRIVED }
    record Snapshot(State state, double progress, double remaining, double seconds,
                    String mode, String number, int legIndex, double legRemaining, boolean atStart,
                    int nextStopIndex, double nextStopRemaining) {
        Snapshot(State state, double progress, double remaining, double seconds, String mode, String number) {
            this(state,progress,remaining,seconds,mode,number,-1,Double.NaN,false,-1,Double.NaN);
        }
    }

    private record Block(int first, int end, double west, double south, double east, double north) {
        double gapSquared(double x, double y) {
            double dx = Math.max(0, Math.max(west - x, x - east));
            double dy = Math.max(0, Math.max(south - y, y - north));
            return dx * dx + dy * dy;
        }
    }
    private record Leg(double[] x, double[] y, double[] along, List<Block> blocks, double start,
                       double duration, double waitBefore, String mode, String number, int featureIndex,
                       double[] stopOffsets) {
        double length() { return along[along.length - 1]; }
    }
    private final List<Leg> legs = new ArrayList<>();
    private final double lonOrigin, latOrigin, lonScale;
    private final double length;
    private Projection current;
    private static final class Projection {
        Leg leg;
        double at, offset, score = Double.POSITIVE_INFINITY;
    }

    NativeGuidanceProgress(String json) throws JSONException {
        this(json,List.of());
    }

    NativeGuidanceProgress(String json,List<LabJourneyDetails.Leg> itinerary) throws JSONException {
        JSONArray features = new JSONObject(json).getJSONArray("features");
        if (features.length() == 0) throw new JSONException("Маршрут пуст");
        JSONArray first = features.getJSONObject(0).getJSONObject("geometry")
            .getJSONArray("coordinates").getJSONArray(0);
        lonOrigin = first.getDouble(0);
        latOrigin = first.getDouble(1);
        if (!valid(lonOrigin, latOrigin)) throw new JSONException("Неверный маршрут");
        lonScale = LAT * Math.max(.0001, Math.cos(Math.toRadians(latOrigin)));
        int count = 0;
        double total = 0;
        for (int f = 0; f < features.length(); f++) {
            JSONObject feature = features.getJSONObject(f);
            JSONArray points = feature.getJSONObject("geometry").getJSONArray("coordinates");
            count += points.length();
            if (count > MAX_POINTS || points.length() < 2) throw new JSONException("Неверный маршрут");
            double[] x = new double[points.length()], y = new double[points.length()], along = new double[points.length()];
            for (int i = 0; i < points.length(); i++) {
                JSONArray pair = points.getJSONArray(i);
                double lon = pair.getDouble(0), lat = pair.getDouble(1);
                if (!valid(lon, lat)) throw new JSONException("Неверные координаты");
                x[i] = wrap(lon - lonOrigin) * lonScale;
                y[i] = (lat - latOrigin) * LAT;
                if (i > 0) along[i] = along[i - 1] + Math.hypot(x[i] - x[i - 1], y[i] - y[i - 1]);
            }
            if (along[along.length - 1] <= 0) continue;
            List<Block> blocks = new ArrayList<>();
            for (int start = 0; start < x.length - 1; start += BLOCK) {
                int end = Math.min(start + BLOCK, x.length - 1);
                double west = x[start], east = west, south = y[start], north = south;
                for (int j = start + 1; j <= end; j++) {
                    west = Math.min(west, x[j]); east = Math.max(east, x[j]);
                    south = Math.min(south, y[j]); north = Math.max(north, y[j]);
                }
                blocks.add(new Block(start, end, west, south, east, north));
            }
            JSONObject p = feature.getJSONObject("properties");
            double[] stopOffsets=f<itinerary.size()?stopOffsets(x,y,along,blocks,itinerary.get(f).stops()):new double[0];
            Leg leg = new Leg(x, y, along, blocks, total, seconds(p.optDouble("duration")),
                seconds(p.optDouble("waitBefore")), p.optString("mode"), p.optString("number"), f,stopOffsets);
            legs.add(leg);
            total += leg.length();
        }
        if (legs.isEmpty()) throw new JSONException("Нет линии для навигации");
        length = total;
    }

    private static double wrap(double delta) { return delta - 360 * Math.floor((delta + 180) / 360); }
    private static boolean valid(double lon, double lat) {
        return Double.isFinite(lon) && Double.isFinite(lat) && Math.abs(lon) <= 180 && Math.abs(lat) <= 90;
    }
    private static double seconds(double value) { return Double.isFinite(value) && value > 0 ? value : 0; }

    /**
     * Precompute the position of every stop on its own ordered line. On a
     * looping line the closest geometric point alone is ambiguous. The
     * monotonic constraint uses the already visited stops, and a failed match
     * disables intermediate cues for this leg instead of guessing their order.
     */
    private double[] stopOffsets(double[] x,double[] y,double[] along,List<Block> blocks,
                                 List<LabJourneyDetails.Stop> stops) {
        if(stops.size()<2)return new double[0];
        double[] offsets=new double[stops.size()];
        for(int n=0;n<offsets.length;n++){
            LabJourneyDetails.Stop stop=stops.get(n);
            if(!valid(stop.lon(),stop.lat()))return new double[0];
            double px=wrap(stop.lon()-lonOrigin)*lonScale, py=(stop.lat()-latOrigin)*LAT;
            // Boarding and alighting refer to the two endpoints of this leg.
            // If the provider path does not reach them there is no reliable
            // correspondence with the interior stops.
            if(n==0 || n==offsets.length-1){
                int end=n==0?0:x.length-1;
                if(Math.hypot(px-x[end],py-y[end])>50)return new double[0];
                offsets[n]=along[end];
            }else{
                offsets[n]=orderedOffset(x,y,along,blocks,px,py,offsets[n-1]);
                if(!Double.isFinite(offsets[n]))return new double[0];
            }
            // Two platforms at essentially the same point offer no stable
            // distinction from the available position data.
            if(n>0 && offsets[n]-offsets[n-1]<3)return new double[0];
        }
        return offsets;
    }

    private static double orderedOffset(double[] x,double[] y,double[] along,List<Block> blocks,
                                        double px,double py,double minimum) {
        double best=Double.NaN,score=50;
        // First determine the closest valid projection after the last stop;
        // then reject another comparably close projection far along the route.
        // A repeated crossing or loop cannot identify the intermediate stop
        // from GPS geometry alone.
        for(int pass=0;pass<2;pass++){
            double radius=pass==0?50:Math.min(50,score+8);
            for(Block block:blocks){
                if(along[block.end]<minimum || block.gapSquared(px,py)>radius*radius)continue;
                for(int i=block.first+1;i<=block.end;i++){
                    double span=along[i]-along[i-1];
                    if(span<=0 || along[i]<minimum)continue;
                    double dx=x[i]-x[i-1],dy=y[i]-y[i-1];
                    double fraction=((px-x[i-1])*dx+(py-y[i-1])*dy)/(span*span);
                    double t=Math.max(Math.max(0,(minimum-along[i-1])/span),Math.min(1,fraction));
                    double gap=Math.hypot(px-(x[i-1]+dx*t),py-(y[i-1]+dy*t));
                    if(gap>radius)continue;
                    double at=along[i-1]+t*span;
                    if(pass==0 && gap<score){
                        best=at;
                        score=gap;
                    }else if(pass==1 && Math.abs(at-best)>80)return Double.NaN;
                }
            }
            if(!Double.isFinite(best))return Double.NaN;
        }
        return best;
    }

    Snapshot update(double lon, double lat, double accuracy) {
        if (!valid(lon, lat) || !Double.isFinite(accuracy) || accuracy < 0 || accuracy > 50)
            return snapshot(State.UNCERTAIN);
        double px = wrap(lon - lonOrigin) * lonScale, py = (lat - latOrigin) * LAT;
        double radius = Math.max(30, accuracy * 1.5);
        Projection best = new Projection();
        double previous = current != null ? current.at : Math.hypot(px, py) < 20 ? 0 : Double.NaN;
        for (Leg leg : legs) {
            for (Block block : leg.blocks) {
                double limit = Math.min(radius, best.score);
                if (block.gapSquared(px, py) > limit * limit) continue;
                for (int i = block.first + 1; i <= block.end; i++) {
                    double span = leg.along[i] - leg.along[i - 1];
                    if (span <= 0) continue;
                    double dx = leg.x[i] - leg.x[i - 1], dy = leg.y[i] - leg.y[i - 1];
                    double x = px - leg.x[i - 1], y = py - leg.y[i - 1];
                    double t = Math.max(0, Math.min(1, (x * dx + y * dy) / (span * span)));
                    double gap = Math.hypot(x - dx * t, y - dy * t);
                    if (gap > radius) continue;
                    double offset = leg.along[i - 1] + span * t, at = leg.start + offset;
                    double jump = Double.isNaN(previous) ? 0 : Math.abs(previous - at);
                    double score = gap + (jump <= 100 ? jump * .12 : 16 - 400 / jump);
                    if (score > best.score || (score == best.score && at != best.at)) continue;
                    best.leg = leg; best.at = at; best.offset = offset; best.score = score;
                }
            }
        }
        if (best.leg == null) return snapshot(State.OFF_ROUTE);
        Leg last = legs.get(legs.size() - 1);
        int end = last.x.length - 1;
        double endGap = Math.hypot(px - last.x[end], py - last.y[end]);
        double finishRadius = Math.min(15, length / 3);
        if (best.at >= length && endGap > finishRadius)
            return snapshot(endGap > finishRadius + accuracy ? State.OFF_ROUTE : State.UNCERTAIN);
        if (length - best.at <= finishRadius && endGap <= finishRadius) {
            if (accuracy > 20) return snapshot(State.UNCERTAIN);
            current = best;
            current.leg = last; current.at = length; current.offset = last.length();
            return snapshot(State.ARRIVED);
        }
        double change = best.at - (current == null ? 0 : current.at);
        if (current == null || change >= Math.min(4, accuracy * .25) || change < -Math.max(10, accuracy)) current = best;
        return snapshot(State.ON_ROUTE);
    }

    private Snapshot snapshot(State state) {
        Leg leg = current == null ? legs.get(0) : current.leg;
        double offset = current == null ? 0 : current.offset;
        double fraction = offset / leg.length();
        double at = current == null ? 0 : current.at;
        double remainingSeconds = leg.duration * (1 - fraction);
        // Schedule data supplies estimated waits. Already boarded legs no longer include their wait.
        if (offset < 10) remainingSeconds += leg.waitBefore;
        for (int i = legs.indexOf(leg) + 1; i < legs.size(); i++) {
            Leg next = legs.get(i);
            remainingSeconds += next.waitBefore + next.duration;
        }
        int next=-1;
        double toStop=Double.NaN;
        for(int i=1;i<leg.stopOffsets.length;i++){
            double gap=leg.stopOffsets[i]-offset;
            if(gap>4){
                next=i;
                toStop=gap;
                break;
            }
        }
        return new Snapshot(state, at / length, length - at,
            state == State.ARRIVED ? 0 : remainingSeconds, leg.mode, leg.number,
            leg.featureIndex, Math.max(0,leg.length() - offset), offset < 10,next,toStop);
    }
}
