package app.sloi.map;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Selects an actual continuous transportation line, including its clipped tile copies. */
final class NativeOutdoorRoads {
    private static final double METRES = 111195, LIMIT = 10_000, SNAP = 14;
    private static final double PREVIEW = 140, JOINT = .4, JUNCTION = .55;
    private static final int MAX_JOINS = 512, MAX_CHAIN_POINTS = 100_000;
    static final Set<String> ROADS = new HashSet<>(Arrays.asList("road", "motorway", "trunk", "primary", "secondary",
        "tertiary", "unclassified", "residential", "living_street", "minor", "service", "track", "busway", "bus_guideway", "raceway"));
    static final Set<String> WALKS = new HashSet<>(Arrays.asList("path", "footway", "pedestrian", "steps", "sidewalk",
        "cycleway", "bridleway", "corridor", "crossing"));

    record Point(double lon, double lat) {}
    record Tags(String kind, String type, String subtype, String grade, String name) {
        boolean compatible(Tags other) {
            if (!kind.equals(other.kind) || !grade.equals(other.grade)) return false;
            if (!subtype.isEmpty() && !other.subtype.isEmpty() && !subtype.equals(other.subtype)) return false;
            if (!name.isEmpty() && !other.name.isEmpty()) return name.equals(other.name);
            return type.equals(other.type);
        }

        boolean sameLevel(Tags other) {
            return kind.equals(other.kind) && grade.equals(other.grade);
        }

        Tags withName(String next) { return new Tags(kind, type, subtype, grade, next); }
    }
    record Part(Tags tags, List<Point> points) {}
    record Hit(Part part, int index, double fraction, Point point, double gap) {}
    /** The first hit is kept on the extended line, so a tile can leave the
     * viewport without losing the anchor. A first tap exactly at a junction
     * keeps the branch tags until the next tap resolves the direction. */
    record Selection(Hit first, List<Point> points, Point firstTouch, Set<Tags> branches) {
        Selection(Hit first, List<Point> points) { this(first, points, null, Set.of()); }

        boolean accepts(Tags tags) {
            if (first.part.tags.compatible(tags)) return true;
            for (Tags branch : branches) if (branch.compatible(tags)) return true;
            return false;
        }

        boolean accepts(Part part) { return accepts(part.tags); }
    }
    private record Chain(Part part, Set<Part> used) {}
    private record Join(Part part, double score, int index, int step) {}
    private record Crossing(Point point, double t) {}
    private record Range(double low, double high) {}
    private record Box(double left, double right, double bottom, double top) {
        boolean contains(double x, double y, double margin) {
            return x >= left-margin && x <= right+margin && y >= bottom-margin && y <= top+margin;
        }
        Box union(Box other) {
            return new Box(Math.min(left,other.left), Math.max(right,other.right),
                Math.min(bottom,other.bottom), Math.max(top,other.top));
        }
    }
    private record Entry(Part part, Box box, int order) {}

    // Index each polyline envelope once. The chain normally needs only
    // those fragments which contain its current endpoint, even in dense tiles.
    private static final class Index {
        private record Leaf(Box box, List<Entry> entries, Leaf left, Leaf right) {
            void query(double x, double y, double margin, List<Entry> found) {
                if (!box.contains(x,y,margin)) return;
                if (entries != null) {
                    for (Entry e : entries) if (e.box.contains(x,y,margin)) found.add(e);
                } else {
                    left.query(x,y,margin,found);
                    right.query(x,y,margin,found);
                }
            }
        }
        private final Point origin;
        private final double scale;
        private final Leaf root;
        Index(Point origin, List<Part> parts) {
            this.origin = origin;
            scale = METRES * Math.cos(Math.toRadians(origin.lat));
            List<Entry> entries = new ArrayList<>();
            int order = 0;
            for (Part part : new LinkedHashSet<>(parts)) {
                if (Thread.currentThread().isInterrupted()) break;
                if (part.points.size() < 2) continue;
                double left = Double.POSITIVE_INFINITY, right = -left, bottom = left, top = right;
                for (Point p : part.points) {
                    double x = x(p), y = y(p);
                    left = Math.min(left, x); right = Math.max(right, x);
                    bottom = Math.min(bottom, y); top = Math.max(top, y);
                }
                if (!Double.isFinite(left+right+bottom+top)) continue;
                if (left > LIMIT+300 || right < -LIMIT-300 || bottom > LIMIT+300 || top < -LIMIT-300)
                    continue;
                entries.add(new Entry(part, new Box(left,right,bottom,top), order++));
            }
            root = entries.isEmpty() ? null : build(entries);
        }

