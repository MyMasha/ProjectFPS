package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.util.IChatComponent;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Profiler de frames live basse latence (zéro allocation / zéro I/O disque pendant la capture).
 * Totalement inactif (ENABLED == false) si -Dpurefps.liveProfOut n'est pas fourni.
 */
public final class LiveFrameProfiler {

    private static final String OUT_PATH_RAW = System.getProperty("purefps.liveProfOut", "").trim();
    public static final boolean ENABLED = !OUT_PATH_RAW.isEmpty();
    public static final boolean UNCAPPED = ENABLED && parseBoolProp("purefps.liveProfUncapped", false);

    private static final int CAPACITY = 32768;

    private static final int STATE_WARMUP = 0;
    private static final int STATE_CAPTURING = 1;
    private static final int STATE_DONE = 2;

    private static final String CSV_PATH;
    private static final String SUMMARY_PATH;
    private static final int WARMUP_SEC;
    private static final int CAPTURE_SEC;
    private static final int TIMEOUT_SEC;
    private static final boolean AUTO_EXIT;
    private static final long WARMUP_NS;
    private static final long CAPTURE_NS;
    private static final long TIMEOUT_NS;
    private static final long INIT_NANO_TIME;

    private static final Runtime RUNTIME = Runtime.getRuntime();
    private static final GarbageCollectorMXBean[] GC_BEANS;

    // Tableaux primitifs pré-alloués uniquement si ENABLED == true
    private static final long[] FRAME_TOTAL_NS;
    private static final long[] RUN_TICK_NS;
    private static final long[] SETUP_TERRAIN_NS;
    private static final long[] UPDATE_CHUNKS_NS;
    private static final long[] TERRAIN_SOLID_NS;
    private static final long[] TERRAIN_CUTOUT_NS;
    private static final long[] TERRAIN_TRANSLUCENT_NS;
    private static final long[] ENTITIES_PASS0_NS;
    private static final long[] ENTITIES_PASS1_NS;
    private static final long[] TILE_ENTITIES_NS;
    private static final long[] SHADOWS_CPU_NS;
    private static final long[] SHADOWS_GPU_NS;
    private static final long[] NAMETAGS_CPU_NS;
    private static final long[] NAMETAGS_GPU_NS;
    private static final long[] PARTICLES_NS;
    private static final long[] SKY_WEATHER_NS;
    private static final long[] HUD_GUI_NS;
    private static final long[] SWAP_BUFFERS_NS;

    private static final byte[] ACTIVE_WINDOW;
    private static final int[] LOADED_ENTITIES;
    private static final int[] RENDERED_ENTITIES;
    private static final int[] LOADED_TILE_ENTITIES;
    private static final int[] CHUNKS_RENDERED;
    private static final int[] MULTI_DRAWS;
    private static final int[] CULLED_ENTITIES;
    private static final int[] CULLED_TILE_ENTITIES;
    private static final int[] USED_HEAP_MB;
    private static final int[] GC_COUNT_DELTA;
    private static final int[] GC_TIME_MS_DELTA;

