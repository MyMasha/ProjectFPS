package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.Scoreboard;
import org.lwjgl.opengl.GL11;

/**
 * Rendu 3D flottant du compte à rebours TNT (style Lunar Client) :
 * - Compatible Hypixel BedWars (52 ticks = 2.60s) et Vanilla / SkyWars (80 ticks = 4.00s).
 * - Interpolation fluide via partialTicks et dégradé vert -> jaune -> orange -> rouge.
 * - Réutilise le batcher VBO/VAO de fonds et la projection billboard de FastNametagRenderer + FastFontBatcher
 *   (supporte le mode différé beginBatch()/flushBatch() et le mode direct sans Tessellator client-array).
 */
public final class TntTimerRenderer {

    private static final double MAX_RENDER_DIST_SQ = 64.0D * 64.0D;
    private static final float LABEL_SCALE = 0.02666667F;

    // LUT pré-allouée "0.00s" .. "4.00s" (401 entrées) : 0 StringBuilder / 0 String par frame par TNT
    private static final String[] TIME_LUT = new String[401];
    static {
        for (int c = 0; c < TIME_LUT.length; c++) {
            int whole = c / 100;
            int rem = c % 100;
            TIME_LUT[c] = rem < 10 ? (whole + ".0" + rem + "s") : (whole + "." + rem + "s");
        }
    }

    private static final StringBuilder STRIP_SB = new StringBuilder(64);
    private static long lastScoreboardCheckMs = 0L;
    private static boolean cachedBedWarsServer = false;

    // File d'attente différée zéro-allocation des timers TNT
    private static final class TntEntry {
        String label;
        float ox;
        float oy;
        float oz;
        float viewY;
        float viewX;
        int halfW;
        int color;
        FontRenderer font;
    }

    private static final int INITIAL_QUEUE_CAPACITY = 32;
    private static TntEntry[] tntQueue = allocatePool(INITIAL_QUEUE_CAPACITY);
    private static int tntQueueCount = 0;
    private static boolean batchActive = false;
    private static final FastNametagRenderer.BillboardBasis BASIS = new FastNametagRenderer.BillboardBasis();

    private TntTimerRenderer() {
    }

    private static TntEntry[] allocatePool(int cap) {
        TntEntry[] arr = new TntEntry[cap];
        for (int i = 0; i < cap; i++) {
            arr[i] = new TntEntry();
        }
        return arr;
    }

    private static TntEntry acquireEntry() {
        if (tntQueueCount >= tntQueue.length) {
            int oldLen = tntQueue.length;
            TntEntry[] grown = new TntEntry[oldLen << 1];
            System.arraycopy(tntQueue, 0, grown, 0, oldLen);
            for (int i = oldLen; i < grown.length; i++) {
                grown[i] = new TntEntry();
            }
            tntQueue = grown;
        }
        return tntQueue[tntQueueCount++];
    }

    public static void beginBatch() {
        batchActive = true;
        clearQueued();
    }

    public static boolean isBatchActive() {
        return batchActive;
    }

    public static void clearBatch() {
        batchActive = false;
        clearQueued();
    }

    private static void clearQueued() {
        for (int i = 0; i < tntQueueCount; i++) {
            TntEntry e = tntQueue[i];
            e.label = null;
            e.font = null;
        }
        tntQueueCount = 0;
    }

    private static boolean isBedWars52(int fuseTicks, int ticksExisted, int fuseMode, boolean detectedBedWars) {
        return (fuseMode == 2)
                || (fuseMode == 0 && detectedBedWars && ((long) fuseTicks + (long) ticksExisted) >= 68L);
    }

    public static float computeRemainingSeconds(
            int fuseTicks,
            int ticksExisted,
            float partialTicks,
            int fuseMode,
            boolean detectedBedWars
    ) {
        float pt = Float.isFinite(partialTicks) ? partialTicks : 0.0F;
        float effectiveTicks = isBedWars52(fuseTicks, ticksExisted, fuseMode, detectedBedWars)
                ? ((float) (fuseTicks - 28) - pt)
                : ((float) fuseTicks - pt);
        return (!Float.isFinite(effectiveTicks) || effectiveTicks <= 0.0F) ? 0.0F : effectiveTicks / 20.0F;
    }

    public static float resolveMaxFuseSeconds(int fuseTicks, int ticksExisted, int fuseMode, boolean detectedBedWars) {
        return isBedWars52(fuseTicks, ticksExisted, fuseMode, detectedBedWars) ? 2.60F : 4.00F;
    }