        double x(Point p) { return wrapped(p.lon-origin.lon)*scale; }
        double y(Point p) { return (p.lat-origin.lat)*METRES; }

        private static Leaf build(List<Entry> entries) {
            Box box = entries.get(0).box;
            for (int i = 1; i < entries.size(); i++) box = box.union(entries.get(i).box);
            if (entries.size() <= 12) return new Leaf(box, List.copyOf(entries), null,null);
            boolean horizontal = box.right-box.left >= box.top-box.bottom;
            entries.sort(Comparator.comparingDouble(e -> horizontal
                ? (e.box.right+e.box.left) : (e.box.top+e.box.bottom)));
            int mid = entries.size()/2;
            return new Leaf(box,null,build(entries.subList(0,mid)),build(entries.subList(mid,entries.size())));
        }

        List<Part> near(Point p, double margin) {
            List<Entry> candidates = new ArrayList<>();
            if (root != null) root.query(x(p), y(p),margin,candidates);
            candidates.sort(Comparator.comparingInt(Entry::order));
            List<Part> result = new ArrayList<>(candidates.size());
            for (Entry candidate : candidates) result.add(candidate.part);
            return result;
        }
    }

    static Tags describe(String type, String subtype, String grade, String name) {
        String base = type.endsWith("_link") ? type.substring(0, type.length()-5) : type;
        String kind = WALKS.contains(type) || (ROADS.contains(base) && WALKS.contains(subtype))
            ? "sidewalk" : ROADS.contains(base) ? "road" : null;
        return kind == null ? null : new Tags(kind,type,subtype,grade,name);
    }

    static double distance(Point a, Point b) {
        double dx = wrapped(b.lon-a.lon)*METRES*Math.cos(Math.toRadians((a.lat+b.lat)/2));
        return Math.hypot(dx,(b.lat-a.lat)*METRES);
    }

    static double length(List<Point> points) {
        double length = 0;
        for (int i = 1; i < points.size(); i++) length += distance(points.get(i-1),points.get(i));
        return length;
    }

    private static double wrapped(double d) { return d-360*Math.floor((d+180)/360); }
    private static Point mix(Point a, Point b, double t) {
        if (t <= 0) return a;
        if (t >= 1) return b;
        return new Point(wrapped(a.lon+wrapped(b.lon-a.lon)*t),a.lat+(b.lat-a.lat)*t);
    }

    private static double fraction(Point p, Point a, Point b) {
        double scale = Math.cos(Math.toRadians(p.lat));
        double dx = wrapped(b.lon-a.lon)*scale, dy = b.lat-a.lat;
        double n = dx*dx+dy*dy;
        return n == 0 ? 0 : Math.max(0,Math.min(1,
            (wrapped(p.lon-a.lon)*scale*dx+(p.lat-a.lat)*dy)/n));
    }

    static Hit nearest(Point touch, List<Part> parts, Tags tags) {
        Hit best = null;
        for (Part part : parts) {
            if (Thread.currentThread().isInterrupted()) return null;
            if (tags != null && !tags.compatible(part.tags)) continue;
            Hit hit = locate(touch, part);
            if (hit != null && hit.gap <= SNAP && (best == null || hit.gap < best.gap)) best = hit;
        }
        return best;
    }

