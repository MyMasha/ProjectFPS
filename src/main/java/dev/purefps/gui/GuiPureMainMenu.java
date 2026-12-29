package dev.purefps.gui;

import net.minecraft.client.settings.GameSettings;
import dev.purefps.client.ClientEventBridge;
import dev.purefps.PureFPSMod;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.client.ui.SmoothFontRenderer;
import dev.purefps.client.ui.UiThemePalette;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BlackHoleEmergenceRenderer;
import dev.purefps.core.HudCache;
import dev.purefps.core.QuickServerLaunchBridge;
import dev.purefps.core.VulkanBackendHelper;
import dev.purefps.module.HudSnapEngine;
import dev.purefps.module.MashModules;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.gui.GuiOptions;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiSelectWorld;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraftforge.fml.client.GuiModList;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;

import java.io.IOException;

/**
 * Menu principal MashClient — esthétique minimaliste Opti Client 100 % multi-thèmes :
 * - Trou noir géodésique de Schwarzschild subtilement teinté par {@link UiThemePalette#current()} + micro-grille discrète.
 * - Carte de navigation flottante matte à bordure hairline 1px, CTA primaire plein contrasté ({@code accent} / {@code textOnAccent}),
 *   boutons secondaires sobres et sélecteur de thème interactif en temps réel dans le coin supérieur droit.
 */
public class GuiPureMainMenu extends GuiScreen {

    private static boolean bypassOnce = false;

    private static final int ACT_MULTI = 1;
    private static final int ACT_SOLO = 2;
    private static final int ACT_MODULES = 3;
    private static final int ACT_HYPIXEL = 4;
    private static final int ACT_OPTIONS = 5;
    private static final int ACT_MODS = 6;
    private static final int ACT_SOUND = 7;
    private static final int ACT_QUIT = 8;
    private static final int ACT_BH_SOUND = 9;
    private static final int ACT_LAST_SERVER = 10;
    private static final int ACT_THEME = 11;

    private static final int[] NAV_BASE_ACTIONS = {
            ACT_MULTI, ACT_SOLO, ACT_MODULES, ACT_HYPIXEL, ACT_OPTIONS, ACT_MODS
    };
    private static final int[] NAV_WITH_LAST_SRV_ACTIONS = {
            ACT_MULTI, ACT_SOLO, ACT_MODULES, ACT_HYPIXEL, ACT_OPTIONS, ACT_MODS, ACT_LAST_SERVER
    };

    private static final float CARD_X = 44.0F;
    private static final float CARD_W = 248.0F;
    private static final float CARD_PAD = 18.0F;
    private static final float STACK_X = CARD_X + CARD_PAD;
    private static final float STACK_W = CARD_W - CARD_PAD * 2.0F;
    private static final float HEADER_BLOCK_H = 54.0F;
    private static final float MULTI_H = 38.0F;
    private static final float SOLO_H = 32.0F;
    private static final float MOD_H = 32.0F;
    private static final float SUB_H = 28.0F;
    private static final float SUB_GAP = 6.0F;
    private static final float LAST_SRV_H = 27.0F;

    private static final float TOP_Y = 18.0F;
    private static final float TOP_BTN_SZ = 26.0F;
    private static final float TOOLTIP_MARGIN = 10.0F;
    private static final float TOOLTIP_H = 22.0F;

    private static final float POPOVER_W = 172.0F;
    private static final float POPOVER_ROW_H = 26.0F;
    private static final float POPOVER_PAD = 6.0F;

    private float lastUiAlpha = 1.0F;
    private int lastHoveredAction = -1;
    private int keyboardFocusAction = -1;
    private boolean themePopoverOpen = false;
    private float lastMouseDesktopX = Float.NaN;
    private float lastMouseDesktopY = Float.NaN;
    private String cachedLastSrvRaw = null;
    private boolean cachedLastSrvEn = false;
    private String cachedLastSrvTrimmed = null;

    // Géométrie du bouton de thème haut-droit partagée entre rendu et clics
    private float topThemeX;
    private float topThemeW;

    public static boolean consumeBypassFlag() {
        if (bypassOnce) {
            bypassOnce = false;
            return true;
        }
        return false;
    }

    private static boolean hasLastServer() {
        return PureFPSConfig.lastServerIp != null && !PureFPSConfig.lastServerIp.trim().isEmpty();
    }

    private static String resolveLastServerName() {
        return (PureFPSConfig.lastServerName != null && !PureFPSConfig.lastServerName.isEmpty())
                ? PureFPSConfig.lastServerName
                : PureFPSConfig.lastServerIp;
    }

    private static int shadowArgb(UiThemePalette theme, float alpha) {
        int base = theme.light ? 0x2609090B : 0xA8000000;
        return NanoUiRenderer.mulAlpha(base, alpha);
    }

    @Override
    public void initGui() {
        this.buttonList.clear();
        this.lastHoveredAction = -1;
        this.keyboardFocusAction = -1;
        this.themePopoverOpen = false;
        this.lastMouseDesktopX = Float.NaN;
        this.lastMouseDesktopY = Float.NaN;
        MashModules.ensureRegistered();
        MashAudioEngine.ensurePrewarmed();
        if (Display.isCreated()) {
            Display.setTitle(VulkanBackendHelper.getWindowTitle(PureFPSMod.VERSION));
        }
    }

    @Override
    public void onGuiClosed() {
        this.themePopoverOpen = false;
        MashAudioEngine.updateMenuAmbientLoop(false);
    }

