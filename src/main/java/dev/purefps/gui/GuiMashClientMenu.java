package dev.purefps.gui;

import dev.purefps.client.ClientEventBridge;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.client.ui.SmoothFontRenderer;
import dev.purefps.client.ui.UiThemePalette;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.AdaptivePerformanceTuner;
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
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Menu des modules MashClient (touche RSHIFT) — architecture UI AAA multi-thèmes :
 * - En-tête à 2 niveaux aéré : barre supérieure (marque, recherche avec anneau focus & clear,
 *   sélecteur de thème lisible avec pastille + chevron, Style HUD, Éditer HUD, fermeture)
 *   + piste segmentée fluide avec filtre rapide « Active / Actifs » et compteur en direct.
 * - Grille adaptative de cartes élevées (bordure hairline 1px, filet spéculaire, liseré accent gauche,
 *   description 2 lignes zéro troncature, switch animé zéro-allocation, badge Global & réglages).
 * - Tiroirs latéraux Inspecteur & Global HUD Style défilables avec scrollbars visibles, fondus de bord,
 *   sections structurées et sélecteur couleur labellisé H / S / B / A + Hex + pastille Thème.
 * - Éditeur HUD flottant style Figma / Lunar avec presets d'échelle, Anti-Overlap, Aimant, Style HUD,
 *   Reset Layout sécurisé, coordonnées live et distances en pixels sur les guides magnétiques.
 */
public class GuiMashClientMenu extends GuiScreen {

    private final GuiScreen parentScreen;

    private enum NavTab {
        ALL("All", "Tous", null, false),
        ACTIVE("Active", "Actifs", null, true),
        HUD("HUD", "HUD", MashCategory.HUD, false),
        PVP("PvP", "PvP", MashCategory.PVP, false),
        VISUAL("Visual", "Visuel", MashCategory.VISUAL, false),
        HYPIXEL("Hypixel", "Hypixel", MashCategory.HYPIXEL, false),
        WORLD("World", "Monde", MashCategory.WORLD, false),
        PERF("Perf", "Perf", MashCategory.ENGINE, false);

        final String labelEn;
        final String labelFr;
        final MashCategory category;
        final boolean onlyEnabled;

