// Generated from material.slint by tools/prepare_material_palette.py.
package app.sloi.map;

final class MaterialPalette {
    private static final MaterialPalette DAY = new MaterialPalette(false);
    private static final MaterialPalette NIGHT = new MaterialPalette(true);
    static MaterialPalette of(boolean dark) { return dark ? NIGHT : DAY; }

    final int ink;
    final int muted;
    final int primary;
    final int onPrimary;
    final int accent;
    final int soft;
    final int selected;
    final int onSelected;
    final int surface;
    final int low;
    final int container;
    final int high;
    final int highest;
    final int line;
    final int outline;
    final int error;
    final int onError;
    final int errorContainer;
    final int onErrorContainer;
    final int scrim;

    private MaterialPalette(boolean dark) {
        ink = dark ? 0xffe7e9ed : 0xff1e2430;
        muted = dark ? 0xffb4bdcc : 0xff566174;
        primary = dark ? 0xffaac7ff : 0xff305fbc;
        onPrimary = dark ? 0xff112f60 : 0xffffffff;
        accent = dark ? 0xffcadcff : 0xff18458f;
        soft = dark ? 0xff263e64 : 0xffe4edff;
        selected = dark ? 0xff354866 : 0xffd7e4ff;
        onSelected = dark ? 0xffdeebff : 0xff172f56;
        surface = dark ? 0xff1e2127 : 0xffffffff;
        low = dark ? 0xff171a20 : 0xfff7f9fd;
        container = dark ? 0xff2a2f38 : 0xfff0f3f8;
        high = dark ? 0xff343a45 : 0xffe7ebf2;
        highest = dark ? 0xff404754 : 0xffdfe4ed;
        line = dark ? 0xff474f5e : 0xffd6dce6;
        outline = dark ? 0xff939dad : 0xff727c8c;
        error = dark ? 0xffffb4ab : 0xffba1a1a;
        onError = dark ? 0xff690005 : 0xffffffff;
        errorContainer = dark ? 0xff93000a : 0xffffdad6;
        onErrorContainer = dark ? 0xffffdad6 : 0xff410002;
        scrim = dark ? 0x94000000 : 0x4714181f;
    }
}
