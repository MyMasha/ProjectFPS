package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiUtilRenderComponents;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.util.IChatComponent;

import java.util.List;

/**
 * Batcher différé zéro-allocation pour le texte 3D des panneaux ({@link TileEntitySign}) :
 * - Collecte les panneaux visibles entre {@code TileEntityRendererDispatcher.preDrawBatch()} et {@code drawBatch()}.
 * - Pré-calcule cos/sin pour les 16 orientations de panneaux sur pied (0 Math.cos/Math.sin par frame).
 * - Partitionne les panneaux noirs (0 changement lightmap) puis regroupe les panneaux colorés par lumière
 *   combinée afin de minimiser les flushes intermédiaires {@link FastFontBatcher}.
 * - Respecte strictement les Invariants 2 & 3 (flushIfPending avant/après + unbindVertexArray en finally).
 */
public final class TileEntityBatcher {

    private static final int MAX_DEFERRED_SIGNS = 1024;
    private static final float SIGN_SCALE = 0.6666667F;
    private static final float TEXT_SCALE = 0.015625F * SIGN_SCALE;
    private static final float SIGN_Y_OFFSET = 0.75F * SIGN_SCALE;
    private static final float STANDING_LOCAL_Y = 0.5F * SIGN_SCALE;
    private static final float STANDING_LOCAL_Z = 0.07F * SIGN_SCALE;
    private static final float WALL_LOCAL_Y = -0.3125F + 0.5F * SIGN_SCALE;
    private static final float WALL_LOCAL_Z = -0.4375F + 0.07F * SIGN_SCALE;
    private static final float DEG_TO_RAD = 0.017453292519943295F;
    private static final char FORMAT_CHAR = '\u00a7';

    private static final float[] STANDING_COS = new float[16];
    private static final float[] STANDING_SIN = new float[16];

    private static final SignTextEntry[] SIGN_POOL = new SignTextEntry[MAX_DEFERRED_SIGNS];
    private static final int[] FORMATTED_INDICES = new int[MAX_DEFERRED_SIGNS];
    private static int deferredCount = 0;
    private static int formattedCount = 0;
    private static boolean active = false;
    private static int currentLight = 0;
    private static FontRenderer batchFontRenderer = null;

    static {
        for (int i = 0; i < 16; i++) {
            float yawDeg = (float) (i * 360) / 16.0F;
            float thetaRad = -yawDeg * DEG_TO_RAD;
            STANDING_COS[i] = (float) Math.cos(thetaRad);
            STANDING_SIN[i] = (float) Math.sin(thetaRad);
        }
        for (int i = 0; i < MAX_DEFERRED_SIGNS; i++) {
            SIGN_POOL[i] = new SignTextEntry();
        }
    }

    private TileEntityBatcher() {
    }

    private static final class SignTextEntry {
        double x;
        double y;
        double z;
        int blockMeta;
        boolean standing;
        int combinedLight;
        boolean hasFormatting;
        String line0;
        String line1;
        String line2;
        String line3;
        int halfW0;
        int halfW1;
        int halfW2;
        int halfW3;

        void clear() {
            this.line0 = null;
            this.line1 = null;
            this.line2 = null;
            this.line3 = null;
            this.halfW0 = 0;
            this.halfW1 = 0;
            this.halfW2 = 0;
            this.halfW3 = 0;
            this.hasFormatting = false;
        }
    }

    public static void beginBatch() {
        clearDeferredSigns();
        batchFontRenderer = resolveFontRenderer();
        active = true;
    }

    public static boolean isActive() {
        return active;
    }

    public static boolean canDeferSign() {
        return active && deferredCount < MAX_DEFERRED_SIGNS;
    }

    public static void setCurrentLight(int combinedLight) {
        currentLight = combinedLight;
    }

    public static int getCurrentLight() {
        return currentLight;
    }

