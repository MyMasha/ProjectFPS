package dev.purefps.gui;

import dev.purefps.client.ClientEventBridge;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.client.ui.SmoothFontRenderer;
import dev.purefps.client.ui.UiThemePalette;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.HudCache;
import dev.purefps.module.HudSnapEngine;
import dev.purefps.module.MashCategory;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashHudRenderer;
import dev.purefps.module.MashModule;
import dev.purefps.module.MashModules;
import dev.purefps.module.MashSetting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.util.ChatAllowedCharacters;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import java.awt.Color;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Menu des modules MashClient (touche RSHIFT) — style minimaliste Opti Client multi-thèmes :
 * - Fenêtre centrale matte sur micro-grille subtile avec bordure hairline 1px nette.
 * - Barre supérieure unifiée : marque, onglets pilules (All / HUD / PvP / Visual / Hypixel / World / Perf),
 *   recherche instantanée, sélecteur de thème interactif (6 thèmes live), Edit HUD et fermeture.
 * - Grille 4 colonnes de cartes sobres (icône fine, titre, interrupteur pilule animé, description, engrenage)
 *   avec inspecteur de réglages latéral et éditeur HUD magnétique intégré.
 */
public class GuiMashClientMenu extends GuiScreen {

    private final GuiScreen parentScreen;

    private enum NavTab {
        ALL("All", "Tous", null),
        HUD("HUD", "HUD", MashCategory.HUD),
        PVP("PvP", "PvP", MashCategory.PVP),
        VISUAL("Visual", "Visuel", MashCategory.VISUAL),
        HYPIXEL("Hypixel", "Hypixel", MashCategory.HYPIXEL),
        WORLD("World", "Monde", MashCategory.WORLD),
        PERF("Perf", "Perf", MashCategory.ENGINE);

        final String labelEn;
        final String labelFr;
        final MashCategory category;

        NavTab(String labelEn, String labelFr, MashCategory category) {
            this.labelEn = labelEn;
            this.labelFr = labelFr;
            this.category = category;
        }

        String label() {
            return PureFPSConfig.isEnglish() ? labelEn : labelFr;
        }
    }

    private static final NavTab[] NAV_TABS = NavTab.values();
    private static final PureFPSProfile[] FOOTER_PROFILES = {
            PureFPSProfile.FPS, PureFPSProfile.BALANCED, PureFPSProfile.QUALITY
    };
    private static final String[] PROFILE_NAMES_EN = {"FPS", "Balanced", "Quality"};
    private static final String[] PROFILE_NAMES_FR = {"FPS", "Équilibré", "Qualité"};

    private static NavTab persistedTab = NavTab.ALL;
    private static String persistedSearch = "";

    private NavTab currentTab = persistedTab != null ? persistedTab : NavTab.ALL;
    private String searchQuery = persistedSearch != null ? persistedSearch : "";
    private boolean searchFocused = false;
    private boolean themePopoverOpen = false;
    private List<MashModule> filteredModules = new ArrayList<MashModule>();

    private float gridScroll = 0.0F;
    private float gridScrollTarget = 0.0F;
    private float gridMaxScroll = 0.0F;

    private float inspectorScroll = 0.0F;
    private float inspectorScrollTarget = 0.0F;
    private float inspectorMaxScroll = 0.0F;

    private MashModule inspectedModule = null;
    private MashSetting.NumberSetting activeDraggingSlider = null;
    private float activeSliderX = 0.0F;
    private float activeSliderW = 120.0F;

    private MashSetting.ColorSetting expandedColorSetting = null;
    private int activeColorDragChannel = -1;
    private float activeColorBarX = 0.0F;
    private float activeColorBarW = 120.0F;

    private MashSetting.KeybindSetting listeningKeybind = null;

    private boolean magneticSnapEnabled = true;
    private boolean hudCanvasMode = false;
    private MashModule selectedHud = null;
    private boolean draggingHud = false;
    private boolean resizingHud = false;
    private float dragOffsetX = 0.0F;
    private float dragOffsetY = 0.0F;
    private float dragOriginX = 0.0F;
    private float dragOriginY = 0.0F;
    private float resizeStartMouseX = 0.0F;
    private float resizeStartScale = 1.0F;
    private HudSnapEngine.SnapResult activeSnap = null;
    private final List<HudSnapEngine.Box> snapScratchBoxes = new ArrayList<HudSnapEngine.Box>(68);
    private final float[] tabXScratch = new float[NAV_TABS.length];
    private final float[] tabWScratch = new float[NAV_TABS.length];
    private final Map<String, Float> switchAnimMap = new HashMap<String, Float>(192);
    private final StringBuilder uiFmtSb = new StringBuilder(64);

    private float panelX;
    private float panelY;
    private float panelW;
    private float panelH;
    private float panelAlpha = 1.0F;
    private int lastHoverId = -1;
    private long openedAtMs = 0L;
    private long lastFrameNs = 0L;

    // Géométrie de la barre supérieure recalculée de manière partagée (rendu + clics)
    private float tbCloseX;
    private float tbEditHudX;
    private float tbEditHudW;
    private float tbThemeX;
    private float tbThemeW;
    private boolean tbThemeCompact;
    private float tbSearchX;
    private float tbSearchW;

    // Géométrie du pied de page recalculée de manière partagée (rendu + clics)
    private final float[] ftProfileX = new float[3];
    private final float[] ftProfileW = new float[3];
    private float ftDisableX;
    private float ftDisableW;
    private float ftLangX;
    private float ftLangW;

    private static final float TOP_BAR_H = 44.0F;
    private static final float FOOTER_H = 34.0F;
    private static final float INSPECTOR_W = 316.0F;

    private static final float HUD_BAR_W = 436.0F;
    private static final float HUD_BAR_H = 34.0F;
    private static final float HUD_BAR_Y = 14.0F;
    private static final float HUD_DONE_BTN_W = 86.0F;
    private static final float HUD_SNAP_BTN_W = 120.0F;

    private static final float GRID_PAD_X = 14.0F;
    private static final float GRID_PAD_Y = 12.0F;
    private static final float CARD_H = 62.0F;
    private static final float CARD_GAP_X = 8.0F;
    private static final float CARD_GAP_Y = 8.0F;

    private static final float POPOVER_W = 176.0F;
    private static final float POPOVER_ROW_H = 26.0F;
    private static final float POPOVER_PAD = 6.0F;

    public GuiMashClientMenu(GuiScreen parentScreen) {
        this.parentScreen = parentScreen;
    }

    public GuiMashClientMenu(GuiScreen parentScreen, boolean focusHudTab) {
        this.parentScreen = parentScreen;
        if (focusHudTab) {
            this.currentTab = NavTab.HUD;
            persistedTab = NavTab.HUD;
        }
    }

    public static GuiMashClientMenu openHudEditor(GuiScreen parentScreen) {
        return new GuiMashClientMenu(parentScreen, true);
    }

    private void resetDragAndInputState(boolean clearKeybind) {
        this.draggingHud = false;
        this.resizingHud = false;
        this.activeSnap = null;
        this.activeDraggingSlider = null;
        this.activeColorDragChannel = -1;
        if (clearKeybind) {
            this.listeningKeybind = null;
        }
    }

    private void openInspector(MashModule m) {
        this.inspectedModule = m;
        this.inspectorScroll = 0.0F;
        this.inspectorScrollTarget = 0.0F;
        this.expandedColorSetting = null;
        this.activeDraggingSlider = null;
        this.activeColorDragChannel = -1;
        this.listeningKeybind = null;
    }

    private void closeMenu() {
        MashAudioEngine.playMenuClose();
        if (this.mc != null) {
            this.mc.displayGuiScreen(this.parentScreen);
        }
    }

    private void exitHudCanvasMode() {
        if (this.draggingHud || this.resizingHud) {
            MashModules.saveAsyncIfDirty();
        }
        this.hudCanvasMode = false;
        this.draggingHud = false;
        this.resizingHud = false;
        this.activeSnap = null;
    }

    private void clearSearchQuery(boolean keepFocus) {
        this.searchQuery = "";
        this.searchFocused = keepFocus;
        rebuildFilteredList();
    }

    /**
     * Source de vérité UNIQUE du nombre de colonnes de la grille (partagée entre rendu, clics et scroll).
     */
    private int getGridColumns() {
        if (this.inspectedModule != null) {
            return this.panelW >= 960.0F ? 3 : 2;
        }
        return this.panelW >= 820.0F ? 4 : 3;
    }

    private float getGridX() {
        return this.panelX + GRID_PAD_X;
    }

    private float getGridY() {
        return this.panelY + TOP_BAR_H + GRID_PAD_Y;
    }

    private float getGridW() {
        float insp = (this.inspectedModule != null) ? INSPECTOR_W : 0.0F;
        return this.panelW - insp - GRID_PAD_X * 2.0F;
    }

    private float getGridH() {
        return this.panelH - TOP_BAR_H - FOOTER_H - GRID_PAD_Y * 2.0F;
    }

    private float getInspectorX() {
        return this.panelX + this.panelW - INSPECTOR_W;
    }

    private boolean isInsideInspector(float dmx, float dmy) {
        float bodyTop = this.panelY + TOP_BAR_H;
        float bodyH = this.panelH - TOP_BAR_H - FOOTER_H;
        return NanoUiRenderer.inside(dmx, dmy, getInspectorX(), bodyTop, INSPECTOR_W, bodyH);
    }

    private float getThemePopoverX() {
        float ideal = this.tbThemeX + this.tbThemeW - POPOVER_W;
        float minX = this.panelX + 10.0F;
        float maxX = this.panelX + this.panelW - POPOVER_W - 10.0F;
        return NanoUiRenderer.clamp(ideal, minX, maxX);
    }

    private float getThemePopoverY() {
        return this.panelY + TOP_BAR_H + 4.0F;
    }

    private float getThemePopoverH() {
        return POPOVER_PAD * 2.0F + UiThemePalette.ALL.length * POPOVER_ROW_H;
    }

    private static boolean isCtrlShortcutHeld() {
        return isCtrlKeyDown()
                && !Keyboard.isKeyDown(Keyboard.KEY_LMENU)
                && !Keyboard.isKeyDown(Keyboard.KEY_RMENU);
    }

    private static float smoothScroll(float current, float target) {
        float next = current + (target - current) * 0.32F;
        return Math.abs(target - next) < 0.1F ? target : next;
    }

    private static int shadowArgb(UiThemePalette theme, float alpha) {
        int base = theme.light ? 0x2609090B : 0xB8000000;
        return NanoUiRenderer.mulAlpha(base, alpha);
    }

    private float stepSwitchAnim(String key, boolean active, float dt) {
        float target = active ? 1.0F : 0.0F;
        Float prev = this.switchAnimMap.get(key);
        if (prev == null) {
            this.switchAnimMap.put(key, target);
            return target;
        }
        float cur = prev.floatValue();
        float diff = target - cur;
        if (Math.abs(diff) < 0.005F) {
            if (cur != target) {
                this.switchAnimMap.put(key, target);
            }
            return target;
        }
        float next = cur + diff * Math.min(1.0F, dt * 18.0F);
        this.switchAnimMap.put(key, next);
        return next;
    }

    private void computeDesktopLayout(float dw, float dh) {
        this.panelW = Math.min(1060.0F, Math.max(820.0F, dw - 84.0F));
        this.panelH = Math.min(592.0F, Math.max(460.0F, dh - 72.0F));
        this.panelX = (dw - this.panelW) * 0.5F;
        this.panelY = (dh - this.panelH) * 0.5F;
    }

