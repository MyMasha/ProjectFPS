package dev.purefps.config;

import dev.purefps.core.GpuUploadBudget;
import dev.purefps.core.LightmapStateCache;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.settings.GameSettings;
import org.lwjgl.opengl.Display;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Configuration unifiée PureClient 3.5 en champs statiques directs (zéro indirection dans les boucles de rendu).
 * Partagée en temps réel avec le Launcher Bureau natif (PureClient-Launcher.exe).
 */
public final class PureFPSConfig {

    public static PureFPSProfile activeProfile = PureFPSProfile.BALANCED;
    public static boolean enabled = true;
    public static String language = "en";
    public static String audioOutputDevice = "";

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
    public static boolean borderlessFullscreen = true;
    public static boolean borderlessDwmSafe = false; // false = résolution native exacte (Independent Flip/MPO), true = +1 px Win10 legacy
    public static boolean gpuFramePacer = false;     // Opt-in : régulateur GLSync en cas de GPU saturé (<60 FPS)
    public static boolean unfocusedFpsLimiter = true;
    public static int unfocusedFpsLimit = 30;
    public static boolean showF3Stats = true;
    public static boolean fpsPacingMigrated = false;
    public static boolean fpsUncapped451Migrated = false;

    // Modules MashClient (synchronisés avec MashModules)
    public static boolean customMainMenu = true;
    public static boolean smoothClientFont = true;
    public static boolean sfxEnabled = true;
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
        if (ip == null) {
            return;
        }
        String cleanIp = ip.trim();
        if (cleanIp.isEmpty()) {
            return;
        }
        String cleanName = (name != null && !name.trim().isEmpty() && !"Minecraft Server".equalsIgnoreCase(name.trim()))
                ? name.trim()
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

