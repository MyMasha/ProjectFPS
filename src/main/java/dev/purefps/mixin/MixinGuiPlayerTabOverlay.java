package dev.purefps.mixin;

import com.google.common.collect.Ordering;
import com.mojang.authlib.GameProfile;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.FastScoreboardRenderer;
import dev.purefps.core.MenuUnloadManager;
import dev.purefps.core.RealPingEstimator;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiPlayerTabOverlay;
import net.minecraft.client.network.NetHandlerPlayClient;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.player.EnumPlayerModelParts;
import net.minecraft.scoreboard.IScoreObjectiveCriteria;
import net.minecraft.scoreboard.Score;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;
import net.minecraft.world.WorldSettings;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/**
 * Module Tab List Pro (vis_tab_list) + Cache 10 Hz + Rendu strict en 3 passes :
 * - P1 : 1 seul Tessellator POSITION_COLOR pour header + cadre + 80 slots + footer (AVANT les têtes).
 * - P2 : têtes (skin + hat, upsideDown Dinnerbone/Grumm) + objectifs HEARTS + drawPing icônes (z = 100.0F).
 * - P3 : 1 seul outer batch FastFontBatcher pour tous les textes (header, 80 noms, scores, pings numériques, footer).
 * - Table UUID O(1) reconstruite 1x/100 ms ne conservant que boolean[] upsideDown / wearingHat (0 fuite EntityPlayer).
 */
@Mixin(GuiPlayerTabOverlay.class)
public abstract class MixinGuiPlayerTabOverlay extends Gui implements MenuUnloadManager.TablistCacheTarget {

    @Shadow
    @Final
    private static Ordering<NetworkPlayerInfo> field_175252_a;

    @Shadow
    @Final
    private Minecraft mc;

    @Shadow
    private IChatComponent footer;

    @Shadow
    private IChatComponent header;

    @Shadow
    public abstract String getPlayerName(NetworkPlayerInfo networkPlayerInfoIn);

    @Shadow
    protected abstract void drawPing(int p_175245_1_, int p_175245_2_, int p_175245_3_, NetworkPlayerInfo networkPlayerInfoIn);

    @Shadow
    private void drawScoreboardValues(
            ScoreObjective p_175247_1_,
            int p_175247_2_,
            String p_175247_3_,
            int p_175247_4_,
            int p_175247_5_,
            NetworkPlayerInfo p_175247_6_
    ) {
        throw new AssertionError();
    }

    @Unique
    private static final int PUREFPS_MAX_SLOTS = 80;
    @Unique
    private static final long PUREFPS_CACHE_TTL_NS = 100_000_000L; // 10 Hz (100 ms)
    @Unique
    private static final int PUREFPS_BG_FRAME = 0x80000000; // -2147483648
    @Unique
    private static final int PUREFPS_BG_SLOT = 0x20FFFFFF;  // 553648127
    @Unique
    private static final String[] PUREFPS_PING_LUT = purefps$buildPingLut();
    @Unique
    private static final String PUREFPS_YELLOW = EnumChatFormatting.YELLOW.toString();
    @Unique
    private static final String PUREFPS_ITALIC = EnumChatFormatting.ITALIC.toString();

    // Cache statique 10 Hz (nettoyé par purefps$clearCache())
    @Unique
    private static boolean purefps$cacheValid = false;
    @Unique
    private static long purefps$cacheTimestampNs = 0L;
    @Unique
    private static int purefps$cachedWidth = -1;
    @Unique
    private static int purefps$cachedInfoSize = -1;
    @Unique
    private static int purefps$cachedScoreboardRev = -1;
    @Unique
    private static boolean purefps$cachedDrawHeads = false;
    @Unique
    private static boolean purefps$cachedNickEnabled = false;
    @Unique
    private static String purefps$cachedNickReplacement = null;
    @Unique
    private static boolean purefps$cachedHasWorld = false;
    @Unique
    private static boolean purefps$cachedHasScoreboard = false;
    @Unique
    private static boolean purefps$cachedHasObjective = false;
    @Unique
    private static boolean purefps$cachedHasHeader = false;
    @Unique
    private static boolean purefps$cachedHasFooter = false;
    @Unique
    private static boolean purefps$cachedShowHeader = true;
    @Unique
    private static boolean purefps$cachedShowFooter = true;
    @Unique
    private static boolean purefps$cachedTabPingNumbers = true;
    @Unique
    private static boolean purefps$cachedUnicodeFlag = false;
    @Unique
    private static WeakReference<World> purefps$cachedWorldRef = null;
    @Unique
    private static WeakReference<Scoreboard> purefps$cachedScoreboardRef = null;
    @Unique
    private static WeakReference<ScoreObjective> purefps$cachedObjectiveRef = null;
    @Unique
    private static WeakReference<IChatComponent> purefps$cachedHeaderRef = null;
    @Unique
    private static WeakReference<IChatComponent> purefps$cachedFooterRef = null;
    @Unique
    private static WeakReference<FontRenderer> purefps$cachedFontRef = null;

