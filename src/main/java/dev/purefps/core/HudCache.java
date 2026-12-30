package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashHudRenderer;
import dev.purefps.module.MashModule;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ChatLine;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.GuiNewChat;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.entity.boss.BossStatus;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.world.border.WorldBorder;
import net.minecraftforge.client.GuiIngameForge;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.IEventListener;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Dessine l'interface (HUD) dans une texture à cadence adaptative (50–60 Hz, et 30–40 Hz sous 120 FPS)
 * au lieu de la redessiner à chaque image. Les autres images compositent uniquement les sous-rectangles
 * occupés (grille 24×16 fusionnée en rectangles strictement disjoints -> zéro sur-mélange alpha,
 * 5–7× moins de fill-rate GPU et 1 seul draw call VAO/VBO pré-téléversé, avec shader #version 120
 * écartant sans perte les texels vides (0,0,0,0) et préservant le mélange additif rgb>0, a=0).
 * <p>
 * Bascule automatiquement sur le quad plein écran complet dès que F3, Tab, Titres, Casque/Citrouille,
 * Portail, Sommeil, Vignette vie critique, Spectateur, Démo, Stream ou un mod tiers écoutant
 * {@link RenderGameOverlayEvent} est actif (zéro risque d'élément coupé).
 */
public final class HudCache {

    /** Cadence de rafraîchissement nominale (60 Hz = 16.67 ms), adaptée dynamiquement via AdaptivePerformanceTuner. */
    static long refreshNs = 16_666_667L;

    /** Vrai pendant que le HUD est dessiné dans la texture. Lu par les mixins GlStateManager, GuiIngame et GuiIngameForge. */
    public static boolean capturing;

    static final int GRID_COLS = 24;
    static final int GRID_ROWS = 16;
    static final int GRID_COL_MASK = (1 << GRID_COLS) - 1;
    static final int MAX_MERGED_RECTS = 64;
    private static final int FULLSCREEN_TILE_THRESHOLD = (GRID_COLS * GRID_ROWS * 65) / 100;
    private static final long OVERLAY_LISTENER_CHECK_NS = 1_000_000_000L;

    private static final String PRESENT_VS_SRC =
            "#version 120\n"
            + "varying vec2 vUv;\n"
            + "void main() {\n"
            + "    gl_Position = vec4(gl_Vertex.xy, 0.0, 1.0);\n"
            + "    vUv = gl_MultiTexCoord0.xy;\n"
            + "}\n";

    /**
     * Écarte uniquement les texels strictement vides (0,0,0,0) pour supprimer les RMW ROP résiduels
     * tout en préservant intégralement les pixels additifs (rgb > 0, a == 0, ex. reflet enchantement hotbar).
     */
    private static final String PRESENT_FS_SRC =
            "#version 120\n"
            + "uniform sampler2D uHudTex;\n"
            + "varying vec2 vUv;\n"
            + "void main() {\n"
            + "    vec4 c = texture2D(uHudTex, vUv);\n"
            + "    if (c.a <= 0.0005 && (c.r + c.g + c.b) <= 0.0005) {\n"
            + "        discard;\n"
            + "    }\n"
            + "    gl_FragColor = c;\n"
            + "}\n";

    private static Framebuffer target;
    private static boolean incompatible;
    private static volatile boolean contentValid;
    private static long lastCaptureNs;
    private static long lastFrameNs;
    private static float frameNs = 16_000_000.0F;

    private static int lastSlot;
    private static int lastGuiScale;
    private static boolean lastUnicode;
    private static int lastPerspective;
    private static boolean lastDebug;
    private static boolean lastTab;
    private static Object lastWorld;
    private static String lastUiTheme;

    // Cache zéro-allocation de ScaledResolution invalidé uniquement sur changement de dimensions / guiScale / Unicode
    private static ScaledResolution cachedScaledRes;
    private static int cachedScaledW = -1;
    private static int cachedScaledH = -1;
    private static int cachedScaledGuiScale = Integer.MIN_VALUE;
    private static boolean cachedScaledUnicode = false;

    // Tampons pré-alloués de la grille de tuiles et des sous-rectangles physiques disjoints (0 allocation par frame/capture)
    private static final int[] TILE_ROWS = new int[GRID_ROWS];
    private static final int[] GRID_COL_PX = new int[GRID_COLS + 1];
    private static final int[] GRID_ROW_PY = new int[GRID_ROWS + 1];
    private static int gridAxisFbW = -1;
    private static int gridAxisFbH = -1;

    private static final int[] MERGED_GRID_RECTS = new int[MAX_MERGED_RECTS * 4];
    private static final int[] COMPOSITE_PX_RECTS = new int[MAX_MERGED_RECTS * 4];
    private static final int[] UPLOADED_PX_RECTS = new int[MAX_MERGED_RECTS * 4];
    private static int compositeRectCount = 0;
    private static int compositeFbW = -1;
    private static int compositeFbH = -1;
    private static int compositeTexW = -1;
    private static int compositeTexH = -1;

    private static int uploadedRectCount = -1;
    private static int uploadedFbW = -1;
    private static int uploadedFbH = -1;
    private static int uploadedTexW = -1;
    private static int uploadedTexH = -1;

    // Ressources GL de présentation (1 VBO/VAO + 1 shader #version 120 mis à jour uniquement quand les rects changent)
    private static int presentGlState = 0; // 0 = non initialisé, 1 = prêt, -1 = indisponible (repli Tessellator)
    private static int presentProgram = 0;
    private static int compositeVbo = -1;
    private static int compositeVao = -1;
    private static final FloatBuffer QUAD_UPLOAD_BUF = BufferUtils.createFloatBuffer(MAX_MERGED_RECTS * 6 * 4);

    // Réflexion unique (MCP + SRG) pour lecture des états GuiIngame / GuiNewChat / Forge EventBus
    private static int hudReflectState = 0; // 0 = non résolu, 1 = prêt, -1 = indisponible
    private static Field titlesTimerField;
    private static Field recordPlayingUpForField;
    private static Field recordPlayingField;
    private static Field remainingHighlightTicksField;
    private static Field highlightingItemStackField;
    private static Field drawnChatLinesField;
    private static Field chatScrollPosField;

    private static int eventBusId = -2; // -2 = inconnu, -1 = indisponible, >=0 = id Forge EVENT_BUS
    private static ListenerList overlayPreListeners;
    private static ListenerList overlayPostListeners;
    private static ListenerList overlayTextListeners;
    private static ListenerList overlayChatListeners;
    private static long lastOverlayListenerCheckNs = 0L;
    private static boolean cachedUnknownOverlayListeners = false;

    private static final int[] SCOREBOARD_BOUNDS_SCRATCH = new int[2];

    private HudCache() {
    }

    /** Invalide immédiatement la texture HUD (changement de thème, module, scoreboard, échelle ou langue). */
    public static void markDirty() {
        contentValid = false;
    }

    static boolean isContentValidForTest() {
        return contentValid;
    }

    /** Accès au viseur et à la vignette de GuiIngameForge (protégés), implémenté par mixin. */
    public interface CrosshairAccess {
        void purefps$drawCrosshair(int width, int height);

        void purefps$drawVignette(float lightLevel, ScaledResolution res);
    }

    public static void render(Minecraft mc, GuiIngame gui, float partialTicks) {
        long now = System.nanoTime();
        long dt = now - lastFrameNs;
        lastFrameNs = now;
        if (dt > 0L && dt < 200_000_000L) {
            frameNs += (dt - frameNs) * 0.05F;
        }
        MashHudRenderer.onFrame(now);

        if (!isUsable(mc, gui)) {
            contentValid = false;
            gui.renderGameOverlay(partialTicks);
            return;
        }

        if (needsRefresh(mc, now)) {
            contentValid = capture(mc, gui, partialTicks);
            lastCaptureNs = now;
            if (!contentValid) {
                gui.renderGameOverlay(partialTicks);
                return;
            }
        }
        present(mc, gui, partialTicks);
    }

    private static boolean isUsable(Minecraft mc, GuiIngame gui) {
        return PureFPSConfig.enabled
                && PureFPSConfig.hudCache
                && PureFPSConfig.fastScoreboard
                && !incompatible
                && mc.currentScreen == null
                && mc.theWorld != null
                && mc.thePlayer != null
                && gui instanceof CrosshairAccess
                && OpenGlHelper.isFramebufferEnabled()
                && !mc.gameSettings.anaglyph;
    }

    /** Vrai si la vignette (Fancy + vignette activée ou proximité WorldBorder) doit être compositée sur le monde. */
    private static boolean isVignetteVisible(Minecraft mc) {
        if (!Minecraft.isFancyGraphicsEnabled()) {
            return false;
        }
        return !PureFPSConfig.disableVignette || isNearWorldBorder(mc);
    }

    public static boolean isNearWorldBorder(Minecraft mc) {
        WorldBorder border = mc.theWorld.getWorldBorder();
        return border != null
                && border.getClosestDistance(mc.thePlayer) < Math.max(border.getWarningDistance(), 5.0D);
    }

    private static ScaledResolution getCachedScaledResolution(Minecraft mc) {
        int w = mc.displayWidth;
        int h = mc.displayHeight;
        int guiScale = mc.gameSettings != null ? mc.gameSettings.guiScale : 0;
        boolean unicode = mc.isUnicode();
        ScaledResolution res = cachedScaledRes;
        if (res == null
                || w != cachedScaledW
                || h != cachedScaledH
                || guiScale != cachedScaledGuiScale
                || unicode != cachedScaledUnicode) {
            res = new ScaledResolution(mc);
            cachedScaledRes = res;
            cachedScaledW = w;
            cachedScaledH = h;
            cachedScaledGuiScale = guiScale;
            cachedScaledUnicode = unicode;
        }
        return res;
    }

    private static boolean needsRefresh(Minecraft mc, long now) {
        int slot = mc.thePlayer.inventory.currentItem;
        int guiScale = mc.gameSettings.guiScale;
        boolean unicode = mc.isUnicode();
        int perspective = mc.gameSettings.thirdPersonView;
        boolean debug = mc.gameSettings.showDebugInfo;
        boolean tab = mc.gameSettings.keyBindPlayerList.isKeyDown();
        String uiTheme = PureFPSConfig.uiTheme;
        boolean changed = slot != lastSlot || guiScale != lastGuiScale || unicode != lastUnicode
                || perspective != lastPerspective
                || debug != lastDebug || tab != lastTab || mc.theWorld != lastWorld
                || !Objects.equals(uiTheme, lastUiTheme)
                || target == null
                || target.framebufferWidth != mc.displayWidth
                || target.framebufferHeight != mc.displayHeight;
        lastSlot = slot;
        lastGuiScale = guiScale;
        lastUnicode = unicode;
        lastPerspective = perspective;
        lastDebug = debug;
        lastTab = tab;
        lastWorld = mc.theWorld;
        lastUiTheme = uiTheme;
        long effectiveRefreshNs = AdaptivePerformanceTuner.getHudCacheRefreshNs(frameNs);
        return changed || !contentValid || isExpired(now, lastCaptureNs, effectiveRefreshNs);
    }

    static boolean isExpired(long now, long captured) {
        return isExpired(now, captured, refreshNs);
    }

    static boolean isExpired(long now, long captured, long effectiveRefreshNs) {
        long age = now - captured;
        return age < 0L || age >= effectiveRefreshNs;
    }

    private static Field findField(Class<?> cls, String mcpName, String srgName) {
        try {
            Field f = cls.getDeclaredField(mcpName);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException ignored) {
            try {
                Field f = cls.getDeclaredField(srgName);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored2) {
                return null;
            }
        }
    }

    private static boolean ensureHudReflectionReady() {
        if (hudReflectState != 0) {
            return hudReflectState == 1;
        }
        try {
            titlesTimerField = findField(GuiIngame.class, "titlesTimer", "field_175195_w");
            recordPlayingUpForField = findField(GuiIngame.class, "recordPlayingUpFor", "field_73845_h");
            recordPlayingField = findField(GuiIngame.class, "recordPlaying", "field_73838_g");
            remainingHighlightTicksField = findField(GuiIngame.class, "remainingHighlightTicks", "field_92017_k");
            highlightingItemStackField = findField(GuiIngame.class, "highlightingItemStack", "field_92016_l");
            drawnChatLinesField = findField(GuiNewChat.class, "drawnChatLines", "field_146253_i");
            chatScrollPosField = findField(GuiNewChat.class, "scrollPos", "field_146250_j");
            hudReflectState = (titlesTimerField != null) ? 1 : -1;
            return hudReflectState == 1;
        } catch (Exception | LinkageError ignored) {
            hudReflectState = -1;
            return false;
        }
    }

    private static int resolveEventBusId() {
        int id = eventBusId;
        if (id != -2) {
            return id;
        }
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Exception | LinkageError ignored) {
            id = -1;
        }
        eventBusId = id;
        return id;
    }

    private static boolean hasUnknownListenerInList(ListenerList list, int busId) {
        if (list == null) {
            return true;
        }
        IEventListener[] listeners = list.getListeners(busId);
        if (listeners == null) {
            return false;
        }
        for (int i = 0; i < listeners.length; i++) {
            IEventListener l = listeners[i];
            if (l == null || l instanceof EventPriority) {
                continue;
            }
            String desc = l.toString();
            if (desc == null || (!desc.contains("dev.purefps.") && !desc.contains("net.minecraftforge."))) {
                return true;
            }
        }
        return false;
    }

    /**
     * Détecte la présence éventuelle de listeners Forge tiers sur {@link RenderGameOverlayEvent}
     * (Pre / Post / Text / Chat). En cas de listener tiers ou d'échec de réflexion, retourne true
     * pour forcer le repli plein écran sans jamais couper un mod externe.
     */
    private static boolean hasUnknownOverlayListeners(long nowNs) {
        if (lastOverlayListenerCheckNs != 0L
                && nowNs >= lastOverlayListenerCheckNs
                && (nowNs - lastOverlayListenerCheckNs) < OVERLAY_LISTENER_CHECK_NS) {
            return cachedUnknownOverlayListeners;
        }
        lastOverlayListenerCheckNs = nowNs;
        int busId = resolveEventBusId();
        if (busId < 0) {
            cachedUnknownOverlayListeners = true;
            return true;
        }
        try {
            if (overlayPreListeners == null) {
                RenderGameOverlayEvent base = new RenderGameOverlayEvent(0.0F, null);
                overlayPreListeners = new RenderGameOverlayEvent.Pre(base, RenderGameOverlayEvent.ElementType.ALL).getListenerList();
                overlayPostListeners = new RenderGameOverlayEvent.Post(base, RenderGameOverlayEvent.ElementType.ALL).getListenerList();
                overlayTextListeners = new RenderGameOverlayEvent.Text(base, null, null).getListenerList();
                overlayChatListeners = new RenderGameOverlayEvent.Chat(base, 0, 0).getListenerList();
            }
            boolean unknown = hasUnknownListenerInList(overlayPreListeners, busId)
                    || hasUnknownListenerInList(overlayPostListeners, busId)
                    || hasUnknownListenerInList(overlayTextListeners, busId)
                    || hasUnknownListenerInList(overlayChatListeners, busId);
            cachedUnknownOverlayListeners = unknown;
            return unknown;
        } catch (Exception | LinkageError ignored) {
            cachedUnknownOverlayListeners = true;
            return true;
        }
    }

    private static boolean isHelmetOverlayActive(Minecraft mc) {
        if (mc.gameSettings.thirdPersonView != 0 || mc.thePlayer.inventory == null) {
            return false;
        }
        ItemStack helmet = mc.thePlayer.inventory.armorItemInSlot(3);
        if (helmet == null || helmet.getItem() == null) {
            return false;
        }
        // ItemArmor vanilla ne dessine aucun overlay plein écran ; la citrouille et tout casque moddé déclenchent le repli plein écran.
        return helmet.getItem().getClass() != ItemArmor.class;
    }

    private static boolean isPortalOrSleepActive(Minecraft mc) {
        return mc.thePlayer.prevTimeInPortal > 0.0F
                || mc.thePlayer.timeInPortal > 0.0F
                || mc.thePlayer.getSleepTimer() > 0;
    }

    private static boolean isCriticalHealthVignetteActive(Minecraft mc) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.hudEnabled || !MashFlags.criticalHealthVignette) {
            return false;
        }
        if (mc.thePlayer.capabilities != null && mc.thePlayer.capabilities.isCreativeMode) {
            return false;
        }
        float hp = mc.thePlayer.getHealth();
        return hp > 0.0F && hp <= MashFlags.criticalHealthThreshold;
    }

    private static boolean isTitleOverlayActive(GuiIngame gui) {
        if (!ensureHudReflectionReady() || titlesTimerField == null) {
            return true;
        }
        try {
            return titlesTimerField.getInt(gui) > 0;
        } catch (Exception | LinkageError ignored) {
            return true;
        }
    }

    private static boolean isTwitchBroadcasting(Minecraft mc) {
        try {
            return mc.getTwitchStream() != null && mc.getTwitchStream().isBroadcasting();
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static boolean shouldUseFullscreenComposite(Minecraft mc, GuiIngame gui, long nowNs) {
        if (mc.gameSettings == null
                || mc.gameSettings.showDebugInfo
                || (mc.gameSettings.keyBindPlayerList != null && mc.gameSettings.keyBindPlayerList.isKeyDown())
                || mc.isDemo()
                || (mc.playerController != null && mc.playerController.isSpectator())
                || isHelmetOverlayActive(mc)
                || isPortalOrSleepActive(mc)
                || isTitleOverlayActive(gui)
                || isCriticalHealthVignetteActive(mc)
                || isNearWorldBorder(mc)
                || isTwitchBroadcasting(mc)
                || hasUnknownOverlayListeners(nowNs)) {
            return true;
        }
        return false;
    }

    static void buildGridAxes(int fbW, int fbH, int[] colPx, int[] rowPy) {
        for (int c = 0; c <= GRID_COLS; c++) {
            colPx[c] = (int) (((long) c * (long) fbW) / GRID_COLS);
        }
        colPx[GRID_COLS] = fbW;
        for (int r = 0; r <= GRID_ROWS; r++) {
            rowPy[r] = (int) (((long) r * (long) fbH) / GRID_ROWS);
        }
        rowPy[GRID_ROWS] = fbH;
    }

    private static void ensureGridAxes(int fbW, int fbH) {
        if (gridAxisFbW != fbW || gridAxisFbH != fbH) {
            buildGridAxes(fbW, fbH, GRID_COL_PX, GRID_ROW_PY);
            gridAxisFbW = fbW;
            gridAxisFbH = fbH;
        }
    }

    /**
     * Marque dans {@code rows} toutes les tuiles couvrant strictement la boîte {@code [x0,y0..x1,y1]}
     * exprimée en coordonnées {@code ScaledResolution}, avec arrondi conservateur vers les limites
     * entières physiques {@code colPx / rowPy} (garantie zéro pixel tronqué).
     */
    static void markScaledRectInGrid(
            int[] rows,
            int[] colPx,
            int[] rowPy,
            int fbW,
            int fbH,
            double scaledW,
            double scaledH,
            double x0,
            double y0,
            double x1,
            double y1
    ) {
        if (fbW <= 0 || fbH <= 0 || scaledW <= 0.0D || scaledH <= 0.0D || x1 <= x0 || y1 <= y0) {
            return;
        }
        if (x1 <= 0.0D || y1 <= 0.0D || x0 >= scaledW || y0 >= scaledH) {
            return;
        }
        double cx0 = x0 < 0.0D ? 0.0D : x0;
        double cy0 = y0 < 0.0D ? 0.0D : y0;
        double cx1 = x1 > scaledW ? scaledW : x1;
        double cy1 = y1 > scaledH ? scaledH : y1;

        int px0 = (int) Math.floor((cx0 * (double) fbW) / scaledW);
        int py0 = (int) Math.floor((cy0 * (double) fbH) / scaledH);
        int px1 = (int) Math.ceil((cx1 * (double) fbW) / scaledW);
        int py1 = (int) Math.ceil((cy1 * (double) fbH) / scaledH);
        if (px0 < 0) px0 = 0;
        if (py0 < 0) py0 = 0;
        if (px1 > fbW) px1 = fbW;
        if (py1 > fbH) py1 = fbH;
        if (px0 >= px1 || py0 >= py1) {
            return;
        }

        int c0 = (int) (((long) px0 * GRID_COLS) / fbW);
        if (c0 >= GRID_COLS) c0 = GRID_COLS - 1;
        while (c0 > 0 && colPx[c0] > px0) {
            c0--;
        }
        while (c0 + 1 < GRID_COLS && colPx[c0 + 1] <= px0) {
            c0++;
        }

        int c1 = (int) (((long) (px1 - 1) * GRID_COLS) / fbW);
        if (c1 >= GRID_COLS) c1 = GRID_COLS - 1;
        while (c1 + 1 < GRID_COLS && colPx[c1 + 1] < px1) {
            c1++;
        }

        int r0 = (int) (((long) py0 * GRID_ROWS) / fbH);
        if (r0 >= GRID_ROWS) r0 = GRID_ROWS - 1;
        while (r0 > 0 && rowPy[r0] > py0) {
            r0--;
        }
        while (r0 + 1 < GRID_ROWS && rowPy[r0 + 1] <= py0) {
            r0++;
        }

        int r1 = (int) (((long) (py1 - 1) * GRID_ROWS) / fbH);
        if (r1 >= GRID_ROWS) r1 = GRID_ROWS - 1;
        while (r1 + 1 < GRID_ROWS && rowPy[r1 + 1] < py1) {
            r1++;
        }

        int mask = ((1 << (c1 - c0 + 1)) - 1) << c0;
        for (int r = r0; r <= r1; r++) {
            rows[r] |= mask;
        }
    }

    /**
     * Fusionne les tuiles occupées de la grille en un ensemble minimal de rectangles
     * <b>strictement disjoints deux à deux</b> (zéro chevauchement -> zéro double-mélange alpha).
     *
     * @return nombre de rectangles émis dans {@code outRects} (4 ints par rect : c0, r0, c1Excl, r1Excl),
     *         ou {@code -1} si le nombre dépasse {@code maxRects} (déclenche le repli plein écran).
     */
    static int mergeGridToDisjointRects(int[] rows, int[] outRects, int maxRects) {
        int count = 0;
        for (int r = 0; r < GRID_ROWS; r++) {
            int bits = rows[r] & GRID_COL_MASK;
            int prevEnd = count;
            while (bits != 0) {
                int c = Integer.numberOfTrailingZeros(bits);
                int runLen = Integer.numberOfTrailingZeros(~(bits >>> c));
                int cEnd = c + runLen;
                bits &= ~(((1 << runLen) - 1) << c);

                boolean merged = false;
                for (int i = 0; i < prevEnd; i++) {
                    int base = i << 2;
                    if (outRects[base + 3] == r && outRects[base] == c && outRects[base + 2] == cEnd) {
                        outRects[base + 3] = r + 1;
                        merged = true;
                        break;
                    }
                }
                if (!merged) {
                    if (count >= maxRects) {
                        return -1;
                    }
                    int base = count << 2;
                    outRects[base] = c;
                    outRects[base + 1] = r;
                    outRects[base + 2] = cEnd;
                    outRects[base + 3] = r + 1;
                    count++;
                }
            }
        }
        return count;
    }

    private static void markRegion(double scaledW, double scaledH, int fbW, int fbH,
                                   double x0, double y0, double x1, double y1) {
        markScaledRectInGrid(TILE_ROWS, GRID_COL_PX, GRID_ROW_PY, fbW, fbH, scaledW, scaledH, x0, y0, x1, y1);
    }

    private static void markActionBarAndHighlight(Minecraft mc, GuiIngame gui, double w, double h, int fbW, int fbH) {
        if (!ensureHudReflectionReady() || recordPlayingUpForField == null || remainingHighlightTicksField == null) {
            markRegion(w, h, fbW, fbH, 0.0D, h - 82.0D, w, h - 36.0D);
            return;
        }
        try {
            FontRenderer font = mc.fontRendererObj;
            int highlightTicks = remainingHighlightTicksField.getInt(gui);
            if (highlightTicks > 0 && mc.gameSettings != null && mc.gameSettings.heldItemTooltips) {
                double halfW = w * 0.5D;
                if (font != null && highlightingItemStackField != null) {
                    Object stackObj = highlightingItemStackField.get(gui);
                    if (stackObj instanceof ItemStack) {
                        String name = ((ItemStack) stackObj).getDisplayName();
                        if (name != null) {
                            halfW = Math.min(w * 0.5D, font.getStringWidth(name) * 0.5D + 20.0D);
                        }
                    }
                }
                markRegion(w, h, fbW, fbH, w * 0.5D - halfW, h - 66.0D, w * 0.5D + halfW, h - 36.0D);
            }
            int recordTicks = recordPlayingUpForField.getInt(gui);
            if (recordTicks > 0) {
                double halfW = w * 0.5D;
                if (font != null && recordPlayingField != null) {
                    Object recObj = recordPlayingField.get(gui);
                    if (recObj instanceof String) {
                        halfW = Math.min(w * 0.5D, font.getStringWidth((String) recObj) * 0.5D + 20.0D);
                    }
                }
                markRegion(w, h, fbW, fbH, w * 0.5D - halfW, h - 78.0D, w * 0.5D + halfW, h - 54.0D);
            }
        } catch (Exception | LinkageError ignored) {
            markRegion(w, h, fbW, fbH, 0.0D, h - 82.0D, w, h - 36.0D);
        }
    }

    private static void markScoreboardRegion(Minecraft mc, ScaledResolution res, double w, double h, int fbW, int fbH) {
        if (!GuiIngameForge.renderObjective || MashFlags.scoreboardHidden || mc.theWorld == null) {
            return;
        }
        Scoreboard scoreboard = mc.theWorld.getScoreboard();
        if (scoreboard == null) {
            return;
        }
        ScoreObjective objective = null;
        ScorePlayerTeam playerTeam = scoreboard.getPlayersTeam(mc.thePlayer.getName());
        if (playerTeam != null) {
            int colorIdx = playerTeam.getChatFormat().getColorIndex();
            if (colorIdx >= 0) {
                objective = scoreboard.getObjectiveInDisplaySlot(3 + colorIdx);
            }
        }
        if (objective == null) {
            objective = scoreboard.getObjectiveInDisplaySlot(1);
        }
        if (objective == null) {
            return;
        }
        FontRenderer font = mc.fontRendererObj;
        if (font == null || !FastScoreboardRenderer.getCachedBounds(objective, font, SCOREBOARD_BOUNDS_SCRATCH)) {
            return;
        }
        int count = SCOREBOARD_BOUNDS_SCRATCH[0];
        int maxWidth = SCOREBOARD_BOUNDS_SCRATCH[1];
        int fontHeight = Math.max(1, font.FONT_HEIGHT);

        int scaledW = res.getScaledWidth();
        int scaledH = res.getScaledHeight();
        int bodyHeight = count * fontHeight;
        int minBottomY = bodyHeight + fontHeight + 2;
        int maxBottomY = Math.max(minBottomY, scaledH - 2);
        int rawBottomY = scaledH / 2 + bodyHeight / 3 + MashFlags.scoreboardOffsetY;
        int bottomY = Math.max(minBottomY, Math.min(maxBottomY, rawBottomY));
        int leftX = scaledW - maxWidth - 5;
        int headerTopY = bottomY - bodyHeight - fontHeight - 1;
        markRegion(w, h, fbW, fbH, leftX - 12.0D, headerTopY - 6.0D, w, bottomY + 6.0D);
    }

    @SuppressWarnings("unchecked")
    private static void markChatRegion(Minecraft mc, GuiIngame gui, double w, double h, int fbW, int fbH) {
        if (mc.gameSettings == null || mc.gameSettings.chatVisibility == EntityPlayer.EnumChatVisibility.HIDDEN) {
            return;
        }
        GuiNewChat chat = gui.getChatGUI();
        if (chat == null) {
            return;
        }
        float scale = Math.max(0.05F, chat.getChatScale());
        int lineLimit = chat.getLineCount();
        if (lineLimit <= 0) {
            return;
        }
        int visibleRows = lineLimit;
        if (ensureHudReflectionReady() && drawnChatLinesField != null) {
            try {
                List<ChatLine> drawn = (List<ChatLine>) drawnChatLinesField.get(chat);
                if (drawn == null || drawn.isEmpty()) {
                    return;
                }
                int scroll = chatScrollPosField != null ? Math.max(0, chatScrollPosField.getInt(chat)) : 0;
                int updateCounter = gui.getUpdateCounter();
                int maxVisibleIdx = -1;
                int drawnSize = drawn.size();
                for (int i = 0; i < lineLimit && (i + scroll) < drawnSize; i++) {
                    ChatLine line = drawn.get(i + scroll);
                    if (line != null && (updateCounter - line.getUpdatedCounter()) < 200) {
                        maxVisibleIdx = i;
                    }
                }
                if (maxVisibleIdx < 0) {
                    return;
                }
                visibleRows = maxVisibleIdx + 1;
            } catch (Exception | LinkageError ignored) {
                visibleRows = lineLimit;
            }
        }
        double chatWidth = 2.0D + (Math.ceil((double) chat.getChatWidth() / (double) scale) + 8.0D) * (double) scale;
        double chatBottom = h - 22.0D;
        double chatTop = (h - 28.0D) - (double) visibleRows * 9.0D * (double) scale - 6.0D;
        markRegion(w, h, fbW, fbH, 0.0D, chatTop, chatWidth, chatBottom);
    }

    private static void setFullscreenComposite(int fbW, int fbH, int texW, int texH) {
        COMPOSITE_PX_RECTS[0] = 0;
        COMPOSITE_PX_RECTS[1] = 0;
        COMPOSITE_PX_RECTS[2] = fbW;
        COMPOSITE_PX_RECTS[3] = fbH;
        compositeRectCount = 1;
        compositeFbW = fbW;
        compositeFbH = fbH;
        compositeTexW = texW;
        compositeTexH = texH;
    }

    private static void rebuildCompositeRegions(
            Minecraft mc,
            GuiIngame gui,
            ScaledResolution res,
            boolean bossBarWasActive,
            String bossBarName,
            long nowNs
    ) {
        int fbW = target.framebufferWidth;
        int fbH = target.framebufferHeight;
        int texW = target.framebufferTextureWidth;
        int texH = target.framebufferTextureHeight;
        if (fbW <= 0 || fbH <= 0 || texW <= 0 || texH <= 0) {
            compositeRectCount = 0;
            return;
        }

        if (shouldUseFullscreenComposite(mc, gui, nowNs)) {
            setFullscreenComposite(fbW, fbH, texW, texH);
            return;
        }

        if (mc.gameSettings != null && mc.gameSettings.hideGUI) {
            compositeRectCount = 0;
            compositeFbW = fbW;
            compositeFbH = fbH;
            compositeTexW = texW;
            compositeTexH = texH;
            return;
        }

        ensureGridAxes(fbW, fbH);
        Arrays.fill(TILE_ROWS, 0);

        double w = res.getScaledWidth_double();
        double h = res.getScaledHeight_double();

        // 1. Hotbar + barres de vie/armure/faim/air/monture/XP (GuiIngameForge.left_height / right_height exacts)
        int statusH = Math.max(44, Math.max(GuiIngameForge.left_height, GuiIngameForge.right_height) + 14);
        markRegion(w, h, fbW, fbH, w * 0.5D - 98.0D, h - (double) statusH, w * 0.5D + 98.0D, h);

        // 2. ActionBar (recordPlaying) & tooltip objet sélectionné
        markActionBarAndHighlight(mc, gui, w, h, fbW, fbH);

        // 3. BossBar (échantillonné AVANT renderGameOverlay car statusBarTime est décrémenté dans renderBossHealth)
        if (bossBarWasActive) {
            int nameW = (bossBarName != null && mc.fontRendererObj != null)
                    ? mc.fontRendererObj.getStringWidth(bossBarName)
                    : 182;
            // Marge x2.0 pour couvrir le redimensionnement maximal du module ComfortModules (vis_bossbar)
            double halfW = Math.max(96.0D, (double) nameW * 0.5D + 12.0D) * 2.0D;
            markRegion(w, h, fbW, fbH, w * 0.5D - halfW, 0.0D, w * 0.5D + halfW, 48.0D);
        }

        // 4. Scoreboard latéral droit
        markScoreboardRegion(mc, res, w, h, fbW, fbH);

        // 5. Chat bas-gauche (uniquement les lignes actuellement visibles < 200 ticks)
        markChatRegion(mc, gui, w, h, fbW, fbH);

        // 6. Overlay MashClient : curseur custom, arc de charge d'arc et widgets HUD actifs
        if (PureFPSConfig.enabled && PureFPSConfig.hudEnabled) {
            if (MashFlags.customCrosshair) {
                double half = Math.max(8.0D, (double) MashFlags.crosshairGap
                        + (double) MashFlags.crosshairSize
                        + (double) MashFlags.crosshairThickness
                        + (double) MashFlags.crosshairOutlinePx
                        + 12.0D);
                markRegion(w, h, fbW, fbH, w * 0.5D - half, h * 0.5D - half, w * 0.5D + half, h * 0.5D + half);
            }
            if (MashFlags.bowChargeIndicator && mc.thePlayer.isUsingItem()) {
                double cy = Math.max(0.0D, Math.min(h, h * 0.5D + (double) MashFlags.bowChargeRadius + 4.0D));
                markRegion(w, h, fbW, fbH, w * 0.5D - 22.0D, cy - 8.0D, w * 0.5D + 22.0D, cy + 14.0D);
            }
            MashModule[] activeWidgets = MashModules.getEnabledHudModules();
            float wf = (float) w;
            float hf = (float) h;
            for (int i = 0; i < activeWidgets.length; i++) {
                MashModule mod = activeWidgets[i];
                if (mod == null) {
                    continue;
                }
                float wx = mod.getRenderedHudX(wf);
                float wy = mod.getRenderedHudY(hf);
                float ww = mod.getScaledHudW();
                float wh = mod.getScaledHudH();
                double pad = Math.max(4.0D, 3.0D * (double) mod.getEffectiveHudScale() + 2.0D);
                markRegion(w, h, fbW, fbH, (double) wx - pad, (double) wy - pad,
                        (double) wx + (double) ww + pad, (double) wy + (double) wh + pad);
            }
        }

        int occupiedTiles = 0;
        for (int r = 0; r < GRID_ROWS; r++) {
            occupiedTiles += Integer.bitCount(TILE_ROWS[r] & GRID_COL_MASK);
        }
        if (occupiedTiles <= 0) {
            compositeRectCount = 0;
            compositeFbW = fbW;
            compositeFbH = fbH;
            compositeTexW = texW;
            compositeTexH = texH;
            return;
        }
        if (occupiedTiles > FULLSCREEN_TILE_THRESHOLD) {
            setFullscreenComposite(fbW, fbH, texW, texH);
            return;
        }

        int rectCount = mergeGridToDisjointRects(TILE_ROWS, MERGED_GRID_RECTS, MAX_MERGED_RECTS);
        if (rectCount <= 0) {
            setFullscreenComposite(fbW, fbH, texW, texH);
            return;
        }

        for (int i = 0; i < rectCount; i++) {
            int base = i << 2;
            COMPOSITE_PX_RECTS[base] = GRID_COL_PX[MERGED_GRID_RECTS[base]];
            COMPOSITE_PX_RECTS[base + 1] = GRID_ROW_PY[MERGED_GRID_RECTS[base + 1]];
            COMPOSITE_PX_RECTS[base + 2] = GRID_COL_PX[MERGED_GRID_RECTS[base + 2]];
            COMPOSITE_PX_RECTS[base + 3] = GRID_ROW_PY[MERGED_GRID_RECTS[base + 3]];
        }
        compositeRectCount = rectCount;
        compositeFbW = fbW;
        compositeFbH = fbH;
        compositeTexW = texW;
        compositeTexH = texH;
    }

    private static boolean ensurePresentResourcesReady() {
        if (presentGlState != 0) {
            return presentGlState == 1;
        }
        int prog = 0;
        int vbo = -1;
        int vao = -1;
        boolean boundProg = false;
        boolean boundVao = false;
        boolean boundVbo = false;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20 || !OpenGlHelper.vboSupported) {
                presentGlState = -1;
                return false;
            }
            prog = GlStateCache.linkProgram(PRESENT_VS_SRC, PRESENT_FS_SRC, "HudCachePresent");
            if (prog <= 0) {
                presentGlState = -1;
                return false;
            }
            int texLoc = GL20.glGetUniformLocation(prog, "uHudTex");
            GL20.glUseProgram(prog);
            boundProg = true;
            if (texLoc >= 0) {
                GL20.glUniform1i(texLoc, 0);
            }
            GL20.glUseProgram(0);
            boundProg = false;

            vbo = OpenGlHelper.glGenBuffers();
            if (vbo <= 0) {
                GlStateCache.deleteProgramSafe(prog);
                presentGlState = -1;
                return false;
            }
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            boundVbo = true;
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) MAX_MERGED_RECTS * 6L * 16L, GL15.GL_DYNAMIC_DRAW);

            if (caps.OpenGL30) {
                vao = GL30.glGenVertexArrays();
                if (vao > 0) {
                    GlStateCache.bindVertexArray(vao);
                    boundVao = true;
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                    GL11.glVertexPointer(2, GL11.GL_FLOAT, 16, 0L);
                    GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                    GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 16, 8L);
                    GlStateCache.unbindVertexArray();
                    boundVao = false;
                } else {
                    vao = -1;
                }
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            boundVbo = false;

            presentProgram = prog;
            compositeVbo = vbo;
            compositeVao = vao;
            uploadedRectCount = -1;
            presentGlState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            if (boundVao) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
            }
            if (boundVbo) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            if (boundProg) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            GlStateCache.deleteVaoSafe(vao);
            GlStateCache.deleteBufferSafe(vbo);
            GlStateCache.deleteProgramSafe(prog);
            presentGlState = -1;
            return false;
        }
    }

    private static boolean isCompositeUploadUnchanged() {
        if (uploadedRectCount != compositeRectCount
                || uploadedFbW != compositeFbW
                || uploadedFbH != compositeFbH
                || uploadedTexW != compositeTexW
                || uploadedTexH != compositeTexH) {
            return false;
        }
        int ints = compositeRectCount << 2;
        for (int i = 0; i < ints; i++) {
            if (UPLOADED_PX_RECTS[i] != COMPOSITE_PX_RECTS[i]) {
                return false;
            }
        }
        return true;
    }

    private static void uploadCompositeVboIfChanged() {
        if (compositeRectCount <= 0 || !ensurePresentResourcesReady() || compositeVbo <= 0) {
            return;
        }
        if (isCompositeUploadUnchanged()) {
            return;
        }
        double invFbW = 2.0D / (double) compositeFbW;
        double invFbH = 2.0D / (double) compositeFbH;
        double invTexW = 1.0D / (double) compositeTexW;
        double invTexH = 1.0D / (double) compositeTexH;

        QUAD_UPLOAD_BUF.clear();
        for (int i = 0; i < compositeRectCount; i++) {
            int base = i << 2;
            int px0 = COMPOSITE_PX_RECTS[base];
            int py0 = COMPOSITE_PX_RECTS[base + 1];
            int px1 = COMPOSITE_PX_RECTS[base + 2];
            int py1 = COMPOSITE_PX_RECTS[base + 3];

            float x0 = (float) ((double) px0 * invFbW - 1.0D);
            float x1 = (float) ((double) px1 * invFbW - 1.0D);
            float yTop = (float) (1.0D - (double) py0 * invFbH);
            float yBot = (float) (1.0D - (double) py1 * invFbH);

            float u0 = (float) ((double) px0 * invTexW);
            float u1 = (float) ((double) px1 * invTexW);
            float vTop = (float) ((double) (compositeFbH - py0) * invTexH);
            float vBot = (float) ((double) (compositeFbH - py1) * invTexH);

            // Deux triangles CCW front-facing identiques au quad Vanilla
            QUAD_UPLOAD_BUF.put(x0).put(yBot).put(u0).put(vBot);
            QUAD_UPLOAD_BUF.put(x1).put(yBot).put(u1).put(vBot);
            QUAD_UPLOAD_BUF.put(x1).put(yTop).put(u1).put(vTop);

            QUAD_UPLOAD_BUF.put(x0).put(yBot).put(u0).put(vBot);
            QUAD_UPLOAD_BUF.put(x1).put(yTop).put(u1).put(vTop);
            QUAD_UPLOAD_BUF.put(x0).put(yTop).put(u0).put(vTop);
        }
        QUAD_UPLOAD_BUF.flip();

        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, compositeVbo);
        try {
            GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, 0L, QUAD_UPLOAD_BUF);
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }

        int ints = compositeRectCount << 2;
        System.arraycopy(COMPOSITE_PX_RECTS, 0, UPLOADED_PX_RECTS, 0, ints);
        uploadedRectCount = compositeRectCount;
        uploadedFbW = compositeFbW;
        uploadedFbH = compositeFbH;
        uploadedTexW = compositeTexW;
        uploadedTexH = compositeTexH;
    }

    private static boolean capture(Minecraft mc, GuiIngame gui, float partialTicks) {
        int previous = GlStateCache.boundFramebuffer;
        if (previous < 0) {
            mc.getFramebuffer().bindFramebuffer(false);
            previous = mc.getFramebuffer().framebufferObject;
        }
        boolean bossBarWasActive = GuiIngameForge.renderBossHealth
                && BossStatus.bossName != null
                && BossStatus.statusBarTime > 0;
        String bossBarName = bossBarWasActive ? BossStatus.bossName : null;

        boolean intact = false;
        try {
            if (target == null) {
                target = new Framebuffer(mc.displayWidth, mc.displayHeight, true);
                target.setFramebufferColor(0.0F, 0.0F, 0.0F, 0.0F);
            } else if (target.framebufferWidth != mc.displayWidth || target.framebufferHeight != mc.displayHeight) {
                target.createBindFramebuffer(mc.displayWidth, mc.displayHeight);
            }
            GlStateManager.colorMask(true, true, true, true);
            GlStateManager.depthMask(true);
            target.framebufferClear();
            target.bindFramebuffer(true);
            capturing = true;
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
            gui.renderGameOverlay(partialTicks);
            // Un mod tiers qui change de cible pendant le HUD dessinerait hors de la texture.
            intact = GlStateCache.boundFramebuffer == target.framebufferObject;
        } finally {
            capturing = false;
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, previous);
            GlStateManager.viewport(0, 0, mc.displayWidth, mc.displayHeight);
        }
        if (!intact) {
            incompatible = true;
            MashLog.warnOnce("Cache du HUD désactivé : un autre mod change de cible de rendu",
                    new IllegalStateException("framebuffer"));
            return false;
        }
        ScaledResolution res = getCachedScaledResolution(mc);
        rebuildCompositeRegions(mc, gui, res, bossBarWasActive, bossBarName, System.nanoTime());
        uploadCompositeVboIfChanged();
        return true;
    }

    private static void drawCompositeTessellatorFallback(double w, double h, int fbW, int fbH, int texW, int texH, boolean useSubRects) {
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        if (useSubRects && compositeRectCount > 0) {
            double sxScale = w / (double) fbW;
            double syScale = h / (double) fbH;
            double invTexW = 1.0D / (double) texW;
            double invTexH = 1.0D / (double) texH;
            for (int i = 0; i < compositeRectCount; i++) {
                int base = i << 2;
                int px0 = COMPOSITE_PX_RECTS[base];
                int py0 = COMPOSITE_PX_RECTS[base + 1];
                int px1 = COMPOSITE_PX_RECTS[base + 2];
                int py1 = COMPOSITE_PX_RECTS[base + 3];

                double x0 = (double) px0 * sxScale;
                double x1 = (double) px1 * sxScale;
                double yTop = (double) py0 * syScale;
                double yBot = (double) py1 * syScale;

                double u0 = (double) px0 * invTexW;
                double u1 = (double) px1 * invTexW;
                double vTop = (double) (fbH - py0) * invTexH;
                double vBot = (double) (fbH - py1) * invTexH;

                wr.pos(x0, yBot, 0.0D).tex(u0, vBot).endVertex();
                wr.pos(x1, yBot, 0.0D).tex(u1, vBot).endVertex();
                wr.pos(x1, yTop, 0.0D).tex(u1, vTop).endVertex();
                wr.pos(x0, yTop, 0.0D).tex(u0, vTop).endVertex();
            }
        } else {
            double u = (double) fbW / (double) texW;
            double v = (double) fbH / (double) texH;
            wr.pos(0.0D, h, 0.0D).tex(0.0D, 0.0D).endVertex();
            wr.pos(w, h, 0.0D).tex(u, 0.0D).endVertex();
            wr.pos(w, 0.0D, 0.0D).tex(u, v).endVertex();
            wr.pos(0.0D, 0.0D, 0.0D).tex(0.0D, v).endVertex();
        }
        tessellator.draw();
    }

    private static void present(Minecraft mc, GuiIngame gui, float partialTicks) {
        // Projection 2D directe depuis ScaledResolution mis en cache : zéro allocation et zéro glClear(GL_DEPTH_BUFFER_BIT)
        // puisque le depth test est désactivé sur toute la présentation 2D (vignette, viseur et sous-rectangles HUD).
        ScaledResolution res = getCachedScaledResolution(mc);
        double w = res.getScaledWidth_double();
        double h = res.getScaledHeight_double();

        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.matrixMode(GL11.GL_PROJECTION);
        GlStateManager.loadIdentity();
        GlStateManager.ortho(0.0D, w, h, 0.0D, 1000.0D, 3000.0D);
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        GlStateManager.loadIdentity();
        GlStateManager.translate(0.0F, 0.0F, -2000.0F);

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.disableLighting();
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();

        CrosshairAccess access = (CrosshairAccess) gui;
        if (isVignetteVisible(mc)) {
            GlStateManager.enableBlend();
            access.purefps$drawVignette(mc.thePlayer.getBrightness(partialTicks), res);
            // renderVignette réactive depthMask/enableDepth en sortie : redésactive pour le viseur et le blit 2D.
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.enableAlpha();
        }

        boolean skipVanillaCrosshair = PureFPSConfig.enabled
                && PureFPSConfig.hudEnabled
                && MashFlags.customCrosshair
                && mc.gameSettings != null
                && !mc.gameSettings.hideGUI
                && (!mc.gameSettings.showDebugInfo || !MashFlags.crosshairF3Axes)
                && !hasUnknownOverlayListeners(lastFrameNs);
        if (!skipVanillaCrosshair) {
            access.purefps$drawCrosshair(res.getScaledWidth(), res.getScaledHeight());
        }

        int fbW = target.framebufferWidth;
        int fbH = target.framebufferHeight;
        int texW = target.framebufferTextureWidth;
        int texH = target.framebufferTextureHeight;
        boolean dimsMatch = (compositeFbW == fbW && compositeFbH == fbH
                && compositeTexW == texW && compositeTexH == texH);

        if (!dimsMatch || compositeRectCount > 0) {
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.disableAlpha();
            GlStateManager.enableBlend();
            // Les couleurs de la texture sont déjà multipliées par leur transparence.
            GlStateManager.tryBlendFuncSeparate(1, 771, 0, 1);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
            GlStateManager.enableTexture2D();
            GlStateManager.bindTexture(target.framebufferTexture);

            if (dimsMatch
                    && presentGlState == 1
                    && presentProgram > 0
                    && compositeVbo > 0
                    && uploadedRectCount == compositeRectCount
                    && uploadedFbW == fbW
                    && uploadedFbH == fbH
                    && uploadedTexW == texW
                    && uploadedTexH == texH) {
                int vertCount = compositeRectCount * 6;
                boolean vaoBound = false;
                boolean vboBound = false;
                boolean clientStatesEnabled = false;
                try {
                    GL20.glUseProgram(presentProgram);
                    if (compositeVao > 0) {
                        GlStateCache.bindVertexArray(compositeVao);
                        vaoBound = true;
                        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, vertCount);
                    } else {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, compositeVbo);
                        vboBound = true;
                        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                        clientStatesEnabled = true;
                        GL11.glVertexPointer(2, GL11.GL_FLOAT, 16, 0L);
                        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 16, 8L);
                        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, vertCount);
                    }
                } finally {
                    if (vaoBound) {
                        GlStateCache.unbindVertexArray();
                    }
                    if (clientStatesEnabled) {
                        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                    }
                    if (vboBound) {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    }
                    GL20.glUseProgram(0);
                }
            } else {
                drawCompositeTessellatorFallback(w, h, fbW, fbH, texW, texH, dimsMatch);
            }

            GlStateManager.bindTexture(0);
        }

        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.disableBlend();
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.enableDepth();
    }

    /**
     * Détruit proprement le FBO hors écran et les ressources GL (VAO/VBO/shader) du cache HUD
     * (libère jusqu'à 32 Mo de VRAM en 4K) et réinitialise les références de monde / ScaledResolution.
     * Sûr hors contexte OpenGL.
     */
    public static void cleanup() {
        capturing = false;
        contentValid = false;
        lastCaptureNs = 0L;
        lastWorld = null;
        cachedScaledRes = null;
        cachedScaledW = -1;
        cachedScaledH = -1;
        cachedScaledGuiScale = Integer.MIN_VALUE;
        cachedScaledUnicode = false;
        compositeRectCount = 0;
        compositeFbW = -1;
        compositeFbH = -1;
        compositeTexW = -1;
        compositeTexH = -1;
        uploadedRectCount = -1;
        uploadedFbW = -1;
        uploadedFbH = -1;
        uploadedTexW = -1;
        uploadedTexH = -1;
        gridAxisFbW = -1;
        gridAxisFbH = -1;
        lastOverlayListenerCheckNs = 0L;

        Framebuffer fbo = target;
        target = null;
        boolean hasDisplay = false;
        try {
            hasDisplay = BorderlessWindowHelper.isCachedDisplayCreated() || Display.isCreated();
        } catch (Exception | LinkageError ignored) {
        }
        if (hasDisplay) {
            compositeVao = GlStateCache.deleteVaoSafe(compositeVao);
            compositeVbo = GlStateCache.deleteBufferSafe(compositeVbo);
            presentProgram = GlStateCache.deleteProgramSafe(presentProgram);
            if (fbo != null) {
                try {
                    fbo.deleteFramebuffer();
                    GlStateCache.invalidateFramebuffer();
                } catch (Exception | LinkageError ignored) {
                }
            }
        } else {
            compositeVao = -1;
            compositeVbo = -1;
            presentProgram = 0;
        }
        presentGlState = 0;
    }

    /** Facteur source du canal alpha qui garde une transparence exacte dans la texture. */
    public static int alphaSource(int dst) {
        return dst == 1 ? 0 : 1;
    }

    /** Facteur destination du canal alpha qui garde une transparence exacte dans la texture. */
    public static int alphaDest(int dst) {
        return dst == 1 ? 1 : (dst == 0 ? 0 : 771);
    }
}
