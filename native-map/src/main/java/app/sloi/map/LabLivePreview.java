package app.sloi.map;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** A temporary line or journey selection, independent of persistent vehicle filters. */
final class LabLivePreview {
    private LabLivePreview() {}

    record Selection(boolean live, boolean bus, boolean tram, boolean trolley,
                     Set<String> numbers, LabTransit.Vehicle selected, String lineId,
                     Set<String> services) {
        Selection {
            Set<String> typed = new HashSet<>();
            for(String service:services) {
                int separator=service.indexOf(':');
                if(separator<1)continue;
                String type=service.substring(0,separator);
                String number=number(service.substring(separator+1));
                if(supported(type)&&!number.isEmpty())typed.add(key(type,number));
            }
            services=Collections.unmodifiableSet(typed);
        }
        boolean preview() {
            return selected!=null || lineId!=null || !services.isEmpty();
        }
        boolean enabled() {
            return preview() || (live&&(bus||tram||trolley));
        }
        boolean matches(LabTransit.Vehicle candidate) {
            if(selected!=null) {
                return sameVehicle(selected,candidate)
                    || !selected.routeId().isEmpty()&&selected.routeId().equals(candidate.routeId())
                        &&selected.type().equals(candidate.type());
            }
            if(lineId!=null)return lineId.equals(candidate.routeId());
            if(!services.isEmpty())return services.contains(key(candidate.type(),candidate.number()));
            if(!live)return false;
            boolean type=switch(candidate.type()) {
                case "bus" -> bus;
                case "tram" -> tram;
                case "trolley" -> trolley;
                default -> false;
            };
            return type&&(numbers.isEmpty()||numbers.contains(number(candidate.number()))
                ||numbers.contains(key(candidate.type(),candidate.number())));
        }
    }

    private static boolean supported(String type) {
        return "bus".equals(type)||"tram".equals(type)||"trolley".equals(type)||"trolleybus".equals(type);
    }

    private static String number(String number) {
        return number.trim().toUpperCase(Locale.ROOT);
    }

    private static String key(String type,String number) {
        return ("trolleybus".equals(type)?"trolley":type)+":"+number(number);
    }

    static boolean sameVehicle(LabTransit.Vehicle old,LabTransit.Vehicle next) {
        if(old==null || next==null || !old.id().equals(next.id()) || !old.type().equals(next.type()))return false;
        if(!old.routeId().isEmpty()&&!next.routeId().isEmpty())
            return old.routeId().equals(next.routeId());
        return number(old.number()).equals(number(next.number()));
    }

    static LabTransit.Vehicle mergeSelected(LabTransit.Vehicle old,LabTransit.Vehicle next) {
        if(!sameVehicle(old,next)||next.observedAt()<old.observedAt())return old;
        return new LabTransit.Vehicle(old.id(),prefer(next.routeId(),old.routeId()),old.type(),
            prefer(next.number(),old.number()),prefer(next.fleet(),old.fleet()),prefer(next.plate(),old.plate()),
            next.lon(),next.lat(),next.bearing(),next.observedAt(),
            next.observedAt()==old.observedAt()?old.receivedAt():next.receivedAt(),
            next.confirmed(),next.direction());
    }

    private static String prefer(String received,String saved) {
        return received.isEmpty()?saved:received;
    }

    static boolean containsSelected(List<LabTransit.Vehicle> rows,LabTransit.Vehicle vehicle) {
        for(LabTransit.Vehicle row:rows) {
            if(sameVehicle(vehicle,row)&&row.observedAt()>=vehicle.observedAt())return true;
        }
        return false;
    }

    /** At overview zooms, query one small box near the selected route. */
    static LabTransit.Bounds requestArea(LabTransit.Bounds visible,double zoom,Selection selection,
                                        LabRouter.Bounds routeBounds) {
        if(visible==null||!selection.enabled()||zoom<(selection.preview()?8:12))return null;
        if(zoom>=12)return visible;
        LabTransit.Vehicle selected=selection.selected();
        if(selected!=null) {
            return LabTransit.Bounds.coverage(selected.lon()-.018,selected.lat()-.009,
                selected.lon()+.018,selected.lat()+.009);
        }
        if(routeBounds!=null) {
            double x=(routeBounds.west()+routeBounds.east())*.5;
            double y=(routeBounds.south()+routeBounds.north())*.5;
            return LabTransit.Bounds.coverage(Math.max(x-.08,routeBounds.west()-.015),
                Math.max(y-.04,routeBounds.south()-.008),Math.min(x+.08,routeBounds.east()+.015),
                Math.min(y+.04,routeBounds.north()+.008));
        }
        double x=(visible.west()+visible.east())*.5,y=(visible.south()+visible.north())*.5;
        return LabTransit.Bounds.coverage(Math.max(visible.west(),x-.08),Math.max(visible.south(),y-.04),
            Math.min(visible.east(),x+.08),Math.min(visible.north(),y+.04));
    }

    static LabRouter.Bounds stopBounds(List<LabTransit.Stop> stops) {
        if(stops.isEmpty())return null;
        double west=180,east=-180,south=90,north=-90;
        for(LabTransit.Stop stop:stops) {
            west=Math.min(west,stop.lon());east=Math.max(east,stop.lon());
            south=Math.min(south,stop.lat());north=Math.max(north,stop.lat());
        }
        return new LabRouter.Bounds(west,south,east,north);
    }
}