    private void computeTopBarLayout(SmoothFontRenderer smallF, SmoothFontRenderer boldSmallF, UiThemePalette theme) {
        boolean en = PureFPSConfig.isEnglish();
        float brandTextW = boldSmallF.getStringWidth("MASH CLIENT");
        float curX = this.panelX + 36.0F + brandTextW + 14.0F;
        for (int i = 0; i < NAV_TABS.length; i++) {
            float tw = smallF.getStringWidth(NAV_TABS[i].label()) + 16.0F;
            this.tabXScratch[i] = curX;
            this.tabWScratch[i] = tw;
            curX += tw + 3.0F;
        }
        float tabsEndX = curX;

        this.tbCloseX = this.panelX + this.panelW - 14.0F - 24.0F;
        this.tbEditHudW = en ? 68.0F : 76.0F;
        this.tbEditHudX = this.tbCloseX - 6.0F - this.tbEditHudW;

        this.tbThemeCompact = this.panelW < 950.0F;
        this.tbThemeW = this.tbThemeCompact
                ? 28.0F
                : NanoUiRenderer.clamp(smallF.getStringWidth(theme.displayName) + 28.0F, 76.0F, 114.0F);
        this.tbThemeX = this.tbEditHudX - 6.0F - this.tbThemeW;

        float availSearch = (this.tbThemeX - 6.0F) - (tabsEndX + 10.0F);
        this.tbSearchW = NanoUiRenderer.clamp(availSearch, 108.0F, 196.0F);
        this.tbSearchX = this.tbThemeX - 6.0F - this.tbSearchW;
    }

    private void computeFooterLayout(SmoothFontRenderer smallF) {
        boolean en = PureFPSConfig.isEnglish();
        uiFmtSb.setLength(0);
        uiFmtSb.append(MashModules.getActiveCount())
                .append(" / ")
                .append(MashModules.getAll().size())
                .append(en ? " enabled" : " actifs");
        float countW = smallF.getStringWidth(uiFmtSb.toString());

        float curX = this.panelX + 16.0F + countW + 14.0F;
        String[] profNames = en ? PROFILE_NAMES_EN : PROFILE_NAMES_FR;
        for (int i = 0; i < 3; i++) {
            float pw = smallF.getStringWidth(profNames[i]) + 14.0F;
            this.ftProfileX[i] = curX;
            this.ftProfileW[i] = pw;
            curX += pw + 3.0F;
        }

        curX += 8.0F;
        String disTxt = en ? "Disable all" : "Tout désactiver";
        this.ftDisableX = curX;
        this.ftDisableW = smallF.getStringWidth(disTxt) + 12.0F;

        this.ftLangX = this.ftDisableX + this.ftDisableW + 8.0F;
        this.ftLangW = 30.0F;
    }

    @Override
    public void initGui() {
        this.openedAtMs = System.currentTimeMillis();
        this.lastFrameNs = System.nanoTime();
        this.themePopoverOpen = false;
        this.lastHoverId = -1;
        resetDragAndInputState(true);
        Keyboard.enableRepeatEvents(true);
        MashModules.ensureRegistered();
        rebuildFilteredList();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        resetDragAndInputState(true);
        this.themePopoverOpen = false;
        persistedTab = this.currentTab;
        persistedSearch = this.searchQuery;
        MashModules.saveAsyncIfDirty();
        PureFPSConfig.saveIfDirty();
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    public boolean isCanvasPeekActive() {
        return this.hudCanvasMode || this.draggingHud || this.resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB);
    }

    private void rebuildFilteredList() {
        this.filteredModules = MashModules.filter(this.currentTab.category, false, false, this.searchQuery);
        this.gridScroll = 0.0F;
        this.gridScrollTarget = 0.0F;
    }

