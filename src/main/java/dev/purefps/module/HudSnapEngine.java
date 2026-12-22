package dev.purefps.module;

import dev.purefps.client.ui.NanoUiRenderer;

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
    public static final float MIN_CLAMP_MARGIN = 1.0F;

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

    /**
     * Assainit une échelle HUD contre {@code <= 0}, {@code NaN} et {@code Infinity}.
     */
    public static float sanitizeScale(float scale) {
        if (!Float.isFinite(scale) || scale <= 0.0F) {
            return 1.0F;
        }
        return NanoUiRenderer.clamp(scale, 0.10F, 4.0F);
    }

    /**
     * Clampe une coordonnée HUD dans {@code [margin, screenSize - widgetSize - margin]}
     * avec la marge par défaut {@link #MIN_CLAMP_MARGIN}.
     */
    public static float clampCoordinate(float value, float widgetSize, float screenSize) {
        return clampCoordinate(value, widgetSize, screenSize, MIN_CLAMP_MARGIN);
    }

    /**
     * Clampe une coordonnée HUD dans les limites visibles {@code [margin, screenSize - widgetSize - margin]}.
     * Protège contre {@code screenSize <= 0}, {@code widgetSize >= screenSize}, {@code widgetSize < 0},
     * {@code margin < 0}, {@code NaN} et {@code Infinity}.
     */
    public static float clampCoordinate(float value, float widgetSize, float screenSize, float margin) {
        if (!Float.isFinite(screenSize) || screenSize <= 0.0F) {
            return 0.0F;
        }
        float safeMargin = (!Float.isFinite(margin) || margin < 0.0F) ? 0.0F : margin;
        float safeSize = (!Float.isFinite(widgetSize) || widgetSize < 0.0F) ? 0.0F : widgetSize;
        if (safeSize >= screenSize) {
            return 0.0F;
        }
        float effMargin = Math.min(safeMargin, (screenSize - safeSize) * 0.5F);
        float minPos = effMargin;
        float maxPos = screenSize - safeSize - effMargin;
        if (maxPos < minPos) {
            maxPos = minPos;
        }
        float safeVal = Float.isFinite(value) ? value : minPos;
        return NanoUiRenderer.clamp(safeVal, minPos, maxPos);
    }

    private static float computeAxisMin(float widgetSize, float screenSize, float margin) {
        if (!Float.isFinite(screenSize) || screenSize <= 0.0F || widgetSize >= screenSize) {
            return 0.0F;
        }
        return Math.min(margin, (screenSize - widgetSize) * 0.5F);
    }

    private static float computeAxisMax(float widgetSize, float screenSize, float margin) {
        if (!Float.isFinite(screenSize) || screenSize <= 0.0F || widgetSize >= screenSize) {
            return 0.0F;
        }
        float effMargin = Math.min(margin, (screenSize - widgetSize) * 0.5F);
        return Math.max(effMargin, screenSize - widgetSize - effMargin);
    }

    private static final class AxisBest {
        float bestDist;
        float snapped;
        boolean found;
        float guidePos;
        float spanMin;
        float spanMax;
        boolean special;
        final float minAllowed;
        final float maxAllowed;

        AxisBest(float initialPos, float maxRadius, float defaultSpanMax, float minAllowed, float maxAllowed) {
            this.bestDist = maxRadius;
            this.snapped = initialPos;
            this.spanMax = defaultSpanMax;
            this.minAllowed = minAllowed;
            this.maxAllowed = maxAllowed;
        }

        void consider(float dist, float newSnapped, float newGuide, float minSpan, float maxSpan, boolean isSpecial) {
            if (!Float.isFinite(dist) || !Float.isFinite(newSnapped) || !Float.isFinite(newGuide)) {
                return;
            }
            if (newSnapped < minAllowed - 0.001F || newSnapped > maxAllowed + 0.001F) {
                return;
            }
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
            if (size >= screenSize || screenSize <= 0.0F) {
                return;
            }
            float screenCenter = screenSize * 0.5F;
            consider(Math.abs((cand + size * 0.5F) - screenCenter), screenCenter - size * 0.5F, screenCenter, 0.0F, crossMax, true);
            float effMargin = Math.min(SCREEN_MARGIN, (screenSize - size) * 0.5F);
            consider(Math.abs(cand - effMargin), effMargin, effMargin, 0.0F, crossMax, false);
            float farMargin = screenSize - effMargin;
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
        if (!Float.isFinite(screenW) || screenW <= 0.0F || !Float.isFinite(screenH) || screenH <= 0.0F) {
            res.x = 0.0F;
            res.y = 0.0F;
            return res;
        }

        float safeW = (Float.isFinite(w) && w >= 0.0F) ? w : 0.0F;
        float safeH = (Float.isFinite(h) && h >= 0.0F) ? h : 0.0F;
        float safeOriginX = clampCoordinate(dragOriginX, safeW, screenW, MIN_CLAMP_MARGIN);
        float safeOriginY = clampCoordinate(dragOriginY, safeH, screenH, MIN_CLAMP_MARGIN);
        float safeRawX = Float.isFinite(rawX) ? rawX : safeOriginX;
        float safeRawY = Float.isFinite(rawY) ? rawY : safeOriginY;
        float safeSnapRadius = (Float.isFinite(snapRadius) && snapRadius > 0.0F) ? snapRadius : 0.0F;

        float candidateX = safeRawX;
        float candidateY = safeRawY;
        float dragDx = Math.abs(safeRawX - safeOriginX);
        float dragDy = Math.abs(safeRawY - safeOriginY);

        if (lockAxisShift) {
            if (dragDx >= dragDy) {
                candidateY = safeOriginY;
                res.hasHorizontalGuide = true;
                res.horizontalLineY = NanoUiRenderer.clamp(safeOriginY + safeH * 0.5F, 0.0F, screenH);
                res.hMinX = 0.0F;
                res.hMaxX = screenW;
                res.horizontalIsGlueOrCenter = true;
            } else {
                candidateX = safeOriginX;
                res.hasVerticalGuide = true;
                res.verticalLineX = NanoUiRenderer.clamp(safeOriginX + safeW * 0.5F, 0.0F, screenW);
                res.vMinY = 0.0F;
                res.vMaxY = screenH;
                res.verticalIsGlueOrCenter = true;
            }
        }

        boolean doSnap = safeSnapRadius > 0.0F;
        boolean allowX = !lockAxisShift || dragDx >= dragDy;
        boolean allowY = !lockAxisShift || dragDy > dragDx;
        float initRadius = doSnap ? (safeSnapRadius + 0.001F) : 0.0F;

        float minX = computeAxisMin(safeW, screenW, MIN_CLAMP_MARGIN);
        float maxX = computeAxisMax(safeW, screenW, MIN_CLAMP_MARGIN);
        float minY = computeAxisMin(safeH, screenH, MIN_CLAMP_MARGIN);
        float maxY = computeAxisMax(safeH, screenH, MIN_CLAMP_MARGIN);

        AxisBest xBest = new AxisBest(candidateX, initRadius, screenH, minX, maxX);
        AxisBest yBest = new AxisBest(candidateY, initRadius, screenW, minY, maxY);

        // 1. Axes centraux et marges de l'écran
        if (doSnap) {
            if (allowX) {
                xBest.snapToScreen(candidateX, safeW, screenW, screenH);
            }
            if (allowY) {
                yBest.snapToScreen(candidateY, safeH, screenH, screenW);
            }

            // 2. Alignement & Collage magnétique inter-éléments (bord-sur-bord, centre, collage direct & collage gap 3px)
            if (others != null) {
                for (int i = 0; i < others.size(); i++) {
                    Box o = others.get(i);
                    if (o == null || (draggedId != null && draggedId.equals(o.id))) {
                        continue;
                    }
                    if (!Float.isFinite(o.x) || !Float.isFinite(o.y)
                            || !Float.isFinite(o.w) || !Float.isFinite(o.h)
                            || o.w < 0.0F || o.h < 0.0F) {
                        continue;
                    }
                    float ox0 = o.x;
                    float ox1 = o.x + o.w;
                    float oy0 = o.y;
                    float oy1 = o.y + o.h;

                    if (allowX) {
                        xBest.snapToBox(candidateX, safeW, ox0, ox1, Math.min(candidateY, oy0) - 8.0F, Math.max(candidateY + safeH, oy1) + 8.0F);
                    }
                    if (allowY) {
                        yBest.snapToBox(candidateY, safeH, oy0, oy1, Math.min(xBest.snapped, ox0) - 8.0F, Math.max(xBest.snapped + safeW, ox1) + 8.0F);
                    }
                }
            }
        }

        res.x = clampCoordinate(xBest.snapped, safeW, screenW, MIN_CLAMP_MARGIN);
        res.y = clampCoordinate(yBest.snapped, safeH, screenH, MIN_CLAMP_MARGIN);

        if (xBest.found && Math.abs(res.x - xBest.snapped) <= 0.01F) {
            res.hasVerticalGuide = true;
            res.verticalLineX = NanoUiRenderer.clamp(xBest.guidePos, 0.0F, screenW);
            res.vMinY = NanoUiRenderer.clamp(xBest.spanMin, 0.0F, screenH);
            res.vMaxY = NanoUiRenderer.clamp(xBest.spanMax, res.vMinY, screenH);
            res.verticalIsGlueOrCenter = xBest.special;
        }
        if (yBest.found && Math.abs(res.y - yBest.snapped) <= 0.01F) {
            res.hasHorizontalGuide = true;
            res.horizontalLineY = NanoUiRenderer.clamp(yBest.guidePos, 0.0F, screenH);
            res.hMinX = NanoUiRenderer.clamp(yBest.spanMin, 0.0F, screenW);
            res.hMaxX = NanoUiRenderer.clamp(yBest.spanMax, res.hMinX, screenW);
            res.horizontalIsGlueOrCenter = yBest.special;
        }

        return res;
    }
}