    @Unique
    private static int purefps$cachedCount = 0;
    @Unique
    private static int purefps$cachedRows = 0;
    @Unique
    private static int purefps$cachedCols = 1;
    @Unique
    private static int purefps$cachedMaxNameWidth = 0;
    @Unique
    private static int purefps$cachedScoreColWidth = 0;
    @Unique
    private static boolean purefps$cachedIsHearts = false;
    @Unique
    private static int purefps$cachedSlotWidth = 0;
    @Unique
    private static int purefps$cachedStartX = 0;
    @Unique
    private static int purefps$cachedPanelWidth = 0;

    @Unique
    private static final NetworkPlayerInfo[] PUREFPS_INFOS = new NetworkPlayerInfo[PUREFPS_MAX_SLOTS];
    @Unique
    private static final String[] PUREFPS_NAMES = new String[PUREFPS_MAX_SLOTS];
    @Unique
    private static final boolean[] PUREFPS_SPECTATOR = new boolean[PUREFPS_MAX_SLOTS];
    @Unique
    private static final boolean[] PUREFPS_UPSIDE_DOWN = new boolean[PUREFPS_MAX_SLOTS];
    @Unique
    private static final boolean[] PUREFPS_WEARING_HAT = new boolean[PUREFPS_MAX_SLOTS];
    @Unique
    private static final String[] PUREFPS_SCORE_TEXTS = new String[PUREFPS_MAX_SLOTS];
    @Unique
    private static final int[] PUREFPS_SCORE_WIDTHS = new int[PUREFPS_MAX_SLOTS];

    @Unique
    private static String[] purefps$headerLines = null;
    @Unique
    private static int[] purefps$headerWidths = null;
    @Unique
    private static String[] purefps$footerLines = null;
    @Unique
    private static int[] purefps$footerWidths = null;

    // Map temporaire réutilisée uniquement pendant la reconstruction (vidée immédiatement en finally -> 0 fuite EntityPlayer)
    @Unique
    private static final HashMap<UUID, EntityPlayer> PUREFPS_TEMP_UUID_MAP = new HashMap<UUID, EntityPlayer>(64);

    // Pings numériques différés de P2 vers P3 (dessinés dans l'outer batch FastFontBatcher à z=100.0F)
    @Unique
    private static int purefps$deferredPingCount = 0;
    @Unique
    private static final String[] PUREFPS_PING_TEXTS = new String[PUREFPS_MAX_SLOTS];
    @Unique
    private static final float[] PUREFPS_PING_X = new float[PUREFPS_MAX_SLOTS];
    @Unique
    private static final float[] PUREFPS_PING_Y = new float[PUREFPS_MAX_SLOTS];
    @Unique
    private static final int[] PUREFPS_PING_COLORS = new int[PUREFPS_MAX_SLOTS];

    @Unique
    private boolean purefps$tabBatchActive = false;
    @Unique
    private boolean purefps$deferNumericPingInP2 = false;

