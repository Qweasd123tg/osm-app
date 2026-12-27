package app.sloi.map;

/** Keep map popups in the visible map area without moving the camera. */
record NativePopupPosition(int x, int y, int pointerX, int side) {
    static NativePopupPosition place(int left, int top, int right, int bottom, int width,
                                     int height, float targetX, float targetY, float density) {
        int margin = Math.round(16 * density);
        int above = Math.round(targetY - margin) - height;
        int below = Math.round(targetY + margin);
        // Prefer the conventional position above the pin. In a tight space,
        // avoid covering the pin by taking the side with the most free room.
        boolean up = above >= top || (below + height > bottom && targetY - top >= bottom - targetY);
        int desiredY = up ? above : below;
        int x = clamp(Math.round(targetX - width * .5f), left, right - width);
        int y = clamp(desiredY, top, bottom - height);
        int corner = Math.min(width / 2, Math.round(34 * density));
        int pointer = clamp(Math.round(targetX) - x, corner, width - corner);
        boolean aligned = Math.abs(desiredY - y) <= 6 * density
                && Math.abs(x + pointer - targetX) <= 6 * density;
        return new NativePopupPosition(x,y,pointer,aligned ? (up ? 1 : -1) : 0);
    }

    private static int clamp(int value, int lower, int upper) {
        return Math.max(lower, Math.min(upper, value));
    }
}
