package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.util.Locale;

/**
 * Détection automatique du tier matériel (LOW / MID / HIGH) au démarrage OpenGL / Vulkan Zink
 * et paramètres adaptatifs zéro-allocation pour tous les PC (iGPU, laptops, mid-range, high-end).
 * <p>
 * Tolérant aux environnements headless / JUnit : ne requiert jamais de contexte OpenGL actif.
 */
public final class AdaptivePerformanceTuner {

    public enum HardwareTier {
        LOW("low"),
        MID("mid"),
        HIGH("high");

        private final String id;

        HardwareTier(String id) {
            this.id = id;
        }

        public String getId() {
            return this.id;
        }
    }

    public enum PerformanceTierMode {
        AUTO("auto"),
        LOW("low"),
        MID("mid"),
        HIGH("high");

        private final String id;

        PerformanceTierMode(String id) {
            this.id = id;
        }

        public String getId() {
            return this.id;
        }

        public static PerformanceTierMode parseOrNull(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.trim().toLowerCase(Locale.ROOT);
            if ("auto".equals(s)) {
                return AUTO;
            }
            if ("low".equals(s) || "bas".equals(s) || "igpu".equals(s)) {
                return LOW;
            }
            if ("mid".equals(s) || "medium".equals(s) || "moyen".equals(s)) {
                return MID;
            }
            if ("high".equals(s) || "haut".equals(s) || "ultra".equals(s)) {
                return HIGH;
            }
            return null;
        }

        public static PerformanceTierMode fromString(String raw) {
            PerformanceTierMode parsed = parseOrNull(raw);
            return parsed != null ? parsed : AUTO;
        }
    }

    // Seuils heap JVM adaptés à Runtime.maxMemory() sous HotSpot Java 8
    // (-Xmx2G rapporte ~1.8–2.0 Go ; -Xmx4G rapporte ~3.55–3.85 Go).
    public static final long LOW_HEAP_MAX_BYTES = 2_150_000_000L;
    public static final long HIGH_HEAP_MIN_BYTES = 3_500_000_000L;

    private static final float FRAME_120_FPS_NS = 8_333_333.0F;
    private static final long HUD_60_HZ_NS = 16_666_667L;
    private static final long HUD_50_HZ_NS = 20_000_000L;
    private static final long HUD_40_HZ_NS = 25_000_000L;
    private static final long HUD_30_HZ_NS = 33_333_333L;

    private static volatile PerformanceTierMode modeOverride = PerformanceTierMode.AUTO;
    private static volatile HardwareTier detectedTier = null;
    private static volatile boolean glProbed = false;
    private static volatile String lastRenderer = "";
    private static volatile String lastGlVersion = "";
    private static volatile int lastCpuThreads = 0;
    private static volatile long lastMaxHeapBytes = 0L;

    private AdaptivePerformanceTuner() {
    }

    /**
     * Analyse la version OpenGL majeure.mineure (ex. "4.6.0 NVIDIA" -> 46, "3.1.0" -> 31, inconnu -> 0).
     */
    static int parseOpenGlMajorMinor(String glVersion) {
        if (glVersion == null || glVersion.isEmpty()) {
            return 0;
        }
        int len = glVersion.length();
        int i = 0;
        while (i < len && !Character.isDigit(glVersion.charAt(i))) {
            i++;
        }
        if (i >= len) {
            return 0;
        }
        int major = 0;
        while (i < len && Character.isDigit(glVersion.charAt(i))) {
            major = major * 10 + (glVersion.charAt(i) - '0');
            if (major > 99) {
                return 0;
            }
            i++;
        }
        int minor = 0;
        if (i < len && glVersion.charAt(i) == '.') {
            i++;
            if (i < len && Character.isDigit(glVersion.charAt(i))) {
                minor = glVersion.charAt(i) - '0';
            }
        }
        return major > 0 ? (major * 10 + minor) : 0;
    }

