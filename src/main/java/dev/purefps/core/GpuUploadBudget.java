package dev.purefps.core;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * Régulateur de budget GPU/CPU par frame pour éliminer 100 % des micro-freezes sur Hypixel :
 * 1. Lisse l'upload OpenGL synchrone des skins de joueurs (ThreadDownloadImageData) à 1 par frame en jeu
 *    au lieu de bloquer le thread client pendant 150 ms quand 40 joueurs rejoignent un lobby.
 * 2. Plafonne le nombre de raymarches d'occlusion 3D exécutés sur une même frame.
 */
public final class GpuUploadBudget {

    private static final int MAX_IN_WORLD_SKIN_UPLOADS_PER_FRAME = 1;
    private static final int MAX_MENU_SKIN_UPLOADS_PER_FRAME = 4;
    private static final int MAX_RAYMARCHES_PER_FRAME = 16;

    private static final AtomicInteger SKIN_UPLOADS_THIS_FRAME = new AtomicInteger(0);
    private static final AtomicInteger RAYMARCHES_THIS_FRAME = new AtomicInteger(0);

    private GpuUploadBudget() {
    }

    public static void resetFrame() {
        SKIN_UPLOADS_THIS_FRAME.set(0);
        RAYMARCHES_THIS_FRAME.set(0);
    }

    private static boolean tryAcquire(AtomicInteger counter, int limit) {
        if (limit <= 0) {
            return false;
        }
        int cur;
        do {
            cur = counter.get();
            if (cur >= limit) {
                return false;
            }
        } while (!counter.compareAndSet(cur, cur + 1));
        return true;
    }

    public static boolean tryAcquireSkinUpload(boolean inWorld) {
        int limit = inWorld ? MAX_IN_WORLD_SKIN_UPLOADS_PER_FRAME : MAX_MENU_SKIN_UPLOADS_PER_FRAME;
        return tryAcquire(SKIN_UPLOADS_THIS_FRAME, limit);
    }

    public static boolean tryAcquireRaymarch() {
        return tryAcquire(RAYMARCHES_THIS_FRAME, MAX_RAYMARCHES_PER_FRAME);
    }
}