    private static Hit locate(Point touch, Part part) {
        Hit best = null;
        List<Point> points = part.points;
        for (int i = 0; i+1 < points.size(); i++) {
            Point a = points.get(i), b = points.get(i+1);
            if (distance(a,b) < .005) continue;
            double t = fraction(touch,a,b);
            Point snapped = mix(a,b,t);
            double gap = distance(touch,snapped);
            if (best == null || gap < best.gap) best = new Hit(part,i,t,snapped,gap);
        }
        return best;
    }

    static Selection preview(Point touch, List<Part> parts) {
        Index index = new Index(touch,parts);
        Hit seed = nearest(touch,index.near(touch,SNAP),null);
        if (seed == null) return null;
        Chain chain = extend(seed.part,index);
        if (chain == null) return null;
        Hit hit = locate(touch,chain.part);
        if (hit == null || hit.gap > SNAP) return null;
        double[] metres = lengths(chain.part.points);
        double at = arc(hit,metres);
        Range range = intersections(chain,index,metres,at);
        if (range == null) return null;
        List<Point> points = section(chain.part.points,metres,range.low,range.high,false);
        if (points == null) return null;
        Set<Tags> branches = new LinkedHashSet<>();
        for (Part candidate : index.near(touch,JUNCTION)) {
            if (!chain.used.contains(candidate) && chain.part.tags.sameLevel(candidate.tags)
                && sharedJunction(chain.part,candidate,touch,hit.point) != null) branches.add(candidate.tags);
        }
        return new Selection(hit,points,touch,Set.copyOf(branches));
    }

    static Selection refine(Selection current, Point touch, List<Part> parts) {
        Point anchor = current.first.point;
        if (distance(anchor,touch) > LIMIT+SNAP) return null;
        Index index = new Index(anchor,parts);
        Hit actual = nearest(touch,index.near(touch,SNAP),null);
        Chain chain = extend(current.first.part,index);
        if (chain == null) return null;
        Hit selected = locate(touch,chain.part);
        if (current.firstTouch != null && actual != null && current.first.part.tags.sameLevel(actual.part.tags)
            && (selected == null || selected.gap > actual.gap+.5)) {
            // The fragment under the second tap may not reach the junction itself.
            Chain alternative = extend(actual.part,index);
            if (alternative == null) return null;
            Point junction = sharedJunction(current.first.part,alternative.part,current.firstTouch,anchor);
            if (junction == null) return null;
            chain = alternative;
            selected = locate(touch,chain.part);
            anchor = junction;
        }
        if (selected == null || selected.gap > SNAP
            || actual != null && selected.gap > actual.gap+.5) return null;
        Hit start = locate(anchor,chain.part);
        if (start == null || start.gap > JOINT) return null;
        List<Point> line = chain.part.points;
        double[] metres = lengths(line);
        double from = arc(start,metres), to = arc(selected,metres);
        boolean wrap = closed(line) && Math.abs(from-to) > metres[metres.length-1]/2;
        List<Point> points = section(line,metres,from,to,wrap);
        return points == null ? null : new Selection(start,points);
    }

    private static boolean closed(List<Point> line) {
        return line.size() > 2 && distance(line.get(0),line.get(line.size()-1)) <= .005;
    }

