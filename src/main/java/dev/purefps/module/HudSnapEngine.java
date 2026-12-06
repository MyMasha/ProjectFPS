package dev.purefps.module;

import java.util.List;

/**
 * Moteur mathématique d'aimantation et de collage ("Glue & Axis Snap") des éléments HUD MashClient 4.0 :
 * - Aligne et colle les éléments HUD entre eux bord-à-bord (0 px ou gap 3 px), bord-sur-bord (gauche/droite/haut/bas),
 *   centre-sur-centre, ainsi que sur les axes centraux et marges de l'écran.
 * - Supporte le verrouillage d'axe strict (touche Shift maintenue) pour déplacer sur un axe horizontal ou vertical pur.
 */
public final class HudSnapEngine {

    public static final float DEFAULT_SNAP_RADIUS = 5.5F;
    public static final float GLUE_GAP = 3.0F;
    public static final float SCREEN_MARGIN = 8.0F;

    public static final class Box {
        public final String id;
        public final float x;
        public final float y;
        public final float w;
        public final float h;

        public Box(String id, float x, float y, float w, float h) {
            this.id = id;
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;
        }
    }

    public static final class SnapResult {
        public float x;
        public float y;

        public boolean hasVerticalGuide;
        public float verticalLineX;
        public float vMinY;
        public float vMaxY;
        public boolean verticalIsGlueOrCenter;

        public boolean hasHorizontalGuide;
        public float horizontalLineY;
        public float hMinX;
        public float hMaxX;
        public boolean horizontalIsGlueOrCenter;
    }

    private HudSnapEngine() {
    }

    private static final class AxisBest {
        float bestDist;
        float snapped;
        boolean found;
        float guidePos;
        float spanMin;
        float spanMax;
        boolean special;

        AxisBest(float initialPos, float maxRadius, float defaultSpanMax) {
            this.bestDist = maxRadius;
            this.snapped = initialPos;
            this.spanMax = defaultSpanMax;
        }

        void consider(float dist, float newSnapped, float newGuide, float minSpan, float maxSpan, boolean isSpecial) {
            if (dist < bestDist) {
                bestDist = dist;
                snapped = newSnapped;
                found = true;
                guidePos = newGuide;
                spanMin = minSpan;
                spanMax = maxSpan;
                special = isSpecial;
            }
        }

        void snapToScreen(float cand, float size, float screenSize, float crossMax) {
            float screenCenter = screenSize * 0.5F;
            consider(Math.abs((cand + size * 0.5F) - screenCenter), screenCenter - size * 0.5F, screenCenter, 0.0F, crossMax, true);
            consider(Math.abs(cand - SCREEN_MARGIN), SCREEN_MARGIN, SCREEN_MARGIN, 0.0F, crossMax, false);
            float farMargin = screenSize - SCREEN_MARGIN;
            consider(Math.abs((cand + size) - farMargin), farMargin - size, farMargin, 0.0F, crossMax, false);
        }

        void snapToBox(float cand, float size, float o0, float o1, float crossMin, float crossMax) {
            float oc = (o0 + o1) * 0.5F;
            float halfGap = GLUE_GAP * 0.5F;
            consider(Math.abs(cand - o0), o0, o0, crossMin, crossMax, false);
            consider(Math.abs((cand + size) - o1), o1 - size, o1, crossMin, crossMax, false);
            consider(Math.abs((cand + size * 0.5F) - oc), oc - size * 0.5F, oc, crossMin, crossMax, true);
            consider(Math.abs(cand - o1), o1, o1, crossMin, crossMax, true);
            consider(Math.abs(cand - (o1 + GLUE_GAP)), o1 + GLUE_GAP, o1 + halfGap, crossMin, crossMax, true);
            consider(Math.abs((cand + size) - o0), o0 - size, o0, crossMin, crossMax, true);
            consider(Math.abs((cand + size) - (o0 - GLUE_GAP)), o0 - GLUE_GAP - size, o0 - halfGap, crossMin, crossMax, true);
        }
    }

