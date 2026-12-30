package dev.purefps.gui;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import com.mojang.authlib.minecraft.MinecraftSessionService;
import dev.purefps.PureFPSMod;
import dev.purefps.client.ClientEventBridge;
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
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiLanguage;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.gui.GuiOptions;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.gui.GuiSelectWorld;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.ThreadDownloadImageData;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.SkinManager;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Session;
import net.minecraftforge.fml.client.GuiModList;
import org.lwjgl.input.Keyboard;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.io.IOException;
import java.util.Arrays;
import java.util.UUID;

/**
 * Menu principal MashClient — esthétique minimaliste Opti Client / Linear 100 % multi-thèmes :
 * - Trou noir géodésique de Schwarzschild subtilement voilé via {@link UiThemePalette#scrimBackdrop}
 *   (voile givré net en {@code arctic_light}, atmosphère profonde sur les 5 thèmes sombres) + micro-grille 1px.
 * - Panneau de lancement éditorial gauche élevé ({@code drawElevatedCard} + {@code drawTopHighlight}) :
 *   marque MASH CLIENT centrée avec badge version, CTA primaire Multiplayer contrasté WCAG AA/AAA,
 *   Singleplayer, accès direct Hypixel ({@code mc.hypixel.net}) et reconnexion rapide au dernier serveur.
 * - Dock utilitaire inférieur centré à espacements réguliers 8/12px : Options, Resource Packs, Language,
 *   Mods, MashClient (Modules + RShift), Theme Switcher interactif (popover élevé + navigation clavier) et Quit.
 * - Pilule d'identité compte haut-gauche purement informative (tête réelle du skin Minecraft visage + chapeau,
 *   statut réel, bordure hairline, zéro faux hover).
 */
public class GuiPureMainMenu extends GuiScreen {

    private static boolean bypassOnce = false;

    private static final int ACT_MULTI = 1;
    private static final int ACT_SOLO = 2;
    private static final int ACT_HYPIXEL = 3;
    private static final int ACT_LAST_SERVER = 4;
    private static final int ACT_OPTIONS = 5;
    private static final int ACT_RESOURCE_PACKS = 6;
    private static final int ACT_LANGUAGE = 7;
    private static final int ACT_MODS = 8;
    private static final int ACT_MODULES = 9;
    private static final int ACT_THEME = 10;
    private static final int ACT_QUIT = 11;
    private static final int ACT_BH_SOUND = 12;
    private static final int ACT_SOUND = 13;
    private static final int ACT_COUNT = 14;

    private static final int[] NAV_BASE_ACTIONS = {
            ACT_MULTI, ACT_SOLO, ACT_HYPIXEL,
            ACT_OPTIONS, ACT_RESOURCE_PACKS, ACT_LANGUAGE, ACT_MODS, ACT_MODULES, ACT_THEME, ACT_QUIT
    };
    private static final int[] NAV_WITH_LAST_SRV_ACTIONS = {
            ACT_MULTI, ACT_SOLO, ACT_HYPIXEL, ACT_LAST_SERVER,
            ACT_OPTIONS, ACT_RESOURCE_PACKS, ACT_LANGUAGE, ACT_MODS, ACT_MODULES, ACT_THEME, ACT_QUIT
    };
    private static final int[] DOCK_ROW_ACTIONS = {
            ACT_OPTIONS, ACT_RESOURCE_PACKS, ACT_LANGUAGE, ACT_MODS, ACT_MODULES, ACT_THEME, ACT_QUIT
    };

    private static final String VERSION_BADGE = "v" + PureFPSMod.VERSION;
    private static final String META_GL = "1.8.9";
    private static final String META_VK = "1.8.9 \u00B7 VULKAN";
    private static final String HYPIXEL_HOST = "mc.hypixel.net";

    // Géométrie du panneau de lancement éditorial gauche
    private static final float CARD_W = 296.0F;
    private static final float CARD_PAD_X = 20.0F;
    private static final float CARD_PAD_TOP = 20.0F;
    private static final float CARD_PAD_BOT = 18.0F;
    private static final float STACK_W = CARD_W - CARD_PAD_X * 2.0F;
    private static final float HEADER_BLOCK_H = 92.0F;
    private static final float MULTI_H = 40.0F;
    private static final float BTN_H = 34.0F;
    private static final float LAST_SRV_H = 30.0F;
    private static final float PRIMARY_GAP = 10.0F;
    private static final float SECONDARY_GAP = 8.0F;

    // Cache statique de résolution asynchrone du skin Minecraft du joueur connecté (1 résolution par session/UUID)
    private static final Object SKIN_CACHE_LOCK = new Object();
    private static volatile String cachedSkinSessionKey = null;
    private static volatile ResourceLocation cachedSkinLocation = null;
    private static volatile ResourceLocation cachedDefaultSkinLocation = null;

    // Barre supérieure (pilule compte statique avec tête du skin + contrôles audio)
    private static final float TOP_Y = 18.0F;
    private static final float TOP_MARGIN_X = 20.0F;
    private static final float TOP_BAR_H = 30.0F;
    private static final float TOP_ICON_SZ = 30.0F;
    private static final float TOP_GAP = 8.0F;
    private static final float AVATAR_FRAME_SZ = 22.0F;
    private static final float AVATAR_FRAME_R = 4.0F;
    private static final float AVATAR_FACE_SZ = 18.0F;
    private static final float AVATAR_HAT_EXPAND = 0.5F; // +0.5px par côté = +1px total (19x19 superposé)

    // Dock utilitaire inférieur centré
    private static final float DOCK_MARGIN_BOT = 18.0F;
    private static final float DOCK_H = 40.0F;
    private static final float DOCK_BTN_H = 28.0F;
    private static final float DOCK_PAD_X = 8.0F;
    private static final float DOCK_PAD_Y = 6.0F;
    private static final float DOCK_BTN_GAP = 8.0F;
    private static final float DOCK_COMPACT_GAP = 5.0F;
    private static final float DOCK_DIV_MARGIN = 10.0F;

    // Popover de sélection des 6 thèmes
    private static final float POPOVER_W = 184.0F;
    private static final float POPOVER_ROW_H = 28.0F;
    private static final float POPOVER_PAD = 6.0F;

    // Infobulle premier plan
    private static final float TOOLTIP_MARGIN = 10.0F;
    private static final float TOOLTIP_H = 24.0F;

    private float lastUiAlpha = 1.0F;
    private long lastFrameNs = 0L;
    private int lastHoveredAction = -1;
    private int pressedAction = -1;
    private int keyboardFocusAction = -1;
    private boolean themePopoverOpen = false;
    private int popoverKeyboardIdx = -1;
    private float lastMouseDesktopX = Float.NaN;
    private float lastMouseDesktopY = Float.NaN;

    // États d'animation 0 allocation par frame
    private final float[] actionHoverAnim = new float[ACT_COUNT];
    private final float[] actionPressAnim = new float[ACT_COUNT];
    private final float[] popoverRowHoverAnim = new float[UiThemePalette.ALL.length];

    // Caches texte et texture skin 0 allocation par frame
    private String cachedSessionRaw = null;
    private String cachedSessionPlayerId = null;
    private String cachedSessionTrimmed = "Player";
    private ResourceLocation cachedBoundSkinLoc = null;
    private int cachedBoundSkinTexId = -1;
    private double cachedBoundSkinTexHeight = 64.0D;
    private int cachedBoundSkinOrigMinFilter = GL11.GL_NEAREST;
    private int cachedBoundSkinOrigMagFilter = GL11.GL_NEAREST;
    private int skinTexProbeRemaining = 0;
    private String cachedLastSrvRaw = null;
    private boolean cachedLastSrvEn = false;
    private String cachedLastSrvTrimmed = null;
    private int cachedMenuKeyCode = Integer.MIN_VALUE;
    private String cachedMenuKeyLabel = "RShift";
    private String cachedMenuKeyTrimmed = "RShift";
    private String cachedThemeHintId = null;
    private boolean cachedThemeHintEn = false;
    private String cachedThemeHintText = null;
    private String cachedThemeLabelId = null;
    private float cachedThemeLabelMaxW = -1.0F;
    private String cachedThemeLabelTrimmed = "";

    // Géométrie partagée (recalculée par updateLayout pour rendu + hit-testing sans dérive)
    private float cardX;
    private float cardY;
    private float cardH;
    private float stackX;
    private float multiY;
    private float soloY;
    private float hypY;
    private float lastSrvY;

    private float acctX;
    private float acctW;
    private float bhSoundX;
    private float soundX;

    private boolean dockCompact;
    private float dockX;
    private float dockY;
    private float dockW;
    private float dockBtnY;
    private float dockOptX;
    private float dockOptW;
    private float dockPacksX;
    private float dockPacksW;
    private float dockLangX;
    private float dockLangW;
    private float dockModsX;
    private float dockModsW;
    private float dockClientX;
    private float dockClientW;
    private float dockKeycapW;
    private float dockDiv1X;
    private float dockThemeX;
    private float dockThemeW;
    private float dockDiv2X;
    private float dockQuitX;
    private float dockQuitW;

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

    private static int findThemeIndex(UiThemePalette target) {
        UiThemePalette[] all = UiThemePalette.ALL;
        for (int i = 0; i < all.length; i++) {
            if (all[i] == target) {
                return i;
            }
        }
        return 0;
    }

    @Override
    public void initGui() {
        this.buttonList.clear();
        this.lastFrameNs = 0L;
        this.lastHoveredAction = -1;
        this.pressedAction = -1;
        this.keyboardFocusAction = -1;
        this.themePopoverOpen = false;
        this.popoverKeyboardIdx = -1;
        this.lastMouseDesktopX = Float.NaN;
        this.lastMouseDesktopY = Float.NaN;
        this.cachedBoundSkinLoc = null;
        this.cachedBoundSkinTexId = -1;
        this.cachedBoundSkinTexHeight = 64.0D;
        this.cachedBoundSkinOrigMinFilter = GL11.GL_NEAREST;
        this.cachedBoundSkinOrigMagFilter = GL11.GL_NEAREST;
        this.skinTexProbeRemaining = 0;
        Arrays.fill(this.actionHoverAnim, 0.0F);
        Arrays.fill(this.actionPressAnim, 0.0F);
        Arrays.fill(this.popoverRowHoverAnim, 0.0F);
        ensurePlayerSkinRequested();
        MashModules.ensureRegistered();
        MashAudioEngine.ensurePrewarmed();
        if (Display.isCreated()) {
            Display.setTitle(VulkanBackendHelper.getWindowTitle(PureFPSMod.VERSION));
        }
    }