    public static int computeFuseColor(float remainingSec, float maxSec, boolean dynamicColor) {
        if (!dynamicColor) {
            return 0xFFF4F6FA;
        }
        float ratio = (Float.isFinite(remainingSec) && Float.isFinite(maxSec) && maxSec > 0.01F)
                ? (remainingSec / maxSec)
                : 0.0F;
        if (ratio > 0.62F) {
            return 0xFF34D399; // Vert émeraude
        }
        if (ratio > 0.36F) {
            return 0xFFFBBF24; // Jaune ambré
        }
        if (ratio > 0.16F) {
            return 0xFFFB923C; // Orange vif
        }
        return 0xFFF87171; // Rouge critique
    }

    public static String formatSeconds(float seconds) {
        if (!Float.isFinite(seconds) || seconds <= 0.0F) {
            return TIME_LUT[0];
        }
        int centis = Math.max(0, Math.round(seconds * 100.0F));
        if (centis < TIME_LUT.length) {
            return TIME_LUT[centis];
        }
        int whole = centis / 100;
        int rem = centis % 100;
        StringBuilder sb = new StringBuilder(6);
        sb.append(whole).append('.');
        if (rem < 10) {
            sb.append('0');
        }
        sb.append(rem).append('s');
        return sb.toString();
    }

