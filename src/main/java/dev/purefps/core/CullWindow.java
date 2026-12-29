package dev.purefps.core;

/**
 * Durée pendant laquelle un tri des objets cachés ou trop loin peut être réutilisé.
 * <p>
 * Les positions ne changent qu'à chaque tick (20 fois par seconde) alors que l'image peut être dessinée plus de
 * 1000 fois par seconde. Le tri est refait dès que le tick change, que la caméra bouge d'un quart de bloc,
 * que le nombre d'objets change, ou au bout de 50 ms.
 */
public final class CullWindow {

    static final long MAX_AGE_NS = 50_000_000L;
    static final double MAX_MOVE = 0.25D;

    private Object source;
    private int size;
    private int tick;
    private int stamp;
    private double x;
    private double y;
    private double z;
    private long markedAt;

    /** Vrai si le dernier tri est réutilisable. */
    public boolean isFresh(Object source, int size, int tick, int stamp, double x, double y, double z, long nowNs) {
        if (this.source == null || this.source != source || this.size != size || this.tick != tick || this.stamp != stamp) {
            return false;
        }
        long age = nowNs - this.markedAt;
        if (age < 0L || age >= MAX_AGE_NS) {
            return false;
        }
        double dx = x - this.x;
        double dy = y - this.y;
        double dz = z - this.z;
        return dx * dx + dy * dy + dz * dz < MAX_MOVE * MAX_MOVE;
    }

    public void mark(Object source, int size, int tick, int stamp, double x, double y, double z, long nowNs) {
        this.source = source;
        this.size = size;
        this.tick = tick;
        this.stamp = stamp;
        this.x = x;
        this.y = y;
        this.z = z;
        this.markedAt = nowNs;
    }

    public void invalidate() {
        this.source = null;
    }
}
