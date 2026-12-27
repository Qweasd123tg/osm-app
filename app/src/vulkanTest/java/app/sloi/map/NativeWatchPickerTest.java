package app.sloi.map;

import org.junit.Test;

import static org.junit.Assert.*;

public class NativeWatchPickerTest {
    @Test public void keyboardReflowKeepsACompleteStopTarget(){
        int header=100, search=280;
        var portrait=SlintWatchPicker.Geometry.fit(680,header,search,true);
        assertFalse(portrait.compact());
        assertEquals(search,portrait.searchY());
        var keyboard=SlintWatchPicker.Geometry.fit(330,header,search,true);
        assertTrue(keyboard.compact());
        assertTrue(keyboard.searchY()<search);
        assertTrue(330-keyboard.searchY()-keyboard.searchHeight()-6-keyboard.footer()-8>=56);
        var shortWindow=SlintWatchPicker.Geometry.fit(248,header,search,true);
        assertTrue(shortWindow.tiny());
        assertEquals(0,shortWindow.footer());
        assertTrue(248-shortWindow.searchY()-shortWindow.searchHeight()-6-8>=56);
    }

    @Test public void russianQueryNormalizesYoAndPunctuation(){
        assertEquals("черная речка",SlintWatchPicker.searchKey("Чёрная — Речка"));
        assertEquals("29 в",SlintWatchPicker.searchKey("29-В"));
    }

    @Test public void popupClockUsesTheDateForOlderPositions(){
        long oneDay=86_400_000;
        var vehicle=new LabTransit.Vehicle("bus:47","10","bus","26","224","А222АА",
            30.31,59.96,126,1_000,30_000,false,2);
        String status=NativeVehicleCard.status(vehicle,true,oneDay+1_000);
        assertTrue(status.contains("Последняя известная позиция"));
        assertTrue(status.contains("Время позиции не подтверждено"));
        assertTrue(status.contains("Получено 01.01 03:00:30 МСК"));
        assertFalse(status.contains("Позиция от"));
    }
}
