package app.sloi.map;

import static org.junit.Assert.*;
import org.junit.Test;

public final class NativePopupPositionTest {
    @Test public void tipTracksTheVehicleAlongTheEdgeOfTheCard() {
        NativePopupPosition start=place(64,360);
        assertEquals(8,start.x());
        assertEquals(1,start.side());
        assertEquals(64,start.x()+start.pointerX());
        NativePopupPosition end=place(336,72);
        assertEquals(132,end.x());
        assertEquals(-1,end.side());
        assertEquals(336,end.x()+end.pointerX());
        assertEquals(0,place(394,360).side());
    }

    @Test public void tightWindowChoosesTheRoomierSideWithoutPointingAtTheWrongCar() {
        NativePopupPosition top=place(200,202);
        assertEquals(0,top.side());
        assertEquals(210,top.y());
        NativePopupPosition bottom=place(200,235);
        assertEquals(0,bottom.side());
        assertEquals(32,bottom.y());
    }

    private static NativePopupPosition place(int x,int y) {
        return NativePopupPosition.place(8,32,392,410,260,200,x,y,1f);
    }
}