    private static Chain extend(Part seed, Index index) {
        List<Point> nodes = new ArrayList<>(seed.points);
        if (nodes.size() < 2 || nodes.size() > MAX_CHAIN_POINTS) return null;
        Set<Part> used = new HashSet<>();
        used.add(seed);
        Tags tags = seed.tags;
        for (int side = 0; side < 2; side++) {
            for (int count = 0; count < MAX_JOINS; count++) {
                if (Thread.currentThread().isInterrupted()) return null;
                if (closed(nodes)) break;
                Point tail = nodes.get(nodes.size()-1);
                if (Math.abs(index.x(tail)) > LIMIT+300 || Math.abs(index.y(tail)) > LIMIT+300) break;
                Join join = joinAt(nodes,index,used,tags);
                if (join == null) break;
                List<Point> next = join.part.points;
                if (nodes.size()+next.size() > MAX_CHAIN_POINTS) break;
                for (int i = join.index; i >= 0 && i < next.size(); i += join.step) {
                    Point p = next.get(i);
                    if (distance(nodes.get(nodes.size()-1),p) > .005) nodes.add(p);
                }
                used.add(join.part);
                if (tags.name.isEmpty() && !join.part.tags.name.isEmpty()) tags = tags.withName(join.part.tags.name);
            }
            Collections.reverse(nodes);
        }
        return new Chain(new Part(tags,List.copyOf(nodes)),used);
    }

    private static double directionCosine(Point a,Point b,Point c,Point d) {
        double scale = Math.cos(Math.toRadians(b.lat));
        double x = wrapped(b.lon-a.lon)*scale, y = b.lat-a.lat;
        double u = wrapped(d.lon-c.lon)*scale, v = d.lat-c.lat;
        double norm = Math.hypot(x,y)*Math.hypot(u,v);
        return norm > 0 ? (x*u+y*v)/norm : 0;
    }

    private static Join joinAt(List<Point> nodes, Index index, Set<Part> used, Tags tags) {
        Point tail = nodes.get(nodes.size()-1);
        Point prior = nodes.get(nodes.size()-2);
        double incomingLength = distance(prior,tail);
        if (incomingLength < .005) return null;
        Join best = null, competing = null;
        for (Part p : index.near(tail,JOINT)) {
            if (used.contains(p) || !tags.compatible(p.tags)) continue;
            Join candidate = null;
            for (int i = 1; i < p.points.size(); i++) {
                Point a = p.points.get(i-1), b = p.points.get(i);
                double span = distance(a,b);
                if (span < .005) continue;
                double t = fraction(tail,a,b);
                Point hit = mix(a,b,t);
                double gap = distance(tail,hit);
                if (gap > JOINT) continue;
                double cosine = directionCosine(prior,tail,a,b), angle = Math.abs(cosine);
                boolean forward = cosine > 0;
                if ((forward ? 1-t : t)*span < .05) continue;
                double behind = (forward ? t : 1-t)*span;
                int backIndex = forward ? i-2 : i+1;
                Point back = behind > .05 ? (forward ? a : b)
                    : backIndex >= 0 && backIndex < p.points.size() ? p.points.get(backIndex) : null;
                if (back != null) {
                    double behindLength = distance(hit,back), probe = Math.min(3,Math.min(incomingLength,behindLength));
                    if (behindLength < .005 || angle < .35 && probe < 1
                        || distance(mix(prior,tail,1-probe/incomingLength),
                            mix(hit,back,probe/behindLength)) > JOINT) continue;
                } else if (angle < .82) continue;
                double identity = !tags.name.isEmpty() && tags.name.equals(p.tags.name) ? .5 : 0;
                double score = gap+2*(1-angle)-identity;
                if (candidate == null || score < candidate.score)
                    candidate = new Join(p,score,forward ? i : i-1,forward ? 1 : -1);
            }
            if (candidate == null) continue;
            if (best == null || candidate.score < best.score) {
                competing = best;
                best = candidate;
            } else if (competing == null || candidate.score < competing.score) competing = candidate;
        }
        if (best != null && competing != null && competing.score-best.score < .2
            && directionCosine(tail,best.part.points.get(best.index),
                tail,competing.part.points.get(competing.index)) < .97) return null;
        return best;
    }

