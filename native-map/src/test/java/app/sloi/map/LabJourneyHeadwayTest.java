package app.sloi.map;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.List;

import static org.junit.Assert.*;

public class LabJourneyHeadwayTest {
    private static LabJourneyDetails.Leg leg(){
        return new LabJourneyDetails.Leg("tram","45","8","#eb5a2b","Трамвай 45",1000,4000,120,1L,-1,
            Double.NaN,List.of(new LabJourneyDetails.Stop("25","Остановка",30,59)),0,0,false);
    }

    private static JSONObject departure(String time,String service,boolean direction) throws Exception{
        return new JSONObject().put("RouteId","8").put("RouteNumber","45").put("TransportType","tram")
            .put("ServiceId",service).put("ServiceName","будние дни").put("Direction",direction).put("Departure",time);
    }

    private static JSONObject interval(double seconds,String service,boolean direction) throws Exception{
        return departure("11:19:00",service,direction).put("StopId","25").put("StartTime","11:00:00")
            .put("EndTime","12:00:00").put("HeadwaySecs",seconds);
    }

    @Test public void exactDepartureAndFrequencyUseSameServiceAndDirection() throws Exception {
        JSONArray rows=new JSONArray().put(departure("11:19:00","12",true)).put(departure("11:36:00","12",true))
            .put(departure("11:20:00","13",true)).put(departure("11:22:00","12",false));
        LabJourneyDetails.Leg leg=leg();
        List<LabJourneyHeadway.Plan> plans=LabJourneyHeadway.plans(rows,leg,LabJourneyHeadway.clock("11:19:00"));
        assertEquals(1,plans.size());
        assertEquals(0,LabJourneyHeadway.plans(rows,leg,LabJourneyHeadway.clock("11:18:30")).size());
        assertEquals(1020,LabJourneyHeadway.intervalFromPlan(plans.get(0),leg,null),0);
        JSONArray frequency=new JSONArray().put(interval(900,"12",true)).put(interval(200,"13",true))
            .put(interval(400,"12",false));
        assertEquals(900,LabJourneyHeadway.intervalFromPlan(plans.get(0),leg,frequency),0);
        frequency.put(interval(600,"12",true));
        assertTrue(Double.isNaN(LabJourneyHeadway.intervalFromPlan(plans.get(0),leg,frequency)));
        rows.put(departure("11:19:00","13",true));
        assertEquals(2,LabJourneyHeadway.plans(rows,leg,LabJourneyHeadway.clock("11:19:00")).size());
        assertEquals(86400,LabJourneyHeadway.clock("24:00:00"));
        assertEquals(-1,LabJourneyHeadway.clock("24:01:00"));
    }
}
