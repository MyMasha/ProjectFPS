package dev.purefps.config;

import dev.purefps.core.AdaptivePerformanceTuner;
import dev.purefps.core.MashLog;
import dev.purefps.PureFPSMod;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.GpuUploadBudget;
import dev.purefps.core.HudCache;
import dev.purefps.core.PureFPSIo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.GameSettings;
import org.lwjgl.opengl.Display;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Configuration unifiée PureClient 3.5 en champs statiques directs (zéro indirection dans les boucles de rendu).
 * Partagée en temps réel avec le Launcher Bureau natif (PureClient-Launcher.exe).
 */
public final class PureFPSConfig {

    public static PureFPSProfile activeProfile = PureFPSProfile.BALANCED;
    public static boolean enabled = true;
    public static String language = "en";
    public static volatile String uiTheme = "carbon";
    public static String audioOutputDevice = "";

    public static String normalizeUiTheme(String raw) {
        if (raw == null) {
            return "carbon";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        switch (trimmed) {
            case "carbon":
                return "carbon";
            case "obsidian_gold":
            case "obsidian-gold":
            case "gold":
                return "obsidian_gold";
            case "nord_slate":
            case "nord-slate":
            case "nord":
                return "nord_slate";
            case "crimson_noir":
            case "crimson-noir":
            case "crimson":
                return "crimson_noir";
            case "emerald_matte":
            case "emerald-matte":
            case "emerald":
                return "emerald_matte";
            case "arctic_light":
            case "arctic-light":
            case "arctic":
            case "light":
                return "arctic_light";
            default:
                return "carbon";
        }
    }

    public static boolean isEnglish() {
        String lang = language;
        if (lang == null || lang.isEmpty()) {
            return true;
        }
        int i = 0;
        int len = lang.length();
        while (i < len && lang.charAt(i) <= ' ') {
            i++;
        }
        if (len - i < 2) {
            return true;
        }
        char c0 = lang.charAt(i);
        char c1 = lang.charAt(i + 1);
        return !((c0 == 'f' || c0 == 'F') && (c1 == 'r' || c1 == 'R'));
    }

    // CPU, Rendu Chunk & Mathématiques
    public static boolean fastMath = true;
    public static boolean fastWorldVertexSort = true;
    public static boolean fastChunkVisGraph = true;
    public static boolean lazyTerrainSetup = true;
    public static boolean zeroAllocEnumCache = true;
    public static boolean zeroAllocSmoothLighting = true;
    public static boolean fastBiomeColors = true;
    public static boolean multiThreadedChunkBuild = true;
    public static int chunkWorkerThreads = 0; // 0 = Auto (3 sur CPU 6 cœurs)
    public static boolean disableWorldLoadGC = true;
    public static boolean skipVoidFogLoop = true;
    public static boolean islandCoreCulling = true;
    public static boolean smartChunkUpdates = true;
    public static boolean menuWorldUnload = true;

    // GPU VAO GL30 + EBO GL_TRIANGLES, Zéro glGetError, FBO Blit GL30, Modèles compilés & UI
    public static boolean disableGlErrorChecks = true;
    public static boolean regionMultiDraw = true;
    public static boolean hardwareRegionVao = true;
    public static boolean fastFboBlit = true;
    public static boolean fastFrustumPVertex = true;
    public static boolean asyncSkinUploadPacing = true;
    public static boolean fastItemRender = true;
    public static boolean fastBakedItemModels = true;
    public static boolean limitDistantGlint = true;
    public static boolean fastScoreboard = true;
    /** HUD gardé dans une texture et redessiné 125 fois par seconde (voir HudCache). */
    public static boolean hudCache = true;
    public static boolean smartAnimations = true;
    public static boolean fastFontRenderer = true;
    public static boolean fastSkullRendering = true;
    public static boolean fastLightmapCoords = true;
    public static boolean disableVignette = true;

    // Culling, Joueurs, Item Frames & TileEntities
    public static boolean entityOcclusionCulling = true;
    public static boolean entityDistanceCulling = true;
    public static int maxEntityRenderDistance = 64;
    public static boolean fastDroppedItems = true;
    public static boolean fastItemFrames = true;
    public static int maxItemFrameDistance = 48;
    public static boolean fastPlayerRendering = true;
    public static boolean fastSignText = true;

    public static boolean tileEntityFrustumCulling = true;
    public static boolean tileEntityDistanceCulling = true;
    public static int maxTileEntityRenderDistance = 48;

    public static boolean fastArmorStands = true;
    public static boolean fastNametags = true;
    public static boolean transparentNametags = false;
    public static boolean nametagDistanceCulling = true;
    public static int maxNametagDistance = 32;

    // Particules & Monde
    public static boolean particleFrustumCulling = true;
    public static boolean fastParticlePhysics = true;
    public static int maxParticlesPerLayer = 1000;
    public static boolean fastBlockBreakParticles = true;
    public static boolean skipClientSkylightUpdates = false;

    // Fenêtre & Économie GPU
    public static String displayMode = "borderless";
    public static boolean borderlessFullscreen = true;
    public static boolean borderlessDwmSafe = true; // true = +1 px (empêche Independent Flip/MPO sous Vulkan Zink qui casse Win+Shift+S / PrintScreen / Discord)
    public static boolean gpuFramePacer = false;     // Opt-in : régulateur GLSync en cas de GPU saturé (<60 FPS)
    public static boolean unfocusedFpsLimiter = true;
    public static int unfocusedFpsLimit = 30;
    public static boolean showF3Stats = true;
    public static boolean fpsPacingMigrated = false;
    public static boolean fpsUncapped451Migrated = false;

    public static String normalizeDisplayMode(String raw) {
        if (raw == null) {
            return "borderless";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if ("windowed".equals(trimmed) || "window".equals(trimmed) || "fenetre".equals(trimmed)) {
            return "windowed";
        }
        if ("fullscreen".equals(trimmed) || "exclusive".equals(trimmed) || "plein_ecran".equals(trimmed)) {
            return "fullscreen";
        }
        return "borderless";
    }

    public static boolean isBorderlessMode() {
        return "borderless".equals(normalizeDisplayMode(displayMode));
    }

    public static boolean isWindowedMode() {
        return "windowed".equals(normalizeDisplayMode(displayMode));
    }

    public static boolean isExclusiveFullscreenMode() {
        return "fullscreen".equals(normalizeDisplayMode(displayMode));
    }

    public static void setDisplayMode(String mode) {
        displayMode = normalizeDisplayMode(mode);
        borderlessFullscreen = isBorderlessMode();
    }

    // Modules MashClient (synchronisés avec MashModules)
    public static boolean customMainMenu = true;
    public static boolean smoothClientFont = true;
    public static volatile boolean sfxEnabled = true;
    public static boolean blackHoleMenuSound = true;
    public static boolean tntTimer = true;
    public static boolean hudEnabled = true;
    public static boolean hudFpsCps = true;
    public static boolean hudPing = true;
    public static boolean hudSprintStatus = true;
    public static boolean hudKeystrokes = false;
    public static boolean hudArmor = true;

    public static boolean toggleSprint = true;
    public static boolean sprintToggledActive = true;
    public static boolean zoomEnabled = true;
    public static boolean zoomSmoothCamera = false;
    public static boolean fullbright = true;
    public static boolean lowFire = true;
    public static boolean noHurtCam = false;
    public static boolean staticFov = false;
    public static boolean transparentChat = false;

    // Échelle globale & Style visuel global du HUD (synchronisés avec le Launcher Rust)
    public static volatile float globalHudScale = 1.0F;
    public static volatile boolean hudAntiOverlap = true;
    public static volatile boolean globalHudStyleEnabled = false;
    public static volatile boolean globalHudBg = true;
    public static volatile int globalHudBgAlpha = 80;
    public static volatile int globalHudBgColor = 0; // 0 = suit le thème actif (theme.hudBg)
    public static volatile boolean globalHudBorder = true;
    public static volatile int globalHudBorderColor = 0; // 0 = suit le thème actif (theme.hudBorder)
    public static volatile float globalHudBorderWidth = 1.0F;
    public static volatile float globalHudRadius = 4.0F;
    public static volatile boolean globalHudShadow = true;
    public static volatile int globalHudTextColor = 0; // 0 = suit le thème actif (theme.hudText)
    public static volatile int globalHudAccentColor = 0; // 0 = suit le thème actif (theme.accent)
    public static volatile String adaptivePerformanceTier = "auto";

    public static String normalizeAdaptivePerformanceTier(String raw) {
        return AdaptivePerformanceTuner.PerformanceTierMode.fromString(raw).getId();
    }

    public static void setAdaptivePerformanceTier(String raw) {
        String normalized = normalizeAdaptivePerformanceTier(raw);
        adaptivePerformanceTier = normalized;
        AdaptivePerformanceTuner.setModeOverride(normalized);
        markDirty();
    }

    public static void setGlobalHudScale(float scale) {
        globalHudScale = round2(sanitizeFloat(scale, 0.50F, 2.00F, 1.0F));
        HudCache.markDirty();
        markDirty();
    }

    public static void resetGlobalHudStyleDefaults() {
        globalHudStyleEnabled = false;
        globalHudBg = true;
        globalHudBgAlpha = 80;
        globalHudBgColor = 0;
        globalHudBorder = true;
        globalHudBorderColor = 0;
        globalHudBorderWidth = 1.0F;
        globalHudRadius = 4.0F;
        globalHudShadow = true;
        globalHudTextColor = 0;
        globalHudAccentColor = 0;
        hudAntiOverlap = true;
        HudCache.markDirty();
        markDirty();
    }

    public static boolean hasConfigFile() {
        return configFile != null;
    }

    // Positions HUD héritées
    public static int hudFpsX = 8;
    public static int hudFpsY = 8;
    public static int hudPingX = 8;
    public static int hudPingY = 44;
    public static int hudSprintX = 8;
    public static int hudSprintY = 66;
    public static int hudKeystrokesX = 8;
    public static int hudKeystrokesY = 92;

    // Dernier serveur rejoint (reconnexion rapide menu principal & écran déconnexion)
    public static String lastServerIp = "";
    public static String lastServerName = "";

    public static void recordJoinedServer(String name, String ip) {
        String cleanIp = sanitizeSingleLine(ip, MAX_STRING_VALUE_LEN);
        if (cleanIp.isEmpty()) {
            return;
        }
        String sanitizedName = sanitizeSingleLine(name, MAX_STRING_VALUE_LEN);
        String cleanName = (!sanitizedName.isEmpty() && !"Minecraft Server".equalsIgnoreCase(sanitizedName))
                ? sanitizedName
                : cleanIp;
        if (!cleanIp.equals(lastServerIp) || !cleanName.equals(lastServerName)) {
            lastServerIp = cleanIp;
            lastServerName = cleanName;
            markDirty();
            saveIfDirty();
        }
    }

    // Compteurs de télémétrie par frame / tick
    public static int culledEntitiesLastFrame = 0;
    public static int culledTileEntitiesLastFrame = 0;
    public static int culledParticlesLastFrame = 0;
    public static int multiDrawsLastFrame = 0;
    public static int chunksBatchedLastFrame = 0;

    public static int frameEntitiesAccumulator = 0;
    public static int frameTileEntitiesAccumulator = 0;
    public static int frameParticlesAccumulator = 0;
    public static int frameMultiDrawsAccumulator = 0;
    public static int frameChunksBatchedAccumulator = 0;

    public static int activeChunkThreads = 2;
    public static int skippedAnimationsLastTick = 0;
    public static int totalAnimationsCount = 0;
    public static int unloadedIslandCoresTotal = 0;
    public static int throttledStaticUpdatesTotal = 0;

    private static final int MAX_CONFIG_FILE_BYTES = 1024 * 1024;
    private static final int MAX_STRING_VALUE_LEN = 256;

    private static volatile boolean initialized = false;
    private static File configFile;
    private static long loadedFileLastModified = 0L;
    /** Date du fichier après notre dernière lecture ou écriture : toute autre valeur vient du launcher. */
    private static volatile long knownFileMtime = 0L;
    private static final AtomicBoolean DIRTY = new AtomicBoolean(false);
    private static final Object SAVE_LOCK = new Object();
    private static final ExecutorService SAVE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "MashClient-ConfigIO");
                t.setDaemon(true);
                return t;
            });

    private static final String[] BOOL_PROPS = {
            "enabled", "disableGlErrorChecks", "fastMath", "fastWorldVertexSort", "fastChunkVisGraph",
            "lazyTerrainSetup", "zeroAllocEnumCache", "zeroAllocSmoothLighting", "fastBiomeColors",
            "multiThreadedChunkBuild", "disableWorldLoadGC", "skipVoidFogLoop", "islandCoreCulling",
            "smartChunkUpdates", "menuWorldUnload", "regionMultiDraw", "hardwareRegionVao", "fastFboBlit",
            "fastFrustumPVertex", "asyncSkinUploadPacing", "fastItemRender", "fastBakedItemModels",
            "limitDistantGlint", "fastScoreboard", "hudCache", "smartAnimations", "fastFontRenderer", "fastSkullRendering",
            "fastLightmapCoords", "disableVignette", "entityOcclusionCulling", "entityDistanceCulling",
            "fastDroppedItems", "fastItemFrames", "fastPlayerRendering", "fastSignText",
            "tileEntityFrustumCulling", "tileEntityDistanceCulling", "fastArmorStands", "fastNametags",
            "transparentNametags", "nametagDistanceCulling", "particleFrustumCulling", "fastParticlePhysics",
            "fastBlockBreakParticles", "skipClientSkylightUpdates", "borderlessFullscreen", "borderlessDwmSafe",
            "gpuFramePacer", "unfocusedFpsLimiter", "showF3Stats", "fpsPacingMigrated", "fpsUncapped451Migrated",
            "customMainMenu", "smoothClientFont", "sfxEnabled", "blackHoleMenuSound", "tntTimer",
            "hudEnabled", "hudFpsCps", "hudPing", "hudSprintStatus", "hudKeystrokes", "hudArmor",
            "toggleSprint", "sprintToggledActive", "zoomEnabled", "zoomSmoothCamera", "fullbright",
            "lowFire", "noHurtCam", "staticFov", "transparentChat",
            "hudAntiOverlap", "globalHudStyleEnabled", "globalHudBg", "globalHudBorder", "globalHudShadow"
    };

    private static final class IntProp {
        final String key;
        final int min;
        final int max;
        final Field field;

        IntProp(String key, int min, int max) {
            this.key = key;
            this.min = min;
            this.max = max;
            this.field = resolveField(key);
        }
    }

    private static final Field[] BOOL_FIELDS = resolveBoolFields();
    private static final IntProp[] INT_PROPS = {
            new IntProp("chunkWorkerThreads", 0, 8),
            new IntProp("maxEntityRenderDistance", 16, 160),
            new IntProp("maxItemFrameDistance", 16, 128),
            new IntProp("maxTileEntityRenderDistance", 16, 160),
            new IntProp("maxNametagDistance", 8, 64),
            new IntProp("maxParticlesPerLayer", 100, 4000),
            new IntProp("unfocusedFpsLimit", 5, 60),
            new IntProp("globalHudBgAlpha", 0, 100),
            new IntProp("hudFpsX", 2, 3840),
            new IntProp("hudFpsY", 2, 2160),
            new IntProp("hudPingX", 2, 3840),
            new IntProp("hudPingY", 2, 2160),
            new IntProp("hudSprintX", 2, 3840),
            new IntProp("hudSprintY", 2, 2160),
            new IntProp("hudKeystrokesX", 2, 3840),
            new IntProp("hudKeystrokesY", 2, 2160)
    };

    private static Field resolveField(String name) {
        try {
            return PureFPSConfig.class.getField(name);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private static Field[] resolveBoolFields() {
        Field[] fields = new Field[BOOL_PROPS.length];
        for (int i = 0; i < BOOL_PROPS.length; i++) {
            fields[i] = resolveField(BOOL_PROPS[i]);
        }
        return fields;
    }

    private PureFPSConfig() {
    }

    public static void markDirty() {
        DIRTY.set(true);
    }

    public static boolean isDirty() {
        return DIRTY.get();
    }

    public static boolean consumeDirty() {
        return DIRTY.getAndSet(false);
    }

    public static void saveIfDirty() {
        if (DIRTY.getAndSet(false)) {
            SAVE_EXECUTOR.execute(PureFPSConfig::save);
        }
    }

    public static void saveNowIfDirty() {
        if (DIRTY.getAndSet(false)) {
            save();
        }
    }

    public static void resetToDefaults() {
        resetToDefaults(true);
    }

    public static void resetToDefaults(boolean syncVanillaGameSettings) {
        applyProfile(PureFPSProfile.BALANCED, syncVanillaGameSettings);

        displayMode = "borderless";
        borderlessFullscreen = true;
        borderlessDwmSafe = true;
        gpuFramePacer = false;
        showF3Stats = true;
        transparentNametags = false;

        customMainMenu = true;
        smoothClientFont = true;
        sfxEnabled = true;
        blackHoleMenuSound = true;
        tntTimer = true;
        hudEnabled = true;
        hudFpsCps = true;
        hudPing = true;
        hudSprintStatus = true;
        hudKeystrokes = false;
        hudArmor = true;

        toggleSprint = true;
        sprintToggledActive = true;
        zoomEnabled = true;
        zoomSmoothCamera = false;
        fullbright = true;
        lowFire = true;
        noHurtCam = false;
        staticFov = false;
        transparentChat = false;

        hudFpsX = 8;
        hudFpsY = 8;
        hudPingX = 8;
        hudPingY = 44;
        hudSprintX = 8;
        hudSprintY = 66;
        hudKeystrokesX = 8;
        hudKeystrokesY = 92;

        globalHudScale = 1.0F;
        hudAntiOverlap = true;
        globalHudStyleEnabled = false;
        globalHudBg = true;
        globalHudBgAlpha = 80;
        globalHudBgColor = 0;
        globalHudBorder = true;
        globalHudBorderColor = 0;
        globalHudBorderWidth = 1.0F;
        globalHudRadius = 4.0F;
        globalHudShadow = true;
        globalHudTextColor = 0;
        globalHudAccentColor = 0;
        adaptivePerformanceTier = "auto";

        sanitizeAll();
        markDirty();
    }

    public static void applyProfile(PureFPSProfile profile, boolean syncVanillaGameSettings) {
        if (profile == null || profile == PureFPSProfile.CUSTOM) {
            activeProfile = PureFPSProfile.CUSTOM;
            sanitizeAll();
            return;
        }

        // Socle commun 100 % sans perte visuelle : actif sur les 3 profils
        enabled = true;
        disableGlErrorChecks = true;
        fastMath = true;
        fastWorldVertexSort = true;
        fastChunkVisGraph = true;
        lazyTerrainSetup = true;
        zeroAllocEnumCache = true;
        zeroAllocSmoothLighting = true;
        fastBiomeColors = true;
        multiThreadedChunkBuild = true;
        chunkWorkerThreads = 0;
        disableWorldLoadGC = true;
        skipVoidFogLoop = true;
        regionMultiDraw = true;
        hardwareRegionVao = true;
        fastFboBlit = true;
        fastFrustumPVertex = true;
        asyncSkinUploadPacing = true;
        fastItemRender = true;
        fastBakedItemModels = true;
        fastScoreboard = true;
        hudCache = true;
        fastFontRenderer = true;
        fastSkullRendering = true;
        fastLightmapCoords = true;
        fastArmorStands = true;
        tileEntityFrustumCulling = true;
        particleFrustumCulling = true;
        unfocusedFpsLimiter = true;

        switch (profile) {
            case FPS:
                applyTier(true, true, 48, 36, 32, 24, 250);
                break;
            case BALANCED:
                applyTier(true, false, 64, 48, 48, 32, 1000);
                break;
            case QUALITY:
                applyTier(false, false, 128, 96, 128, 64, 4000);
                break;
            default:
                break;
        }

        activeProfile = profile;
        if (syncVanillaGameSettings) {
            applyVanillaGraphicsForProfile(profile);
        }
    }

    private static void applyTier(boolean aggressive, boolean skipSkylight, int entDist, int frameDist,
                                  int teDist, int nameDist, int maxPart) {
        islandCoreCulling = aggressive;
        smartChunkUpdates = aggressive;
        menuWorldUnload = aggressive;
        smartAnimations = aggressive;
        limitDistantGlint = aggressive;
        disableVignette = aggressive;
        entityOcclusionCulling = aggressive;
        entityDistanceCulling = aggressive;
        maxEntityRenderDistance = entDist;
        fastDroppedItems = aggressive;
        fastItemFrames = true;
        maxItemFrameDistance = frameDist;
        fastPlayerRendering = aggressive;
        fastSignText = aggressive;
        tileEntityDistanceCulling = aggressive;
        maxTileEntityRenderDistance = teDist;
        fastNametags = aggressive;
        nametagDistanceCulling = aggressive;
        maxNametagDistance = nameDist;
        fastParticlePhysics = aggressive;
        maxParticlesPerLayer = maxPart;
        fastBlockBreakParticles = aggressive;
        skipClientSkylightUpdates = skipSkylight;
        unfocusedFpsLimit = 30;
    }

    private static boolean matchesTier(boolean aggressive, boolean skipSkylight, int entDist, int frameDist,
                                       int teDist, int nameDist, int maxPart) {
        return islandCoreCulling == aggressive && smartChunkUpdates == aggressive && menuWorldUnload == aggressive
                && smartAnimations == aggressive && limitDistantGlint == aggressive && disableVignette == aggressive
                && entityOcclusionCulling == aggressive && entityDistanceCulling == aggressive
                && maxEntityRenderDistance == entDist && fastDroppedItems == aggressive
                && fastItemFrames && maxItemFrameDistance == frameDist
                && fastPlayerRendering == aggressive && fastSignText == aggressive
                && tileEntityDistanceCulling == aggressive && maxTileEntityRenderDistance == teDist
                && fastNametags == aggressive && nametagDistanceCulling == aggressive && maxNametagDistance == nameDist
                && fastParticlePhysics == aggressive && maxParticlesPerLayer == maxPart
                && fastBlockBreakParticles == aggressive && skipClientSkylightUpdates == skipSkylight
                && unfocusedFpsLimit == 30;
    }

    /**
     * Active les VBO au démarrage et, une seule fois par installation, retire la VSync et l'ancien plafond de FPS.
     */
    public static void syncStartupGameSettingsIfNeeded() {
        if (!enabled) {
            return;
        }
        Minecraft mc = getMinecraftSafe();
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        GameSettings gs = mc.gameSettings;
        boolean changed = false;

        try {
            if (OpenGlHelper.vboSupported && !gs.useVbo) {
                gs.useVbo = true;
                changed = true;
            }
        } catch (Exception | LinkageError ignored) {
        }

        // Débridage unique, au tout premier démarrage : ensuite VSync et limite de FPS appartiennent au joueur.
        if (activeProfile != PureFPSProfile.QUALITY && !fpsUncapped451Migrated) {
            if (gs.enableVsync) {
                gs.enableVsync = false;
                try {
                    if (Display.isCreated()) {
                        Display.setVSyncEnabled(false);
                    }
                } catch (Exception | LinkageError e) {
                    MashLog.warnOnce("Désactivation de la VSync", e);
                }
                changed = true;
            }
            if (gs.limitFramerate <= 240) {
                gs.limitFramerate = 260;
                changed = true;
            }
            fpsPacingMigrated = true;
            fpsUncapped451Migrated = true;
            markDirty();
            saveIfDirty();
        }

        if (changed) {
            gs.saveOptions();
        }
    }

    private static void applyVanillaGraphicsForProfile(PureFPSProfile profile) {
        Minecraft mc = getMinecraftSafe();
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        GameSettings gs = mc.gameSettings;
        boolean prevFancy = gs.fancyGraphics;
        int prevAo = gs.ambientOcclusion;
        boolean prevVbo = gs.useVbo;
        boolean prevVsync = gs.enableVsync;

        try {
            if (OpenGlHelper.vboSupported) {
                gs.useVbo = true;
            }
        } catch (Exception | LinkageError ignored) {
        }

        if (profile == PureFPSProfile.FPS) {
            gs.fancyGraphics = false;
            gs.ambientOcclusion = 0;
            gs.renderDistanceChunks = Math.min(gs.renderDistanceChunks, 8);
            gs.clouds = 0;
            gs.particleSetting = 2;
            gs.entityShadows = false;
            gs.enableVsync = false;
            gs.limitFramerate = 260;
        } else if (profile == PureFPSProfile.BALANCED) {
            gs.fancyGraphics = false;
            gs.ambientOcclusion = 1;
            gs.clouds = 0;
            gs.particleSetting = 1;
            gs.entityShadows = false;
            gs.enableVsync = false;
            gs.limitFramerate = 260;
        } else if (profile == PureFPSProfile.QUALITY) {
            gs.fancyGraphics = true;
            gs.ambientOcclusion = 2;
            gs.clouds = 2;
            gs.particleSetting = 0;
            gs.entityShadows = true;
        }

        if (prevVsync != gs.enableVsync) {
            try {
                if (Display.isCreated()) {
                    Display.setVSyncEnabled(gs.enableVsync);
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        if ((prevFancy != gs.fancyGraphics || prevAo != gs.ambientOcclusion || prevVbo != gs.useVbo)
                && mc.renderGlobal != null) {
            mc.renderGlobal.loadRenderers();
        }
        gs.saveOptions();
    }

    public static void refreshProfileAfterManualEdit() {
        sanitizeAll();
        if (matchesCoreLosslessBase()) {
            if (matchesTier(true, true, 48, 36, 32, 24, 250)) {
                activeProfile = PureFPSProfile.FPS;
                return;
            }
            if (matchesTier(true, false, 64, 48, 48, 32, 1000)) {
                activeProfile = PureFPSProfile.BALANCED;
                return;
            }
            if (matchesTier(false, false, 128, 96, 128, 64, 4000)) {
                activeProfile = PureFPSProfile.QUALITY;
                return;
            }
        }
        activeProfile = PureFPSProfile.CUSTOM;
    }

    private static boolean matchesCoreLosslessBase() {
        return enabled && disableGlErrorChecks && fastMath && fastWorldVertexSort && fastChunkVisGraph
                && lazyTerrainSetup && zeroAllocEnumCache
                && zeroAllocSmoothLighting && fastBiomeColors && multiThreadedChunkBuild && chunkWorkerThreads == 0
                && disableWorldLoadGC && skipVoidFogLoop && regionMultiDraw && hardwareRegionVao
                && fastFboBlit && fastFrustumPVertex
                && asyncSkinUploadPacing && fastItemRender && fastBakedItemModels && fastScoreboard
                && fastFontRenderer && fastSkullRendering && fastLightmapCoords
                && fastArmorStands && tileEntityFrustumCulling && particleFrustumCulling && unfocusedFpsLimiter;
    }

    public static void endFrameStats() {
        culledEntitiesLastFrame = frameEntitiesAccumulator;
        culledTileEntitiesLastFrame = frameTileEntitiesAccumulator;
        culledParticlesLastFrame = frameParticlesAccumulator;
        multiDrawsLastFrame = frameMultiDrawsAccumulator;
        chunksBatchedLastFrame = frameChunksBatchedAccumulator;

        frameEntitiesAccumulator = 0;
        frameTileEntitiesAccumulator = 0;
        frameParticlesAccumulator = 0;
        frameMultiDrawsAccumulator = 0;
        frameChunksBatchedAccumulator = 0;

        GlStateCache.invalidateLightmap();
        GpuUploadBudget.resetFrame();
    }

    public static int resolveChunkWorkerThreads() {
        if (!enabled || !multiThreadedChunkBuild) {
            return 2;
        }
        long maxMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        int maxSafeForRam = maxMb < 900L ? 2 : (maxMb < 1600L ? 3 : (maxMb < 4096L ? 6 : 8));
        if (chunkWorkerThreads > 0) {
            return clampInt(chunkWorkerThreads, 2, maxSafeForRam);
        }
        int logicalCores = Math.max(1, Runtime.getRuntime().availableProcessors());
        int auto = Math.max(2, Math.min(6, logicalCores / 2));
        return Math.min(auto, maxSafeForRam);
    }

    public static long getLoadedFileLastModified() {
        return loadedFileLastModified;
    }

    /** Relit le fichier quand le launcher l'a modifié pendant la partie. */
    public static boolean reloadIfChangedOnDisk() {
        File file = configFile;
        if (file == null || DIRTY.get()) {
            return false;
        }
        long mtime = file.lastModified();
        if (mtime == 0L || mtime == knownFileMtime) {
            return false;
        }
        synchronized (SAVE_LOCK) {
            // Relecture sous verrou : la différence pouvait venir de notre propre écriture en cours.
            mtime = file.lastModified();
            if (DIRTY.get() || mtime == 0L || mtime == knownFileMtime) {
                return false;
            }
            loadedFileLastModified = mtime;
            knownFileMtime = mtime;
            load();
            HudCache.markDirty();
            return true;
        }
    }

    private static boolean sameFilePath(File a, File b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (IOException ignored) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }

    public static void init(File mcDataDir) {
        synchronized (SAVE_LOCK) {
            File baseDir = mcDataDir != null ? mcDataDir : new File(".");
            File configDir = new File(baseDir, "config");
            File targetFile = new File(configDir, "purefps.properties");
            if (initialized && sameFilePath(targetFile, configFile)) {
                return;
            }
            if (!configDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                configDir.mkdirs();
            }
            configFile = targetFile;
            loadedFileLastModified = configFile.isFile() ? configFile.lastModified() : 0L;
            load();
            save();
            initialized = true;
        }
    }

    /**
     * Valide et borne strictement l'ensemble des champs numériques, énumérés et chaînes en mémoire.
     */
    public static void sanitizeAll() {
        if (activeProfile == null) {
            activeProfile = PureFPSProfile.BALANCED;
        }
        language = normalizeLanguage(language);
        uiTheme = normalizeUiTheme(uiTheme);
        displayMode = normalizeDisplayMode(displayMode);
        borderlessFullscreen = isBorderlessMode();
        audioOutputDevice = sanitizeSingleLine(audioOutputDevice, MAX_STRING_VALUE_LEN);
        lastServerIp = sanitizeSingleLine(lastServerIp, MAX_STRING_VALUE_LEN);
        lastServerName = sanitizeSingleLine(lastServerName, MAX_STRING_VALUE_LEN);
        globalHudScale = round2(sanitizeFloat(globalHudScale, 0.50F, 2.00F, 1.0F));
        globalHudBgAlpha = clampInt(globalHudBgAlpha, 0, 100);
        globalHudBorderWidth = round2(sanitizeFloat(globalHudBorderWidth, 0.5F, 3.0F, 1.0F));
        globalHudRadius = round2(sanitizeFloat(globalHudRadius, 0.0F, 12.0F, 4.0F));
        adaptivePerformanceTier = normalizeAdaptivePerformanceTier(adaptivePerformanceTier);
        AdaptivePerformanceTuner.setModeOverride(adaptivePerformanceTier);
        for (IntProp p : INT_PROPS) {
            try {
                int current = p.field.getInt(null);
                int clamped = clampInt(current, p.min, p.max);
                if (clamped != current) {
                    p.field.setInt(null, clamped);
                }
            } catch (IllegalAccessException ignored) {
            }
        }
        if (activeChunkThreads < 1) {
            activeChunkThreads = 1;
        } else if (activeChunkThreads > 16) {
            activeChunkThreads = 16;
        }
    }

    public static void load() {
        if (configFile == null || !configFile.isFile()) {
            sanitizeAll();
            return;
        }
        Properties props = new Properties();
        try {
            byte[] rawBytes;
            try (FileInputStream in = new FileInputStream(configFile)) {
                rawBytes = PureFPSIo.readAllBytesBounded(in, MAX_CONFIG_FILE_BYTES);
            }
            if (rawBytes == null || rawBytes.length == 0) {
                sanitizeAll();
                return;
            }
            try {
                props.load(new ByteArrayInputStream(rawBytes));
            } catch (IllegalArgumentException malformedEscape) {
                // Fichier partiellement corrompu (ex: séquence \\u invalide) -> récupération tolérante ligne par ligne
                loadPropertiesLenient(rawBytes, props);
            }

            String rawProfile = props.getProperty("activeProfile");
            PureFPSProfile parsedProfile = PureFPSProfile.parseOrNull(rawProfile);
            if (parsedProfile != null) {
                activeProfile = parsedProfile;
            }
            for (int i = 0; i < BOOL_PROPS.length; i++) {
                Field f = BOOL_FIELDS[i];
                f.setBoolean(null, parseBoolStrict(props.getProperty(BOOL_PROPS[i]), f.getBoolean(null)));
            }
            String rawDisplayMode = props.getProperty("displayMode");
            if (rawDisplayMode != null && !rawDisplayMode.trim().isEmpty()) {
                setDisplayMode(rawDisplayMode);
            } else {
                displayMode = borderlessFullscreen ? "borderless" : "windowed";
            }
            for (IntProp p : INT_PROPS) {
                int currentDefault = clampInt(p.field.getInt(null), p.min, p.max);
                p.field.setInt(null, parseIntClamped(props.getProperty(p.key), p.min, p.max, currentDefault));
            }
            globalHudScale = round2(parseFloatClamped(props.getProperty("globalHudScale"), 0.50F, 2.00F, globalHudScale));
            globalHudBgColor = parseArgbOrZero(props.getProperty("globalHudBgColor"), globalHudBgColor);
            globalHudBorderColor = parseArgbOrZero(props.getProperty("globalHudBorderColor"), globalHudBorderColor);
            globalHudBorderWidth = round2(parseFloatClamped(props.getProperty("globalHudBorderWidth"), 0.5F, 3.0F, globalHudBorderWidth));
            globalHudRadius = round2(parseFloatClamped(props.getProperty("globalHudRadius"), 0.0F, 12.0F, globalHudRadius));
            globalHudTextColor = parseArgbOrZero(props.getProperty("globalHudTextColor"), globalHudTextColor);
            globalHudAccentColor = parseArgbOrZero(props.getProperty("globalHudAccentColor"), globalHudAccentColor);
            adaptivePerformanceTier = normalizeAdaptivePerformanceTier(
                    props.getProperty("adaptivePerformanceTier", adaptivePerformanceTier)
            );
            lastServerIp = sanitizeSingleLine(props.getProperty("lastServerIp", lastServerIp), MAX_STRING_VALUE_LEN);
            lastServerName = sanitizeSingleLine(props.getProperty("lastServerName", lastServerName), MAX_STRING_VALUE_LEN);
            language = normalizeLanguage(props.getProperty("language", language));
            uiTheme = normalizeUiTheme(props.getProperty("uiTheme", uiTheme));
            audioOutputDevice = sanitizeSingleLine(
                    props.getProperty("audioOutputDevice", audioOutputDevice != null ? audioOutputDevice : ""),
                    MAX_STRING_VALUE_LEN
            );

            if (parsedProfile == null) {
                refreshProfileAfterManualEdit();
            }
        } catch (IOException | IllegalAccessException | RuntimeException ignored) {
        } finally {
            sanitizeAll();
        }
    }

    private static void loadPropertiesLenient(byte[] rawBytes, Properties target) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new ByteArrayInputStream(rawBytes), StandardCharsets.ISO_8859_1))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.charAt(0) == '#' || trimmed.charAt(0) == '!') {
                    continue;
                }
                int sep = -1;
                for (int i = 0; i < trimmed.length(); i++) {
                    char ch = trimmed.charAt(i);
                    if (ch == '=' || ch == ':') {
                        sep = i;
                        break;
                    }
                }
                if (sep <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, sep).trim();
                String val = trimmed.substring(sep + 1).trim();
                if (!key.isEmpty()) {
                    target.setProperty(key, val);
                }
            }
        } catch (IOException ignored) {
        }
    }

    public static void save() {
        synchronized (SAVE_LOCK) {
            DIRTY.set(false);
            sanitizeAll();
            if (configFile == null) {
                Minecraft mc = getMinecraftSafe();
                File dir = (mc != null && mc.mcDataDir != null) ? mc.mcDataDir : new File(".");
                configFile = new File(new File(dir, "config"), "purefps.properties");
            }
            File parentDir = configFile.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parentDir.mkdirs();
            }
            Properties props = new Properties();
            props.setProperty("activeProfile", activeProfile.getId());
            props.setProperty("language", language);
            props.setProperty("uiTheme", normalizeUiTheme(uiTheme));
            props.setProperty("audioOutputDevice", audioOutputDevice);
            props.setProperty("displayMode", normalizeDisplayMode(displayMode));
            props.setProperty("borderlessFullscreen", Boolean.toString(isBorderlessMode()));
            try {
                for (int i = 0; i < BOOL_PROPS.length; i++) {
                    props.setProperty(BOOL_PROPS[i], Boolean.toString(BOOL_FIELDS[i].getBoolean(null)));
                }
                for (IntProp p : INT_PROPS) {
                    props.setProperty(p.key, Integer.toString(clampInt(p.field.getInt(null), p.min, p.max)));
                }
            } catch (IllegalAccessException ignored) {
            }
            props.setProperty("globalHudScale", Float.toString(round2(globalHudScale)));
            props.setProperty("globalHudBgColor", Integer.toString(globalHudBgColor));
            props.setProperty("globalHudBorderColor", Integer.toString(globalHudBorderColor));
            props.setProperty("globalHudBorderWidth", Float.toString(round2(globalHudBorderWidth)));
            props.setProperty("globalHudRadius", Float.toString(round2(globalHudRadius)));
            props.setProperty("globalHudTextColor", Integer.toString(globalHudTextColor));
            props.setProperty("globalHudAccentColor", Integer.toString(globalHudAccentColor));
            props.setProperty("adaptivePerformanceTier", normalizeAdaptivePerformanceTier(adaptivePerformanceTier));
            props.setProperty("lastServerIp", lastServerIp);
            props.setProperty("lastServerName", lastServerName);

            final String header = "MashClient " + PureFPSMod.VERSION + " Configuration";
            if (!PureFPSIo.writeAtomic(configFile, out -> props.store(out, header), true)) {
                MashLog.warnOnce("Enregistrement de purefps.properties", null);
            }
            knownFileMtime = configFile.lastModified();
        }
    }

    private static Minecraft getMinecraftSafe() {
        try {
            return Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static String normalizeLanguage(String raw) {
        if (raw == null) {
            return "en";
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        return trimmed.startsWith("fr") ? "fr" : "en";
    }

    private static String sanitizeSingleLine(String raw, int maxLen) {
        if (raw == null || raw.isEmpty() || maxLen <= 0) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    public static boolean parseBoolStrict(String raw, boolean fallback) {
        if (raw == null) {
            return fallback;
        }
        String trimmed = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(trimmed) || "1".equals(trimmed) || "yes".equals(trimmed) || "on".equals(trimmed)) {
            return true;
        }
        if ("false".equals(trimmed) || "0".equals(trimmed) || "no".equals(trimmed) || "off".equals(trimmed)) {
            return false;
        }
        return fallback;
    }

    public static int clampInt(int val, int min, int max) {
        if (min > max) {
            int tmp = min;
            min = max;
            max = tmp;
        }
        return val < min ? min : (val > max ? max : val);
    }

    public static float sanitizeFloat(float val, float min, float max, float fallback) {
        if (Float.isNaN(min) || Float.isInfinite(min) || Float.isNaN(max) || Float.isInfinite(max)) {
            return 0.0F;
        }
        if (min > max) {
            float tmp = min;
            min = max;
            max = tmp;
        }
        float safeFallback = (Float.isNaN(fallback) || Float.isInfinite(fallback)) ? min : fallback;
        if (safeFallback < min) {
            safeFallback = min;
        } else if (safeFallback > max) {
            safeFallback = max;
        }
        if (Float.isNaN(val) || Float.isInfinite(val)) {
            return safeFallback == 0.0F ? 0.0F : safeFallback;
        }
        float clamped = val < min ? min : (val > max ? max : val);
        return clamped == 0.0F ? 0.0F : clamped;
    }

    public static double sanitizeDouble(double val, double min, double max, double fallback) {
        if (Double.isNaN(min) || Double.isInfinite(min) || Double.isNaN(max) || Double.isInfinite(max)) {
            return 0.0D;
        }
        if (min > max) {
            double tmp = min;
            min = max;
            max = tmp;
        }
        double safeFallback = (Double.isNaN(fallback) || Double.isInfinite(fallback)) ? min : fallback;
        if (safeFallback < min) {
            safeFallback = min;
        } else if (safeFallback > max) {
            safeFallback = max;
        }
        if (Double.isNaN(val) || Double.isInfinite(val)) {
            return safeFallback == 0.0D ? 0.0D : safeFallback;
        }
        double clamped = val < min ? min : (val > max ? max : val);
        return clamped == 0.0D ? 0.0D : clamped;
    }

    public static int parseIntClamped(String raw, int min, int max, int fallback) {
        if (min > max) {
            int tmp = min;
            min = max;
            max = tmp;
        }
        int safeFallback = clampInt(fallback, min, max);
        if (raw == null) {
            return safeFallback;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return safeFallback;
        }
        try {
            long parsed = Long.parseLong(trimmed);
            if (parsed < min) {
                return min;
            }
            if (parsed > max) {
                return max;
            }
            return (int) parsed;
        } catch (NumberFormatException ignored) {
        }
        try {
            double parsedDouble = Double.parseDouble(trimmed);
            if (Double.isNaN(parsedDouble) || Double.isInfinite(parsedDouble)) {
                return safeFallback;
            }
            if (parsedDouble <= (double) min) {
                return min;
            }
            if (parsedDouble >= (double) max) {
                return max;
            }
            return clampInt((int) Math.round(parsedDouble), min, max);
        } catch (NumberFormatException ignored) {
            return safeFallback;
        }
    }

    public static float parseFloatClamped(String raw, float min, float max, float fallback) {
        if (raw == null) {
            return sanitizeFloat(fallback, min, max, fallback);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return sanitizeFloat(fallback, min, max, fallback);
        }
        try {
            return sanitizeFloat(Float.parseFloat(trimmed), min, max, fallback);
        } catch (NumberFormatException ignored) {
            return sanitizeFloat(fallback, min, max, fallback);
        }
    }

    public static double parseDoubleClamped(String raw, double min, double max, double fallback) {
        if (raw == null) {
            return sanitizeDouble(fallback, min, max, fallback);
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return sanitizeDouble(fallback, min, max, fallback);
        }
        try {
            return sanitizeDouble(Double.parseDouble(trimmed), min, max, fallback);
        } catch (NumberFormatException ignored) {
            return sanitizeDouble(fallback, min, max, fallback);
        }
    }

    public static int parseArgbOrZero(String raw, int fallback) {
        if (raw == null) {
            return fallback;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return fallback;
        }
        if (s.startsWith("#") || s.startsWith("0x") || s.startsWith("0X")) {
            String hex = s.startsWith("#") ? s.substring(1) : s.substring(2);
            if (hex.length() == 6 || hex.length() == 8) {
                try {
                    long parsed = Long.parseLong(hex, 16);
                    if (hex.length() == 6) {
                        parsed |= 0xFF000000L;
                    }
                    return (int) (parsed & 0xFFFFFFFFL);
                } catch (NumberFormatException ignored) {
                    return fallback;
                }
            }
            return fallback;
        }
        try {
            long parsed = Long.parseLong(s);
            if (parsed >= Integer.MIN_VALUE && parsed <= 0xFFFFFFFFL) {
                return (int) (parsed & 0xFFFFFFFFL);
            }
            return fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static float round2(float val) {
        if (!Float.isFinite(val)) {
            return 0.0F;
        }
        float r = Math.round(val * 100.0F) * 0.01F;
        return r == 0.0F ? 0.0F : r;
    }
}
