package dev.purefps.client;

import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BorderlessWindowHelper;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;

/**
 * Contrôleur de Zoom Optique Pro MashClient 4.0 :
 * - Touche ou bouton souris configurable (MashFlags.zoomKeyCode)
 * - Choix explicite d'utiliser la molette pour zoomer (MashFlags.zoomScrollEnabled = true)
 *   OU de laisser la molette changer de slot dans la barre rapide normalement (= false) !
 * - Facteur initial, zoom max, vitesse d'animation, caméra cinématique synchronisée en direct
 *   et sensibilité souris dédiée.
 * - Protégé contre NaN/Infinity/division par zéro avec réinitialisation propre ({@link #reset()}) à la déconnexion.
 */
public final class ZoomController {

    private static final float DEFAULT_FOV = 70.0F;
    private static final float MIN_DIVISOR = 1.25F;
    private static final float DEFAULT_DIVISOR = 4.0F;
    private static final float MAX_DIVISOR_CAP = 64.0F;
    private static final float MIN_MULTIPLIER = 1.0F / MAX_DIVISOR_CAP;
    private static final float MIN_SCROLL_STEP = 1.05F;
    private static final float MAX_SCROLL_STEP = 4.0F;
    private static final float MIN_TRANSITION_SPEED = 4.0F;
    private static final float MAX_TRANSITION_SPEED = 120.0F;
    private static final long FOCUS_DEBOUNCE_NS = 250_000_000L;

    private static volatile boolean zooming = false;
    private static boolean savedSmoothCamera = false;
    private static boolean appliedSmoothCamera = false;
    private static float savedMouseSensitivity = 0.5F;
    private static boolean appliedSensitivity = false;

    private static float targetDivisor = DEFAULT_DIVISOR;
    private static volatile float currentMultiplier = 1.0F;
    private static long lastNano = 0L;

    private ZoomController() {
    }

    public static boolean isZooming() {
        return zooming;
    }

    public static boolean shouldCaptureMouseWheel() {
        return zooming && MashFlags.zoomScrollEnabled;
    }

    /**
     * Réinitialise immédiatement l'état du zoom et restaure la caméra cinématique et la sensibilité souris
     * (appelé lors de la déconnexion serveur, ouverture de GUI, fermeture client ou déchargement de monde).
     */
    public static void reset() {
        Minecraft mc = null;
        try {
            mc = Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
        }
        reset(mc);
    }

    public static void reset(Minecraft mc) {
        restoreCameraSettings(mc);
        zooming = false;
        appliedSmoothCamera = false;
        appliedSensitivity = false;
        targetDivisor = DEFAULT_DIVISOR;
        currentMultiplier = 1.0F;
        lastNano = 0L;
    }

    private static void restoreCameraSettings(Minecraft mc) {
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        if (appliedSmoothCamera) {
            mc.gameSettings.smoothCamera = savedSmoothCamera;
            appliedSmoothCamera = false;
        }
        if (appliedSensitivity) {
            mc.gameSettings.mouseSensitivity = sanitizeFinite(savedMouseSensitivity, 0.5F);
            appliedSensitivity = false;
        }
    }

    /**
     * Synchronise proprement {@code smoothCamera} (cinematic_cam) et la sensibilité souris
     * avec {@code MashFlags.zoomSmoothCamera} / {@code PureFPSConfig.zoomSmoothCamera} pendant le zoom actif.
     */
    public static void syncZoomCameraModifiers(Minecraft mc) {
        if (mc == null || mc.gameSettings == null) {
            return;
        }
        if (!zooming) {
            if (appliedSmoothCamera || appliedSensitivity) {
                restoreCameraSettings(mc);
            }
            return;
        }

        boolean wantSmooth = MashFlags.zoomSmoothCamera;
        if (PureFPSConfig.zoomSmoothCamera != wantSmooth) {
            PureFPSConfig.zoomSmoothCamera = wantSmooth;
        }
        if (wantSmooth) {
            if (!appliedSmoothCamera) {
                savedSmoothCamera = mc.gameSettings.smoothCamera;
                appliedSmoothCamera = true;
            }
            mc.gameSettings.smoothCamera = true;
        } else if (appliedSmoothCamera) {
            mc.gameSettings.smoothCamera = savedSmoothCamera;
            appliedSmoothCamera = false;
        }

        float sensPct = sanitizeRange(MashFlags.zoomSensitivityPct, 1.0F, 100.0F, 65.0F);
        if (sensPct < 99.0F) {
            if (!appliedSensitivity) {
                savedMouseSensitivity = sanitizeFinite(mc.gameSettings.mouseSensitivity, 0.5F);
                appliedSensitivity = true;
            }
            float scaled = savedMouseSensitivity * (sensPct * 0.01F);
            mc.gameSettings.mouseSensitivity = sanitizeFinite(scaled, savedMouseSensitivity);
        } else if (appliedSensitivity) {
            mc.gameSettings.mouseSensitivity = sanitizeFinite(savedMouseSensitivity, 0.5F);
            appliedSensitivity = false;
        }
    }