    @Override
    public void onGuiClosed() {
        this.themePopoverOpen = false;
        this.popoverKeyboardIdx = -1;
        this.pressedAction = -1;
        this.lastHoveredAction = -1;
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

        long nowNs = System.nanoTime();
        float dt = (this.lastFrameNs == 0L)
                ? 0.016F
                : NanoUiRenderer.clamp((float) ((nowNs - this.lastFrameNs) * 1.0E-9D), 0.0F, 0.05F);
        this.lastFrameNs = nowNs;

        UiThemePalette theme = UiThemePalette.current();
        boolean en = PureFPSConfig.isEnglish();
        boolean showLastSrv = hasLastServer();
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
            if (this.themePopoverOpen) {
                this.popoverKeyboardIdx = -1;
            }
        }

        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        updateLayout(dw, dh, smallF, theme, en, showLastSrv);

        int hoveredAction = -1;
        int hoveredPopoverRow = -1;
        if (interactive) {
            if (this.themePopoverOpen) {
                int popHit = hitTestThemePopoverRow(dw, dh, mx, my);
                hoveredPopoverRow = (popHit >= 100) ? (popHit - 100) : -1;
                if (popHit != this.lastHoveredAction) {
                    if (popHit > 0) {
                        MashAudioEngine.playHover();
                    }
                    this.lastHoveredAction = popHit;
                }
            } else {
                hoveredAction = hitTestDesktopAction(dw, dh, mx, my);
                if (hoveredAction != this.lastHoveredAction) {
                    if (hoveredAction > 0) {
                        MashAudioEngine.playHover();
                    }
                    this.lastHoveredAction = hoveredAction;
                }
            }
        }

        stepAnimations(dt, hoveredAction, hoveredPopoverRow, interactive);

