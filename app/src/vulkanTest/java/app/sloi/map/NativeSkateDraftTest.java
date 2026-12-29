package app.sloi.map;

import org.junit.Test;

import java.util.List;

import static app.sloi.map.NativeOutdoorRoads.*;
import static org.junit.Assert.*;

public class NativeSkateDraftTest {
    private final Part street = new Part(describe("footway", "", ":0", ""),
        List.of(new Point(30,60), new Point(30.032,60)));
    private final List<Part> roads = List.of(street);
    private final Selection initial = preview(new Point(30.003,60),roads);
    private final NativeSkateDraft draft = new NativeSkateDraft();

    @Test public void clearAndUndoRecoverBothAnchorAndRefinedEnd() {
        assertTrue(draft.complete(draft.begin(),initial));
        assertFalse(draft.refined());
        var longSection = refine(initial,new Point(30.029,60),roads);
        assertTrue(draft.complete(draft.begin(),longSection));
        assertTrue(draft.refined());
        assertTrue(length(draft.selection().points()) > 1400);
        draft.clear();
        assertNull(draft.selection());
        assertTrue(draft.hasUndo());
        draft.undo();
        assertSame(longSection,draft.selection());
        assertTrue(draft.refined());
        draft.undo();
        assertSame(initial,draft.selection());
        assertFalse(draft.refined());
        draft.undo();
        assertNull(draft.selection());
        assertFalse(draft.hasUndo());
    }

    @Test public void failedAndSupersededSnapsDoNotReplaceSelectionOrPolluteHistory() {
        var first = draft.begin();
        assertTrue(draft.busy());
        assertTrue(draft.complete(first,initial));
        assertFalse(draft.complete(first,initial));
        assertFalse(draft.complete(draft.begin(),null));
        assertSame(initial,draft.selection());
        var cancelled = draft.begin();
        draft.undo();
        assertFalse(draft.complete(cancelled,initial));
        assertFalse(draft.hasUndo());
        var beforeClose = draft.begin();
        draft.reset();
        var active = draft.begin();
        assertFalse(draft.complete(beforeClose,initial));
        assertTrue(draft.busy());
        assertTrue(draft.complete(active,initial));
    }

    @Test public void gradeMatchesAcrossTileMetadataFormatsAndSeparatesOverpasses() {
        assertEquals(":0",NativeSkateDraft.grade("","","","",""));
        assertEquals("bridge:1",NativeSkateDraft.grade("","yes","","","1.0"));
        assertEquals("bridge:1",NativeSkateDraft.grade("bridge","","","1","0"));
        assertEquals("tunnel:-1",NativeSkateDraft.grade("","","true","-1",""));
        assertNotEquals(NativeSkateDraft.grade("","","","","0"),NativeSkateDraft.grade("","","","1","0"));
    }

    @Test public void lengthsHaveTwoFractionDigitsAtMostWithoutDroppingKilometres() {
        assertEquals("278 м",NativeSkateDraft.distance(277.74));
        assertEquals("1 км",NativeSkateDraft.distance(999.9));
        assertEquals("2,45 км",NativeSkateDraft.distance(2452));
        assertEquals("10 км",NativeSkateDraft.distance(10000));
    }
}