    public static void render(EntityTNTPrimed entity, double x, double y, double z, float partialTicks) {
        if (!PureFPSConfig.enabled || !MashFlags.tntTimerEnabled || entity == null) {
            return;
        }
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)
                || (x * x + y * y + z * z) > MAX_RENDER_DIST_SQ) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.fontRendererObj == null || mc.getRenderManager() == null) {
            return;
        }

        boolean bedWars = isBedWarsActive(mc);
        int fuseMode = MashFlags.tntTimerFuseMode;
        float remSec = computeRemainingSeconds(entity.fuse, entity.ticksExisted, partialTicks, fuseMode, bedWars);
        float maxSec = resolveMaxFuseSeconds(entity.fuse, entity.ticksExisted, fuseMode, bedWars);
        int color = computeFuseColor(remSec, maxSec, MashFlags.tntTimerDynamicColor);
        String label = formatSeconds(remSec);

        RenderManager rm = mc.getRenderManager();
        FontRenderer fr = mc.fontRendererObj;
        float ox = (float) x;
        float oy = (float) y + entity.height + 0.52F;
        float oz = (float) z;
        float viewY = rm.playerViewY;
        float viewX = rm.playerViewX;
        int halfW = fr.getStringWidth(label) >> 1;

        if (batchActive) {
            TntEntry entry = acquireEntry();
            entry.label = label;
            entry.ox = ox;
            entry.oy = oy;
            entry.oz = oz;
            entry.viewY = viewY;
            entry.viewX = viewX;
            entry.halfW = halfW;
            entry.color = color;
            entry.font = fr;
            return;
        }

        TntEntry entry = tntQueue[0];
        entry.label = label;
        entry.ox = ox;
        entry.oy = oy;
        entry.oz = oz;
        entry.viewY = viewY;
        entry.viewX = viewX;
        entry.halfW = halfW;
        entry.color = color;
        entry.font = fr;
        try {
            flushRange(0, 1);
        } finally {
            entry.label = null;
            entry.font = null;
        }
    }

    public static void flushBatch() {
        int count = tntQueueCount;
        batchActive = false;
        if (count <= 0) {
            tntQueueCount = 0;
            return;
        }
        try {
            int start = 0;
            while (start < count) {
                TntEntry first = tntQueue[start];
                int end = start + 1;
                while (end < count) {
                    TntEntry next = tntQueue[end];
                    if (next.font != first.font || next.viewY != first.viewY || next.viewX != first.viewX) {
                        break;
                    }
                    end++;
                }
                flushRange(start, end);
                start = end;
            }
        } finally {
            clearQueued();
        }
    }

    private static void flushRange(int start, int end) {
        if (start >= end) {
            return;
        }
        TntEntry first = tntQueue[start];
        FontRenderer fr = first.font;
        if (fr == null) {
            return;
        }
        float viewY = Float.isFinite(first.viewY) ? first.viewY : 0.0F;
        float viewX = Float.isFinite(first.viewX) ? first.viewX : 0.0F;
        boolean useCpuTransform = PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer;

        BASIS.update(viewY, viewX, LABEL_SCALE);

        FastFontBatcher.flushIfPending();

        GlStateManager.pushMatrix();
        try {
            GL11.glNormal3f(0.0F, 1.0F, 0.0F);
            GlStateManager.rotate(-viewY, 0.0F, 1.0F, 0.0F);
            GlStateManager.rotate(viewX, 1.0F, 0.0F, 0.0F);
            GlStateManager.scale(-LABEL_SCALE, -LABEL_SCALE, LABEL_SCALE);

            GlStateManager.disableLighting();
            GlStateManager.enableAlpha();
            GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
            GlStateManager.depthMask(false);
            GlStateManager.disableDepth();
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(
                    GL11.GL_SRC_ALPHA,
                    GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ONE,
                    GL11.GL_ONE_MINUS_SRC_ALPHA
            );

            // Passe 1 : tous les fonds sombres en 1 seul draw VBO/VAO
            GlStateManager.disableTexture2D();
            try {
                for (int i = start; i < end; i++) {
                    TntEntry e = tntQueue[i];
                    float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                    float ly = BASIS.projectY(e.ox, e.oy, e.oz);
                    float lz = BASIS.projectZ(e.ox, e.oy, e.oz);
                    FastNametagRenderer.appendBgQuad(
                            lx - e.halfW - 3.0F,
                            ly - 2.0F,
                            lx + e.halfW + 3.0F,
                            ly + 9.0F,
                            lz,
                            8, 10, 16, 140
                    );
                }
                FastNametagRenderer.flushBgBatch();
            } finally {
                GlStateManager.enableTexture2D();
            }

            // Passe 2 : halo visible à travers les blocs (depth off, 1 seul batch texte)
            drawTextPass(fr, start, end, false, useCpuTransform);

            // Passe 3 : texte net avec ombre et test de profondeur actif (depthMask false évite Z-fighting ombre/texte)
            FastFontBatcher.flushIfPending();
            GlStateManager.enableDepth();
            GlStateManager.depthMask(false);
            drawTextPass(fr, start, end, true, useCpuTransform);
        } finally {
            FastFontBatcher.clearCpuTransform();
            FastFontBatcher.flushIfPending();
            GlStateCache.unbindVertexArray();
            GlStateManager.enableTexture2D();
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.enableLighting();
            GlStateManager.disableBlend();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    private static void drawTextPass(
            FontRenderer fr,
            int start,
            int end,
            boolean withShadow,
            boolean useCpuTransform
    ) {
        if (useCpuTransform) {
            FastFontBatcher.beginOuterBatch();
            try {
                for (int i = start; i < end; i++) {
                    TntEntry e = tntQueue[i];
                    float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                    float ly = BASIS.projectY(e.ox, e.oy, e.oz);
                    float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + FastNametagRenderer.TEXT_Z_OFFSET;
                    FastFontBatcher.setCpuTransform(lx, ly, lz, 1.0F);
                    if (withShadow) {
                        fr.drawStringWithShadow(e.label, -e.halfW, 0.0F, e.color);
                    } else {
                        fr.drawString(e.label, -e.halfW, 0, (e.color & 0x00FFFFFF) | 0x66000000);
                    }
                }
            } finally {
                FastFontBatcher.clearCpuTransform();
                FastFontBatcher.endOuterBatch();
                FastFontBatcher.flushIfPending();
            }
        } else {
            for (int i = start; i < end; i++) {
                TntEntry e = tntQueue[i];
                float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                float ly = BASIS.projectY(e.ox, e.oy, e.oz);
                float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + FastNametagRenderer.TEXT_Z_OFFSET;
                GlStateManager.pushMatrix();
                try {
                    GlStateManager.translate(lx, ly, lz);
                    if (withShadow) {
                        fr.drawStringWithShadow(e.label, -e.halfW, 0.0F, e.color);
                    } else {
                        fr.drawString(e.label, -e.halfW, 0, (e.color & 0x00FFFFFF) | 0x66000000);
                    }
                    FastFontBatcher.flushIfPending();
                } finally {
                    GlStateManager.popMatrix();
                }
            }
        }
    }

    private static boolean isBedWarsActive(Minecraft mc) {
        long now = System.currentTimeMillis();
        if (now >= lastScoreboardCheckMs && now - lastScoreboardCheckMs < 1000L) {
            return cachedBedWarsServer;
        }
        lastScoreboardCheckMs = now;
        cachedBedWarsServer = false;
        if (mc.theWorld == null) {
            return false;
        }
        Scoreboard sb = mc.theWorld.getScoreboard();
        if (sb == null) {
            return false;
        }
        ScoreObjective sidebar = sb.getObjectiveInDisplaySlot(1);
        if (sidebar == null || sidebar.getDisplayName() == null) {
            return false;
        }
        String clean = stripFormattingFast(sidebar.getDisplayName());
        cachedBedWarsServer = clean.contains("BED WARS") || clean.contains("BEDWARS");
        return cachedBedWarsServer;
    }

    private static String stripFormattingFast(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        STRIP_SB.setLength(0);
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '\u00a7' && i + 1 < len) {
                i++;
                continue;
            }
            STRIP_SB.append(Character.toUpperCase(c));
        }
        return STRIP_SB.toString();
    }
}