    public static void deferSignText(
            TileEntitySign te,
            double x,
            double y,
            double z,
            int blockMeta,
            boolean standing,
            int combinedLight
    ) {
        if (!active || deferredCount >= MAX_DEFERRED_SIGNS || te == null || te.signText == null) {
            return;
        }
        int lineCount = te.signText.length;
        if (lineCount <= 0) {
            return;
        }
        FontRenderer fontRenderer = batchFontRenderer;
        if (fontRenderer == null) {
            fontRenderer = resolveFontRenderer();
            batchFontRenderer = fontRenderer;
            if (fontRenderer == null) {
                return;
            }
        }

        MixinBridges.SignTextCacheAccess cache = (te instanceof MixinBridges.SignTextCacheAccess)
                ? (MixinBridges.SignTextCacheAccess) te
                : null;

        SignTextEntry entry = SIGN_POOL[deferredCount];
        entry.line0 = null;
        entry.line1 = null;
        entry.line2 = null;
        entry.line3 = null;
        boolean anyVisible = false;
        boolean hasFormatting = false;

        int limit = lineCount < 4 ? lineCount : 4;
        for (int k = 0; k < limit; k++) {
            IChatComponent comp = te.signText[k];
            if (comp == null) {
                continue;
            }
            String line;
            int halfW;
            if (cache != null) {
                line = cache.purefps$getCachedLine(k, comp, fontRenderer);
                if (line == null || line.isEmpty()) {
                    continue;
                }
                halfW = cache.purefps$getCachedHalfWidth(k);
            } else {
                List<IChatComponent> split = GuiUtilRenderComponents.splitText(comp, 90, fontRenderer, false, true);
                IChatComponent first = (split != null && !split.isEmpty()) ? split.get(0) : null;
                line = first != null ? first.getFormattedText() : "";
                if (line == null || line.isEmpty()) {
                    continue;
                }
                halfW = fontRenderer.getStringWidth(line) / 2;
            }

            anyVisible = true;
            if (!hasFormatting && line.indexOf(FORMAT_CHAR) >= 0) {
                hasFormatting = true;
            }
            switch (k) {
                case 0:
                    entry.line0 = line;
                    entry.halfW0 = halfW;
                    break;
                case 1:
                    entry.line1 = line;
                    entry.halfW1 = halfW;
                    break;
                case 2:
                    entry.line2 = line;
                    entry.halfW2 = halfW;
                    break;
                default:
                    entry.line3 = line;
                    entry.halfW3 = halfW;
                    break;
            }
        }

        if (!anyVisible) {
            entry.clear();
            return;
        }

        entry.x = x;
        entry.y = y;
        entry.z = z;
        entry.blockMeta = blockMeta;
        entry.standing = standing;
        entry.combinedLight = combinedLight;
        entry.hasFormatting = hasFormatting;
        if (hasFormatting) {
            FORMATTED_INDICES[formattedCount++] = deferredCount;
        }
        deferredCount++;
    }

    public static void flushBatch() {
        active = false;
        int count = deferredCount;
        if (count <= 0) {
            batchFontRenderer = null;
            return;
        }
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastFontRenderer) {
            batchFontRenderer = null;
            clearDeferredSigns();
            return;
        }
        FontRenderer fontRenderer = batchFontRenderer != null ? batchFontRenderer : resolveFontRenderer();
        if (fontRenderer == null) {
            batchFontRenderer = null;
            clearDeferredSigns();
            return;
        }

        float prevLightX = OpenGlHelper.lastBrightnessX;
        float prevLightY = OpenGlHelper.lastBrightnessY;
        boolean lightChanged = false;

