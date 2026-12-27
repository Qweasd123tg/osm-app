package app.sloi.map;

import android.graphics.Color;

/** Uses Android's real color functions. Only synthetic colors are involved. */
final class NativeTransportPanelChecks {
    private NativeTransportPanelChecks(){}

    static void run(){
        require(NativeTransportPanel.stationHeightDp(2)==284,
            "A two-station line should not reserve space for a long list");
        require(NativeTransportPanel.stationHeightDp(25)==414,
            "A long metro line must keep the station list scrollable");
        for(boolean dark:new boolean[]{false,true}){
            MaterialPalette palette=MaterialPalette.of(dark);
            for(int background:new int[]{palette.surface,palette.container,palette.selected}){
                for(int raw:new int[]{Color.BLACK,Color.WHITE,0xff1a73f0,0xffeb5a2b,0xffc48900}){
                    int tint=NativePresets.contrastTint(raw,background,palette.ink);
                    require(contrast(tint,background)>=3.0,"Transport symbol is not visible on the current surface");
                    if(contrast(raw,background)>=3.0)
                        require(tint==raw,"An already visible transport symbol changed color");
                }
            }
        }
        for(int raw:new int[]{Color.BLACK,Color.WHITE,0xff777777,0xffb72025,0xff0078c9,0xffffce3b}){
            require(contrast(NativeTransportPanel.numberInk(raw),raw)>=4.5,
                "Metro line number is not legible on the original line color");
        }
    }

    private static double contrast(int first,int second){
        double a=Color.luminance(first),b=Color.luminance(second);
        return (Math.max(a,b)+.05)/(Math.min(a,b)+.05);
    }

    private static void require(boolean condition,String details){
        if(!condition)throw new AssertionError(details);
    }
}
