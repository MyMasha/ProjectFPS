package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLContext;

import java.util.Locale;

/**
 * Répartition du temps d'une image, mesurée uniquement quand F3 est ouvert (coût nul sinon).
 * Sert à savoir si les FPS sont limités par le jeu, par l'affichage de l'image ou par la carte graphique.
 */
public final class FrameCost {

    public static final int TICK = 0;
    public static final int WORLD = 1;
    public static final int HUD = 2;
    public static final int SWAP = 3;
    /** Détail de {@link #WORLD}. */
    public static final int TERRAIN = 4;
    public static final int GLASS = 5;
    public static final int ENTITIES = 6;
    public static final int SKY = 7;
    public static final int VISIBILITY = 8;
    public static final int PARTICLES = 9;
    public static final int HAND = 10;
    private static final int MAIN_SECTIONS = 4;
    private static final int SECTIONS = 11;

    private static final long WINDOW_NS = 500_000_000L;
    /** La carte graphique n'est chronométrée qu'une image sur 16, pour ne pas fausser la mesure. */
    private static final int GPU_SAMPLE_EVERY = 16;

    private static boolean active;
    private static final long[] SUM = new long[SECTIONS];
    private static int frames;
    private static long windowStart;
    private static String line = "";
    private static String worldLine = "";

    private static int gpuSupport; // 0 = inconnu, 1 = oui, -1 = non
    private static int query;
    private static boolean queryOpen;
    private static boolean queryPending;
    private static int framesUntilSample;
    private static long gpuSum;
    private static int gpuSamples;

    private FrameCost() {
    }

    public static long start() {
        return active ? System.nanoTime() : 0L;
    }

    public static void end(int section, long startNs) {
        if (startNs != 0L && active) {
            SUM[section] += System.nanoTime() - startNs;
        }
    }

    public static void beforeSwap() {
        if (queryOpen) {
            queryOpen = false;
            GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
            queryPending = true;
        }
    }

    public static void afterSwap(Minecraft mc) {
        boolean wanted = mc != null && mc.gameSettings != null && mc.gameSettings.showDebugInfo && mc.theWorld != null;
        long now = System.nanoTime();
        if (!wanted) {
            active = false;
            line = "";
            worldLine = "";
            return;
        }
        if (!active) {
            active = true;
            resetWindow(now);
            return;
        }
        frames++;
        sampleGpu();
        long elapsed = now - windowStart;
        if (elapsed >= WINDOW_NS) {
            line = format(elapsed, frames, SUM, gpuSamples > 0 ? gpuSum / gpuSamples : -1L, PureFPSConfig.isEnglish());
            worldLine = formatWorld(frames, SUM, PureFPSConfig.isEnglish());
            resetWindow(now);
        }
    }

    public static String getLine() {
        return line;
    }

    public static String getWorldLine() {
        return worldLine;
    }

    private static void resetWindow(long now) {
        windowStart = now;
        frames = 0;
        gpuSum = 0L;
        gpuSamples = 0;
        for (int i = 0; i < SECTIONS; i++) {
            SUM[i] = 0L;
        }
    }

    private static void sampleGpu() {
        if (gpuSupport < 0) {
            return;
        }
        try {
            if (gpuSupport == 0) {
                gpuSupport = GLContext.getCapabilities().OpenGL33 ? 1 : -1;
                if (gpuSupport < 0) {
                    return;
                }
                query = GL15.glGenQueries();
            }
            if (--framesUntilSample > 0) {
                return;
            }
            framesUntilSample = GPU_SAMPLE_EVERY;
            if (queryPending) {
                // Jamais d'attente : si le résultat n'est pas prêt, on repassera plus tard.
                if (GL15.glGetQueryObjecti(query, GL15.GL_QUERY_RESULT_AVAILABLE) == 0) {
                    return;
                }
                gpuSum += GL33.glGetQueryObjecti64(query, GL15.GL_QUERY_RESULT);
                gpuSamples++;
                queryPending = false;
            }
            GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, query);
            queryOpen = true;
        } catch (Exception | LinkageError e) {
            gpuSupport = -1;
            queryOpen = false;
            MashLog.warnOnce("Mesure du temps de la carte graphique", e);
        }
    }

    static String format(long elapsedNs, int frameCount, long[] sums, long gpuNs, boolean english) {
        double perFrame = 1.0e-6 / Math.max(1, frameCount);
        double total = elapsedNs * perFrame;
        double known = 0.0D;
        double[] ms = new double[MAIN_SECTIONS];
        for (int i = 0; i < MAIN_SECTIONS; i++) {
            ms[i] = sums[i] * perFrame;
            known += ms[i];
        }
        return String.format(Locale.ROOT,
                english
                        ? "\u00a7b[Frame]\u00a7r %.2f ms | GPU %s | world %.2f + HUD %.2f + tick %.2f + display %.2f + other %.2f"
                        : "\u00a7b[Image]\u00a7r %.2f ms | GPU %s | monde %.2f + HUD %.2f + tick %.2f + affichage %.2f + reste %.2f",
                total, gpuNs < 0L ? "?" : String.format(Locale.ROOT, "%.2f ms", gpuNs * 1.0e-6),
                ms[WORLD], ms[HUD], ms[TICK], ms[SWAP], Math.max(0.0D, total - known));
    }

    static String formatWorld(int frameCount, long[] sums, boolean english) {
        double perFrame = 1.0e-6 / Math.max(1, frameCount);
        long known = sums[TERRAIN] + sums[GLASS] + sums[ENTITIES] + sums[SKY] + sums[VISIBILITY]
                + sums[PARTICLES] + sums[HAND];
        return String.format(Locale.ROOT,
                english
                        ? "\u00a7b[World]\u00a7r terrain %.3f + glass/water %.3f + entities %.3f + sky %.3f + visibility %.3f + particles %.3f + hand %.3f + other %.3f"
                        : "\u00a7b[Monde]\u00a7r terrain %.3f + vitres/eau %.3f + entités %.3f + ciel %.3f + visibilité %.3f + particules %.3f + main %.3f + reste %.3f",
                sums[TERRAIN] * perFrame, sums[GLASS] * perFrame, sums[ENTITIES] * perFrame, sums[SKY] * perFrame,
                sums[VISIBILITY] * perFrame, sums[PARTICLES] * perFrame, sums[HAND] * perFrame,
                Math.max(0L, sums[WORLD] - known) * perFrame);
    }
}