    public static void onMouseScroll(int dwheel) {
        if (!zooming || !MashFlags.zoomScrollEnabled || dwheel == 0) {
            return;
        }
        float step = sanitizeRange(MashFlags.zoomScrollStep, MIN_SCROLL_STEP, MAX_SCROLL_STEP, 1.18F);
        float maxDiv = sanitizeRange(MashFlags.zoomMaxDivisor, 2.0F, MAX_DIVISOR_CAP, 18.0F);
        float curDiv = sanitizeRange(targetDivisor, MIN_DIVISOR, maxDiv, DEFAULT_DIVISOR);
        float nextDiv = dwheel > 0 ? (curDiv * step) : (curDiv / step);
        targetDivisor = sanitizeRange(nextDiv, MIN_DIVISOR, maxDiv, curDiv);
    }

    public static float applyFov(Minecraft mc, float baseFov) {
        float safeBaseFov = sanitizeFinite(baseFov, DEFAULT_FOV);
        boolean displayFocused = !BorderlessWindowHelper.isCachedDisplayCreated()
                || BorderlessWindowHelper.isCachedDisplayActive()
                || !BorderlessWindowHelper.isUnfocusedGraceElapsed(FOCUS_DEBOUNCE_NS);
        boolean holdZoom = PureFPSConfig.enabled
                && MashFlags.zoomEnabled
                && mc != null
                && mc.currentScreen == null
                && mc.inGameHasFocus
                && displayFocused
                && ClientEventBridge.isKeybindPhysicallyDown(MashFlags.zoomKeyCode);

        float mult = currentMultiplier;
        if (!Float.isFinite(mult) || mult < MIN_MULTIPLIER || mult > 1.0F) {
            mult = 1.0F;
            currentMultiplier = 1.0F;
        }

        if (!holdZoom && !zooming && mult == 1.0F) {
            if (appliedSmoothCamera || appliedSensitivity) {
                restoreCameraSettings(mc);
            }
            return safeBaseFov;
        }

        if (holdZoom && !zooming) {
            zooming = true;
            float maxDiv = sanitizeRange(MashFlags.zoomMaxDivisor, 2.0F, MAX_DIVISOR_CAP, 18.0F);
            targetDivisor = sanitizeRange(MashFlags.zoomInitialDivisor, MIN_DIVISOR, maxDiv, DEFAULT_DIVISOR);
            syncZoomCameraModifiers(mc);
        } else if (holdZoom) {
            syncZoomCameraModifiers(mc);
        } else if (zooming) {
            zooming = false;
            restoreCameraSettings(mc);
        } else if (appliedSmoothCamera || appliedSensitivity) {
            restoreCameraSettings(mc);
        }

        float safeDivisor = sanitizeRange(targetDivisor, MIN_DIVISOR, MAX_DIVISOR_CAP, DEFAULT_DIVISOR);
        float desired = zooming ? (1.0F / safeDivisor) : 1.0F;
        if (!MashFlags.zoomSmoothTransition) {
            currentMultiplier = desired;
            lastNano = System.nanoTime();
            float instant = safeBaseFov * desired;
            return Float.isFinite(instant) && instant > 0.0F ? instant : safeBaseFov;
        }

        long now = System.nanoTime();
        float dt = lastNano == 0L ? 0.016F : (float) (now - lastNano) * 1.0e-9F;
        lastNano = now;
        if (!Float.isFinite(dt) || dt <= 0.0F || dt > 0.1F) {
            dt = 0.016F;
        }

        float diff = desired - mult;
        if (!Float.isFinite(diff) || Math.abs(diff) < 0.0012F) {
            mult = desired;
        } else {
            float spd = sanitizeRange(MashFlags.zoomTransitionSpeed, MIN_TRANSITION_SPEED, MAX_TRANSITION_SPEED, 18.0F);
            float alpha = NanoUiRenderer.clamp01(1.0F - (float) Math.exp((double) (-spd * dt)));
            mult = sanitizeRange(mult + diff * alpha, MIN_MULTIPLIER, 1.0F, desired);
        }
        currentMultiplier = mult;

        float result = safeBaseFov * mult;
        return Float.isFinite(result) && result > 0.0F ? result : safeBaseFov;
    }

    public static float getCurrentMultiplier() {
        float m = currentMultiplier;
        return Float.isFinite(m) && m >= MIN_MULTIPLIER && m <= 1.0F ? m : 1.0F;
    }

    private static float sanitizeFinite(float value, float fallback) {
        return Float.isFinite(value) ? value : fallback;
    }

    private static float sanitizeRange(float value, float min, float max, float fallback) {
        if (Float.isNaN(value)) {
            return fallback;
        }
        if (value == Float.NEGATIVE_INFINITY || value < min) {
            return min;
        }
        if (value == Float.POSITIVE_INFINITY || value > max) {
            return max;
        }
        return value;
    }
}