        NavTab(String labelEn, String labelFr, MashCategory category, boolean onlyEnabled) {
            this.labelEn = labelEn;
            this.labelFr = labelFr;
            this.category = category;
            this.onlyEnabled = onlyEnabled;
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
    private static final String[] TIER_MODES = {"auto", "low", "mid", "high"};
    private static final float[] HUD_SCALE_PRESETS = {0.75F, 1.00F, 1.25F, 1.50F};
    private static final String[] HUD_SCALE_PRESET_LABELS = {"0.75x", "1.0x", "1.25x", "1.5x"};
    private static final String[] COLOR_CHANNEL_LABELS = {"H", "S", "B", "A"};
    private static final char[] HEX_DIGITS = "0123456789ABCDEF".toCharArray();

    private static final long OPEN_ANIM_MS = 140L;
    private static final long CONFIRM_TIMEOUT_MS = 3000L;

    private static NavTab persistedTab = NavTab.ALL;
    private static String persistedSearch = "";

    private NavTab currentTab = persistedTab != null ? persistedTab : NavTab.ALL;
    private float activeTabPos = currentTab.ordinal();
    private String searchQuery = persistedSearch != null ? persistedSearch : "";
    private boolean searchFocused = false;
    private boolean themePopoverOpen = false;
    private int themePopoverFocusIdx = -1;
    private List<MashModule> filteredModules = new ArrayList<MashModule>();

    private float gridScroll = 0.0F;
    private float gridScrollTarget = 0.0F;
    private float gridMaxScroll = 0.0F;

    private float inspectorScroll = 0.0F;
    private float inspectorScrollTarget = 0.0F;
    private float inspectorMaxScroll = 0.0F;

    private MashModule inspectedModule = null;
    private boolean globalHudPanelOpen = false;
    private float globalHudScroll = 0.0F;
    private float globalHudScrollTarget = 0.0F;
    private float globalHudMaxScroll = 0.0F;
    private int activeGlobalSliderId = -1; // 1=scale, 2=alpha, 3=borderW, 4=radius
    private float activeGlobalSliderX = 0.0F;
    private float activeGlobalSliderW = 120.0F;
    private int expandedGlobalColorSlot = -1; // 0=bg, 1=border, 2=text, 3=accent
    private int activeGlobalColorChannel = -1;
    private float activeGlobalColorBarX = 0.0F;
    private float activeGlobalColorBarW = 120.0F;
    private final float[] globalHsbScratch = new float[3];

    private MashSetting.NumberSetting activeDraggingSlider = null;
    private float activeSliderX = 0.0F;
    private float activeSliderW = 120.0F;

    private MashSetting.ColorSetting expandedColorSetting = null;
    private int activeColorDragChannel = -1;
    private float activeColorBarX = 0.0F;
    private float activeColorBarW = 120.0F;

    private MashSetting.KeybindSetting listeningKeybind = null;

    // Défilement interactif par glisser-déposer sur les 3 scrollbars (0=grille, 1=inspecteur, 2=globalHud)
    private int activeScrollbarId = -1;
    private float activeScrollbarTrackY = 0.0F;
    private float activeScrollbarTrackH = 100.0F;
    private float activeScrollbarThumbH = 24.0F;
    private float activeScrollbarGrabOffY = 0.0F;

    // Confirmations 2-étapes (3 secondes) pour actions destructives
    private long disableConfirmUntilMs = 0L;
    private long resetLayoutConfirmUntilMs = 0L;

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
    private float resizeStartMouseY = 0.0F;
    private float resizeStartBaseW = 64.0F;
    private float resizeStartBaseH = 20.0F;
    private float resizeStartScale = 1.0F;
    private HudSnapEngine.SnapResult activeSnap = null;
    private final List<HudSnapEngine.Box> snapScratchBoxes = new ArrayList<HudSnapEngine.Box>(68);

    // Animations primitives 0-allocation par frame (remplace toute clé String "mod:" + id)
    private final IdentityHashMap<MashModule, Integer> moduleIndexMap = new IdentityHashMap<MashModule, Integer>(192);
    private float[] moduleSwitchAnim = new float[192];
    private float[] moduleHoverAnim = new float[192];
    private final float[] globalSwitchAnim = new float[6]; // 0=overlap, 1=sync, 2=bg, 3=border, 4=shadow, 5=inspToggle
    private final float[] inspectorSettingAnim = new float[64];

    private final String[] descWrapScratch = new String[2];
    private final StringBuilder uiFmtSb = new StringBuilder(96);

    // Caches texte zéro-allocation en régime permanent
    private int cachedActiveTabCount = -1;
    private boolean cachedActiveTabEn = false;
    private String cachedActiveTabText = "Active";

    private int cachedFooterActive = -1;
    private int cachedFooterTotal = -1;
    private boolean cachedFooterEn = false;
    private String cachedFooterCountText = "";

    private int cachedResultCount = -1;
    private int cachedResultTotal = -1;
    private boolean cachedResultFiltered = false;
    private boolean cachedResultEn = false;
    private String cachedResultCountText = "";

    private int cachedHexArgb = 0;
    private boolean cachedHexValid = false;
    private String cachedHexText = "";

    private int cachedGlobalScalePct = -1;
    private String cachedGlobalScaleText = "100%";
    private int cachedGlobalAlphaPct = -1;
    private String cachedGlobalAlphaText = "80%";
    private float cachedGlobalBorderW = -1.0F;
    private String cachedGlobalBorderWText = "1.0px";
    private float cachedGlobalRadius = -1.0F;
    private String cachedGlobalRadiusText = "4.0px";

    private String cachedCoordModId = null;
    private int cachedCoordX = Integer.MIN_VALUE;
    private int cachedCoordY = Integer.MIN_VALUE;
    private int cachedCoordScaleCents = -1;
    private String cachedCoordBadgeText = "";

    private String pendingTooltip = null;
    private float pendingTooltipX = 0.0F;
    private float pendingTooltipY = 0.0F;

    private float panelX;
    private float panelY;
    private float panelW;
    private float panelH;
    private float panelAlpha = 1.0F;
    private int lastHoverId = -1;
    private long openedAtMs = 0L;
    private long lastFrameNs = 0L;

    // Géométrie barre supérieure (Ligne 1) partagée entre rendu et clics
    private float tbCloseX;
    private float tbEditHudX;
    private float tbEditHudW;
    private float tbHudStyleX;
    private float tbHudStyleW;
    private float tbThemeX;
    private float tbThemeW;
    private float tbSearchX;
    private float tbSearchW;

    // Géométrie piste segmentée (Ligne 2) partagée entre rendu et clics
    private float subTrackX;
    private float subTrackY;
    private float subTrackW;
    private float subTrackH;

    // Géométrie pied de page partagée entre rendu et clics
    private final float[] ftProfileX = new float[3];
    private final float[] ftProfileW = new float[3];
    private float ftTierX;
    private float ftTierW;
    private float ftDisableX;
    private float ftDisableW;
    private float ftLangX;
    private float ftLangW;

    // Géométrie dock flottant Edit HUD partagée entre rendu et clics
    private float dockX;
    private float dockY;
    private float dockW;
    private float dockDoneX;
    private float dockDoneW;
    private final float[] dockPresetX = new float[5];
    private final float[] dockPresetW = new float[5];
    private float dockOverlapX;
    private float dockOverlapW;
    private float dockSnapX;
    private float dockSnapW;
    private float dockStyleX;
    private float dockStyleW;
    private float dockResetX;
    private float dockResetW;

    // Géométrie bouton d'état vide (Effacer recherche / Voir tous)
    private float emptyCtaX;
    private float emptyCtaY;
    private float emptyCtaW;
    private float emptyCtaH;
    private boolean emptyCtaVisible = false;
    private float currentOpenSlideY = 0.0F;

    private static final String TIER_TIP_LOW_EN = "Hardware profile: LOW (LMB/RMB to switch)";
    private static final String TIER_TIP_MID_EN = "Hardware profile: MID (LMB/RMB to switch)";
    private static final String TIER_TIP_HIGH_EN = "Hardware profile: HIGH (LMB/RMB to switch)";
    private static final String TIER_TIP_LOW_FR = "Profil matériel : LOW (Clic gauche/droit pour changer)";
    private static final String TIER_TIP_MID_FR = "Profil matériel : MID (Clic gauche/droit pour changer)";
    private static final String TIER_TIP_HIGH_FR = "Profil matériel : HIGH (Clic gauche/droit pour changer)";

    private static final float MODAL_TARGET_W = 804.0F;
    private static final float MODAL_TARGET_H = 484.0F;

    private static final float TOP_BAR_H = 36.0F;
    private static final float TOP_CTRL_Y_OFF = 7.0F;
    private static final float TOP_CTRL_H = 22.0F;
    private static final float TOP_CLOSE_W = 22.0F;

    private static final float SUB_BAR_H = 30.0F;
    private static final float HEADER_H = TOP_BAR_H + SUB_BAR_H;
    private static final float FOOTER_H = 30.0F;
    private static final float FOOT_BTN_Y_OFF = 5.0F;
    private static final float FOOT_BTN_H = 20.0F;

    private static final float INSPECTOR_W = 252.0F;
    private static final float DRAWER_PAD_X = 10.0F;
    private static final float DRAWER_ROW_GAP = 4.0F;
    private static final float DRAWER_ROW_H = 33.0F;
    private static final float DRAWER_ROW_CARD_H = DRAWER_ROW_H - DRAWER_ROW_GAP;
    private static final float DRAWER_SLIDER_ROW_H = 42.0F;
    private static final float DRAWER_PRESET_ROW_H = 30.0F;
    private static final float DRAWER_GLOBAL_HEADER_H = 49.0F;
    private static final float DRAWER_FOOT_H = 34.0F;
    private static final float DRAWER_FOOT_BTN_H = 23.0F;
    private static final float DRAWER_FOOT_BTN_Y_OFF = 28.0F;

    private static final float HUD_BAR_H = 32.0F;
    private static final float HUD_BAR_Y = 12.0F;
    private static final float HUD_DOCK_BTN_Y_OFF = 4.0F;
    private static final float HUD_DOCK_BTN_H = 24.0F;

    private static final float GRID_PAD_X = 12.0F;
    private static final float GRID_PAD_Y = 9.0F;
    private static final float CARD_H = 66.0F;
    private static final float CARD_GAP_X = 8.0F;
    private static final float CARD_GAP_Y = 8.0F;
    private static final float CARD_GEAR_X_OFF = 26.0F;
    private static final float CARD_GEAR_Y_OFF = 21.5F;
    private static final float CARD_GEAR_SIZE = 18.0F;

    private static final float POPOVER_W = 168.0F;
    private static final float POPOVER_ROW_H = 24.0F;
    private static final float POPOVER_PAD = 5.0F;

    private static final float COLOR_ROW_COLLAPSED_H = DRAWER_ROW_H;
    private static final float COLOR_ROW_EXPANDED_H = 126.0F;

    public GuiMashClientMenu(GuiScreen parentScreen) {
        this.parentScreen = parentScreen;
    }

    public GuiMashClientMenu(GuiScreen parentScreen, boolean focusHudTab) {
        this.parentScreen = parentScreen;
        if (focusHudTab) {
            this.currentTab = NavTab.HUD;
            this.activeTabPos = NavTab.HUD.ordinal();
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
        this.activeGlobalSliderId = -1;
        this.activeGlobalColorChannel = -1;
        this.activeScrollbarId = -1;
        if (clearKeybind) {
            this.listeningKeybind = null;
        }
    }

    private void initAnimationBuffers() {
        List<MashModule> all = MashModules.getAll();
        int count = all.size();
        this.moduleIndexMap.clear();
        if (this.moduleSwitchAnim.length < count) {
            this.moduleSwitchAnim = new float[count + 16];
            this.moduleHoverAnim = new float[count + 16];
        }
        Arrays.fill(this.moduleHoverAnim, 0.0F);
        for (int i = 0; i < count; i++) {
            MashModule m = all.get(i);
            this.moduleIndexMap.put(m, Integer.valueOf(i));
            this.moduleSwitchAnim[i] = m.isEnabled() ? 1.0F : 0.0F;
        }
        this.globalSwitchAnim[0] = PureFPSConfig.hudAntiOverlap ? 1.0F : 0.0F;
        this.globalSwitchAnim[1] = PureFPSConfig.globalHudStyleEnabled ? 1.0F : 0.0F;
        this.globalSwitchAnim[2] = PureFPSConfig.globalHudBg ? 1.0F : 0.0F;
        this.globalSwitchAnim[3] = PureFPSConfig.globalHudBorder ? 1.0F : 0.0F;
        this.globalSwitchAnim[4] = PureFPSConfig.globalHudShadow ? 1.0F : 0.0F;
        this.globalSwitchAnim[5] = (this.inspectedModule != null && this.inspectedModule.isEnabled()) ? 1.0F : 0.0F;
    }

    private int getModuleIndex(MashModule m) {
        if (m == null) {
            return -1;
        }
        Integer idx = this.moduleIndexMap.get(m);
        return idx != null ? idx.intValue() : -1;
    }

    private static float stepAnimFloat(float cur, float target, float speed, float dt) {
        float diff = target - cur;
        if (Math.abs(diff) < 0.004F) {
            return target;
        }
        return cur + diff * Math.min(1.0F, dt * speed);
    }

    private float stepModuleSwitch(int modIdx, boolean active, float dt) {
        float target = active ? 1.0F : 0.0F;
        if (modIdx < 0 || modIdx >= this.moduleSwitchAnim.length) {
            return target;
        }
        float next = stepAnimFloat(this.moduleSwitchAnim[modIdx], target, 18.0F, dt);
        this.moduleSwitchAnim[modIdx] = next;
        return next;
    }

    private float stepModuleHover(int modIdx, boolean hovered, float dt) {
        float target = hovered ? 1.0F : 0.0F;
        if (modIdx < 0 || modIdx >= this.moduleHoverAnim.length) {
            return target;
        }
        float next = stepAnimFloat(this.moduleHoverAnim[modIdx], target, 16.0F, dt);
        this.moduleHoverAnim[modIdx] = next;
        return next;
    }

    private float stepGlobalSwitch(int slot, boolean active, float dt) {
        float target = active ? 1.0F : 0.0F;
        if (slot < 0 || slot >= this.globalSwitchAnim.length) {
            return target;
        }
        float next = stepAnimFloat(this.globalSwitchAnim[slot], target, 18.0F, dt);
        this.globalSwitchAnim[slot] = next;
        return next;
    }

    private float stepInspectorSettingSwitch(int settingIdx, boolean active, float dt) {
        float target = active ? 1.0F : 0.0F;
        if (settingIdx < 0 || settingIdx >= this.inspectorSettingAnim.length) {
            return target;
        }
        float next = stepAnimFloat(this.inspectorSettingAnim[settingIdx], target, 18.0F, dt);
        this.inspectorSettingAnim[settingIdx] = next;
        return next;
    }

    private void openInspector(MashModule m) {
        this.inspectedModule = m;
        if (m != null) {
            this.globalHudPanelOpen = false;
            this.globalSwitchAnim[5] = m.isEnabled() ? 1.0F : 0.0F;
            List<MashSetting> settings = m.getSettings();
            int n = Math.min(settings.size(), this.inspectorSettingAnim.length);
            for (int i = 0; i < n; i++) {
                MashSetting s = settings.get(i);
                if (s instanceof MashSetting.BooleanSetting) {
                    this.inspectorSettingAnim[i] = ((MashSetting.BooleanSetting) s).get() ? 1.0F : 0.0F;
                }
            }
        }
        this.inspectorScroll = 0.0F;
        this.inspectorScrollTarget = 0.0F;
        this.expandedColorSetting = null;
        this.activeDraggingSlider = null;
        this.activeColorDragChannel = -1;
        this.activeGlobalSliderId = -1;
        this.activeGlobalColorChannel = -1;
        this.activeScrollbarId = -1;
        this.listeningKeybind = null;
    }

    private void setGlobalHudPanelOpen(boolean open) {
        this.globalHudPanelOpen = open;
        if (open) {
            this.inspectedModule = null;
            this.themePopoverOpen = false;
            this.searchFocused = false;
            this.globalSwitchAnim[0] = PureFPSConfig.hudAntiOverlap ? 1.0F : 0.0F;
            this.globalSwitchAnim[1] = PureFPSConfig.globalHudStyleEnabled ? 1.0F : 0.0F;
            this.globalSwitchAnim[2] = PureFPSConfig.globalHudBg ? 1.0F : 0.0F;
            this.globalSwitchAnim[3] = PureFPSConfig.globalHudBorder ? 1.0F : 0.0F;
            this.globalSwitchAnim[4] = PureFPSConfig.globalHudShadow ? 1.0F : 0.0F;
        }
        this.activeGlobalSliderId = -1;
        this.activeGlobalColorChannel = -1;
        this.expandedGlobalColorSlot = -1;
        this.activeScrollbarId = -1;
    }

    private boolean isRightDrawerOpen() {
        return this.inspectedModule != null || this.globalHudPanelOpen;
    }

    private float getGlobalDrawerX(float dw) {
        return this.hudCanvasMode ? Math.max(12.0F, dw - INSPECTOR_W - 12.0F) : getInspectorX();
    }

    private float getGlobalDrawerY() {
        return this.hudCanvasMode ? (HUD_BAR_Y + HUD_BAR_H + 10.0F) : getInspectorY();
    }

    private float getGlobalDrawerW() {
        return this.hudCanvasMode ? INSPECTOR_W : (INSPECTOR_W - 4.0F);
    }

    private float getGlobalDrawerH(float dh) {
        return this.hudCanvasMode
                ? Math.max(240.0F, dh - (HUD_BAR_Y + HUD_BAR_H + 52.0F))
                : getInspectorH();
    }

    private boolean isInsideGlobalDrawer(float dw, float dh, float dmx, float dmy) {
        if (!this.globalHudPanelOpen) {
            return false;
        }
        return NanoUiRenderer.inside(dmx, dmy, getGlobalDrawerX(dw), getGlobalDrawerY(), getGlobalDrawerW(), getGlobalDrawerH(dh));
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
        this.resetLayoutConfirmUntilMs = 0L;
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
        if (isRightDrawerOpen()) {
            return this.panelW >= 940.0F ? 3 : 2;
        }
        return this.panelW >= 980.0F ? 4 : 3;
    }

    private float getGridX() {
        return this.panelX + GRID_PAD_X;
    }

    private float getGridY() {
        return this.panelY + HEADER_H + GRID_PAD_Y;
    }

    private float getGridW() {
        float insp = isRightDrawerOpen() ? INSPECTOR_W : 0.0F;
        return this.panelW - insp - GRID_PAD_X * 2.0F - 4.0F;
    }

    private float getGridH() {
        return this.panelH - HEADER_H - FOOTER_H - GRID_PAD_Y * 2.0F;
    }

    private float getInspectorX() {
        return this.panelX + this.panelW - INSPECTOR_W;
    }

    private float getInspectorY() {
        return this.panelY + HEADER_H + 3.0F;
    }

    private float getInspectorH() {
        return this.panelH - HEADER_H - FOOTER_H - 6.0F;
    }

    private boolean isInsideInspector(float dmx, float dmy) {
        float bodyTop = this.panelY + HEADER_H;
        float bodyH = this.panelH - HEADER_H - FOOTER_H;
        return NanoUiRenderer.inside(dmx, dmy, getInspectorX(), bodyTop, INSPECTOR_W, bodyH);
    }

    private float getThemePopoverX() {
        float ideal = this.tbThemeX + this.tbThemeW - POPOVER_W;
        float minX = this.panelX + 8.0F;
        float maxX = this.panelX + this.panelW - POPOVER_W - 8.0F;
        return NanoUiRenderer.clamp(ideal, minX, maxX);
    }

    private float getThemePopoverY() {
        return this.panelY + TOP_BAR_H + 2.0F;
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

    private static boolean hasModifiedSettings(MashModule m) {
        if (m == null) {
            return false;
        }
        List<MashSetting> list = m.getSettings();
        for (int i = 0, n = list.size(); i < n; i++) {
            if (!list.get(i).isDefault()) {
                return true;
            }
        }
        return false;
    }

    private String formatHexWithAlpha(int argb) {
        if (this.cachedHexValid && this.cachedHexArgb == argb) {
            return this.cachedHexText;
        }
        int a = (argb >>> 24) & 0xFF;
        int alphaPct = Math.round((a * 100.0F) / 255.0F);
        uiFmtSb.setLength(0);
        uiFmtSb.append('#');
        uiFmtSb.append(HEX_DIGITS[(argb >>> 20) & 0xF]);
        uiFmtSb.append(HEX_DIGITS[(argb >>> 16) & 0xF]);
        uiFmtSb.append(HEX_DIGITS[(argb >>> 12) & 0xF]);
        uiFmtSb.append(HEX_DIGITS[(argb >>> 8) & 0xF]);
        uiFmtSb.append(HEX_DIGITS[(argb >>> 4) & 0xF]);
        uiFmtSb.append(HEX_DIGITS[argb & 0xF]);
        uiFmtSb.append("  \u00B7  ").append(alphaPct).append('%');
        this.cachedHexArgb = argb;
        this.cachedHexValid = true;
        this.cachedHexText = uiFmtSb.toString();
        return this.cachedHexText;
    }

    private String getActiveTabDisplayLabel(boolean en) {
        int active = MashModules.getActiveCount();
        if (active != this.cachedActiveTabCount || en != this.cachedActiveTabEn) {
            uiFmtSb.setLength(0);
            uiFmtSb.append(en ? "Active" : "Actifs").append(' ').append(active);
            this.cachedActiveTabText = uiFmtSb.toString();
            this.cachedActiveTabCount = active;
            this.cachedActiveTabEn = en;
        }
        return this.cachedActiveTabText;
    }

    private String getFooterCountLabel(boolean en) {
        int active = MashModules.getActiveCount();
        int total = MashModules.getAll().size();
        if (active != this.cachedFooterActive || total != this.cachedFooterTotal || en != this.cachedFooterEn) {
            uiFmtSb.setLength(0);
            uiFmtSb.append(active).append(" / ").append(total).append(en ? " enabled" : " actifs");
            this.cachedFooterCountText = uiFmtSb.toString();
            this.cachedFooterActive = active;
            this.cachedFooterTotal = total;
            this.cachedFooterEn = en;
        }
        return this.cachedFooterCountText;
    }

    private String getResultCountLabel(boolean en) {
        int shown = this.filteredModules.size();
        int total = MashModules.getAll().size();
        boolean filtered = !this.searchQuery.isEmpty() || this.currentTab != NavTab.ALL;
        if (shown != this.cachedResultCount || total != this.cachedResultTotal
                || filtered != this.cachedResultFiltered || en != this.cachedResultEn) {
            uiFmtSb.setLength(0);
            if (filtered) {
                uiFmtSb.append(shown).append(" / ").append(total);
            } else {
                uiFmtSb.append(shown).append(shown == 1 ? " module" : " modules");
            }
            this.cachedResultCountText = uiFmtSb.toString();
            this.cachedResultCount = shown;
            this.cachedResultTotal = total;
            this.cachedResultFiltered = filtered;
            this.cachedResultEn = en;
        }
        return this.cachedResultCountText;
    }

    private void computeDesktopLayout(float dw, float dh) {
        float maxAvailW = Math.max(580.0F, dw - 48.0F);
        float maxAvailH = Math.max(380.0F, dh - 44.0F);
        this.panelW = (float) Math.round(Math.min(MODAL_TARGET_W, maxAvailW));
        this.panelH = (float) Math.round(Math.min(MODAL_TARGET_H, maxAvailH));
        this.panelX = (float) Math.round((dw - this.panelW) * 0.5F);
        this.panelY = (float) Math.round((dh - this.panelH) * 0.5F);
    }

    private void computeTopBarLayout(SmoothFontRenderer smallF, SmoothFontRenderer boldSmallF, UiThemePalette theme) {
        boolean en = PureFPSConfig.isEnglish();

        // Ligne 1 : Marque compacte à gauche, outils équilibrés à droite
        float brandTextW = boldSmallF.getStringWidth("MASH CLIENT");
        boolean showVerPill = this.panelW >= 780.0F;
        float leftEndX = this.panelX + 31.0F + brandTextW + (showVerPill ? 46.0F : 12.0F);

        this.tbCloseX = this.panelX + this.panelW - 12.0F - TOP_CLOSE_W;

        String editTxt = en ? "Edit HUD" : "Éditer HUD";
        this.tbEditHudW = Math.max(72.0F, smallF.getStringWidth(editTxt) + 27.0F);
        this.tbEditHudX = this.tbCloseX - 5.0F - this.tbEditHudW;

        String styleTxt = en ? "HUD Style" : "Style HUD";
        this.tbHudStyleW = Math.max(76.0F, smallF.getStringWidth(styleTxt) + 27.0F);
        this.tbHudStyleX = this.tbEditHudX - 5.0F - this.tbHudStyleW;

        // Sélecteur de thème toujours lisible : pastille + nom + chevron
        this.tbThemeW = NanoUiRenderer.clamp(smallF.getStringWidth(theme.displayName) + 34.0F, 88.0F, 118.0F);
        this.tbThemeX = this.tbHudStyleX - 5.0F - this.tbThemeW;

        float availSearch = Math.max(96.0F, (this.tbThemeX - 6.0F) - leftEndX);
        this.tbSearchW = Math.min(196.0F, availSearch);
        this.tbSearchX = this.tbThemeX - 6.0F - this.tbSearchW;

        // Ligne 2 : Piste segmentée des 8 onglets (incluant Active / Actifs) + compteur à droite
        this.subTrackX = this.panelX + 12.0F;
        this.subTrackY = this.panelY + TOP_BAR_H + 4.0F;
        this.subTrackH = 22.0F;
        float rightCounterReserve = 82.0F;
        float availTrackW = Math.max(360.0F, this.panelW - 24.0F - rightCounterReserve);
        this.subTrackW = Math.min(640.0F, availTrackW);
    }

    private String formatFooterTierLabel(boolean en) {
        String mode = PureFPSConfig.normalizeAdaptivePerformanceTier(PureFPSConfig.adaptivePerformanceTier);
        String prefix = en ? "Tier: " : "PC : ";
        if ("low".equals(mode)) {
            return prefix + "Low";
        }
        if ("mid".equals(mode)) {
            return prefix + "Mid";
        }
        if ("high".equals(mode)) {
            return prefix + "High";
        }
        return prefix + "Auto";
    }

    private boolean isDisableArmed(long nowMs) {
        return this.disableConfirmUntilMs > 0L && nowMs <= this.disableConfirmUntilMs;
    }

    private boolean isResetLayoutArmed(long nowMs) {
        return this.resetLayoutConfirmUntilMs > 0L && nowMs <= this.resetLayoutConfirmUntilMs;
    }

    private void computeFooterLayout(SmoothFontRenderer smallF, long nowMs) {
        boolean en = PureFPSConfig.isEnglish();
        float countW = smallF.getStringWidth(getFooterCountLabel(en));

        float curX = this.panelX + 12.0F + countW + 8.0F;
        String[] profNames = en ? PROFILE_NAMES_EN : PROFILE_NAMES_FR;
        for (int i = 0; i < 3; i++) {
            float pw = smallF.getStringWidth(profNames[i]) + 12.0F;
            this.ftProfileX[i] = curX;
            this.ftProfileW[i] = pw;
            curX += pw + 3.0F;
        }

        curX += 5.0F;
        String tierTxt = formatFooterTierLabel(en);
        this.ftTierX = curX;
        this.ftTierW = smallF.getStringWidth(tierTxt) + 12.0F;
        curX += this.ftTierW + 5.0F;

        String disBase = en ? "Disable all" : "Tout désactiver";
        String disConf = en ? "Confirm?" : "Confirmer ?";
        float disMaxW = Math.max(smallF.getStringWidth(disBase), smallF.getStringWidth(disConf)) + 12.0F;
        this.ftDisableX = curX;
        this.ftDisableW = disMaxW;

        this.ftLangX = this.ftDisableX + this.ftDisableW + 5.0F;
        this.ftLangW = 26.0F;
    }

    private void computeHudDockLayout(float dw, SmoothFontRenderer smallF, SmoothFontRenderer boldSmallF, long nowMs) {
        boolean en = PureFPSConfig.isEnglish();
        float pad = 5.0F;
        float gap = 4.0F;
        float divGap = 9.0F;

        String doneLbl = en ? "Done" : "Terminer";
        this.dockDoneW = Math.max(60.0F, boldSmallF.getStringWidth(doneLbl) + 20.0F);

        for (int i = 0; i < 4; i++) {
            this.dockPresetW[i] = Math.max(31.0F, smallF.getStringWidth(HUD_SCALE_PRESET_LABELS[i]) + 10.0F);
        }
        String presetResetLbl = en ? "Reset" : "1:1";
        this.dockPresetW[4] = Math.max(34.0F, smallF.getStringWidth(presetResetLbl) + 10.0F);

        String overlapLbl = en ? "Anti-Overlap" : "Anti-Overlap";
        this.dockOverlapW = Math.max(74.0F, smallF.getStringWidth(overlapLbl) + 20.0F);

        String snapLbl = en ? "Snap" : "Aimant";
        this.dockSnapW = Math.max(50.0F, smallF.getStringWidth(snapLbl) + 20.0F);

        String styleLbl = en ? "Style" : "Style";
        this.dockStyleW = Math.max(54.0F, smallF.getStringWidth(styleLbl) + 22.0F);

        String rstBase = en ? "Reset Layout" : "Réinit. HUD";
        String rstConf = en ? "Confirm?" : "Confirmer ?";
        this.dockResetW = Math.max(smallF.getStringWidth(rstBase), smallF.getStringWidth(rstConf)) + 22.0F;

        float presetsTotalW = 0.0F;
        for (int i = 0; i < 5; i++) {
            presetsTotalW += this.dockPresetW[i];
            if (i < 4) {
                presetsTotalW += 3.0F;
            }
        }

        float totalW = pad * 2.0F
                + this.dockDoneW + divGap
                + presetsTotalW + divGap
                + this.dockOverlapW + gap
                + this.dockSnapW + gap
                + this.dockStyleW + divGap
                + this.dockResetW;
        this.dockW = Math.min(totalW, Math.max(460.0F, dw - 24.0F));
        this.dockX = (dw - this.dockW) * 0.5F;
        this.dockY = HUD_BAR_Y;

        float x = this.dockX + pad;
        this.dockDoneX = x;
        x += this.dockDoneW + divGap;

        for (int i = 0; i < 5; i++) {
            this.dockPresetX[i] = x;
            x += this.dockPresetW[i] + (i < 4 ? 3.0F : 0.0F);
        }
        x += divGap;

        this.dockOverlapX = x;
        x += this.dockOverlapW + gap;

        this.dockSnapX = x;
        x += this.dockSnapW + gap;

        this.dockStyleX = x;
        x += this.dockStyleW + divGap;

        this.dockResetX = x;
    }

    @Override
    public void initGui() {
        this.openedAtMs = System.currentTimeMillis();
        this.lastFrameNs = System.nanoTime();
        this.themePopoverOpen = false;
        this.themePopoverFocusIdx = -1;
        this.disableConfirmUntilMs = 0L;
        this.resetLayoutConfirmUntilMs = 0L;
        this.lastHoverId = -1;
        this.activeTabPos = this.currentTab.ordinal();
        resetDragAndInputState(true);
        Keyboard.enableRepeatEvents(true);
        MashModules.ensureRegistered();
        initAnimationBuffers();
        rebuildFilteredList();
    }

    @Override
    public void onGuiClosed() {
        Keyboard.enableRepeatEvents(false);
        resetDragAndInputState(true);
        this.themePopoverOpen = false;
        this.disableConfirmUntilMs = 0L;
        this.resetLayoutConfirmUntilMs = 0L;
        persistedTab = this.currentTab;
        persistedSearch = this.searchQuery;
        if (PureFPSConfig.isDirty()) {
            MashModules.markDirty();
        }
        // saveAsyncIfDirty sauvegarde purefps.properties AVANT mashclient_modules.json sur un fil unique (ordre mtime garanti)
        MashModules.saveAsyncIfDirty();
    }

    @Override
    public boolean doesGuiPauseGame() {
        return false;
    }

    public boolean isCanvasPeekActive() {
        return this.hudCanvasMode || this.draggingHud || this.resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB);
    }

    private void rebuildFilteredList() {
        this.filteredModules = MashModules.filter(
                this.currentTab.category,
                this.currentTab.onlyEnabled,
                false,
                this.searchQuery
        );
        this.gridScroll = 0.0F;
        this.gridScrollTarget = 0.0F;
    }

    @Override
    public void handleMouseInput() throws IOException {
        super.handleMouseInput();
        int wheel = Mouse.getEventDWheel();
        if (wheel != 0 && !draggingHud && !resizingHud && !themePopoverOpen) {
            float dw = NanoUiRenderer.desktopWidth(this.mc);
            float dh = NanoUiRenderer.desktopHeight(this.mc);
            computeDesktopLayout(dw, dh);
            float dmx = NanoUiRenderer.desktopEventMouseX(this.mc);
            float dmy = NanoUiRenderer.desktopEventMouseY(this.mc);
            float delta = (wheel > 0 ? -56.0F : 56.0F);

            if (globalHudPanelOpen && isInsideGlobalDrawer(dw, dh, dmx, dmy)) {
                globalHudScrollTarget = NanoUiRenderer.clamp(globalHudScrollTarget + delta, 0.0F, globalHudMaxScroll);
            } else if (!hudCanvasMode) {
                if (inspectedModule != null && isInsideInspector(dmx, dmy)) {
                    inspectorScrollTarget = NanoUiRenderer.clamp(inspectorScrollTarget + delta, 0.0F, inspectorMaxScroll);
                } else if (NanoUiRenderer.inside(dmx, dmy, getGridX(), getGridY(), getGridW() + 10.0F, getGridH())) {
                    gridScrollTarget = NanoUiRenderer.clamp(gridScrollTarget + delta, 0.0F, gridMaxScroll);
                }
            }
        }
    }

    private void updateActiveScrollbarDrag(float dmy) {
        if (this.activeScrollbarId < 0) {
            return;
        }
        float travel = Math.max(1.0F, this.activeScrollbarTrackH - this.activeScrollbarThumbH);
        float frac = NanoUiRenderer.clamp01((dmy - this.activeScrollbarGrabOffY - this.activeScrollbarTrackY) / travel);
        if (this.activeScrollbarId == 0) {
            this.gridScrollTarget = frac * this.gridMaxScroll;
            this.gridScroll = this.gridScrollTarget;
        } else if (this.activeScrollbarId == 1) {
            this.inspectorScrollTarget = frac * this.inspectorMaxScroll;
            this.inspectorScroll = this.inspectorScrollTarget;
        } else if (this.activeScrollbarId == 2) {
            this.globalHudScrollTarget = frac * this.globalHudMaxScroll;
            this.globalHudScroll = this.globalHudScrollTarget;
        }
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        ScaledResolution sr = new ScaledResolution(this.mc);
        NanoUiRenderer.setScaleFactor(sr.getScaleFactor());

        long nowMs = System.currentTimeMillis();
        long nowNs = System.nanoTime();
        float dt = this.lastFrameNs == 0L ? 0.016F : (float) ((nowNs - this.lastFrameNs) * 1.0E-9D);
        this.lastFrameNs = nowNs;
        if (!Float.isFinite(dt) || dt < 0.001F || dt > 0.1F) {
            dt = 0.016F;
        }

        if (this.disableConfirmUntilMs > 0L && nowMs > this.disableConfirmUntilMs) {
            this.disableConfirmUntilMs = 0L;
        }
        if (this.resetLayoutConfirmUntilMs > 0L && nowMs > this.resetLayoutConfirmUntilMs) {
            this.resetLayoutConfirmUntilMs = 0L;
        }

        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float dmx = NanoUiRenderer.desktopMouseX(this.mc);
        float dmy = NanoUiRenderer.desktopMouseY(this.mc);
        computeDesktopLayout(dw, dh);

        if ((draggingHud || resizingHud || activeDraggingSlider != null || activeColorDragChannel >= 0
                || activeGlobalSliderId >= 0 || activeGlobalColorChannel >= 0 || activeScrollbarId >= 0)
                && Mouse.isCreated() && !Mouse.isButtonDown(0)) {
            if (activeGlobalSliderId >= 0 || activeGlobalColorChannel >= 0 || PureFPSConfig.isDirty()) {
                MashModules.markDirty();
            }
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
            float globalScale = PureFPSConfig.sanitizeFloat(PureFPSConfig.globalHudScale, 0.50F, 2.00F, 1.0F);
            float startW = Math.max(18.0F, resizeStartBaseW * resizeStartScale * globalScale);
            float startH = Math.max(12.0F, resizeStartBaseH * resizeStartScale * globalScale);
            float dx = mouseX - resizeStartMouseX;
            float dy = mouseY - resizeStartMouseY;
            float diagLenSq = Math.max(1.0F, startW * startW + startH * startH);
            float proj = (dx * startW + dy * startH) / diagLenSq;
            selectedHud.hudScale.set(resizeStartScale * (1.0F + proj));
            HudCache.markDirty();
        }

        if (activeScrollbarId >= 0) {
            updateActiveScrollbarDrag(dmy);
        } else if (activeDraggingSlider != null) {
            float frac = (dmx - activeSliderX) / Math.max(1.0F, activeSliderW);
            activeDraggingSlider.setFraction(frac);
        } else if (activeColorDragChannel >= 0 && expandedColorSetting != null) {
            applyColorSliderFraction(expandedColorSetting, activeColorDragChannel,
                    NanoUiRenderer.clamp01((dmx - activeColorBarX) / Math.max(1.0F, activeColorBarW)));
        } else if (activeGlobalSliderId >= 0) {
            applyGlobalSliderFraction(activeGlobalSliderId,
                    NanoUiRenderer.clamp01((dmx - activeGlobalSliderX) / Math.max(1.0F, activeGlobalSliderW)));
        } else if (activeGlobalColorChannel >= 0 && expandedGlobalColorSlot >= 0) {
            applyGlobalColorSliderFraction(expandedGlobalColorSlot, activeGlobalColorChannel,
                    NanoUiRenderer.clamp01((dmx - activeGlobalColorBarX) / Math.max(1.0F, activeGlobalColorBarW)), theme);
        }

        gridScroll = smoothScroll(gridScroll, gridScrollTarget);
        inspectorScroll = smoothScroll(inspectorScroll, inspectorScrollTarget);
        globalHudScroll = smoothScroll(globalHudScroll, globalHudScrollTarget);
        activeTabPos = stepAnimFloat(activeTabPos, (float) currentTab.ordinal(), 20.0F, dt);

        boolean canvasPeek = hudCanvasMode || draggingHud || resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB);
        float targetAlpha = hudCanvasMode ? 0.0F : ((draggingHud || resizingHud || Keyboard.isKeyDown(Keyboard.KEY_TAB)) ? 0.10F : 1.0F);
        panelAlpha += (targetAlpha - panelAlpha) * Math.min(1.0F, dt * 18.0F);

        // Transition d'ouverture douce (~140 ms, ease-out cubique, sans jamais bloquer les clics)
        float openT = NanoUiRenderer.clamp01((float) (nowMs - this.openedAtMs) / (float) OPEN_ANIM_MS);
        float openInv = 1.0F - openT;
        float openEase = 1.0F - openInv * openInv * openInv;
        float drawAlpha = panelAlpha * openEase;
        float openSlideY = (1.0F - openEase) * 7.0F;

        // Fond plein écran discret (laisse les widgets HUD visibles en mode peek/canvas)
        NanoUiRenderer.beginBatch();
        int backdropCol = canvasPeek
                ? NanoUiRenderer.mulAlpha(theme.scrimBackdrop, 0.24F)
                : NanoUiRenderer.mulAlpha(theme.scrimBackdrop, drawAlpha * (theme.light ? 0.72F : 0.86F));
        NanoUiRenderer.drawRoundedRect(-2.0F, -2.0F, this.width + 4.0F, this.height + 4.0F, 0.0F, backdropCol, 0, 0.0F);
        NanoUiRenderer.endBatch();

        String selId = selectedHud != null ? selectedHud.getId() : null;
        MashHudRenderer.renderOverlay(this.mc, sr, true, selId, draggingHud || resizingHud);
        renderHudInteractiveSelectionAndSnapGuides(mouseX, mouseY, canvasPeek, theme);

        NanoUiRenderer.beginDesktopViewport(this.mc);
        try {
            if (drawAlpha > 0.025F) {
                this.currentOpenSlideY = openSlideY > 0.05F ? openSlideY : 0.0F;
                if (this.currentOpenSlideY > 0.0F) {
                    GL11.glPushMatrix();
                    GL11.glTranslatef(0.0F, this.currentOpenSlideY, 0.0F);
                }
                try {
                    renderDesktopStudioWindow(dw, dh, dmx, dmy, drawAlpha, panelAlpha > 0.72F, dt, nowMs, theme);
                } finally {
                    if (this.currentOpenSlideY > 0.0F) {
                        GL11.glPopMatrix();
                    }
                    this.currentOpenSlideY = 0.0F;
                }
            }
            if (hudCanvasMode) {
                renderHudCanvasFloatingBar(dw, dh, dmx, dmy, nowMs, theme);
                if (this.globalHudPanelOpen) {
                    renderFloatingGlobalHudDrawer(dw, dh, dmx, dmy, dt, nowMs, theme);
                }
            }
        } finally {
            NanoUiRenderer.endDesktopViewport();
        }

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void renderHudCanvasFloatingBar(float dw, float dh, float dmx, float dmy, long nowMs, UiThemePalette theme) {
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        computeHudDockLayout(dw, smallF, boldSmallF, nowMs);
        boolean en = PureFPSConfig.isEnglish();

        float bx = this.dockX;
        float by = this.dockY;
        float bw = this.dockW;
        float bh = HUD_BAR_H;
        float btnY = by + HUD_DOCK_BTN_Y_OFF;
        float btnH = HUD_DOCK_BTN_H;
        boolean resetArmed = isResetLayoutArmed(nowMs);

        boolean doneHov = NanoUiRenderer.inside(dmx, dmy, this.dockDoneX, btnY, this.dockDoneW, btnH);
        boolean overlapHov = NanoUiRenderer.inside(dmx, dmy, this.dockOverlapX, btnY, this.dockOverlapW, btnH);
        boolean snapHov = NanoUiRenderer.inside(dmx, dmy, this.dockSnapX, btnY, this.dockSnapW, btnH);
        boolean styleHov = NanoUiRenderer.inside(dmx, dmy, this.dockStyleX, btnY, this.dockStyleW, btnH);
        boolean resetHov = NanoUiRenderer.inside(dmx, dmy, this.dockResetX, btnY, this.dockResetW, btnH);

        this.pendingTooltip = null;
        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawElevationShadow(bx, by, bw, bh, 10.0F, theme, true, 0.95F);
        NanoUiRenderer.drawSurfacePanel(
                bx, by, bw, bh, 10.0F,
                theme.surfaceElevated, theme.surfaceElevated,
                theme.shellBorder, theme.innerHighlight, 1.0F
        );

        // Bouton Done / Terminer
        int doneBg = doneHov ? NanoUiRenderer.lerpColor(theme.accent, theme.textPrimary, 0.14F) : theme.accent;
        NanoUiRenderer.drawRoundedRect(this.dockDoneX, btnY, this.dockDoneW, btnH, 7.0F, doneBg, 0, 0.0F);
        NanoUiRenderer.drawHairlineDivider(this.dockDoneX + this.dockDoneW + 4.5F, by + 7.0F, bh - 14.0F, true, theme.shellBorder);

        // Presets d'échelle (0.75x / 1.0x / 1.25x / 1.5x / Reset)
        float curScale = PureFPSConfig.globalHudScale;
        for (int i = 0; i < 5; i++) {
            float px = this.dockPresetX[i];
            float pw = this.dockPresetW[i];
            boolean hov = NanoUiRenderer.inside(dmx, dmy, px, btnY + 1.0F, pw, btnH - 2.0F);
            boolean active = i < 4 && Math.abs(curScale - HUD_SCALE_PRESETS[i]) < 0.015F;
            int bg = active ? theme.accentSoft : (hov ? theme.cardBgHover : theme.pillBg);
            int brd = active ? theme.cardBorderActive : (hov ? theme.cardBorderHover : theme.cardBorder);
            NanoUiRenderer.drawRoundedRect(px, btnY + 1.0F, pw, btnH - 2.0F, 5.5F, bg, brd, 1.0F);
        }
        float presetsEnd = this.dockPresetX[4] + this.dockPresetW[4];
        NanoUiRenderer.drawHairlineDivider(presetsEnd + 4.5F, by + 7.0F, bh - 14.0F, true, theme.shellBorder);

        // Toggle Anti-Overlap
        boolean overlapOn = PureFPSConfig.hudAntiOverlap;
        int ovBg = overlapOn ? theme.accentSoft : (overlapHov ? theme.cardBgHover : theme.pillBg);
        int ovBrd = overlapOn ? theme.cardBorderActive : (overlapHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(this.dockOverlapX, btnY, this.dockOverlapW, btnH, 6.5F, ovBg, ovBrd, 1.0F);
        NanoUiRenderer.drawCircle(this.dockOverlapX + 9.0F, by + bh * 0.5F, 2.6F, overlapOn ? theme.success : theme.textMuted);

        // Toggle Aimant (Snap)
        int snapBg = this.magneticSnapEnabled ? theme.accentSoft : (snapHov ? theme.cardBgHover : theme.pillBg);
        int snapBrd = this.magneticSnapEnabled ? theme.cardBorderActive : (snapHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(this.dockSnapX, btnY, this.dockSnapW, btnH, 6.5F, snapBg, snapBrd, 1.0F);
        NanoUiRenderer.drawCircle(this.dockSnapX + 9.0F, by + bh * 0.5F, 2.6F, this.magneticSnapEnabled ? theme.accentFg : theme.textMuted);

        // Toggle panneau Global HUD Style
        int styleBg = this.globalHudPanelOpen ? theme.accentSoft : (styleHov ? theme.cardBgHover : theme.pillBg);
        int styleBrd = this.globalHudPanelOpen ? theme.accent : (styleHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(this.dockStyleX, btnY, this.dockStyleW, btnH, 6.5F, styleBg, styleBrd, 1.0F);
        NanoUiRenderer.drawSlidersIcon(this.dockStyleX + 11.0F, by + bh * 0.5F, 8.8F,
                this.globalHudPanelOpen ? theme.accentFg : theme.textSecondary);

        NanoUiRenderer.drawHairlineDivider(this.dockStyleX + this.dockStyleW + 4.5F, by + 7.0F, bh - 14.0F, true, theme.shellBorder);

        // Bouton Reset Layout (confirmation 2 étapes 3s)
        int rstBg = resetArmed ? theme.dangerBg : (resetHov ? theme.dangerBg : theme.pillBg);
        int rstBrd = resetArmed ? theme.danger : (resetHov ? theme.danger : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(this.dockResetX, btnY, this.dockResetW, btnH, 6.5F, rstBg, rstBrd, 1.0F);
        NanoUiRenderer.drawResetIcon(this.dockResetX + 11.0F, by + bh * 0.5F, 8.8F,
                (resetArmed || resetHov) ? theme.danger : theme.textSecondary);
        if (resetArmed) {
            float remFrac = NanoUiRenderer.clamp01((float) (this.resetLayoutConfirmUntilMs - nowMs) / (float) CONFIRM_TIMEOUT_MS);
            NanoUiRenderer.drawRoundedRect(
                    this.dockResetX + 3.0F, btnY + btnH - 2.2F,
                    Math.max(2.0F, (this.dockResetW - 6.0F) * remFrac), 1.6F, 0.8F, theme.danger, 0, 0.0F
            );
        }

        // Légende clavier discrète en bas de l'écran (masquée pendant le drag/resize)
        boolean showLegend = !this.draggingHud && !this.resizingHud;
        String legendTxt = en
                ? "Arrows: 1px  \u00B7  Shift: 5px / Axis  \u00B7  RMB: Settings  \u00B7  ESC: Done"
                : "Flèches : 1px  \u00B7  Shift : 5px / Axe  \u00B7  Clic droit : Réglages  \u00B7  ESC : Fin";
        float legendW = showLegend ? (smallF.getStringWidth(legendTxt) + 24.0F) : 0.0F;
        float legendX = (dw - legendW) * 0.5F;
        float legendY = dh - 30.0F;
        if (showLegend) {
            NanoUiRenderer.drawElevationShadow(legendX, legendY, legendW, 20.0F, 10.0F, theme, false, 0.65F);
            NanoUiRenderer.drawRoundedRect(
                    legendX, legendY, legendW, 20.0F, 10.0F,
                    NanoUiRenderer.mulAlpha(theme.surfaceElevated, 0.90F),
                    NanoUiRenderer.mulAlpha(theme.shellBorder, 0.85F),
                    1.0F
            );
        }
        NanoUiRenderer.endBatch();

        boldSmallF.beginBatch();
        boldSmallF.drawVerticallyCentered(en ? "Done" : "Terminer", this.dockDoneX + this.dockDoneW * 0.5F, btnY, btnH, theme.textOnAccent, true);
        boldSmallF.endBatch();

        smallF.beginBatch();
        for (int i = 0; i < 5; i++) {
            float px = this.dockPresetX[i];
            float pw = this.dockPresetW[i];
            boolean active = i < 4 && Math.abs(curScale - HUD_SCALE_PRESETS[i]) < 0.015F;
            String lbl = i < 4 ? HUD_SCALE_PRESET_LABELS[i] : (en ? "Reset" : "1:1");
            int col = active ? theme.accentFg : theme.textPrimary;
            smallF.drawVerticallyCentered(lbl, px + pw * 0.5F, btnY + 1.0F, btnH - 2.0F, col, true);
        }
        smallF.drawVerticallyCentered("Anti-Overlap", this.dockOverlapX + 16.0F, btnY, btnH,
                overlapOn ? theme.textPrimary : theme.textSecondary, false);
        smallF.drawVerticallyCentered(en ? "Snap" : "Aimant", this.dockSnapX + 16.0F, btnY, btnH,
                this.magneticSnapEnabled ? theme.textPrimary : theme.textMuted, false);
        smallF.drawVerticallyCentered("Style", this.dockStyleX + 19.0F, btnY, btnH,
                this.globalHudPanelOpen ? theme.accentFg : theme.textPrimary, false);
        smallF.drawVerticallyCentered(
                resetArmed ? (en ? "Confirm?" : "Confirmer ?") : (en ? "Reset Layout" : "Réinit. HUD"),
                this.dockResetX + 19.0F, btnY, btnH,
                (resetArmed || resetHov) ? theme.danger : theme.textPrimary, false
        );
        if (showLegend) {
            smallF.drawVerticallyCentered(legendTxt, legendX + legendW * 0.5F, legendY, 20.0F, theme.textSecondary, true);
        }
        smallF.endBatch();

        if (resetHov) {
            setTooltip(resetArmed
                    ? (en ? "Click again within 3s to reset all HUD positions" : "Cliquez encore dans 3s pour réinitialiser tout le HUD")
                    : (en ? "Reset all HUD widget positions & scales (2 clicks)" : "Réinitialiser positions et échelles HUD (2 clics)"),
                    dmx, dmy);
        } else if (overlapHov) {
            setTooltip(en ? "Automatically prevents HUD widgets from overlapping" : "Empêche automatiquement les widgets HUD de se chevaucher", dmx, dmy);
        }
        if (this.pendingTooltip != null) {
            drawForegroundTooltip(dw, dh, 1.0F, theme, smallF);
        }
    }

    private void renderFloatingGlobalHudDrawer(float dw, float dh, float dmx, float dmy, float dt, long nowMs, UiThemePalette theme) {
        float gx = getGlobalDrawerX(dw);
        float gy = getGlobalDrawerY();
        float gw = getGlobalDrawerW();
        float gh = getGlobalDrawerH(dh);
        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawElevationShadow(gx, gy, gw, gh, 10.0F, theme, true, 0.95F);
        NanoUiRenderer.drawSurfacePanel(
                gx, gy, gw, gh, 10.0F,
                NanoUiRenderer.mulAlpha(theme.surfaceElevated, 0.98F),
                NanoUiRenderer.mulAlpha(theme.surfaceElevated, 0.98F),
                theme.shellBorder, theme.innerHighlight, 1.0F
        );
        NanoUiRenderer.endBatch();

        SmoothFontRenderer cardTitleF = SmoothFontRenderer.uiCardTitle();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        NanoUiRenderer.enableDesktopScissor(this.mc, gx, gy, gw, gh);
        try {
            renderGlobalHudDrawer(gx, gy, gw, gh, dmx, dmy, 1.0F, dt, theme, cardTitleF, smallF);
        } finally {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
    }

    private void updateHudMagneticDrag(int mouseX, int mouseY) {
        float rawX = mouseX - dragOffsetX;
        float rawY = mouseY - dragOffsetY;
        float w = selectedHud.getScaledHudW();
        float h = selectedHud.getScaledHudH();
        boolean shiftAxis = isShiftKeyDown();

        if (!magneticSnapEnabled && !shiftAxis) {
            float cx = HudSnapEngine.clampCoordinate(rawX, w, this.width, HudSnapEngine.MIN_CLAMP_MARGIN);
            float cy = HudSnapEngine.clampCoordinate(rawY, h, this.height, HudSnapEngine.MIN_CLAMP_MARGIN);
            selectedHud.setHudPosForScreen(cx, cy, this.width, this.height);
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
                            m.getId(),
                            m.getRenderedHudX(this.width),
                            m.getRenderedHudY(this.height),
                            m.getScaledHudW(),
                            m.getScaledHudH()));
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
        selectedHud.setHudPosForScreen(activeSnap.x, activeSnap.y, this.width, this.height);
    }

    private String formatVerticalGuideDistance(float sx, float sy, float sw, float sh, boolean en) {
        float gx = activeSnap.verticalLineX;
        if (Math.abs(gx - this.width * 0.5F) <= 1.2F) {
            return en ? "Center" : "Centre";
        }
        if (activeSnap.vMinY <= 1.0F && activeSnap.vMaxY >= this.height - 1.0F) {
            int edgePx = Math.round(Math.min(gx, Math.max(0.0F, this.width - gx)));
            uiFmtSb.setLength(0);
            uiFmtSb.append(edgePx).append("px");
            return uiFmtSb.toString();
        }
        // Distance au widget voisin aimanté
        float bestGap = Float.MAX_VALUE;
        for (int i = 0, n = snapScratchBoxes.size(); i < n; i++) {
            HudSnapEngine.Box b = snapScratchBoxes.get(i);
            float nearLine = Math.min(
                    Math.min(Math.abs(b.x - gx), Math.abs((b.x + b.w) - gx)),
                    Math.min(Math.abs((b.x + b.w * 0.5F) - gx), Math.min(Math.abs((b.x - 1.5F) - gx), Math.abs((b.x + b.w + 1.5F) - gx)))
            );
            if (nearLine <= 2.5F) {
                float gapY = (sy >= b.y + b.h) ? (sy - (b.y + b.h))
                        : ((b.y >= sy + sh) ? (b.y - (sy + sh)) : 0.0F);
                float gapX = (sx >= b.x + b.w) ? (sx - (b.x + b.w))
                        : ((b.x >= sx + sw) ? (b.x - (sx + sw)) : 0.0F);
                float d = gapY > 0.5F ? gapY : gapX;
                if (d < bestGap) {
                    bestGap = d;
                }
            }
        }
        int px = bestGap < Float.MAX_VALUE ? Math.round(bestGap) : Math.round(Math.abs(activeSnap.vMaxY - activeSnap.vMinY));
        uiFmtSb.setLength(0);
        uiFmtSb.append(px).append("px");
        return uiFmtSb.toString();
    }

    private String formatHorizontalGuideDistance(float sx, float sy, float sw, float sh, boolean en) {
        float gy = activeSnap.horizontalLineY;
        if (Math.abs(gy - this.height * 0.5F) <= 1.2F) {
            return en ? "Center" : "Centre";
        }
        if (activeSnap.hMinX <= 1.0F && activeSnap.hMaxX >= this.width - 1.0F) {
            int edgePx = Math.round(Math.min(gy, Math.max(0.0F, this.height - gy)));
            uiFmtSb.setLength(0);
            uiFmtSb.append(edgePx).append("px");
            return uiFmtSb.toString();
        }
        float bestGap = Float.MAX_VALUE;
        for (int i = 0, n = snapScratchBoxes.size(); i < n; i++) {
            HudSnapEngine.Box b = snapScratchBoxes.get(i);
            float nearLine = Math.min(
                    Math.min(Math.abs(b.y - gy), Math.abs((b.y + b.h) - gy)),
                    Math.min(Math.abs((b.y + b.h * 0.5F) - gy), Math.min(Math.abs((b.y - 1.5F) - gy), Math.abs((b.y + b.h + 1.5F) - gy)))
            );
            if (nearLine <= 2.5F) {
                float gapX = (sx >= b.x + b.w) ? (sx - (b.x + b.w))
                        : ((b.x >= sx + sw) ? (b.x - (sx + sw)) : 0.0F);
                float gapY = (sy >= b.y + b.h) ? (sy - (b.y + b.h))
                        : ((b.y >= sy + sh) ? (b.y - (sy + sh)) : 0.0F);
                float d = gapX > 0.5F ? gapX : gapY;
                if (d < bestGap) {
                    bestGap = d;
                }
            }
        }
        int px = bestGap < Float.MAX_VALUE ? Math.round(bestGap) : Math.round(Math.abs(activeSnap.hMaxX - activeSnap.hMinX));
        uiFmtSb.setLength(0);
        uiFmtSb.append(px).append("px");
        return uiFmtSb.toString();
    }

    private void renderHudInteractiveSelectionAndSnapGuides(int mouseX, int mouseY, boolean showAllOutlines, UiThemePalette theme) {
        List<MashModule> hudMods = MashModules.getHudModules();
        MashModule hoveredHud = (!draggingHud && !resizingHud) ? hitTestHudOutsideOrCanvas(mouseX, mouseY) : null;
        boolean en = PureFPSConfig.isEnglish();
        SmoothFontRenderer smallHud = SmoothFontRenderer.small();

        String vGuideLabel = null;
        float vLabelX = 0.0F;
        float vLabelY = 0.0F;
        float vLabelW = 0.0F;

        String hGuideLabel = null;
        float hLabelX = 0.0F;
        float hLabelY = 0.0F;
        float hLabelW = 0.0F;

        NanoUiRenderer.beginBatch();

        if ((draggingHud || resizingHud) && activeSnap != null && selectedHud != null) {
            float sx = selectedHud.getRenderedHudX(this.width);
            float sy = selectedHud.getRenderedHudY(this.height);
            float sw = selectedHud.getScaledHudW();
            float sh = selectedHud.getScaledHudH();
            int centerCore = NanoUiRenderer.withAlpha(theme.accentFg, 0xEE);
            int centerGlow = NanoUiRenderer.withAlpha(theme.accentFg, 0x3C);
            int alignCore = NanoUiRenderer.withAlpha(theme.textPrimary, 0xCC);
            int alignGlow = NanoUiRenderer.withAlpha(theme.textPrimary, 0x28);
            if (activeSnap.hasVerticalGuide) {
                int glow = activeSnap.verticalIsGlueOrCenter ? centerGlow : alignGlow;
                int core = activeSnap.verticalIsGlueOrCenter ? centerCore : alignCore;
                NanoUiRenderer.drawLine(activeSnap.verticalLineX, activeSnap.vMinY, activeSnap.verticalLineX, activeSnap.vMaxY, 3.0F, glow);
                NanoUiRenderer.drawLine(activeSnap.verticalLineX, activeSnap.vMinY, activeSnap.verticalLineX, activeSnap.vMaxY, 1.0F, core);

                vGuideLabel = formatVerticalGuideDistance(sx, sy, sw, sh, en);
                vLabelW = smallHud.getStringWidth(vGuideLabel) + 8.0F;
                float midY = (activeSnap.vMinY + activeSnap.vMaxY) * 0.5F;
                if (Math.abs(midY - (sy + sh * 0.5F)) < sh * 0.5F + 14.0F) {
                    midY = (sy > 26.0F) ? (sy - 14.0F) : (sy + sh + 14.0F);
                }
                vLabelX = NanoUiRenderer.clamp(activeSnap.verticalLineX + 5.0F, 4.0F, Math.max(4.0F, this.width - vLabelW - 4.0F));
                vLabelY = NanoUiRenderer.clamp(midY - 6.0F, 24.0F, Math.max(24.0F, this.height - 18.0F));
                NanoUiRenderer.drawRoundedRect(vLabelX, vLabelY, vLabelW, 12.0F, 3.5F, theme.surfaceElevated, core, 1.0F);
            }
            if (activeSnap.hasHorizontalGuide) {
                int glow = activeSnap.horizontalIsGlueOrCenter ? centerGlow : alignGlow;
                int core = activeSnap.horizontalIsGlueOrCenter ? centerCore : alignCore;
                NanoUiRenderer.drawLine(activeSnap.hMinX, activeSnap.horizontalLineY, activeSnap.hMaxX, activeSnap.horizontalLineY, 3.0F, glow);
                NanoUiRenderer.drawLine(activeSnap.hMinX, activeSnap.horizontalLineY, activeSnap.hMaxX, activeSnap.horizontalLineY, 1.0F, core);

                hGuideLabel = formatHorizontalGuideDistance(sx, sy, sw, sh, en);
                hLabelW = smallHud.getStringWidth(hGuideLabel) + 8.0F;
                float midX = (activeSnap.hMinX + activeSnap.hMaxX) * 0.5F;
                if (Math.abs(midX - (sx + sw * 0.5F)) < sw * 0.5F + 18.0F) {
                    midX = (sx > hLabelW + 14.0F) ? (sx - hLabelW * 0.5F - 8.0F) : (sx + sw + hLabelW * 0.5F + 8.0F);
                }
                hLabelX = NanoUiRenderer.clamp(midX - hLabelW * 0.5F, 4.0F, Math.max(4.0F, this.width - hLabelW - 4.0F));
                hLabelY = NanoUiRenderer.clamp(activeSnap.horizontalLineY - 15.0F, 24.0F, Math.max(24.0F, this.height - 18.0F));
                NanoUiRenderer.drawRoundedRect(hLabelX, hLabelY, hLabelW, 12.0F, 3.5F, theme.surfaceElevated, core, 1.0F);
            }
        }

        if (showAllOutlines) {
            int outlineCol = NanoUiRenderer.withAlpha(theme.textMuted, 0x62);
            for (int i = 0; i < hudMods.size(); i++) {
                MashModule m = hudMods.get(i);
                if (!m.isEnabled() || m == selectedHud) {
                    continue;
                }
                NanoUiRenderer.drawRoundedRect(
                        m.getRenderedHudX(this.width) - 1.0F,
                        m.getRenderedHudY(this.height) - 1.0F,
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
            float hx = hoveredHud.getRenderedHudX(this.width);
            float hy = hoveredHud.getRenderedHudY(this.height);
            float hw = hoveredHud.getScaledHudW();
            float hh = hoveredHud.getScaledHudH();
            NanoUiRenderer.drawRoundedRect(
                    hx - 1.5F, hy - 1.5F, hw + 3.0F, hh + 3.0F, 5.5F,
                    NanoUiRenderer.withAlpha(theme.accentFg, 0x16),
                    NanoUiRenderer.withAlpha(theme.accentFg, 0xB8),
                    1.2F
            );
            // Poignée discrète de redimensionnement au survol (coin bas-droite)
            NanoUiRenderer.drawRoundedRect(hx + hw - 2.5F, hy + hh - 2.5F, 5.5F, 5.5F, 1.8F,
                    theme.surfaceElevated, theme.accentFg, 1.0F);
        }

        String coordBadge = null;
        float badgeX = 0.0F;
        float badgeY = 0.0F;
        float badgeW = 0.0F;

        if (selectedHud != null && selectedHud.isEnabled()) {
            float sx = selectedHud.getRenderedHudX(this.width);
            float sy = selectedHud.getRenderedHudY(this.height);
            float sw = selectedHud.getScaledHudW();
            float sh = selectedHud.getScaledHudH();

            // Bordure de sélection focusRing nette
            NanoUiRenderer.drawRoundedRect(
                    sx - 1.5F, sy - 1.5F, sw + 3.0F, sh + 3.0F, 5.5F,
                    NanoUiRenderer.withAlpha(theme.accentFg, 0x14), 0, 0.0F
            );
            NanoUiRenderer.drawFocusRing(sx - 1.0F, sy - 1.0F, sw + 2.0F, sh + 2.0F, 5.5F, theme, 0.96F);

            // Poignée de redimensionnement propre (coin bas-droite)
            float handleCx = sx + sw + 1.5F;
            float handleCy = sy + sh + 1.5F;
            boolean handleHov = resizingHud || (Math.abs(mouseX - handleCx) <= 7.0F && Math.abs(mouseY - handleCy) <= 7.0F);
            float hSize = handleHov ? 8.0F : 7.0F;
            NanoUiRenderer.drawRoundedRect(
                    handleCx - hSize * 0.5F, handleCy - hSize * 0.5F, hSize, hSize, 2.2F,
                    handleHov ? theme.accent : theme.surfaceElevated,
                    theme.accent, 1.2F
            );
            NanoUiRenderer.drawCircle(handleCx, handleCy, 1.4F, handleHov ? theme.textOnAccent : theme.accentFg);

            int rxInt = Math.round(sx);
            int ryInt = Math.round(sy);
            int scaleCents = Math.round(selectedHud.getEffectiveHudScale() * 100.0F);
            if (!selectedHud.getId().equals(this.cachedCoordModId)
                    || rxInt != this.cachedCoordX
                    || ryInt != this.cachedCoordY
                    || scaleCents != this.cachedCoordScaleCents) {
                int scaleFrac = Math.abs(scaleCents % 100);
                uiFmtSb.setLength(0);
                uiFmtSb.append(selectedHud.getDisplayName())
                        .append("  \u00B7  (").append(rxInt).append(", ").append(ryInt).append(")  \u00B7  ")
                        .append(scaleCents / 100).append('.');
                if (scaleFrac < 10) {
                    uiFmtSb.append('0');
                }
                uiFmtSb.append(scaleFrac).append('x');
                this.cachedCoordModId = selectedHud.getId();
                this.cachedCoordX = rxInt;
                this.cachedCoordY = ryInt;
                this.cachedCoordScaleCents = scaleCents;
                this.cachedCoordBadgeText = uiFmtSb.toString();
            }
            coordBadge = this.cachedCoordBadgeText;
            badgeW = smallHud.getStringWidth(coordBadge) + 14.0F;
            badgeX = NanoUiRenderer.clamp(sx + sw * 0.5F - badgeW * 0.5F, 4.0F, Math.max(4.0F, this.width - badgeW - 4.0F));
            badgeY = (sy > 24.0F) ? (sy - 18.0F) : (sy + sh + 6.0F);
            NanoUiRenderer.drawSurfacePanel(
                    badgeX, badgeY, badgeW, 14.0F, 4.5F,
                    theme.surfaceElevated, theme.surfaceElevated,
                    theme.shellBorder, theme.innerHighlight, 1.0F
            );
        }

        NanoUiRenderer.endBatch();

        if (coordBadge != null || vGuideLabel != null || hGuideLabel != null) {
            smallHud.beginBatch();
            if (coordBadge != null) {
                smallHud.drawVerticallyCentered(coordBadge, badgeX + badgeW * 0.5F, badgeY, 14.0F, theme.textPrimary, true);
            }
            if (vGuideLabel != null) {
                smallHud.drawVerticallyCentered(vGuideLabel, vLabelX + vLabelW * 0.5F, vLabelY, 12.0F, theme.accentFg, true);
            }
            if (hGuideLabel != null) {
                smallHud.drawVerticallyCentered(hGuideLabel, hLabelX + hLabelW * 0.5F, hLabelY, 12.0F, theme.accentFg, true);
            }
            smallHud.endBatch();
        }
    }

    private void setTooltip(String text, float dmx, float dmy) {
        if (text == null || text.isEmpty()) {
            return;
        }
        this.pendingTooltip = text;
        this.pendingTooltipX = dmx;
        this.pendingTooltipY = dmy;
    }

    private void drawForegroundTooltip(float dw, float dh, float alpha, UiThemePalette theme, SmoothFontRenderer smallF) {
        if (this.pendingTooltip == null || this.pendingTooltip.isEmpty()) {
            return;
        }
        float maxW = 248.0F;
        smallF.wrapTwoLines(this.pendingTooltip, maxW - 18.0F, maxW - 18.0F, this.descWrapScratch);
        String l1 = this.descWrapScratch[0];
        String l2 = this.descWrapScratch[1];
        boolean twoLines = l2 != null && !l2.isEmpty();
        float textW = Math.max(smallF.getStringWidth(l1), twoLines ? smallF.getStringWidth(l2) : 0.0F);
        float tipW = Math.min(maxW, textW + 18.0F);
        float tipH = twoLines ? 34.0F : 22.0F;
        float tx = NanoUiRenderer.clamp(this.pendingTooltipX + 10.0F, 8.0F, Math.max(8.0F, dw - tipW - 8.0F));
        float ty = this.pendingTooltipY - tipH - 8.0F;
        if (ty < 8.0F) {
            ty = Math.min(dh - tipH - 8.0F, this.pendingTooltipY + 14.0F);
        }

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawElevationShadow(tx, ty, tipW, tipH, 6.5F, theme, true, alpha * 0.85F);
        NanoUiRenderer.drawSurfacePanel(
                tx, ty, tipW, tipH, 6.5F,
                NanoUiRenderer.mulAlpha(theme.surfaceElevated, alpha),
                NanoUiRenderer.mulAlpha(theme.surfaceElevated, alpha),
                NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha),
                NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha),
                1.0F
        );
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        if (twoLines) {
            smallF.drawString(l1, tx + 9.0F, ty + 5.0F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            smallF.drawString(l2, tx + 9.0F, ty + 17.5F, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha));
        } else {
            smallF.drawVerticallyCentered(l1, tx + 9.0F, ty, tipH, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
        }
        smallF.endBatch();
    }

    private void renderDesktopStudioWindow(
            float dw,
            float dh,
            float dmx,
            float dmy,
            float alpha,
            boolean interactive,
            float dt,
            long nowMs,
            UiThemePalette theme
    ) {
        float px = this.panelX;
        float py = this.panelY;
        float pw = this.panelW;
        float ph = this.panelH;
        boolean hasInspector = this.inspectedModule != null;
        boolean hasGlobalDrawer = this.globalHudPanelOpen;
        boolean hasRightDrawer = hasInspector || hasGlobalDrawer;
        boolean mainInteractive = interactive && !this.themePopoverOpen;
        boolean en = PureFPSConfig.isEnglish();

        SmoothFontRenderer cardTitleF = SmoothFontRenderer.uiCardTitle();
        SmoothFontRenderer bodyF = SmoothFontRenderer.uiBody();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();

        computeTopBarLayout(smallF, boldSmallF, theme);
        computeFooterLayout(smallF, nowMs);

        this.pendingTooltip = null;
        int hoveredElement = -1;
        boolean disableArmed = isDisableArmed(nowMs);
        boolean anyModuleActive = MashModules.getActiveCount() > 0;

        NanoUiRenderer.beginBatch();

        // Micro-grille subtile style Opti Client sur tout l'arrière-plan
        NanoUiRenderer.drawMicroGrid(0.0F, 0.0F, dw, dh, 34.0F, NanoUiRenderer.mulAlpha(theme.gridLine, alpha));

        // Coque centrale flottante matte + ombre 2 couches + bordure hairline 1px + filet spéculaire supérieur
        NanoUiRenderer.drawElevationShadow(px, py, pw, ph, 10.0F, theme, true, alpha);
        NanoUiRenderer.drawSurfacePanel(
                px, py, pw, ph, 10.0F,
                NanoUiRenderer.mulAlpha(theme.shellBg, alpha),
                NanoUiRenderer.mulAlpha(theme.shellBg, alpha),
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha),
                NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha),
                1.0F
        );

        // Séparateurs hairline 1px (Ligne 1 / Ligne 2 / Corps / Pied de page)
        NanoUiRenderer.drawHairlineDivider(px + 1.0F, py + TOP_BAR_H, pw - 2.0F, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha * 0.72F));
        NanoUiRenderer.drawHairlineDivider(px + 1.0F, py + HEADER_H, pw - 2.0F, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        NanoUiRenderer.drawHairlineDivider(px + 1.0F, py + ph - FOOTER_H, pw - 2.0F, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));

        // Marque gauche (anneau géométrique minimaliste) + badge discret
        float topMidY = py + TOP_BAR_H * 0.5F;
        NanoUiRenderer.drawBrandMark(px + 19.0F, topMidY, 11.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
        float brandTextW = boldSmallF.getStringWidth("MASH CLIENT");
        boolean showVerPill = this.panelW >= 780.0F;
        float verPillX = px + 31.0F + brandTextW + 7.0F;
        if (showVerPill) {
            NanoUiRenderer.drawPillBadge(
                    verPillX, topMidY - 7.5F, 32.0F, 15.0F,
                    theme.pillBg, theme.cardBorder, alpha
            );
        }

        // Ligne 1 — Champ de recherche compact + icône loupe + anneau focus + clear × / indice '/'
        float ctrlY = py + TOP_CTRL_Y_OFF;
        float ctrlH = TOP_CTRL_H;
        boolean searchHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX, ctrlY, this.tbSearchW, ctrlH);
        int searchBrd = this.searchFocused ? theme.inputBorderFocus : (searchHov ? theme.cardBorderHover : theme.inputBorder);
        NanoUiRenderer.drawRoundedRect(
                this.tbSearchX, ctrlY, this.tbSearchW, ctrlH, 6.0F,
                NanoUiRenderer.mulAlpha(theme.inputBg, alpha),
                NanoUiRenderer.mulAlpha(searchBrd, alpha),
                1.0F
        );
        if (this.searchFocused) {
            NanoUiRenderer.drawFocusRing(this.tbSearchX, ctrlY, this.tbSearchW, ctrlH, 6.0F, theme, alpha * 0.88F);
        }
        NanoUiRenderer.drawSearchIcon(
                this.tbSearchX + 11.5F, topMidY, 9.5F,
                NanoUiRenderer.mulAlpha(this.searchFocused ? theme.textPrimary : theme.textMuted, alpha)
        );
        if (!this.searchQuery.isEmpty()) {
            boolean clrHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX + this.tbSearchW - 20.0F, ctrlY + 2.0F, 18.0F, 18.0F);
            if (clrHov) {
                hoveredElement = 2001;
            }
            NanoUiRenderer.drawRoundedRect(
                    this.tbSearchX + this.tbSearchW - 19.0F, ctrlY + 3.0F, 16.0F, 16.0F, 8.0F,
                    NanoUiRenderer.mulAlpha(clrHov ? theme.cardBgHover : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(clrHov ? theme.cardBorderHover : 0, alpha),
                    clrHov ? 1.0F : 0.0F
            );
            NanoUiRenderer.drawCloseIcon(
                    this.tbSearchX + this.tbSearchW - 11.0F, topMidY, 6.5F,
                    NanoUiRenderer.mulAlpha(clrHov ? theme.textPrimary : theme.textMuted, alpha)
            );
        } else if (!this.searchFocused) {
            // Indice keycap '/' à droite du champ vide
            NanoUiRenderer.drawRoundedRect(
                    this.tbSearchX + this.tbSearchW - 19.0F, ctrlY + 3.0F, 16.0F, 16.0F, 3.5F,
                    NanoUiRenderer.mulAlpha(theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                    1.0F
            );
        }

        // Ligne 1 — Sélecteur de thème toujours lisible (pastille couleur + nom + chevron)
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
        float swatchCx = this.tbThemeX + 10.5F;
        NanoUiRenderer.drawCircle(swatchCx, topMidY, 4.0F, NanoUiRenderer.mulAlpha(theme.accent, alpha));
        NanoUiRenderer.drawRing(swatchCx, topMidY, 4.2F, 1.0F, NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha));
        NanoUiRenderer.drawChevronDownIcon(
                this.tbThemeX + this.tbThemeW - 9.5F, topMidY + 0.5F, 7.5F,
                NanoUiRenderer.mulAlpha(this.themePopoverOpen ? theme.textPrimary : theme.textMuted, alpha)
        );

        // Ligne 1 — Bouton HUD Style (avec icône sliders)
        boolean hudStyleHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.tbHudStyleX, ctrlY, this.tbHudStyleW, ctrlH);
        if (hudStyleHov) {
            hoveredElement = 2005;
        }
        int hudStyleBg = this.globalHudPanelOpen ? theme.accentSoft : (hudStyleHov ? theme.cardBgHover : theme.pillBg);
        int hudStyleBrd = this.globalHudPanelOpen ? theme.accent : (hudStyleHov ? theme.cardBorderHover : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(
                this.tbHudStyleX, ctrlY, this.tbHudStyleW, ctrlH, 6.0F,
                NanoUiRenderer.mulAlpha(hudStyleBg, alpha),
                NanoUiRenderer.mulAlpha(hudStyleBrd, alpha),
                1.0F
        );
        NanoUiRenderer.drawSlidersIcon(
                this.tbHudStyleX + 11.0F, topMidY, 8.5F,
                NanoUiRenderer.mulAlpha(this.globalHudPanelOpen ? theme.accentFg : theme.textSecondary, alpha)
        );

        // Ligne 1 — Bouton Edit HUD (avec icône grille)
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
        NanoUiRenderer.drawGridIcon(
                this.tbEditHudX + 11.0F, topMidY, 8.5F,
                NanoUiRenderer.mulAlpha(editHudHov ? theme.textPrimary : theme.textSecondary, alpha)
        );

        // Ligne 1 — Bouton Fermer ×
        boolean closeHov = interactive && NanoUiRenderer.inside(dmx, dmy, this.tbCloseX, ctrlY, TOP_CLOSE_W, ctrlH);
        if (closeHov) {
            hoveredElement = 2004;
            NanoUiRenderer.drawRoundedRect(
                    this.tbCloseX, ctrlY, TOP_CLOSE_W, ctrlH, 6.0F,
                    NanoUiRenderer.mulAlpha(theme.dangerBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.danger, alpha * 0.78F),
                    1.0F
            );
        }
        NanoUiRenderer.drawCloseIcon(
                this.tbCloseX + TOP_CLOSE_W * 0.5F, topMidY, 8.5F,
                NanoUiRenderer.mulAlpha(closeHov ? theme.danger : theme.textSecondary, alpha)
        );

        // Ligne 2 — Piste segmentée des 8 onglets (dont filtre rapide Active / Actifs)
        NanoUiRenderer.drawSegmentedTrack(
                this.subTrackX, this.subTrackY, this.subTrackW, this.subTrackH, 6.0F,
                NAV_TABS.length, this.activeTabPos, true, theme, alpha
        );
        float segPad = 2.0F;
        float segW = (this.subTrackW - segPad * 2.0F) / (float) NAV_TABS.length;
        for (int i = 0; i < NAV_TABS.length; i++) {
            float sx = this.subTrackX + segPad + i * segW;
            boolean sel = this.currentTab == NAV_TABS[i];
            boolean hov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, sx, this.subTrackY + segPad, segW, this.subTrackH - segPad * 2.0F);
            if (hov) {
                hoveredElement = 1000 + i;
                if (!sel) {
                    NanoUiRenderer.drawRoundedRect(
                            sx, this.subTrackY + segPad, segW, this.subTrackH - segPad * 2.0F, 4.5F,
                            NanoUiRenderer.mulAlpha(theme.cardBgHover, alpha * 0.75F), 0, 0.0F
                    );
                }
            }
        }

        // Pied de page : profils rapides, tier matériel, Disable all (2 étapes), langue, raccourcis
        float footY = py + ph - FOOTER_H;
        float footBtnY = footY + FOOT_BTN_Y_OFF;
        float footBtnH = FOOT_BTN_H;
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

        boolean tierHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.ftTierX, footBtnY, this.ftTierW, footBtnH);
        if (tierHov) {
            hoveredElement = 4009;
        }
        boolean tierCustom = !"auto".equals(PureFPSConfig.normalizeAdaptivePerformanceTier(PureFPSConfig.adaptivePerformanceTier));
        NanoUiRenderer.drawRoundedRect(
                this.ftTierX, footBtnY, this.ftTierW, footBtnH, 5.0F,
                NanoUiRenderer.mulAlpha(tierCustom ? theme.accentSoft : (tierHov ? theme.cardBgHover : theme.pillBg), alpha),
                NanoUiRenderer.mulAlpha(tierCustom ? theme.cardBorderActive : (tierHov ? theme.cardBorderHover : theme.cardBorder), alpha),
                1.0F
        );

        boolean disHov = mainInteractive && anyModuleActive
                && NanoUiRenderer.inside(dmx, dmy, this.ftDisableX, footBtnY, this.ftDisableW, footBtnH);
        if (disHov) {
            hoveredElement = 4010;
        }
        if (disableArmed) {
            NanoUiRenderer.drawRoundedRect(
                    this.ftDisableX, footBtnY, this.ftDisableW, footBtnH, 5.0F,
                    NanoUiRenderer.mulAlpha(theme.dangerBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.danger, alpha),
                    1.0F
            );
            float remFrac = NanoUiRenderer.clamp01((float) (this.disableConfirmUntilMs - nowMs) / (float) CONFIRM_TIMEOUT_MS);
            NanoUiRenderer.drawRoundedRect(
                    this.ftDisableX + 2.5F, footBtnY + footBtnH - 2.2F,
                    Math.max(2.0F, (this.ftDisableW - 5.0F) * remFrac), 1.6F, 0.8F,
                    NanoUiRenderer.mulAlpha(theme.danger, alpha), 0, 0.0F
            );
        } else if (disHov) {
            NanoUiRenderer.drawRoundedRect(
                    this.ftDisableX, footBtnY, this.ftDisableW, footBtnH, 5.0F,
                    NanoUiRenderer.mulAlpha(theme.dangerBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.danger, alpha * 0.72F),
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

        // Keycaps de raccourcis à droite du pied de page
        int menuKeyCode = ClientEventBridge.MENU_KEY.getKeyCode();
        String menuKeyLabel = (menuKeyCode == Keyboard.KEY_RSHIFT) ? "RShift" : GameSettings.getKeyDisplayString(menuKeyCode);
        String toggleLbl = en ? "toggle" : "menu";
        String searchLbl = en ? "search" : "recherche";
        float searchLblW = smallF.getStringWidth(searchLbl);
        float slashKeyW = 16.0F;
        float toggleLblW = smallF.getStringWidth(toggleLbl);
        float rshiftKeyW = Math.max(38.0F, smallF.getStringWidth(menuKeyLabel) + 10.0F);
        float rightEdge = px + pw - 12.0F;
        float searchLblX = rightEdge - searchLblW;
        float slashKeyX = searchLblX - slashKeyW - 4.0F;
        float toggleLblX = slashKeyX - toggleLblW - 10.0F;
        float rshiftKeyX = toggleLblX - rshiftKeyW - 4.0F;
        float keycapY = footY + 6.0F;
        boolean showKeycaps = rshiftKeyX > this.ftLangX + this.ftLangW + 10.0F;

        if (showKeycaps) {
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
        }

        // Fond et séparateur vertical du tiroir droit (Inspecteur ou HUD Global)
        if (hasRightDrawer) {
            float ix = getInspectorX();
            NanoUiRenderer.drawRoundedRect(
                    ix, py + HEADER_H + 1.0F, INSPECTOR_W - 1.0F, ph - HEADER_H - FOOTER_H - 2.0F, 0.0F,
                    NanoUiRenderer.mulAlpha(theme.cardBg, alpha * 0.50F), 0, 0.0F
            );
            NanoUiRenderer.drawHairlineDivider(ix, py + HEADER_H, ph - HEADER_H - FOOTER_H, true,
                    NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        }

        NanoUiRenderer.endBatch();

        // Textes marque Ligne 1
        boldSmallF.beginBatch();
        boldSmallF.drawVerticallyCentered("MASH CLIENT", px + 31.0F, py, TOP_BAR_H, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
        boldSmallF.endBatch();

        smallF.beginBatch();
        if (showVerPill) {
            smallF.drawVerticallyCentered("1.8.9", verPillX + 16.0F, topMidY - 7.5F, 15.0F,
                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha), true);
        }

        // Texte champ de recherche
        String searchDisplay;
        int searchCol;
        if (this.searchQuery.isEmpty() && !this.searchFocused) {
            searchDisplay = en ? "Search modules..." : "Rechercher un module...";
            searchCol = theme.textMuted;
        } else {
            boolean showCaret = this.searchFocused && ((nowMs / 460L) & 1L) == 0L;
            searchDisplay = showCaret ? (this.searchQuery + "|") : this.searchQuery;
            searchCol = theme.textPrimary;
        }
        float maxSearchTxtW = this.tbSearchW - 43.0F;
        smallF.drawVerticallyCentered(
                smallF.trimToWidthEllipsis(searchDisplay, maxSearchTxtW),
                this.tbSearchX + 21.0F, ctrlY, ctrlH,
                NanoUiRenderer.mulAlpha(searchCol, alpha), false
        );
        if (this.searchQuery.isEmpty() && !this.searchFocused) {
            smallF.drawVerticallyCentered("/", this.tbSearchX + this.tbSearchW - 11.0F, ctrlY + 3.0F, 16.0F,
                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha), true);
        }

        // Nom du thème sur le bouton sélecteur
        smallF.drawVerticallyCentered(
                smallF.trimToWidthEllipsis(theme.displayName, this.tbThemeW - 34.0F),
                this.tbThemeX + 19.0F, ctrlY, ctrlH,
                NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false
        );

        // Label HUD Style
        smallF.drawVerticallyCentered(
                en ? "HUD Style" : "Style HUD",
                this.tbHudStyleX + 20.0F, ctrlY, ctrlH,
                NanoUiRenderer.mulAlpha(this.globalHudPanelOpen ? theme.accentFg : theme.textPrimary, alpha), false
        );

        // Label Edit HUD
        smallF.drawVerticallyCentered(
                en ? "Edit HUD" : "Éditer HUD",
                this.tbEditHudX + 20.0F, ctrlY, ctrlH,
                NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false
        );

        // Ligne 2 — Labels des 8 onglets dans la piste segmentée
        for (int i = 0; i < NAV_TABS.length; i++) {
            float sx = this.subTrackX + segPad + i * segW;
            boolean sel = this.currentTab == NAV_TABS[i];
            boolean hov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, sx, this.subTrackY + segPad, segW, this.subTrackH - segPad * 2.0F);
            int col = sel ? theme.textOnAccent : (hov ? theme.textPrimary : theme.textSecondary);
            String tabLbl = (NAV_TABS[i] == NavTab.ACTIVE) ? getActiveTabDisplayLabel(en) : NAV_TABS[i].label();
            smallF.drawVerticallyCentered(
                    smallF.trimToWidthEllipsis(tabLbl, segW - 6.0F),
                    sx + segW * 0.5F,
                    this.subTrackY,
                    this.subTrackH,
                    NanoUiRenderer.mulAlpha(col, alpha),
                    true
            );
        }

        // Ligne 2 — Compteur de résultats aligné à droite
        String resLbl = getResultCountLabel(en);
        float resW = smallF.getStringWidth(resLbl);
        smallF.drawVerticallyCentered(
                resLbl,
                px + pw - 12.0F - resW,
                this.subTrackY,
                this.subTrackH,
                NanoUiRenderer.mulAlpha(theme.textMuted, alpha),
                false
        );

        // Textes pied de page
        smallF.drawVerticallyCentered(getFooterCountLabel(en), px + 12.0F, footY, FOOTER_H,
                NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false);

        String[] profNames = en ? PROFILE_NAMES_EN : PROFILE_NAMES_FR;
        for (int i = 0; i < 3; i++) {
            boolean sel = activeProf == FOOTER_PROFILES[i];
            int pCol = sel ? theme.textPrimary : theme.textMuted;
            smallF.drawVerticallyCentered(profNames[i], this.ftProfileX[i] + this.ftProfileW[i] * 0.5F,
                    footBtnY, footBtnH, NanoUiRenderer.mulAlpha(pCol, alpha), true);
        }

        smallF.drawVerticallyCentered(
                formatFooterTierLabel(en),
                this.ftTierX + this.ftTierW * 0.5F, footBtnY, footBtnH,
                NanoUiRenderer.mulAlpha(tierCustom ? theme.accentFg : (tierHov ? theme.textPrimary : theme.textSecondary), alpha),
                true
        );

        String disLabel = disableArmed
                ? (en ? "Confirm?" : "Confirmer ?")
                : (en ? "Disable all" : "Tout désactiver");
        int disTextCol = !anyModuleActive
                ? NanoUiRenderer.mulAlpha(theme.textMuted, 0.55F)
                : ((disableArmed || disHov) ? theme.danger : theme.textMuted);
        smallF.drawVerticallyCentered(
                disLabel,
                this.ftDisableX + this.ftDisableW * 0.5F, footBtnY, footBtnH,
                NanoUiRenderer.mulAlpha(disTextCol, alpha),
                true
        );

        smallF.drawVerticallyCentered(
                en ? "EN" : "FR",
                this.ftLangX + this.ftLangW * 0.5F, footBtnY, footBtnH,
                NanoUiRenderer.mulAlpha(langHov ? theme.textPrimary : theme.textSecondary, alpha),
                true
        );

        if (showKeycaps) {
            smallF.drawVerticallyCentered(menuKeyLabel, rshiftKeyX + rshiftKeyW * 0.5F, keycapY, 18.0F,
                    NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), true);
            smallF.drawVerticallyCentered(toggleLbl, toggleLblX, footY, FOOTER_H,
                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false);
            smallF.drawVerticallyCentered("/", slashKeyX + slashKeyW * 0.5F, keycapY, 18.0F,
                    NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), true);
            smallF.drawVerticallyCentered(searchLbl, searchLblX, footY, FOOTER_H,
                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false);
        }
        smallF.endBatch();

        // Infobulles du pied de page
        if (tierHov) {
            AdaptivePerformanceTuner.HardwareTier eff = AdaptivePerformanceTuner.getEffectiveTier();
            String tierTip;
            if (eff == AdaptivePerformanceTuner.HardwareTier.LOW) {
                tierTip = en ? TIER_TIP_LOW_EN : TIER_TIP_LOW_FR;
            } else if (eff == AdaptivePerformanceTuner.HardwareTier.HIGH) {
                tierTip = en ? TIER_TIP_HIGH_EN : TIER_TIP_HIGH_FR;
            } else {
                tierTip = en ? TIER_TIP_MID_EN : TIER_TIP_MID_FR;
            }
            setTooltip(tierTip, dmx, dmy);
        } else if (disHov) {
            setTooltip(disableArmed
                    ? (en ? "Click again within 3s to disable all active modules" : "Cliquez encore dans 3s pour tout désactiver")
                    : (en ? "Disable all active modules (requires 2 clicks)" : "Désactiver tous les modules actifs (2 clics requis)"),
                    dmx, dmy);
        }

        // Grille 4 colonnes (ou 2/3 colonnes quand un tiroir droit est ouvert)
        float gridX = getGridX();
        float gridY = getGridY();
        float gridW = getGridW();
        float gridH = getGridH();

        NanoUiRenderer.enableDesktopScissor(this.mc, gridX - 2.0F, gridY + this.currentOpenSlideY, gridW + 12.0F, gridH);
        int hoveredCard = -1;
        try {
            hoveredCard = renderModuleCardsGrid(gridX, gridY, gridW, gridH, dmx, dmy, alpha, mainInteractive, dt, theme, boldSmallF, bodyF, smallF);
        } finally {
            GL11.glDisable(GL11.GL_SCISSOR_TEST);
        }
        if (hoveredCard >= 0 && !this.themePopoverOpen) {
            hoveredElement = hoveredCard;
        }

        // Tiroir latéral droit : Inspecteur de module OU Studio HUD Global
        if (hasRightDrawer) {
            float ix = getInspectorX();
            float iy = getInspectorY();
            float iw = INSPECTOR_W - 4.0F;
            float ih = getInspectorH();
            NanoUiRenderer.enableDesktopScissor(this.mc, ix, iy + this.currentOpenSlideY, iw, ih);
            try {
                if (hasGlobalDrawer) {
                    renderGlobalHudDrawer(ix, iy, iw, ih, dmx, dmy, alpha, dt, theme, cardTitleF, smallF);
                } else {
                    renderSubSettingsInspector(ix, iy, iw, ih, dmx, dmy, alpha, dt, theme, cardTitleF, smallF);
                }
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
        } else if (this.pendingTooltip != null) {
            drawForegroundTooltip(dw, dh, alpha, theme, smallF);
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
        NanoUiRenderer.drawElevationShadow(popX, popY, POPOVER_W, popH, 8.5F, activeTheme, true, alpha);
        NanoUiRenderer.drawSurfacePanel(
                popX, popY, POPOVER_W, popH, 8.5F,
                NanoUiRenderer.mulAlpha(activeTheme.surfaceElevated, alpha),
                NanoUiRenderer.mulAlpha(activeTheme.surfaceElevated, alpha),
                NanoUiRenderer.mulAlpha(activeTheme.shellBorder, alpha),
                NanoUiRenderer.mulAlpha(activeTheme.innerHighlight, alpha),
                1.0F
        );

        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            float rowH = POPOVER_ROW_H - 2.0F;
            boolean sel = (opt == activeTheme);
            boolean hov = NanoUiRenderer.inside(dmx, dmy, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, rowH);
            boolean kbFocus = (this.themePopoverFocusIdx == i);
            if (hov) {
                hoveredRow = i;
                this.themePopoverFocusIdx = i;
            }
            if (sel || hov || kbFocus) {
                int bg = sel ? activeTheme.accentSoft : activeTheme.cardBgHover;
                int brd = sel ? activeTheme.cardBorderActive : (kbFocus ? activeTheme.focusRing : 0);
                NanoUiRenderer.drawRoundedRect(
                        popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, rowH, 5.5F,
                        NanoUiRenderer.mulAlpha(bg, alpha),
                        NanoUiRenderer.mulAlpha(brd, alpha),
                        brd != 0 ? 1.0F : 0.0F
                );
            }
            // Double pastille : surface du thème + accent du thème
            float cy = ry + rowH * 0.5F;
            NanoUiRenderer.drawCircle(popX + 16.0F, cy, 4.6F, NanoUiRenderer.mulAlpha(opt.shellBg, alpha));
            NanoUiRenderer.drawRing(popX + 16.0F, cy, 4.8F, 1.0F, NanoUiRenderer.mulAlpha(activeTheme.cardBorderHover, alpha));
            NanoUiRenderer.drawCircle(popX + 24.5F, cy, 3.6F, NanoUiRenderer.mulAlpha(opt.accent, alpha));
            NanoUiRenderer.drawRing(popX + 24.5F, cy, 3.8F, 0.9F, NanoUiRenderer.mulAlpha(activeTheme.cardBorder, alpha));

            if (sel) {
                NanoUiRenderer.drawCheckIcon(popX + POPOVER_W - 16.0F, cy, 8.5F, NanoUiRenderer.mulAlpha(activeTheme.accentFg, alpha));
            }
        }
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            float rowH = POPOVER_ROW_H - 2.0F;
            boolean sel = (opt == activeTheme);
            int txtCol = (sel || hoveredRow == i || this.themePopoverFocusIdx == i)
                    ? activeTheme.textPrimary : activeTheme.textSecondary;
            smallF.drawVerticallyCentered(
                    opt.displayName,
                    popX + 35.0F, ry, rowH,
                    NanoUiRenderer.mulAlpha(txtCol, alpha), false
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
            boolean mainInteractive,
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

        boolean mouseInViewport = mainInteractive && NanoUiRenderer.inside(dmx, dmy, gx, gy, gw, gh);
        boolean en = PureFPSConfig.isEnglish();
        int hoveredIdx = -1;
        this.emptyCtaVisible = false;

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
            int modIdx = getModuleIndex(m);
            boolean on = m.isEnabled();
            boolean inspected = inspectedModule == m;
            boolean hov = mouseInViewport && NanoUiRenderer.inside(dmx, dmy, cx, cy, cardW, CARD_H);
            if (hov) {
                hoveredIdx = i;
            }

            float hoverT = stepModuleHover(modIdx, hov, dt);
            float switchT = stepModuleSwitch(modIdx, on, dt);

            int baseBg = (inspected || on) ? theme.cardBgActive : theme.cardBg;
            int cardBg = NanoUiRenderer.lerpColor(baseBg, theme.cardBgHover, inspected ? hoverT * 0.35F : hoverT);
            int baseBrd = inspected ? theme.accent : (on ? theme.cardBorderActive : theme.cardBorder);
            int cardBrd = inspected ? theme.accent : NanoUiRenderer.lerpColor(baseBrd, theme.cardBorderHover, hoverT);

            if (inspected) {
                NanoUiRenderer.drawElevatedCard(
                        cx, cy, cardW, CARD_H, 8.0F,
                        cardBg, cardBrd, theme.innerHighlight, theme, false, alpha
                );
            } else {
                NanoUiRenderer.drawRoundedRect(
                        cx, cy, cardW, CARD_H, 8.0F,
                        NanoUiRenderer.mulAlpha(cardBg, alpha),
                        NanoUiRenderer.mulAlpha(cardBrd, alpha),
                        1.0F
                );
                if (on || hoverT > 0.08F) {
                    float hlFactor = on ? 0.90F : (hoverT * 0.65F);
                    NanoUiRenderer.drawTopHighlight(cx, cy, cardW, 8.0F, NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha * hlFactor));
                }
            }

            // Liseré accent gauche fluide quand actif ou inspecté
            float barAlpha = inspected ? 1.0F : switchT;
            if (barAlpha > 0.02F) {
                NanoUiRenderer.drawRoundedRect(
                        cx + 3.0F, cy + 10.0F, 2.4F, CARD_H - 20.0F, 1.2F,
                        NanoUiRenderer.mulAlpha(theme.accentFg, alpha * barAlpha), 0, 0.0F
                );
            }

            // Badge d'icône 20x20 arrondi en haut à gauche
            float iconBoxX = cx + 10.0F;
            float iconBoxY = cy + 8.0F;
            int iconBg = NanoUiRenderer.lerpColor(theme.pillBg, theme.accentSoft, switchT);
            int iconBrd = NanoUiRenderer.lerpColor(theme.cardBorder, theme.cardBorderActive, switchT);
            NanoUiRenderer.drawRoundedRect(
                    iconBoxX, iconBoxY, 20.0F, 20.0F, 5.5F,
                    NanoUiRenderer.mulAlpha(iconBg, alpha),
                    NanoUiRenderer.mulAlpha(iconBrd, alpha),
                    1.0F
            );
            int iconCol = inspected
                    ? theme.accentFg
                    : NanoUiRenderer.lerpColor(hov ? theme.textSecondary : theme.textMuted, theme.accentFg, switchT);
            NanoUiRenderer.drawModuleIcon(
                    m.getId(), m.getCategory(),
                    iconBoxX + 10.0F, iconBoxY + 10.0F, 10.8F,
                    NanoUiRenderer.mulAlpha(iconCol, alpha)
            );

            // Interrupteur pilule animé en haut à droite
            float swX = cx + cardW - 36.0F;
            float swY = cy + 11.0F;
            boolean swHov = hov && NanoUiRenderer.inside(dmx, dmy, swX - 2.0F, swY - 2.0F, 32.0F, 18.0F);
            NanoUiRenderer.drawPillSwitch(swX, swY, 28.0F, 14.0F, switchT, swHov || hov, theme, alpha);

            // Bouton engrenage discret en bas à droite + indicateur réglage modifié
            float gearX = cx + cardW - CARD_GEAR_X_OFF;
            float gearY = cy + CARD_H - CARD_GEAR_Y_OFF;
            boolean gearHov = hov && NanoUiRenderer.inside(dmx, dmy, gearX - 2.0F, gearY - 2.0F, CARD_GEAR_SIZE + 4.0F, CARD_GEAR_SIZE + 4.0F);
            if (gearHov || inspected) {
                NanoUiRenderer.drawRoundedRect(
                        gearX, gearY, CARD_GEAR_SIZE, CARD_GEAR_SIZE, 5.0F,
                        NanoUiRenderer.mulAlpha(inspected ? theme.accentSoft : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(inspected ? theme.cardBorderActive : theme.cardBorderHover, alpha),
                        1.0F
                );
            }
            int gearCol = inspected ? theme.accentFg : (gearHov ? theme.textPrimary : theme.textMuted);
            NanoUiRenderer.drawGearIcon(gearX + CARD_GEAR_SIZE * 0.5F, gearY + CARD_GEAR_SIZE * 0.5F, 9.0F, NanoUiRenderer.mulAlpha(gearCol, alpha));
            if (hasModifiedSettings(m)) {
                NanoUiRenderer.drawCircle(gearX + CARD_GEAR_SIZE - 2.5F, gearY + 2.5F, 2.0F, NanoUiRenderer.mulAlpha(theme.accentFg, alpha));
            }

            // Badge discret "G" si widget HUD héritant du Global HUD Style
            if (m.isInheritingGlobalHudStyle()) {
                float gbX = gearX - 17.0F;
                float gbY = gearY + 2.5F;
                boolean gbHov = hov && NanoUiRenderer.inside(dmx, dmy, gbX, gbY, 14.0F, 13.0F);
                NanoUiRenderer.drawRoundedRect(
                        gbX, gbY, 14.0F, 13.0F, 3.5F,
                        NanoUiRenderer.mulAlpha(theme.accentSoft, alpha),
                        NanoUiRenderer.mulAlpha(gbHov ? theme.accent : theme.cardBorderActive, alpha),
                        1.0F
                );
                if (gbHov) {
                    setTooltip(en ? "Inherited from Global HUD Style" : "Hérité du Style HUD Global", dmx, dmy);
                }
            }
        }

        // État vide : bouton cliquable Clear search / Show all
        if (total == 0) {
            boolean hasSearch = !this.searchQuery.isEmpty();
            String ctaLbl = hasSearch
                    ? (en ? "Clear search" : "Effacer la recherche")
                    : (en ? "Show all modules" : "Voir tous les modules");
            this.emptyCtaW = Math.max(118.0F, smallF.getStringWidth(ctaLbl) + 28.0F);
            this.emptyCtaH = 26.0F;
            this.emptyCtaX = gx + (gw - this.emptyCtaW) * 0.5F;
            this.emptyCtaY = gy + gh * 0.44F + 24.0F;
            this.emptyCtaVisible = true;
            boolean ctaHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH);
            NanoUiRenderer.drawRoundedRect(
                    this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH, 6.5F,
                    NanoUiRenderer.mulAlpha(ctaHov ? theme.cardBgHover : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(ctaHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                    1.0F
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
            int titleCol = (m.isEnabled() || inspectedModule == m) ? theme.textPrimary : theme.textSecondary;
            String title = boldSmallF.trimToWidthEllipsis(m.getDisplayName(), cardW - 78.0F);
            boldSmallF.drawVerticallyCentered(title, cx + 35.5F, cy + 8.0F, 20.0F, NanoUiRenderer.mulAlpha(titleCol, alpha), false);
        }
        boldSmallF.endBatch();

        if (total == 0) {
            String emptyMsg = !this.searchQuery.isEmpty()
                    ? ((en ? "No mods matching \"" : "Aucun résultat pour \"") + this.searchQuery + "\"")
                    : (en ? "No active modules" : "Aucun module actif");
            bodyF.drawCentered(emptyMsg, gx + gw * 0.5F, gy + gh * 0.44F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false);

            String ctaLbl = !this.searchQuery.isEmpty()
                    ? (en ? "Clear search" : "Effacer la recherche")
                    : (en ? "Show all modules" : "Voir tous les modules");
            smallF.drawVerticallyCentered(ctaLbl, this.emptyCtaX + this.emptyCtaW * 0.5F,
                    this.emptyCtaY, this.emptyCtaH, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), true);
        }

        // Descriptions 2 lignes zéro troncature + micro-badge "G"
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
            boolean inherited = m.isInheritingGlobalHudStyle();
            float maxL1 = cardW - 20.0F;
            float maxL2 = inherited ? (cardW - 57.0F) : (cardW - 40.0F);
            smallF.wrapTwoLines(m.getDescription(), maxL1, maxL2, this.descWrapScratch);
            String line1 = this.descWrapScratch[0];
            String line2 = this.descWrapScratch[1];

            int descCol = (hoveredIdx == i) ? theme.textSecondary : theme.textMuted;
            int colA = NanoUiRenderer.mulAlpha(descCol, alpha);
            if (!line1.isEmpty()) {
                smallF.drawString(line1, cx + 10.0F, cy + 32.5F, colA);
            }
            if (!line2.isEmpty()) {
                smallF.drawString(line2, cx + 10.0F, cy + 45.5F, colA);
            }
            if (hoveredIdx == i && this.pendingTooltip == null && line2.endsWith("\u2026")) {
                setTooltip(m.getDescription(), dmx, dmy);
            }
            if (inherited) {
                float gbX = cx + cardW - CARD_GEAR_X_OFF - 17.0F;
                float gbY = cy + CARD_H - CARD_GEAR_Y_OFF + 2.5F;
                smallF.drawVerticallyCentered("G", gbX + 7.0F, gbY, 13.0F, NanoUiRenderer.mulAlpha(theme.accentFg, alpha), true);
            }
        }
        smallF.endBatch();

        // Fondus haut/bas + scrollbar par-dessus cartes ET textes pour un fondu propre
        if (gridMaxScroll > 0.5F) {
            NanoUiRenderer.beginBatch();
            NanoUiRenderer.drawScrollEdgeFades(
                    gx - 2.0F, gy, gw + 4.0F, gh,
                    gridScroll, gridMaxScroll,
                    NanoUiRenderer.mulAlpha(theme.shellBg, alpha)
            );
            float sbTrackX = gx + gw + 4.0F;
            boolean sbHov = mainInteractive && NanoUiRenderer.inside(dmx, dmy, sbTrackX - 4.0F, gy, 11.0F, gh);
            NanoUiRenderer.drawScrollbar(
                    sbTrackX, gy + 2.0F, 3.0F, gh - 4.0F,
                    gridScroll, gridMaxScroll, gh,
                    sbHov, this.activeScrollbarId == 0, theme, alpha
            );
            NanoUiRenderer.endBatch();
        }

        return hoveredIdx;
    }

    private float getInspectorHeaderHeight(MashModule mod) {
        if (mod == MashModules.MOD_CROSSHAIR) {
            return 101.0F;
        }
        return (mod != null && mod.isHudWidget()) ? 86.0F : 64.0F;
    }

    private static boolean isOverriddenByGlobalStyle(MashModule mod, MashSetting s) {
        if (mod == null || s == null || !mod.isInheritingGlobalHudStyle()) {
            return false;
        }
        String sid = s.getId();
        return "hud_bg".equals(sid)
                || "hud_bg_alpha".equals(sid)
                || "hud_radius".equals(sid)
                || "hud_border".equals(sid)
                || "hud_border_width".equals(sid)
                || "hud_shadow".equals(sid)
                || "hud_text_col".equals(sid)
                || "hud_accent_col".equals(sid);
    }

    private static boolean isHudThemeColorSetting(MashSetting.ColorSetting cs) {
        if (cs == null) {
            return false;
        }
        String sid = cs.getId();
        return "hud_text_col".equals(sid) || "hud_accent_col".equals(sid);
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
        boolean isHud = mod.isHudWidget();
        boolean en = PureFPSConfig.isEnglish();
        float headerBlockH = getInspectorHeaderHeight(mod);
        float listY = iy + headerBlockH;
        float listH = Math.max(48.0F, ih - headerBlockH - DRAWER_FOOT_H);
        float rx = ix + DRAWER_PAD_X;
        float rw = iw - DRAWER_PAD_X - 12.0F; // réserve 12px à droite pour la scrollbar visible
        float fullW = iw - DRAWER_PAD_X * 2.0F;

        NanoUiRenderer.beginBatch();
        float swAnim = stepGlobalSwitch(5, mod.isEnabled(), dt);
        boolean swHov = interactive && NanoUiRenderer.inside(dmx, dmy, ix + iw - 66.0F, iy + 8.0F, 32.0F, 18.0F);
        NanoUiRenderer.drawPillSwitch(ix + iw - 64.0F, iy + 10.0F, 28.0F, 14.0F, swAnim, swHov, theme, alpha);

        float clsX = ix + iw - DRAWER_PAD_X - 20.0F;
        boolean clsHov = interactive && NanoUiRenderer.inside(dmx, dmy, clsX, iy + 7.0F, 20.0F, 20.0F);
        NanoUiRenderer.drawRoundedRect(
                clsX, iy + 7.0F, 20.0F, 20.0F, 5.5F,
                NanoUiRenderer.mulAlpha(clsHov ? theme.dangerBg : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(clsHov ? theme.danger : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.drawCloseIcon(clsX + 10.0F, iy + 17.0F, 8.0F,
                NanoUiRenderer.mulAlpha(clsHov ? theme.danger : theme.textSecondary, alpha));

        boolean badgeHov = false;
        if (isCrosshair) {
            float prevX = rx;
            float prevY = iy + 59.0F;
            float prevW = fullW;
            float prevH = 34.0F;
            NanoUiRenderer.drawRoundedRect(prevX, prevY, prevW, prevH, 6.5F,
                    NanoUiRenderer.mulAlpha(theme.inputBg, alpha),
                    NanoUiRenderer.mulAlpha(theme.cardBorder, alpha), 1.0F);
            drawMiniCrosshairPreview(prevX + prevW * 0.5F, prevY + prevH * 0.5F, alpha);
        } else if (isHud) {
            boolean inherited = mod.isInheritingGlobalHudStyle();
            badgeHov = interactive && NanoUiRenderer.inside(dmx, dmy, rx, iy + 58.0F, fullW, 20.0F);
            int badgeBg = inherited
                    ? (badgeHov ? NanoUiRenderer.lerpColor(theme.accentSoft, theme.cardBgHover, 0.35F) : theme.accentSoft)
                    : (badgeHov ? theme.cardBgHover : theme.pillBg);
            int badgeBrd = inherited
                    ? (badgeHov ? theme.accent : theme.cardBorderActive)
                    : (badgeHov ? theme.cardBorderHover : theme.cardBorder);
            NanoUiRenderer.drawRoundedRect(
                    rx, iy + 58.0F, fullW, 20.0F, 5.5F,
                    NanoUiRenderer.mulAlpha(badgeBg, alpha),
                    NanoUiRenderer.mulAlpha(badgeBrd, alpha),
                    1.0F
            );
        }

        NanoUiRenderer.drawHairlineDivider(rx, listY - 3.0F, fullW, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        NanoUiRenderer.endBatch();

        cardTitleF.drawString(
                cardTitleF.trimToWidthEllipsis(mod.getDisplayName(), iw - 80.0F),
                rx, iy + 7.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha)
        );
        String subLine = en
                ? (mod.getCategory().getDisplayName() + (isHud ? "  \u00B7  HUD Widget" : "  \u00B7  Module"))
                : (mod.getEnglishName() + "  \u00B7  " + mod.getCategory().getDisplayName());
        smallF.drawString(
                smallF.trimToWidthEllipsis(subLine, iw - 80.0F),
                rx, iy + 26.0F, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha)
        );
        smallF.drawString(
                smallF.trimToWidthEllipsis(mod.getDescription(), fullW),
                rx, iy + 41.0F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha)
        );
        if (isHud) {
            boolean inherited = mod.isInheritingGlobalHudStyle();
            String badgeTxt;
            int badgeTxtCol;
            if (inherited) {
                badgeTxt = en ? "Inherited from Global  \u00B7  Edit" : "Hérité du global  \u00B7  Éditer";
                badgeTxtCol = theme.accentFg;
            } else if (!mod.usesGlobalHudStyle()) {
                badgeTxt = en ? "Individual Override Active" : "Style individuel actif";
                badgeTxtCol = theme.textPrimary;
            } else {
                badgeTxt = en ? "Global Sync OFF  \u00B7  Open Global" : "Sync Globale OFF  \u00B7  Ouvrir Global";
                badgeTxtCol = theme.textSecondary;
            }
            smallF.drawVerticallyCentered(
                    smallF.trimToWidthEllipsis(badgeTxt, fullW - 8.0F),
                    rx + fullW * 0.5F, iy + 58.0F, 20.0F,
                    NanoUiRenderer.mulAlpha(badgeTxtCol, alpha), true
            );
            if (badgeHov) {
                setTooltip(en ? "Click to open Global HUD Style" : "Cliquer pour ouvrir le Style HUD Global", dmx, dmy);
            }
        }

        List<MashSetting> settings = mod.getSettings();
        float totalH = 8.0F;
        for (int i = 0; i < settings.size(); i++) {
            totalH += getSettingRowHeight(settings.get(i));
        }
        inspectorMaxScroll = Math.max(0.0F, totalH - listH);
        inspectorScrollTarget = NanoUiRenderer.clamp(inspectorScrollTarget, 0.0F, inspectorMaxScroll);
        inspectorScroll = NanoUiRenderer.clamp(inspectorScroll, 0.0F, inspectorMaxScroll);

        NanoUiRenderer.enableDesktopScissor(this.mc, ix, listY + this.currentOpenSlideY, iw, listH);
        boolean inList = interactive && NanoUiRenderer.inside(dmx, dmy, ix, listY, iw, listH);

        float curY = listY + 4.0F - inspectorScroll;
        NanoUiRenderer.beginBatch();
        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                boolean overridden = isOverriddenByGlobalStyle(mod, s);
                float rowAlpha = overridden ? (alpha * 0.46F) : alpha;
                boolean isGlobalToggleRow = isHud && "hud_use_global".equals(s.getId());
                float cardH = rowH - DRAWER_ROW_GAP;
                boolean rowHov = inList && NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, cardH);
                int rowBg = overridden ? theme.pillBg : (rowHov ? theme.cardBgHover : theme.cardBg);
                int rowBrd = (isGlobalToggleRow && mod.isInheritingGlobalHudStyle())
                        ? theme.cardBorderActive
                        : ((rowHov && !overridden) ? theme.cardBorderHover : theme.cardBorder);
                NanoUiRenderer.drawRoundedRect(
                        rx, curY, rw, cardH, 6.5F,
                        NanoUiRenderer.mulAlpha(rowBg, rowAlpha),
                        NanoUiRenderer.mulAlpha(rowBrd, rowAlpha),
                        1.0F
                );
                if (isGlobalToggleRow && mod.isInheritingGlobalHudStyle()) {
                    NanoUiRenderer.drawTopHighlight(rx, curY, rw, 6.5F, NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha));
                }
                if (rowHov && overridden && this.pendingTooltip == null) {
                    setTooltip(en
                            ? "Controlled by Global HUD Style · Toggle 'Global Style' OFF to customize"
                            : "Piloté par le Style HUD Global · Désactivez 'Style global' pour personnaliser",
                            dmx, dmy);
                }
                drawSettingShapes(i, s, rx, curY, rw, dmx, dmy, rowAlpha, dt, theme);
            }
            curY += rowH;
        }
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        curY = listY + 4.0F - inspectorScroll;
        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                boolean overridden = isOverriddenByGlobalStyle(mod, s);
                float rowAlpha = overridden ? (alpha * 0.46F) : alpha;
                drawSettingLabels(smallF, s, rx, curY, rw, rowAlpha, en, theme);
            }
            curY += rowH;
        }
        smallF.endBatch();

        // Fondus de bord + scrollbar verticale visible par-dessus les lignes ET le texte
        if (inspectorMaxScroll > 0.5F) {
            NanoUiRenderer.beginBatch();
            NanoUiRenderer.drawScrollEdgeFades(
                    ix + 1.0F, listY, iw - 2.0F, listH,
                    inspectorScroll, inspectorMaxScroll,
                    NanoUiRenderer.mulAlpha(theme.shellBg, alpha)
            );
            float sbTrackX = ix + iw - 6.5F;
            boolean sbHov = interactive && NanoUiRenderer.inside(dmx, dmy, sbTrackX - 4.0F, listY, 11.0F, listH);
            NanoUiRenderer.drawScrollbar(
                    sbTrackX, listY + 4.0F, 3.0F, listH - 8.0F,
                    inspectorScroll, inspectorMaxScroll, listH,
                    sbHov, this.activeScrollbarId == 1, theme, alpha
            );
            NanoUiRenderer.endBatch();
        }

        NanoUiRenderer.enableDesktopScissor(this.mc, ix, iy + this.currentOpenSlideY, iw, ih);
        float resetY = iy + ih - DRAWER_FOOT_BTN_Y_OFF;
        boolean resetHov = interactive && NanoUiRenderer.inside(dmx, dmy, rx, resetY, fullW, DRAWER_FOOT_BTN_H);
        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawRoundedRect(
                rx, resetY, fullW, DRAWER_FOOT_BTN_H, 6.0F,
                NanoUiRenderer.mulAlpha(resetHov ? theme.dangerBg : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(resetHov ? theme.danger : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.endBatch();

        smallF.drawVerticallyCentered(
                en ? "Reset defaults" : "Réinitialiser",
                rx + fullW * 0.5F, resetY, DRAWER_FOOT_BTN_H,
                NanoUiRenderer.mulAlpha(resetHov ? theme.danger : theme.textSecondary, alpha), true
        );
    }

    // =========================================================================
    // Tiroir Studio HUD Global (Scale, Anti-Overlap & Style Visuel Partagé)
    // =========================================================================
    private static float getGlobalHudSectionHeaderHeight(int rowIdx) {
        return (rowIdx == 0 || rowIdx == 3 || rowIdx == 11) ? 18.0F : 0.0F;
    }

    private static String getGlobalHudSectionTitle(int rowIdx, boolean en) {
        if (rowIdx == 0) {
            return en ? "Scale & Placement" : "Échelle & Placement";
        }
        if (rowIdx == 3) {
            return en ? "Surface & Borders" : "Surface & Contours";
        }
        if (rowIdx == 11) {
            return en ? "Text & Accent" : "Texte & Accent";
        }
        return null;
    }

    private float getGlobalHudRowHeight(int rowIdx) {
        switch (rowIdx) {
            case 0: // Global Scale slider
            case 5: // Opacity slider
            case 8: // Border width slider
            case 10: // Corner radius slider
                return DRAWER_SLIDER_ROW_H;
            case 1: // Scale presets row
                return DRAWER_PRESET_ROW_H;
            case 6: // Bg Color (slot 0)
                return expandedGlobalColorSlot == 0 ? COLOR_ROW_EXPANDED_H : COLOR_ROW_COLLAPSED_H;
            case 9: // Border Color (slot 1)
                return expandedGlobalColorSlot == 1 ? COLOR_ROW_EXPANDED_H : COLOR_ROW_COLLAPSED_H;
            case 12: // Text Color (slot 2)
                return expandedGlobalColorSlot == 2 ? COLOR_ROW_EXPANDED_H : COLOR_ROW_COLLAPSED_H;
            case 13: // Accent Color (slot 3)
                return expandedGlobalColorSlot == 3 ? COLOR_ROW_EXPANDED_H : COLOR_ROW_COLLAPSED_H;
            default: // Boolean toggles (2, 3, 4, 7, 11)
                return DRAWER_ROW_H;
        }
    }

    private int getGlobalColorRaw(int slot) {
        switch (slot) {
            case 0: return PureFPSConfig.globalHudBgColor;
            case 1: return PureFPSConfig.globalHudBorderColor;
            case 2: return PureFPSConfig.globalHudTextColor;
            case 3: return PureFPSConfig.globalHudAccentColor;
            default: return 0;
        }
    }

    private void setGlobalColorRaw(int slot, int argb) {
        switch (slot) {
            case 0: PureFPSConfig.globalHudBgColor = argb; break;
            case 1: PureFPSConfig.globalHudBorderColor = argb; break;
            case 2: PureFPSConfig.globalHudTextColor = argb; break;
            case 3: PureFPSConfig.globalHudAccentColor = argb; break;
            default: return;
        }
        HudCache.markDirty();
        PureFPSConfig.markDirty();
    }

    private int resolveGlobalColorForUi(int slot, UiThemePalette theme) {
        int raw = getGlobalColorRaw(slot);
        if (raw != 0) {
            return raw;
        }
        switch (slot) {
            case 0: return theme.hudBg;
            case 1: return theme.hudBorder;
            case 2: return theme.hudText;
            case 3: return theme.accent;
            default: return theme.accent;
        }
    }

    private void applyGlobalSliderFraction(int sliderId, float frac) {
        float f = NanoUiRenderer.clamp01(frac);
        if (sliderId == 1) {
            float raw = 0.50F + f * 1.50F;
            float snapped = Math.round(raw / 0.05F) * 0.05F;
            PureFPSConfig.setGlobalHudScale(snapped);
        } else if (sliderId == 2) {
            int raw = Math.round(f * 100.0F);
            PureFPSConfig.globalHudBgAlpha = PureFPSConfig.clampInt((Math.round(raw / 5.0F)) * 5, 0, 100);
            HudCache.markDirty();
            PureFPSConfig.markDirty();
        } else if (sliderId == 3) {
            float raw = 0.5F + f * 2.5F;
            PureFPSConfig.globalHudBorderWidth = PureFPSConfig.sanitizeFloat(Math.round(raw / 0.5F) * 0.5F, 0.5F, 3.0F, 1.0F);
            HudCache.markDirty();
            PureFPSConfig.markDirty();
        } else if (sliderId == 4) {
            float raw = f * 12.0F;
            PureFPSConfig.globalHudRadius = PureFPSConfig.sanitizeFloat(Math.round(raw / 0.5F) * 0.5F, 0.0F, 12.0F, 4.0F);
            HudCache.markDirty();
            PureFPSConfig.markDirty();
        }
    }

    private void applyGlobalColorSliderFraction(int slot, int channel, float frac, UiThemePalette theme) {
        int base = resolveGlobalColorForUi(slot, theme);
        int r = (base >>> 16) & 0xFF;
        int g = (base >>> 8) & 0xFF;
        int b = base & 0xFF;
        int a = (base >>> 24) & 0xFF;
        if (a == 0) {
            a = 255;
        }
        Color.RGBtoHSB(r, g, b, globalHsbScratch);
        float h = globalHsbScratch[0];
        float s = globalHsbScratch[1];
        float v = globalHsbScratch[2];
        if (channel == 0) {
            h = frac;
        } else if (channel == 1) {
            s = frac;
        } else if (channel == 2) {
            v = frac;
        } else if (channel == 3) {
            a = Math.max(1, Math.round(frac * 255.0F));
        }
        int next = NanoUiRenderer.withAlpha(Color.HSBtoRGB(h, s, v), a);
        if (next == 0) {
            next = 0x01000000;
        }
        setGlobalColorRaw(slot, next);
    }

    private void renderGlobalHudDrawer(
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
        boolean en = PureFPSConfig.isEnglish();
        boolean interactive = alpha > 0.72F && !this.themePopoverOpen;
        float headerH = DRAWER_GLOBAL_HEADER_H;
        float listY = iy + headerH;
        float listH = Math.max(60.0F, ih - headerH - DRAWER_FOOT_H);
        float rx = ix + DRAWER_PAD_X;
        float rw = iw - DRAWER_PAD_X - 12.0F; // réserve 12px à droite pour la scrollbar visible
        float fullW = iw - DRAWER_PAD_X * 2.0F;

        NanoUiRenderer.beginBatch();
        float clsX = ix + iw - DRAWER_PAD_X - 20.0F;
        boolean clsHov = interactive && NanoUiRenderer.inside(dmx, dmy, clsX, iy + 7.0F, 20.0F, 20.0F);
        NanoUiRenderer.drawRoundedRect(
                clsX, iy + 7.0F, 20.0F, 20.0F, 5.5F,
                NanoUiRenderer.mulAlpha(clsHov ? theme.dangerBg : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(clsHov ? theme.danger : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.drawCloseIcon(clsX + 10.0F, iy + 17.0F, 8.0F,
                NanoUiRenderer.mulAlpha(clsHov ? theme.danger : theme.textSecondary, alpha));
        NanoUiRenderer.drawHairlineDivider(rx, listY - 3.0F, fullW, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
        NanoUiRenderer.endBatch();

        cardTitleF.drawString(
                cardTitleF.trimToWidthEllipsis(en ? "Global HUD Style" : "Style HUD Global", iw - 44.0F),
                rx, iy + 7.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha)
        );
        smallF.drawString(
                smallF.trimToWidthEllipsis(en ? "Scale, Anti-Overlap & Shared Look" : "Échelle, Placement & Style partagé", iw - 44.0F),
                rx, iy + 27.0F, NanoUiRenderer.mulAlpha(theme.textMuted, alpha)
        );

        float totalH = 8.0F;
        for (int r = 0; r < 14; r++) {
            totalH += getGlobalHudSectionHeaderHeight(r) + getGlobalHudRowHeight(r);
        }
        globalHudMaxScroll = Math.max(0.0F, totalH - listH);
        globalHudScrollTarget = NanoUiRenderer.clamp(globalHudScrollTarget, 0.0F, globalHudMaxScroll);
        globalHudScroll = NanoUiRenderer.clamp(globalHudScroll, 0.0F, globalHudMaxScroll);

        NanoUiRenderer.enableDesktopScissor(this.mc, ix, listY + this.currentOpenSlideY, iw, listH);
        boolean inList = interactive && NanoUiRenderer.inside(dmx, dmy, ix, listY, iw, listH);
        boolean styleOn = PureFPSConfig.globalHudStyleEnabled;

        // Passe formes
        float curY = listY + 4.0F - globalHudScroll;
        NanoUiRenderer.beginBatch();
        for (int r = 0; r < 14; r++) {
            float secH = getGlobalHudSectionHeaderHeight(r);
            if (secH > 0.0F) {
                if (curY + secH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                    String secTitle = getGlobalHudSectionTitle(r, en);
                    float secTxtW = smallF.getStringWidth(secTitle);
                    float lineX = rx + secTxtW + 8.0F;
                    float lineW = (rx + rw) - lineX;
                    if (lineW > 8.0F) {
                        NanoUiRenderer.drawHairlineDivider(lineX, curY + secH * 0.5F, lineW, false,
                                NanoUiRenderer.mulAlpha(theme.shellBorder, alpha * 0.72F));
                    }
                }
                curY += secH;
            }
            float rowH = getGlobalHudRowHeight(r);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                boolean dimmed = (r >= 4 && !styleOn);
                float rAlpha = dimmed ? (alpha * 0.52F) : alpha;
                float cardH = rowH - DRAWER_ROW_GAP;
                boolean rowHov = inList && NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, cardH);
                int rowBg = (rowHov && !dimmed) ? theme.cardBgHover : theme.cardBg;
                int cardBrd = (r == 3 && styleOn)
                        ? theme.cardBorderActive
                        : ((rowHov && !dimmed) ? theme.cardBorderHover : theme.cardBorder);
                if (r != 1) {
                    NanoUiRenderer.drawRoundedRect(
                            rx, curY, rw, cardH, 6.5F,
                            NanoUiRenderer.mulAlpha(rowBg, rAlpha),
                            NanoUiRenderer.mulAlpha(cardBrd, rAlpha),
                            1.0F
                    );
                    if (r == 3 && styleOn) {
                        NanoUiRenderer.drawTopHighlight(rx, curY, rw, 6.5F, NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha));
                    }
                }
                drawGlobalHudRowShapes(r, rx, curY, rw, dmx, dmy, rAlpha, dt, theme);
            }
            curY += rowH;
        }
        NanoUiRenderer.endBatch();

        // Passe textes
        smallF.beginBatch();
        curY = listY + 4.0F - globalHudScroll;
        for (int r = 0; r < 14; r++) {
            float secH = getGlobalHudSectionHeaderHeight(r);
            if (secH > 0.0F) {
                if (curY + secH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                    smallF.drawVerticallyCentered(
                            getGlobalHudSectionTitle(r, en),
                            rx + 2.0F, curY, secH,
                            NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false
                    );
                }
                curY += secH;
            }
            float rowH = getGlobalHudRowHeight(r);
            if (curY + rowH >= listY - 4.0F && curY <= listY + listH + 4.0F) {
                float rAlpha = (r >= 4 && !styleOn) ? (alpha * 0.52F) : alpha;
                drawGlobalHudRowLabels(smallF, r, rx, curY, rw, rAlpha, en, theme);
            }
            curY += rowH;
        }
        smallF.endBatch();

        // Fondus haut/bas + scrollbar verticale visible par-dessus les lignes ET le texte
        if (globalHudMaxScroll > 0.5F) {
            NanoUiRenderer.beginBatch();
            NanoUiRenderer.drawScrollEdgeFades(
                    ix + 1.0F, listY, iw - 2.0F, listH,
                    globalHudScroll, globalHudMaxScroll,
                    NanoUiRenderer.mulAlpha(this.hudCanvasMode ? theme.surfaceElevated : theme.shellBg, alpha)
            );
            float sbTrackX = ix + iw - 6.5F;
            boolean sbHov = interactive && NanoUiRenderer.inside(dmx, dmy, sbTrackX - 4.0F, listY, 11.0F, listH);
            NanoUiRenderer.drawScrollbar(
                    sbTrackX, listY + 4.0F, 3.0F, listH - 8.0F,
                    globalHudScroll, globalHudMaxScroll, listH,
                    sbHov, this.activeScrollbarId == 2, theme, alpha
            );
            NanoUiRenderer.endBatch();
        }

        // Pied de tiroir : Appliquer à tous + Réinitialiser
        NanoUiRenderer.enableDesktopScissor(this.mc, ix, iy + this.currentOpenSlideY, iw, ih);
        float footW = fullW;
        float btnY = iy + ih - DRAWER_FOOT_BTN_Y_OFF;
        float gap = 6.0F;
        float applyW = (footW - gap) * 0.62F;
        float resetX = rx + applyW + gap;
        float resetW = footW - applyW - gap;
        boolean applyHov = interactive && NanoUiRenderer.inside(dmx, dmy, rx, btnY, applyW, DRAWER_FOOT_BTN_H);
        boolean resetHov = interactive && NanoUiRenderer.inside(dmx, dmy, resetX, btnY, resetW, DRAWER_FOOT_BTN_H);

        NanoUiRenderer.beginBatch();
        int applyBg = applyHov ? NanoUiRenderer.lerpColor(theme.accent, theme.textPrimary, 0.14F) : theme.accent;
        NanoUiRenderer.drawRoundedRect(rx, btnY, applyW, DRAWER_FOOT_BTN_H, 6.0F, NanoUiRenderer.mulAlpha(applyBg, alpha), 0, 0.0F);
        NanoUiRenderer.drawRoundedRect(
                resetX, btnY, resetW, DRAWER_FOOT_BTN_H, 6.0F,
                NanoUiRenderer.mulAlpha(resetHov ? theme.dangerBg : theme.pillBg, alpha),
                NanoUiRenderer.mulAlpha(resetHov ? theme.danger : theme.cardBorder, alpha),
                1.0F
        );
        NanoUiRenderer.endBatch();

        smallF.drawVerticallyCentered(
                en ? "Apply to All" : "Appliquer à tous",
                rx + applyW * 0.5F, btnY, DRAWER_FOOT_BTN_H,
                NanoUiRenderer.mulAlpha(theme.textOnAccent, alpha), true
        );
        smallF.drawVerticallyCentered(
                en ? "Reset" : "Réinit.",
                resetX + resetW * 0.5F, btnY, DRAWER_FOOT_BTN_H,
                NanoUiRenderer.mulAlpha(resetHov ? theme.danger : theme.textSecondary, alpha), true
        );
    }

    private void drawGlobalHudRowShapes(
            int r, float rx, float ry, float rw, float dmx, float dmy, float alpha, float dt, UiThemePalette theme
    ) {
        switch (r) {
            case 0: {
                float frac = NanoUiRenderer.clamp01((PureFPSConfig.globalHudScale - 0.50F) / 1.50F);
                float sx = rx + 9.0F;
                float sw = rw - 18.0F;
                boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 18.0F, sw + 8.0F, 18.0F);
                NanoUiRenderer.drawSlider(sx, ry + 24.5F, sw, frac,
                        NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeGlobalSliderId == 1);
                break;
            }
            case 1: {
                float gap = 4.0F;
                float btnW = (rw - gap * 4.0F) / 5.0F;
                for (int i = 0; i < 5; i++) {
                    float bx = rx + i * (btnW + gap);
                    boolean active = i < 4 && Math.abs(PureFPSConfig.globalHudScale - HUD_SCALE_PRESETS[i]) < 0.015F;
                    boolean hov = NanoUiRenderer.inside(dmx, dmy, bx, ry + 2.0F, btnW, 22.0F);
                    int bg = active ? theme.accentSoft : (hov ? theme.cardBgHover : theme.pillBg);
                    int brd = active ? theme.cardBorderActive : (hov ? theme.cardBorderHover : theme.cardBorder);
                    NanoUiRenderer.drawRoundedRect(bx, ry + 2.0F, btnW, 22.0F, 5.0F,
                            NanoUiRenderer.mulAlpha(bg, alpha), NanoUiRenderer.mulAlpha(brd, alpha), 1.0F);
                }
                break;
            }
            case 2:
                NanoUiRenderer.drawPillSwitch(rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F,
                        stepGlobalSwitch(0, PureFPSConfig.hudAntiOverlap, dt),
                        NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha);
                break;
            case 3:
                NanoUiRenderer.drawPillSwitch(rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F,
                        stepGlobalSwitch(1, PureFPSConfig.globalHudStyleEnabled, dt),
                        NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha);
                break;
            case 4:
                NanoUiRenderer.drawPillSwitch(rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F,
                        stepGlobalSwitch(2, PureFPSConfig.globalHudBg, dt),
                        NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha);
                break;
            case 5: {
                float frac = NanoUiRenderer.clamp01(PureFPSConfig.globalHudBgAlpha / 100.0F);
                float sx = rx + 9.0F;
                float sw = rw - 18.0F;
                boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 18.0F, sw + 8.0F, 18.0F);
                NanoUiRenderer.drawSlider(sx, ry + 24.5F, sw, frac,
                        NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeGlobalSliderId == 2);
                break;
            }
            case 6:
                drawGlobalColorRowShapes(0, rx, ry, rw, dmx, dmy, alpha, theme);
                break;
            case 7:
                NanoUiRenderer.drawPillSwitch(rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F,
                        stepGlobalSwitch(3, PureFPSConfig.globalHudBorder, dt),
                        NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha);
                break;
            case 8: {
                float frac = NanoUiRenderer.clamp01((PureFPSConfig.globalHudBorderWidth - 0.5F) / 2.5F);
                float sx = rx + 9.0F;
                float sw = rw - 18.0F;
                boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 18.0F, sw + 8.0F, 18.0F);
                NanoUiRenderer.drawSlider(sx, ry + 24.5F, sw, frac,
                        NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeGlobalSliderId == 3);
                break;
            }
            case 9:
                drawGlobalColorRowShapes(1, rx, ry, rw, dmx, dmy, alpha, theme);
                break;
            case 10: {
                float frac = NanoUiRenderer.clamp01(PureFPSConfig.globalHudRadius / 12.0F);
                float sx = rx + 9.0F;
                float sw = rw - 18.0F;
                boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 18.0F, sw + 8.0F, 18.0F);
                NanoUiRenderer.drawSlider(sx, ry + 24.5F, sw, frac,
                        NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeGlobalSliderId == 4);
                break;
            }
            case 11:
                NanoUiRenderer.drawPillSwitch(rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F,
                        stepGlobalSwitch(4, PureFPSConfig.globalHudShadow, dt),
                        NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha);
                break;
            case 12:
                drawGlobalColorRowShapes(2, rx, ry, rw, dmx, dmy, alpha, theme);
                break;
            case 13:
                drawGlobalColorRowShapes(3, rx, ry, rw, dmx, dmy, alpha, theme);
                break;
            default:
                break;
        }
    }

    private void drawGlobalColorRowShapes(int slot, float rx, float ry, float rw, float dmx, float dmy, float alpha, UiThemePalette theme) {
        boolean followsTheme = getGlobalColorRaw(slot) == 0;
        int resolved = resolveGlobalColorForUi(slot, theme);
        float thX = rx + rw - 78.0F;
        boolean thHov = NanoUiRenderer.inside(dmx, dmy, thX, ry + 5.0F, 46.0F, 19.0F);
        NanoUiRenderer.drawRoundedRect(
                thX, ry + 5.0F, 46.0F, 19.0F, 5.0F,
                NanoUiRenderer.mulAlpha(followsTheme ? theme.accentSoft : (thHov ? theme.cardBgHover : theme.pillBg), alpha),
                NanoUiRenderer.mulAlpha(followsTheme ? theme.cardBorderActive : (thHov ? theme.cardBorderHover : theme.cardBorder), alpha),
                1.0F
        );
        NanoUiRenderer.drawRoundedRect(
                rx + rw - 27.0F, ry + 5.0F, 19.0F, 19.0F, 5.0F,
                NanoUiRenderer.mulAlpha(resolved, alpha),
                NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha),
                1.0F
        );

        if (expandedGlobalColorSlot == slot) {
            Color.RGBtoHSB((resolved >>> 16) & 0xFF, (resolved >>> 8) & 0xFF, resolved & 0xFF, globalHsbScratch);
            int a = (resolved >>> 24) & 0xFF;
            NanoUiRenderer.drawHairlineDivider(rx + 8.0F, ry + 29.5F, rw - 16.0F, false,
                    NanoUiRenderer.mulAlpha(theme.cardBorder, alpha * 0.80F));
            float bx = rx + 24.0F;
            float bw = rw - 34.0F;
            int pureHue = Color.HSBtoRGB(globalHsbScratch[0], 1.0F, 1.0F) | 0xFF000000;
            NanoUiRenderer.drawSlider(bx, ry + 54.0F, bw, globalHsbScratch[0], NanoUiRenderer.mulAlpha(pureHue, alpha), activeGlobalColorChannel == 0);
            NanoUiRenderer.drawSlider(bx, ry + 71.5F, bw, globalHsbScratch[1], NanoUiRenderer.mulAlpha(theme.accent, alpha), activeGlobalColorChannel == 1);
            NanoUiRenderer.drawSlider(bx, ry + 89.0F, bw, globalHsbScratch[2], NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), activeGlobalColorChannel == 2);
            NanoUiRenderer.drawSlider(bx, ry + 106.5F, bw, a / 255.0F, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), activeGlobalColorChannel == 3);
        }
    }

    private void drawGlobalHudRowLabels(
            SmoothFontRenderer smallF, int r, float rx, float ry, float rw, float alpha, boolean en, UiThemePalette theme
    ) {
        int prim = NanoUiRenderer.mulAlpha(theme.textPrimary, alpha);
        int acc = NanoUiRenderer.mulAlpha(theme.accentFg, alpha);
        switch (r) {
            case 0: {
                int pct = Math.round(PureFPSConfig.globalHudScale * 100.0F);
                if (pct != this.cachedGlobalScalePct) {
                    uiFmtSb.setLength(0);
                    uiFmtSb.append(pct).append('%');
                    this.cachedGlobalScaleText = uiFmtSb.toString();
                    this.cachedGlobalScalePct = pct;
                }
                float vw = smallF.getStringWidth(this.cachedGlobalScaleText);
                smallF.drawString(en ? "Global HUD Scale" : "Échelle HUD globale", rx + 9.0F, ry + 6.0F, prim);
                smallF.drawString(this.cachedGlobalScaleText, rx + rw - vw - 9.0F, ry + 6.0F, acc);
                break;
            }
            case 1: {
                float gap = 4.0F;
                float btnW = (rw - gap * 4.0F) / 5.0F;
                for (int i = 0; i < 5; i++) {
                    float bx = rx + i * (btnW + gap);
                    boolean active = i < 4 && Math.abs(PureFPSConfig.globalHudScale - HUD_SCALE_PRESETS[i]) < 0.015F;
                    String lbl = i < 4 ? HUD_SCALE_PRESET_LABELS[i] : "Reset";
                    smallF.drawVerticallyCentered(lbl, bx + btnW * 0.5F, ry + 2.0F, 22.0F, active ? acc : prim, true);
                }
                break;
            }
            case 2:
                smallF.drawVerticallyCentered(en ? "Anti-Overlap" : "Anti-chevauchement", rx + 9.0F, ry, DRAWER_ROW_CARD_H, prim, false);
                break;
            case 3:
                smallF.drawVerticallyCentered(en ? "Global HUD Sync" : "Sync Globale HUD", rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                        PureFPSConfig.globalHudStyleEnabled ? acc : prim, false);
                break;
            case 4:
                smallF.drawVerticallyCentered(en ? "Background" : "Fond", rx + 9.0F, ry, DRAWER_ROW_CARD_H, prim, false);
                break;
            case 5: {
                int pct = PureFPSConfig.globalHudBgAlpha;
                if (pct != this.cachedGlobalAlphaPct) {
                    uiFmtSb.setLength(0);
                    uiFmtSb.append(pct).append('%');
                    this.cachedGlobalAlphaText = uiFmtSb.toString();
                    this.cachedGlobalAlphaPct = pct;
                }
                float vw = smallF.getStringWidth(this.cachedGlobalAlphaText);
                smallF.drawString(en ? "Opacity" : "Opacité", rx + 9.0F, ry + 6.0F, prim);
                smallF.drawString(this.cachedGlobalAlphaText, rx + rw - vw - 9.0F, ry + 6.0F, acc);
                break;
            }
            case 6:
                drawGlobalColorRowLabel(smallF, 0, en ? "Background Color" : "Couleur fond", rx, ry, rw, alpha, en, theme);
                break;
            case 7:
                smallF.drawVerticallyCentered(en ? "Border" : "Contours", rx + 9.0F, ry, DRAWER_ROW_CARD_H, prim, false);
                break;
            case 8: {
                float bw = PureFPSConfig.globalHudBorderWidth;
                if (Float.compare(bw, this.cachedGlobalBorderW) != 0) {
                    uiFmtSb.setLength(0);
                    uiFmtSb.append(bw).append("px");
                    this.cachedGlobalBorderWText = uiFmtSb.toString();
                    this.cachedGlobalBorderW = bw;
                }
                float vw = smallF.getStringWidth(this.cachedGlobalBorderWText);
                smallF.drawString(en ? "Border Width" : "Épaisseur contour", rx + 9.0F, ry + 6.0F, prim);
                smallF.drawString(this.cachedGlobalBorderWText, rx + rw - vw - 9.0F, ry + 6.0F, acc);
                break;
            }
            case 9:
                drawGlobalColorRowLabel(smallF, 1, en ? "Border Color" : "Couleur contours", rx, ry, rw, alpha, en, theme);
                break;
            case 10: {
                float rad = PureFPSConfig.globalHudRadius;
                if (Float.compare(rad, this.cachedGlobalRadius) != 0) {
                    uiFmtSb.setLength(0);
                    uiFmtSb.append(rad).append("px");
                    this.cachedGlobalRadiusText = uiFmtSb.toString();
                    this.cachedGlobalRadius = rad;
                }
                float vw = smallF.getStringWidth(this.cachedGlobalRadiusText);
                smallF.drawString(en ? "Corner Radius" : "Arrondi", rx + 9.0F, ry + 6.0F, prim);
                smallF.drawString(this.cachedGlobalRadiusText, rx + rw - vw - 9.0F, ry + 6.0F, acc);
                break;
            }
            case 11:
                smallF.drawVerticallyCentered(en ? "Text Shadow" : "Ombre texte", rx + 9.0F, ry, DRAWER_ROW_CARD_H, prim, false);
                break;
            case 12:
                drawGlobalColorRowLabel(smallF, 2, en ? "Text Color" : "Couleur texte", rx, ry, rw, alpha, en, theme);
                break;
            case 13:
                drawGlobalColorRowLabel(smallF, 3, en ? "Accent Color" : "Couleur accent", rx, ry, rw, alpha, en, theme);
                break;
            default:
                break;
        }
    }

    private void drawGlobalColorRowLabel(
            SmoothFontRenderer smallF, int slot, String label, float rx, float ry, float rw, float alpha, boolean en, UiThemePalette theme
    ) {
        boolean followsTheme = getGlobalColorRaw(slot) == 0;
        smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(label, rw - 92.0F), rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
        smallF.drawVerticallyCentered(en ? "Theme" : "Thème", rx + rw - 55.0F, ry + 5.0F, 19.0F,
                NanoUiRenderer.mulAlpha(followsTheme ? theme.accentFg : theme.textMuted, alpha), true);

        if (expandedGlobalColorSlot == slot) {
            int resolved = resolveGlobalColorForUi(slot, theme);
            String hexTxt = formatHexWithAlpha(resolved);
            smallF.drawVerticallyCentered(hexTxt, rx + 9.0F, ry + 31.5F, 16.0F,
                    NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), false);
            String modeTxt = followsTheme ? (en ? "Auto" : "Thème") : (en ? "Custom" : "Perso");
            float mw = smallF.getStringWidth(modeTxt);
            smallF.drawVerticallyCentered(modeTxt, rx + rw - mw - 9.0F, ry + 31.5F, 16.0F,
                    NanoUiRenderer.mulAlpha(followsTheme ? theme.accentFg : theme.textMuted, alpha), false);
            drawHsbaChannelLabels(smallF, rx, ry, alpha, theme);
        }
    }

    private static void drawHsbaChannelLabels(SmoothFontRenderer smallF, float rx, float ry, float alpha, UiThemePalette theme) {
        int lblCol = NanoUiRenderer.mulAlpha(theme.textMuted, alpha);
        smallF.drawVerticallyCentered(COLOR_CHANNEL_LABELS[0], rx + 9.0F, ry + 48.5F, 16.0F, lblCol, false);
        smallF.drawVerticallyCentered(COLOR_CHANNEL_LABELS[1], rx + 9.0F, ry + 66.0F, 16.0F, lblCol, false);
        smallF.drawVerticallyCentered(COLOR_CHANNEL_LABELS[2], rx + 9.0F, ry + 83.5F, 16.0F, lblCol, false);
        smallF.drawVerticallyCentered(COLOR_CHANNEL_LABELS[3], rx + 9.0F, ry + 101.0F, 16.0F, lblCol, false);
    }

    private boolean tryStartScrollbarDrag(
            int sbId, float trackX, float trackY, float trackH,
            float scroll, float maxScroll, float visibleH,
            float dmx, float dmy
    ) {
        if (maxScroll <= 0.5F || !NanoUiRenderer.inside(dmx, dmy, trackX - 5.0F, trackY, 13.0F, trackH)) {
            return false;
        }
        float totalH = visibleH + maxScroll;
        float ratio = NanoUiRenderer.clamp(visibleH / Math.max(1.0F, totalH), 0.10F, 1.0F);
        float thumbH = NanoUiRenderer.clamp(trackH * ratio, Math.min(trackH, 20.0F), trackH);
        float frac = NanoUiRenderer.clamp01(scroll / maxScroll);
        float thumbY = trackY + (trackH - thumbH) * frac;

        this.activeScrollbarId = sbId;
        this.activeScrollbarTrackY = trackY;
        this.activeScrollbarTrackH = trackH;
        this.activeScrollbarThumbH = thumbH;
        if (dmy >= thumbY && dmy <= thumbY + thumbH) {
            this.activeScrollbarGrabOffY = dmy - thumbY;
        } else {
            this.activeScrollbarGrabOffY = thumbH * 0.5F;
            updateActiveScrollbarDrag(dmy);
        }
        return true;
    }

    private void handleGlobalHudDrawerClick(float dw, float dh, float dmx, float dmy, int btn, UiThemePalette theme) {
        float ix = getGlobalDrawerX(dw);
        float iy = getGlobalDrawerY();
        float iw = getGlobalDrawerW();
        float ih = getGlobalDrawerH(dh);

        float clsX = ix + iw - DRAWER_PAD_X - 20.0F;
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, clsX - 1.0F, iy + 6.0F, 22.0F, 22.0F)) {
            setGlobalHudPanelOpen(false);
            MashAudioEngine.playClick();
            return;
        }

        float rx = ix + DRAWER_PAD_X;
        float rw = iw - DRAWER_PAD_X - 12.0F;
        float footW = iw - DRAWER_PAD_X * 2.0F;
        float btnY = iy + ih - DRAWER_FOOT_BTN_Y_OFF;
        float gap = 6.0F;
        float applyW = (footW - gap) * 0.62F;
        float resetX = rx + applyW + gap;
        float resetW = footW - applyW - gap;
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, rx, btnY, applyW, DRAWER_FOOT_BTN_H)) {
            MashModules.applyGlobalHudStyleToAll();
            MashAudioEngine.playToggle(true);
            return;
        }
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, resetX, btnY, resetW, DRAWER_FOOT_BTN_H)) {
            MashModules.resetGlobalHudScale();
            MashModules.resetGlobalHudStyle();
            this.expandedGlobalColorSlot = -1;
            MashAudioEngine.playClick();
            return;
        }

        float headerH = DRAWER_GLOBAL_HEADER_H;
        float listY = iy + headerH;
        float listH = Math.max(60.0F, ih - headerH - DRAWER_FOOT_H);
        if (!NanoUiRenderer.inside(dmx, dmy, ix, listY, iw, listH)) {
            return;
        }
        if (btn == 0 && tryStartScrollbarDrag(2, ix + iw - 6.5F, listY + 4.0F, listH - 8.0F,
                globalHudScroll, globalHudMaxScroll, listH, dmx, dmy)) {
            MashAudioEngine.playClick();
            return;
        }

        float curY = listY + 4.0F - globalHudScroll;
        for (int r = 0; r < 14; r++) {
            curY += getGlobalHudSectionHeaderHeight(r);
            float rowH = getGlobalHudRowHeight(r);
            if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, rowH - DRAWER_ROW_GAP)) {
                if (btn != 0) {
                    return;
                }
                switch (r) {
                    case 0:
                        activeGlobalSliderId = 1;
                        activeGlobalSliderX = rx + 9.0F;
                        activeGlobalSliderW = rw - 18.0F;
                        applyGlobalSliderFraction(1, (dmx - activeGlobalSliderX) / Math.max(1.0F, activeGlobalSliderW));
                        MashAudioEngine.playClick();
                        return;
                    case 1: {
                        float pGap = 4.0F;
                        float pW = (rw - pGap * 4.0F) / 5.0F;
                        for (int i = 0; i < 5; i++) {
                            float bx = rx + i * (pW + pGap);
                            if (NanoUiRenderer.inside(dmx, dmy, bx, curY + 2.0F, pW, 22.0F)) {
                                if (i < 4) {
                                    PureFPSConfig.setGlobalHudScale(HUD_SCALE_PRESETS[i]);
                                    MashModules.saveConfigAndModulesNow();
                                } else {
                                    MashModules.resetGlobalHudScale();
                                }
                                MashAudioEngine.playClick();
                                return;
                            }
                        }
                        return;
                    }
                    case 2:
                        PureFPSConfig.hudAntiOverlap = !PureFPSConfig.hudAntiOverlap;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        MashAudioEngine.playToggle(PureFPSConfig.hudAntiOverlap);
                        return;
                    case 3:
                        PureFPSConfig.globalHudStyleEnabled = !PureFPSConfig.globalHudStyleEnabled;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        MashAudioEngine.playToggle(PureFPSConfig.globalHudStyleEnabled);
                        return;
                    case 4:
                        PureFPSConfig.globalHudBg = !PureFPSConfig.globalHudBg;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        MashAudioEngine.playToggle(PureFPSConfig.globalHudBg);
                        return;
                    case 5:
                        activeGlobalSliderId = 2;
                        activeGlobalSliderX = rx + 9.0F;
                        activeGlobalSliderW = rw - 18.0F;
                        applyGlobalSliderFraction(2, (dmx - activeGlobalSliderX) / Math.max(1.0F, activeGlobalSliderW));
                        MashAudioEngine.playClick();
                        return;
                    case 6:
                        handleGlobalColorClick(0, rx, curY, rw, dmx, dmy, theme);
                        return;
                    case 7:
                        PureFPSConfig.globalHudBorder = !PureFPSConfig.globalHudBorder;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        MashAudioEngine.playToggle(PureFPSConfig.globalHudBorder);
                        return;
                    case 8:
                        activeGlobalSliderId = 3;
                        activeGlobalSliderX = rx + 9.0F;
                        activeGlobalSliderW = rw - 18.0F;
                        applyGlobalSliderFraction(3, (dmx - activeGlobalSliderX) / Math.max(1.0F, activeGlobalSliderW));
                        MashAudioEngine.playClick();
                        return;
                    case 9:
                        handleGlobalColorClick(1, rx, curY, rw, dmx, dmy, theme);
                        return;
                    case 10:
                        activeGlobalSliderId = 4;
                        activeGlobalSliderX = rx + 9.0F;
                        activeGlobalSliderW = rw - 18.0F;
                        applyGlobalSliderFraction(4, (dmx - activeGlobalSliderX) / Math.max(1.0F, activeGlobalSliderW));
                        MashAudioEngine.playClick();
                        return;
                    case 11:
                        PureFPSConfig.globalHudShadow = !PureFPSConfig.globalHudShadow;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        MashAudioEngine.playToggle(PureFPSConfig.globalHudShadow);
                        return;
                    case 12:
                        handleGlobalColorClick(2, rx, curY, rw, dmx, dmy, theme);
                        return;
                    case 13:
                        handleGlobalColorClick(3, rx, curY, rw, dmx, dmy, theme);
                        return;
                    default:
                        return;
                }
            }
            curY += rowH;
        }
    }

    private void handleGlobalColorClick(int slot, float rx, float curY, float rw, float dmx, float dmy, UiThemePalette theme) {
        if (NanoUiRenderer.inside(dmx, dmy, rx + rw - 80.0F, curY + 3.5F, 50.0F, 22.0F)) {
            setGlobalColorRaw(slot, 0);
            MashModules.saveConfigAndModulesNow();
            MashAudioEngine.playToggle(true);
            return;
        }
        if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, DRAWER_ROW_CARD_H)) {
            expandedGlobalColorSlot = (expandedGlobalColorSlot == slot) ? -1 : slot;
            activeGlobalColorChannel = -1;
            MashAudioEngine.playClick();
            return;
        }
        if (expandedGlobalColorSlot == slot) {
            activeGlobalColorBarX = rx + 24.0F;
            activeGlobalColorBarW = rw - 34.0F;
            int ch = hitTestColorSliderChannel(curY, dmy);
            if (ch >= 0) {
                activeGlobalColorChannel = ch;
                applyGlobalColorSliderFraction(slot, ch,
                        NanoUiRenderer.clamp01((dmx - activeGlobalColorBarX) / Math.max(1.0F, activeGlobalColorBarW)), theme);
                MashAudioEngine.playClick();
            }
        }
    }

    private static int hitTestColorSliderChannel(float rowY, float dmy) {
        if (dmy >= rowY + 48.0F && dmy < rowY + 65.25F) {
            return 0;
        }
        if (dmy >= rowY + 65.25F && dmy < rowY + 82.75F) {
            return 1;
        }
        if (dmy >= rowY + 82.75F && dmy < rowY + 100.25F) {
            return 2;
        }
        if (dmy >= rowY + 100.25F && dmy <= rowY + (COLOR_ROW_EXPANDED_H - DRAWER_ROW_GAP)) {
            return 3;
        }
        return -1;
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
            return DRAWER_SLIDER_ROW_H;
        }
        if (s instanceof MashSetting.ColorSetting) {
            return (expandedColorSetting == s) ? COLOR_ROW_EXPANDED_H : COLOR_ROW_COLLAPSED_H;
        }
        return DRAWER_ROW_H;
    }

    private void drawSettingShapes(
            int settingIdx,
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
            float anim = stepInspectorSettingSwitch(settingIdx, bs.get(), dt);
            NanoUiRenderer.drawPillSwitch(
                    rx + rw - 36.0F, ry + 7.5F, 28.0F, 14.0F, anim,
                    NanoUiRenderer.inside(dmx, dmy, rx, ry, rw, DRAWER_ROW_CARD_H), theme, alpha
            );
        } else if (s instanceof MashSetting.NumberSetting) {
            MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
            float sx = rx + 9.0F;
            float sw = rw - 18.0F;
            boolean hov = NanoUiRenderer.inside(dmx, dmy, sx - 4.0F, ry + 18.0F, sw + 8.0F, 18.0F);
            NanoUiRenderer.drawSlider(sx, ry + 24.5F, sw, ns.getFraction(),
                    NanoUiRenderer.mulAlpha(theme.accent, alpha), hov || activeDraggingSlider == ns);
        } else if (s instanceof MashSetting.ModeSetting) {
            float pillW = Math.min(104.0F, rw * 0.45F);
            float pillX = rx + rw - pillW - 7.0F;
            boolean hov = NanoUiRenderer.inside(dmx, dmy, pillX, ry + 5.0F, pillW, 19.0F);
            NanoUiRenderer.drawRoundedRect(
                    pillX, ry + 5.0F, pillW, 19.0F, 5.0F,
                    NanoUiRenderer.mulAlpha(hov ? theme.cardBgHover : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(hov ? theme.cardBorderHover : theme.cardBorder, alpha),
                    1.0F
            );
        } else if (s instanceof MashSetting.KeybindSetting) {
            MashSetting.KeybindSetting ks = (MashSetting.KeybindSetting) s;
            boolean listening = listeningKeybind == ks;
            float pillW = 78.0F;
            float pillX = rx + rw - pillW - 7.0F;
            NanoUiRenderer.drawRoundedRect(
                    pillX, ry + 5.0F, pillW, 19.0F, 5.0F,
                    NanoUiRenderer.mulAlpha(listening ? theme.accentSoft : theme.pillBg, alpha),
                    NanoUiRenderer.mulAlpha(listening ? theme.accent : theme.cardBorder, alpha),
                    1.0F
            );
            if (listening) {
                NanoUiRenderer.drawFocusRing(pillX, ry + 5.0F, pillW, 19.0F, 5.0F, theme, alpha * 0.85F);
            }
        } else if (s instanceof MashSetting.ColorSetting) {
            MashSetting.ColorSetting cs = (MashSetting.ColorSetting) s;
            int resolvedRaw = resolveInspectorColorForUi(cs, theme);
            int resolved = NanoUiRenderer.mulAlpha(resolvedRaw, alpha);
            float chX = rx + rw - 78.0F;
            boolean chHov = NanoUiRenderer.inside(dmx, dmy, chX, ry + 5.0F, 46.0F, 19.0F);
            NanoUiRenderer.drawRoundedRect(
                    chX, ry + 5.0F, 46.0F, 19.0F, 5.0F,
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.accentSoft : (chHov ? theme.cardBgHover : theme.pillBg), alpha),
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.cardBorderActive : (chHov ? theme.cardBorderHover : theme.cardBorder), alpha),
                    1.0F
            );
            NanoUiRenderer.drawRoundedRect(
                    rx + rw - 27.0F, ry + 5.0F, 19.0F, 19.0F, 5.0F,
                    resolved, NanoUiRenderer.mulAlpha(theme.cardBorderHover, alpha), 1.0F
            );

            if (expandedColorSetting == cs) {
                NanoUiRenderer.drawHairlineDivider(rx + 8.0F, ry + 29.5F, rw - 16.0F, false,
                        NanoUiRenderer.mulAlpha(theme.cardBorder, alpha * 0.80F));
                // Pastille rapide « Thème » (valeur 0 / défaut lié au thème)
                boolean followsTheme = isColorSettingFollowingTheme(cs, theme);
                float thPillW = 46.0F;
                float thPillX = rx + rw - thPillW - 8.0F;
                boolean thHov = NanoUiRenderer.inside(dmx, dmy, thPillX, ry + 32.0F, thPillW, 15.0F);
                NanoUiRenderer.drawRoundedRect(
                        thPillX, ry + 32.0F, thPillW, 15.0F, 4.5F,
                        NanoUiRenderer.mulAlpha(followsTheme ? theme.accentSoft : (thHov ? theme.cardBgHover : theme.pillBg), alpha),
                        NanoUiRenderer.mulAlpha(followsTheme ? theme.cardBorderActive : (thHov ? theme.cardBorderHover : theme.cardBorder), alpha),
                        1.0F
                );

                float bx = rx + 24.0F;
                float bw = rw - 34.0F;
                float sHue;
                float sSat;
                float sBri;
                float sAlpha;
                if (isHudThemeColorSetting(cs) && cs.isDefault()) {
                    Color.RGBtoHSB((resolvedRaw >>> 16) & 0xFF, (resolvedRaw >>> 8) & 0xFF, resolvedRaw & 0xFF, globalHsbScratch);
                    sHue = globalHsbScratch[0];
                    sSat = globalHsbScratch[1];
                    sBri = globalHsbScratch[2];
                    sAlpha = ((resolvedRaw >>> 24) & 0xFF) / 255.0F;
                } else {
                    sHue = cs.getHue();
                    sSat = cs.getSaturation();
                    sBri = cs.getBrightness();
                    sAlpha = cs.getAlpha() / 255.0F;
                }
                int pureHue = Color.HSBtoRGB(sHue, 1.0F, 1.0F) | 0xFF000000;
                NanoUiRenderer.drawSlider(bx, ry + 54.0F, bw, sHue, NanoUiRenderer.mulAlpha(pureHue, alpha), activeColorDragChannel == 0);
                NanoUiRenderer.drawSlider(bx, ry + 71.5F, bw, sSat, NanoUiRenderer.mulAlpha(theme.accent, alpha), activeColorDragChannel == 1);
                NanoUiRenderer.drawSlider(bx, ry + 89.0F, bw, sBri, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), activeColorDragChannel == 2);
                NanoUiRenderer.drawSlider(bx, ry + 106.5F, bw, sAlpha, NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), activeColorDragChannel == 3);
            }
        }
    }

    private static int resolveInspectorColorForUi(MashSetting.ColorSetting cs, UiThemePalette theme) {
        if (cs == null) {
            return theme.accent;
        }
        if (isHudThemeColorSetting(cs) && cs.isDefault()) {
            return "hud_text_col".equals(cs.getId()) ? theme.hudText : theme.accent;
        }
        return cs.resolveArgb(System.currentTimeMillis(), 0);
    }

    private static boolean isColorSettingFollowingTheme(MashSetting.ColorSetting cs, UiThemePalette theme) {
        if (cs == null || cs.isChroma()) {
            return false;
        }
        if (isHudThemeColorSetting(cs)) {
            return cs.isDefault() || cs.getRawArgb() == 0;
        }
        return cs.getRawArgb() == theme.accent || cs.getRawArgb() == 0;
    }

    private void drawSettingLabels(
            SmoothFontRenderer smallF,
            MashSetting s,
            float rx,
            float ry,
            float rw,
            float alpha,
            boolean en,
            UiThemePalette theme
    ) {
        if (s instanceof MashSetting.BooleanSetting) {
            smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(s.getName(), rw - 50.0F), rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
        } else if (s instanceof MashSetting.NumberSetting) {
            MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
            String val = ns.formatValue();
            float vw = smallF.getStringWidth(val);
            smallF.drawString(smallF.trimToWidthEllipsis(s.getName(), rw - vw - 22.0F), rx + 9.0F, ry + 6.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha));
            smallF.drawString(val, rx + rw - vw - 9.0F, ry + 6.0F,
                    NanoUiRenderer.mulAlpha(theme.accentFg, alpha));
        } else if (s instanceof MashSetting.ModeSetting) {
            MashSetting.ModeSetting ms = (MashSetting.ModeSetting) s;
            float pillW = Math.min(104.0F, rw * 0.45F);
            float pillX = rx + rw - pillW - 7.0F;
            smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(s.getName(), rw - pillW - 18.0F), rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
            smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(ms.getMode(), pillW - 10.0F), pillX + pillW * 0.5F, ry + 5.0F, 19.0F,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), true);
        } else if (s instanceof MashSetting.KeybindSetting) {
            MashSetting.KeybindSetting ks = (MashSetting.KeybindSetting) s;
            boolean listening = listeningKeybind == ks;
            float pillW = 78.0F;
            float pillX = rx + rw - pillW - 7.0F;
            smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(s.getName(), rw - pillW - 18.0F), rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
            String txt = listening ? (en ? "Press key..." : "Touche...") : ks.getDisplayString();
            smallF.drawVerticallyCentered(txt, pillX + pillW * 0.5F, ry + 5.0F, 19.0F,
                    NanoUiRenderer.mulAlpha(listening ? theme.accentFg : theme.textPrimary, alpha), true);
        } else if (s instanceof MashSetting.ColorSetting) {
            MashSetting.ColorSetting cs = (MashSetting.ColorSetting) s;
            smallF.drawVerticallyCentered(smallF.trimToWidthEllipsis(s.getName(), rw - 92.0F), rx + 9.0F, ry, DRAWER_ROW_CARD_H,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
            smallF.drawVerticallyCentered("Chroma", rx + rw - 55.0F, ry + 5.0F, 19.0F,
                    NanoUiRenderer.mulAlpha(cs.isChroma() ? theme.accentFg : theme.textMuted, alpha), true);

            if (expandedColorSetting == cs) {
                int resolvedRaw = resolveInspectorColorForUi(cs, theme);
                String hexTxt = formatHexWithAlpha(resolvedRaw);
                smallF.drawVerticallyCentered(hexTxt, rx + 9.0F, ry + 31.5F, 16.0F,
                        NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), false);
                boolean followsTheme = isColorSettingFollowingTheme(cs, theme);
                float thPillW = 46.0F;
                float thPillX = rx + rw - thPillW - 8.0F;
                smallF.drawVerticallyCentered(en ? "Theme" : "Thème", thPillX + thPillW * 0.5F, ry + 32.0F, 15.0F,
                        NanoUiRenderer.mulAlpha(followsTheme ? theme.accentFg : theme.textMuted, alpha), true);
                drawHsbaChannelLabels(smallF, rx, ry, alpha, theme);
            }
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

        long nowMs = System.currentTimeMillis();
        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float dmx = NanoUiRenderer.desktopEventMouseX(this.mc);
        float dmy = NanoUiRenderer.desktopEventMouseY(this.mc);
        computeDesktopLayout(dw, dh);
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();

        if (hudCanvasMode) {
            computeHudDockLayout(dw, smallF, boldSmallF, nowMs);
            float btnY = this.dockY + HUD_DOCK_BTN_Y_OFF;
            float btnH = HUD_DOCK_BTN_H;
            boolean clickedResetLayout = mouseButton == 0
                    && NanoUiRenderer.inside(dmx, dmy, this.dockResetX, btnY, this.dockResetW, btnH);
            if (!clickedResetLayout) {
                this.resetLayoutConfirmUntilMs = 0L;
            }

            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.dockDoneX, btnY, this.dockDoneW, btnH)) {
                exitHudCanvasMode();
                MashAudioEngine.playClick();
                return;
            }
            for (int i = 0; i < 5; i++) {
                if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.dockPresetX[i], btnY + 1.0F, this.dockPresetW[i], btnH - 2.0F)) {
                    if (i < 4) {
                        PureFPSConfig.setGlobalHudScale(HUD_SCALE_PRESETS[i]);
                        MashModules.saveConfigAndModulesNow();
                    } else {
                        MashModules.resetGlobalHudScale();
                    }
                    MashAudioEngine.playClick();
                    return;
                }
            }
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.dockOverlapX, btnY, this.dockOverlapW, btnH)) {
                PureFPSConfig.hudAntiOverlap = !PureFPSConfig.hudAntiOverlap;
                HudCache.markDirty();
                PureFPSConfig.markDirty();
                MashModules.saveConfigAndModulesNow();
                MashAudioEngine.playToggle(PureFPSConfig.hudAntiOverlap);
                return;
            }
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.dockSnapX, btnY, this.dockSnapW, btnH)) {
                this.magneticSnapEnabled = !this.magneticSnapEnabled;
                MashAudioEngine.playToggle(this.magneticSnapEnabled);
                return;
            }
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.dockStyleX, btnY, this.dockStyleW, btnH)) {
                setGlobalHudPanelOpen(!this.globalHudPanelOpen);
                MashAudioEngine.playClick();
                return;
            }
            if (clickedResetLayout) {
                if (isResetLayoutArmed(nowMs)) {
                    List<MashModule> hudMods = MashModules.getHudModules();
                    for (int i = 0; i < hudMods.size(); i++) {
                        hudMods.get(i).resetHudToDefault();
                    }
                    PureFPSConfig.setGlobalHudScale(1.0F);
                    HudCache.markDirty();
                    PureFPSConfig.markDirty();
                    MashModules.markDirty();
                    MashModules.saveConfigAndModulesNow();
                    this.resetLayoutConfirmUntilMs = 0L;
                    MashAudioEngine.playToggle(false);
                } else {
                    this.resetLayoutConfirmUntilMs = nowMs + CONFIRM_TIMEOUT_MS;
                    MashAudioEngine.playClick();
                }
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, this.dockX, this.dockY, this.dockW, HUD_BAR_H)) {
                return;
            }
            if (this.globalHudPanelOpen && isInsideGlobalDrawer(dw, dh, dmx, dmy)) {
                handleGlobalHudDrawerClick(dw, dh, dmx, dmy, mouseButton, theme);
                return;
            }
            if (handleHudCanvasClick(mouseX, mouseY, mouseButton)) {
                return;
            }
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }

        boolean tabPeek = Keyboard.isKeyDown(Keyboard.KEY_TAB);
        computeTopBarLayout(smallF, boldSmallF, theme);
        computeFooterLayout(smallF, nowMs);

        // Désarme la confirmation Disable all si clic ailleurs
        float footY = this.panelY + this.panelH - FOOTER_H;
        float footBtnY = footY + FOOT_BTN_Y_OFF;
        float footBtnH = FOOT_BTN_H;
        boolean clickedDisableAll = !tabPeek && !this.themePopoverOpen && mouseButton == 0
                && NanoUiRenderer.inside(dmx, dmy, this.ftDisableX, footBtnY, this.ftDisableW, footBtnH);
        if (!clickedDisableAll) {
            this.disableConfirmUntilMs = 0L;
        }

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
                            applyThemeSelection(all[i]);
                            return;
                        }
                    }
                }
                return;
            }
            this.themePopoverOpen = false;
            this.themePopoverFocusIdx = -1;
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
        float ctrlY = py + TOP_CTRL_Y_OFF;
        float ctrlH = TOP_CTRL_H;

        // Bouton fermer ×
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tbCloseX, ctrlY, TOP_CLOSE_W, ctrlH)) {
            closeMenu();
            return;
        }

        // Bouton sélecteur de thème (clic gauche : ouvre popover ; clic droit : cycle rapide)
        if (NanoUiRenderer.inside(dmx, dmy, this.tbThemeX, ctrlY, this.tbThemeW, ctrlH)) {
            this.searchFocused = false;
            if (mouseButton == 1) {
                UiThemePalette.nextTheme();
                HudCache.markDirty();
                MashModules.saveConfigAndModulesNow();
                MashAudioEngine.playToggle(true);
            } else if (mouseButton == 0) {
                this.themePopoverOpen = !this.themePopoverOpen;
                this.themePopoverFocusIdx = this.themePopoverOpen ? indexOfTheme(theme) : -1;
                MashAudioEngine.playClick();
            }
            return;
        }

        // Bouton HUD Style (ouvre/ferme le tiroir Global HUD Scale + Style)
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tbHudStyleX, ctrlY, this.tbHudStyleW, ctrlH)) {
            setGlobalHudPanelOpen(!this.globalHudPanelOpen);
            MashAudioEngine.playClick();
            return;
        }

        // Bouton Edit HUD
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.tbEditHudX, ctrlY, this.tbEditHudW, ctrlH)) {
            this.hudCanvasMode = true;
            this.searchFocused = false;
            this.themePopoverOpen = false;
            this.resetLayoutConfirmUntilMs = 0L;
            openInspector(null);
            MashAudioEngine.playClick();
            return;
        }

        // Champ de recherche (et bouton effacer ×)
        if (!this.searchQuery.isEmpty() && mouseButton == 0
                && NanoUiRenderer.inside(dmx, dmy, this.tbSearchX + this.tbSearchW - 20.0F, ctrlY + 2.0F, 18.0F, 18.0F)) {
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

        // Ligne 2 : Piste segmentée des 8 onglets (All / Active / HUD / PvP / Visual / Hypixel / World / Perf)
        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.subTrackX, this.subTrackY, this.subTrackW, this.subTrackH)) {
            float segPad = 2.0F;
            float segW = (this.subTrackW - segPad * 2.0F) / (float) NAV_TABS.length;
            int idx = NanoUiRenderer.clamp((int) Math.floor((dmx - (this.subTrackX + segPad)) / Math.max(1.0F, segW)), 0, NAV_TABS.length - 1);
            this.currentTab = NAV_TABS[idx];
            rebuildFilteredList();
            MashAudioEngine.playClick();
            return;
        }

        // Pied de page : profils rapides, tier matériel, Disable all (2 étapes), langue
        for (int i = 0; i < 3; i++) {
            if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.ftProfileX[i], footBtnY, this.ftProfileW[i], footBtnH)) {
                PureFPSConfig.applyProfile(FOOTER_PROFILES[i], true);
                PureFPSConfig.markDirty();
                MashModules.syncFromPureConfig();
                MashModules.markDirty();
                MashModules.saveConfigAndModulesNow();
                if (this.currentTab == NavTab.ACTIVE) {
                    rebuildFilteredList();
                }
                MashAudioEngine.playClick();
                return;
            }
        }

        if ((mouseButton == 0 || mouseButton == 1)
                && NanoUiRenderer.inside(dmx, dmy, this.ftTierX, footBtnY, this.ftTierW, footBtnH)) {
            String cur = PureFPSConfig.normalizeAdaptivePerformanceTier(PureFPSConfig.adaptivePerformanceTier);
            int idx = 0;
            for (int i = 0; i < TIER_MODES.length; i++) {
                if (TIER_MODES[i].equals(cur)) {
                    idx = i;
                    break;
                }
            }
            int nextIdx = (mouseButton == 1)
                    ? (idx + TIER_MODES.length - 1) % TIER_MODES.length
                    : (idx + 1) % TIER_MODES.length;
            PureFPSConfig.setAdaptivePerformanceTier(TIER_MODES[nextIdx]);
            HudCache.markDirty();
            MashModules.saveConfigAndModulesNow();
            MashAudioEngine.playClick();
            return;
        }

        if (clickedDisableAll) {
            if (MashModules.getActiveCount() == 0) {
                this.disableConfirmUntilMs = 0L;
                return;
            }
            if (isDisableArmed(nowMs)) {
                List<MashModule> allMods = MashModules.getAll();
                for (int i = 0; i < allMods.size(); i++) {
                    MashModule m = allMods.get(i);
                    if (m.isEnabled()) {
                        m.setEnabled(false);
                    }
                }
                this.selectedHud = null;
                this.disableConfirmUntilMs = 0L;
                PureFPSConfig.markDirty();
                MashModules.markDirty();
                MashModules.saveConfigAndModulesNow();
                if (this.currentTab == NavTab.ACTIVE) {
                    rebuildFilteredList();
                }
                MashAudioEngine.playToggle(false);
            } else {
                this.disableConfirmUntilMs = nowMs + CONFIRM_TIMEOUT_MS;
                MashAudioEngine.playClick();
            }
            return;
        }

        if (mouseButton == 0 && NanoUiRenderer.inside(dmx, dmy, this.ftLangX, footBtnY, this.ftLangW, footBtnH)) {
            PureFPSConfig.language = PureFPSConfig.isEnglish() ? "fr" : "en";
            MashModules.syncRuntimeFlags();
            HudCache.markDirty();
            PureFPSConfig.markDirty();
            MashModules.saveConfigAndModulesNow();
            MashAudioEngine.playToggle(PureFPSConfig.isEnglish());
            return;
        }

        // Tiroir droit (HUD Global ou Inspecteur)
        if (this.globalHudPanelOpen && isInsideInspector(dmx, dmy)) {
            handleGlobalHudDrawerClick(dw, dh, dmx, dmy, mouseButton, theme);
            return;
        }
        if (this.inspectedModule != null && isInsideInspector(dmx, dmy)) {
            handleInspectorClick(dmx, dmy, mouseButton, prevListening, theme);
            return;
        }

        // Grille des cartes modules + scrollbar de grille (MÊME géométrie et getGridColumns() que le rendu)
        float gx = getGridX();
        float gy = getGridY();
        float gw = getGridW();
        float gh = getGridH();
        if (mouseButton == 0 && tryStartScrollbarDrag(0, gx + gw + 4.0F, gy + 2.0F, gh - 4.0F,
                gridScroll, gridMaxScroll, gh, dmx, dmy)) {
            MashAudioEngine.playClick();
            return;
        }

        if (NanoUiRenderer.inside(dmx, dmy, gx, gy, gw, gh)) {
            if (this.emptyCtaVisible && mouseButton == 0
                    && NanoUiRenderer.inside(dmx, dmy, this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH)) {
                if (!this.searchQuery.isEmpty()) {
                    clearSearchQuery(false);
                } else {
                    this.currentTab = NavTab.ALL;
                    rebuildFilteredList();
                }
                MashAudioEngine.playClick();
                return;
            }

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
                    float gearX = cx + cardW - CARD_GEAR_X_OFF;
                    float gearY = cy + CARD_H - CARD_GEAR_Y_OFF;
                    boolean gearClick = mouseButton == 0
                            && NanoUiRenderer.inside(dmx, dmy, gearX - 2.0F, gearY - 2.0F, CARD_GEAR_SIZE + 4.0F, CARD_GEAR_SIZE + 4.0F);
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

    private void applyThemeSelection(UiThemePalette chosen) {
        if (chosen == null) {
            return;
        }
        PureFPSConfig.uiTheme = chosen.id;
        HudCache.markDirty();
        PureFPSConfig.markDirty();
        MashModules.saveConfigAndModulesNow();
        this.themePopoverOpen = false;
        this.themePopoverFocusIdx = -1;
        MashAudioEngine.playToggle(true);
    }

    private static int indexOfTheme(UiThemePalette theme) {
        UiThemePalette[] all = UiThemePalette.ALL;
        for (int i = 0; i < all.length; i++) {
            if (all[i] == theme) {
                return i;
            }
        }
        return 0;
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
                float rx = hitHud.getRenderedHudX(this.width);
                float ry = hitHud.getRenderedHudY(this.height);
                float hx = rx + hitHud.getScaledHudW() + 1.5F;
                float hy = ry + hitHud.getScaledHudH() + 1.5F;
                if (Math.abs(mouseX - hx) <= 7.0F && Math.abs(mouseY - hy) <= 7.0F) {
                    resizingHud = true;
                    resizeStartMouseX = mouseX;
                    resizeStartMouseY = mouseY;
                    resizeStartBaseW = Math.max(24.0F, hitHud.getBaseHudW());
                    resizeStartBaseH = Math.max(14.0F, hitHud.getBaseHudH());
                    resizeStartScale = hitHud.getScale();
                } else {
                    draggingHud = true;
                    dragOffsetX = mouseX - rx;
                    dragOffsetY = mouseY - ry;
                    dragOriginX = rx;
                    dragOriginY = ry;
                }
                MashAudioEngine.playClick();
                return true;
            }
        } else if (mouseButton == 0) {
            selectedHud = null;
        }
        return false;
    }

    private void handleInspectorClick(float dmx, float dmy, int btn, MashSetting.KeybindSetting prevListening, UiThemePalette theme) {
        MashModule mod = inspectedModule;
        if (mod == null) {
            return;
        }
        float ix = getInspectorX();
        float iy = getInspectorY();
        float iw = INSPECTOR_W - 4.0F;
        float ih = getInspectorH();
        float rx = ix + DRAWER_PAD_X;
        float rw = iw - DRAWER_PAD_X - 12.0F;
        float fullW = iw - DRAWER_PAD_X * 2.0F;

        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, ix + iw - 66.0F, iy + 8.0F, 32.0F, 18.0F)) {
            mod.toggle();
            MashAudioEngine.playToggle(mod.isEnabled());
            return;
        }
        float clsX = ix + iw - DRAWER_PAD_X - 20.0F;
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, clsX - 1.0F, iy + 6.0F, 22.0F, 22.0F)) {
            openInspector(null);
            MashAudioEngine.playClick();
            return;
        }
        // Badge cliquable « Hérité du global / Global Sync » -> ouvre directement Global HUD Style
        if (btn == 0 && mod.isHudWidget() && mod != MashModules.MOD_CROSSHAIR
                && NanoUiRenderer.inside(dmx, dmy, rx, iy + 58.0F, fullW, 20.0F)) {
            setGlobalHudPanelOpen(true);
            MashAudioEngine.playClick();
            return;
        }
        float resetY = iy + ih - DRAWER_FOOT_BTN_Y_OFF;
        if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, rx, resetY, fullW, DRAWER_FOOT_BTN_H)) {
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

        float headerBlockH = getInspectorHeaderHeight(mod);
        float listY = iy + headerBlockH;
        float listH = Math.max(48.0F, ih - headerBlockH - DRAWER_FOOT_H);
        if (!NanoUiRenderer.inside(dmx, dmy, ix, listY, iw, listH)) {
            return;
        }
        if (btn == 0 && tryStartScrollbarDrag(1, ix + iw - 6.5F, listY + 4.0F, listH - 8.0F,
                inspectorScroll, inspectorMaxScroll, listH, dmx, dmy)) {
            MashAudioEngine.playClick();
            return;
        }

        List<MashSetting> settings = mod.getSettings();
        float curY = listY + 4.0F - inspectorScroll;

        for (int i = 0; i < settings.size(); i++) {
            MashSetting s = settings.get(i);
            float rowH = getSettingRowHeight(s);
            if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, rowH - DRAWER_ROW_GAP)) {
                if (s instanceof MashSetting.BooleanSetting && btn == 0) {
                    MashSetting.BooleanSetting bs = (MashSetting.BooleanSetting) s;
                    bs.toggle();
                    MashAudioEngine.playToggle(bs.get());
                    return;
                }
                if (s instanceof MashSetting.NumberSetting && btn == 0) {
                    MashSetting.NumberSetting ns = (MashSetting.NumberSetting) s;
                    activeDraggingSlider = ns;
                    activeSliderX = rx + 9.0F;
                    activeSliderW = rw - 18.0F;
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
                    if (btn == 0 && NanoUiRenderer.inside(dmx, dmy, rx + rw - 80.0F, curY + 3.5F, 50.0F, 22.0F)) {
                        cs.setChroma(!cs.isChroma());
                        MashAudioEngine.playToggle(cs.isChroma());
                        return;
                    }
                    if (NanoUiRenderer.inside(dmx, dmy, rx, curY, rw, DRAWER_ROW_CARD_H)) {
                        expandedColorSetting = (expandedColorSetting == cs) ? null : cs;
                        activeColorDragChannel = -1;
                        MashAudioEngine.playClick();
                        return;
                    }
                    if (expandedColorSetting == cs && btn == 0) {
                        // Pastille rapide « Thème » (remet au suivi dynamique du thème)
                        float thPillW = 46.0F;
                        float thPillX = rx + rw - thPillW - 8.0F;
                        if (NanoUiRenderer.inside(dmx, dmy, thPillX - 2.0F, curY + 30.5F, thPillW + 4.0F, 18.0F)) {
                            cs.setChroma(false);
                            if (isHudThemeColorSetting(cs)) {
                                cs.resetToDefault();
                            } else {
                                cs.setArgb(theme.accent);
                            }
                            MashAudioEngine.playToggle(true);
                            return;
                        }
                        activeColorBarX = rx + 24.0F;
                        activeColorBarW = rw - 34.0F;
                        int ch = hitTestColorSliderChannel(curY, dmy);
                        if (ch >= 0) {
                            if (isHudThemeColorSetting(cs) && cs.isDefault()) {
                                cs.setArgb(resolveInspectorColorForUi(cs, theme));
                            }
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
        if (draggingHud || resizingHud || activeDraggingSlider != null || activeColorDragChannel >= 0
                || activeGlobalSliderId >= 0 || activeGlobalColorChannel >= 0) {
            if (activeGlobalSliderId >= 0 || activeGlobalColorChannel >= 0 || PureFPSConfig.isDirty()) {
                MashModules.markDirty();
            }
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

        // Navigation clavier dans le popover de thèmes
        if (this.themePopoverOpen) {
            UiThemePalette[] all = UiThemePalette.ALL;
            if (keyCode == Keyboard.KEY_DOWN) {
                this.themePopoverFocusIdx = (this.themePopoverFocusIdx + 1 + all.length) % all.length;
                MashAudioEngine.playHover();
                return;
            }
            if (keyCode == Keyboard.KEY_UP) {
                int base = this.themePopoverFocusIdx < 0 ? 0 : this.themePopoverFocusIdx;
                this.themePopoverFocusIdx = (base - 1 + all.length) % all.length;
                MashAudioEngine.playHover();
                return;
            }
            if (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) {
                if (!Keyboard.isRepeatEvent()) {
                    int idx = NanoUiRenderer.clamp(this.themePopoverFocusIdx, 0, all.length - 1);
                    applyThemeSelection(all[idx]);
                }
                return;
            }
        }

        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (Keyboard.isRepeatEvent()) {
                return;
            }
            this.disableConfirmUntilMs = 0L;
            this.resetLayoutConfirmUntilMs = 0L;
            if (this.themePopoverOpen) {
                this.themePopoverOpen = false;
                this.themePopoverFocusIdx = -1;
                MashAudioEngine.playClick();
                return;
            }
            if (this.expandedColorSetting != null) {
                this.expandedColorSetting = null;
                this.activeColorDragChannel = -1;
                MashAudioEngine.playClick();
                return;
            }
            if (this.expandedGlobalColorSlot >= 0) {
                this.expandedGlobalColorSlot = -1;
                this.activeGlobalColorChannel = -1;
                MashAudioEngine.playClick();
                return;
            }
            if (this.globalHudPanelOpen) {
                setGlobalHudPanelOpen(false);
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
            float curX = this.selectedHud.getRenderedHudX(this.width);
            float curY = this.selectedHud.getRenderedHudY(this.height);
            if (keyCode == Keyboard.KEY_LEFT) {
                this.selectedHud.setHudPosForScreen(Math.max(1.0F, curX - step), curY, this.width, this.height);
                return;
            }
            if (keyCode == Keyboard.KEY_RIGHT) {
                float maxX = Math.max(1.0F, this.width - this.selectedHud.getScaledHudW() - 1.0F);
                this.selectedHud.setHudPosForScreen(Math.min(maxX, curX + step), curY, this.width, this.height);
                return;
            }
            if (keyCode == Keyboard.KEY_UP) {
                this.selectedHud.setHudPosForScreen(curX, Math.max(1.0F, curY - step), this.width, this.height);
                return;
            }
            if (keyCode == Keyboard.KEY_DOWN) {
                float maxY = Math.max(1.0F, this.height - this.selectedHud.getScaledHudH() - 1.0F);
                this.selectedHud.setHudPosForScreen(curX, Math.min(maxY, curY + step), this.width, this.height);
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
        // Priorité à la poignée bas-droite du widget actuellement sélectionné (évite tout vol de clic entre widgets collés)
        if (this.selectedHud != null && this.selectedHud.isEnabled()) {
            float sx = this.selectedHud.getRenderedHudX(this.width);
            float sy = this.selectedHud.getRenderedHudY(this.height);
            float hx = sx + this.selectedHud.getScaledHudW() + 1.5F;
            float hy = sy + this.selectedHud.getScaledHudH() + 1.5F;
            if (Math.abs(mx - hx) <= 7.0F && Math.abs(my - hy) <= 7.0F) {
                return this.selectedHud;
            }
        }
        List<MashModule> hudMods = MashModules.getHudModules();
        for (int i = hudMods.size() - 1; i >= 0; i--) {
            MashModule m = hudMods.get(i);
            if (!m.isEnabled()) {
                continue;
            }
            float x = m.getRenderedHudX(this.width);
            float y = m.getRenderedHudY(this.height);
            float w = m.getScaledHudW();
            float h = m.getScaledHudH();
            if (NanoUiRenderer.inside(mx, my, x - 1.5F, y - 1.5F, w + 3.0F, h + 3.0F)) {
                return m;
            }
        }
        return null;
    }
}