    private static File configFile;
    private static long loadedFileLastModified = 0L;
    private static volatile boolean dirty = false;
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
            "limitDistantGlint", "fastScoreboard", "smartAnimations", "fastFontRenderer", "fastSkullRendering",
            "fastLightmapCoords", "disableVignette", "entityOcclusionCulling", "entityDistanceCulling",
            "fastDroppedItems", "fastItemFrames", "fastPlayerRendering", "fastSignText",
            "tileEntityFrustumCulling", "tileEntityDistanceCulling", "fastArmorStands", "fastNametags",
            "transparentNametags", "nametagDistanceCulling", "particleFrustumCulling", "fastParticlePhysics",
            "fastBlockBreakParticles", "skipClientSkylightUpdates", "borderlessFullscreen", "borderlessDwmSafe",
            "gpuFramePacer", "unfocusedFpsLimiter", "showF3Stats", "fpsPacingMigrated", "fpsUncapped451Migrated",
            "customMainMenu", "smoothClientFont", "sfxEnabled", "blackHoleMenuSound", "tntTimer",
            "hudEnabled", "hudFpsCps", "hudPing", "hudSprintStatus", "hudKeystrokes", "hudArmor",
            "toggleSprint", "sprintToggledActive", "zoomEnabled", "zoomSmoothCamera", "fullbright",
            "lowFire", "noHurtCam", "staticFov", "transparentChat"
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
        dirty = true;
    }

    public static void saveIfDirty() {
        if (dirty) {
            dirty = false;
            SAVE_EXECUTOR.execute(PureFPSConfig::save);
        }
    }

    public static void applyProfile(PureFPSProfile profile, boolean syncVanillaGameSettings) {
        if (profile == null || profile == PureFPSProfile.CUSTOM) {
            activeProfile = PureFPSProfile.CUSTOM;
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
     * Synchronise VBO, VSync et limitFramerate au démarrage du client lorsque le profil FPS ou BALANCED
     * est actif, afin d'éviter qu'un ancien plafond 120/160 FPS ou VSync dans options.txt ne bride PureClient.
     */
    public static void syncStartupGameSettingsIfNeeded() {
        if (!enabled) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        GameSettings gs = mc.gameSettings;
        boolean changed = false;

        if (OpenGlHelper.vboSupported && !gs.useVbo) {
            gs.useVbo = true;
            changed = true;
        }

        if (activeProfile != PureFPSProfile.QUALITY) {
            if (gs.enableVsync) {
                gs.enableVsync = false;
                if (Display.isCreated()) {
                    Display.setVSyncEnabled(false);
                }
                changed = true;
            }
            fpsPacingMigrated = true;
            if (!fpsUncapped451Migrated) {
                if (gs.limitFramerate <= 240) {
                    gs.limitFramerate = 260;
                    changed = true;
                }
                fpsUncapped451Migrated = true;
                markDirty();
                saveIfDirty();
            } else if (gs.limitFramerate < 60) {
                gs.limitFramerate = 260;
                changed = true;
            }
        }

        if (changed) {
            gs.saveOptions();
        }
    }

    private static void applyVanillaGraphicsForProfile(PureFPSProfile profile) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        GameSettings gs = mc.gameSettings;
        boolean prevFancy = gs.fancyGraphics;
        int prevAo = gs.ambientOcclusion;
        boolean prevVbo = gs.useVbo;
        boolean prevVsync = gs.enableVsync;

        if (OpenGlHelper.vboSupported) {
            gs.useVbo = true;
        }

        if (profile == PureFPSProfile.FPS) {
            gs.fancyGraphics = false;
            gs.ambientOcclusion = 0;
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

        if (prevVsync != gs.enableVsync && Display.isCreated()) {
            Display.setVSyncEnabled(gs.enableVsync);
        }
        if ((prevFancy != gs.fancyGraphics || prevAo != gs.ambientOcclusion || prevVbo != gs.useVbo)
                && mc.renderGlobal != null) {
            mc.renderGlobal.loadRenderers();
        }
        gs.saveOptions();
    }

    public static void refreshProfileAfterManualEdit() {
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

        LightmapStateCache.invalidate();
        GpuUploadBudget.resetFrame();
    }

    public static int resolveChunkWorkerThreads() {
        if (!enabled || !multiThreadedChunkBuild) {
            return 2;
        }
        long maxMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L);
        int maxSafeForRam = maxMb < 900L ? 2 : (maxMb < 1600L ? 3 : (maxMb < 4096L ? 6 : 8));
        if (chunkWorkerThreads > 0) {
            return clamp(chunkWorkerThreads, 2, maxSafeForRam);
        }
        int logicalCores = Runtime.getRuntime().availableProcessors();
        int auto = Math.max(2, Math.min(6, logicalCores / 2));
        return Math.min(auto, maxSafeForRam);
    }

    public static long getLoadedFileLastModified() {
        return loadedFileLastModified;
    }

    public static void init(File mcDataDir) {
        File configDir = new File(mcDataDir, "config");
        if (!configDir.exists()) {
            configDir.mkdirs();
        }
        configFile = new File(configDir, "purefps.properties");
        loadedFileLastModified = configFile.isFile() ? configFile.lastModified() : 0L;
        load();
        save();
    }

    public static void load() {
        if (configFile == null || !configFile.exists()) {
            return;
        }
        Properties props = new Properties();
        try (FileInputStream in = new FileInputStream(configFile)) {
            props.load(in);
            activeProfile = PureFPSProfile.fromString(props.getProperty("activeProfile", activeProfile.getId()));
            for (int i = 0; i < BOOL_PROPS.length; i++) {
                Field f = BOOL_FIELDS[i];
                f.setBoolean(null, getBool(props, BOOL_PROPS[i], f.getBoolean(null)));
            }
            for (IntProp p : INT_PROPS) {
                p.field.setInt(null, clamp(getInt(props, p.key, p.field.getInt(null)), p.min, p.max));
            }
            lastServerIp = props.getProperty("lastServerIp", lastServerIp).trim();
            lastServerName = props.getProperty("lastServerName", lastServerName).trim();
            String rawLang = props.getProperty("language", language).trim().toLowerCase(Locale.ROOT);
            language = rawLang.startsWith("fr") ? "fr" : "en";
            audioOutputDevice = props.getProperty("audioOutputDevice", audioOutputDevice != null ? audioOutputDevice : "").trim();

            if (props.getProperty("activeProfile") == null) {
                refreshProfileAfterManualEdit();
            }
        } catch (IOException | IllegalAccessException ignored) {
        }
    }

    public static void save() {
        synchronized (SAVE_LOCK) {
            dirty = false;
            if (configFile == null) {
                File dir = Minecraft.getMinecraft() != null ? Minecraft.getMinecraft().mcDataDir : new File(".");
                configFile = new File(new File(dir, "config"), "purefps.properties");
            }
            File parentDir = configFile.getParentFile();
            if (parentDir != null && !parentDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                parentDir.mkdirs();
            }
            Properties props = new Properties();
            props.setProperty("activeProfile", activeProfile != null ? activeProfile.getId() : PureFPSProfile.BALANCED.getId());
            props.setProperty("language", "fr".equalsIgnoreCase(language) ? "fr" : "en");
            props.setProperty("audioOutputDevice", audioOutputDevice != null ? audioOutputDevice.trim() : "");
            try {
                for (int i = 0; i < BOOL_PROPS.length; i++) {
                    props.setProperty(BOOL_PROPS[i], Boolean.toString(BOOL_FIELDS[i].getBoolean(null)));
                }
                for (IntProp p : INT_PROPS) {
                    props.setProperty(p.key, Integer.toString(p.field.getInt(null)));
                }
            } catch (IllegalAccessException ignored) {
            }
            props.setProperty("lastServerIp", lastServerIp != null ? lastServerIp : "");
            props.setProperty("lastServerName", lastServerName != null ? lastServerName : "");

            File tmpFile = new File(parentDir, configFile.getName() + ".tmp");
            if (!writeProps(props, tmpFile)) {
                writeProps(props, configFile);
                return;
            }
            try {
                try {
                    Files.move(tmpFile.toPath(), configFile.toPath(),
                            StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException atomicUnsupported) {
                    Files.move(tmpFile.toPath(), configFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (IOException moveFailed) {
                writeProps(props, configFile);
                if (tmpFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tmpFile.delete();
                }
            }
        }
    }

    private static boolean writeProps(Properties props, File target) {
        try (FileOutputStream out = new FileOutputStream(target)) {
            props.store(out, "MashClient 1.0.0 Configuration");
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean getBool(Properties props, String key, boolean def) {
        String val = props.getProperty(key);
        return val != null ? Boolean.parseBoolean(val.trim()) : def;
    }

    private static int getInt(Properties props, String key, int def) {
        String val = props.getProperty(key);
        if (val == null) return def;
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static int clamp(int val, int min, int max) {
        return val < min ? min : (val > max ? max : val);
    }
}