    private static Crossing crossing(Point a,Point b,Point c,Point d) {
        double scale = METRES*Math.cos(Math.toRadians(a.lat));
        double x = wrapped(b.lon-a.lon)*scale, y = (b.lat-a.lat)*METRES;
        double u = wrapped(d.lon-c.lon)*scale, v = (d.lat-c.lat)*METRES;
        double span = Math.hypot(x,y), other = Math.hypot(u,v);
        double det = x*v-y*u;
        if (span < .005 || other < .005 || Math.abs(det) < span*other*.42) return null;
        double rx = wrapped(c.lon-a.lon)*scale, ry = (c.lat-a.lat)*METRES;
        double t = (rx*v-ry*u)/det, s = (rx*y-ry*x)/det;
        if (t < -JOINT/span || t > 1+JOINT/span || s < -JOINT/other || s > 1+JOINT/other) return null;
        Point onA = mix(a,b,t), onB = mix(c,d,s);
        return distance(onA,onB) <= JOINT ? new Crossing(onA,Math.max(0,Math.min(1,t))) : null;
    }

    private static Point sharedJunction(Part original,Part alternative,Point touch,Point anchor) {
        if (!original.tags.sameLevel(alternative.tags)) return null;
        Point best = null;
        double gap = JUNCTION;
        for (int i = 1; i < original.points.size(); i++) {
            Point a = original.points.get(i-1), b = original.points.get(i);
            if (distance(anchor,mix(a,b,fraction(anchor,a,b))) > JUNCTION) continue;
            for (int j = 1; j < alternative.points.size(); j++) {
                Point c = alternative.points.get(j-1), d = alternative.points.get(j);
                if (distance(touch,mix(c,d,fraction(touch,c,d))) > JUNCTION) continue;
                Crossing cross = crossing(a,b,c,d);
                if (cross == null) continue;
                Point p = cross.point;
                // A crossing without a shared vertex may depict independent geometry.
                if (Math.min(Math.min(distance(p,a),distance(p,b)),Math.min(distance(p,c),distance(p,d))) > JOINT
                    || distance(p,anchor) > JUNCTION) continue;
                Point onAlternative = mix(c,d,fraction(p,c,d));
                double delta = distance(touch,onAlternative);
                if (delta <= gap) { best = onAlternative; gap = delta; }
            }
        }
        return best;
    }

    private static Range intersections(Chain chain,Index index,double[] metres,double anchor) {
        double low = Math.max(0,anchor-PREVIEW), high = Math.min(metres[metres.length-1],anchor+PREVIEW);
        boolean onJunction = false;
        List<Point> line = chain.part.points;
        Point center = pointAt(line,metres,anchor);
        List<Part> candidates = index.near(center,PREVIEW+JOINT);
        for (Part part : candidates) {
            if (Thread.currentThread().isInterrupted()) return null;
            if (chain.used.contains(part) || !chain.part.tags.sameLevel(part.tags)) continue;
            for (int i = 1; i < line.size(); i++) {
                if (metres[i] < low || metres[i-1] > high) continue;
                Point a = line.get(i-1), b = line.get(i);
                double span = metres[i]-metres[i-1];
                for (int j = 1; j < part.points.size(); j++) {
                    Point c = part.points.get(j-1), d = part.points.get(j);
                    Crossing cross = crossing(a,b,c,d);
                    if (cross == null) continue;
                    // Buffered copies of a bend may cross at the same vertex.
                    // If the other edge follows the next chain segment, ignore it.
                    int adjacent = cross.t*span <= JOINT ? i-2 : (1-cross.t)*span <= JOINT ? i+1 : -1;
                    if (adjacent >= 0 && adjacent < line.size()
                        && (follows(c,cross.point,line.get(adjacent)) || follows(d,cross.point,line.get(adjacent)))) continue;
                    double cut = metres[i-1]+cross.t*span;
                    if (cut < anchor-JOINT) low = Math.max(low,cut);
                    else if (cut > anchor+JOINT) high = Math.min(high,cut);
                    else onJunction = true;
                }
            }
        }
        if (onJunction) {
            if (anchor-low > high-anchor) high = anchor;
            else low = anchor;
        }
        return new Range(low,high);
    }