    static {
        if (ENABLED) {
            CSV_PATH = OUT_PATH_RAW;
            SUMMARY_PATH = deriveSummaryPath(OUT_PATH_RAW);
            WARMUP_SEC = parseIntProp("purefps.liveProfWarmupSec", 6, 0, 600);
            CAPTURE_SEC = parseIntProp("purefps.liveProfSeconds", 25, 1, 3600);
            TIMEOUT_SEC = parseIntProp("purefps.liveProfTimeoutSec", 75, 1, 7200);
            AUTO_EXIT = parseBoolProp("purefps.liveProfAutoExit", false);
            WARMUP_NS = WARMUP_SEC * 1_000_000_000L;
            CAPTURE_NS = CAPTURE_SEC * 1_000_000_000L;
            TIMEOUT_NS = TIMEOUT_SEC * 1_000_000_000L;
            INIT_NANO_TIME = System.nanoTime();

            List<GarbageCollectorMXBean> beans = ManagementFactory.getGarbageCollectorMXBeans();
            GC_BEANS = beans != null ? beans.toArray(new GarbageCollectorMXBean[0]) : new GarbageCollectorMXBean[0];

            FRAME_TOTAL_NS = new long[CAPACITY];
            RUN_TICK_NS = new long[CAPACITY];
            SETUP_TERRAIN_NS = new long[CAPACITY];
            UPDATE_CHUNKS_NS = new long[CAPACITY];
            TERRAIN_SOLID_NS = new long[CAPACITY];
            TERRAIN_CUTOUT_NS = new long[CAPACITY];
            TERRAIN_TRANSLUCENT_NS = new long[CAPACITY];
            ENTITIES_PASS0_NS = new long[CAPACITY];
            ENTITIES_PASS1_NS = new long[CAPACITY];
            TILE_ENTITIES_NS = new long[CAPACITY];
            SHADOWS_CPU_NS = new long[CAPACITY];
            SHADOWS_GPU_NS = new long[CAPACITY];
            NAMETAGS_CPU_NS = new long[CAPACITY];
            NAMETAGS_GPU_NS = new long[CAPACITY];
            PARTICLES_NS = new long[CAPACITY];
            SKY_WEATHER_NS = new long[CAPACITY];
            HUD_GUI_NS = new long[CAPACITY];
            SWAP_BUFFERS_NS = new long[CAPACITY];

            ACTIVE_WINDOW = new byte[CAPACITY];
            LOADED_ENTITIES = new int[CAPACITY];
            RENDERED_ENTITIES = new int[CAPACITY];
            LOADED_TILE_ENTITIES = new int[CAPACITY];
            CHUNKS_RENDERED = new int[CAPACITY];
            MULTI_DRAWS = new int[CAPACITY];
            CULLED_ENTITIES = new int[CAPACITY];
            CULLED_TILE_ENTITIES = new int[CAPACITY];
            USED_HEAP_MB = new int[CAPACITY];
            GC_COUNT_DELTA = new int[CAPACITY];
            GC_TIME_MS_DELTA = new int[CAPACITY];

            System.out.println("[LiveProf] Enabled out=" + CSV_PATH
                    + " warmupSec=" + WARMUP_SEC
                    + " seconds=" + CAPTURE_SEC
                    + " timeoutSec=" + TIMEOUT_SEC
                    + " autoExit=" + AUTO_EXIT
                    + " uncapped=" + UNCAPPED);

            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    flushOnce();
                }
            }, "PureFPS-LiveProf-Flush"));
        } else {
            CSV_PATH = "";
            SUMMARY_PATH = "";
            WARMUP_SEC = 0;
            CAPTURE_SEC = 0;
            TIMEOUT_SEC = 0;
            AUTO_EXIT = false;
            WARMUP_NS = 0L;
            CAPTURE_NS = 0L;
            TIMEOUT_NS = 0L;
            INIT_NANO_TIME = 0L;
            GC_BEANS = null;

            FRAME_TOTAL_NS = null;
            RUN_TICK_NS = null;
            SETUP_TERRAIN_NS = null;
            UPDATE_CHUNKS_NS = null;
            TERRAIN_SOLID_NS = null;
            TERRAIN_CUTOUT_NS = null;
            TERRAIN_TRANSLUCENT_NS = null;
            ENTITIES_PASS0_NS = null;
            ENTITIES_PASS1_NS = null;
            TILE_ENTITIES_NS = null;
            SHADOWS_CPU_NS = null;
            SHADOWS_GPU_NS = null;
            NAMETAGS_CPU_NS = null;
            NAMETAGS_GPU_NS = null;
            PARTICLES_NS = null;
            SKY_WEATHER_NS = null;
            HUD_GUI_NS = null;
            SWAP_BUFFERS_NS = null;

            ACTIVE_WINDOW = null;
            LOADED_ENTITIES = null;
            RENDERED_ENTITIES = null;
            LOADED_TILE_ENTITIES = null;
            CHUNKS_RENDERED = null;
            MULTI_DRAWS = null;
            CULLED_ENTITIES = null;
            CULLED_TILE_ENTITIES = null;
            USED_HEAP_MB = null;
            GC_COUNT_DELTA = null;
            GC_TIME_MS_DELTA = null;
        }
    }

    // État runtime (publié via volatile pour lecture sûre depuis le shutdown hook JVM)
    private static volatile int state = STATE_WARMUP;
    private static volatile int frameCount = 0;
    private static long timeoutStartNs = 0L;
    private static boolean timeoutAnchoredOnWorld = false;
    private static long warmupStartNs = 0L;
    private static volatile long captureStartNs = 0L;
    private static volatile long captureEndNs = 0L;
    private static long frameStartNs = 0L;
    private static WorldClient lastWorld = null;
    private static GuiScreen lastScreen = null;
    private static boolean hasLoggedInitialScreen = false;
    private static boolean disconnectedHandled = false;
    private static boolean exitRequested = false;
    private static boolean captureDoneLogged = false;
    private static volatile boolean flushed = false;
    private static volatile String endReason = "";
    private static volatile String disconnectReason = "";
    private static volatile String disconnectMessage = "";
    private static volatile String glRenderer = "unknown";
    private static volatile boolean glRendererQueried = false;
    private static volatile int lastWidth = 0;
    private static volatile int lastHeight = 0;

    private static long prevGcCount = 0L;
    private static long prevGcTimeMs = 0L;

    // Accumulateurs de la frame courante
    private static long curRunTickNs = 0L;
    private static long curSetupTerrainNs = 0L;
    private static long curUpdateChunksNs = 0L;
    private static long curTerrainSolidNs = 0L;
    private static long curTerrainCutoutNs = 0L;
    private static long curTerrainTranslucentNs = 0L;
    private static long curEntitiesPass0Ns = 0L;
    private static long curEntitiesPass1Ns = 0L;
    private static long curTileEntitiesNs = 0L;
    private static long curShadowsCpuNs = 0L;
    private static long curShadowsGpuNs = 0L;
    private static long curNametagsCpuNs = 0L;
    private static long curNametagsGpuNs = 0L;
    private static long curParticlesNs = 0L;
    private static long curSkyWeatherNs = 0L;
    private static long curHudGuiNs = 0L;
    private static long curSwapBuffersNs = 0L;
    private static int curRenderedEntities = 0;
    private static int curChunksRendered = 0;
    private static int nametagCpuDepth = 0;

    private LiveFrameProfiler() {
    }

    private static String deriveSummaryPath(String csvPath) {
        if (csvPath.length() >= 4 && csvPath.regionMatches(true, csvPath.length() - 4, ".csv", 0, 4)) {
            return csvPath.substring(0, csvPath.length() - 4) + "_summary.txt";
        }
        return csvPath + "_summary.txt";
    }

    private static int parseIntProp(String key, int def, int min, int max) {
        String raw = System.getProperty(key);
        if (raw == null || raw.trim().isEmpty()) {
            return def;
        }
        try {
            int val = Integer.parseInt(raw.trim());
            if (val < min) return min;
            if (val > max) return max;
            return val;
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static boolean parseBoolProp(String key, boolean def) {
        String raw = System.getProperty(key);
        if (raw == null || raw.trim().isEmpty()) {
            return def;
        }
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) {
            return true;
        }
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) {
            return false;
        }
        return def;
    }

    private static void resetFrameAccumulators() {
        curRunTickNs = 0L;
        curSetupTerrainNs = 0L;
        curUpdateChunksNs = 0L;
        curTerrainSolidNs = 0L;
        curTerrainCutoutNs = 0L;
        curTerrainTranslucentNs = 0L;
        curEntitiesPass0Ns = 0L;
        curEntitiesPass1Ns = 0L;
        curTileEntitiesNs = 0L;
        curShadowsCpuNs = 0L;
        curShadowsGpuNs = 0L;
        curNametagsCpuNs = 0L;
        curNametagsGpuNs = 0L;
        curParticlesNs = 0L;
        curSkyWeatherNs = 0L;
        curHudGuiNs = 0L;
        curSwapBuffersNs = 0L;
        curRenderedEntities = 0;
        curChunksRendered = 0;
        nametagCpuDepth = 0;
    }

    private static void queryGlRendererOnce(Minecraft mc) {
        if (glRendererQueried || mc == null) {
            return;
        }
        try {
            // Strictement restreint au thread principal OpenGL (jamais depuis le shutdown hook JVM !)
            if (!mc.isCallingFromMinecraftThread() || !Display.isCreated()) {
                return;
            }
            String r = GL11.glGetString(GL11.GL_RENDERER);
            if (r != null && !r.isEmpty()) {
                glRenderer = r;
                glRendererQueried = true;
            }
        } catch (Throwable ignored) {
        }
    }

    private static long pollTotalGcCount() {
        long total = 0L;
        GarbageCollectorMXBean[] beans = GC_BEANS;
        if (beans != null) {
            for (int i = 0; i < beans.length; i++) {
                long c = beans[i].getCollectionCount();
                if (c > 0L) {
                    total += c;
                }
            }
        }
        return total;
    }

    private static long pollTotalGcTimeMs() {
        long total = 0L;
        GarbageCollectorMXBean[] beans = GC_BEANS;
        if (beans != null) {
            for (int i = 0; i < beans.length; i++) {
                long t = beans[i].getCollectionTime();
                if (t > 0L) {
                    total += t;
                }
            }
        }
        return total;
    }

    public static void onFrameStart() {
        if (!ENABLED) {
            return;
        }
        resetFrameAccumulators();
        frameStartNs = System.nanoTime();
    }

    public static void addRunTickNs(long ns) {
        if (ENABLED && ns > 0L) {
            curRunTickNs += ns;
        }
    }

    public static void addSetupTerrainNs(long ns) {
        if (ENABLED && ns > 0L) {
            curSetupTerrainNs += ns;
        }
    }

    public static void addUpdateChunksNs(long ns) {
        if (ENABLED && ns > 0L) {
            curUpdateChunksNs += ns;
        }
    }

    public static void addTerrainSolidNs(long ns) {
        if (ENABLED && ns > 0L) {
            curTerrainSolidNs += ns;
        }
    }

    public static void addTerrainCutoutNs(long ns) {
        if (ENABLED && ns > 0L) {
            curTerrainCutoutNs += ns;
        }
    }

    public static void addTerrainTranslucentNs(long ns) {
        if (ENABLED && ns > 0L) {
            curTerrainTranslucentNs += ns;
        }
    }

    public static void addEntitiesPass0Ns(long ns) {
        if (ENABLED && ns > 0L) {
            curEntitiesPass0Ns += ns;
        }
    }

    public static void addEntitiesPass1Ns(long ns) {
        if (ENABLED && ns > 0L) {
            curEntitiesPass1Ns += ns;
        }
    }

    public static void addTileEntitiesNs(long ns) {
        if (ENABLED && ns > 0L) {
            curTileEntitiesNs += ns;
        }
    }

    public static void addShadowsCpuNs(long ns) {
        if (ENABLED && ns > 0L) {
            curShadowsCpuNs += ns;
        }
    }

    public static void addShadowsGpuNs(long ns) {
        if (ENABLED && ns > 0L) {
            curShadowsGpuNs += ns;
        }
    }

    public static long enterNametagCpu() {
        if (!ENABLED) {
            return 0L;
        }
        if (nametagCpuDepth++ == 0) {
            return System.nanoTime();
        }
        return 0L;
    }

    public static void exitNametagCpu(long startNs) {
        if (!ENABLED) {
            return;
        }
        if (nametagCpuDepth > 0) {
            nametagCpuDepth--;
        }
        if (nametagCpuDepth == 0 && startNs != 0L) {
            long elapsed = System.nanoTime() - startNs;
            if (elapsed > 0L) {
                curNametagsCpuNs += elapsed;
            }
        }
    }

    public static void addNametagsGpuNs(long ns) {
        if (ENABLED && ns > 0L) {
            curNametagsGpuNs += ns;
        }
    }

    public static void addParticlesNs(long ns) {
        if (ENABLED && ns > 0L) {
            curParticlesNs += ns;
        }
    }

    public static void addSkyWeatherNs(long ns) {
        if (ENABLED && ns > 0L) {
            curSkyWeatherNs += ns;
        }
    }

    public static void addHudGuiNs(long ns) {
        if (ENABLED && ns > 0L) {
            curHudGuiNs += ns;
        }
    }

    public static void addSwapBuffersNs(long ns) {
        if (ENABLED && ns > 0L) {
            curSwapBuffersNs += ns;
        }
    }

    public static void setRenderedEntities(int count) {
        if (ENABLED) {
            curRenderedEntities = count;
        }
    }

    public static void setChunksRendered(int count) {
        if (ENABLED) {
            curChunksRendered = count;
        }
    }

    public static void onFrameEnd(Minecraft mc) {
        if (!ENABLED || mc == null) {
            return;
        }
        long nowNs = System.nanoTime();
        long startNs = frameStartNs;
        frameStartNs = 0L;

        lastWidth = mc.displayWidth;
        lastHeight = mc.displayHeight;
        if (!glRendererQueried) {
            queryGlRendererOnce(mc);
        }

        GuiScreen screen = mc.currentScreen;
        if (!hasLoggedInitialScreen || screen != lastScreen) {
            hasLoggedInitialScreen = true;
            lastScreen = screen;
            String screenName = screen != null ? screen.getClass().getName() : "none";
            System.out.println("[LiveProf] Screen: " + screenName);

            if (screen instanceof GuiDisconnected && !disconnectedHandled) {
                disconnectedHandled = true;
                handleDisconnected(mc, (GuiDisconnected) screen);
                return;
            }
        }

        if (state == STATE_DONE || flushed) {
            return;
        }

        // Démarre l'ancre timeout après le démarrage réel du rendu (et ré-ancre à l'entrée en monde)
        if (timeoutStartNs == 0L) {
            timeoutStartNs = nowNs;
        }
        WorldClient currentWorld = mc.theWorld;
        if (!timeoutAnchoredOnWorld && currentWorld != null && mc.thePlayer != null) {
            timeoutAnchoredOnWorld = true;
            timeoutStartNs = nowNs;
        }

        if ((nowNs - timeoutStartNs) >= TIMEOUT_NS) {
            finishCapture(mc, nowNs, "timeout");
            return;
        }

        if (state == STATE_WARMUP) {
            if (currentWorld == null || mc.thePlayer == null || screen != null) {
                warmupStartNs = 0L;
                lastWorld = currentWorld;
                return;
            }
            if (currentWorld != lastWorld || warmupStartNs == 0L) {
                lastWorld = currentWorld;
                warmupStartNs = nowNs;
                return;
            }
            if ((nowNs - warmupStartNs) >= WARMUP_NS) {
                frameCount = 0;
                captureStartNs = nowNs;
                prevGcCount = pollTotalGcCount();
                prevGcTimeMs = pollTotalGcTimeMs();
                state = STATE_CAPTURING;
                System.out.println("[LiveProf] CAPTURE_START warmupSec=" + WARMUP_SEC + " captureSec=" + CAPTURE_SEC);
            }
            return;
        }

        // STATE_CAPTURING : 0 allocation, 0 I/O ; ignore les frames menu/GUI afin de ne pas polluer les stats monde
        int curCount = frameCount;
        if (startNs != 0L && curCount < CAPACITY && screen == null && currentWorld != null && mc.thePlayer != null) {
            int idx = curCount;
            long totalNs = nowNs - startNs;
            if (totalNs < 0L) {
                totalNs = 0L;
            }
            FRAME_TOTAL_NS[idx] = totalNs;
            RUN_TICK_NS[idx] = curRunTickNs;
            SETUP_TERRAIN_NS[idx] = curSetupTerrainNs;
            UPDATE_CHUNKS_NS[idx] = curUpdateChunksNs;
            TERRAIN_SOLID_NS[idx] = curTerrainSolidNs;
            TERRAIN_CUTOUT_NS[idx] = curTerrainCutoutNs;
            TERRAIN_TRANSLUCENT_NS[idx] = curTerrainTranslucentNs;
            ENTITIES_PASS0_NS[idx] = curEntitiesPass0Ns;
            ENTITIES_PASS1_NS[idx] = curEntitiesPass1Ns;
            TILE_ENTITIES_NS[idx] = curTileEntitiesNs;
            SHADOWS_CPU_NS[idx] = curShadowsCpuNs;
            SHADOWS_GPU_NS[idx] = curShadowsGpuNs;
            NAMETAGS_CPU_NS[idx] = curNametagsCpuNs;
            NAMETAGS_GPU_NS[idx] = curNametagsGpuNs;
            PARTICLES_NS[idx] = curParticlesNs;
            SKY_WEATHER_NS[idx] = curSkyWeatherNs;
            HUD_GUI_NS[idx] = curHudGuiNs;
            SWAP_BUFFERS_NS[idx] = curSwapBuffersNs;

            ACTIVE_WINDOW[idx] = BorderlessWindowHelper.isCachedDisplayActive() ? (byte) 1 : (byte) 0;
            LOADED_ENTITIES[idx] = currentWorld.loadedEntityList != null ? currentWorld.loadedEntityList.size() : 0;
            RENDERED_ENTITIES[idx] = curRenderedEntities;
            LOADED_TILE_ENTITIES[idx] = currentWorld.loadedTileEntityList != null ? currentWorld.loadedTileEntityList.size() : 0;
            CHUNKS_RENDERED[idx] = curChunksRendered;
            MULTI_DRAWS[idx] = PureFPSConfig.multiDrawsLastFrame;
            CULLED_ENTITIES[idx] = PureFPSConfig.culledEntitiesLastFrame;
            CULLED_TILE_ENTITIES[idx] = PureFPSConfig.culledTileEntitiesLastFrame;
            USED_HEAP_MB[idx] = (int) ((RUNTIME.totalMemory() - RUNTIME.freeMemory()) >>> 20);

            long gcCountNow = pollTotalGcCount();
            long gcTimeNow = pollTotalGcTimeMs();
            GC_COUNT_DELTA[idx] = (int) Math.max(0L, gcCountNow - prevGcCount);
            GC_TIME_MS_DELTA[idx] = (int) Math.max(0L, gcTimeNow - prevGcTimeMs);
            prevGcCount = gcCountNow;
            prevGcTimeMs = gcTimeNow;

            // Publication volatile APRÈS l'écriture complète de tous les tableaux de la frame idx (happens-before JMM)
            frameCount = idx + 1;
            curCount = idx + 1;
        }

        if (curCount >= CAPACITY) {
            finishCapture(mc, nowNs, "cap");
        } else if ((nowNs - captureStartNs) >= CAPTURE_NS) {
            finishCapture(mc, nowNs, "ok");
        }
    }

    private static void handleDisconnected(Minecraft mc, GuiDisconnected gui) {
        String reason = readStringField(gui, "reason", "field_146306_a");
        String message = readChatComponentField(gui, "message", "field_146304_f");
        disconnectReason = reason;
        disconnectMessage = message;
        System.out.println("[LiveProf] DISCONNECTED reason=" + reason + " message=" + message);

        if (state != STATE_DONE) {
            state = STATE_DONE;
            captureEndNs = System.nanoTime();
            endReason = "disconnected";
            logCaptureDone();
        }
        flushOnce();
        if (AUTO_EXIT && !exitRequested) {
            exitRequested = true;
            try {
                mc.shutdown();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void finishCapture(Minecraft mc, long nowNs, String reason) {
        if (state == STATE_DONE) {
            return;
        }
        state = STATE_DONE;
        captureEndNs = nowNs;
        endReason = reason;
        logCaptureDone();
        flushOnce();
        if (AUTO_EXIT && !exitRequested) {
            exitRequested = true;
            disconnectAndShutdown(mc);
        }
    }

    private static void logCaptureDone() {
        if (!captureDoneLogged) {
            captureDoneLogged = true;
            System.out.println("[LiveProf] CAPTURE_DONE frames=" + frameCount + " reason=" + endReason);
        }
    }

    private static void disconnectAndShutdown(Minecraft mc) {
        try {
            if (mc.theWorld != null) {
                mc.theWorld.sendQuittingDisconnectingPacket();
                mc.loadWorld(null);
            }
        } catch (Throwable ignored) {
        }
        try {
            mc.shutdown();
        } catch (Throwable ignored) {
        }
    }

    private static Field findField(Class<?> cls, String primary, String fallback) {
        try {
            Field f = cls.getDeclaredField(primary);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
        }
        try {
            Field f = cls.getDeclaredField(fallback);
            f.setAccessible(true);
            return f;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String readStringField(Object target, String primary, String fallback) {
        try {
            Field f = findField(target.getClass(), primary, fallback);
            if (f != null) {
                Object v = f.get(target);
                return v != null ? String.valueOf(v) : "";
            }
        } catch (Throwable ignored) {
        }
        return "<unavailable>";
    }

    private static String readChatComponentField(Object target, String primary, String fallback) {
        try {
            Field f = findField(target.getClass(), primary, fallback);
            if (f != null) {
                Object v = f.get(target);
                if (v == null) {
                    return "";
                }
                if (v instanceof IChatComponent) {
                    IChatComponent cc = (IChatComponent) v;
                    String formatted = cc.getFormattedText();
                    if (formatted != null && !formatted.isEmpty()) {
                        return formatted;
                    }
                    String unformatted = cc.getUnformattedText();
                    if (unformatted != null) {
                        return unformatted;
                    }
                }
                return String.valueOf(v);
            }
        } catch (Throwable ignored) {
        }
        return "<unavailable>";
    }

    public static synchronized void flushOnce() {
        if (!ENABLED || flushed) {
            return;
        }
        flushed = true;
        if (state != STATE_DONE) {
            state = STATE_DONE;
            captureEndNs = System.nanoTime();
            if (endReason.isEmpty()) {
                endReason = "shutdown";
            }
            logCaptureDone();
        }
        // Ne jamais appeler GL11.glGetString depuis le shutdown hook hors thread OpenGL
        if (!glRendererQueried) {
            try {
                queryGlRendererOnce(Minecraft.getMinecraft());
            } catch (Throwable ignored) {
            }
        }

        int n = Math.min(frameCount, CAPACITY);
        try {
            if (n > 0) {
                writeCsv(n);
            }
        } catch (Throwable t) {
            System.out.println("[LiveProf] ERROR writing CSV: " + t.getMessage());
        }
        try {
            writeSummary(n);
        } catch (Throwable t) {
            System.out.println("[LiveProf] ERROR writing summary: " + t.getMessage());
        }
    }

    private static void ensureParentDir(File file) {
        File parent = file.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
    }

    private static void writeCsv(int n) throws IOException {
        File file = new File(CSV_PATH);
        ensureParentDir(file);
        try (BufferedWriter w = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8), 65536)) {
            w.write("frame,frameTotalNs,runTickNs,setupTerrainNs,updateChunksNs,terrainSolidNs,terrainCutoutNs,"
                    + "terrainTranslucentNs,entitiesPass0Ns,entitiesPass1Ns,tileEntitiesNs,shadowsCpuNs,shadowsGpuNs,"
                    + "nametagsCpuNs,nametagsGpuNs,particlesNs,skyWeatherNs,hudGuiNs,swapBuffersNs,activeWindow,"
                    + "loadedEntities,renderedEntities,loadedTileEntities,chunksRendered,multiDraws,culledEntities,"
                    + "culledTileEntities,usedHeapMb,gcCountDelta,gcTimeMsDelta\n");
            StringBuilder sb = new StringBuilder(256);
            for (int i = 0; i < n; i++) {
                sb.setLength(0);
                sb.append(i).append(',')
                        .append(FRAME_TOTAL_NS[i]).append(',')
                        .append(RUN_TICK_NS[i]).append(',')
                        .append(SETUP_TERRAIN_NS[i]).append(',')
                        .append(UPDATE_CHUNKS_NS[i]).append(',')
                        .append(TERRAIN_SOLID_NS[i]).append(',')
                        .append(TERRAIN_CUTOUT_NS[i]).append(',')
                        .append(TERRAIN_TRANSLUCENT_NS[i]).append(',')
                        .append(ENTITIES_PASS0_NS[i]).append(',')
                        .append(ENTITIES_PASS1_NS[i]).append(',')
                        .append(TILE_ENTITIES_NS[i]).append(',')
                        .append(SHADOWS_CPU_NS[i]).append(',')
                        .append(SHADOWS_GPU_NS[i]).append(',')
                        .append(NAMETAGS_CPU_NS[i]).append(',')
                        .append(NAMETAGS_GPU_NS[i]).append(',')
                        .append(PARTICLES_NS[i]).append(',')
                        .append(SKY_WEATHER_NS[i]).append(',')
                        .append(HUD_GUI_NS[i]).append(',')
                        .append(SWAP_BUFFERS_NS[i]).append(',')
                        .append(ACTIVE_WINDOW[i]).append(',')
                        .append(LOADED_ENTITIES[i]).append(',')
                        .append(RENDERED_ENTITIES[i]).append(',')
                        .append(LOADED_TILE_ENTITIES[i]).append(',')
                        .append(CHUNKS_RENDERED[i]).append(',')
                        .append(MULTI_DRAWS[i]).append(',')
                        .append(CULLED_ENTITIES[i]).append(',')
                        .append(CULLED_TILE_ENTITIES[i]).append(',')
                        .append(USED_HEAP_MB[i]).append(',')
                        .append(GC_COUNT_DELTA[i]).append(',')
                        .append(GC_TIME_MS_DELTA[i]).append('\n');
                w.write(sb.toString());
            }
        }
    }

    private static final class PhaseStat {
        final String name;
        final double avgNs;
        final long p95Ns;
        final long p99Ns;
        final double pct;

        PhaseStat(String name, double avgNs, long p95Ns, long p99Ns, double pct) {
            this.name = name;
            this.avgNs = avgNs;
            this.p95Ns = p95Ns;
            this.p99Ns = p99Ns;
            this.pct = pct;
        }
    }

    private static PhaseStat computePhase(String name, long[] raw, int n, double avgFrameNs) {
        long[] sorted = Arrays.copyOf(raw, n);
        Arrays.sort(sorted);
        long sum = 0L;
        for (int i = 0; i < n; i++) {
            sum += sorted[i];
        }
        double avg = (double) sum / (double) n;
        long p95 = percentile(sorted, 0.95);
        long p99 = percentile(sorted, 0.99);
        double pct = avgFrameNs > 0.0 ? (avg * 100.0 / avgFrameNs) : 0.0;
        return new PhaseStat(name, avg, p95, p99, pct);
    }

    private static long percentile(long[] sortedAsc, double p) {
        int n = sortedAsc.length;
        if (n == 0) {
            return 0L;
        }
        int idx = (int) Math.ceil(p * n) - 1;
        if (idx < 0) idx = 0;
        if (idx >= n) idx = n - 1;
        return sortedAsc[idx];
    }

    private static double slowestAvgNs(long[] sortedAsc, double fraction) {
        int n = sortedAsc.length;
        if (n == 0) {
            return 0.0;
        }
        int count = Math.max(1, (int) Math.ceil(n * fraction));
        if (count > n) count = n;
        long sum = 0L;
        for (int i = n - count; i < n; i++) {
            sum += sortedAsc[i];
        }
        return (double) sum / (double) count;
    }

    private static double nsToFps(double ns) {
        return ns > 0.0 ? (1_000_000_000.0 / ns) : 0.0;
    }

    private static double avgInt(int[] arr, int n) {
        long sum = 0L;
        for (int i = 0; i < n; i++) {
            sum += arr[i];
        }
        return (double) sum / (double) n;
    }

    private static void writeSummary(int n) throws IOException {
        File file = new File(SUMMARY_PATH);
        ensureParentDir(file);
        try (BufferedWriter w = new BufferedWriter(
                new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8), 16384)) {
            w.write("=== PureFPS LiveFrameProfiler Summary ===\n");
            w.write(String.format(Locale.ROOT, "csv=%s%n", CSV_PATH));
            w.write(String.format(Locale.ROOT, "frames=%d reason=%s%n", n, endReason));
            w.write(String.format(Locale.ROOT, "warmupSec=%d captureSec=%d timeoutSec=%d autoExit=%s uncapped=%s%n",
                    WARMUP_SEC, CAPTURE_SEC, TIMEOUT_SEC, Boolean.toString(AUTO_EXIT), Boolean.toString(UNCAPPED)));
            if (captureStartNs != 0L && captureEndNs > captureStartNs) {
                w.write(String.format(Locale.ROOT, "wallCaptureSec=%.3f%n", (captureEndNs - captureStartNs) * 1.0e-9));
            }
            w.write(String.format(Locale.ROOT, "resolution=%dx%d%n", lastWidth, lastHeight));
            w.write(String.format(Locale.ROOT, "GL_RENDERER=%s%n", glRenderer));
            if (!disconnectReason.isEmpty() || !disconnectMessage.isEmpty()) {
                w.write(String.format(Locale.ROOT, "disconnectReason=%s%n", disconnectReason));
                w.write(String.format(Locale.ROOT, "disconnectMessage=%s%n", disconnectMessage));
            }

            if (n > 0) {
                long[] totalSorted = Arrays.copyOf(FRAME_TOTAL_NS, n);
                Arrays.sort(totalSorted);
                long totalSumNs = 0L;
                int activeFrames = 0;
                int maxHeap = 0;
                long gcCountTotal = 0L;
                long gcTimeTotal = 0L;
                for (int i = 0; i < n; i++) {
                    totalSumNs += totalSorted[i];
                    if (ACTIVE_WINDOW[i] != 0) activeFrames++;
                    if (USED_HEAP_MB[i] > maxHeap) maxHeap = USED_HEAP_MB[i];
                    gcCountTotal += GC_COUNT_DELTA[i];
                    gcTimeTotal += GC_TIME_MS_DELTA[i];
                }

                double avgFrameNs = (double) totalSumNs / (double) n;
                double minFrameNs = totalSorted[0];
                double maxFrameNs = totalSorted[n - 1];
                double p50Ns = percentile(totalSorted, 0.50);
                double p95Ns = percentile(totalSorted, 0.95);
                double p99Ns = percentile(totalSorted, 0.99);
                double low1Ns = slowestAvgNs(totalSorted, 0.01);
                double low01Ns = slowestAvgNs(totalSorted, 0.001);

                w.write("\n--- Frame Time / FPS ---\n");
                w.write(String.format(Locale.ROOT, "activeWindow%%=%.2f%%%n", activeFrames * 100.0 / n));
                w.write(String.format(Locale.ROOT, "FPS avg=%.2f min=%.2f max=%.2f p50=%.2f p95=%.2f p99=%.2f 1%%low=%.2f 0.1%%low=%.2f%n",
                        nsToFps(avgFrameNs),
                        nsToFps(maxFrameNs),
                        nsToFps(minFrameNs),
                        nsToFps(p50Ns),
                        nsToFps(p95Ns),
                        nsToFps(p99Ns),
                        nsToFps(low1Ns),
                        nsToFps(low01Ns)));
                w.write(String.format(Locale.ROOT, "FrameMs avg=%.3f min=%.3f max=%.3f p50=%.3f p95=%.3f p99=%.3f%n",
                        avgFrameNs / 1_000_000.0,
                        minFrameNs / 1_000_000.0,
                        maxFrameNs / 1_000_000.0,
                        p50Ns / 1_000_000.0,
                        p95Ns / 1_000_000.0,
                        p99Ns / 1_000_000.0));

                PhaseStat[] phases = new PhaseStat[] {
                        computePhase("runTick", RUN_TICK_NS, n, avgFrameNs),
                        computePhase("setupTerrain", SETUP_TERRAIN_NS, n, avgFrameNs),
                        computePhase("updateChunks", UPDATE_CHUNKS_NS, n, avgFrameNs),
                        computePhase("terrainSolid", TERRAIN_SOLID_NS, n, avgFrameNs),
                        computePhase("terrainCutout", TERRAIN_CUTOUT_NS, n, avgFrameNs),
                        computePhase("terrainTranslucent", TERRAIN_TRANSLUCENT_NS, n, avgFrameNs),
                        computePhase("entitiesPass0", ENTITIES_PASS0_NS, n, avgFrameNs),
                        computePhase("entitiesPass1", ENTITIES_PASS1_NS, n, avgFrameNs),
                        computePhase("tileEntities", TILE_ENTITIES_NS, n, avgFrameNs),
                        computePhase("shadowsCpu", SHADOWS_CPU_NS, n, avgFrameNs),
                        computePhase("shadowsGpu", SHADOWS_GPU_NS, n, avgFrameNs),
                        computePhase("nametagsCpu", NAMETAGS_CPU_NS, n, avgFrameNs),
                        computePhase("nametagsGpu", NAMETAGS_GPU_NS, n, avgFrameNs),
                        computePhase("particles", PARTICLES_NS, n, avgFrameNs),
                        computePhase("skyWeather", SKY_WEATHER_NS, n, avgFrameNs),
                        computePhase("hudGui", HUD_GUI_NS, n, avgFrameNs),
                        computePhase("swapBuffers", SWAP_BUFFERS_NS, n, avgFrameNs)
                };
                Arrays.sort(phases, new Comparator<PhaseStat>() {
                    @Override
                    public int compare(PhaseStat a, PhaseStat b) {
                        return Double.compare(b.avgNs, a.avgNs);
                    }
                });

                w.write("\n--- Phases (us, sorted desc by avg) ---\n");
                w.write(String.format(Locale.ROOT, "%-20s %10s %10s %10s %8s%n",
                        "phase", "avgUs", "p95Us", "p99Us", "frame%"));
                for (int i = 0; i < phases.length; i++) {
                    PhaseStat ps = phases[i];
                    w.write(String.format(Locale.ROOT, "%-20s %10.2f %10.2f %10.2f %7.2f%%%n",
                            ps.name,
                            ps.avgNs / 1_000.0,
                            ps.p95Ns / 1_000.0,
                            ps.p99Ns / 1_000.0,
                            ps.pct));
                }

                w.write("\n--- World / Render / Memory Averages ---\n");
                w.write(String.format(Locale.ROOT, "loadedEntities=%.2f renderedEntities=%.2f culledEntities=%.2f%n",
                        avgInt(LOADED_ENTITIES, n), avgInt(RENDERED_ENTITIES, n), avgInt(CULLED_ENTITIES, n)));
                w.write(String.format(Locale.ROOT, "loadedTileEntities=%.2f culledTileEntities=%.2f%n",
                        avgInt(LOADED_TILE_ENTITIES, n), avgInt(CULLED_TILE_ENTITIES, n)));
                w.write(String.format(Locale.ROOT, "chunksRendered=%.2f multiDraws=%.2f%n",
                        avgInt(CHUNKS_RENDERED, n), avgInt(MULTI_DRAWS, n)));
                w.write(String.format(Locale.ROOT, "usedHeapMbAvg=%.2f usedHeapMbMax=%d gcCountTotal=%d gcTimeMsTotal=%d%n",
                        avgInt(USED_HEAP_MB, n), maxHeap, gcCountTotal, gcTimeTotal));
            } else {
                w.write("\n(No frames captured)\n");
            }

            w.write("\n--- PureFPSConfig ---\n");
            w.write(String.format(Locale.ROOT, "activeProfile=%s enabled=%s displayMode=%s borderlessDwmSafe=%s gpuFramePacer=%s%n",
                    PureFPSConfig.activeProfile, PureFPSConfig.enabled, PureFPSConfig.displayMode,
                    PureFPSConfig.borderlessDwmSafe, PureFPSConfig.gpuFramePacer));
            w.write(String.format(Locale.ROOT, "disableGlErrorChecks=%s regionMultiDraw=%s hardwareRegionVao=%s fastFboBlit=%s lazyTerrainSetup=%s smartChunkUpdates=%s%n",
                    PureFPSConfig.disableGlErrorChecks, PureFPSConfig.regionMultiDraw, PureFPSConfig.hardwareRegionVao,
                    PureFPSConfig.fastFboBlit, PureFPSConfig.lazyTerrainSetup, PureFPSConfig.smartChunkUpdates));
            w.write(String.format(Locale.ROOT, "multiThreadedChunkBuild=%s chunkWorkerThreads=%d activeChunkThreads=%d islandCoreCulling=%s menuWorldUnload=%s%n",
                    PureFPSConfig.multiThreadedChunkBuild, PureFPSConfig.chunkWorkerThreads, PureFPSConfig.activeChunkThreads,
                    PureFPSConfig.islandCoreCulling, PureFPSConfig.menuWorldUnload));
            w.write(String.format(Locale.ROOT, "entityOcclusionCulling=%s entityDistanceCulling=%s maxEntityRenderDistance=%d fastPlayerRendering=%s fastArmorStands=%s%n",
                    PureFPSConfig.entityOcclusionCulling, PureFPSConfig.entityDistanceCulling, PureFPSConfig.maxEntityRenderDistance,
                    PureFPSConfig.fastPlayerRendering, PureFPSConfig.fastArmorStands));
            w.write(String.format(Locale.ROOT, "tileEntityFrustumCulling=%s tileEntityDistanceCulling=%s maxTileEntityRenderDistance=%d fastSignText=%s fastSkullRendering=%s%n",
                    PureFPSConfig.tileEntityFrustumCulling, PureFPSConfig.tileEntityDistanceCulling, PureFPSConfig.maxTileEntityRenderDistance,
                    PureFPSConfig.fastSignText, PureFPSConfig.fastSkullRendering));
            w.write(String.format(Locale.ROOT, "fastNametags=%s transparentNametags=%s nametagDistanceCulling=%s maxNametagDistance=%d fastFontRenderer=%s fastScoreboard=%s%n",
                    PureFPSConfig.fastNametags, PureFPSConfig.transparentNametags, PureFPSConfig.nametagDistanceCulling,
                    PureFPSConfig.maxNametagDistance, PureFPSConfig.fastFontRenderer, PureFPSConfig.fastScoreboard));
            w.write(String.format(Locale.ROOT, "particleFrustumCulling=%s fastParticlePhysics=%s maxParticlesPerLayer=%d fastBlockBreakParticles=%s smartAnimations=%s unfocusedFpsLimiter=%s unfocusedFpsLimit=%d%n",
                    PureFPSConfig.particleFrustumCulling, PureFPSConfig.fastParticlePhysics, PureFPSConfig.maxParticlesPerLayer,
                    PureFPSConfig.fastBlockBreakParticles, PureFPSConfig.smartAnimations, PureFPSConfig.unfocusedFpsLimiter, PureFPSConfig.unfocusedFpsLimit));
        }
    }
}