    public static SnapResult computeSnap(
            String draggedId,
            float rawX,
            float rawY,
            float w,
            float h,
            float dragOriginX,
            float dragOriginY,
            boolean lockAxisShift,
            float screenW,
            float screenH,
            List<Box> others,
            float snapRadius
    ) {
        SnapResult res = new SnapResult();
        float candidateX = rawX;
        float candidateY = rawY;
        float dragDx = Math.abs(rawX - dragOriginX);
        float dragDy = Math.abs(rawY - dragOriginY);

        if (lockAxisShift) {
            if (dragDx >= dragDy) {
                candidateY = dragOriginY;
                res.hasHorizontalGuide = true;
                res.horizontalLineY = dragOriginY + h * 0.5F;
                res.hMinX = 0.0F;
                res.hMaxX = screenW;
                res.horizontalIsGlueOrCenter = true;
            } else {
                candidateX = dragOriginX;
                res.hasVerticalGuide = true;
                res.verticalLineX = dragOriginX + w * 0.5F;
                res.vMinY = 0.0F;
                res.vMaxY = screenH;
                res.verticalIsGlueOrCenter = true;
            }
        }

        boolean doSnap = snapRadius > 0.0F;
        boolean allowX = !lockAxisShift || dragDx >= dragDy;
        boolean allowY = !lockAxisShift || dragDy > dragDx;
        float initRadius = doSnap ? (snapRadius + 0.001F) : 0.0F;

        AxisBest xBest = new AxisBest(candidateX, initRadius, screenH);
        AxisBest yBest = new AxisBest(candidateY, initRadius, screenW);

        // 1. Axes centraux et marges de l'écran
        if (doSnap) {
            if (allowX) {
                xBest.snapToScreen(candidateX, w, screenW, screenH);
            }
            if (allowY) {
                yBest.snapToScreen(candidateY, h, screenH, screenW);
            }

            // 2. Alignement & Collage magnétique inter-éléments (bord-sur-bord, centre, collage direct & collage gap 3px)
            if (others != null) {
                for (int i = 0; i < others.size(); i++) {
                    Box o = others.get(i);
                    if (o == null || (draggedId != null && draggedId.equals(o.id))) {
                        continue;
                    }
                    float ox0 = o.x;
                    float ox1 = o.x + o.w;
                    float oy0 = o.y;
                    float oy1 = o.y + o.h;

                    if (allowX) {
                        xBest.snapToBox(candidateX, w, ox0, ox1, Math.min(candidateY, oy0) - 8.0F, Math.max(candidateY + h, oy1) + 8.0F);
                    }
                    if (allowY) {
                        yBest.snapToBox(candidateY, h, oy0, oy1, Math.min(xBest.snapped, ox0) - 8.0F, Math.max(xBest.snapped + w, ox1) + 8.0F);
                    }
                }
            }
        }

        res.x = clamp(xBest.snapped, 1.0F, Math.max(1.0F, screenW - w - 1.0F));
        res.y = clamp(yBest.snapped, 1.0F, Math.max(1.0F, screenH - h - 1.0F));

        if (xBest.found) {
            res.hasVerticalGuide = true;
            res.verticalLineX = xBest.guidePos;
            res.vMinY = Math.max(0.0F, xBest.spanMin);
            res.vMaxY = Math.min(screenH, xBest.spanMax);
            res.verticalIsGlueOrCenter = xBest.special;
        }
        if (yBest.found) {
            res.hasHorizontalGuide = true;
            res.horizontalLineY = yBest.guidePos;
            res.hMinX = Math.max(0.0F, yBest.spanMin);
            res.hMaxX = Math.min(screenW, yBest.spanMax);
            res.horizontalIsGlueOrCenter = yBest.special;
        }

        return res;
    }

    private static float clamp(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }
}