    @Override
    public void handleMouseInput() throws IOException {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0 && !draggingHud && !resizingHud && !hudCanvasMode && !themePopoverOpen) {
            float dw = NanoUiRenderer.desktopWidth(this.mc);
            float dh = NanoUiRenderer.desktopHeight(this.mc);
            computeDesktopLayout(dw, dh);
            float dmx = NanoUiRenderer.desktopEventMouseX(this.mc);
            float dmy = NanoUiRenderer.desktopEventMouseY(this.mc);
            float delta = (wheel > 0 ? -54.0F : 54.0F);

            if (inspectedModule != null && isInsideInspector(dmx, dmy)) {
                inspectorScrollTarget = NanoUiRenderer.clamp(inspectorScrollTarget + delta, 0.0F, inspectorMaxScroll);
            } else if (NanoUiRenderer.inside(dmx, dmy, getGridX(), getGridY(), getGridW(), getGridH())) {
                gridScrollTarget = NanoUiRenderer.clamp(gridScrollTarget + delta, 0.0F, gridMaxScroll);
            }
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        ScaledResolution sr = new ScaledResolution(this.mc);
        NanoUiRenderer.setScaleFactor(sr.getScaleFactor());

        long nowNs = System.nanoTime();
        float dt = this.lastFrameNs == 0L ? 0.016F : (float) ((nowNs - this.lastFrameNs) * 1.0E-9D);
        this.lastFrameNs = nowNs;
        if (!Float.isFinite(dt) || dt < 0.001F || dt > 0.1F) {
            dt = 0.016F;
        }

        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float dmx = NanoUiRenderer.desktopMouseX(this.mc);
        float dmy = NanoUiRenderer.desktopMouseY(this.mc);
        computeDesktopLayout(dw, dh);

        if ((draggingHud || resizingHud || activeDraggingSlider != null || activeColorDragChannel >= 0)
                && Mouse.isCreated() && !Mouse.isButtonDown(0)) {
            resetDragAndInputState(false);
            MashModules.saveAsyncIfDirty();
        }

        if (selectedHud != null && !selectedHud.isEnabled()) {
            selectedHud = null;
            draggingHud = false;
            resizingHud = false;
            activeSnap = null;
        }
        if (draggingHud && selectedHud != null) {
            updateHudMagneticDrag(mouseX, mouseY);
        } else if (resizingHud && selectedHud != null && selectedHud.hudScale != null) {
            float dx = (mouseX - resizeStartMouseX) / 80.0F;
            selectedHud.hudScale.set(resizeStartScale + dx);
        }

        if (activeDraggingSlider != null) {
            float frac = (dmx - activeSliderX) / Math.max(1.0F, activeSliderW);
            activeDraggingSlider.setFraction(frac);
        } else if (activeColorDragChannel >= 0 && expandedColorSetting != null) {
            applyColorSliderFraction(expandedColorSetting, activeColorDragChannel,
                    NanoUiRenderer.clamp01((dmx - activeColorBarX) / Math.max(1.0F, activeColorBarW)));
        }

        gridScroll = smoothScroll(gridScroll, gridScrollTarget);
        inspectorScroll = smoothScroll(inspectorScroll, inspectorScrollTarget);

        boolean canvasPeek = hudCanvasMode || draggingHud || resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB);
        float targetAlpha = hudCanvasMode ? 0.0F : ((draggingHud || resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB)) ? 0.10F : 1.0F);
        panelAlpha += (targetAlpha - panelAlpha) * Math.min(1.0F, dt * 18.0F);

        // Fond plein écran discret (laisse les widgets HUD visibles en mode peek/canvas)
        NanoUiRenderer.beginBatch();
        int backdropCol = canvasPeek
                ? NanoUiRenderer.mulAlpha(theme.canvasBg, 0.22F)
                : NanoUiRenderer.mulAlpha(theme.canvasBg, panelAlpha * 0.88F);
        NanoUiRenderer.drawRoundedRect(-2.0F, -2.0F, this.width + 4.0F, this.height + 4.0F, 0.0F, backdropCol, 0, 0.0F);
        NanoUiRenderer.endBatch();

        String selId = selectedHud != null ? selectedHud.getId() : null;
        MashHudRenderer.renderOverlay(this.mc, sr, true, selId, draggingHud || resizingHud);
        renderHudInteractiveSelectionAndSnapGuides(mouseX, mouseY, canvasPeek, theme);

        NanoUiRenderer.beginDesktopViewport(this.mc);
        try {
            if (panelAlpha > 0.025F) {
                renderDesktopStudioWindow(dw, dh, dmx, dmy, panelAlpha, dt, theme);
            }
            if (hudCanvasMode) {
                renderHudCanvasFloatingBar(dw, dmx, dmy, theme);
            }
        } finally {
            NanoUiRenderer.endDesktopViewport();
        }

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void renderHudCanvasFloatingBar(float dw, float dmx, float dmy, UiThemePalette theme) {
        float bw = HUD_BAR_W;
        float bh = HUD_BAR_H;
        float bx = (dw - bw) * 0.5F;
        float by = HUD_BAR_Y;
        float doneBtnX = bx + 5.0F;
        float snapBtnX = bx + bw - HUD_SNAP_BTN_W - 5.0F;
        boolean doneHov = NanoUiRenderer.inside(dmx, dmy, doneBtnX, by + 4.0F, HUD_DONE_BTN_W, 26.0F);
        boolean snapHov = NanoUiRenderer.inside(dmx, dmy, snapBtnX, by + 4.0F, HUD_SNAP_BTN_W, 26.0F);

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawShadow(bx, by, bw, bh, 17.0F, 12.0F, shadowArgb(theme, 0.85F));
        NanoUiRenderer.drawRoundedRect(bx, by, bw, bh, 17.0F, theme.shellBg, theme.shellBorder, 1.0F);

        int doneBg = doneHov ? NanoUiRenderer.lerpColor(theme.accent, theme.textPrimary, 0.12F) : theme.accent;
        NanoUiRenderer.drawRoundedRect(doneBtnX, by + 4.0F, HUD_DONE_BTN_W, 26.0F, 13.0F, doneBg, 0, 0.0F);

        int snapBg = magneticSnapEnabled ? theme.accentSoft : theme.pillBg;
        int snapBrd = magneticSnapEnabled
                ? (snapHov ? theme.accent : theme.cardBorderActive)
                : (snapHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(snapBtnX, by + 4.0F, HUD_SNAP_BTN_W, 26.0F, 13.0F, snapBg, snapBrd, 1.0F);
        NanoUiRenderer.endBatch();

        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        boolean en = PureFPSConfig.isEnglish();
        boldSmallF.drawCentered(en ? "Done" : "Terminer", doneBtnX + HUD_DONE_BTN_W * 0.5F, by + 11.5F, theme.textOnAccent, false);
        float hintCenterX = (doneBtnX + HUD_DONE_BTN_W + snapBtnX) * 0.5F;
        smallF.drawCentered(
                en ? "Drag HUD widgets  \u00B7  SHIFT: Axis" : "Glisser les widgets  \u00B7  SHIFT : Axe",
                hintCenterX, by + 11.5F, theme.textSecondary, false
        );
        smallF.drawCentered(
                magneticSnapEnabled ? (en ? "Snap: ON" : "Aimant : ON") : (en ? "Snap: OFF" : "Aimant : OFF"),
                snapBtnX + HUD_SNAP_BTN_W * 0.5F, by + 11.5F,
                magneticSnapEnabled ? theme.accent : theme.textMuted, false
        );
    }

    private void updateHudMagneticDrag(int mouseX, int mouseY) {
        float rawX = mouseX - dragOffsetX;
        float rawY = mouseY - dragOffsetY;
        float w = selectedHud.getScaledHudW();
        float h = selectedHud.getScaledHudH();
        boolean shiftAxis = isShiftKeyDown();

        if (!magneticSnapEnabled && !shiftAxis) {
            float cx = NanoUiRenderer.clamp(rawX, 1.0F, Math.max(1.0F, this.width - w - 1.0F));
            float cy = NanoUiRenderer.clamp(rawY, 1.0F, Math.max(1.0F, this.height - h - 1.0F));
            selectedHud.setHudPos(cx, cy);
            activeSnap = null;
            return;
        }

        snapScratchBoxes.clear();
        if (magneticSnapEnabled) {
            List<MashModule> hudMods = MashModules.getHudModules();
            for (int i = 0; i < hudMods.size(); i++) {
                MashModule m = hudMods.get(i);
                if (m.isEnabled() && m != selectedHud) {
                    snapScratchBoxes.add(new HudSnapEngine.Box(
                            m.getId(), m.getHudX(), m.getHudY(), m.getScaledHudW(), m.getScaledHudH()));
                }
            }
        }

        float radius = magneticSnapEnabled ? HudSnapEngine.DEFAULT_SNAP_RADIUS : 0.0F;
        activeSnap = HudSnapEngine.computeSnap(
                selectedHud.getId(),
                rawX,
                rawY,
                w,
                h,
                dragOriginX,
                dragOriginY,
                shiftAxis,
                this.width,
                this.height,
                snapScratchBoxes,
                radius
        );
        selectedHud.setHudPos(activeSnap.x, activeSnap.y);
    }

    private void renderHudInteractiveSelectionAndSnapGuides(int mouseX, int mouseY, boolean showAllOutlines, UiThemePalette theme) {
        List<MashModule> hudMods = MashModules.getHudModules();
        MashModule hoveredHud = (!draggingHud && !resizingHud) ? hitTestHudOutsideOrCanvas(mouseX, mouseY) : null;

        NanoUiRenderer.beginBatch();

        if ((draggingHud || resizingHud) && activeSnap != null) {
            int centerCore = NanoUiRenderer.withAlpha(theme.accent, 0xEE);
            int centerGlow = NanoUiRenderer.withAlpha(theme.accent, 0x40);
            int alignCore = NanoUiRenderer.withAlpha(theme.textPrimary, 0xCC);
            int alignGlow = NanoUiRenderer.withAlpha(theme.textPrimary, 0x2C);
            if (activeSnap.hasVerticalGuide) {
                int glow = activeSnap.verticalIsGlueOrCenter ? centerGlow : alignGlow;
                int core = activeSnap.verticalIsGlueOrCenter ? centerCore : alignCore;
                NanoUiRenderer.drawLine(activeSnap.verticalLineX, activeSnap.vMinY, activeSnap.verticalLineX, activeSnap.vMaxY, 3.0F, glow);
                NanoUiRenderer.drawLine(activeSnap.verticalLineX, activeSnap.vMinY, activeSnap.verticalLineX, activeSnap.vMaxY, 1.0F, core);
            }
            if (activeSnap.hasHorizontalGuide) {
                int glow = activeSnap.horizontalIsGlueOrCenter ? centerGlow : alignGlow;
                int core = activeSnap.horizontalIsGlueOrCenter ? centerCore : alignCore;
                NanoUiRenderer.drawLine(activeSnap.hMinX, activeSnap.horizontalLineY, activeSnap.hMaxX, activeSnap.horizontalLineY, 3.0F, glow);
                NanoUiRenderer.drawLine(activeSnap.hMinX, activeSnap.horizontalLineY, activeSnap.hMaxX, activeSnap.horizontalLineY, 1.0F, core);
            }
        }

        if (showAllOutlines) {
            int outlineCol = NanoUiRenderer.withAlpha(theme.textMuted, 0x66);
            for (int i = 0; i < hudMods.size(); i++) {
                MashModule m = hudMods.get(i);
                if (!m.isEnabled() || m == selectedHud) {
                    continue;
                }
                NanoUiRenderer.drawRoundedRect(
                        m.getHudX() - 1.0F,
                        m.getHudY() - 1.0F,
                        m.getScaledHudW() + 2.0F,
                        m.getScaledHudH() + 2.0F,
                        5.0F,
                        0x00000000,
                        outlineCol,
                        1.0F
                );
            }
        }

        if (hoveredHud != null && hoveredHud != selectedHud) {
            NanoUiRenderer.drawRoundedRect(
                    hoveredHud.getHudX() - 1.5F,
                    hoveredHud.getHudY() - 1.5F,
                    hoveredHud.getScaledHudW() + 3.0F,
                    hoveredHud.getScaledHudH() + 3.0F,
                    5.5F,
                    NanoUiRenderer.withAlpha(theme.accent, 0x18),
                    NanoUiRenderer.withAlpha(theme.accent, 0xB8),
                    1.2F
            );
        }

        String coordBadge = null;
        float badgeX = 0.0F;
        float badgeY = 0.0F;
        float badgeW = 0.0F;

        if (selectedHud != null && selectedHud.isEnabled()) {
            float sx = selectedHud.getHudX();
            float sy = selectedHud.getHudY();
            float sw = selectedHud.getScaledHudW();
            float sh = selectedHud.getScaledHudH();

            NanoUiRenderer.drawRoundedRect(
                    sx - 2.0F,
                    sy - 2.0F,
                    sw + 4.0F,
                    sh + 4.0F,
                    6.0F,
                    NanoUiRenderer.withAlpha(theme.accent, 0x18),
                    NanoUiRenderer.withAlpha(theme.accent, 0xEE),
                    1.4F
            );
            NanoUiRenderer.drawCircle(sx + sw + 1.5F, sy + sh + 1.5F, 3.3F, theme.accent);
            NanoUiRenderer.drawCircle(sx + sw + 1.5F, sy + sh + 1.5F, 1.4F, theme.textOnAccent);

            int scaleCents = Math.round(selectedHud.getScale() * 100.0F);
            int scaleFrac = Math.abs(scaleCents % 100);
            uiFmtSb.setLength(0);
            uiFmtSb.append(selectedHud.getDisplayName()).append("  \u00B7  ")
                    .append(Math.round(sx)).append(", ").append(Math.round(sy))
                    .append("  (").append(scaleCents / 100).append('.');
            if (scaleFrac < 10) {
                uiFmtSb.append('0');
            }
            uiFmtSb.append(scaleFrac).append("x)");
            coordBadge = uiFmtSb.toString();
            badgeW = SmoothFontRenderer.small().getStringWidth(coordBadge) + 12.0F;
            badgeX = NanoUiRenderer.clamp(sx + sw * 0.5F - badgeW * 0.5F, 4.0F, Math.max(4.0F, this.width - badgeW - 4.0F));
            badgeY = (sy > 20.0F) ? (sy - 16.5F) : (sy + sh + 5.0F);
            NanoUiRenderer.drawRoundedRect(badgeX, badgeY, badgeW, 13.5F, 4.5F, theme.shellBg, theme.shellBorder, 1.0F);
        }

        NanoUiRenderer.endBatch();

        if (coordBadge != null) {
            SmoothFontRenderer smallHud = SmoothFontRenderer.small();
            smallHud.beginBatch();
            smallHud.drawCentered(coordBadge, badgeX + badgeW * 0.5F, badgeY + 3.0F, theme.textPrimary, false);
            smallHud.endBatch();
        }
    }

    private void renderDesktopStudioWindow(
            float dw,
            float dh,
            float dmx,
            float dmy,
            float alpha,
            float dt,
            UiThemePalette theme
    ) {
        float px = this.panelX;
        float py = this.panelY;
        float pw = this.panelW;
        float ph = this.panelH;
        boolean hasInspector = this.inspectedModule != null;
        boolean interactive = alpha > 0.72F;
        boolean mainInteractive = interactive && !this.themePopoverOpen;
        boolean en = PureFPSConfig.isEnglish();

        SmoothFontRenderer cardTitleF = SmoothFontRenderer.uiCardTitle();
        SmoothFontRenderer bodyF = SmoothFontRenderer.uiBody();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();

        computeTopBarLayout(smallF, boldSmallF, theme);
        computeFooterLayout(smallF);

        int hoveredElement = -1;

        NanoUiRenderer.beginBatch();

        // Micro-grille subtile style Opti Client sur tout l'arrière-plan
        NanoUiRenderer.drawMicroGrid(0.0F, 0.0F, dw, dh, 34.0F, NanoUiRenderer.mulAlpha(theme.gridLine, alpha));

        // Coque centrale flottante matte + ombre douce + bordure hairline 1px
        NanoUiRenderer.drawShadow(px, py, pw, ph, 10.0F, 22.0F, shadowArgb(theme, alpha));
        NanoUiRenderer.drawRoundedRect(
                px, py, pw, ph, 10.0F,
                NanoUiRenderer.mulAlpha(theme.shellBg, alpha),
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha),
                1.0F
        );

        // Séparateurs hairline 1px haut (barre supérieure) et bas (pied de page)
        NanoUiRenderer.drawLine(px + 1.0F, py + TOP_BAR_H, px + pw - 1.0F, py + TOP_BAR_H, 1.0F,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        NanoUiRenderer.drawLine(px + 1.0F, py + ph - FOOTER_H, px + pw - 1.0F, py + ph - FOOTER_H, 1.0F,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));

        // Marque gauche (anneau géométrique minimaliste Opti)
        float topMidY = py + TOP_BAR_H * 0.5F;
        NanoUiRenderer.drawBrandMark(px + 23.0F, topMidY, 13.0F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));

        // Onglets pilules horizontaux : All / HUD / PvP / Visual / Hypixel / World / Perf
        float tabY = py + 10.0F;
        float tabH = 24.0F;
        for (int i = 0; i < NAV_TABS.length; i++) {
            float tx = this.tabXScratch[i];
            float tw = this.tabWScratch[i];
            boolean sel = this.currentTab == NAV_TABS[i];
            boolean hov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, tx, tabY, tw, tabH);
            if (hov) {
                hoveredElement = 1000 + i;
            }
            if (sel) {
                NanoUiRenderer.drawRoundedRect(
                        tx, tabY, tw, tabH, 6.0F,
                        NanoUiRenderer.mulAlpha(theme.pillBgActive, alpha),
                        0, 0.0F
                );
            } else if (hov) {
                NanoUiRenderer.drawRoundedRect(
                        tx, tabY, tw, tabH, 6.0F,
                        NanoUiRenderer.mulAlpha(theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                        1.0F
                );
            }
        }

        // Champ de recherche compact dans la barre supérieure
        float ctrlY = py + 9.0F;
        float ctrlH = 26.0F;
        boolean searchHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX, ctrlY, this.tbSearchW, ctrlH);
        int searchBrd = this.searchFocused ? theme.inputBorderFocus : (searchHov ? theme.cardBorderHover : theme.inputBorder);
        NanoUiRenderer.drawRoundedRect(
                this.tbSearchX, ctrlY, this.tbSearchW, ctrlH, 6.0F,
                NanoUiRenderer.mulAlpha(theme.inputBg, alpha),
                NanoUiRenderer.mulAlpha(searchBrd, alpha),
                1.0F
        );
        NanoUiRenderer.drawSearchIcon(
                this.tbSearchX + 13.0F, topMidY, 10.5F,
                NanoUiRenderer.mulAlpha(this.searchFocused ? theme.textPrimary : theme.textMuted, alpha)
        );
        if (!this.searchQuery.isEmpty()) {
            boolean clrHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX + this.tbSearchW - 21.0F, ctrlY + 4.0F, 18.0F, 18.0F);
            if (clrHov) {
                hoveredElement = 2001;
            }
            NanoUiRenderer.drawRoundedRect(
                    this.tbSearchX + this.tbSearchW - 21.0F, ctrlY + 4.0F, 18.0F, 18.0F, 9.0F,
                    NanoUiRenderer.mulAlpha(clrHov ? theme.cardBgHover : theme.pillBg, alpha), 0, 0.0F
            );
            NanoUiRenderer.drawCloseIcon(
                    this.tbSearchX + this.tbSearchW - 12.0F, topMidY, 7.5F,
                    NanoUiRenderer.mulAlpha(clrHov ? theme.textPrimary : theme.textMuted, alpha)
            );
        }

        // Sélecteur de thème compact (pastille couleur + nom du thème)
        boolean themeBtnHov = interactive && NanoUiRenderer.inside(dmx, dmy, this.tbThemeX, ctrlY, this.tbThemeW, ctrlH);
        if (themeBtnHov) {
            hoveredElement = 2002;
        }
        int themeBtnBg = (this.themePopoverOpen || themeBtnHov) ? theme.cardBgHover : theme.pillBg;
        int themeBtnBrd = this.themePopoverOpen ? theme.inputBorderFocus : (themeBtnHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(
                this.tbThemeX, ctrlY, this.tbThemeW, ctrlH, 6.0F,
                NanoUiRenderer.mulAlpha(themeBtnBg, alpha),
                NanoUiRenderer.mulAlpha(themeBtnBrd, alpha),
                1.0F
        );
        float swatchCx = this.tbThemeCompact ? (this.tbThemeX + this.tbThemeW * 0.5F) : (this.tbThemeX + 12.0F);
        NanoUiRenderer.drawCircle(swatchCx, topMidY, 4.4F, NanoUiRenderer.mulAlpha(theme.accent, alpha));
        NanoUiRenderer.drawRing(swatchCx, topMidY, 4.6F, 1.0F, NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha));

        // Bouton Edit HUD sobre hairline 1px
        boolean editHudHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbEditHudX, ctrlY, this.tbEditHudW, ctrlH);
        if (editHudHov) {
            hoveredElement = 2003;
        }
        NanoUiRenderer.drawRoundedRect(
                this.tbEditHudX, ctrlY, this.tbEditHudW, ctrlH, 6.0F,
                NanoUiRenderer.mulAlpha(editHudHov ? theme.cardBgHover : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(editHudHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                1.0F
        );

        // Bouton Fermer ×
        boolean closeHov = interactive && NanoUiRenderer.inside(dmx, dmy, this.tbCloseX, ctrlY + 1.0F, 24.0F, 24.0F);
        if (closeHov) {
            hoveredElement = 2004;
        }
        if (closeHov) {
            NanoUiRenderer.drawRoundedRect(
                    this.tbCloseX, ctrlY + 1.0F, 24.0F, 24.0F, 6.0F,
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.danger, 0x2A), alpha),
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.danger, 0x88), alpha),
                    1.0F
            );
        }
        NanoUiRenderer.drawCloseIcon(
                this.tbCloseX + 12.0F, topMidY, 9.5F,
                NanoUiRenderer.mulAlpha(closeHov ? theme.danger : theme.textSecondary, alpha)
        );

        // Pied de page : sélecteur de profils, Disable all, langue, keycaps RShift & /
        float footY = py + ph - FOOTER_H;
        float footBtnY = footY + 7.0F;
        float footBtnH = 20.0F;
        PureFPSProfile activeProf = PureFPSConfig.activeProfile;
        for (int i = 0; i < 3; i++) {
            float bx = this.ftProfileX[i];
            float bw = this.ftProfileW[i];
            boolean sel = activeProf == FOOTER_PROFILES[i];
            boolean hov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, bx, footBtnY, bw, footBtnH);
            if (hov) {
                hoveredElement = 4000 + i;
            }
            if (sel || hov) {
                NanoUiRenderer.drawRoundedRect(
                        bx, footBtnY, bw, footBtnH, 5.0F,
                        NanoUiRenderer.mulAlpha(sel ? theme.pillBg : theme.cardBgHover, alpha),
                        NanoUiRenderer.mulAlpha(sel ? theme.cardBorderHover : theme.cardBorder, alpha),
                        1.0F
                );
            }
        }

        boolean disHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.ftDisableX, footBtnY, this.ftDisableW, footBtnH);
        if (disHov) {
            hoveredElement = 4010;
            NanoUiRenderer.drawRoundedRect(
                    this.ftDisableX, footBtnY, this.ftDisableW, footBtnH, 5.0F,
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.danger, 0x22), alpha),
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.danger, 0x66), alpha),
                    1.0F
            );
        }

        boolean langHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.ftLangX, footBtnY, this.ftLangW, footBtnH);
        if (langHov) {
            hoveredElement = 4011;
        }
        NanoUiRenderer.drawRoundedRect(
                this.ftLangX, footBtnY, this.ftLangW, footBtnH, 5.0F,
                NanoUiRenderer.mulAlpha(langHov ? theme.cardBgHover : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(langHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                1.0F
        );

        // Keycaps de raccourcis à droite du pied de page (exact style Image 1)
        int menuKeyCode = ClientEventBridge.MENU_KEY.getKeyCode();
        String menuKeyLabel = (menuKeyCode == Keyboard.KEY_RSHIFT) ? "RShift" : GameSettings.getKeyDisplayString(menuKeyCode);
        String toggleLbl = en ? "toggle" : "menu";
        String searchLbl = en ? "search" : "recherche";
        float searchLblW = smallF.getStringWidth(searchLbl);
        float slashKeyW = 18.0F;
        float toggleLblW = smallF.getStringWidth(toggleLbl);
        float rshiftKeyW = Math.max(42.0F, smallF.getStringWidth(menuKeyLabel) + 12.0F);
        float rightEdge = px + pw - 16.0F;
        float searchLblX = rightEdge - searchLblW;
        float slashKeyX = searchLblX - slashKeyW - 5.0F;
        float toggleLblX = slashKeyX - toggleLblW - 12.0F;
        float rshiftKeyX = toggleLblX - rshiftKeyW - 5.0F;
        float keycapY = footY + 8.0F;

        NanoUiRenderer.drawRoundedRect(
                rshiftKeyX, keycapY, rshiftKeyW, 18.0F, 4.0F,
                NanoUiRenderer.mulAlpha(theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.drawRoundedRect(
                slashKeyX, keycapY, slashKeyW, 18.0F, 4.0F,
                NanoUiRenderer.mulAlpha(theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                1.0F
        );

        // Séparateur vertical de l'inspecteur droit lorsqu'il est ouvert
        if (hasInspector) {
            float ix = getInspectorX();
            NanoUiRenderer.drawRoundedRect(
                    ix, py + TOP_BAR_H + 1.0F, INSPECTOR_W - 1.0F, ph - TOP_BAR_H - FOOTER_H - 2.0F, 0.0F,
                    NanoUiRenderer.mulAlpha(theme.cardBg, alpha * 0.55F), 0, 0.0F
            );
            NanoUiRenderer.drawLine(ix, py + TOP_BAR_H, ix, py + ph - FOOTER_H, 1.0F,
                    NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        }

        NanoUiRenderer.endBatch();

        // Textes barre supérieure
        boldSmallF.beginBatch();
        boldSmallF.drawString("MASH CLIENT", px + 36.0F, py + 16.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
        boldSmallF.endBatch();

        smallF.beginBatch();
        for (int i = 0; i < NAV_TABS.length; i++) {
            boolean sel = this.currentTab == NAV_TABS[i];
            boolean hov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tabXScratch[i], tabY, this.tabWScratch[i], tabH);
            int col = sel ? theme.textOnAccent : (hov ? theme.textPrimary : theme.textSecondary);
            smallF.drawCentered(
                    NAV_TABS[i].label(),
                    this.tabXScratch[i] + this.tabWScratch[i] * 0.5F,
                    tabY + (tabH - smallF.getHeight()) * 0.5F + 0.5F,
                    NanoUiRenderer.mulAlpha(col, alpha),
                    false
            );
        }

        // Texte champ de recherche
        String searchDisplay;
        int searchCol;
        if (this.searchQuery.isEmpty() && !this.searchFocused) {
            searchDisplay = en ? "Search mods..." : "Rechercher...";
            searchCol = theme.textMuted;
        } else {
            boolean showCaret = this.searchFocused && ((System.currentTimeMillis() / 460L) & 1L) == 0L;
            searchDisplay = showCaret ? (this.searchQuery + "|") : this.searchQuery;
            searchCol = theme.textPrimary;
        }
        float maxSearchTxtW = this.tbSearchW - (this.searchQuery.isEmpty() ? 28.0F : 46.0F);
        smallF.drawString(
                smallF.trimToWidth(searchDisplay, maxSearchTxtW),
                this.tbSearchX + 23.0F,
                ctrlY + (ctrlH - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(searchCol, alpha)
        );

        // Nom du thème sur le bouton sélecteur (si non compact)
        if (!this.tbThemeCompact) {
            smallF.drawString(
                    smallF.trimToWidth(theme.displayName, this.tbThemeW - 24.0F),
                    this.tbThemeX + 21.0F,
                    ctrlY + (ctrlH - smallF.getHeight()) * 0.5F + 0.5F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha)
            );
        }

        // Label Edit HUD
        smallF.drawCentered(
                en ? "Edit HUD" : "Éditer HUD",
                this.tbEditHudX + this.tbEditHudW * 0.5F,
                ctrlY + (ctrlH - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, alpha),
                false
        );

        // Textes pied de page
        float footTxtY = footY + (FOOTER_H - smallF.getHeight()) * 0.5F + 0.5F;
        uiFmtSb.setLength(0);
        uiFmtSb.append(MashModules.getActiveCount())
                .append(" / ")
                .append(MashModules.getAll().size())
                .append(en ? " enabled" : " actifs");
        smallF.drawString(uiFmtSb.toString(), px + 16.0F, footTxtY, NanoUiRenderer.mulAlpha(theme.textMuted, alpha));

        String[] profNames = en ? PROFILE_NAMES_EN : PROFILE_NAMES_FR;
        for (int i = 0; i < 3; i++) {
            boolean sel = activeProf == FOOTER_PROFILES[i];
            int pCol = sel ? theme.textPrimary : theme.textMuted;
            smallF.drawCentered(profNames[i], this.ftProfileX[i] + this.ftProfileW[i] * 0.5F, footTxtY,
                    NanoUiRenderer.mulAlpha(pCol, alpha), false);
        }

        smallF.drawCentered(
                en ? "Disable all" : "Tout désactiver",
                this.ftDisableX + this.ftDisableW * 0.5F,
                footTxtY,
                NanoUiRenderer.mulAlpha(disHov ? theme.danger : theme.textMuted, alpha),
                false
        );
        smallF.drawCentered(
                en ? "EN" : "FR",
                this.ftLangX + this.ftLangW * 0.5F,
                footTxtY,
                NanoUiRenderer.mulAlpha(langHov ? theme.textPrimary : theme.textSecondary, alpha),
                false
        );

        // Labels keycaps droite
        float kcTxtY = keycapY + (18.0F - smallF.getHeight()) * 0.5F + 0.5F;
        smallF.drawCentered(menuKeyLabel, rshiftKeyX + rshiftKeyW * 0.5F, kcTxtY, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), false);
        smallF.drawString(toggleLbl, toggleLblX, footTxtY, NanoUiRenderer.mulAlpha(theme.textMuted, alpha));
        smallF.drawCentered("/", slashKeyX + slashKeyW * 0.5F, kcTxtY, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), false);
        smallF.drawString(searchLbl, searchLblX, footTxtY, NanoUiRenderer.mulAlpha(theme.textMuted, alpha));
        smallF.endBatch();

        // Grille 4 colonnes (ou 2/3 colonnes quand l'inspecteur est ouvert)
        float gridX = getGridX();
        float gridY = getGridY();
        float gridW = getGridW();
        float gridH = getGridH();

        NanoUiRenderer.enableDesktopScissor(this.mc, gridX - 2.0F, gridY, gridW + 8.0F, gridH);
        int hoveredCard = -1;
        try {
            hoveredCard = renderModuleCardsGrid(gridX, gridY, gridW, gridH, dmx, dmy, alpha, dt, theme, boldSmallF, bodyF, smallF);
        } finally {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
        if (hoveredCard >= 0 && !this.themePopoverOpen) {
            hoveredElement = hoveredCard;
        }

        // Inspecteur de réglages latéral droit
        if (hasInspector) {
            float ix = getInspectorX();
            float iy = py + TOP_BAR_H + 4.0F;
            float iw = INSPECTOR_W - 4.0F;
            float ih = ph - TOP_BAR_H - FOOTER_H - 8.0F;
            NanoUiRenderer.enableDesktopScissor(this.mc, ix, iy, iw, ih);
            try {
                renderSubSettingsInspector(ix, iy, iw, ih, dmx, dmy, alpha, dt, theme, cardTitleF, smallF);
            } finally {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }
        }

        // Popover interactif des 6 thèmes (au premier plan au-dessus de tout)
        if (this.themePopoverOpen) {
            int popHover = renderThemePopover(dmx, dmy, alpha, theme, smallF);
            if (popHover >= 0) {
                hoveredElement = 3000 + popHover;
            }
        }

        if (hoveredElement != this.lastHoverId) {
            if (hoveredElement >= 0) {
                MashAudioEngine.playHover();
            }
            this.lastHoverId = hoveredElement;
        }
    }

    private int renderThemePopover(float dmx, float dmy, float alpha, UiThemePalette activeTheme, SmoothFontRenderer smallF) {
        float popX = getThemePopoverX();
        float popY = getThemePopoverY();
        float popH = getThemePopoverH();
        UiThemePalette[] all = UiThemePalette.ALL;
        int hoveredRow = -1;

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawShadow(popX, popY, POPOVER_W, popH, 8.0F, 16.0F, shadowArgb(activeTheme, alpha));
        NanoUiRenderer.drawRoundedRect(
                popX, popY, POPOVER_W, popH, 8.0F,
                NanoUiRenderer.mulAlpha(activeTheme.shellBg, alpha),
                NanoUiRenderer.mulAlpha(activeTheme.shellBorder, alpha),
                1.0F
        );

        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            boolean sel = (opt == activeTheme);
            boolean hov = NanoUiRenderer.inside(dmx, dmy, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F);
            if (hov) {
                hoveredRow = i;
            }
            if (sel || hov) {
                NanoUiRenderer.drawRoundedRect(
                        popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F, 5.5F,
                        NanoUiRenderer.mulAlpha(sel ? activeTheme.accentSoft : activeTheme.cardBgHover, alpha),
                        NanoUiRenderer.mulAlpha(sel ? activeTheme.cardBorderActive : 0, alpha),
                        sel ? 1.0F : 0.0F
                );
            }
            // Double pastille : surface du thème + accent du thème
            float cy = ry + (POPOVER_ROW_H - 2.0F) * 0.5F;
            NanoUiRenderer.drawCircle(popX + 18.0F, cy, 5.2F, NanoUiRenderer.mulAlpha(opt.shellBg, alpha));
            NanoUiRenderer.drawRing(popX + 18.0F, cy, 5.3F, 1.0F, NanoUiRenderer.mulAlpha(activeTheme.cardBorderHover, alpha));
            NanoUiRenderer.drawCircle(popX + 27.0F, cy, 4.0F, NanoUiRenderer.mulAlpha(opt.accent, alpha));
            NanoUiRenderer.drawRing(popX + 27.0F, cy, 4.1F, 0.9F, NanoUiRenderer.mulAlpha(activeTheme.cardBorder, alpha));

            if (sel) {
                NanoUiRenderer.drawCheckIcon(popX + POPOVER_W - 18.0F, cy, 9.5F, NanoUiRenderer.mulAlpha(activeTheme.accent, alpha));
            }
        }
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            boolean sel = (opt == activeTheme);
            int txtCol = (sel || hoveredRow == i) ? activeTheme.textPrimary : activeTheme.textSecondary;
            smallF.drawString(
                    opt.displayName,
                    popX + 38.0F,
                    ry + (POPOVER_ROW_H - 2.0F - smallF.getHeight()) * 0.5F + 0.5F,
                    NanoUiRenderer.mulAlpha(txtCol, alpha)
            );
        }
        smallF.endBatch();

        return hoveredRow;
    }

    private int renderModuleCardsGrid(
            float gx,
            float gy,
            float gw,
            float gh,
            float dmx,
            float dmy,
            float alpha,
            float dt,
            UiThemePalette theme,
            SmoothFontRenderer boldSmallF,
            SmoothFontRenderer bodyF,
            SmoothFontRenderer smallF
    ) {
        int cols = getGridColumns();
        float cardW = (gw - CARD_GAP_X * (cols - 1)) / (float) cols;

        int total = filteredModules.size();
        int rows = (total + cols - 1) / cols;
        float rowStride = CARD_H + CARD_GAP_Y;
        float contentH = rows * rowStride;
        gridMaxScroll = Math.max(0.0F, contentH - gh + 4.0F);
        gridScrollTarget = NanoUiRenderer.clamp(gridScrollTarget, 0.0F, gridMaxScroll);
        gridScroll = NanoUiRenderer.clamp(gridScroll, 0.0F, gridMaxScroll);

        int firstRow = Math.max(0, (int) Math.floor((gridScroll - 2.0F) / rowStride));
        int lastRow = Math.min(Math.max(0, rows - 1), (int) Math.ceil((gridScroll + gh + 2.0F) / rowStride));
        int startIdx = Math.min(total, firstRow * cols);
        int endIdx = Math.min(total, (lastRow + 1) * cols);

        boolean mouseInViewport = alpha > 0.72F && !this.themePopoverOpen && NanoUiRenderer.inside(dmx, dmy, gx, gy, gw, gh);
        int hoveredIdx = -1;

        NanoUiRenderer.beginBatch();
        for (int i = startIdx; i < endIdx; i++) {
            int col = i % cols;
            int row = i / cols;
            float cx = gx + col * (cardW + CARD_GAP_X);
            float cy = gy + row * rowStride - gridScroll;
            if (cy + CARD_H < gy - 2.0F || cy > gy + gh + 2.0F) {
                continue;
            }

            MashModule m = filteredModules.get(i);
            boolean on = m.isEnabled();
            boolean inspected = inspectedModule == m;
            boolean hov = mouseInViewport && NanoUiRenderer.inside(dmx, dmy, cx, cy, cardW, CARD_H);
            if (hov) {
                hoveredIdx = i;
            }

            int cardBg;
            int cardBrd;
            if (inspected) {
                cardBg = theme.cardBgActive;
                cardBrd = theme.accent;
            } else if (on) {
                cardBg = hov ? theme.cardBgHover : theme.cardBgActive;
                cardBrd = hov ? theme.cardBorderHover : theme.cardBorderActive;
            } else {
                cardBg = hov ? theme.cardBgHover : theme.cardBg;
                cardBrd = hov ? theme.cardBorderHover : theme.cardBorder;
            }

            NanoUiRenderer.drawRoundedRect(
                    cx, cy, cardW, CARD_H, 7.5F,
                    NanoUiRenderer.mulAlpha(cardBg, alpha),
                    NanoUiRenderer.mulAlpha(cardBrd, alpha),
                    1.0F
            );

            // Icône fine géométrique en haut à gauche
            int iconCol = inspected ? theme.accent : (on ? theme.textPrimary : (hov ? theme.textSecondary : theme.textMuted));
            NanoUiRenderer.drawModuleIcon(
                    m.getId(), m.getCategory(),
                    cx + 18.0F, cy + 19.0F, 11.5F,
                    NanoUiRenderer.mulAlpha(iconCol, alpha)
            );

            // Interrupteur pilule animé en haut à droite
            float anim = stepSwitchAnim("mod:" + m.getId(), on, dt);
            float swX = cx + cardW - 38.0F;
            float swY = cy + 12.0F;
            boolean swHov = hov && NanoUiRenderer.inside(dmx, dmy, swX - 2.0F, swY - 2.0F, 32.0F, 18.5F);
            NanoUiRenderer.drawPillSwitch(swX, swY, 28.0F, 14.5F, anim, swHov || hov, theme, alpha);

            // Icône engrenage discrète en bas à droite
            float gearX = cx + cardW - 28.0F;
            float gearY = cy + 36.0F;
            boolean gearHov = hov && NanoUiRenderer.inside(dmx, dmy, gearX - 2.0F, gearY - 2.0F, 22.0F, 22.0F);
            if (gearHov || inspected) {
                NanoUiRenderer.drawRoundedRect(
                        gearX, gearY, 18.0F, 18.0F, 5.0F,
                        NanoUiRenderer.mulAlpha(inspected ? theme.accentSoft : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(inspected ? theme.cardBorderActive : theme.cardBorder, alpha),
                        1.0F
                );
            }
            int gearCol = inspected ? theme.accent : (gearHov ? theme.textPrimary : theme.textMuted);
            NanoUiRenderer.drawGearIcon(gearX + 9.0F, gearY + 9.0F, 9.5F, NanoUiRenderer.mulAlpha(gearCol, alpha));
        }

        if (gridMaxScroll > 4.0F) {
            float sbTrackX = gx + gw + 3.0F;
            float thumbH = Math.max(24.0F, gh * (gh / (contentH + 1.0F)));
            float thumbY = gy + (gh - thumbH) * (gridScroll / gridMaxScroll);
            NanoUiRenderer.drawRoundedRect(
                    sbTrackX, thumbY, 2.8F, thumbH, 1.4F,
                    NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha), 0, 0.0F
            );
        }
        NanoUiRenderer.endBatch();

        // Titres des cartes
        boldSmallF.beginBatch();
        for (int i = startIdx; i < endIdx; i++) {
            int col = i % cols;
            int row = i / cols;
            float cx = gx + col * (cardW + CARD_GAP_X);
            float cy = gy + row * rowStride - gridScroll;
            if (cy + CARD_H < gy - 2.0F || cy > gy + gh + 2.0F) {
                continue;
            }
            MashModule m = filteredModules.get(i);
            int titleCol = m.isEnabled() ? theme.textPrimary : theme.textSecondary;
            String title = boldSmallF.trimToWidth(m.getDisplayName(), cardW - 76.0F);
            boldSmallF.drawString(title, cx + 31.0F, cy + 13.5F, NanoUiRenderer.mulAlpha(titleCol, alpha));
        }
        boldSmallF.endBatch();

        if (total == 0) {
            bodyF.drawCentered(
                    (PureFPSConfig.isEnglish() ? "No mods matching \"" : "Aucun résultat pour \"") + searchQuery + "\"",
                    gx + gw * 0.5F, gy + gh * 0.44F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false
            );
        }

        // Descriptions discrètes en bas à gauche
        smallF.beginBatch();
        for (int i = startIdx; i < endIdx; i++) {
            int col = i % cols;
            int row = i / cols;
            float cx = gx + col * (cardW + CARD_GAP_X);
            float cy = gy + row * rowStride - gridScroll;
            if (cy + CARD_H < gy - 2.0F || cy > gy + gh + 2.0F) {
                continue;
            }
            MashModule m = filteredModules.get(i);
            String desc = smallF.trimToWidth(m.getDescription(), cardW - 44.0F);
            smallF.drawString(desc, cx + 12.0F, cy + 40.5F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha));
        }
        smallF.endBatch();

        return hoveredIdx;
    }

    private void renderSubSettingsInspector(
            float ix,
            float iy,
            float iw,
            float ih,
            float dmx,
            float dmy,
            float alpha,
            float dt,
            UiThemePalette theme,
            SmoothFontRenderer cardTitleF,
            SmoothFontRenderer smallF
    ) {
        MashModule mod = inspectedModule;
        if (mod == null) {
            return;
        }

        boolean interactive = alpha > 0.72F && !this.themePopoverOpen;
        boolean isCrosshair = (mod == MashModules.MOD_CROSSHAIR);
        float headerBlockH = isCrosshair ? 108.0F : 66.0F;
        float listY = iy + headerBlockH;
        float listH = ih - headerBlockH - 38.0F;

        NanoUiRenderer.beginBatch();
        float swAnim = stepSwitchAnim("insp:" + mod.getId(), mod.isEnabled(), dt);
        boolean swHov = interactive && NanoUiRenderer.inside(dmx, dmy, ix + iw - 66.0F, iy + 9.0F, 32.0F, 20.0F);
        NanoUiRenderer.drawPillSwitch(ix + iw - 64.0F, iy + 11.5F, 28.0F, 14.5F, swAnim, swHov, theme, alpha);

        boolean clsHov = interactive && NanoUiRenderer.inside(dmx, dmy, ix + iw - 28.0F, iy + 8.0F, 22.0F, 22.0F);
        NanoUiRenderer.drawRoundedRect(
                ix + iw - 28.0F, iy + 8.0F, 22.0F, 22.0F, 6.0F,
                NanoUiRenderer.mulAlpha(clsHov ? NanoUiRenderer.withAlpha(theme.danger, 0x26) : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(clsHov ? NanoUiRenderer.withAlpha(theme.danger, 0x88) : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.drawCloseIcon(ix + iw - 17.0F, iy + 19.0F, 8.5F,
                NanoUiRenderer.mulAlpha(clsHov ? theme.danger : theme.textSecondary, alpha));

        if (isCrosshair) {
            float prevX = ix + 12.0F;
            float prevY = iy + 64.0F;
            float prevW = iw - 20.0F;
            float prevH = 36.0F;
            NanoUiRenderer.drawRoundedRect(prevX, prevY, prevW, prevH, 7.0F,
                    NanoUiRenderer.mulAlpha(theme.inputBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.cardBorder, alpha), 1.0F);
            drawMiniCrosshairPreview(prevX + prevW * 0.5F, prevY + prevH * 0.5F, alpha);
        }

        NanoUiRenderer.drawLine(ix + 12.0F, listY - 3.0F, ix + iw - 8.0F, listY - 3.0F, 1.0F,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        NanoUiRenderer.endBatch();

        cardTitleF.drawString(
                cardTitleF.trimToWidth(mod.getDisplayName(), iw - 84.0F),
                ix + 12.0F, iy + 9.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha)
        );
        String subLine = PureFPSConfig.isEnglish()
                ? (mod.getCategory().getDisplayName() + (mod.isHudWidget() ? "  \u00B7  HUD Widget" : "  \u00B7  Module"))
                : (mod.getEnglishName() + "  \u00B7  " + mod.getCategory().getDisplayName());
        smallF.drawString(
                smallF.trimToWidth(subLine, iw - 84.0F),
                ix + 12.0F, iy + 27.5F, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha)
        );
        smallF.drawString(
                smallF.trimToWidth(mod.getDescription(), iw - 20.0F),
                ix + 12.0F, iy + 43.5F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha)
        );

        List<MashSetting> settings = mod.getSettings();
        float totalH = 10.0F;
        for (int i = 0; i < settings.size(); i++) {
            totalH += getSettingRowHeight(settings.get(i));
        }
        inspectorMaxScroll = Math.max(0.0F, totalH - listH);
        inspectorScrollTarget = NanoUiRenderer.clamp(inspectorScrollTarget, 0.0F, inspectorMaxScroll);
        inspectorScroll = NanoUiRenderer.clamp(inspectorScroll, 0.0F, inspectorMaxScroll);

        NanoUiRenderer.enableDesktopScissor(this.mc, ix, listY, iw, listH);

        float curY = listY + 5.0F - inspectorScroll;
        NanoUiRenderer.beginBatch();
        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                NanoUiRenderer.drawRoundedRect(
                        ix + 12.0F, curY, iw - 18.0F, rowH - 5.0F, 7.0F,
                        NanoUiRenderer.mulAlpha(theme.cardBg, alpha),
                        NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                        1.0F
                );
                drawSettingShapes(s, ix + 12.0F, curY, iw - 18.0F, dmx, dmy, alpha, dt, theme);
            }
            curY += rowH;
        }
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        curY = listY + 5.0F - inspectorScroll;
        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                drawSettingLabels(smallF, s, ix + 12.0F, curY, iw - 18.0F, alpha, theme);
            }
            curY += rowH;
        }
        smallF.endBatch();

        NanoUiRenderer.enableDesktopScissor(this.mc, ix, iy, iw, ih);
        float resetY = iy + ih - 31.0F;
        boolean resetHov = interactive && NanoUiRenderer.inside(dmx, dmy, ix + 12.0F, resetY, iw - 18.0F, 25.0F);
        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawRoundedRect(
                ix + 12.0F, resetY, iw - 18.0F, 25.0F, 6.5F,
                NanoUiRenderer.mulAlpha(resetHov ? NanoUiRenderer.withAlpha(theme.danger, 0x22) : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(resetHov ? NanoUiRenderer.withAlpha(theme.danger, 0x88) : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.endBatch();

        smallF.drawCentered(
                PureFPSConfig.isEnglish() ? "Reset defaults" : "Réinitialiser",
                ix + 12.0F + (iw - 18.0F) * 0.5F, resetY + 7.5F,
                NanoUiRenderer.mulAlpha(resetHov ? theme.danger : theme.textSecondary, alpha), false
        );
    }

    private void drawMiniCrosshairPreview(float cx, float cy, float alpha) {
        int col = NanoUiRenderer.mulAlpha(MashModules.col("pvp_crosshair", "color", System.currentTimeMillis(), 0xFFFFFFFF), alpha);
        float sz = Math.min(11.0F, MashFlags.crosshairSize * 1.4F);
        float gap = Math.min(7.0F, MashFlags.crosshairGap * 1.4F);
        float th = Math.min(3.2F, MashFlags.crosshairThickness * 1.3F);
        int shape = MashFlags.crosshairShape;
        if (shape == 0 || shape == 1) {
            NanoUiRenderer.drawRoundedRect(cx - gap - sz, cy - th * 0.5F, sz, th, 0.5F, col, 0, 0.0F);
            NanoUiRenderer.drawRoundedRect(cx + gap, cy - th * 0.5F, sz, th, 0.5F, col, 0, 0.0F);
            NanoUiRenderer.drawRoundedRect(cx - th * 0.5F, cy - gap - sz, th, sz, 0.5F, col, 0, 0.0F);
            NanoUiRenderer.drawRoundedRect(cx - th * 0.5F, cy + gap, th, sz, 0.5F, col, 0, 0.0F);
            if (shape == 1) {
                NanoUiRenderer.drawCircle(cx, cy, th * 0.7F, col);
            }
        } else if (shape == 2) {
            NanoUiRenderer.drawCircle(cx, cy, Math.max(1.8F, sz * 0.45F), col);
        } else if (shape == 3) {
            NanoUiRenderer.drawRing(cx, cy, Math.max(3.5F, sz), th * NanoUiRenderer.getScaleFactor(), col);
        } else if (shape == 4) {
            NanoUiRenderer.drawLine(cx, cy, cx - sz, cy + sz, th, col);
            NanoUiRenderer.drawLine(cx, cy, cx + sz, cy + sz, th, col);
        } else {
            NanoUiRenderer.drawRoundedRect(cx - sz, cy - sz, sz * 2.0F, sz * 2.0F, 1.0F, 0, col, th * NanoUiRenderer.getScaleFactor());
        }
    }

    private float getSettingRowHeight(MashSetting s) {
        if (s instanceof MashSetting.NumberSetting) {
            return 46.0F;
        }
        if (s instanceof MashSetting.ColorSetting) {
            return (expandedColorSetting == s) ? 118.0F : 36.0F;
        }
        return 36.0F;
    }

    private void drawSettingShapes(
            MashSetting s,
            float rx,
            float ry,
            float rw,
            float dmx,
            float dmy,
            float alpha,
            float dt,
            UiThemePalette theme
    ) {
        if (s instanceof MashSetting.BooleanSetting) {
            MashSetting.BooleanSetting bs = (MashSetting.BooleanSetting) s;
            float anim = stepSwitchAnim("set:" + (inspectedModule != null ? inspectedModule.getId() : "") + ":" + bs.getId(), bs.get(), dt);
            NanoUiRenderer.drawPillSwitch(
                    rx + rw - 36.0F, ry + 8.0F, 28.0F, 14.5F, anim,
                    NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, 31.0F), theme, alpha
            );
        } else if (s instanceof MashSetting.NumberSetting) {
            MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
            float sx = rx + 10.0F;
            float sw = rw - 20.0F;
            boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 21.0F, sw + 8.0F, 16.0F);
            NanoUiRenderer.drawSlider(sx, ry + 27.5F, sw, ns.getFraction(),
                    NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeDraggingSlider == ns);
        } else if (s instanceof MashSetting.ModeSetting) {
            float pillW = Math.min(122.0F, rw * 0.46F);
            float pillX = rx + rw - pillW - 8.0F;
            boolean hov = NanoUiRenderer.inside(dmx, dmy, pillX, ry + 5.0F, pillW, 21.0F);
            NanoUiRenderer.drawRoundedRect(
                    pillX, ry + 5.0F, pillW, 21.0F, 5.5F,
                    NanoUiRenderer.mulAlpha(hov ? theme.cardBgHover : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(hov ? theme.cardBorderHover : theme.cardBorder, alpha),
                    1.0F
            );
        } else if (s instanceof MashSetting.KeybindSetting) {
            MashSetting.KeybindSetting ks = (MashSetting.KeybindSetting) s;
            boolean listening = listeningKeybind == ks;
            float pillW = 84.0F;
            float pillX = rx + rw - pillW - 8.0F;
            NanoUiRenderer.drawRoundedRect(
                    pillX, ry + 5.0F, pillW, 21.0F, 5.5F,
                    NanoUiRenderer.mulAlpha(listening ? theme.accentSoft : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(listening ? theme.accent : theme.cardBorder, alpha),
                    1.0F
            );
        } else if (s instanceof MashSetting.ColorSetting) {
            MashSetting.ColorSetting cs = (MashSetting.ColorSetting) s;
            int resolved = NanoUiRenderer.mulAlpha(cs.resolveArgb(System.currentTimeMillis(), 0), alpha);
            float chX = rx + rw - 84.0F;
            NanoUiRenderer.drawRoundedRect(
                    chX, ry + 5.5F, 48.0F, 20.0F, 5.5F,
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.accentSoft : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.accent : theme.cardBorder, alpha),
                    1.0F
            );
            NanoUiRenderer.drawRoundedRect(
                    rx + rw - 30.0F, ry + 5.5F, 20.0F, 20.0F, 5.5F,
                    resolved, NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha), 1.0F
            );

            if (expandedColorSetting == cs) {
                float bx = rx + 10.0F;
                float bw = rw - 20.0F;
                int pureHue = Color.HSBtoRGB(cs.getHue(), 1.0F, 1.0F) | 0xFF000000;
                NanoUiRenderer.drawSlider(bx, ry + 40.0F, bw, cs.getHue(), NanoUiRenderer.mulAlpha(pureHue, alpha), activeColorDragChannel == 0);
                NanoUiRenderer.drawSlider(bx, ry + 59.0F, bw, cs.getSaturation(), NanoUiRenderer.mulAlpha(theme.accent, alpha), activeColorDragChannel == 1);
                NanoUiRenderer.drawSlider(bx, ry + 78.0F, bw, cs.getBrightness(), NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), activeColorDragChannel == 2);
                NanoUiRenderer.drawSlider(bx, ry + 97.0F, bw, cs.getAlpha() / 255.0F, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), activeColorDragChannel == 3);
            }
        }
    }

    private void drawSettingLabels(
            SmoothFontRenderer smallF,
            MashSetting s,
            float rx,
            float ry,
            float rw,
            float alpha,
            UiThemePalette theme
    ) {
        if (s instanceof MashSetting.BooleanSetting) {
            smallF.drawString(smallF.trimToWidth(s.getName(), rw - 52.0F), rx + 10.0F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
        } else if (s instanceof MashSetting.NumberSetting) {
            MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
            String val = ns.formatValue();
            float vw = smallF.getStringWidth(val);
            smallF.drawString(smallF.trimToWidth(s.getName(), rw - vw - 24.0F), rx + 10.0F, ry + 7.5F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            smallF.drawString(val, rx + rw - vw - 10.0F, ry + 7.5F,
                    NanoUiRenderer.mulAlpha(theme.accent, alpha));
        } else if (s instanceof MashSetting.ModeSetting) {
            MashSetting.ModeSetting ms = (MashSetting.ModeSetting) s;
            float pillW = Math.min(122.0F, rw * 0.46F);
            float pillX = rx + rw - pillW - 8.0F;
            smallF.drawString(smallF.trimToWidth(s.getName(), rw - pillW - 20.0F), rx + 10.0F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            smallF.drawCentered(smallF.trimToWidth(ms.getMode(), pillW - 10.0F), pillX + pillW * 0.5F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
        } else if (s instanceof MashSetting.KeybindSetting) {
            MashSetting.KeybindSetting ks = (MashSetting.KeybindSetting) s;
            boolean listening = listeningKeybind == ks;
            float pillW = 84.0F;
            float pillX = rx + rw - pillW - 8.0F;
            smallF.drawString(smallF.trimToWidth(s.getName(), rw - pillW - 20.0F), rx + 10.0F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            String txt = listening ? (PureFPSConfig.isEnglish() ? "Press key..." : "Touche...") : ks.getDisplayString();
            smallF.drawCentered(txt, pillX + pillW * 0.5F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(listening ? theme.accent : theme.textPrimary, alpha), false);
        } else if (s instanceof MashSetting.ColorSetting) {
            MashSetting.ColorSetting cs = (MashSetting.ColorSetting) s;
            smallF.drawString(smallF.trimToWidth(s.getName(), rw - 98.0F), rx + 10.0F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            smallF.drawCentered("Chroma", rx + rw - 60.0F, ry + 10.0F,
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.accent : theme.textMuted, alpha), false);
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        MashSetting.KeybindSetting prevListening = listeningKeybind;
        if (listeningKeybind != null && mouseButton >= 2) {
            listeningKeybind.setKeyCode(-100 + mouseButton);
            listeningKeybind = null;
            MashModules.saveAsyncIfDirty();
            MashAudioEngine.playClick();
            return;
        }
        listeningKeybind = null;

        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float dmx = NanoUiRenderer.desktopEventMouseX(this.mc);
        float dmy = NanoUiRenderer.desktopEventMouseY(this.mc);
        computeDesktopLayout(dw, dh);

        if (hudCanvasMode) {
            float bx = (dw - HUD_BAR_W) * 0.5F;
            float by = HUD_BAR_Y;
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, bx + 5.0F, by + 4.0F, HUD_DONE_BTN_W, 26.0F)) {
                exitHudCanvasMode();
                MashAudioEngine.playClick();
                return;
            }
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, bx + HUD_BAR_W - HUD_SNAP_BTN_W - 5.0F, by + 4.0F, HUD_SNAP_BTN_W, 26.0F)) {
                magneticSnapEnabled = !magneticSnapEnabled;
                MashAudioEngine.playToggle(magneticSnapEnabled);
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, bx, by, HUD_BAR_W, HUD_BAR_H)) {
                return;
            }
            if (handleHudCanvasClick(mouseX, mouseY, mouseButton)) {
                return;
            }
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }

        boolean tabPeek = Keyboard.isKeyDown(Keyboard.KEY_TAB);
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();
        computeTopBarLayout(smallF, boldSmallF, theme);
        computeFooterLayout(smallF);

        // Gestion prioritaire du popover de sélection de thème
        if (!tabPeek && this.themePopoverOpen) {
            float popX = getThemePopoverX();
            float popY = getThemePopoverY();
            float popH = getThemePopoverH();
            if (NanoUiRenderer.inside(dmx, dmy, popX, popY, POPOVER_W, popH)) {
                if (mouseButton == 0) {
                    UiThemePalette[] all = UiThemePalette.ALL;
                    for (int i = 0; i < all.length; i++) {
                        float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
                        if (NanoUiRenderer.inside(dmx, dmy, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H)) {
                            PureFPSConfig.uiTheme = all[i].id;
                            HudCache.markDirty();
                            PureFPSConfig.markDirty();
                            PureFPSConfig.saveNowIfDirty();
                            this.themePopoverOpen = false;
                            MashAudioEngine.playToggle(true);
                            return;
                        }
                    }
                }
                return;
            }
            this.themePopoverOpen = false;
            MashAudioEngine.playClick();
            return;
        }

        boolean overStudio = !tabPeek && NanoUiRenderer.inside(dmx, dmy, this.panelX, this.panelY, this.panelW, this.panelH);
        if (!overStudio) {
            this.searchFocused = false;
            if (handleHudCanvasClick(mouseX, mouseY, mouseButton)) {
                return;
            }
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }

        float py = this.panelY;
        float ctrlY = py + 9.0F;
        float ctrlH = 26.0F;

        // Bouton fermer ×
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tbCloseX, ctrlY + 1.0F, 24.0F, 24.0F)) {
            closeMenu();
            return;
        }

        // Bouton sélecteur de thème (clic gauche : ouvre popover ; clic droit : cycle rapide)
        if (NanoUiRenderer.inside(dmx, dmy, this.tbThemeX, ctrlY, this.tbThemeW, ctrlH)) {
            this.searchFocused = false;
            if (mouseButton == 1) {
                UiThemePalette.nextTheme();
                HudCache.markDirty();
                PureFPSConfig.save();
                MashAudioEngine.playToggle(true);
            } else if (mouseButton == 0) {
                this.themePopoverOpen = !this.themePopoverOpen;
                MashAudioEngine.playClick();
            }
            return;
        }

        // Bouton Edit HUD
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tbEditHudX, ctrlY, this.tbEditHudW, ctrlH)) {
            this.hudCanvasMode = true;
            this.searchFocused = false;
            this.themePopoverOpen = false;
            openInspector(null);
            MashAudioEngine.playClick();
            return;
        }

        // Champ de recherche (et bouton effacer ×)
        if (!this.searchQuery.isEmpty() && mouseButton == 0
                && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX + this.tbSearchW - 21.0F, ctrlY + 4.0F, 18.0F, 18.0F)) {
            clearSearchQuery(true);
            MashAudioEngine.playClick();
            return;
        }
        if (NanoUiRenderer.inside(dmx, dmy, this.tbSearchX, ctrlY, this.tbSearchW, ctrlH)) {
            this.searchFocused = true;
            if (mouseButton == 1) {
                clearSearchQuery(true);
            }
            MashAudioEngine.playClick();
            return;
        }
        this.searchFocused = false;

        // Onglets pilules horizontaux
        float tabY = py + 10.0F;
        for (int i = 0; i < NAV_TABS.length; i++) {
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tabXScratch[i], tabY, this.tabWScratch[i], 24.0F)) {
                this.currentTab = NAV_TABS[i];
                rebuildFilteredList();
                MashAudioEngine.playClick();
                return;
            }
        }

        // Pied de page : profils rapides (markDirty + saveNow), Disable all, langue
        float footY = py + this.panelH - FOOTER_H;
        float footBtnY = footY + 7.0F;
        float footBtnH = 20.0F;
        for (int i = 0; i < 3; i++) {
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.ftProfileX[i], footBtnY, this.ftProfileW[i], footBtnH)) {
                PureFPSConfig.applyProfile(FOOTER_PROFILES[i], true);
                PureFPSConfig.markDirty();
                PureFPSConfig.saveNowIfDirty();
                MashModules.syncFromPureConfig();
                MashModules.markDirty();
                MashModules.saveNow();
                MashAudioEngine.playClick();
                return;
            }
        }

        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.ftDisableX, footBtnY, this.ftDisableW, footBtnH)) {
            List<MashModule> allMods = MashModules.getAll();
            for (int i = 0; i < allMods.size(); i++) {
                MashModule m = allMods.get(i);
                if (m.isEnabled()) {
                    m.setEnabled(false);
                }
            }
            this.selectedHud = null;
            MashModules.markDirty();
            MashModules.saveNow();
            PureFPSConfig.saveNowIfDirty();
            MashAudioEngine.playToggle(false);
            return;
        }

        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.ftLangX, footBtnY, this.ftLangW, footBtnH)) {
            PureFPSConfig.language = PureFPSConfig.isEnglish() ? "fr" : "en";
            MashModules.syncRuntimeFlags();
            HudCache.markDirty();
            PureFPSConfig.markDirty();
            PureFPSConfig.saveNowIfDirty();
            MashAudioEngine.playToggle(PureFPSConfig.isEnglish());
            return;
        }

        // Inspecteur droit
        if (this.inspectedModule != null && isInsideInspector(dmx, dmy)) {
            handleInspectorClick(dmx, dmy, mouseButton, prevListening);
            return;
        }

        // Grille des cartes modules (utilise la MÊME géométrie et getGridColumns() que le rendu !)
        float gx = getGridX();
        float gy = getGridY();
        float gw = getGridW();
        float gh = getGridH();
        if (NanoUiRenderer.inside(dmx, dmy, gx, gy, gw, gh)) {
            int cols = getGridColumns();
            float cardW = (gw - CARD_GAP_X * (cols - 1)) / (float) cols;
            float rowStride = CARD_H + CARD_GAP_Y;

            for (int i = 0; i < filteredModules.size(); i++) {
                int col = i % cols;
                int row = i / cols;
                float cx = gx + col * (cardW + CARD_GAP_X);
                float cy = gy + row * rowStride - gridScroll;
                if (NanoUiRenderer.inside(dmx, dmy, cx, cy, cardW, CARD_H)) {
                    MashModule m = filteredModules.get(i);
                    float gearX = cx + cardW - 30.0F;
                    float gearY = cy + 34.0F;
                    boolean gearClick = mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, gearX, gearY, 24.0F, 24.0F);
                    if (mouseButton == 1 || gearClick) {
                        if (gearClick && this.inspectedModule == m) {
                            openInspector(null);
                        } else {
                            openInspector(m);
                            if (m.isHudWidget() && m.isEnabled()) {
                                this.selectedHud = m;
                            }
                        }
                        MashAudioEngine.playClick();
                        return;
                    }
                    if (mouseButton == 0) {
                        m.toggle();
                        if (m.isHudWidget()) {
                            this.selectedHud = m.isEnabled() ? m : null;
                        }
                        MashAudioEngine.playToggle(m.isEnabled());
                        return;
                    }
                }
            }
        }

        super.mouseClicked(mouseX, mouseY, mouseButton);
    }

    private boolean handleHudCanvasClick(int mouseX, int mouseY, int mouseButton) {
        MashModule hitHud = hitTestHudOutsideOrCanvas(mouseX, mouseY);
        if (hitHud != null) {
            selectedHud = hitHud;
            if (mouseButton == 1) {
                hudCanvasMode = false;
                openInspector(hitHud);
                MashAudioEngine.playClick();
                return true;
            }
            if (mouseButton == 0) {
                float hx = hitHud.getHudX() + hitHud.getScaledHudW();
                float hy = hitHud.getHudY() + hitHud.getScaledHudH();
                if (Math.abs(mouseX - hx) <= 7.0F && Math.abs(mouseY - hy) <= 7.0F) {
                    resizingHud = true;
                    resizeStartMouseX = mouseX;
                    resizeStartScale = hitHud.getScale();
                } else {
                    draggingHud = true;
                    dragOffsetX = mouseX - hitHud.getHudX();
                    dragOffsetY = mouseY - hitHud.getHudY();
                    dragOriginX = hitHud.getHudX();
                    dragOriginY = hitHud.getHudY();
                }
                MashAudioEngine.playClick();
                return true;
            }
        } else if (mouseButton == 0) {
            selectedHud = null;
        }
        return false;
    }

    private void handleInspectorClick(float dmx, float dmy, int btn, MashSetting.KeybindSetting prevListening) {
        MashModule mod = inspectedModule;
        if (mod == null) {
            return;
        }
        float ix = getInspectorX();
        float iy = panelY + TOP_BAR_H + 4.0F;
        float iw = INSPECTOR_W - 4.0F;
        float ih = panelH - TOP_BAR_H - FOOTER_H - 8.0F;

        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, ix + iw - 66.0F, iy + 9.0F, 32.0F, 20.0F)) {
            mod.toggle();
            MashAudioEngine.playToggle(mod.isEnabled());
            return;
        }
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, ix + iw - 29.0F, iy + 7.0F, 24.0F, 24.0F)) {
            openInspector(null);
            MashAudioEngine.playClick();
            return;
        }
        float resetY = iy + ih - 31.0F;
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, ix + 12.0F, resetY, iw - 18.0F, 25.0F)) {
            mod.resetSettingsToDefaults();
            this.expandedColorSetting = null;
            this.activeDraggingSlider = null;
            this.activeColorDragChannel = -1;
            this.listeningKeybind = null;
            MashModules.markDirty();
            MashModules.saveAsyncIfDirty();
            MashAudioEngine.playClick();
            return;
        }

        float headerBlockH = (mod == MashModules.MOD_CROSSHAIR) ? 108.0F : 66.0F;
        float listY = iy + headerBlockH;
        float listH = ih - headerBlockH - 38.0F;
        if (!NanoUiRenderer.inside(dmx, dmy, ix, listY, iw, listH)) {
            return;
        }

        List<MashSetting> settings = mod.getSettings();
        float curY = listY + 5.0F - inspectorScroll;
        float rx = ix + 12.0F;
        float rw = iw - 18.0F;

        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, rowH - 5.0F)) {
                if (s instanceof MashSetting.BooleanSetting && btn == 0) {
                    MashSetting.BooleanSetting bs = (MashSetting.BooleanSetting) s;
                    bs.toggle();
                    MashAudioEngine.playToggle(bs.get());
                    return;
                }
                if (s instanceof MashSetting.NumberSetting && btn == 0) {
                    MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
                    activeDraggingSlider = ns;
                    activeSliderX = rx + 10.0F;
                    activeSliderW = rw - 20.0F;
                    ns.setFraction((dmx - activeSliderX) / Math.max(1.0F, activeSliderW));
                    MashAudioEngine.playClick();
                    return;
                }
                if (s instanceof MashSetting.ModeSetting) {
                    MashSetting.ModeSetting ms = (MashSetting.ModeSetting) s;
                    if (btn == 0) {
                        ms.cycleNext();
                    } else if (btn == 1) {
                        ms.cyclePrev();
                    }
                    MashAudioEngine.playClick();
                    return;
                }
                if (s instanceof MashSetting.KeybindSetting && btn == 0) {
                    if (prevListening != s) {
                        listeningKeybind = (MashSetting.KeybindSetting) s;
                    }
                    MashAudioEngine.playClick();
                    return;
                }
                if (s instanceof MashSetting.ColorSetting) {
                    MashSetting.ColorSetting cs = (MashSetting.ColorSetting) s;
                    if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, rx + rw - 86.0F, curY + 4.0F, 52.0F, 24.0F)) {
                        cs.setChroma(!cs.isChroma());
                        MashAudioEngine.playToggle(cs.isChroma());
                        return;
                    }
                    if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, 31.0F)) {
                        expandedColorSetting = (expandedColorSetting == cs) ? null : cs;
                        activeColorDragChannel = -1;
                        MashAudioEngine.playClick();
                        return;
                    }
                    if (expandedColorSetting == cs && btn == 0) {
                        activeColorBarX = rx + 10.0F;
                        activeColorBarW = rw - 20.0F;
                        int ch = -1;
                        if (dmy >= curY + 34.0F && dmy < curY + 53.0F) {
                            ch = 0;
                        } else if (dmy >= curY + 53.0F && dmy < curY + 72.0F) {
                            ch = 1;
                        } else if (dmy >= curY + 72.0F && dmy < curY + 91.0F) {
                            ch = 2;
                        } else if (dmy >= curY + 91.0F) {
                            ch = 3;
                        }
                        if (ch >= 0) {
                            activeColorDragChannel = ch;
                            applyColorSliderFraction(cs, ch,
                                    NanoUiRenderer.clamp01((dmx - activeColorBarX) / Math.max(1.0F, activeColorBarW)));
                            MashAudioEngine.playClick();
                        }
                        return;
                    }
                }
            }
            curY += rowH;
        }
    }

    private static void applyColorSliderFraction(MashSetting.ColorSetting cs, int channel, float frac) {
        float h = cs.getHue();
        float s = cs.getSaturation();
        float b = cs.getBrightness();
        int a = cs.getAlpha();
        if (channel == 0) {
            h = frac;
        } else if (channel == 1) {
            s = frac;
        } else if (channel == 2) {
            b = frac;
        } else if (channel == 3) {
            a = Math.round(frac * 255.0F);
        }
        cs.setHsbAndAlpha(h, s, b, a);
    }

    @Override
    protected void mouseReleased(int mouseX, int mouseY, int state) {
        if (draggingHud || resizingHud || activeDraggingSlider != null || activeColorDragChannel >= 0) {
            MashModules.saveAsyncIfDirty();
        }
        resetDragAndInputState(false);
        super.mouseReleased(mouseX, mouseY, state);
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (listeningKeybind != null) {
            if (keyCode == Keyboard.KEY_ESCAPE) {
                if (!Keyboard.isRepeatEvent()) {
                    listeningKeybind = null;
                    MashAudioEngine.playClick();
                }
            } else if (keyCode == Keyboard.KEY_BACK || keyCode == Keyboard.KEY_DELETE) {
                listeningKeybind.setKeyCode(Keyboard.KEY_NONE);
                listeningKeybind = null;
                MashModules.saveAsyncIfDirty();
                MashAudioEngine.playClick();
            } else if (keyCode > 0) {
                listeningKeybind.setKeyCode(keyCode);
                listeningKeybind = null;
                MashModules.saveAsyncIfDirty();
                MashAudioEngine.playClick();
            }
            return;
        }

        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (Keyboard.isRepeatEvent()) {
                return;
            }
            if (this.themePopoverOpen) {
                this.themePopoverOpen = false;
                MashAudioEngine.playClick();
                return;
            }
            if (this.expandedColorSetting != null) {
                this.expandedColorSetting = null;
                this.activeColorDragChannel = -1;
                MashAudioEngine.playClick();
                return;
            }
            if (this.inspectedModule != null) {
                openInspector(null);
                MashAudioEngine.playClick();
                return;
            }
            if (this.hudCanvasMode) {
                exitHudCanvasMode();
                MashAudioEngine.playClick();
                return;
            }
            if (!this.searchQuery.isEmpty()) {
                clearSearchQuery(false);
                MashAudioEngine.playClick();
                return;
            }
            closeMenu();
            return;
        }
        if (keyCode == ClientEventBridge.MENU_KEY.getKeyCode() && keyCode != 0) {
            if (!Keyboard.isRepeatEvent()) {
                closeMenu();
            }
            return;
        }

        if (!this.searchFocused && this.selectedHud != null && this.selectedHud.isEnabled()) {
            float step = isShiftKeyDown() ? 5.0F : 1.0F;
            if (keyCode == Keyboard.KEY_LEFT) {
                this.selectedHud.setHudPos(Math.max(1.0F, this.selectedHud.getHudX() - step), this.selectedHud.getHudY());
                return;
            }
            if (keyCode == Keyboard.KEY_RIGHT) {
                float maxX = Math.max(1.0F, this.width - this.selectedHud.getScaledHudW() - 1.0F);
                this.selectedHud.setHudPos(Math.min(maxX, this.selectedHud.getHudX() + step), this.selectedHud.getHudY());
                return;
            }
            if (keyCode == Keyboard.KEY_UP) {
                this.selectedHud.setHudPos(this.selectedHud.getHudX(), Math.max(1.0F, this.selectedHud.getHudY() - step));
                return;
            }
            if (keyCode == Keyboard.KEY_DOWN) {
                float maxY = Math.max(1.0F, this.height - this.selectedHud.getScaledHudH() - 1.0F);
                this.selectedHud.setHudPos(this.selectedHud.getHudX(), Math.min(maxY, this.selectedHud.getHudY() + step));
                return;
            }
        }

        if (!this.hudCanvasMode) {
            // Raccourci '/' style Opti Client : focus immédiat sur la barre de recherche
            if (!this.searchFocused && typedChar == '/' && !Keyboard.isRepeatEvent()) {
                this.themePopoverOpen = false;
                this.searchFocused = true;
                MashAudioEngine.playClick();
                return;
            }
            if (isCtrlShortcutHeld()) {
                if (keyCode == Keyboard.KEY_F) {
                    this.themePopoverOpen = false;
                    this.searchFocused = true;
                    if (!Keyboard.isRepeatEvent()) {
                        MashAudioEngine.playClick();
                    }
                    return;
                }
                if (keyCode == Keyboard.KEY_A || keyCode == Keyboard.KEY_BACK || keyCode == Keyboard.KEY_DELETE) {
                    if (!this.searchQuery.isEmpty()) {
                        clearSearchQuery(true);
                        if (!Keyboard.isRepeatEvent()) {
                            MashAudioEngine.playClick();
                        }
                    } else {
                        this.searchFocused = true;
                    }
                    return;
                }
                return;
            }
            if (keyCode == Keyboard.KEY_BACK) {
                if ((this.searchFocused || !Keyboard.isRepeatEvent()) && !this.searchQuery.isEmpty()) {
                    this.searchFocused = true;
                    this.searchQuery = this.searchQuery.substring(0, this.searchQuery.length() - 1);
                    rebuildFilteredList();
                }
                return;
            }
            // Empêche les touches de déplacement maintenues (ZQSD) à l'ouverture du menu RSHIFT d'écrire dans la recherche
            if (!this.searchFocused && (Keyboard.isRepeatEvent() || (System.currentTimeMillis() - this.openedAtMs) < 120L)) {
                return;
            }
            if (ChatAllowedCharacters.isAllowedCharacter(typedChar) && typedChar >= 32) {
                this.themePopoverOpen = false;
                this.searchFocused = true;
                if (this.searchQuery.length() < 42) {
                    this.searchQuery += typedChar;
                    rebuildFilteredList();
                }
                return;
            }
        }

        super.keyTyped(typedChar, keyCode);
    }

    private MashModule hitTestHudOutsideOrCanvas(int mx, int my) {
        List<MashModule> hudMods = MashModules.getHudModules();
        for (int i = hudMods.size() - 1; i >= 0; i--) {
            MashModule m = hudMods.get(i);
            if (!m.isEnabled()) {
                continue;
            }
            float x = m.getHudX();
            float y = m.getHudY();
            float w = m.getScaledHudW();
            float h = m.getScaledHudH();
            if (NanoUiRenderer.inside(mx, my, x - 2.0F, y - 2.0F, w + 7.0F, h + 7.0F)) {
                return m;
            }
        }
        return null;
    }
}