    /**
     * Identifie les GPU intégrés (Intel HD/UHD/Iris/Xe, AMD APU Radeon Graphics / Vega 3..11 / 610M..890M)
     * et les rendus logiciels (llvmpipe, GDI Generic, SwiftShader).
     * Fonctionne aussi sur la chaîne Zink ("zink Vulkan 1.3(Intel(R) UHD ...)").
     */
    public static boolean isIntegratedOrSoftwareGpu(String renderer) {
        if (renderer == null || renderer.isEmpty()) {
            return false;
        }
        String r = renderer.toLowerCase(Locale.ROOT);
        if (r.contains("gdi generic")
                || r.contains("llvmpipe")
                || r.contains("lavapipe")
                || r.contains("swiftshader")
                || r.contains("microsoft basic render")) {
            return true;
        }
        if (r.contains("intel") && !r.contains("arc")) {
            return true;
        }
        if (r.contains("radeon") || r.contains("amd")) {
            if (r.contains("vega 3") || r.contains("vega 6") || r.contains("vega 7")
                    || r.contains("vega 8") || r.contains("vega 9") || r.contains("vega 10")
                    || r.contains("vega 11")
                    || r.contains("610m") || r.contains("660m") || r.contains("680m")
                    || r.contains("740m") || r.contains("760m") || r.contains("780m")
                    || r.contains("860m") || r.contains("880m") || r.contains("890m")
                    || r.contains("radeon r2") || r.contains("radeon r3")
                    || r.contains("radeon r4") || r.contains("radeon r5")) {
                return true;
            }
            boolean hasGenericApuName = r.contains("radeon(tm) graphics")
                    || r.contains("amd radeon graphics")
                    || r.contains("radeon graphics");
            if (hasGenericApuName) {
                boolean hasDiscreteMarker = r.contains("rx ")
                        || r.contains("r9 ") || r.contains("r7 ")
                        || r.contains("pro ") || r.contains("firepro")
                        || r.contains("vega 56") || r.contains("vega 64") || r.contains(" vii")
                        || r.contains("5500") || r.contains("5600") || r.contains("5700")
                        || r.contains("6400") || r.contains("6500") || r.contains("6600")
                        || r.contains("6700") || r.contains("6800") || r.contains("6900")
                        || r.contains("7600") || r.contains("7700") || r.contains("7800")
                        || r.contains("7900") || r.contains("9070");
                if (!hasDiscreteMarker) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Classification pure (testable en JUnit hors contexte OpenGL) du matériel en LOW / MID / HIGH.
     */
    public static HardwareTier detectHardwareTier(
            String glRenderer,
            String glVersion,
            int cpuThreads,
            long maxHeapBytes,
            boolean vulkanActive
    ) {
        int glVer = parseOpenGlMajorMinor(glVersion);
        boolean integratedOrSw = isIntegratedOrSoftwareGpu(glRenderer);

        if (integratedOrSw
                || (cpuThreads > 0 && cpuThreads <= 4)
                || (maxHeapBytes > 0L && maxHeapBytes <= LOW_HEAP_MAX_BYTES)
                || (glVer > 0 && glVer < 40)) {
            return HardwareTier.LOW;
        }

        boolean hasKnownDedicatedGpu = glRenderer != null && !glRenderer.trim().isEmpty();
        boolean modernGl = (glVer >= 43) || (glVer == 0 && vulkanActive);
        if (hasKnownDedicatedGpu
                && modernGl
                && cpuThreads >= 8
                && maxHeapBytes >= HIGH_HEAP_MIN_BYTES) {
            return HardwareTier.HIGH;
        }

        return HardwareTier.MID;
    }

    /**
     * Détecte le tier matériel du PC courant (OpenGL + CPU + Heap JVM).
     * Sans contexte Display actif (headless/JUnit), s'appuie sans erreur sur CPU + Heap JVM.
     */
    public static HardwareTier detectHardwareTier() {
        HardwareTier cached = detectedTier;
        if (cached != null && glProbed) {
            return cached;
        }
        String renderer = "";
        String glVersion = "";
        boolean hasGl = false;
        boolean vulkan = false;
        try {
            if (Display.isCreated()) {
                String r = GL11.glGetString(GL11.GL_RENDERER);
                String v = GL11.glGetString(GL11.GL_VERSION);
                renderer = r != null ? r : "";
                glVersion = v != null ? v : "";
                hasGl = !renderer.isEmpty() || !glVersion.isEmpty();
                vulkan = VulkanBackendHelper.isVulkanActive();
            }
        } catch (Throwable ignored) {
            hasGl = false;
        }

        int threads = Runtime.getRuntime().availableProcessors();
        long maxHeap = Runtime.getRuntime().maxMemory();
        HardwareTier tier = detectHardwareTier(renderer, glVersion, threads, maxHeap, vulkan);

        lastRenderer = renderer;
        lastGlVersion = glVersion;
        lastCpuThreads = threads;
        lastMaxHeapBytes = maxHeap;
        detectedTier = tier;
        if (hasGl) {
            glProbed = true;
        }
        return tier;
    }

    /**
     * Appelé une fois à la création du contexte OpenGL ({@code MixinMinecraft.purefps$onDisplayCreated}).
     */
    public static void onDisplayCreated() {
        glProbed = false;
        HardwareTier tier = detectHardwareTier();
        MashLog.info("[AutoTuner] Tier matériel détecté : " + tier.name()
                + " (GPU=" + (lastRenderer.isEmpty() ? "?" : lastRenderer)
                + ", GL=" + (lastGlVersion.isEmpty() ? "?" : lastGlVersion)
                + ", CPU=" + lastCpuThreads + "t"
                + ", Heap=" + (lastMaxHeapBytes / (1024L * 1024L)) + " Mo)");
    }

    public static HardwareTier getDetectedTier() {
        HardwareTier tier = detectedTier;
        return tier != null ? tier : detectHardwareTier();
    }

    public static PerformanceTierMode getModeOverride() {
        return modeOverride;
    }

    public static void setModeOverride(PerformanceTierMode mode) {
        modeOverride = (mode != null) ? mode : PerformanceTierMode.AUTO;
    }

    public static void setModeOverride(String rawMode) {
        modeOverride = PerformanceTierMode.fromString(rawMode);
    }

    public static HardwareTier getEffectiveTier() {
        PerformanceTierMode mode = modeOverride;
        if (mode == PerformanceTierMode.LOW) {
            return HardwareTier.LOW;
        }
        if (mode == PerformanceTierMode.MID) {
            return HardwareTier.MID;
        }
        if (mode == PerformanceTierMode.HIGH) {
            return HardwareTier.HIGH;
        }
        return getDetectedTier();
    }

    public static PureFPSProfile getRecommendedProfile(HardwareTier tier) {
        if (tier == HardwareTier.LOW) {
            return PureFPSProfile.FPS;
        }
        return PureFPSProfile.BALANCED;
    }

    public static PureFPSProfile getRecommendedProfile() {
        return getRecommendedProfile(getEffectiveTier());
    }

    /**
     * Cadence de rafraîchissement HudCache adaptative :
     * - >= 120 FPS : 60 Hz (16.7 ms) sur MID/HIGH, 50 Hz (20 ms) sur LOW.
     * - < 120 FPS  : 40 Hz (25 ms) sur MID/HIGH, 30 Hz (33.3 ms) sur LOW (maximise le gain iGPU).
     */
    public static long getHudCacheRefreshNs(HardwareTier tier, float avgFrameNs) {
        boolean below120Fps = !Float.isFinite(avgFrameNs) || avgFrameNs > FRAME_120_FPS_NS;
        if (tier == HardwareTier.LOW) {
            return below120Fps ? HUD_30_HZ_NS : HUD_50_HZ_NS;
        }
        return below120Fps ? HUD_40_HZ_NS : HUD_60_HZ_NS;
    }

    public static long getHudCacheRefreshNs(float avgFrameNs) {
        return getHudCacheRefreshNs(getEffectiveTier(), avgFrameNs);
    }

    public static int getAdaptiveParticleBudget(HardwareTier tier) {
        if (tier == HardwareTier.LOW) {
            return 300;
        }
        if (tier == HardwareTier.HIGH) {
            return 1200;
        }
        return 800;
    }

    public static int getAdaptiveParticleBudget() {
        return getAdaptiveParticleBudget(getEffectiveTier());
    }

    public static int getAdaptiveEntityDistance(HardwareTier tier) {
        if (tier == HardwareTier.LOW) {
            return 48;
        }
        if (tier == HardwareTier.HIGH) {
            return 80;
        }
        return 64;
    }

    public static int getAdaptiveEntityDistance() {
        return getAdaptiveEntityDistance(getEffectiveTier());
    }

    public static int getAdaptiveTileEntityDistance(HardwareTier tier) {
        if (tier == HardwareTier.LOW) {
            return 32;
        }
        if (tier == HardwareTier.HIGH) {
            return 64;
        }
        return 48;
    }

    public static int getAdaptiveTileEntityDistance() {
        return getAdaptiveTileEntityDistance(getEffectiveTier());
    }

    /**
     * Recommande le GpuFramePacer sur les iGPU OpenGL (réduit la latence d'entrée en saturation GPU),
     * et le laisse désactivé sur MID/HIGH ou Vulkan Zink.
     */
    public static boolean shouldRecommendGpuFramePacer(HardwareTier tier, boolean vulkanActive) {
        return tier == HardwareTier.LOW && !vulkanActive;
    }

    public static boolean shouldRecommendGpuFramePacer() {
        return shouldRecommendGpuFramePacer(getEffectiveTier(), VulkanBackendHelper.isVulkanActive());
    }

    public static long getGpuFramePacerThresholdNs(HardwareTier tier) {
        return tier == HardwareTier.LOW ? 11_111_111L : 16_666_667L;
    }

    public static boolean isEnabled() {
        return PureFPSConfig.enabled;
    }

    public static void resetForTest() {
        modeOverride = PerformanceTierMode.AUTO;
        detectedTier = null;
        glProbed = false;
        lastRenderer = "";
        lastGlVersion = "";
        lastCpuThreads = 0;
        lastMaxHeapBytes = 0L;
    }
}
