package app.sloi.map;

/** Release rules for the classic downward sheet drag and the snapping trip rail. */
final class LabCardMotion {
    private LabCardMotion() {}

    static boolean dismiss(float distanceDp, float heightDp, long elapsedMs) {
        return distanceDp >= Math.min(heightDp * .24f, 96f)
            || (distanceDp > 34 && distanceDp / Math.max(1, elapsedMs) > .55f);
    }

    static int page(float distanceDp, float widthDp, long elapsedMs) {
        float amount=Math.abs(distanceDp);
        boolean snap=amount>=widthDp/2
            || (amount>30 && amount/Math.max(1,elapsedMs)>.42f);
        return snap?(distanceDp<0?1:-1):0;
    }
}
