package dev.purefps.client;

import java.util.Arrays;

/**
 * Compteur CPS (Clics Par Seconde) gauche/droit thread-safe, 100 % primitif et sans allocation :
 * - Tampons circulaires bornés à {@link #MAX_TRACKED_CLICKS} entrées (protection anti-OOM en cas de rafale anormale).
 * - Horloge monotone {@link System#nanoTime()} pour les appels sans argument ({@link #recordLeftClick()}, {@link #getLeftCps()}).
 * - Compatibilité complète avec les surcharges {@code (long nowMs)} tout en protégeant contre les sauts d'horloge non monotones
 *   et les débordements d'entiers 64 bits.
 */
public final class CpsTracker {

    public static final int MAX_TRACKED_CLICKS = 128;
    private static final int RING_CAPACITY = MAX_TRACKED_CLICKS; // Puissance de 2 pour masquage bit-à-bit
    private static final int RING_MASK = RING_CAPACITY - 1;
    private static final long WINDOW_MS = 1000L;
    private static final long WINDOW_NS = 1_000_000_000L;

    private static final ClickRing LEFT_WALL = new ClickRing(WINDOW_MS, false);
    private static final ClickRing RIGHT_WALL = new ClickRing(WINDOW_MS, false);
    private static final ClickRing LEFT_MONO = new ClickRing(WINDOW_NS, true);
    private static final ClickRing RIGHT_MONO = new ClickRing(WINDOW_NS, true);

    private CpsTracker() {
    }

    /**
     * Enregistre un clic gauche en utilisant l'horloge monotone {@link System#nanoTime()}
     * (et synchronise le tampon millisecondes pour les lecteurs existants).
     */
    public static void recordLeftClick() {
        LEFT_MONO.record(System.nanoTime());
        LEFT_WALL.record(System.currentTimeMillis());
    }

    /**
     * Enregistre un clic droit en utilisant l'horloge monotone {@link System#nanoTime()}
     * (et synchronise le tampon millisecondes pour les lecteurs existants).
     */
    public static void recordRightClick() {
        RIGHT_MONO.record(System.nanoTime());
        RIGHT_WALL.record(System.currentTimeMillis());
    }

    public static void recordLeftClick(long nowMs) {
        LEFT_WALL.record(nowMs);
        LEFT_MONO.record(System.nanoTime());
    }

    public static void recordRightClick(long nowMs) {
        RIGHT_WALL.record(nowMs);
        RIGHT_MONO.record(System.nanoTime());
    }

    /**
     * Retourne le CPS gauche mesuré sur une fenêtre glissante monotone d'une seconde ({@link System#nanoTime()}).
     */
    public static int getLeftCps() {
        return LEFT_MONO.countRecent(System.nanoTime());
    }

    /**
     * Retourne le CPS droit mesuré sur une fenêtre glissante monotone d'une seconde ({@link System#nanoTime()}).
     */
    public static int getRightCps() {
        return RIGHT_MONO.countRecent(System.nanoTime());
    }

    public static int getLeftCps(long nowMs) {
        return LEFT_WALL.countRecent(nowMs);
    }

    public static int getRightCps(long nowMs) {
        return RIGHT_WALL.countRecent(nowMs);
    }

    public static void reset() {
        LEFT_WALL.reset();
        RIGHT_WALL.reset();
        LEFT_MONO.reset();
        RIGHT_MONO.reset();
    }

    private static final class ClickRing {
        private final long[] timestamps = new long[RING_CAPACITY];
        private final long window;
        private final boolean monotonicWrap;
        private int head = 0;
        private int size = 0;
        private long lastTimestamp = 0L;

        ClickRing(long window, boolean monotonicWrap) {
            this.window = window;
            this.monotonicWrap = monotonicWrap;
        }

        synchronized void record(long now) {
            if (size > 0) {
                if (monotonicWrap) {
                    if ((now - lastTimestamp) < 0L) {
                        now = lastTimestamp;
                    }
                } else if (now < lastTimestamp) {
                    // Horloge système reculée (ex: resynchronisation NTP) : purger l'époque précédente
                    size = 0;
                    head = 0;
                }
            }
            timestamps[head] = now;
            head = (head + 1) & RING_MASK;
            if (size < RING_CAPACITY) {
                size++;
            }
            lastTimestamp = now;
        }

        synchronized int countRecent(long now) {
            int activeSize = size;
            if (activeSize == 0) {
                return 0;
            }
            int count = 0;
            for (int i = 1; i <= activeSize; i++) {
                int idx = (head - i) & RING_MASK;
                long ts = timestamps[idx];
                if (monotonicWrap) {
                    long age = now - ts;
                    if (age < 0L) {
                        continue;
                    }
                    if (age >= window) {
                        break;
                    }
                } else {
                    if (ts > now) {
                        continue;
                    }
                    long age = now - ts;
                    if (age < 0L || age >= window) {
                        break;
                    }
                }
                count++;
            }
            return count;
        }

        synchronized void reset() {
            Arrays.fill(timestamps, 0L);
            head = 0;
            size = 0;
            lastTimestamp = 0L;
        }
    }
}
