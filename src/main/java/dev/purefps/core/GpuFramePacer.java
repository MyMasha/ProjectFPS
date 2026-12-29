package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import org.lwjgl.opengl.ARBSync;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.GLSync;

/**
 * Régulateur optionnel (opt-in via PureFPSConfig.gpuFramePacer) de file GPU :
 * - Désactivé par défaut afin de laisser le pipeline 100 % libre (500+ FPS OpenGL / 600+ FPS Vulkan).
 * - Lorsqu'activé, exige 8 frames consécutives < 60 FPS (hystérésis anti-oscillation) avant de sonder
 *   la fence N-2 avec GL_SYNC_FLUSH_COMMANDS_BIT (timeout 10 ms).
 */
public final class GpuFramePacer {

    private static final long SLOW_FRAME_THRESHOLD_NS = 16_666_667L; // < 60 FPS
    private static final long SYNC_WAIT_TIMEOUT_NS = 10_000_000L;    // 10 ms
    private static final int HYSTERESIS_FRAMES = 8;

    private static int syncBackend = 0;
    private static GLSync oldestFrameFence = null;
    private static GLSync previousFrameFence = null;
    private static long lastPresentNs = 0L;
    private static boolean hasLastPresent = false;
    private static int slowConsecutiveFrames = 0;

    private GpuFramePacer() {
    }

    private static int resolveBackend() {
        if (syncBackend != 0) {
            return syncBackend;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null) {
                return 0;
            }
            if (caps.OpenGL32) {
                syncBackend = 1;
            } else if (caps.GL_ARB_sync) {
                syncBackend = 2;
            } else {
                syncBackend = -1;
            }
        } catch (Exception | LinkageError t) {
            syncBackend = -1;
        }
        return syncBackend;
    }

    public static void onFramePresented() {
        if (!PureFPSConfig.enabled || !PureFPSConfig.gpuFramePacer || !BorderlessWindowHelper.isCachedDisplayCreated()) {
            if (oldestFrameFence != null || previousFrameFence != null) {
                release();
            }
            slowConsecutiveFrames = 0;
            hasLastPresent = false;
            lastPresentNs = 0L;
            return;
        }
        long now = System.nanoTime();
        long dt = hasLastPresent ? (now - lastPresentNs) : 0L;
        lastPresentNs = now;
        hasLastPresent = true;

        if (VulkanBackendHelper.isVulkanActive() || dt < 0L || dt < SLOW_FRAME_THRESHOLD_NS) {
            slowConsecutiveFrames = 0;
            if (oldestFrameFence != null || previousFrameFence != null) {
                release();
            }
            return;
        }

        if (slowConsecutiveFrames < HYSTERESIS_FRAMES) {
            slowConsecutiveFrames++;
        }
        if (slowConsecutiveFrames < HYSTERESIS_FRAMES) {
            return;
        }

        int backend = resolveBackend();
        if (backend <= 0) {
            return;
        }
        try {
            if (oldestFrameFence != null) {
                GLSync toWait = oldestFrameFence;
                oldestFrameFence = null;
                try {
                    if (backend == 1) {
                        GL32.glClientWaitSync(toWait, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, SYNC_WAIT_TIMEOUT_NS);
                    } else {
                        ARBSync.glClientWaitSync(toWait, ARBSync.GL_SYNC_FLUSH_COMMANDS_BIT, SYNC_WAIT_TIMEOUT_NS);
                    }
                } finally {
                    deleteSync(toWait);
                }
            }

            GLSync promoted = previousFrameFence;
            previousFrameFence = null;
            oldestFrameFence = promoted;
            previousFrameFence = (backend == 1)
                    ? GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
                    : ARBSync.glFenceSync(ARBSync.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        } catch (Exception | LinkageError t) {
            release();
            syncBackend = -1;
        }
    }

    private static void deleteSync(GLSync fence) {
        if (fence == null) {
            return;
        }
        try {
            if (!Display.isCreated() || GLContext.getCapabilities() == null) {
                return;
            }
            if (syncBackend == 1) {
                GL32.glDeleteSync(fence);
            } else if (syncBackend == 2) {
                ARBSync.glDeleteSync(fence);
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    public static void release() {
        GLSync f1 = oldestFrameFence;
        GLSync f2 = previousFrameFence;
        oldestFrameFence = null;
        previousFrameFence = null;
        slowConsecutiveFrames = 0;
        hasLastPresent = false;
        lastPresentNs = 0L;
        deleteSync(f1);
        if (f2 != null && f2 != f1) {
            deleteSync(f2);
        }
    }

    public static void cleanup() {
        release();
        syncBackend = 0;
    }
}