    private static boolean follows(Point end,Point hit,Point adjacent) {
        double a = distance(hit,end), b = distance(hit,adjacent), probe = Math.min(2,Math.min(a,b));
        return probe >= .5 && distance(mix(hit,end,probe/a),mix(hit,adjacent,probe/b)) <= JOINT;
    }

    private static double[] lengths(List<Point> line) {
        double[] metres = new double[line.size()];
        for (int i = 1; i < metres.length; i++) metres[i] = metres[i-1]+distance(line.get(i-1),line.get(i));
        return metres;
    }

    private static double arc(Hit hit,double[] metres) {
        return metres[hit.index]+hit.fraction*(metres[hit.index+1]-metres[hit.index]);
    }

    private static Point pointAt(List<Point> line,double[] metres,double at) {
        for (int i = 1; i < line.size(); i++) {
            double span = metres[i]-metres[i-1];
            if (at <= metres[i] && span > 0) return mix(line.get(i-1),line.get(i),(at-metres[i-1])/span);
        }
        return line.get(line.size()-1);
    }

    private static void appendSection(List<Point> clipped,List<Point> line,double[] metres,double low,double high) {
        if (clipped.isEmpty()) clipped.add(pointAt(line,metres,low));
        for (int i = 1; i < line.size() && metres[i] < high; i++) {
            if (metres[i] > low && distance(clipped.get(clipped.size()-1),line.get(i)) > .005)
                clipped.add(line.get(i));
        }
        Point last = pointAt(line,metres,high);
        if (distance(clipped.get(clipped.size()-1),last) > .005) clipped.add(last);
    }

    private static List<Point> section(List<Point> line,double[] metres,double start,double end,boolean wrap) {
        double low = Math.min(start,end), high = Math.max(start,end);
        double total = metres[metres.length-1];
        double span = wrap ? total-high+low : high-low;
        if (span < .75 || span > LIMIT) return null;
        List<Point> clipped = new ArrayList<>();
        if (wrap) {
            // Clip across the closing vertex, then simplify the whole arc once.
            appendSection(clipped,line,metres,high,total);
            appendSection(clipped,line,metres,0,low);
        } else appendSection(clipped,line,metres,low,high);
        if (clipped.size() > 128) {
            List<Point> original = clipped;
            for (double tolerance : new double[]{.12,.25,.5}) {
                clipped = simplify(original,tolerance);
                if (clipped.size() <= 128) break;
            }
        }
        if (clipped.size() < 2 || clipped.size() > 128) return null;
        if (wrap ? start < end : start > end) Collections.reverse(clipped);
        return List.copyOf(clipped);
    }

    private static List<Point> simplify(List<Point> input,double tolerance) {
        boolean[] keep = new boolean[input.size()];
        keep[0] = keep[input.size()-1] = true;
        List<int[]> ranges = new ArrayList<>();
        ranges.add(new int[]{0,input.size()-1});
        while (!ranges.isEmpty()) {
            int[] range = ranges.remove(ranges.size()-1);
            Point a = input.get(range[0]), b = input.get(range[1]);
            int worst = -1;
            double largest = tolerance;
            for (int i = range[0]+1; i < range[1]; i++) {
                Point p = input.get(i);
                double gap = distance(p,mix(a,b,fraction(p,a,b)));
                if (gap > largest) { worst = i; largest = gap; }
            }
            if (worst >= 0) {
                keep[worst] = true;
                ranges.add(new int[]{range[0],worst});
                ranges.add(new int[]{worst,range[1]});
            }
        }
        List<Point> result = new ArrayList<>();
        for (int i = 0; i < keep.length; i++) if (keep[i]) result.add(input.get(i));
        return result;
    }
}
