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

    // =========================================================================
    // Évitement déterministe des chevauchements entre widgets HUD
    // =========================================================================
    public static final float OVERLAP_EPSILON = 0.25F;
    public static final float DEFAULT_OVERLAP_GAP = 2.0F;
    private static final int MAX_STATIC_LAYOUT_WIDGETS = 72;
    private static final int[] ORDER_SCRATCH = new int[MAX_STATIC_LAYOUT_WIDGETS];
    private static final boolean[] PLACED_SCRATCH = new boolean[MAX_STATIC_LAYOUT_WIDGETS];
    private static final float[] CAND_X_SCRATCH = new float[8];
    private static final float[] CAND_Y_SCRATCH = new float[8];

    /**
     * Retourne une liste de boîtes HUD sans chevauchement (déterministe, bornée dans l'écran).
     */
    public static List<Box> resolveHudOverlaps(List<Box> boxes, float screenW, float screenH) {
        return resolveHudOverlaps(boxes, screenW, screenH, null);
    }

    /**
     * Résout de manière déterministe tout chevauchement entre widgets HUD actifs.
     * Le widget désigné par {@code pinnedId} (ex. en cours de glisser-déposer) conserve sa priorité de placement.
     */
    public static List<Box> resolveHudOverlaps(List<Box> boxes, float screenW, float screenH, String pinnedId) {
        if (boxes == null || boxes.isEmpty()) {
            return java.util.Collections.emptyList();
        }
        int n = boxes.size();
        float[] xs = new float[n];
        float[] ys = new float[n];
        float[] ws = new float[n];
        float[] hs = new float[n];
        int pinnedIdx = -1;
        for (int i = 0; i < n; i++) {
            Box b = boxes.get(i);
            if (b == null) {
                continue;
            }
            xs[i] = b.x;
            ys[i] = b.y;
            ws[i] = (Float.isFinite(b.w) && b.w > 0.0F) ? b.w : 0.0F;
            hs[i] = (Float.isFinite(b.h) && b.h > 0.0F) ? b.h : 0.0F;
            if (pinnedIdx < 0 && pinnedId != null && pinnedId.equals(b.id)) {
                pinnedIdx = i;
            }
        }
        resolveHudOverlapsInPlace(xs, ys, ws, hs, n, screenW, screenH, pinnedIdx, DEFAULT_OVERLAP_GAP);
        java.util.ArrayList<Box> out = new java.util.ArrayList<Box>(n);
        for (int i = 0; i < n; i++) {
            Box orig = boxes.get(i);
            out.add(orig == null ? null : new Box(orig.id, xs[i], ys[i], ws[i], hs[i]));
        }
        return out;
    }

    /**
     * Version zéro-allocation sur tableaux primitifs appelée sur le hot-path de rendu HUD.
     * Préserve intégralement les widgets déjà sans chevauchement (y compris collés bord-à-bord 0px),
     * et déplace de manière déterministe au plus proche tout widget qui chevauche un widget déjà posé.
     */
    public static void resolveHudOverlapsInPlace(
            float[] xs,
            float[] ys,
            float[] ws,
            float[] hs,
            int count,
            float screenW,
            float screenH,
            int pinnedIndex,
            float preferredGap
    ) {
        if (xs == null || ys == null || ws == null || hs == null || count <= 0) {
            return;
        }
        int n = Math.min(count, Math.min(Math.min(xs.length, ys.length), Math.min(ws.length, hs.length)));
        if (!Float.isFinite(screenW) || screenW <= 0.0F || !Float.isFinite(screenH) || screenH <= 0.0F) {
            return;
        }
        float gap = (Float.isFinite(preferredGap) && preferredGap >= 0.0F) ? preferredGap : DEFAULT_OVERLAP_GAP;

        // 1. Clamping initial strict dans l'écran
        for (int i = 0; i < n; i++) {
            float w = (Float.isFinite(ws[i]) && ws[i] > 0.0F) ? ws[i] : 0.0F;
            float h = (Float.isFinite(hs[i]) && hs[i] > 0.0F) ? hs[i] : 0.0F;
            ws[i] = w;
            hs[i] = h;
            xs[i] = clampCoordinate(xs[i], w, screenW, MIN_CLAMP_MARGIN);
            ys[i] = clampCoordinate(ys[i], h, screenH, MIN_CLAMP_MARGIN);
        }
        if (n <= 1) {
            return;
        }

        // Fast-path O(N^2) pur : si aucune paire ne se chevauche, 0 tri et 0 modification
        if (!hasAnyOverlap(xs, ys, ws, hs, n)) {
            return;
        }

        int[] order = (n <= MAX_STATIC_LAYOUT_WIDGETS) ? ORDER_SCRATCH : new int[n];
        boolean[] placed = (n <= MAX_STATIC_LAYOUT_WIDGETS) ? PLACED_SCRATCH : new boolean[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
            placed[i] = false;
        }

        // Tri par insertion stable et déterministe : pinned d'abord, puis haut->bas, gauche->droite, index
        for (int i = 1; i < n; i++) {
            int key = order[i];
            int j = i - 1;
            while (j >= 0 && compareLayoutPriority(order[j], key, xs, ys, pinnedIndex) > 0) {
                order[j + 1] = order[j];
                j--;
            }
            order[j + 1] = key;
        }

        for (int step = 0; step < n; step++) {
            int cur = order[step];
            float origX = xs[cur];
            float origY = ys[cur];
            float curW = ws[cur];
            float curH = hs[cur];

            if (!overlapsAnyPlaced(origX, origY, curW, curH, xs, ys, ws, hs, order, step)) {
                placed[cur] = true;
                continue;
            }

            float bestX = origX;
            float bestY = origY;
            float bestDistSq = Float.POSITIVE_INFINITY;
            boolean foundFree = false;

            // Passe A : candidats adjacents aux boîtes déjà placées (avec gap préféré puis gap 0)
            for (int gapPass = 0; gapPass < 2 && !foundFree; gapPass++) {
                float g = (gapPass == 0) ? gap : 0.0F;
                for (int p = 0; p < step; p++) {
                    int obs = order[p];
                    float ox = xs[obs];
                    float oy = ys[obs];
                    float ow = ws[obs];
                    float oh = hs[obs];

                    // 4 directions directes + 4 décalages d'alignement colonne/ligne (zéro allocation)
                    CAND_X_SCRATCH[0] = origX;
                    CAND_Y_SCRATCH[0] = oy + oh + g;
                    CAND_X_SCRATCH[1] = origX;
                    CAND_Y_SCRATCH[1] = oy - curH - g;
                    CAND_X_SCRATCH[2] = ox + ow + g;
                    CAND_Y_SCRATCH[2] = origY;
                    CAND_X_SCRATCH[3] = ox - curW - g;
                    CAND_Y_SCRATCH[3] = origY;
                    CAND_X_SCRATCH[4] = ox + ow + g;
                    CAND_Y_SCRATCH[4] = oy;
                    CAND_X_SCRATCH[5] = ox + ow + g;
                    CAND_Y_SCRATCH[5] = MIN_CLAMP_MARGIN;
                    CAND_X_SCRATCH[6] = ox - curW - g;
                    CAND_Y_SCRATCH[6] = oy;
                    CAND_X_SCRATCH[7] = ox - curW - g;
                    CAND_Y_SCRATCH[7] = MIN_CLAMP_MARGIN;
                    for (int c = 0; c < 8; c++) {
                        float cx = clampCoordinate(CAND_X_SCRATCH[c], curW, screenW, MIN_CLAMP_MARGIN);
                        float cy = clampCoordinate(CAND_Y_SCRATCH[c], curH, screenH, MIN_CLAMP_MARGIN);
                        if (!overlapsAnyPlaced(cx, cy, curW, curH, xs, ys, ws, hs, order, step)) {
                            float dx = cx - origX;
                            float dy = cy - origY;
                            float d2 = dx * dx + dy * dy;
                            if (!foundFree || d2 < bestDistSq - 0.01F) {
                                foundFree = true;
                                bestDistSq = d2;
                                bestX = cx;
                                bestY = cy;
                            }
                        }
                    }
                }
            }

            // Passe B : recherche sur grille déterministe si tous les emplacements voisins directs sont occupés
            if (!foundFree) {
                float minX = computeAxisMin(curW, screenW, MIN_CLAMP_MARGIN);
                float maxX = computeAxisMax(curW, screenW, MIN_CLAMP_MARGIN);
                float minY = computeAxisMin(curH, screenH, MIN_CLAMP_MARGIN);
                float maxY = computeAxisMax(curH, screenH, MIN_CLAMP_MARGIN);
                float stepX = Math.max(8.0F, Math.min(24.0F, curW * 0.5F));
                float stepY = Math.max(6.0F, Math.min(18.0F, curH * 0.5F));

                float minOverlapArea = computeTotalOverlapArea(origX, origY, curW, curH, xs, ys, ws, hs, order, step);
                for (float gy = minY; gy <= maxY + 0.01F; gy += stepY) {
                    float cy = Math.min(gy, maxY);
                    for (float gx = minX; gx <= maxX + 0.01F; gx += stepX) {
                        float cx = Math.min(gx, maxX);
                        if (!overlapsAnyPlaced(cx, cy, curW, curH, xs, ys, ws, hs, order, step)) {
                            float dx = cx - origX;
                            float dy = cy - origY;
                            float d2 = dx * dx + dy * dy;
                            if (!foundFree || d2 < bestDistSq - 0.01F) {
                                foundFree = true;
                                bestDistSq = d2;
                                bestX = cx;
                                bestY = cy;
                            }
                        } else if (!foundFree) {
                            float area = computeTotalOverlapArea(cx, cy, curW, curH, xs, ys, ws, hs, order, step);
                            if (area < minOverlapArea - 0.1F) {
                                minOverlapArea = area;
                                bestX = cx;
                                bestY = cy;
                            }
                        }
                    }
                }
            }

            xs[cur] = bestX;
            ys[cur] = bestY;
            placed[cur] = true;
        }
    }

    private static int compareLayoutPriority(int a, int b, float[] xs, float[] ys, int pinnedIndex) {
        if (a == pinnedIndex && b != pinnedIndex) {
            return -1;
        }
        if (b == pinnedIndex && a != pinnedIndex) {
            return 1;
        }
        float dy = ys[a] - ys[b];
        if (Math.abs(dy) > 1.0F) {
            return dy < 0.0F ? -1 : 1;
        }
        float dx = xs[a] - xs[b];
        if (Math.abs(dx) > 1.0F) {
            return dx < 0.0F ? -1 : 1;
        }
        return Integer.compare(a, b);
    }

    public static boolean boxesOverlap(
            float ax, float ay, float aw, float ah,
            float bx, float by, float bw, float bh
    ) {
        float ox = Math.min(ax + aw, bx + bw) - Math.max(ax, bx);
        if (ox <= OVERLAP_EPSILON) {
            return false;
        }
        float oy = Math.min(ay + ah, by + bh) - Math.max(ay, by);
        return oy > OVERLAP_EPSILON;
    }

    private static boolean hasAnyOverlap(float[] xs, float[] ys, float[] ws, float[] hs, int n) {
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                if (boxesOverlap(xs[i], ys[i], ws[i], hs[i], xs[j], ys[j], ws[j], hs[j])) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean overlapsAnyPlaced(
            float x, float y, float w, float h,
            float[] xs, float[] ys, float[] ws, float[] hs,
            int[] order, int placedCount
    ) {
        for (int i = 0; i < placedCount; i++) {
            int o = order[i];
            if (boxesOverlap(x, y, w, h, xs[o], ys[o], ws[o], hs[o])) {
                return true;
            }
        }
        return false;
    }

    private static float computeTotalOverlapArea(
            float x, float y, float w, float h,
            float[] xs, float[] ys, float[] ws, float[] hs,
            int[] order, int placedCount
    ) {
        float area = 0.0F;
        for (int i = 0; i < placedCount; i++) {
            int o = order[i];
            float ox = Math.min(x + w, xs[o] + ws[o]) - Math.max(x, xs[o]);
            if (ox > 0.0F) {
                float oy = Math.min(y + h, ys[o] + hs[o]) - Math.max(y, ys[o]);
                if (oy > 0.0F) {
                    area += ox * oy;
                }
            }
        }
        return area;
    }
}