        NanoUiRenderer.beginDesktopViewport(this.mc);
        try {
            renderMainMenu(dw, dh, mx, my, interactive, uiAlpha, theme, en, showLastSrv, hoveredAction, hoveredPopoverRow);
        } finally {
            NanoUiRenderer.endDesktopViewport();
        }

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        super.drawScreen(mouseX, mouseY, partialTicks);
    }

    private void stepAnimations(float dt, int hoveredAction, int hoveredPopoverRow, boolean interactive) {
        float hoverIn = 1.0F - (float) Math.exp(-dt * 18.0F);
        float hoverOut = 1.0F - (float) Math.exp(-dt * 13.5F);
        float pressOut = 1.0F - (float) Math.exp(-dt * 16.0F);

        for (int i = 1; i < ACT_COUNT; i++) {
            boolean hot = interactive && !this.themePopoverOpen
                    && (hoveredAction == i || this.keyboardFocusAction == i);
            if (i == ACT_THEME && this.themePopoverOpen) {
                hot = true;
            }
            float target = hot ? 1.0F : 0.0F;
            float rate = hot ? hoverIn : hoverOut;
            this.actionHoverAnim[i] += (target - this.actionHoverAnim[i]) * rate;
            if (this.actionHoverAnim[i] < 0.002F) {
                this.actionHoverAnim[i] = 0.0F;
            } else if (this.actionHoverAnim[i] > 0.998F) {
                this.actionHoverAnim[i] = 1.0F;
            }

            float pTarget = (this.pressedAction == i) ? 1.0F : 0.0F;
            this.actionPressAnim[i] += (pTarget - this.actionPressAnim[i]) * pressOut;
            if (this.actionPressAnim[i] < 0.002F) {
                this.actionPressAnim[i] = 0.0F;
            }
        }

        int nThemes = UiThemePalette.ALL.length;
        for (int i = 0; i < nThemes; i++) {
            boolean hot = this.themePopoverOpen && (hoveredPopoverRow == i || this.popoverKeyboardIdx == i);
            float target = hot ? 1.0F : 0.0F;
            float rate = hot ? hoverIn : hoverOut;
            this.popoverRowHoverAnim[i] += (target - this.popoverRowHoverAnim[i]) * rate;
            if (this.popoverRowHoverAnim[i] < 0.002F) {
                this.popoverRowHoverAnim[i] = 0.0F;
            } else if (this.popoverRowHoverAnim[i] > 0.998F) {
                this.popoverRowHoverAnim[i] = 1.0F;
            }
        }
    }

    private String getSessionNameRaw() {
        if (this.mc != null && this.mc.getSession() != null) {
            String user = this.mc.getSession().getUsername();
            if (user != null) {
                String trimmed = user.trim();
                if (!trimmed.isEmpty()) {
                    return trimmed;
                }
            }
        }
        return "Player";
    }

    private boolean isSessionAuthenticated() {
        if (this.mc == null) {
            return false;
        }
        Session s = this.mc.getSession();
        if (s == null) {
            return false;
        }
        String token = s.getToken();
        if (token == null) {
            return false;
        }
        String trimmed = token.trim();
        return !trimmed.isEmpty() && !"0".equals(trimmed);
    }

    private String getSessionPlayerIdRaw() {
        if (this.mc != null && this.mc.getSession() != null) {
            String id = this.mc.getSession().getPlayerID();
            if (id != null) {
                return id;
            }
        }
        return "";
    }

    private void syncSessionCache(SmoothFontRenderer smallF) {
        String raw = getSessionNameRaw();
        String playerId = getSessionPlayerIdRaw();
        boolean sessionChanged = !raw.equals(this.cachedSessionRaw)
                || !playerId.equals(this.cachedSessionPlayerId);
        if (sessionChanged) {
            this.cachedSessionRaw = raw;
            this.cachedSessionPlayerId = playerId;
            this.cachedSessionTrimmed = smallF.trimToWidthEllipsis(raw, 132.0F);
            ensurePlayerSkinRequested();
        } else if (cachedSkinSessionKey == null) {
            ensurePlayerSkinRequested();
        }
    }

    private void ensurePlayerSkinRequested() {
        if (this.mc == null) {
            return;
        }
        Session session = this.mc.getSession();
        String username = getSessionNameRaw();
        GameProfile sourceProfile = null;
        if (session != null) {
            try {
                sourceProfile = session.getProfile();
            } catch (Exception | LinkageError ignored) {
            }
        }
        UUID profileUuid = (sourceProfile != null && sourceProfile.getId() != null)
                ? sourceProfile.getId()
                : EntityPlayer.getUUID(new GameProfile(null, username));
        String profileName = (sourceProfile != null && sourceProfile.getName() != null && !sourceProfile.getName().isEmpty())
                ? sourceProfile.getName()
                : username;
        ResourceLocation defaultSkin = (profileUuid != null)
                ? DefaultPlayerSkin.getDefaultSkin(profileUuid)
                : DefaultPlayerSkin.getDefaultSkinLegacy();
        String sessionKey = (profileUuid != null ? profileUuid.toString() : "offline") + "|" + profileName;

        if (sessionKey.equals(cachedSkinSessionKey)) {
            if (cachedDefaultSkinLocation == null) {
                cachedDefaultSkinLocation = defaultSkin;
            }
            return;
        }

        final GameProfile profileCopy = new GameProfile(profileUuid, profileName);
        if (sourceProfile != null && sourceProfile.getProperties() != null && !sourceProfile.getProperties().isEmpty()) {
            profileCopy.getProperties().putAll(sourceProfile.getProperties());
        }

        synchronized (SKIN_CACHE_LOCK) {
            if (sessionKey.equals(cachedSkinSessionKey)) {
                return;
            }
            cachedSkinSessionKey = sessionKey;
            cachedSkinLocation = null;
            cachedDefaultSkinLocation = defaultSkin;
            startAsyncSkinResolution(this.mc, sessionKey, profileCopy);
        }
    }

    private static void startAsyncSkinResolution(
            final Minecraft client,
            final String expectedKey,
            final GameProfile profileCopy
    ) {
        if (client == null || profileCopy == null) {
            return;
        }
        Thread resolver = new Thread(new Runnable() {
            @Override
            public void run() {
                GameProfile resolved = profileCopy;
                try {
                    MinecraftSessionService sessionService = client.getSessionService();
                    if (sessionService != null && profileCopy.getId() != null) {
                        GameProfile filled = sessionService.fillProfileProperties(profileCopy, false);
                        if (filled != null) {
                            resolved = filled;
                        }
                    }
                } catch (Exception | LinkageError ignored) {
                    // Hors-ligne ou service Mojang indisponible : repli silencieux sur DefaultPlayerSkin
                }

                if (!expectedKey.equals(cachedSkinSessionKey)) {
                    return;
                }

                final GameProfile finalProfile = resolved;
                try {
                    client.addScheduledTask(new Runnable() {
                        @Override
                        public void run() {
                            if (!expectedKey.equals(cachedSkinSessionKey)) {
                                return;
                            }
                            SkinManager skinManager = client.getSkinManager();
                            if (skinManager == null) {
                                return;
                            }
                            try {
                                skinManager.loadProfileTextures(
                                        finalProfile,
                                        new SkinManager.SkinAvailableCallback() {
                                            @Override
                                            public void skinAvailable(
                                                    MinecraftProfileTexture.Type typeIn,
                                                    ResourceLocation location,
                                                    MinecraftProfileTexture profileTexture
                                            ) {
                                                if (typeIn == MinecraftProfileTexture.Type.SKIN
                                                        && location != null
                                                        && expectedKey.equals(cachedSkinSessionKey)) {
                                                    cachedSkinLocation = location;
                                                }
                                            }
                                        },
                                        false
                                );
                            } catch (Exception | LinkageError ignored) {
                            }
                        }
                    });
                } catch (Exception | LinkageError ignored) {
                }
            }
        }, "MashClient-MainMenuSkin");
        resolver.setDaemon(true);
        resolver.setPriority(Thread.MIN_PRIORITY + 1);
        resolver.start();
    }

    private static ResourceLocation resolveCurrentSkinLocation() {
        ResourceLocation resolved = cachedSkinLocation;
        if (resolved != null) {
            return resolved;
        }
        ResourceLocation fallback = cachedDefaultSkinLocation;
        return fallback != null ? fallback : DefaultPlayerSkin.getDefaultSkinLegacy();
    }

    private void drawPlayerSkinHead(float faceX, float faceY, float faceSize, float hatExpand, float uiAlpha) {
        if (this.mc == null || this.mc.getTextureManager() == null || faceSize <= 0.0F) {
            return;
        }
        float alpha = NanoUiRenderer.clamp01(uiAlpha);
        if (alpha <= 0.004F) {
            return;
        }

        ResourceLocation skinLocation = resolveCurrentSkinLocation();
        TextureManager textureManager = this.mc.getTextureManager();

        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.disableLighting();
        GlStateManager.disableDepth();
        GlStateManager.disableCull();
        GlStateManager.enableTexture2D();
        GlStateManager.enableBlend();
        GlStateManager.disableAlpha();
        GlStateManager.tryBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
        );
        GlStateManager.color(1.0F, 1.0F, 1.0F, alpha);

        int restoreMinFilter = 0;
        int restoreMagFilter = 0;
        boolean began = false;
        try {
            textureManager.bindTexture(skinLocation);

            ITextureObject texObj = textureManager.getTexture(skinLocation);
            int texId = texObj != null ? texObj.getGlTextureId() : -1;
            boolean locChanged = (skinLocation != this.cachedBoundSkinLoc)
                    && (this.cachedBoundSkinLoc == null || !skinLocation.equals(this.cachedBoundSkinLoc));
            if (locChanged || texId != this.cachedBoundSkinTexId) {
                this.cachedBoundSkinLoc = skinLocation;
                this.cachedBoundSkinTexId = texId;
                // Re-sonde 1 frame supplémentaire pour ThreadDownloadImageData si upload GPU différé
                this.skinTexProbeRemaining = (texObj instanceof ThreadDownloadImageData) ? 2 : 1;
            }

            if (this.skinTexProbeRemaining > 0) {
                this.skinTexProbeRemaining--;
                int minF = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER);
                int magF = GL11.glGetTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER);
                this.cachedBoundSkinOrigMinFilter = (minF != 0) ? minF : GL11.GL_NEAREST;
                this.cachedBoundSkinOrigMagFilter = (magF != 0) ? magF : GL11.GL_NEAREST;

                int texW = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_WIDTH);
                int texH = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_HEIGHT);
                this.cachedBoundSkinTexHeight = (texW > 0 && texH > 0 && texW >= texH * 2) ? 32.0D : 64.0D;
            }

            if (this.cachedBoundSkinOrigMinFilter != GL11.GL_NEAREST) {
                restoreMinFilter = this.cachedBoundSkinOrigMinFilter;
            }
            if (this.cachedBoundSkinOrigMagFilter != GL11.GL_NEAREST) {
                restoreMagFilter = this.cachedBoundSkinOrigMagFilter;
            }

            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

            double texH = this.cachedBoundSkinTexHeight;
            double faceU0 = 8.0D / 64.0D;
            double faceU1 = 16.0D / 64.0D;
            double headV0 = 8.0D / texH;
            double headV1 = 16.0D / texH;
            double hatU0 = 40.0D / 64.0D;
            double hatU1 = 48.0D / 64.0D;

            double fx0 = faceX;
            double fy0 = faceY;
            double fx1 = faceX + faceSize;
            double fy1 = faceY + faceSize;

            double hx0 = faceX - hatExpand;
            double hy0 = faceY - hatExpand;
            double hx1 = faceX + faceSize + hatExpand;
            double hy1 = faceY + faceSize + hatExpand;

            Tessellator tess = Tessellator.getInstance();
            WorldRenderer wr = tess.getWorldRenderer();
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            began = true;
            // 1. Couche visage : UV (8, 8) -> (16, 16)
            wr.pos(fx0, fy1, 0.0D).tex(faceU0, headV1).endVertex();
            wr.pos(fx1, fy1, 0.0D).tex(faceU1, headV1).endVertex();
            wr.pos(fx1, fy0, 0.0D).tex(faceU1, headV0).endVertex();
            wr.pos(fx0, fy0, 0.0D).tex(faceU0, headV0).endVertex();
            // 2. Couche chapeau/hat : UV (40, 8) -> (48, 16) légèrement agrandie (+1px)
            wr.pos(hx0, hy1, 0.0D).tex(hatU0, headV1).endVertex();
            wr.pos(hx1, hy1, 0.0D).tex(hatU1, headV1).endVertex();
            wr.pos(hx1, hy0, 0.0D).tex(hatU1, headV0).endVertex();
            wr.pos(hx0, hy0, 0.0D).tex(hatU0, headV0).endVertex();
            tess.draw();
            began = false;
        } finally {
            if (began) {
                try {
                    Tessellator.getInstance().getWorldRenderer().finishDrawing();
                } catch (Exception ignored) {
                }
            }
            if (restoreMinFilter != 0) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, restoreMinFilter);
            }
            if (restoreMagFilter != 0) {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, restoreMagFilter);
            }
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.enableAlpha();
            GlStateManager.enableCull();
        }
    }

    private String resolveMenuKeyLabel(SmoothFontRenderer smallF) {
        int keyCode = ClientEventBridge.MENU_KEY.getKeyCode();
        if (keyCode != this.cachedMenuKeyCode) {
            this.cachedMenuKeyCode = keyCode;
            if (keyCode == Keyboard.KEY_RSHIFT) {
                this.cachedMenuKeyLabel = "RShift";
            } else {
                String name = GameSettings.getKeyDisplayString(keyCode);
                this.cachedMenuKeyLabel = (name != null && !name.isEmpty()) ? name : "RShift";
            }
            this.cachedMenuKeyTrimmed = smallF.trimToWidth(this.cachedMenuKeyLabel, 46.0F);
        }
        return this.cachedMenuKeyTrimmed;
    }

    private static float computeCardHeight(boolean showLastSrv) {
        float content = HEADER_BLOCK_H
                + MULTI_H + PRIMARY_GAP
                + BTN_H + SECONDARY_GAP
                + BTN_H
                + (showLastSrv ? (SECONDARY_GAP + LAST_SRV_H) : 0.0F);
        return CARD_PAD_TOP + content + CARD_PAD_BOT;
    }

    private void updateLayout(
            float dw,
            float dh,
            SmoothFontRenderer smallF,
            UiThemePalette theme,
            boolean en,
            boolean showLastSrv
    ) {
        // 1. Barre supérieure : pilule identité compte (gauche, statique) + audio (droite)
        syncSessionCache(smallF);
        boolean online = isSessionAuthenticated();
        String statusLabel = online ? (en ? "Online" : "En ligne") : (en ? "Offline" : "Hors-ligne");
        float userW = smallF.getStringWidth(this.cachedSessionTrimmed);
        float statusW = smallF.getStringWidth(statusLabel);
        this.soundX = dw - TOP_MARGIN_X - TOP_ICON_SZ;
        this.bhSoundX = this.soundX - TOP_GAP - TOP_ICON_SZ;
        this.acctX = TOP_MARGIN_X;
        float maxAcctW = Math.max(120.0F, this.bhSoundX - this.acctX - 16.0F);
        this.acctW = Math.min(maxAcctW, 34.0F + userW + 17.0F + statusW + 12.0F);

        // 2. Dock utilitaire inférieur (espacements 8/12px, mode compact automatique sur fenêtres très étroites)
        String keyLabel = resolveMenuKeyLabel(smallF);
        float keyTextW = smallF.getStringWidth(keyLabel);
        float fullKeycapW = NanoUiRenderer.clamp(keyTextW + 12.0F, 36.0F, 56.0F);

        String optText = "Options";
        String packsFull = en ? "Resource Packs" : "Packs";
        String langFull = en ? "Language" : "Langue";
        String modsText = "Mods";
        String clientText = "MashClient";
        String quitFull = en ? "Quit" : "Quitter";

        float fullOptW = smallF.getStringWidth(optText) + 35.0F;
        float fullPacksW = smallF.getStringWidth(packsFull) + 35.0F;
        float fullLangW = smallF.getStringWidth(langFull) + 35.0F;
        float fullModsW = smallF.getStringWidth(modsText) + 35.0F;
        float fullClientW = smallF.getStringWidth(clientText) + 34.0F + fullKeycapW + 6.0F;
        float fullThemeW = NanoUiRenderer.clamp(smallF.getStringWidth(theme.displayName) + 46.0F, 102.0F, 148.0F);
        float fullQuitW = smallF.getStringWidth(quitFull) + 33.0F;

        float fullDockW = DOCK_PAD_X * 2.0F
                + fullOptW + DOCK_BTN_GAP + fullPacksW + DOCK_BTN_GAP + fullLangW
                + DOCK_BTN_GAP + fullModsW + DOCK_BTN_GAP + fullClientW
                + DOCK_DIV_MARGIN * 2.0F + 1.0F
                + fullThemeW
                + DOCK_DIV_MARGIN * 2.0F + 1.0F
                + fullQuitW;

        boolean compact = fullDockW > (dw - 36.0F);
        this.dockCompact = compact;
        float gap = compact ? DOCK_COMPACT_GAP : DOCK_BTN_GAP;
        float divPad = compact ? 6.0F : DOCK_DIV_MARGIN;

        if (compact) {
            this.dockKeycapW = 0.0F;
            this.dockOptW = smallF.getStringWidth(optText) + 28.0F;
            this.dockPacksW = smallF.getStringWidth("Packs") + 28.0F;
            this.dockLangW = smallF.getStringWidth(en ? "EN" : "FR") + 28.0F;
            this.dockModsW = smallF.getStringWidth(modsText) + 28.0F;
            this.dockClientW = smallF.getStringWidth("Client") + 28.0F;
            this.dockThemeW = NanoUiRenderer.clamp(smallF.getStringWidth(theme.displayName) + 36.0F, 82.0F, 114.0F);
            this.dockQuitW = DOCK_BTN_H;
        } else {
            this.dockKeycapW = fullKeycapW;
            this.dockOptW = fullOptW;
            this.dockPacksW = fullPacksW;
            this.dockLangW = fullLangW;
            this.dockModsW = fullModsW;
            this.dockClientW = fullClientW;
            this.dockThemeW = fullThemeW;
            this.dockQuitW = fullQuitW;
        }

        this.dockW = DOCK_PAD_X * 2.0F
                + this.dockOptW + gap + this.dockPacksW + gap + this.dockLangW
                + gap + this.dockModsW + gap + this.dockClientW
                + divPad * 2.0F + 1.0F
                + this.dockThemeW
                + divPad * 2.0F + 1.0F
                + this.dockQuitW;

        this.dockX = Math.max(12.0F, (dw - this.dockW) * 0.5F);
        this.dockY = Math.max(TOP_Y + TOP_BAR_H + 16.0F, dh - DOCK_MARGIN_BOT - DOCK_H);
        this.dockBtnY = this.dockY + DOCK_PAD_Y;

        float cursorX = this.dockX + DOCK_PAD_X;
        this.dockOptX = cursorX;
        cursorX += this.dockOptW + gap;
        this.dockPacksX = cursorX;
        cursorX += this.dockPacksW + gap;
        this.dockLangX = cursorX;
        cursorX += this.dockLangW + gap;
        this.dockModsX = cursorX;
        cursorX += this.dockModsW + gap;
        this.dockClientX = cursorX;
        cursorX += this.dockClientW + divPad;
        this.dockDiv1X = cursorX;
        cursorX += 1.0F + divPad;
        this.dockThemeX = cursorX;
        cursorX += this.dockThemeW + divPad;
        this.dockDiv2X = cursorX;
        cursorX += 1.0F + divPad;
        this.dockQuitX = cursorX;

        // 3. Panneau de lancement éditorial gauche (laisser le Trou Noir respirer à droite, zéro chevauchement dock)
        this.cardH = computeCardHeight(showLastSrv);
        this.cardX = NanoUiRenderer.clamp(dw * 0.055F, 36.0F, 92.0F);
        float topSafe = TOP_Y + TOP_BAR_H + 18.0F;
        float botSafe = Math.max(topSafe, this.dockY - this.cardH - 18.0F);
        float idealCardY = (topSafe + (this.dockY - 18.0F) - this.cardH) * 0.5F;
        this.cardY = NanoUiRenderer.clamp(idealCardY, topSafe, botSafe);
        this.stackX = this.cardX + CARD_PAD_X;
        this.multiY = this.cardY + CARD_PAD_TOP + HEADER_BLOCK_H;
        this.soloY = this.multiY + MULTI_H + PRIMARY_GAP;
        this.hypY = this.soloY + BTN_H + SECONDARY_GAP;
        this.lastSrvY = this.hypY + BTN_H + SECONDARY_GAP;
    }

    private float getThemePopoverX(float dw) {
        float ideal = this.dockThemeX + this.dockThemeW * 0.5F - POPOVER_W * 0.5F;
        return NanoUiRenderer.clamp(ideal, 14.0F, Math.max(14.0F, dw - POPOVER_W - 14.0F));
    }

    private float getThemePopoverH() {
        return POPOVER_PAD * 2.0F + UiThemePalette.ALL.length * POPOVER_ROW_H;
    }

    private float getThemePopoverY(float dh) {
        float popH = getThemePopoverH();
        float aboveDock = this.dockY - popH - 8.0F;
        return NanoUiRenderer.clamp(aboveDock, 14.0F, Math.max(14.0F, dh - popH - 14.0F));
    }

    private int hitTestThemePopoverRow(float dw, float dh, float mx, float my) {
        float popX = getThemePopoverX(dw);
        float popY = getThemePopoverY(dh);
        UiThemePalette[] all = UiThemePalette.ALL;
        for (int i = 0; i < all.length; i++) {
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            if (NanoUiRenderer.inside(mx, my, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H - 2.0F)) {
                return 100 + i;
            }
        }
        return -1;
    }

    private void renderMainMenu(
            float dw,
            float dh,
            float mx,
            float my,
            boolean interactive,
            float uiAlpha,
            UiThemePalette theme,
            boolean en,
            boolean showLastSrv,
            int hoveredAction,
            int hoveredPopoverRow
    ) {
        SmoothFontRenderer headerF = SmoothFontRenderer.uiHeader();
        SmoothFontRenderer bodyF = SmoothFontRenderer.uiBody();
        SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
        SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();

        boolean vulkanMode = VulkanBackendHelper.isVulkanActive();
        boolean online = isSessionAuthenticated();
        String statusLabel = online ? (en ? "Online" : "En ligne") : (en ? "Offline" : "Hors-ligne");
        int kFocus = (interactive && !this.themePopoverOpen) ? this.keyboardFocusAction : -1;

        float multiHovT = this.actionHoverAnim[ACT_MULTI];
        float multiPrsT = this.actionPressAnim[ACT_MULTI];
        float soloHovT = this.actionHoverAnim[ACT_SOLO];
        float soloPrsT = this.actionPressAnim[ACT_SOLO];
        float hypHovT = this.actionHoverAnim[ACT_HYPIXEL];
        float hypPrsT = this.actionPressAnim[ACT_HYPIXEL];
        float lastHovT = this.actionHoverAnim[ACT_LAST_SERVER];
        float lastPrsT = this.actionPressAnim[ACT_LAST_SERVER];

        float optHovT = this.actionHoverAnim[ACT_OPTIONS];
        float optPrsT = this.actionPressAnim[ACT_OPTIONS];
        float packsHovT = this.actionHoverAnim[ACT_RESOURCE_PACKS];
        float packsPrsT = this.actionPressAnim[ACT_RESOURCE_PACKS];
        float langHovT = this.actionHoverAnim[ACT_LANGUAGE];
        float langPrsT = this.actionPressAnim[ACT_LANGUAGE];
        float modsHovT = this.actionHoverAnim[ACT_MODS];
        float modsPrsT = this.actionPressAnim[ACT_MODS];
        float clientHovT = this.actionHoverAnim[ACT_MODULES];
        float clientPrsT = this.actionPressAnim[ACT_MODULES];
        float themeHovT = this.actionHoverAnim[ACT_THEME];
        float themePrsT = this.actionPressAnim[ACT_THEME];
        float quitHovT = this.actionHoverAnim[ACT_QUIT];
        float quitPrsT = this.actionPressAnim[ACT_QUIT];
        float bhHovT = this.actionHoverAnim[ACT_BH_SOUND];
        float bhPrsT = this.actionPressAnim[ACT_BH_SOUND];
        float sfxHovT = this.actionHoverAnim[ACT_SOUND];
        float sfxPrsT = this.actionPressAnim[ACT_SOUND];

        // Pré-calculs d'alignement optique pour la marque et le CTA primaire
        float cardCenterX = this.cardX + CARD_W * 0.5F;
        float titleBoxY = this.cardY + CARD_PAD_TOP;
        float titleBoxH = 24.0F;
        float brandMarkSz = 15.0F;
        float brandGap = 8.0F;
        float brandTitleW = headerF.getStringWidth("MASH CLIENT");
        float brandTotalW = brandMarkSz + brandGap + brandTitleW;
        float brandStartX = cardCenterX - brandTotalW * 0.5F;

        float verPillH = 18.0F;
        float verPillY = titleBoxY + 30.0F;
        float verTextW = boldSmallF.getStringWidth(VERSION_BADGE);
        float verPillW = verTextW + 14.0F;
        String metaStr = vulkanMode ? META_VK : META_GL;
        float metaW = smallF.getStringWidth(metaStr);
        float metaRowGap = 8.0F;
        float metaTotalW = verPillW + metaRowGap + metaW;
        float verPillX = cardCenterX - metaTotalW * 0.5F;
        float metaTextX = verPillX + verPillW + metaRowGap;

        float subTextY = verPillY + verPillH + 7.0F;
        float dividerY = this.cardY + CARD_PAD_TOP + HEADER_BLOCK_H - 13.0F;

        String multiLabel = en ? "Multiplayer" : "Multijoueur";
        float multiLabelW = boldSmallF.getStringWidth(multiLabel);
        float playIconSz = 9.5F;
        float playGap = 7.0F;
        float multiPairW = playIconSz + playGap + multiLabelW;
        float multiPairStartX = this.stackX + (STACK_W - multiPairW) * 0.5F;

        NanoUiRenderer.beginBatch();

        // 1. Voile atmosphérique (scrimBackdrop) : garantit une lisibilité luxueuse en arctic_light
        //    sur le Trou Noir tout en préservant la silhouette du disque d'accrétion et la profondeur des thèmes sombres
        if (theme.light) {
            NanoUiRenderer.drawRoundedRect(
                    0.0F, 0.0F, dw, dh, 0.0F,
                    NanoUiRenderer.mulAlpha(theme.scrimBackdrop, uiAlpha),
                    0, 0.0F
            );
        } else {
            // Léger voile d'ancrage derrière le panneau gauche et la zone dock sans ternir le Trou Noir
            NanoUiRenderer.drawRoundedRect(
                    0.0F, 0.0F, dw, dh, 0.0F,
                    NanoUiRenderer.mulAlpha(theme.scrimBackdrop, uiAlpha * 0.22F),
                    0, 0.0F
            );
            NanoUiRenderer.drawRoundedGradient(
                    0.0F, dh - 118.0F, dw, 118.0F, 0.0F,
                    NanoUiRenderer.withAlpha(theme.scrimBackdrop, 0),
                    NanoUiRenderer.mulAlpha(theme.scrimBackdrop, uiAlpha * 0.55F),
                    0, 0.0F
            );
        }

        // Micro-grille 1px discrète (nette sur le voile givré en arctic_light comme sur les thèmes sombres)
        NanoUiRenderer.drawMicroGrid(
                0.0F, 0.0F, dw, dh, 38.0F,
                NanoUiRenderer.mulAlpha(theme.gridLine, uiAlpha * (theme.light ? 0.85F : 0.72F))
        );

        // 2. Pilule d'identité Compte haut-gauche — STRICTEMENT STATIQUE (non cliquable, zéro faux hover)
        NanoUiRenderer.drawSurfacePanel(
                this.acctX, TOP_Y, this.acctW, TOP_BAR_H, 8.0F,
                NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha * 0.94F),
                NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha * 0.94F),
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha),
                NanoUiRenderer.mulAlpha(theme.innerHighlight, uiAlpha),
                1.0F
        );
        float avatarFrameX = this.acctX + 4.0F;
        float avatarFrameY = TOP_Y + (TOP_BAR_H - AVATAR_FRAME_SZ) * 0.5F;
        float avatarFaceX = avatarFrameX + (AVATAR_FRAME_SZ - AVATAR_FACE_SZ) * 0.5F;
        float avatarFaceY = avatarFrameY + (AVATAR_FRAME_SZ - AVATAR_FACE_SZ) * 0.5F;
        // Fond mat du cadre avatar (la tête du skin + bordure arrondie + pastille statut sont dessinées juste après)
        NanoUiRenderer.drawRoundedRect(
                avatarFrameX, avatarFrameY, AVATAR_FRAME_SZ, AVATAR_FRAME_SZ, AVATAR_FRAME_R,
                NanoUiRenderer.mulAlpha(theme.pillBg, uiAlpha),
                0, 0.0F
        );
        float acctUserX = this.acctX + 34.0F;
        float acctDivX = acctUserX + smallF.getStringWidth(this.cachedSessionTrimmed) + 8.0F;
        NanoUiRenderer.drawHairlineDivider(
                acctDivX, TOP_Y + 9.0F, TOP_BAR_H - 18.0F, true,
                NanoUiRenderer.mulAlpha(theme.cardBorder, uiAlpha)
        );

        // 3. Contrôles Audio haut-droite (Trou Noir + Sons UI)
        boolean bhOn = PureFPSConfig.blackHoleMenuSound && PureFPSConfig.sfxEnabled;
        drawIconControl(this.bhSoundX, TOP_Y, TOP_ICON_SZ, bhHovT, bhPrsT, uiAlpha, theme);
        NanoUiRenderer.drawVortexIcon(
                this.bhSoundX + TOP_ICON_SZ * 0.5F,
                TOP_Y + TOP_ICON_SZ * 0.5F + bhPrsT * 0.6F,
                12.0F,
                PureFPSConfig.blackHoleMenuSound,
                NanoUiRenderer.mulAlpha(bhOn ? theme.textPrimary : theme.textMuted, uiAlpha)
        );

        drawIconControl(this.soundX, TOP_Y, TOP_ICON_SZ, sfxHovT, sfxPrsT, uiAlpha, theme);
        NanoUiRenderer.drawSoundIcon(
                this.soundX + TOP_ICON_SZ * 0.5F,
                TOP_Y + TOP_ICON_SZ * 0.5F + sfxPrsT * 0.6F,
                11.5F,
                PureFPSConfig.sfxEnabled,
                NanoUiRenderer.mulAlpha(PureFPSConfig.sfxEnabled ? theme.textPrimary : theme.textMuted, uiAlpha)
        );

        // 4. Panneau de lancement éditorial gauche élevé (ombre 2-couches + surface matte + hairline 1px + top highlight)
        NanoUiRenderer.drawElevatedCard(
                this.cardX, this.cardY, CARD_W, this.cardH, 12.0F,
                theme.shellBg, theme.shellBorder, theme.innerHighlight,
                theme, true, uiAlpha
        );

        // Marque MASH CLIENT + badge version centré
        NanoUiRenderer.drawBrandMark(
                brandStartX + brandMarkSz * 0.5F,
                titleBoxY + titleBoxH * 0.5F,
                brandMarkSz,
                NanoUiRenderer.mulAlpha(theme.accentFg, uiAlpha)
        );
        NanoUiRenderer.drawPillBadge(
                verPillX, verPillY, verPillW, verPillH,
                theme.accentSoft, theme.cardBorder, uiAlpha
        );
        NanoUiRenderer.drawHairlineDivider(
                this.stackX, dividerY, STACK_W, false,
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha)
        );

        // CTA Primaire : Multiplayer (contraste accent / textOnAccent WCAG AA/AAA + alignement optique icône+texte)
        int primaryHoverBg = NanoUiRenderer.lerpColor(
                theme.accent,
                theme.light ? theme.textSecondary : 0xFFFFFFFF,
                0.14F
        );
        int primaryBg = NanoUiRenderer.lerpColor(theme.accent, primaryHoverBg, multiHovT);
        if (multiPrsT > 0.01F) {
            primaryBg = NanoUiRenderer.lerpColor(primaryBg, theme.canvasBg, multiPrsT * 0.14F);
        }
        int primaryHi = NanoUiRenderer.mulAlpha(theme.light ? 0x38FFFFFF : 0x26FFFFFF, uiAlpha * (1.0F - multiPrsT * 0.5F));
        NanoUiRenderer.drawSurfacePanel(
                this.stackX, this.multiY, STACK_W, MULTI_H, 8.5F,
                NanoUiRenderer.mulAlpha(primaryBg, uiAlpha),
                NanoUiRenderer.mulAlpha(primaryBg, uiAlpha),
                0,
                primaryHi,
                0.0F
        );
        NanoUiRenderer.drawPlayIcon(
                multiPairStartX + playIconSz * 0.5F,
                this.multiY + MULTI_H * 0.5F + multiPrsT * 0.6F,
                playIconSz,
                NanoUiRenderer.mulAlpha(theme.textOnAccent, uiAlpha)
        );
        if (kFocus == ACT_MULTI) {
            NanoUiRenderer.drawFocusRing(this.stackX, this.multiY, STACK_W, MULTI_H, 8.5F, theme, uiAlpha);
        }

        // Action Secondaire 1 : Singleplayer
        drawAnimatedButton(this.stackX, this.soloY, STACK_W, BTN_H, 8.0F, soloHovT, soloPrsT, false, uiAlpha, theme);
        NanoUiRenderer.drawUserIcon(
                this.stackX + 18.0F,
                this.soloY + BTN_H * 0.5F + soloPrsT * 0.6F,
                10.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, soloHovT), uiAlpha)
        );
        if (kFocus == ACT_SOLO) {
            NanoUiRenderer.drawFocusRing(this.stackX, this.soloY, STACK_W, BTN_H, 8.0F, theme, uiAlpha);
        }

        // Action Secondaire 2 : Hypixel Quick Play (mc.hypixel.net)
        drawAnimatedButton(this.stackX, this.hypY, STACK_W, BTN_H, 8.0F, hypHovT, hypPrsT, true, uiAlpha, theme);
        NanoUiRenderer.drawBoltIcon(
                this.stackX + 18.0F,
                this.hypY + BTN_H * 0.5F + hypPrsT * 0.6F,
                10.5F,
                NanoUiRenderer.mulAlpha(theme.accentFg, uiAlpha)
        );
        if (kFocus == ACT_HYPIXEL) {
            NanoUiRenderer.drawFocusRing(this.stackX, this.hypY, STACK_W, BTN_H, 8.0F, theme, uiAlpha);
        }

        // Action Conditionnelle : Dernier serveur récent
        if (showLastSrv) {
            drawAnimatedButton(this.stackX, this.lastSrvY, STACK_W, LAST_SRV_H, 7.5F, lastHovT, lastPrsT, false, uiAlpha, theme);
            NanoUiRenderer.drawClockIcon(
                    this.stackX + 18.0F,
                    this.lastSrvY + LAST_SRV_H * 0.5F + lastPrsT * 0.6F,
                    10.0F,
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textMuted, theme.accentFg, lastHovT), uiAlpha)
            );
            if (kFocus == ACT_LAST_SERVER) {
                NanoUiRenderer.drawFocusRing(this.stackX, this.lastSrvY, STACK_W, LAST_SRV_H, 7.5F, theme, uiAlpha);
            }
        }

        // 5. Dock utilitaire inférieur centré (Options · Resource Packs · Language · Mods · MashClient | Theme | Quit)
        NanoUiRenderer.drawElevatedCard(
                this.dockX, this.dockY, this.dockW, DOCK_H, 10.0F,
                theme.shellBg, theme.shellBorder, theme.innerHighlight,
                theme, false, uiAlpha
        );

        // Options
        drawDockItem(this.dockOptX, this.dockBtnY, this.dockOptW, optHovT, optPrsT, false, false, uiAlpha, theme);
        NanoUiRenderer.drawSlidersIcon(
                this.dockOptX + 14.0F,
                this.dockBtnY + DOCK_BTN_H * 0.5F + optPrsT * 0.5F,
                10.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, optHovT), uiAlpha)
        );
        if (kFocus == ACT_OPTIONS) {
            NanoUiRenderer.drawFocusRing(this.dockOptX, this.dockBtnY, this.dockOptW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // Resource Packs
        drawDockItem(this.dockPacksX, this.dockBtnY, this.dockPacksW, packsHovT, packsPrsT, false, false, uiAlpha, theme);
        int packsIconCol = NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, packsHovT), uiAlpha);
        NanoUiRenderer.drawFolderIcon(
                this.dockPacksX + 14.0F,
                this.dockBtnY + DOCK_BTN_H * 0.5F + packsPrsT * 0.5F,
                11.0F,
                false,
                packsIconCol,
                packsIconCol,
                NanoUiRenderer.mulAlpha(theme.innerHighlight, uiAlpha)
        );
        if (kFocus == ACT_RESOURCE_PACKS) {
            NanoUiRenderer.drawFocusRing(this.dockPacksX, this.dockBtnY, this.dockPacksW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // Language
        drawDockItem(this.dockLangX, this.dockBtnY, this.dockLangW, langHovT, langPrsT, false, false, uiAlpha, theme);
        NanoUiRenderer.drawGlobeIcon(
                this.dockLangX + 14.0F,
                this.dockBtnY + DOCK_BTN_H * 0.5F + langPrsT * 0.5F,
                10.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, langHovT), uiAlpha)
        );
        if (kFocus == ACT_LANGUAGE) {
            NanoUiRenderer.drawFocusRing(this.dockLangX, this.dockBtnY, this.dockLangW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // Forge Mods
        drawDockItem(this.dockModsX, this.dockBtnY, this.dockModsW, modsHovT, modsPrsT, false, false, uiAlpha, theme);
        NanoUiRenderer.drawCpuIcon(
                this.dockModsX + 14.0F,
                this.dockBtnY + DOCK_BTN_H * 0.5F + modsPrsT * 0.5F,
                10.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, modsHovT), uiAlpha)
        );
        if (kFocus == ACT_MODS) {
            NanoUiRenderer.drawFocusRing(this.dockModsX, this.dockBtnY, this.dockModsW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // MashClient Settings / Modules (+ keycap RShift)
        drawDockItem(this.dockClientX, this.dockBtnY, this.dockClientW, clientHovT, clientPrsT, true, false, uiAlpha, theme);
        NanoUiRenderer.drawGridIcon(
                this.dockClientX + 14.0F,
                this.dockBtnY + DOCK_BTN_H * 0.5F + clientPrsT * 0.5F,
                10.0F,
                NanoUiRenderer.mulAlpha(theme.accentFg, uiAlpha)
        );
        if (!this.dockCompact && this.dockKeycapW > 0.0F) {
            float kcX = this.dockClientX + this.dockClientW - this.dockKeycapW - 6.0F;
            float kcY = this.dockBtnY + 5.0F;
            NanoUiRenderer.drawRoundedRect(
                    kcX, kcY, this.dockKeycapW, 18.0F, 4.5F,
                    NanoUiRenderer.mulAlpha(theme.pillBg, uiAlpha),
                    NanoUiRenderer.mulAlpha(theme.cardBorder, uiAlpha),
                    1.0F
            );
        }
        if (kFocus == ACT_MODULES) {
            NanoUiRenderer.drawFocusRing(this.dockClientX, this.dockBtnY, this.dockClientW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // Séparateur 1
        NanoUiRenderer.drawHairlineDivider(
                this.dockDiv1X, this.dockY + 10.0F, DOCK_H - 20.0F, true,
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha)
        );

        // Sélecteur de thème rapide (+ pastille chromatique + chevron bas)
        drawDockItem(this.dockThemeX, this.dockBtnY, this.dockThemeW, themeHovT, themePrsT, this.themePopoverOpen, false, uiAlpha, theme);
        float swatchCx = this.dockThemeX + 13.0F;
        float swatchCy = this.dockBtnY + DOCK_BTN_H * 0.5F + themePrsT * 0.5F;
        NanoUiRenderer.drawCircle(swatchCx, swatchCy, 4.3F, NanoUiRenderer.mulAlpha(theme.accent, uiAlpha));
        NanoUiRenderer.drawRing(swatchCx, swatchCy, 4.5F, 1.0F, NanoUiRenderer.mulAlpha(theme.cardBorderHover, uiAlpha));
        NanoUiRenderer.drawChevronDownIcon(
                this.dockThemeX + this.dockThemeW - 11.5F,
                swatchCy + 0.5F,
                8.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textMuted, theme.textPrimary, themeHovT), uiAlpha)
        );
        if (kFocus == ACT_THEME) {
            NanoUiRenderer.drawFocusRing(this.dockThemeX, this.dockBtnY, this.dockThemeW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        // Séparateur 2
        NanoUiRenderer.drawHairlineDivider(
                this.dockDiv2X, this.dockY + 10.0F, DOCK_H - 20.0F, true,
                NanoUiRenderer.mulAlpha(theme.shellBorder, uiAlpha)
        );

        // Quitter
        drawDockItem(this.dockQuitX, this.dockBtnY, this.dockQuitW, quitHovT, quitPrsT, false, true, uiAlpha, theme);
        float quitIconCx = this.dockCompact ? (this.dockQuitX + this.dockQuitW * 0.5F) : (this.dockQuitX + 13.5F);
        NanoUiRenderer.drawCloseIcon(
                quitIconCx,
                this.dockBtnY + DOCK_BTN_H * 0.5F + quitPrsT * 0.5F,
                9.5F,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.danger, quitHovT), uiAlpha)
        );
        if (kFocus == ACT_QUIT) {
            NanoUiRenderer.drawFocusRing(this.dockQuitX, this.dockBtnY, this.dockQuitW, DOCK_BTN_H, 6.5F, theme, uiAlpha);
        }

        NanoUiRenderer.endBatch();

        // === TÊTE RÉELLE DU SKIN MINECRAFT (18x18 visage + chapeau +1px GL_NEAREST + cadre arrondi) ===
        drawPlayerSkinHead(avatarFaceX, avatarFaceY, AVATAR_FACE_SZ, AVATAR_HAT_EXPAND, uiAlpha);
        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawRoundedRect(
                avatarFrameX, avatarFrameY, AVATAR_FRAME_SZ, AVATAR_FRAME_SZ, AVATAR_FRAME_R,
                0x00000000,
                NanoUiRenderer.mulAlpha(theme.cardBorder, uiAlpha),
                1.0F
        );
        NanoUiRenderer.drawTopHighlight(
                avatarFrameX, avatarFrameY, AVATAR_FRAME_SZ, AVATAR_FRAME_R,
                NanoUiRenderer.mulAlpha(theme.innerHighlight, uiAlpha)
        );
        // Pastille de statut réelle (Online vert / Offline ambre) sertie sur l'angle bas-droit du cadre skin
        float dotCx = avatarFrameX + AVATAR_FRAME_SZ - 1.2F;
        float dotCy = avatarFrameY + AVATAR_FRAME_SZ - 1.2F;
        NanoUiRenderer.drawCircle(dotCx, dotCy, 3.2F, NanoUiRenderer.mulAlpha(theme.shellBg, uiAlpha));
        NanoUiRenderer.drawCircle(dotCx, dotCy, 2.0F, NanoUiRenderer.mulAlpha(online ? theme.success : theme.warning, uiAlpha));
        NanoUiRenderer.endBatch();

        // === PASSES TYPOGRAPHIQUES BATCHÉES (0 allocation par frame) ===

        // 1. Titre principal MASH CLIENT
        headerF.beginBatch();
        headerF.drawVerticallyCentered(
                "MASH CLIENT",
                brandStartX + brandMarkSz + brandGap,
                titleBoxY, titleBoxH,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha),
                false
        );
        headerF.endBatch();

        // 2. Bold small : badge version, CTA primaire Multiplayer
        boldSmallF.beginBatch();
        boldSmallF.drawVerticallyCentered(
                VERSION_BADGE,
                verPillX + verPillW * 0.5F,
                verPillY, verPillH,
                NanoUiRenderer.mulAlpha(theme.accentFg, uiAlpha),
                true
        );
        boldSmallF.drawVerticallyCentered(
                multiLabel,
                multiPairStartX + playIconSz + playGap,
                this.multiY + multiPrsT * 0.6F, MULTI_H,
                NanoUiRenderer.mulAlpha(theme.textOnAccent, uiAlpha),
                false
        );
        boldSmallF.endBatch();

        // 3. Body : Singleplayer + Hypixel
        bodyF.beginBatch();
        bodyF.drawVerticallyCentered(
                en ? "Singleplayer" : "Solo",
                this.stackX + 34.0F,
                this.soloY + soloPrsT * 0.6F, BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, soloHovT), uiAlpha),
                false
        );
        bodyF.drawVerticallyCentered(
                "Hypixel",
                this.stackX + 34.0F,
                this.hypY + hypPrsT * 0.6F, BTN_H,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha),
                false
        );
        bodyF.endBatch();

        // 4. Small : métadonnées, pilule compte, Hypixel host, dernier serveur, libellés du dock
        smallF.beginBatch();
        // Compte (statique)
        smallF.drawVerticallyCentered(
                this.cachedSessionTrimmed,
                acctUserX, TOP_Y, TOP_BAR_H,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                statusLabel,
                acctDivX + 9.0F, TOP_Y, TOP_BAR_H,
                NanoUiRenderer.mulAlpha(theme.textMuted, uiAlpha),
                false
        );

        // Sous-ligne version + sous-titre marque
        smallF.drawVerticallyCentered(
                metaStr,
                metaTextX, verPillY, verPillH,
                NanoUiRenderer.mulAlpha(vulkanMode ? theme.accentFg : theme.textMuted, uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                en ? "Minimal competitive client" : "Client comp\u00E9titif minimaliste",
                cardCenterX, subTextY, 14.0F,
                NanoUiRenderer.mulAlpha(theme.textMuted, uiAlpha),
                true
        );

        // Tag d'adresse Hypixel à droite de la ligne Hypixel
        float hypHostW = smallF.getStringWidth(HYPIXEL_HOST);
        smallF.drawVerticallyCentered(
                HYPIXEL_HOST,
                this.stackX + STACK_W - hypHostW - 12.0F,
                this.hypY + hypPrsT * 0.6F, BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textMuted, theme.textSecondary, hypHovT), uiAlpha),
                false
        );

        // Dernier serveur récent (cache 0 alloc)
        if (showLastSrv) {
            String srvLabel = resolveLastServerName();
            if (this.cachedLastSrvTrimmed == null || this.cachedLastSrvEn != en || !srvLabel.equals(this.cachedLastSrvRaw)) {
                this.cachedLastSrvRaw = srvLabel;
                this.cachedLastSrvEn = en;
                this.cachedLastSrvTrimmed = smallF.trimToWidthEllipsis((en ? "Join " : "Rejoindre ") + srvLabel, STACK_W - 44.0F);
            }
            smallF.drawVerticallyCentered(
                    this.cachedLastSrvTrimmed,
                    this.stackX + 34.0F,
                    this.lastSrvY + lastPrsT * 0.6F, LAST_SRV_H,
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, lastHovT), uiAlpha),
                    false
            );
        }

        // Libellés du Dock utilitaire inférieur
        smallF.drawVerticallyCentered(
                "Options",
                this.dockOptX + 24.0F,
                this.dockBtnY + optPrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, optHovT), uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                this.dockCompact ? "Packs" : (en ? "Resource Packs" : "Packs"),
                this.dockPacksX + 24.0F,
                this.dockBtnY + packsPrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, packsHovT), uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                this.dockCompact ? (en ? "EN" : "FR") : (en ? "Language" : "Langue"),
                this.dockLangX + 24.0F,
                this.dockBtnY + langPrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, langHovT), uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                "Mods",
                this.dockModsX + 24.0F,
                this.dockBtnY + modsPrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.textPrimary, modsHovT), uiAlpha),
                false
        );
        smallF.drawVerticallyCentered(
                this.dockCompact ? "Client" : "MashClient",
                this.dockClientX + 24.0F,
                this.dockBtnY + clientPrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha),
                false
        );
        if (!this.dockCompact && this.dockKeycapW > 0.0F) {
            float kcCenterX = this.dockClientX + this.dockClientW - this.dockKeycapW * 0.5F - 6.0F;
            smallF.drawVerticallyCentered(
                    resolveMenuKeyLabel(smallF),
                    kcCenterX,
                    this.dockBtnY + 5.0F, 18.0F,
                    NanoUiRenderer.mulAlpha(theme.textMuted, uiAlpha),
                    true
            );
        }

        // Nom du thème dans le dock (cache 0 alloc)
        float maxThemeTextW = Math.max(24.0F, this.dockThemeW - 44.0F);
        if (!theme.id.equals(this.cachedThemeLabelId) || Math.abs(maxThemeTextW - this.cachedThemeLabelMaxW) > 0.5F) {
            this.cachedThemeLabelId = theme.id;
            this.cachedThemeLabelMaxW = maxThemeTextW;
            this.cachedThemeLabelTrimmed = smallF.trimToWidthEllipsis(theme.displayName, maxThemeTextW);
        }
        smallF.drawVerticallyCentered(
                this.cachedThemeLabelTrimmed,
                this.dockThemeX + 23.0F,
                this.dockBtnY + themePrsT * 0.5F, DOCK_BTN_H,
                NanoUiRenderer.mulAlpha(theme.textPrimary, uiAlpha),
                false
        );

        if (!this.dockCompact) {
            smallF.drawVerticallyCentered(
                    en ? "Quit" : "Quitter",
                    this.dockQuitX + 22.5F,
                    this.dockBtnY + quitPrsT * 0.5F, DOCK_BTN_H,
                    NanoUiRenderer.mulAlpha(NanoUiRenderer.lerpColor(theme.textSecondary, theme.danger, quitHovT), uiAlpha),
                    false
            );
        }
        smallF.endBatch();

        // 6. Popover des 6 thèmes au premier plan (s'ouvre vers le haut au-dessus du dock)
        if (this.themePopoverOpen) {
            renderThemePopover(dw, dh, uiAlpha, theme, smallF, hoveredPopoverRow);
            return;
        }

        // 7. Infobulles utiles au premier plan (jamais sur le badge compte statique)
        renderContextualTooltip(dw, dh, uiAlpha, theme, en, hoveredAction, smallF);
    }

    private void renderContextualTooltip(
            float dw,
            float dh,
            float uiAlpha,
            UiThemePalette theme,
            boolean en,
            int hoveredAction,
            SmoothFontRenderer smallF
    ) {
        String hint = null;
        float centerX = 0.0F;
        float targetY = TOP_Y + TOP_BAR_H + 8.0F;
        int borderCol = theme.shellBorder;
        int textCol = theme.textPrimary;

        if (hoveredAction == ACT_BH_SOUND) {
            if (PureFPSConfig.blackHoleMenuSound && PureFPSConfig.sfxEnabled) {
                hint = en ? "Black Hole Audio: ON" : "Son trou noir : Activ\u00E9";
            } else if (PureFPSConfig.blackHoleMenuSound) {
                hint = en ? "Black Hole Audio: ON (UI Muted)" : "Son trou noir : Activ\u00E9 (Sons coup\u00E9s)";
            } else {
                hint = en ? "Black Hole Audio: OFF" : "Son trou noir : D\u00E9sactiv\u00E9";
            }
            centerX = this.bhSoundX + TOP_ICON_SZ * 0.5F;
        } else if (hoveredAction == ACT_SOUND) {
            hint = PureFPSConfig.sfxEnabled
                    ? (en ? "UI Sounds: ON" : "Sons interface : Activ\u00E9s")
                    : (en ? "UI Sounds: Muted" : "Sons interface : Coup\u00E9s");
            centerX = this.soundX + TOP_ICON_SZ * 0.5F;
        } else if (hoveredAction == ACT_THEME) {
            if (!theme.id.equals(this.cachedThemeHintId) || this.cachedThemeHintEn != en || this.cachedThemeHintText == null) {
                this.cachedThemeHintId = theme.id;
                this.cachedThemeHintEn = en;
                this.cachedThemeHintText = en
                        ? "Theme: " + theme.displayName + " (RMB: Next)"
                        : "Th\u00E8me : " + theme.displayName + " (Clic droit : Suivant)";
            }
            hint = this.cachedThemeHintText;
            centerX = this.dockThemeX + this.dockThemeW * 0.5F;
            targetY = this.dockY - TOOLTIP_H - 8.0F;
            borderCol = theme.cardBorderHover;
        } else if (hoveredAction == ACT_LANGUAGE) {
            hint = en
                    ? "Language (RMB: Client EN/FR)"
                    : "Langue (Clic droit : Client FR/EN)";
            centerX = this.dockLangX + this.dockLangW * 0.5F;
            targetY = this.dockY - TOOLTIP_H - 8.0F;
        } else if (hoveredAction == ACT_RESOURCE_PACKS && (!en || this.dockCompact)) {
            hint = en ? "Resource Packs" : "Packs de ressources";
            centerX = this.dockPacksX + this.dockPacksW * 0.5F;
            targetY = this.dockY - TOOLTIP_H - 8.0F;
        } else if (hoveredAction == ACT_MODULES && this.dockCompact) {
            hint = en ? "MashClient Modules" : "Modules MashClient";
            centerX = this.dockClientX + this.dockClientW * 0.5F;
            targetY = this.dockY - TOOLTIP_H - 8.0F;
        } else if (hoveredAction == ACT_QUIT && this.dockCompact) {
            hint = en ? "Quit Game" : "Quitter le jeu";
            centerX = this.dockQuitX + this.dockQuitW * 0.5F;
            targetY = this.dockY - TOOLTIP_H - 8.0F;
            borderCol = NanoUiRenderer.withAlpha(theme.danger, 0x88);
            textCol = theme.danger;
        }

        if (hint != null) {
            renderForegroundTooltip(smallF, hint, centerX, targetY, dw, dh, borderCol, textCol, uiAlpha, theme);
        }
    }

    private void renderThemePopover(
            float dw,
            float dh,
            float uiAlpha,
            UiThemePalette activeTheme,
            SmoothFontRenderer smallF,
            int hoveredRow
    ) {
        float popX = getThemePopoverX(dw);
        float popY = getThemePopoverY(dh);
        float popH = getThemePopoverH();
        UiThemePalette[] all = UiThemePalette.ALL;

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawElevatedCard(
                popX, popY, POPOVER_W, popH, 9.0F,
                activeTheme.surfaceElevated, activeTheme.shellBorder, activeTheme.innerHighlight,
                activeTheme, true, uiAlpha
        );

        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            float rowH = POPOVER_ROW_H - 2.0F;
            boolean sel = (opt == activeTheme);
            boolean kSel = (this.popoverKeyboardIdx == i);
            float hovT = this.popoverRowHoverAnim[i];

            if (sel || hovT > 0.01F) {
                int rowBg = sel
                        ? NanoUiRenderer.lerpColor(activeTheme.accentSoft, activeTheme.cardBgHover, hovT * 0.45F)
                        : NanoUiRenderer.mulAlpha(activeTheme.cardBgHover, hovT);
                int rowBrd = sel ? activeTheme.cardBorderActive : 0;
                NanoUiRenderer.drawRoundedRect(
                        popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, rowH, 6.0F,
                        NanoUiRenderer.mulAlpha(rowBg, uiAlpha),
                        NanoUiRenderer.mulAlpha(rowBrd, uiAlpha),
                        sel ? 1.0F : 0.0F
                );
            }
            if (kSel) {
                NanoUiRenderer.drawFocusRing(
                        popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, rowH, 6.0F,
                        activeTheme, uiAlpha
                );
            }

            float cy = ry + rowH * 0.5F;
            NanoUiRenderer.drawCircle(popX + 19.0F, cy, 5.0F, NanoUiRenderer.mulAlpha(opt.shellBg, uiAlpha));
            NanoUiRenderer.drawRing(popX + 19.0F, cy, 5.1F, 1.0F, NanoUiRenderer.mulAlpha(activeTheme.cardBorderHover, uiAlpha));
            NanoUiRenderer.drawCircle(popX + 28.0F, cy, 4.0F, NanoUiRenderer.mulAlpha(opt.accent, uiAlpha));
            NanoUiRenderer.drawRing(popX + 28.0F, cy, 4.1F, 0.9F, NanoUiRenderer.mulAlpha(activeTheme.cardBorder, uiAlpha));

            if (sel) {
                NanoUiRenderer.drawCheckIcon(popX + POPOVER_W - 19.0F, cy, 9.5F, NanoUiRenderer.mulAlpha(activeTheme.accentFg, uiAlpha));
            }
        }
        NanoUiRenderer.endBatch();

        smallF.beginBatch();
        for (int i = 0; i < all.length; i++) {
            UiThemePalette opt = all[i];
            float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
            float rowH = POPOVER_ROW_H - 2.0F;
            boolean sel = (opt == activeTheme);
            boolean hot = (hoveredRow == i || this.popoverKeyboardIdx == i);
            int txtCol = (sel || hot) ? activeTheme.textPrimary : activeTheme.textSecondary;
            smallF.drawVerticallyCentered(
                    opt.displayName,
                    popX + 40.0F, ry, rowH,
                    NanoUiRenderer.mulAlpha(txtCol, uiAlpha),
                    false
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
        String fitted = font.getStringWidth(text) > maxTextW ? font.trimToWidthEllipsis(text, maxTextW) : text;
        float hintW = Math.min(Math.max(0.0F, dw - 4.0F), font.getStringWidth(fitted) + 18.0F);
        float hintX = HudSnapEngine.clampCoordinate(centerX - hintW * 0.5F, hintW, dw, TOOLTIP_MARGIN);
        float hintY = HudSnapEngine.clampCoordinate(targetY, TOOLTIP_H, dh, TOOLTIP_MARGIN);

        NanoUiRenderer.beginBatch();
        NanoUiRenderer.drawElevatedCard(
                hintX, hintY, hintW, TOOLTIP_H, 6.5F,
                theme.surfaceElevated, borderCol, theme.innerHighlight,
                theme, false, uiAlpha
        );
        NanoUiRenderer.endBatch();

        font.beginBatch();
        font.drawVerticallyCentered(
                fitted,
                hintX + hintW * 0.5F, hintY, TOOLTIP_H,
                NanoUiRenderer.mulAlpha(textCol, uiAlpha),
                true
        );
        font.endBatch();
    }

    private static void drawIconControl(
            float x,
            float y,
            float sz,
            float hoverT,
            float pressT,
            float uiAlpha,
            UiThemePalette theme
    ) {
        int bg = NanoUiRenderer.lerpColor(theme.shellBg, theme.cardBgHover, hoverT);
        if (pressT > 0.01F) {
            bg = NanoUiRenderer.lerpColor(bg, theme.cardBgActive, pressT * 0.65F);
        }
        int brd = NanoUiRenderer.lerpColor(theme.shellBorder, theme.cardBorderHover, hoverT);
        NanoUiRenderer.drawSurfacePanel(
                x, y, sz, sz, 8.0F,
                NanoUiRenderer.mulAlpha(bg, uiAlpha * 0.94F),
                NanoUiRenderer.mulAlpha(bg, uiAlpha * 0.94F),
                NanoUiRenderer.mulAlpha(brd, uiAlpha),
                NanoUiRenderer.mulAlpha(theme.innerHighlight, uiAlpha * (0.75F + 0.25F * hoverT)),
                1.0F
        );
    }

    private static void drawAnimatedButton(
            float x,
            float y,
            float w,
            float h,
            float r,
            float hoverT,
            float pressT,
            boolean subtleAccentBorder,
            float uiAlpha,
            UiThemePalette theme
    ) {
        int bg = NanoUiRenderer.lerpColor(theme.cardBg, theme.cardBgHover, hoverT);
        if (pressT > 0.01F) {
            bg = NanoUiRenderer.lerpColor(bg, theme.cardBgActive, pressT * 0.70F);
        }
        int restBorder = subtleAccentBorder ? theme.cardBorderActive : theme.cardBorder;
        int brd = NanoUiRenderer.lerpColor(restBorder, theme.cardBorderHover, hoverT);
        int hi = NanoUiRenderer.mulAlpha(theme.innerHighlight, uiAlpha * (0.50F + 0.50F * hoverT) * (1.0F - pressT * 0.6F));
        NanoUiRenderer.drawSurfacePanel(
                x, y, w, h, r,
                NanoUiRenderer.mulAlpha(bg, uiAlpha),
                NanoUiRenderer.mulAlpha(bg, uiAlpha),
                NanoUiRenderer.mulAlpha(brd, uiAlpha),
                hi,
                1.0F
        );
    }

    private static void drawDockItem(
            float x,
            float y,
            float w,
            float hoverT,
            float pressT,
            boolean accentTone,
            boolean dangerTone,
            float uiAlpha,
            UiThemePalette theme
    ) {
        int bg;
        int brd;
        if (dangerTone) {
            bg = NanoUiRenderer.lerpColor(NanoUiRenderer.withAlpha(theme.cardBg, 0), theme.dangerBg, hoverT);
            brd = NanoUiRenderer.lerpColor(
                    NanoUiRenderer.withAlpha(theme.cardBorder, 0),
                    NanoUiRenderer.withAlpha(theme.danger, 0x88),
                    hoverT
            );
        } else if (accentTone) {
            bg = NanoUiRenderer.lerpColor(theme.cardBg, theme.cardBgHover, hoverT);
            brd = NanoUiRenderer.lerpColor(theme.cardBorderActive, theme.cardBorderHover, hoverT);
        } else {
            bg = NanoUiRenderer.lerpColor(NanoUiRenderer.withAlpha(theme.cardBg, 0), theme.cardBgHover, hoverT);
            brd = NanoUiRenderer.lerpColor(NanoUiRenderer.withAlpha(theme.cardBorder, 0), theme.cardBorderHover, hoverT);
        }
        if (pressT > 0.01F && !dangerTone) {
            bg = NanoUiRenderer.lerpColor(bg, theme.cardBgActive, pressT * 0.70F);
        }
        boolean hasBorder = ((brd >>> 24) & 0xFF) > 2;
        NanoUiRenderer.drawRoundedRect(
                x, y, w, DOCK_BTN_H, 6.5F,
                NanoUiRenderer.mulAlpha(bg, uiAlpha),
                NanoUiRenderer.mulAlpha(brd, uiAlpha),
                hasBorder ? 1.0F : 0.0F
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

    private void moveDockKeyboardFocus(int delta) {
        int idx = -1;
        for (int i = 0; i < DOCK_ROW_ACTIONS.length; i++) {
            if (DOCK_ROW_ACTIONS[i] == this.keyboardFocusAction) {
                idx = i;
                break;
            }
        }
        if (idx < 0) {
            return;
        }
        int nextIdx = idx + delta;
        if (nextIdx >= 0 && nextIdx < DOCK_ROW_ACTIONS.length) {
            this.keyboardFocusAction = DOCK_ROW_ACTIONS[nextIdx];
            MashAudioEngine.playHover();
        }
    }

    private void applyThemeByIndex(int index) {
        UiThemePalette[] all = UiThemePalette.ALL;
        if (index < 0 || index >= all.length) {
            return;
        }
        PureFPSConfig.uiTheme = all[index].id;
        HudCache.markDirty();
        PureFPSConfig.markDirty();
        PureFPSConfig.saveNowIfDirty();
        this.themePopoverOpen = false;
        this.popoverKeyboardIdx = -1;
        MashAudioEngine.playToggle(true);
    }

    private void toggleClientLanguage() {
        PureFPSConfig.language = PureFPSConfig.isEnglish() ? "fr" : "en";
        MashModules.syncRuntimeFlags();
        HudCache.markDirty();
        PureFPSConfig.markDirty();
        MashModules.saveConfigAndModulesNow();
        this.actionPressAnim[ACT_LANGUAGE] = 1.0F;
        MashAudioEngine.playToggle(PureFPSConfig.isEnglish());
    }

    @Override
    protected void keyTyped(char typedChar, int keyCode) throws IOException {
        if (keyCode == Keyboard.KEY_ESCAPE) {
            if (this.themePopoverOpen) {
                this.themePopoverOpen = false;
                this.popoverKeyboardIdx = -1;
                MashAudioEngine.playClick();
                return;
            }
            this.keyboardFocusAction = -1;
            return;
        }
        if (this.mc == null || this.lastUiAlpha < 0.45F || isCtrlKeyDown() || isAltModifierDown()) {
            return;
        }

        // Navigation clavier dédiée dans le popover des 6 thèmes
        if (this.themePopoverOpen) {
            int count = UiThemePalette.ALL.length;
            if (keyCode == Keyboard.KEY_DOWN || keyCode == Keyboard.KEY_TAB) {
                int base = this.popoverKeyboardIdx >= 0 ? this.popoverKeyboardIdx : findThemeIndex(UiThemePalette.current());
                this.popoverKeyboardIdx = (base + (keyCode == Keyboard.KEY_TAB && isShiftKeyDown() ? count - 1 : 1)) % count;
                MashAudioEngine.playHover();
                return;
            }
            if (keyCode == Keyboard.KEY_UP) {
                int base = this.popoverKeyboardIdx >= 0 ? this.popoverKeyboardIdx : findThemeIndex(UiThemePalette.current());
                this.popoverKeyboardIdx = (base + count - 1) % count;
                MashAudioEngine.playHover();
                return;
            }
            if (!Keyboard.isRepeatEvent()
                    && (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER || keyCode == Keyboard.KEY_SPACE)) {
                int sel = this.popoverKeyboardIdx >= 0 ? this.popoverKeyboardIdx : findThemeIndex(UiThemePalette.current());
                applyThemeByIndex(sel);
                return;
            }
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
            moveDockKeyboardFocus(1);
            return;
        }
        if (keyCode == Keyboard.KEY_LEFT) {
            moveDockKeyboardFocus(-1);
            return;
        }

        if (Keyboard.isRepeatEvent()) {
            return;
        }

        if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER || keyCode == Keyboard.KEY_SPACE)
                && this.keyboardFocusAction > 0) {
            int act = this.keyboardFocusAction;
            this.actionPressAnim[act] = 1.0F;
            triggerAction(act);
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
        boolean en = PureFPSConfig.isEnglish();
        boolean showLastSrv = hasLastServer();
        float dw = NanoUiRenderer.desktopWidth(this.mc);
        float dh = NanoUiRenderer.desktopHeight(this.mc);
        float mx = NanoUiRenderer.desktopEventMouseX(this.mc);
        float my = NanoUiRenderer.desktopEventMouseY(this.mc);
        updateLayout(dw, dh, SmoothFontRenderer.uiSmall(), theme, en, showLastSrv);

        // Gestion prioritaire du popover de thèmes
        if (this.themePopoverOpen) {
            float popX = getThemePopoverX(dw);
            float popY = getThemePopoverY(dh);
            float popH = getThemePopoverH();
            if (NanoUiRenderer.inside(mx, my, popX, popY, POPOVER_W, popH)) {
                if (mouseButton == 0) {
                    UiThemePalette[] all = UiThemePalette.ALL;
                    for (int i = 0; i < all.length; i++) {
                        float ry = popY + POPOVER_PAD + i * POPOVER_ROW_H;
                        if (NanoUiRenderer.inside(mx, my, popX + POPOVER_PAD, ry, POPOVER_W - POPOVER_PAD * 2.0F, POPOVER_ROW_H)) {
                            applyThemeByIndex(i);
                            return;
                        }
                    }
                }
                return;
            }
            this.themePopoverOpen = false;
            this.popoverKeyboardIdx = -1;
            MashAudioEngine.playClick();
            return;
        }

        // Clic droit rapide sur le bouton Thème (cycle instantané) ou Langue (bascule EN/FR MashClient)
        if (mouseButton == 1) {
            if (NanoUiRenderer.inside(mx, my, this.dockThemeX, this.dockBtnY, this.dockThemeW, DOCK_BTN_H)) {
                UiThemePalette.nextTheme();
                HudCache.markDirty();
                PureFPSConfig.save();
                this.actionPressAnim[ACT_THEME] = 1.0F;
                MashAudioEngine.playToggle(true);
                return;
            }
            if (NanoUiRenderer.inside(mx, my, this.dockLangX, this.dockBtnY, this.dockLangW, DOCK_BTN_H)) {
                toggleClientLanguage();
                return;
            }
            super.mouseClicked(mouseX, mouseY, mouseButton);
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

        this.pressedAction = act;
        this.actionPressAnim[act] = 1.0F;
        this.keyboardFocusAction = -1;
        triggerAction(act);
    }

    @Override
    protected void mouseReleased(int mouseX, int mouseY, int state) {
        this.pressedAction = -1;
        super.mouseReleased(mouseX, mouseY, state);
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
                PureFPSConfig.recordJoinedServer("Hypixel", HYPIXEL_HOST);
                ServerData hypixel = new ServerData("Hypixel", HYPIXEL_HOST, false);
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
                if (this.mc.gameSettings != null) {
                    MashAudioEngine.playClick();
                    this.mc.displayGuiScreen(new GuiOptions(this, this.mc.gameSettings));
                }
                break;
            case ACT_RESOURCE_PACKS:
                MashAudioEngine.playClick();
                this.mc.displayGuiScreen(new GuiScreenResourcePacks(this));
                break;
            case ACT_LANGUAGE:
                if (this.mc.gameSettings != null && this.mc.getLanguageManager() != null) {
                    MashAudioEngine.playClick();
                    this.mc.displayGuiScreen(new GuiLanguage(this, this.mc.gameSettings, this.mc.getLanguageManager()));
                } else {
                    toggleClientLanguage();
                }
                break;
            case ACT_MODS:
                MashAudioEngine.playClick();
                this.mc.displayGuiScreen(new GuiModList(this));
                break;
            case ACT_THEME:
                this.themePopoverOpen = !this.themePopoverOpen;
                this.popoverKeyboardIdx = this.themePopoverOpen ? findThemeIndex(UiThemePalette.current()) : -1;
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
        // Contrôles audio haut-droite (la pilule compte haut-gauche est intentionnellement non cliquable)
        if (NanoUiRenderer.inside(mx, my, this.soundX, TOP_Y, TOP_ICON_SZ, TOP_ICON_SZ)) return ACT_SOUND;
        if (NanoUiRenderer.inside(mx, my, this.bhSoundX, TOP_Y, TOP_ICON_SZ, TOP_ICON_SZ)) return ACT_BH_SOUND;

        // Panneau de lancement gauche
        if (NanoUiRenderer.inside(mx, my, this.stackX, this.multiY, STACK_W, MULTI_H)) return ACT_MULTI;
        if (NanoUiRenderer.inside(mx, my, this.stackX, this.soloY, STACK_W, BTN_H)) return ACT_SOLO;
        if (NanoUiRenderer.inside(mx, my, this.stackX, this.hypY, STACK_W, BTN_H)) return ACT_HYPIXEL;
        if (hasLastServer() && NanoUiRenderer.inside(mx, my, this.stackX, this.lastSrvY, STACK_W, LAST_SRV_H)) {
            return ACT_LAST_SERVER;
        }

        // Dock utilitaire inférieur
        if (NanoUiRenderer.inside(mx, my, this.dockOptX, this.dockBtnY, this.dockOptW, DOCK_BTN_H)) return ACT_OPTIONS;
        if (NanoUiRenderer.inside(mx, my, this.dockPacksX, this.dockBtnY, this.dockPacksW, DOCK_BTN_H)) return ACT_RESOURCE_PACKS;
        if (NanoUiRenderer.inside(mx, my, this.dockLangX, this.dockBtnY, this.dockLangW, DOCK_BTN_H)) return ACT_LANGUAGE;
        if (NanoUiRenderer.inside(mx, my, this.dockModsX, this.dockBtnY, this.dockModsW, DOCK_BTN_H)) return ACT_MODS;
        if (NanoUiRenderer.inside(mx, my, this.dockClientX, this.dockBtnY, this.dockClientW, DOCK_BTN_H)) return ACT_MODULES;
        if (NanoUiRenderer.inside(mx, my, this.dockThemeX, this.dockBtnY, this.dockThemeW, DOCK_BTN_H)) return ACT_THEME;
        if (NanoUiRenderer.inside(mx, my, this.dockQuitX, this.dockBtnY, this.dockQuitW, DOCK_BTN_H)) return ACT_QUIT;

        return -1;
    }
}