    @Unique
    private static String[] purefps$buildPingLut() {
        String[] lut = new String[1000];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = Integer.toString(i);
        }
        return lut;
    }

    @Unique
    private static void purefps$clearCache() {
        purefps$cacheValid = false;
        purefps$cacheTimestampNs = 0L;
        purefps$cachedWidth = -1;
        purefps$cachedInfoSize = -1;
        purefps$cachedScoreboardRev = -1;
        purefps$cachedDrawHeads = false;
        purefps$cachedNickEnabled = false;
        purefps$cachedNickReplacement = null;
        purefps$cachedHasWorld = false;
        purefps$cachedHasScoreboard = false;
        purefps$cachedHasObjective = false;
        purefps$cachedHasHeader = false;
        purefps$cachedHasFooter = false;
        purefps$cachedShowHeader = true;
        purefps$cachedShowFooter = true;
        purefps$cachedTabPingNumbers = true;
        purefps$cachedUnicodeFlag = false;
        purefps$cachedWorldRef = null;
        purefps$cachedScoreboardRef = null;
        purefps$cachedObjectiveRef = null;
        purefps$cachedHeaderRef = null;
        purefps$cachedFooterRef = null;
        purefps$cachedFontRef = null;
        purefps$cachedCount = 0;
        purefps$cachedRows = 0;
        purefps$cachedCols = 1;
        purefps$cachedMaxNameWidth = 0;
        purefps$cachedScoreColWidth = 0;
        purefps$cachedIsHearts = false;
        purefps$cachedSlotWidth = 0;
        purefps$cachedStartX = 0;
        purefps$cachedPanelWidth = 0;
        purefps$headerLines = null;
        purefps$headerWidths = null;
        purefps$footerLines = null;
        purefps$footerWidths = null;
        purefps$deferredPingCount = 0;
        Arrays.fill(PUREFPS_INFOS, null);
        Arrays.fill(PUREFPS_NAMES, null);
        Arrays.fill(PUREFPS_SPECTATOR, false);
        Arrays.fill(PUREFPS_UPSIDE_DOWN, false);
        Arrays.fill(PUREFPS_WEARING_HAT, false);
        Arrays.fill(PUREFPS_SCORE_TEXTS, null);
        Arrays.fill(PUREFPS_SCORE_WIDTHS, 0);
        Arrays.fill(PUREFPS_PING_TEXTS, null);
        PUREFPS_TEMP_UUID_MAP.clear();
    }

    @Override
    public void purefps$invalidateTabCache() {
        purefps$clearCache();
    }

    @Inject(method = "updatePlayerList", at = @At("HEAD"))
    private void purefps$clearTabCacheOnClose(boolean visible, CallbackInfo ci) {
        if (!visible) {
            purefps$clearCache();
        }
    }

    @Inject(method = "resetFooterHeader", at = @At("HEAD"))
    private void purefps$clearTabCacheOnResetHeader(CallbackInfo ci) {
        purefps$clearCache();
    }

    @Unique
    private static boolean purefps$matchesWeak(WeakReference<?> ref, boolean expectedNonNull, Object current) {
        if (!expectedNonNull) {
            return current == null;
        }
        return current != null && ref != null && ref.get() == current;
    }

    @Unique
    private static void purefps$putColoredRect(WorldRenderer wr, int left, int top, int right, int bottom, int argb) {
        int a = (argb >>> 24) & 255;
        int r = (argb >>> 16) & 255;
        int g = (argb >>> 8) & 255;
        int b = argb & 255;
        wr.pos((double) left, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) right, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) right, (double) top, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) left, (double) top, 0.0D).color(r, g, b, a).endVertex();
    }

    @Inject(method = "renderPlayerlist", at = @At("HEAD"), cancellable = true)
    private void purefps$renderPlayerlistCached3Pass(
            int width,
            Scoreboard scoreboardIn,
            ScoreObjective scoreObjectiveIn,
            CallbackInfo ci
    ) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        ci.cancel();

        if (this.mc == null || this.mc.thePlayer == null || this.mc.thePlayer.sendQueue == null || this.mc.fontRendererObj == null) {
            return;
        }
        FontRenderer font = this.mc.fontRendererObj;
        NetHandlerPlayClient sendQueue = this.mc.thePlayer.sendQueue;
        Collection<NetworkPlayerInfo> infoMap = sendQueue.getPlayerInfoMap();
        int infoSize = infoMap != null ? infoMap.size() : 0;

        boolean drawHeads = this.mc.isIntegratedServerRunning()
                || (this.mc.getNetHandler() != null
                && this.mc.getNetHandler().getNetworkManager() != null
                && this.mc.getNetHandler().getNetworkManager().getIsencrypted());

        int sbRev = FastScoreboardRenderer.getRevisionForTest();
        boolean nickOn = MashFlags.nickHiderEnabled;
        String nickName = nickOn ? MashFlags.nickReplacement : null;
        boolean showHeader = MashFlags.tabShowHeader;
        boolean showFooter = MashFlags.tabShowFooter;
        boolean tabPingNumbers = MashFlags.tabPingNumbers;
        boolean unicodeFlag = font.getUnicodeFlag();
        World world = this.mc.theWorld;
        long nowNs = System.nanoTime();

        boolean cacheHit = purefps$cacheValid
                && (nowNs - purefps$cacheTimestampNs >= 0L)
                && (nowNs - purefps$cacheTimestampNs < PUREFPS_CACHE_TTL_NS)
                && width == purefps$cachedWidth
                && infoSize == purefps$cachedInfoSize
                && sbRev == purefps$cachedScoreboardRev
                && drawHeads == purefps$cachedDrawHeads
                && nickOn == purefps$cachedNickEnabled
                && showHeader == purefps$cachedShowHeader
                && showFooter == purefps$cachedShowFooter
                && tabPingNumbers == purefps$cachedTabPingNumbers
                && unicodeFlag == purefps$cachedUnicodeFlag
                && Objects.equals(nickName, purefps$cachedNickReplacement)
                && purefps$matchesWeak(purefps$cachedWorldRef, purefps$cachedHasWorld, world)
                && purefps$matchesWeak(purefps$cachedScoreboardRef, purefps$cachedHasScoreboard, scoreboardIn)
                && purefps$matchesWeak(purefps$cachedObjectiveRef, purefps$cachedHasObjective, scoreObjectiveIn)
                && purefps$matchesWeak(purefps$cachedHeaderRef, purefps$cachedHasHeader, showHeader ? this.header : null)
                && purefps$matchesWeak(purefps$cachedFooterRef, purefps$cachedHasFooter, showFooter ? this.footer : null)
                && purefps$matchesWeak(purefps$cachedFontRef, true, font);

        if (!cacheHit) {
            this.purefps$rebuildTabCache(width, scoreboardIn, scoreObjectiveIn, infoMap, infoSize, drawHeads, sbRev, nickOn, nickName, showHeader, showFooter, tabPingNumbers, unicodeFlag, world, font, nowNs);
        }

        int count = purefps$cachedCount;
        if (count <= 0) {
            return;
        }

        int rows = purefps$cachedRows;
        int cols = purefps$cachedCols;
        int slotWidth = purefps$cachedSlotWidth;
        int startX = purefps$cachedStartX;
        int panelWidth = purefps$cachedPanelWidth;
        int maxNameWidth = purefps$cachedMaxNameWidth;
        int scoreColWidth = purefps$cachedScoreColWidth;
        boolean isHearts = purefps$cachedIsHearts;
        String[] hLines = purefps$headerLines;
        int[] hWidths = purefps$headerWidths;
        String[] fLines = purefps$footerLines;
        int[] fWidths = purefps$footerWidths;
        int fontH = font.FONT_HEIGHT;

        int panelLeft = width / 2 - panelWidth / 2 - 1;
        int panelRight = width / 2 + panelWidth / 2 + 1;
        int y = 10;
        int headerBgTop = y - 1;
        int headerTextStartY = y;
        int headerBgBottom = headerTextStartY;
        if (hLines != null && hLines.length > 0) {
            headerBgBottom = headerTextStartY + hLines.length * fontH;
            y = headerBgBottom + 1;
        }
        int mainBgTop = y - 1;
        int slotsStartY = y;
        int mainBgBottom = slotsStartY + rows * 9;
        int footerBgTop = mainBgBottom;
        int footerTextStartY = footerBgTop + 1;
        int footerBgBottom = (fLines != null && fLines.length > 0) ? (footerTextStartY + fLines.length * fontH) : footerTextStartY;

        // PASS 1 : 1 seul Tessellator POSITION_COLOR pour header + cadre + 80 slots + footer (AVANT les têtes)
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        GlStateManager.enableBlend();
        GlStateManager.disableTexture2D();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            if (hLines != null && hLines.length > 0) {
                purefps$putColoredRect(wr, panelLeft, headerBgTop, panelRight, headerBgBottom, PUREFPS_BG_FRAME);
            }
            purefps$putColoredRect(wr, panelLeft, mainBgTop, panelRight, mainBgBottom, PUREFPS_BG_FRAME);
            for (int i = 0; i < count; i++) {
                int col = i / rows;
                int row = i % rows;
                int slotX = startX + col * slotWidth + col * 5;
                int slotY = slotsStartY + row * 9;
                purefps$putColoredRect(wr, slotX, slotY, slotX + slotWidth, slotY + 8, PUREFPS_BG_SLOT);
            }
            if (fLines != null && fLines.length > 0) {
                purefps$putColoredRect(wr, panelLeft, footerBgTop, panelRight, footerBgBottom, PUREFPS_BG_FRAME);
            }
            tessellator.draw();
        } finally {
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }

        // PASS 2 : têtes + HEARTS + drawPing (conserve z = 100.0F)
        boolean useBatch = PureFPSConfig.fastFontRenderer;
        purefps$deferredPingCount = 0;
        this.purefps$deferNumericPingInP2 = MashFlags.tabPingNumbers;
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.enableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        try {
            for (int i = 0; i < count; i++) {
                NetworkPlayerInfo info = PUREFPS_INFOS[i];
                if (info == null) {
                    continue;
                }
                int col = i / rows;
                int row = i % rows;
                int slotX = startX + col * slotWidth + col * 5;
                int slotY = slotsStartY + row * 9;
                int textX = slotX;

                if (drawHeads) {
                    GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                    this.mc.getTextureManager().bindTexture(info.getLocationSkin());
                    boolean up = PUREFPS_UPSIDE_DOWN[i];
                    int v = 8 + (up ? 8 : 0);
                    int vH = up ? -8 : 8;
                    Gui.drawScaledCustomSizeModalRect(textX, slotY, 8.0F, (float) v, 8, vH, 8, 8, 64.0F, 64.0F);
                    if (PUREFPS_WEARING_HAT[i]) {
                        Gui.drawScaledCustomSizeModalRect(textX, slotY, 40.0F, (float) v, 8, vH, 8, 8, 64.0F, 64.0F);
                    }
                    textX += 9;
                }

                if (scoreObjectiveIn != null && isHearts && !PUREFPS_SPECTATOR[i]) {
                    int sx0 = textX + maxNameWidth + 1;
                    int sx1 = sx0 + scoreColWidth;
                    if (sx1 - sx0 > 5) {
                        GameProfile gp = info.getGameProfile();
                        if (gp != null) {
                            this.drawScoreboardValues(scoreObjectiveIn, slotY, gp.getName(), sx0, sx1, info);
                        }
                    }
                }

                this.drawPing(slotWidth, textX - (drawHeads ? 9 : 0), slotY, info);
            }
        } finally {
            this.purefps$deferNumericPingInP2 = false;
        }

        // PASS 3 : 1 seul outer batch FastFontBatcher pour tous les textes
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.enableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.enableTexture2D();
        if (useBatch) {
            FastFontBatcher.beginOuterBatch();
            this.purefps$tabBatchActive = true;
        }
        try {
            if (hLines != null) {
                int ly = headerTextStartY;
                for (int i = 0; i < hLines.length; i++) {
                    String line = hLines[i];
                    if (line != null) {
                        font.drawStringWithShadow(line, (float) (width / 2 - hWidths[i] / 2), (float) ly, -1);
                    }
                    ly += fontH;
                }
            }

            int headPad = drawHeads ? 9 : 0;
            for (int i = 0; i < count; i++) {
                int col = i / rows;
                int row = i % rows;
                int slotX = startX + col * slotWidth + col * 5;
                int slotY = slotsStartY + row * 9;
                int textX = slotX + headPad;
                boolean isSpectator = PUREFPS_SPECTATOR[i];
                String name = PUREFPS_NAMES[i];
                if (name != null) {
                    font.drawStringWithShadow(name, (float) textX, (float) slotY, isSpectator ? -1862270977 : -1);
                }
                if (scoreObjectiveIn != null && !isHearts && !isSpectator) {
                    int sx0 = textX + maxNameWidth + 1;
                    int sx1 = sx0 + scoreColWidth;
                    if (sx1 - sx0 > 5) {
                        String scoreStr = PUREFPS_SCORE_TEXTS[i];
                        if (scoreStr != null) {
                            font.drawStringWithShadow(scoreStr, (float) (sx1 - PUREFPS_SCORE_WIDTHS[i]), (float) slotY, 0xFFFFFF);
                        }
                    }
                }
            }

            int pingCount = purefps$deferredPingCount;
            if (pingCount > 0) {
                for (int i = 0; i < pingCount; i++) {
                    String txt = PUREFPS_PING_TEXTS[i];
                    PUREFPS_PING_TEXTS[i] = null;
                    if (txt == null) {
                        continue;
                    }
                    float px = PUREFPS_PING_X[i];
                    float py = PUREFPS_PING_Y[i];
                    int pColor = PUREFPS_PING_COLORS[i];
                    if (useBatch && this.purefps$tabBatchActive) {
                        FastFontBatcher.setCpuTransform(px, py, 100.0F, 0.72F);
                        try {
                            font.drawStringWithShadow(txt, 0.0F, 0.0F, pColor);
                        } finally {
                            FastFontBatcher.clearCpuTransform();
                        }
                    } else {
                        GlStateManager.pushMatrix();
                        try {
                            GlStateManager.translate(px, py, 100.0F);
                            GlStateManager.scale(0.72F, 0.72F, 1.0F);
                            font.drawStringWithShadow(txt, 0.0F, 0.0F, pColor);
                        } finally {
                            GlStateManager.popMatrix();
                            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                        }
                    }
                }
            }

            if (fLines != null) {
                int ly = footerTextStartY;
                for (int i = 0; i < fLines.length; i++) {
                    String line = fLines[i];
                    if (line != null) {
                        font.drawStringWithShadow(line, (float) (width / 2 - fWidths[i] / 2), (float) ly, -1);
                    }
                    ly += fontH;
                }
            }
        } finally {
            purefps$deferredPingCount = 0;
            try {
                if (useBatch && this.purefps$tabBatchActive) {
                    this.purefps$tabBatchActive = false;
                    GlStateManager.enableAlpha();
                    GlStateManager.enableBlend();
                    GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
                    GlStateManager.enableTexture2D();
                    GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                    FastFontBatcher.endOuterBatch();
                }
            } finally {
                GlStateManager.disableBlend();
                GlStateManager.enableAlpha();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            }
        }
    }

    @Unique
    private void purefps$rebuildTabCache(
            int width,
            Scoreboard scoreboardIn,
            ScoreObjective scoreObjectiveIn,
            Collection<NetworkPlayerInfo> infoMap,
            int infoSize,
            boolean drawHeads,
            int sbRev,
            boolean nickOn,
            String nickName,
            boolean showHeader,
            boolean showFooter,
            boolean tabPingNumbers,
            boolean unicodeFlag,
            World world,
            FontRenderer font,
            long nowNs
    ) {
        IChatComponent effectiveHeader = showHeader ? this.header : null;
        IChatComponent effectiveFooter = showFooter ? this.footer : null;

        purefps$cacheTimestampNs = nowNs;
        purefps$cachedWidth = width;
        purefps$cachedInfoSize = infoSize;
        purefps$cachedScoreboardRev = sbRev;
        purefps$cachedDrawHeads = drawHeads;
        purefps$cachedNickEnabled = nickOn;
        purefps$cachedNickReplacement = nickName;
        purefps$cachedShowHeader = showHeader;
        purefps$cachedShowFooter = showFooter;
        purefps$cachedTabPingNumbers = tabPingNumbers;
        purefps$cachedUnicodeFlag = unicodeFlag;
        purefps$cachedHasWorld = (world != null);
        purefps$cachedHasScoreboard = (scoreboardIn != null);
        purefps$cachedHasObjective = (scoreObjectiveIn != null);
        purefps$cachedHasHeader = (effectiveHeader != null);
        purefps$cachedHasFooter = (effectiveFooter != null);
        purefps$cachedWorldRef = (world != null) ? new WeakReference<World>(world) : null;
        purefps$cachedScoreboardRef = (scoreboardIn != null) ? new WeakReference<Scoreboard>(scoreboardIn) : null;
        purefps$cachedObjectiveRef = (scoreObjectiveIn != null) ? new WeakReference<ScoreObjective>(scoreObjectiveIn) : null;
        purefps$cachedHeaderRef = (effectiveHeader != null) ? new WeakReference<IChatComponent>(effectiveHeader) : null;
        purefps$cachedFooterRef = (effectiveFooter != null) ? new WeakReference<IChatComponent>(effectiveFooter) : null;
        purefps$cachedFontRef = new WeakReference<FontRenderer>(font);

        if (infoMap == null || infoMap.isEmpty()) {
            Arrays.fill(PUREFPS_INFOS, null);
            Arrays.fill(PUREFPS_NAMES, null);
            Arrays.fill(PUREFPS_SCORE_TEXTS, null);
            purefps$cachedCount = 0;
            purefps$headerLines = null;
            purefps$headerWidths = null;
            purefps$footerLines = null;
            purefps$footerWidths = null;
            purefps$cacheValid = true;
            return;
        }

        List<NetworkPlayerInfo> sorted = field_175252_a.sortedCopy(infoMap);
        int count = Math.min(sorted.size(), PUREFPS_MAX_SLOTS);
        boolean isHearts = scoreObjectiveIn != null
                && scoreObjectiveIn.getRenderType() == IScoreObjectiveCriteria.EnumRenderType.HEARTS;

        int maxNameWidth = 0;
        int maxScoreWidth = 0;

        PUREFPS_TEMP_UUID_MAP.clear();
        try {
            if (drawHeads && world != null && world.playerEntities != null) {
                List<EntityPlayer> players = world.playerEntities;
                for (int i = 0, n = players.size(); i < n; i++) {
                    EntityPlayer p = players.get(i);
                    if (p != null) {
                        UUID id = p.getUniqueID();
                        if (id != null) {
                            PUREFPS_TEMP_UUID_MAP.put(id, p);
                        }
                    }
                }
            }

            for (int i = 0; i < count; i++) {
                NetworkPlayerInfo info = sorted.get(i);
                PUREFPS_INFOS[i] = info;
                if (info == null) {
                    PUREFPS_NAMES[i] = "";
                    PUREFPS_SPECTATOR[i] = false;
                    PUREFPS_UPSIDE_DOWN[i] = false;
                    PUREFPS_WEARING_HAT[i] = false;
                    PUREFPS_SCORE_TEXTS[i] = null;
                    PUREFPS_SCORE_WIDTHS[i] = 0;
                    continue;
                }

                String rawName = this.getPlayerName(info);
                if (rawName == null) {
                    rawName = "";
                }
                int nameW = font.getStringWidth(rawName);
                if (nameW > maxNameWidth) {
                    maxNameWidth = nameW;
                }
                boolean isSpectator = info.getGameType() == WorldSettings.GameType.SPECTATOR;
                PUREFPS_SPECTATOR[i] = isSpectator;
                PUREFPS_NAMES[i] = isSpectator ? (PUREFPS_ITALIC + rawName) : rawName;

                GameProfile profile = info.getGameProfile();
                if (scoreObjectiveIn != null && !isHearts && scoreboardIn != null && profile != null) {
                    Score sc = scoreboardIn.getValueFromObjective(profile.getName(), scoreObjectiveIn);
                    int pts = sc != null ? sc.getScorePoints() : 0;
                    String scoreStr = PUREFPS_YELLOW + pts;
                    int rawScoreW = font.getStringWidth(" " + pts);
                    if (rawScoreW > maxScoreWidth) {
                        maxScoreWidth = rawScoreW;
                    }
                    PUREFPS_SCORE_TEXTS[i] = scoreStr;
                    PUREFPS_SCORE_WIDTHS[i] = font.getStringWidth(scoreStr);
                } else {
                    PUREFPS_SCORE_TEXTS[i] = null;
                    PUREFPS_SCORE_WIDTHS[i] = 0;
                }

                if (drawHeads && profile != null) {
                    UUID id = profile.getId();
                    EntityPlayer ep = id != null ? PUREFPS_TEMP_UUID_MAP.get(id) : null;
                    String profName = profile.getName();
                    boolean upsideDown = ep != null
                            && ep.isWearing(EnumPlayerModelParts.CAPE)
                            && ("Dinnerbone".equals(profName) || "Grumm".equals(profName));
                    boolean wearingHat = ep != null && ep.isWearing(EnumPlayerModelParts.HAT);
                    PUREFPS_UPSIDE_DOWN[i] = upsideDown;
                    PUREFPS_WEARING_HAT[i] = wearingHat;
                } else {
                    PUREFPS_UPSIDE_DOWN[i] = false;
                    PUREFPS_WEARING_HAT[i] = false;
                }
            }
        } finally {
            PUREFPS_TEMP_UUID_MAP.clear();
        }

        for (int i = count; i < PUREFPS_MAX_SLOTS; i++) {
            PUREFPS_INFOS[i] = null;
            PUREFPS_NAMES[i] = null;
            PUREFPS_SPECTATOR[i] = false;
            PUREFPS_UPSIDE_DOWN[i] = false;
            PUREFPS_WEARING_HAT[i] = false;
            PUREFPS_SCORE_TEXTS[i] = null;
            PUREFPS_SCORE_WIDTHS[i] = 0;
        }

        int rows = count;
        int cols = 1;
        while (rows > 20) {
            cols++;
            rows = (count + cols - 1) / cols;
        }

        int scoreColWidth = (scoreObjectiveIn != null) ? (isHearts ? 90 : maxScoreWidth) : 0;
        int pingPad = tabPingNumbers ? 16 : 13;
        int maxAllowed = Math.max(cols, width - 50);
        int slotWidth = Math.min(cols * ((drawHeads ? 9 : 0) + maxNameWidth + scoreColWidth + pingPad), maxAllowed) / cols;
        int panelWidth = slotWidth * cols + (cols - 1) * 5;
        int startX = width / 2 - panelWidth / 2;

        String[] hLines = null;
        int[] hWidths = null;
        if (effectiveHeader != null) {
            List<String> list = font.listFormattedStringToWidth(effectiveHeader.getFormattedText(), Math.max(10, width - 50));
            if (list != null && !list.isEmpty()) {
                hLines = new String[list.size()];
                hWidths = new int[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    String s = list.get(i);
                    hLines[i] = s;
                    int sw = font.getStringWidth(s);
                    hWidths[i] = sw;
                    if (sw > panelWidth) {
                        panelWidth = sw;
                    }
                }
            }
        }

        String[] fLines = null;
        int[] fWidths = null;
        if (effectiveFooter != null) {
            List<String> list = font.listFormattedStringToWidth(effectiveFooter.getFormattedText(), Math.max(10, width - 50));
            if (list != null && !list.isEmpty()) {
                fLines = new String[list.size()];
                fWidths = new int[list.size()];
                for (int i = 0; i < list.size(); i++) {
                    String s = list.get(i);
                    fLines[i] = s;
                    int sw = font.getStringWidth(s);
                    fWidths[i] = sw;
                    if (sw > panelWidth) {
                        panelWidth = sw;
                    }
                }
            }
        }

        purefps$cachedCount = count;
        purefps$cachedRows = rows;
        purefps$cachedCols = cols;
        purefps$cachedMaxNameWidth = maxNameWidth;
        purefps$cachedScoreColWidth = scoreColWidth;
        purefps$cachedIsHearts = isHearts;
        purefps$cachedSlotWidth = slotWidth;
        purefps$cachedStartX = startX;
        purefps$cachedPanelWidth = panelWidth;
        purefps$headerLines = hLines;
        purefps$headerWidths = hWidths;
        purefps$footerLines = fLines;
        purefps$footerWidths = fWidths;
        purefps$cacheValid = true;
    }

    @Inject(method = "drawPing", at = @At("HEAD"), cancellable = true)
    private void purefps$drawNumericTabPing(int width, int x, int y, NetworkPlayerInfo info, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !MashFlags.tabPingNumbers || info == null || this.mc == null || this.mc.fontRendererObj == null) {
            return;
        }
        int ping = info.getResponseTime();
        UUID playerUuid = this.mc.thePlayer != null ? this.mc.thePlayer.getUniqueID() : null;
        if (ping <= 1 && playerUuid != null
                && info.getGameProfile() != null
                && playerUuid.equals(info.getGameProfile().getId())) {
            ping = RealPingEstimator.resolveEffectivePing(this.mc, ping);
        }
        if (ping <= 0) {
            return;
        }
        int goodMs = Math.max(15, Math.min(5000, MashFlags.tabPingGoodMs));
        int redMs = Math.max(goodMs + 30, Math.min(10000, MashFlags.tabPingRedMs));
        int midMs = goodMs + (redMs - goodMs) / 2;
        int color;
        if (ping < goodMs) {
            color = 0x34D399; // Émeraude
        } else if (ping < midMs) {
            color = 0xF5B85C; // Or
        } else if (ping < redMs) {
            color = 0xFB923C; // Orange
        } else {
            color = 0xF87171; // Corail
        }

        String txt = ping > 999 ? "999" : PUREFPS_PING_LUT[ping];
        float scale = 0.72F;
        int rightEdge = x + width - 1;
        int textW = Math.round(this.mc.fontRendererObj.getStringWidth(txt) * scale);
        float drawX = (float) (rightEdge - textW);
        float drawY = y + 1.5F;

        if (this.purefps$deferNumericPingInP2) {
            int idx = purefps$deferredPingCount;
            if (idx < PUREFPS_MAX_SLOTS) {
                PUREFPS_PING_TEXTS[idx] = txt;
                PUREFPS_PING_X[idx] = drawX;
                PUREFPS_PING_Y[idx] = drawY;
                PUREFPS_PING_COLORS[idx] = color;
                purefps$deferredPingCount = idx + 1;
            }
            ci.cancel();
            return;
        }

        if (PureFPSConfig.fastFontRenderer && this.purefps$tabBatchActive) {
            FastFontBatcher.setCpuTransform(drawX, drawY, 100.0F, scale);
            try {
                this.mc.fontRendererObj.drawStringWithShadow(txt, 0.0F, 0.0F, color);
            } finally {
                FastFontBatcher.clearCpuTransform();
            }
        } else {
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(drawX, drawY, 100.0F);
                GlStateManager.scale(scale, scale, 1.0F);
                this.mc.fontRendererObj.drawStringWithShadow(txt, 0.0F, 0.0F, color);
            } finally {
                GlStateManager.popMatrix();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            }
        }
        ci.cancel();
    }
}
