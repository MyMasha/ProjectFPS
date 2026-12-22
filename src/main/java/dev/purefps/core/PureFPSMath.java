package dev.purefps.core;

/**
 * Utilitaires mathématiques primitifs partagés (100 % NaN-safe, zéro allocation)
 * pour le clamping couleur/coordonnées et le brassage de clés 64 bits dans {@code dev.purefps.core}.
 */
public final class PureFPSMath {

    private PureFPSMath() {
    }

    public static float clamp01(float v) {
        if (Float.isNaN(v) || v <= 0.0F) {
            return 0.0F;
        }
        return v >= 1.0F ? 1.0F : v;
    }

    public static float clamp(float v, float min, float max) {
        if (Float.isNaN(v) || v <= min) {
            return min;
        }
        return v >= max ? max : v;
    }

    public static int clampInt(int v, int min, int max) {
        return v < min ? min : (v > max ? max : v);
    }

    public static int clampByte(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    public static int clampByte(float v) {
        if (!Float.isFinite(v)) {
            return 0;
        }
        return clampByte(Math.round(v));
    }

    public static int mixHash64(long z) {
        z = (z ^ (z >>> 33)) * 0xff51afd7ed558ccdL;
        z = (z ^ (z >>> 33)) * 0xc4ceb9fe1a85ec53L;
        return (int) (z ^ (z >>> 33));
    }
}