        FastFontBatcher.flushIfPending();
        GlStateManager.depthMask(false);
        GlStateManager.disableLighting();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        FastFontBatcher.beginOuterBatch();
        try {
            // Passe 1 : tous les panneaux texte noir pur (insensibles à la lightmap -> 0 changement d'état)
            if (formattedCount < count) {
                for (int i = 0; i < count; i++) {
                    SignTextEntry e = SIGN_POOL[i];
                    if (!e.hasFormatting) {
                        emitSignEntry(fontRenderer, e);
                    }
                }
            }

            // Passe 2 : panneaux colorés regroupés par lumière combinée (1 seul flush sous Fullbright)
            int fmtCount = formattedCount;
            if (fmtCount > 0) {
                if (fmtCount > 1) {
                    // Tri par insertion sur les indices formatés (quasi-O(N) quand la lumière est homogène)
                    for (int i = 1; i < fmtCount; i++) {
                        int curIdx = FORMATTED_INDICES[i];
                        int curLight = SIGN_POOL[curIdx].combinedLight;
                        int j = i - 1;
                        while (j >= 0 && SIGN_POOL[FORMATTED_INDICES[j]].combinedLight > curLight) {
                            FORMATTED_INDICES[j + 1] = FORMATTED_INDICES[j];
                            j--;
                        }
                        FORMATTED_INDICES[j + 1] = curIdx;
                    }
                }
                int lastAppliedLight = Integer.MIN_VALUE;
                for (int i = 0; i < fmtCount; i++) {
                    SignTextEntry e = SIGN_POOL[FORMATTED_INDICES[i]];
                    if (e.combinedLight != lastAppliedLight) {
                        FastFontBatcher.flushIfPending();
                        int lx = e.combinedLight & 0xFFFF;
                        int ly = (e.combinedLight >>> 16) & 0xFFFF;
                        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, (float) lx, (float) ly);
                        lastAppliedLight = e.combinedLight;
                        lightChanged = true;
                    }
                    emitSignEntry(fontRenderer, e);
                }
            }
        } finally {
            FastFontBatcher.clearCpuBasis3D();
            FastFontBatcher.endOuterBatch();
            FastFontBatcher.flushIfPending();
            GlStateCache.unbindVertexArray();
            if (lightChanged) {
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevLightX, prevLightY);
            }
            GlStateManager.depthMask(true);
            GlStateManager.enableLighting();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            batchFontRenderer = null;
            clearDeferredSigns();
        }
    }

    private static void emitSignEntry(FontRenderer fontRenderer, SignTextEntry e) {
        float cos;
        float sin;
        float localY;
        float localZ;
        if (e.standing) {
            int idx = e.blockMeta & 15;
            cos = STANDING_COS[idx];
            sin = STANDING_SIN[idx];
            localY = STANDING_LOCAL_Y;
            localZ = STANDING_LOCAL_Z;
        } else {
            switch (e.blockMeta) {
                case 2:
                    cos = -1.0F;
                    sin = 0.0F;
                    break;
                case 4:
                    cos = 0.0F;
                    sin = -1.0F;
                    break;
                case 5:
                    cos = 0.0F;
                    sin = 1.0F;
                    break;
                default:
                    cos = 1.0F;
                    sin = 0.0F;
                    break;
            }
            localY = WALL_LOCAL_Y;
            localZ = WALL_LOCAL_Z;
        }

        float ox = (float) e.x + 0.5F + localZ * sin;
        float oy = (float) e.y + SIGN_Y_OFFSET + localY;
        float oz = (float) e.z + 0.5F + localZ * cos;

        float rx = TEXT_SCALE * cos;
        float rz = -TEXT_SCALE * sin;

        FastFontBatcher.setCpuBasis3D(ox, oy, oz, rx, 0.0F, rz, 0.0F, -TEXT_SCALE, 0.0F);

        if (e.line0 != null) {
            fontRenderer.drawString(e.line0, -e.halfW0, -20, 0);
        }
        if (e.line1 != null) {
            fontRenderer.drawString(e.line1, -e.halfW1, -10, 0);
        }
        if (e.line2 != null) {
            fontRenderer.drawString(e.line2, -e.halfW2, 0, 0);
        }
        if (e.line3 != null) {
            fontRenderer.drawString(e.line3, -e.halfW3, 10, 0);
        }
    }

    public static void cleanup() {
        active = false;
        currentLight = 0;
        batchFontRenderer = null;
        clearDeferredSigns();
        StaticSkullVbo.onWorldChange();
    }

    private static void clearDeferredSigns() {
        for (int i = 0; i < deferredCount; i++) {
            SIGN_POOL[i].clear();
        }
        deferredCount = 0;
        formattedCount = 0;
    }

    private static FontRenderer resolveFontRenderer() {
        TileEntityRendererDispatcher dispatcher = TileEntityRendererDispatcher.instance;
        if (dispatcher != null) {
            FontRenderer fr = dispatcher.getFontRenderer();
            if (fr != null) {
                return fr;
            }
        }
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null ? mc.fontRendererObj : null;
    }
}
