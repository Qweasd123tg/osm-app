package app.sloi.map;

import static org.junit.Assert.assertTrue;
import org.junit.Test;

/** A pressed control adds a 10% state layer in its own foreground color.
 * Keep the text readable on both the original and the pressed fill. */
public final class MaterialPaletteTest {
    private static double luminance(int color) {
        return .2126*linear((color>>16)&255)+.7152*linear((color>>8)&255)+.0722*linear(color&255);
    }

    private static double linear(int channel) {
        double value=channel/255.;
        return value<=.04045 ? value/12.92 : Math.pow((value+.055)/1.055,2.4);
    }

    private static void readable(int ink,int fill) {
        int state=0xff000000;
        for(int shift=0;shift<=16;shift+=8)
            state|=Math.round(((ink>>shift)&255)*.1f+((fill>>shift)&255)*.9f)<<shift;
        double a=luminance(ink);
        for(int surface:new int[]{fill,state}){
            double b=luminance(surface);
            double ratio=(Math.max(a,b)+.05)/(Math.min(a,b)+.05);
            assertTrue(String.format("#%08x on #%08x, contrast %.2f",ink,surface,ratio),ratio>=4.5);
        }
    }

    @Test public void labelsAndButtonsKeepContrastAcrossThemesAndPresses() {
        for(boolean dark:new boolean[]{false,true}){
            MaterialPalette c=MaterialPalette.of(dark);
            for(int fill:new int[]{c.surface,c.low,c.container,c.high}){
                readable(c.ink,fill);
                readable(c.muted,fill);
            }
            readable(c.onPrimary,c.primary);
            readable(c.onSelected,c.selected);
            readable(c.accent,c.soft);
            readable(c.accent,c.container);
            readable(c.primary,c.surface);
            readable(c.primary,c.container);
            readable(c.error,c.surface);
            readable(c.error,c.container);
            readable(c.onError,c.error);
            readable(c.onErrorContainer,c.errorContainer);
        }
    }
}
