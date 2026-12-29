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
 * - Transforme les 4 lignes de chaque panneau via la base 3D CPU de {@link FastFontBatcher},
 *   fusionnant tous les panneaux noirs (et ceux partageant la même lumière colorée) en un minimum de draw calls.
 * - Met à jour la lightmap uniquement lorsqu'un panneau contient un code de formatage '§' ET que sa lumière diffère.
 */
public final class TileEntityBatcher {

    private static final int MAX_DEFERRED_SIGNS = 512;
    private static final float SIGN_SCALE = 0.6666667F;
    private static final float TEXT_SCALE = 0.015625F * SIGN_SCALE;
    private static final float SIGN_Y_OFFSET = 0.75F * SIGN_SCALE;
    private static final float STANDING_LOCAL_Y = 0.5F * SIGN_SCALE;
    private static final float STANDING_LOCAL_Z = 0.07F * SIGN_SCALE;
    private static final float WALL_LOCAL_Y = -0.3125F + 0.5F * SIGN_SCALE;
    private static final float WALL_LOCAL_Z = -0.4375F + 0.07F * SIGN_SCALE;
    private static final float DEG_TO_RAD = 0.017453292519943295F;
    private static final char FORMAT_CHAR = '\u00a7';

    private static final SignTextEntry[] SIGN_POOL = new SignTextEntry[MAX_DEFERRED_SIGNS];
    private static int deferredCount = 0;
    private static boolean active = false;
    private static int currentLight = 0;

    static {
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
        FontRenderer fontRenderer = resolveFontRenderer();
        if (fontRenderer == null) {
            return;
        }

        MixinBridges.SignTextCacheAccess cache = (te instanceof MixinBridges.SignTextCacheAccess)
                ? (MixinBridges.SignTextCacheAccess) te
                : null;

        SignTextEntry entry = SIGN_POOL[deferredCount];
        entry.clear();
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
        deferredCount++;
    }

    public static void flushBatch() {
        active = false;
        int count = deferredCount;
        if (count <= 0) {
            return;
        }
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastFontRenderer) {
            clearDeferredSigns();
            return;
        }
        FontRenderer fontRenderer = resolveFontRenderer();
        if (fontRenderer == null) {
            clearDeferredSigns();
            return;
        }

        float prevLightX = OpenGlHelper.lastBrightnessX;
        float prevLightY = OpenGlHelper.lastBrightnessY;
        int lastAppliedLight = -1;
        boolean lightChanged = false;

        FastFontBatcher.flushIfPending();
        GlStateManager.depthMask(false);
        GlStateManager.disableLighting();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        FastFontBatcher.beginOuterBatch();
        try {
            for (int i = 0; i < count; i++) {
                SignTextEntry e = SIGN_POOL[i];

                if (e.hasFormatting && e.combinedLight != lastAppliedLight) {
                    FastFontBatcher.flushIfPending();
                    int lx = e.combinedLight & 0xFFFF;
                    int ly = (e.combinedLight >>> 16) & 0xFFFF;
                    OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, (float) lx, (float) ly);
                    lastAppliedLight = e.combinedLight;
                    lightChanged = true;
                }

                float cos;
                float sin;
                float localY;
                float localZ;
                if (e.standing) {
                    float yawDeg = (float) (e.blockMeta * 360) / 16.0F;
                    float thetaRad = -yawDeg * DEG_TO_RAD;
                    cos = (float) Math.cos(thetaRad);
                    sin = (float) Math.sin(thetaRad);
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
            clearDeferredSigns();
        }
    }

    public static void cleanup() {
        active = false;
        currentLight = 0;
        clearDeferredSigns();
    }

    private static void clearDeferredSigns() {
        for (int i = 0; i < deferredCount; i++) {
            SIGN_POOL[i].clear();
        }
        deferredCount = 0;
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