    @Override
    public void drawScreen(int mouseX, int mouseY, float partialTicks) {
        if (this.mc != null) {
            QuickServerLaunchBridge.TargetServer pending =
                    QuickServerLaunchBridge.consumePendingServer(this.mc.mcDataDir, System.currentTimeMillis());
            if (pending != null) {
                MashAudioEngine.updateMenuAmbientLoop(false);
                PureFPSConfig.recordJoinedServer(pending.name, pending.hostPort);
                ServerData data = new ServerData(pending.name, pending.hostPort, false);
                this.mc.displayGuiScreen(new GuiConnecting(this, this.mc, data));
                return;
            }
        }

        MashAudioEngine.updateMenuAmbientLoop(!Display.isCreated() || Display.isActive());

        float uiAlpha = BlackHoleEmergenceRenderer.renderMenuBackground(this.mc, this.width, this.height, mouseX, mouseY);
        this.lastUiAlpha = uiAlpha;
        if (uiAlpha <= 0.015F) {
            super.drawScreen(mouseX, mouseY, partialTicks);
            return;
        }

        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float mx = NanoUiRenderer.desktopMouseX(this.mc);
        float my = NanoUiRenderer.desktopMouseY(this.mc);
        boolean interactive = uiAlpha > 0.45F;

        if (!Float.isFinite(this.lastMouseDesktopX) || !Float.isFinite(this.lastMouseDesktopY)) {
            this.lastMouseDesktopX = mx;
            this.lastMouseDesktopY = my;
        } else if (Math.abs(mx - this.lastMouseDesktopX) > 1.5F || Math.abs(my - this.lastMouseDesktopY) > 1.5F) {
            this.lastMouseDesktopX = mx;
            this.lastMouseDesktopY = my;
            this.keyboardFocusAction = -1;
        }

        updateTopThemeGeometry(dw, SmoothFontRenderer.uiSmall(), theme);

        if (interactive) {
            int hov = this.themePopoverOpen ? hitTestThemePopoverRow(dw, mx, my) : hitTestDesktopAction(dw, dh, mx, my);
            if (hov != this.lastHoveredAction) {
                if (hov > 0) {
                    MashAudioEngine.playHover();
                }
                this.lastHoveredAction = hov;
            }
        }

        NanoUiRenderer.beginDesktopViewport(this.mc);
        try {
            renderMinimalMenu(dw, dh, mx, my, interactive, uiAlpha, theme);
        } finally {
            NanoUiRenderer.endDesktopViewport();
        }

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private String getSessionName() {
        return (this.mc != null && this.mc.getSession() != null && this.mc.getSession().getUsername() != null)
                ? this.mc.getSession().getUsername()
                : "Player";
    }

    private static float computeCardHeight(boolean showLastSrv) {
        float content = HEADER_BLOCK_H + MULTI_H + 8.0F + SOLO_H + 7.0F + MOD_H + 8.0F + SUB_H
                + (showLastSrv ? (7.0F + LAST_SRV_H) : 0.0F);
        return CARD_PAD * 2.0F + content;
    }

    private static float computeCardTopY(float dh, boolean showLastSrv) {
        float ch = computeCardHeight(showLastSrv);
        return Math.max(76.0F, (dh - ch) * 0.50F);
    }

    private void updateTopThemeGeometry(float dw, SmoothFontRenderer smallF, UiThemePalette theme) {
        float quitX = dw - 18.0F - TOP_BTN_SZ;
        float soundX = quitX - 6.0F - TOP_BTN_SZ;
        float bhSoundX = soundX - 6.0F - TOP_BTN_SZ;
        this.topThemeW = NanoUiRenderer.clamp(smallF.getStringWidth(theme.displayName) + 28.0F, 82.0F, 122.0F);
        this.topThemeX = bhSoundX - 6.0F - this.topThemeW;
    }

    private float getThemePopoverX(float dw) {
        float ideal = this.topThemeX + this.topThemeW - POPOVER_W;
        return NanoUiRenderer.clamp(ideal, 14.0F, Math.max(14.0F, dw - POPOVER_W - 14.0F));
    }

    private float getThemePopoverY() {
        return TOP_Y + TOP_BTN_SZ + 6.0F;
    }

    private float getThemePopoverH() {
        return POPOVER_PAD * 2.0F + UiThemePalette.ALL.length * POPOVER_ROW_H;
    }

    private int hitTestThemePopoverRow(float dw, float mx, float my) {
        float popX = getThemePopoverX(dw);
        float popY = getThemePopoverY();
        UiThemePalette[] all = UiThemePalette.ALL;
        for (int i = 0; i < all.length; i++) {
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            if (NanoUiRenderer.inside(mx, my, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F)) {
                return 100 + i;
            }
        }
        return -1;
    }

    private void renderMinimalMenu(
            float dw,
            float dh,
            float mx,
            float my,
            boolean interactive,
            float uiAlpha,
            UiThemePalette theme
    ) {
        SmoothFontRenderer headerF = SmoothFontRenderer.uiHeader();
        SmoothFontRenderer bodyF = SmoothFontRenderer.uiBody();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();

        boolean en = PureFPSConfig.isEnglish();
        boolean vulkanMode = VulkanBackendHelper.isVulkanActive();
        boolean showLastSrv = hasLastServer();
        boolean mainInteractive = interactive && !this.themePopoverOpen;

        String sessionName = getSessionName();
        float sessW = Math.max(88.0F, smallF.getStringWidth(sessionName) + 30.0F);
        float quitX = dw - 18.0F - TOP_BTN_SZ;
        float soundX = quitX - 6.0F - TOP_BTN_SZ;
        float bhSoundX = soundX - 6.0F - TOP_BTN_SZ;
        updateTopThemeGeometry(dw, smallF, theme);
        float sessX = this.topThemeX - 6.0F - sessW;

        float cardY = computeCardTopY(dh, showLastSrv);
        float cardH = computeCardHeight(showLastSrv);
        float multiY = cardY + CARD_PAD + HEADER_BLOCK_H;
        float soloY = multiY + MULTI_H + 8.0F;
        float modY = soloY + SOLO_H + 7.0F;
        float subY = modY + MOD_H + 8.0F;
        float subW = (STACK_W - SUB_GAP * 2.0F) / 3.0F;
        float lastSrvY = subY + SUB_H + 7.0F;

        int kFocus = mainInteractive ? this.keyboardFocusAction : -1;
        boolean multiHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X, multiY, STACK_W, MULTI_H)) || kFocus == ACT_MULTI;
        boolean soloHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X, soloY, STACK_W, SOLO_H)) || kFocus == ACT_SOLO;
        boolean modHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X, modY, STACK_W, MOD_H)) || kFocus == ACT_MODULES;
        boolean hypHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X, subY, subW, SUB_H)) || kFocus == ACT_HYPIXEL;
        boolean optHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X + subW + SUB_GAP, subY, subW, SUB_H)) || kFocus == ACT_OPTIONS;
        boolean fmlHov = (mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X + (subW + SUB_GAP) * 2.0F, subY, subW, SUB_H)) || kFocus == ACT_MODS;
        boolean lastSrvHov = showLastSrv && ((mainInteractive && NanoUiRenderer.inside(mx, my, STACK_X, lastSrvY, STACK_W, LAST_SRV_H)) || kFocus == ACT_LAST_SERVER);

        boolean sessHov = mainInteractive && NanoUiRenderer.inside(mx, my, sessX, TOP_Y, sessW, TOP_BTN_SZ);
        boolean themeHov = interactive && NanoUiRenderer.inside(mx, my, this.topThemeX, TOP_Y, this.topThemeW, TOP_BTN_SZ);
        boolean bhSoundHov = mainInteractive && NanoUiRenderer.inside(mx, my, bhSoundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ);
        boolean soundHov = mainInteractive && NanoUiRenderer.inside(mx, my, soundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ);
        boolean quitHov = mainInteractive && NanoUiRenderer.inside(mx, my, quitX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ);

        String verSubtitle = vulkanMode
                ? PureFPSMod.VERSION + " \u00B7 1.8.9 \u00B7 VULKAN"
                : PureFPSMod.VERSION + " \u00B7 1.8.9";
        float topBrandW = boldSmallF.getStringWidth("MASH CLIENT");
        float topVerW = smallF.getStringWidth(verSubtitle);
        float topBadgeW = 34.0F + topBrandW + 10.0F + topVerW + 12.0F;

        NanoUiRenderer.beginBatch();

        // Micro-grille ultra-subtile sur l'arrière-plan (laisse le Trou Noir respirer)
        NanoUiRenderer.drawMicroGrid(0.0F, 0.0F, dw, dh, 38.0F,
                NanoUiRenderer.mulAlpha(theme.gridLine, uiAlpha * (theme.light ? 0.50F : 0.72F)));

        // Badge marque discret haut-gauche (parfaitement lisible en thèmes sombres ET Arctic Light)
        NanoUiRenderer.drawRoundedRect(
                18.0F, TOP_Y, topBadgeW, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha * 0.90F),
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawBrandMark(31.0F, TOP_Y + TOP_BTN_SZ * 0.5F, 12.5F, NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha));

        // Barre d'outils haut-droite : Compte · Thème · Audio Trou Noir · Audio UI · Quitter
        NanoUiRenderer.drawRoundedRect(
                sessX, TOP_Y, sessW, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha(sessHov ? theme.cardBgHover : theme.shellBg, uiAlpha * 0.92F),
                NanoUiRenderer.mulAlpha(sessHov ? theme.cardBorderHover : theme.shellBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawCircle(sessX + 11.5F, TOP_Y + TOP_BTN_SZ * 0.5F, 2.8F, NanoUiRenderer.mulAlpha(theme.success, uiAlpha));

        // Sélecteur de thème rapide haut-droite
        NanoUiRenderer.drawRoundedRect(
                this.topThemeX, TOP_Y, this.topThemeW, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha((themeHov || this.themePopoverOpen) ? theme.cardBgHover : theme.shellBg, uiAlpha * 0.92F),
                NanoUiRenderer.mulAlpha(this.themePopoverOpen ? theme.inputBorderFocus : (themeHov ? theme.cardBorderHover : theme.shellBorder), uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawCircle(this.topThemeX + 12.0F, TOP_Y + TOP_BTN_SZ * 0.5F, 4.3F, NanoUiRenderer.mulAlpha(theme.accent, uiAlpha));
        NanoUiRenderer.drawRing(this.topThemeX + 12.0F, TOP_Y + TOP_BTN_SZ * 0.5F, 4.5F, 1.0F, NanoUiRenderer.mulAlpha(theme.cardBorderHover, uiAlpha));

        // Son ambiant Trou Noir
        boolean bhOn = PureFPSConfig.blackHoleMenuSound && PureFPSConfig.sfxEnabled;
        NanoUiRenderer.drawRoundedRect(
                bhSoundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha(bhSoundHov ? theme.cardBgHover : theme.shellBg, uiAlpha * 0.92F),
                NanoUiRenderer.mulAlpha(bhSoundHov ? theme.cardBorderHover : theme.shellBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawVortexIcon(
                bhSoundX + 13.0F, TOP_Y + 13.0F, 11.5F,
                PureFPSConfig.blackHoleMenuSound,
                NanoUiRenderer.mulAlpha(bhOn ? theme.textPrimary : theme.textMuted, uiAlpha)
        );

        // Sons UI
        NanoUiRenderer.drawRoundedRect(
                soundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha(soundHov ? theme.cardBgHover : theme.shellBg, uiAlpha * 0.92F),
                NanoUiRenderer.mulAlpha(soundHov ? theme.cardBorderHover : theme.shellBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawSoundIcon(
                soundX + 13.0F, TOP_Y + 13.0F, 11.0F,
                PureFPSConfig.sfxEnabled,
                NanoUiRenderer.mulAlpha(PureFPSConfig.sfxEnabled ? theme.textPrimary : theme.textMuted, uiAlpha)
        );

        // Quitter
        NanoUiRenderer.drawRoundedRect(
                quitX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ, 7.0F,
                NanoUiRenderer.mulAlpha(quitHov ? NanoUiRenderer.withAlpha(theme.danger, 0x2E) : theme.shellBg, uiAlpha * 0.92F),
                NanoUiRenderer.mulAlpha(quitHov ? NanoUiRenderer.withAlpha(theme.danger, 0x88) : theme.shellBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawCloseIcon(
                quitX + 13.0F, TOP_Y + 13.0F, 10.0F,
                NanoUiRenderer.mulAlpha(quitHov ? theme.danger : theme.textSecondary, uiAlpha)
        );

        // Carte flottante minimaliste à gauche (surface matte + hairline 1px style Opti Client Images 2-3)
        NanoUiRenderer.drawShadow(CARD_X, cardY, CARD_W, cardH, 11.0F, 22.0F, shadowArgb(theme, uiAlpha * 0.92F));
        NanoUiRenderer.drawRoundedRect(
                CARD_X, cardY, CARD_W, cardH, 11.0F,
                NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha * 0.94F),
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha),
                1.0F
        );

        // 1. CTA Primaire MULTIPLAYER : plein accent/blanc très net + texte contrasté textOnAccent
        int primaryBg = multiHov
                ? NanoUiRenderer.lerpColor(theme.accent, theme.light ? theme.textSecondary : 0xFFFFFFFF, 0.14F)
                : theme.accent;
        NanoUiRenderer.drawRoundedRect(
                STACK_X, multiY, STACK_W, MULTI_H, 8.0F,
                NanoUiRenderer.mulAlpha(primaryBg, uiAlpha),
                0, 0.0F
        );
        NanoUiRenderer.drawPlayIcon(
                STACK_X + 18.0F, multiY + MULTI_H * 0.5F, 9.5F,
                NanoUiRenderer.mulAlpha(theme.textOnAccent, uiAlpha)
        );

        // 2. Bouton secondaire Singleplayer (hairline 1px)
        drawSecondaryButton(STACK_X, soloY, STACK_W, SOLO_H, 7.5F, soloHov, false, uiAlpha, theme);
        NanoUiRenderer.drawUserIcon(
                STACK_X + 18.0F, soloY + SOLO_H * 0.5F, 10.5F,
                NanoUiRenderer.mulAlpha(soloHov ? theme.textPrimary : theme.textSecondary, uiAlpha)
        );

        // 3. Bouton secondaire Modules + badge keycap RSHIFT
        drawSecondaryButton(STACK_X, modY, STACK_W, MOD_H, 7.5F, modHov, true, uiAlpha, theme);
        NanoUiRenderer.drawGridIcon(
                STACK_X + 18.0F, modY + MOD_H * 0.5F, 10.0F,
                NanoUiRenderer.mulAlpha(modHov ? theme.accent : theme.textPrimary, uiAlpha)
        );
        float keycapW = 42.0F;
        NanoUiRenderer.drawRoundedRect(
                STACK_X + STACK_W - keycapW - 8.0F, modY + 7.0F, keycapW, 18.0F, 4.5F,
                NanoUiRenderer.mulAlpha(theme.pillBg, uiAlpha),
                NanoUiRenderer.mulAlpha(theme.cardBorder, uiAlpha),
                1.0F
        );

        // 4. Ligne secondaire 3 boutons hairline 1px : Hypixel · Options · Mods
        drawSecondaryButton(STACK_X, subY, subW, SUB_H, 6.5F, hypHov, false, uiAlpha, theme);
        drawSecondaryButton(STACK_X + subW + SUB_GAP, subY, subW, SUB_H, 6.5F, optHov, false, uiAlpha, theme);
        drawSecondaryButton(STACK_X + (subW + SUB_GAP) * 2.0F, subY, subW, SUB_H, 6.5F, fmlHov, false, uiAlpha, theme);

        // 5. Dernier serveur récent (optionnel)
        if (showLastSrv) {
            drawSecondaryButton(STACK_X, lastSrvY, STACK_W, LAST_SRV_H, 6.5F, lastSrvHov, false, uiAlpha, theme);
            NanoUiRenderer.drawBoltIcon(
                    STACK_X + 14.0F, lastSrvY + LAST_SRV_H * 0.5F, 9.5F,
                    NanoUiRenderer.mulAlpha(lastSrvHov ? theme.accent : theme.textSecondary, uiAlpha)
            );
        }

        NanoUiRenderer.endBatch();

        // Hiérarchie typographique épurée dans la carte gauche
        headerF.drawString(
                "MashClient",
                STACK_X, cardY + CARD_PAD - 1.0F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha)
        );

        boldSmallF.beginBatch();
        boldSmallF.drawString("MASH CLIENT", 42.0F, TOP_Y + (TOP_BTN_SZ - boldSmallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha));
        boldSmallF.drawCentered(
                en ? "Multiplayer" : "Multijoueur",
                STACK_X + STACK_W * 0.5F + 4.0F,
                multiY + (MULTI_H - boldSmallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textOnAccent, uiAlpha),
                false
        );
        boldSmallF.endBatch();

        bodyF.beginBatch();
        bodyF.drawString(
                en ? "Singleplayer" : "Solo",
                STACK_X + 32.0F, soloY + (SOLO_H - bodyF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(soloHov ? theme.textPrimary : theme.textSecondary, uiAlpha)
        );
        bodyF.drawString(
                "Modules",
                STACK_X + 32.0F, modY + (MOD_H - bodyF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha)
        );
        bodyF.endBatch();

        int menuKeyCode = ClientEventBridge.MENU_KEY.getKeyCode();
        String menuKeyLabel = (menuKeyCode == Keyboard.KEY_RSHIFT) ? "RShift" : GameSettings.getKeyDisplayString(menuKeyCode);
        smallF.beginBatch();
        smallF.drawString(
                en ? "Minimal competitive client" : "Client compétitif minimaliste",
                STACK_X, cardY + CARD_PAD + 25.0F,
                NanoUiRenderer.mulAlpha(theme.textMuted, uiAlpha)
        );
        smallF.drawString(
                verSubtitle,
                42.0F + topBrandW + 10.0F, TOP_Y + (TOP_BTN_SZ - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(vulkanMode ? theme.accent : theme.textMuted, uiAlpha)
        );
        smallF.drawString(
                sessionName,
                sessX + 20.0F, TOP_Y + (TOP_BTN_SZ - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha)
        );
        smallF.drawString(
                smallF.trimToWidth(theme.displayName, this.topThemeW - 24.0F),
                this.topThemeX + 21.0F, TOP_Y + (TOP_BTN_SZ - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha)
        );
        smallF.drawCentered(
                smallF.trimToWidth(menuKeyLabel, keycapW - 4.0F),
                STACK_X + STACK_W - keycapW * 0.5F - 8.0F,
                modY + 7.0F + (18.0F - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(theme.textMuted, uiAlpha),
                false
        );
        smallF.drawCentered("Hypixel", STACK_X + subW * 0.5F, subY + (SUB_H - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(hypHov ? theme.textPrimary : theme.textSecondary, uiAlpha), false);
        smallF.drawCentered("Options", STACK_X + subW + SUB_GAP + subW * 0.5F, subY + (SUB_H - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(optHov ? theme.textPrimary : theme.textSecondary, uiAlpha), false);
        smallF.drawCentered("Mods", STACK_X + (subW + SUB_GAP) * 2.0F + subW * 0.5F, subY + (SUB_H - smallF.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(fmlHov ? theme.textPrimary : theme.textSecondary, uiAlpha), false);
        if (showLastSrv) {
            String srvLabel = resolveLastServerName();
            if (cachedLastSrvTrimmed == null || cachedLastSrvEn != en || !srvLabel.equals(cachedLastSrvRaw)) {
                cachedLastSrvRaw = srvLabel;
                cachedLastSrvEn = en;
                cachedLastSrvTrimmed = smallF.trimToWidth((en ? "Join " : "Rejoindre ") + srvLabel, STACK_W - 34.0F);
            }
            smallF.drawString(
                    cachedLastSrvTrimmed,
                    STACK_X + 26.0F, lastSrvY + (LAST_SRV_H - smallF.getHeight()) * 0.5F + 0.5F,
                    NanoUiRenderer.mulAlpha(lastSrvHov ? theme.textPrimary : theme.textSecondary, uiAlpha)
            );
        }
        smallF.endBatch();

        // Popover des 6 thèmes au premier plan
        if (this.themePopoverOpen) {
            renderThemePopover(dw, mx, my, uiAlpha, theme, smallF);
            return;
        }

        // Infobulle au premier plan au survol des contrôles haut-droite
        String topHint = null;
        float hintCenterX = 0.0F;
        int hintBorderCol = theme.shellBorder;
        int hintTextCol = theme.textPrimary;
        if (themeHov) {
            topHint = (en ? "Theme: " : "Thème : ") + theme.displayName;
            hintCenterX = this.topThemeX + this.topThemeW * 0.5F;
            hintBorderCol = theme.cardBorderHover;
        } else if (bhSoundHov) {
            if (PureFPSConfig.blackHoleMenuSound && PureFPSConfig.sfxEnabled) {
                topHint = en ? "Black Hole Audio: ON" : "Son trou noir : Activé";
            } else if (PureFPSConfig.blackHoleMenuSound) {
                topHint = en ? "Black Hole Audio: ON (UI Muted)" : "Son trou noir : Activé (Sons coupés)";
            } else {
                topHint = en ? "Black Hole Audio: OFF" : "Son trou noir : Désactivé";
            }
            hintCenterX = bhSoundX + TOP_BTN_SZ * 0.5F;
        } else if (soundHov) {
            topHint = PureFPSConfig.sfxEnabled
                    ? (en ? "UI Sounds: ON" : "Sons interface : Activés")
                    : (en ? "UI Sounds: Muted" : "Sons interface : Coupés");
            hintCenterX = soundX + TOP_BTN_SZ * 0.5F;
        } else if (quitHov) {
            topHint = en ? "Quit Game" : "Quitter le jeu";
            hintCenterX = quitX + TOP_BTN_SZ * 0.5F;
            hintBorderCol = NanoUiRenderer.withAlpha(theme.danger, 0x88);
            hintTextCol = theme.danger;
        } else if (sessHov) {
            topHint = (en ? "Account: " : "Compte : ") + sessionName;
            hintCenterX = sessX + sessW * 0.5F;
        }

        if (topHint != null) {
            renderForegroundTooltip(smallF, topHint, hintCenterX, TOP_Y + TOP_BTN_SZ + 7.0F, dw, dh, hintBorderCol, hintTextCol, uiAlpha, theme);
        }
    }

    private void renderThemePopover(
            float dw,
            float mx,
            float my,
            float uiAlpha,
            UiThemePalette activeTheme,
            SmoothFontRenderer smallF
    ) {
        float popX = getThemePopoverX(dw);
        float popY = getThemePopoverY();
        float popH = getThemePopoverH();
        UiThemePalette[] all = UiThemePalette.ALL;
        int hoveredRow = -1;

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawShadow(popX, popY, POPOVER_W, popH, 8.0F, 16.0F, shadowArgb(activeTheme, uiAlpha));
        NanoUiRenderer.drawRoundedRect(
                popX, popY, POPOVER_W, popH, 8.0F,
                NanoUiRenderer.mulAlpha(activeTheme.shellBg, uiAlpha),
                NanoUiRenderer.mulAlpha(activeTheme.shellBorder, uiAlpha),
                1.0F
        );

        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            boolean sel = (opt == activeTheme);
            boolean hov = NanoUiRenderer.inside(mx, my, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F);
            if (hov) {
                hoveredRow = i;
            }
            if (sel || hov) {
                NanoUiRenderer.drawRoundedRect(
                        popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F, 5.5F,
                        NanoUiRenderer.mulAlpha(sel ? activeTheme.accentSoft : activeTheme.cardBgHover, uiAlpha),
                        NanoUiRenderer.mulAlpha(sel ? activeTheme.cardBorderActive : 0, uiAlpha),
                        sel ? 1.0F : 0.0F
                );
            }
            float cy = ry + (POPOVER_ROW_H - 2.0F) * 0.5F;
            NanoUiRenderer.drawCircle(popX + 18.0F, cy, 5.0F, NanoUiRenderer.mulAlpha(opt.shellBg, uiAlpha));
            NanoUiRenderer.drawRing(popX + 18.0F, cy, 5.1F, 1.0F, NanoUiRenderer.mulAlpha(activeTheme.cardBorderHover, uiAlpha));
            NanoUiRenderer.drawCircle(popX + 27.0F, cy, 4.0F, NanoUiRenderer.mulAlpha(opt.accent, uiAlpha));
            NanoUiRenderer.drawRing(popX + 27.0F, cy, 4.1F, 0.9F, NanoUiRenderer.mulAlpha(activeTheme.cardBorder, uiAlpha));

            if (sel) {
                NanoUiRenderer.drawCheckIcon(popX + POPOVER_W - 18.0F, cy, 9.5F, NanoUiRenderer.mulAlpha(activeTheme.accent, uiAlpha));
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
                    NanoUiRenderer.mulAlpha(txtCol, uiAlpha)
            );
        }
        smallF.endBatch();
    }

    private static void renderForegroundTooltip(
            SmoothFontRenderer font,
            String text,
            float centerX,
            float targetY,
            float dw,
            float dh,
            int borderCol,
            int textCol,
            float uiAlpha,
            UiThemePalette theme
    ) {
        if (text == null || text.isEmpty() || dw <= 0.0F || dh <= 0.0F) {
            return;
        }
        float maxTextW = Math.max(32.0F, dw - TOOLTIP_MARGIN * 2.0F - 18.0F);
        String fitted = font.getStringWidth(text) > maxTextW ? font.trimToWidth(text, maxTextW) : text;
        float hintW = Math.min(Math.max(0.0F, dw - 4.0F), font.getStringWidth(fitted) + 18.0F);
        float hintX = HudSnapEngine.clampCoordinate(centerX - hintW * 0.5F, hintW, dw, TOOLTIP_MARGIN);
        float hintY = HudSnapEngine.clampCoordinate(targetY, TOOLTIP_H, dh, TOOLTIP_MARGIN);

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawShadow(hintX, hintY, hintW, TOOLTIP_H, 6.5F, 8.0F, shadowArgb(theme, uiAlpha * 0.85F));
        NanoUiRenderer.drawRoundedRect(
                hintX, hintY, hintW, TOOLTIP_H, 6.5F,
                NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha),
                NanoUiRenderer.mulAlpha(borderCol, uiAlpha),
                1.0F
        );
        NanoUiRenderer.endBatch();

        font.beginBatch();
        font.drawCentered(
                fitted,
                hintX + hintW * 0.5F,
                hintY + (TOOLTIP_H - font.getHeight()) * 0.5F + 0.5F,
                NanoUiRenderer.mulAlpha(textCol, uiAlpha),
                false
        );
        font.endBatch();
    }

    private static void drawSecondaryButton(
            float x,
            float y,
            float w,
            float h,
            float r,
            boolean hov,
            boolean subtleAccentBorder,
            float uiAlpha,
            UiThemePalette theme
    ) {
        int bg = hov ? theme.cardBgHover : theme.cardBg;
        int brd = hov ? theme.cardBorderHover : (subtleAccentBorder ? theme.cardBorderActive : theme.cardBorder);
        NanoUiRenderer.drawRoundedRect(
                x, y, w, h, r,
                NanoUiRenderer.mulAlpha(bg, uiAlpha),
                NanoUiRenderer.mulAlpha(brd, uiAlpha),
                1.0F
        );
    }

    private static boolean isAltModifierDown() {
        return Keyboard.isCreated() && (Keyboard.isKeyDown(Keyboard.KEY_LMENU) || Keyboard.isKeyDown(Keyboard.KEY_RMENU));
    }

    private void moveKeyboardFocus(int delta) {
        int[] order = hasLastServer() ? NAV_WITH_LAST_SRV_ACTIONS : NAV_BASE_ACTIONS;
        int idx = -1;
        for (int i = 0; i < order.length; i++) {
            if (order[i] == this.keyboardFocusAction) {
                idx = i;
                break;
            }
        }
        int nextIdx;
        if (idx < 0) {
            nextIdx = delta >= 0 ? 0 : (order.length - 1);
        } else {
            nextIdx = (idx + delta) % order.length;
            if (nextIdx < 0) {
                nextIdx += order.length;
            }
        }
        this.keyboardFocusAction = order[nextIdx];
        MashAudioEngine.playHover();
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (this.themePopoverOpen) {
                this.themePopoverOpen = false;
                MashAudioEngine.playClick();
                return;
            }
            this.keyboardFocusAction = -1;
            return;
        }
        if (this.mc == null || this.lastUiAlpha < 0.45F || isCtrlKeyDown() || isAltModifierDown()) {
            return;
        }

        if (keyCode == Keyboard.KEY_TAB) {
            moveKeyboardFocus(isShiftKeyDown() ? -1 : 1);
            return;
        }
        if (keyCode == Keyboard.KEY_DOWN) {
            moveKeyboardFocus(1);
            return;
        }
        if (keyCode == Keyboard.KEY_UP) {
            moveKeyboardFocus(-1);
            return;
        }
        if (keyCode == Keyboard.KEY_RIGHT) {
            if (this.keyboardFocusAction == ACT_HYPIXEL) {
                this.keyboardFocusAction = ACT_OPTIONS;
                MashAudioEngine.playHover();
            } else if (this.keyboardFocusAction == ACT_OPTIONS) {
                this.keyboardFocusAction = ACT_MODS;
                MashAudioEngine.playHover();
            }
            return;
        }
        if (keyCode == Keyboard.KEY_LEFT) {
            if (this.keyboardFocusAction == ACT_MODS) {
                this.keyboardFocusAction = ACT_OPTIONS;
                MashAudioEngine.playHover();
            } else if (this.keyboardFocusAction == ACT_OPTIONS) {
                this.keyboardFocusAction = ACT_HYPIXEL;
                MashAudioEngine.playHover();
            }
            return;
        }

        if (Keyboard.isRepeatEvent()) {
            return;
        }

        if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER || keyCode == Keyboard.KEY_SPACE)
                && this.keyboardFocusAction > 0) {
            triggerAction(this.keyboardFocusAction);
            return;
        }

        if (keyCode == ClientEventBridge.MENU_KEY.getKeyCode() && keyCode != 0) {
            triggerAction(ACT_MODULES);
            return;
        }

        if (!isShiftKeyDown()) {
            if (keyCode == Keyboard.KEY_M) {
                triggerAction(ACT_MULTI);
            } else if (keyCode == Keyboard.KEY_S) {
                triggerAction(ACT_SOLO);
            } else if (keyCode == Keyboard.KEY_O) {
                triggerAction(ACT_OPTIONS);
            }
        }
    }

    @Override
    protected void mouseClicked(int mouseX, int mouseY, int mouseButton) throws IOException {
        if (this.mc == null || this.lastUiAlpha < 0.35F) {
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }
        UiThemePalette theme = UiThemePalette.current();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float mx = NanoUiRenderer.desktopEventMouseX(this.mc);
        float my = NanoUiRenderer.desktopEventMouseY(this.mc);
        updateTopThemeGeometry(dw, SmoothFontRenderer.uiSmall(), theme);

        // Gestion prioritaire du popover de thèmes
        if (this.themePopoverOpen) {
            float popX = getThemePopoverX(dw);
            float popY = getThemePopoverY();
            float popH = getThemePopoverH();
            if (NanoUiRenderer.inside(mx, my, popX, popY, POPOVER_W, popH)) {
                if (mouseButton == 0) {
                    UiThemePalette[] all = UiThemePalette.ALL;
                    for (int i = 0; i < all.length; i++) {
                        float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
                        if (NanoUiRenderer.inside(mx, my, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H)) {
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

        // Clic droit sur le bouton de thème : cycle rapide
        if (mouseButton == 1 && NanoUiRenderer.inside(mx, my, this.topThemeX, TOP_Y, this.topThemeW, TOP_BTN_SZ)) {
            UiThemePalette.nextTheme();
            HudCache.markDirty();
            PureFPSConfig.save();
            MashAudioEngine.playToggle(true);
            return;
        }

        if (mouseButton != 0) {
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }

        int act = hitTestDesktopAction(dw, dh, mx, my);
        if (act < 0) {
            super.mouseClicked(mouseX, mouseY, mouseButton);
            return;
        }

        this.keyboardFocusAction = -1;
        triggerAction(act);
    }

    private void triggerAction(int act) {
        if (this.mc == null) {
            return;
        }
        switch (act) {
            case ACT_MULTI:
                MashAudioEngine.playJoinAction();
                this.mc.displayGuiScreen(new GuiMultiplayer(this));
                break;
            case ACT_SOLO:
                MashAudioEngine.playJoinAction();
                this.mc.displayGuiScreen(new GuiSelectWorld(this));
                break;
            case ACT_MODULES:
                MashAudioEngine.playMenuOpen();
                this.mc.displayGuiScreen(new GuiMashClientMenu(this));
                break;
            case ACT_HYPIXEL:
                MashAudioEngine.playJoinAction();
                PureFPSConfig.recordJoinedServer("Hypixel", "mc.hypixel.net");
                ServerData hypixel = new ServerData("Hypixel", "mc.hypixel.net", false);
                this.mc.displayGuiScreen(new GuiConnecting(this, this.mc, hypixel));
                break;
            case ACT_LAST_SERVER:
                if (hasLastServer()) {
                    MashAudioEngine.playJoinAction();
                    ServerData last = new ServerData(resolveLastServerName(), PureFPSConfig.lastServerIp, false);
                    this.mc.displayGuiScreen(new GuiConnecting(this, this.mc, last));
                }
                break;
            case ACT_OPTIONS:
                MashAudioEngine.playClick();
                this.mc.displayGuiScreen(new GuiOptions(this, this.mc.gameSettings));
                break;
            case ACT_MODS:
                MashAudioEngine.playClick();
                this.mc.displayGuiScreen(new GuiModList(this));
                break;
            case ACT_THEME:
                this.themePopoverOpen = !this.themePopoverOpen;
                MashAudioEngine.playClick();
                break;
            case ACT_BH_SOUND:
                PureFPSConfig.blackHoleMenuSound = !PureFPSConfig.blackHoleMenuSound;
                MashModules.syncFromPureConfig();
                MashModules.markDirty();
                MashModules.saveAsyncIfDirty();
                PureFPSConfig.save();
                MashAudioEngine.playToggle(PureFPSConfig.blackHoleMenuSound);
                MashAudioEngine.updateMenuAmbientLoop(!Display.isCreated() || Display.isActive());
                break;
            case ACT_SOUND:
                boolean next = !PureFPSConfig.sfxEnabled;
                PureFPSConfig.sfxEnabled = next;
                PureFPSConfig.save();
                if (next) {
                    MashAudioEngine.playToggle(true);
                }
                MashAudioEngine.updateMenuAmbientLoop(!Display.isCreated() || Display.isActive());
                break;
            case ACT_QUIT:
                MashAudioEngine.updateMenuAmbientLoop(false);
                MashAudioEngine.playClick();
                this.mc.shutdown();
                break;
            default:
                break;
        }
    }

    private int hitTestDesktopAction(float dw, float dh, float mx, float my) {
        float quitX = dw - 18.0F - TOP_BTN_SZ;
        float soundX = quitX - 6.0F - TOP_BTN_SZ;
        float bhSoundX = soundX - 6.0F - TOP_BTN_SZ;
        if (NanoUiRenderer.inside(mx, my, quitX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ)) return ACT_QUIT;
        if (NanoUiRenderer.inside(mx, my, soundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ)) return ACT_SOUND;
        if (NanoUiRenderer.inside(mx, my, bhSoundX, TOP_Y, TOP_BTN_SZ, TOP_BTN_SZ)) return ACT_BH_SOUND;
        if (NanoUiRenderer.inside(mx, my, this.topThemeX, TOP_Y, this.topThemeW, TOP_BTN_SZ)) return ACT_THEME;

        boolean showLastSrv = hasLastServer();
        float cardY = computeCardTopY(dh, showLastSrv);
        float multiY = cardY + CARD_PAD + HEADER_BLOCK_H;
        if (NanoUiRenderer.inside(mx, my, STACK_X, multiY, STACK_W, MULTI_H)) return ACT_MULTI;

        float soloY = multiY + MULTI_H + 8.0F;
        if (NanoUiRenderer.inside(mx, my, STACK_X, soloY, STACK_W, SOLO_H)) return ACT_SOLO;

        float modY = soloY + SOLO_H + 7.0F;
        if (NanoUiRenderer.inside(mx, my, STACK_X, modY, STACK_W, MOD_H)) return ACT_MODULES;

        float subY = modY + MOD_H + 8.0F;
        float subW = (STACK_W - SUB_GAP * 2.0F) / 3.0F;
        if (NanoUiRenderer.inside(mx, my, STACK_X, subY, subW, SUB_H)) return ACT_HYPIXEL;
        if (NanoUiRenderer.inside(mx, my, STACK_X + subW + SUB_GAP, subY, subW, SUB_H)) return ACT_OPTIONS;
        if (NanoUiRenderer.inside(mx, my, STACK_X + (subW + SUB_GAP) * 2.0F, subY, subW, SUB_H)) return ACT_MODS;

        if (showLastSrv) {
            float lastSrvY = subY + SUB_H + 7.0F;
            if (NanoUiRenderer.inside(mx, my, STACK_X, lastSrvY, STACK_W, LAST_SRV_H)) return ACT_LAST_SERVER;
        }

        return -1;
    }
}
