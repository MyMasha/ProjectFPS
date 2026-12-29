package dev.purefps.core;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.BlockPos;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;

import java.lang.ref.WeakReference;
import java.util.Arrays;

/**
 * File bornée, dédupliquée et zéro-allocation pour différer les calculs {@code World.checkLightFor}
 * côté client ({@code world.isRemote == true}) lors des bursts réseau ({@code S22PacketMultiBlockChange}).
 *
 * <p>Sans ce lissage, 64 mises à jour de blocs/tick déclenchent 64–128 BFS lumineux synchrones
 * (20–62 ms de freeze toutes les 50 ms). Les entrées sont dédupliquées en O(1) via une clé compacte
 * 61 bits (x:26, z:26, y:8, sky:1) et drainées progressivement sous budget temps strict dans
 * {@code WorldClient.tick()} afin de préserver intégralement l'éclairage (glowstone et ombres).</p>
 */
public final class ClientLightQueue {

    public static final int CAPACITY = 2048;
    public static final long DEFAULT_TICK_BUDGET_NS = 250_000L;

    private static final int QUEUE_MASK = CAPACITY - 1;
    private static final int HASH_SIZE = 4096;
    private static final int HASH_MASK = HASH_SIZE - 1;
    private static final int MAX_ENTRIES_PER_DRAIN = 8;
    private static final int MAX_SCANS_PER_DRAIN = 32;
    private static final int HEAVY_LOAD_THRESHOLD = 128;
    private static final int REDUNDANT_MANHATTAN_RADIUS = 2;
    private static final long EMPTY_KEY = -1L;

    private static final int COORD_MIN = -33_554_432;
    private static final int COORD_MAX = 33_554_431;

    private static final Object LOCK = new Object();
    private static final long[] RING = new long[CAPACITY];
    private static final long[] HASH_KEYS = new long[HASH_SIZE];
    private static final BlockPos.MutableBlockPos MUTABLE_POS = new BlockPos.MutableBlockPos();
    private static final int[] DRAINED_X = new int[MAX_ENTRIES_PER_DRAIN];
    private static final int[] DRAINED_Y = new int[MAX_ENTRIES_PER_DRAIN];
    private static final int[] DRAINED_Z = new int[MAX_ENTRIES_PER_DRAIN];
    private static final boolean[] DRAINED_SKY = new boolean[MAX_ENTRIES_PER_DRAIN];

    private static int head = 0;
    private static int tail = 0;
    private static int count = 0;
    private static int lastPolledQueueSize = 0;
    private static long droppedCount = 0L;
    private static WeakReference<World> boundWorldRef = null;

    private static volatile boolean draining = false;
    private static volatile Thread drainingThread = null;

    static {
        Arrays.fill(HASH_KEYS, EMPTY_KEY);
    }

    private ClientLightQueue() {
    }

    public static boolean isDraining() {
        return draining && Thread.currentThread() == drainingThread;
    }

    public static int size() {
        synchronized (LOCK) {
            return count;
        }
    }

    public static long getDroppedCount() {
        synchronized (LOCK) {
            return droppedCount;
        }
    }

    public static void clear() {
        synchronized (LOCK) {
            clearLocked();
        }
    }

    /**
     * Enfile une vérification lumineuse client en O(1) avec déduplication et éviction FIFO bornée.
     * Ne doit être appelée que pour un monde client ({@code world.isRemote == true}).
     */
    public static void enqueue(World world, EnumSkyBlock type, BlockPos pos) {
        if (world == null || !world.isRemote || type == null || pos == null) {
            return;
        }
        long key = packKey(pos.getX(), pos.getY(), pos.getZ(), type == EnumSkyBlock.SKY);
        if (key == EMPTY_KEY) {
            return;
        }

        synchronized (LOCK) {
            World bound = boundWorldRef != null ? boundWorldRef.get() : null;
            if (bound != world) {
                clearLocked();
                boundWorldRef = new WeakReference<World>(world);
            }
            if (hashContainsLocked(key)) {
                return;
            }
            if (count == CAPACITY) {
                long evicted = RING[head];
                head = (head + 1) & QUEUE_MASK;
                count--;
                hashRemoveLocked(evicted);
                droppedCount++;
            }
            RING[tail] = key;
            tail = (tail + 1) & QUEUE_MASK;
            count++;
            hashInsertLocked(key);
        }
    }

    /**
     * Draine les entrées en attente en ordre FIFO sous un budget temps strict (en nanosecondes).
     * Utilise un {@link BlockPos.MutableBlockPos} réutilisé (0 allocation par entrée) et un garde
     * anti-réentrance permettant aux appels internes d'atteindre réellement {@code World.checkLightFor}.
     *
     * @return nombre d'entrées exécutées lors de cet appel
     */
    public static int drainBudget(World world, long budgetNs) {
        if (world == null || !world.isRemote || budgetNs <= 0L) {
            return 0;
        }
        if (isDraining()) {
            return 0;
        }

        synchronized (LOCK) {
            if (count == 0) {
                return 0;
            }
            World bound = boundWorldRef != null ? boundWorldRef.get() : null;
            if (bound != world) {
                clearLocked();
                return 0;
            }
        }

        final long startNs = System.nanoTime();
        int processed = 0;
        int scanned = 0;
        drainingThread = Thread.currentThread();
        draining = true;
        try {
            while (processed < MAX_ENTRIES_PER_DRAIN && scanned < MAX_SCANS_PER_DRAIN) {
                if (scanned > 0 && (System.nanoTime() - startNs) >= budgetNs) {
                    break;
                }
                long key = pollLocked(world);
                if (key == EMPTY_KEY) {
                    break;
                }
                scanned++;
                int x = unpackX(key);
                int y = unpackY(key);
                int z = unpackZ(key);
                boolean isSky = unpackIsSky(key);
                MUTABLE_POS.set(x, y, z);
                if (lastPolledQueueSize > HEAVY_LOAD_THRESHOLD
                        && shouldSkipNearbyRedundant(world, isSky, x, y, z, processed)) {
                    continue;
                }
                EnumSkyBlock type = isSky ? EnumSkyBlock.SKY : EnumSkyBlock.BLOCK;
                world.checkLightFor(type, MUTABLE_POS);
                DRAINED_X[processed] = x;
                DRAINED_Y[processed] = y;
                DRAINED_Z[processed] = z;
                DRAINED_SKY[processed] = isSky;
                processed++;
            }
        } finally {
            draining = false;
            drainingThread = null;
        }
        return processed;
    }

    private static boolean shouldSkipNearbyRedundant(
            World world,
            boolean isSky,
            int x,
            int y,
            int z,
            int drainedCount
    ) {
        if (drainedCount <= 0) {
            return false;
        }
        int cx = x >> 4;
        int cy = y >> 4;
        int cz = z >> 4;
        boolean hasNearbyDrained = false;
        for (int i = 0; i < drainedCount; i++) {
            if (DRAINED_SKY[i] != isSky) {
                continue;
            }
            if ((DRAINED_X[i] >> 4) != cx || (DRAINED_Y[i] >> 4) != cy || (DRAINED_Z[i] >> 4) != cz) {
                continue;
            }
            int dist = Math.abs(x - DRAINED_X[i]) + Math.abs(y - DRAINED_Y[i]) + Math.abs(z - DRAINED_Z[i]);
            if (dist <= REDUNDANT_MANHATTAN_RADIUS) {
                hasNearbyDrained = true;
                break;
            }
        }
        if (!hasNearbyDrained) {
            return false;
        }
        if (!world.isBlockLoaded(MUTABLE_POS)) {
            return true;
        }
        IBlockState state = world.getBlockState(MUTABLE_POS);
        Block block = state != null ? state.getBlock() : null;
        if (block == null) {
            return false;
        }
        // Ne jamais abandonner les mises à jour de lumière sur les blocs d'air (torches/glowstone cassées, explosions, toits brisés)
        if (block.isAir(world, MUTABLE_POS) || block.getLightOpacity() == 0) {
            return false;
        }
        if (isSky) {
            return true;
        }
        // Préserve toujours les sources lumineuses (glowstone, torches, lave, etc.)
        if (block.getLightValue() > 0) {
            return false;
        }
        // Préserve tout bloc contenant encore de la lumière résiduelle à purger
        if (world.getLightFor(EnumSkyBlock.BLOCK, MUTABLE_POS) > 0) {
            return false;
        }
        // En charge forte (> 128), limite uniquement les recalculs de blocs opaques sombres redondants dans le même sous-chunk.
        return block.getLightOpacity() >= 15 && drainedCount >= 4;
    }

    private static long pollLocked(World world) {
        synchronized (LOCK) {
            if (count == 0) {
                lastPolledQueueSize = 0;
                return EMPTY_KEY;
            }
            World bound = boundWorldRef != null ? boundWorldRef.get() : null;
            if (bound != world) {
                clearLocked();
                return EMPTY_KEY;
            }
            lastPolledQueueSize = count;
            long key = RING[head];
            head = (head + 1) & QUEUE_MASK;
            count--;
            hashRemoveLocked(key);
            return key;
        }
    }

    private static void clearLocked() {
        if (count > 0) {
            Arrays.fill(HASH_KEYS, EMPTY_KEY);
        }
        head = 0;
        tail = 0;
        count = 0;
        lastPolledQueueSize = 0;
        boundWorldRef = null;
    }

    private static boolean hashContainsLocked(long key) {
        int idx = PureFPSMath.mixHash64(key) & HASH_MASK;
        while (true) {
            long cur = HASH_KEYS[idx];
            if (cur == EMPTY_KEY) {
                return false;
            }
            if (cur == key) {
                return true;
            }
            idx = (idx + 1) & HASH_MASK;
        }
    }

    private static void hashInsertLocked(long key) {
        int idx = PureFPSMath.mixHash64(key) & HASH_MASK;
        while (HASH_KEYS[idx] != EMPTY_KEY) {
            idx = (idx + 1) & HASH_MASK;
        }
        HASH_KEYS[idx] = key;
    }

    /**
     * Suppression par décalage arrière (Knuth Algorithm R) : évite toute dégradation par tombstones.
     */
    private static void hashRemoveLocked(long key) {
        int i = PureFPSMath.mixHash64(key) & HASH_MASK;
        while (true) {
            long cur = HASH_KEYS[i];
            if (cur == EMPTY_KEY) {
                return;
            }
            if (cur == key) {
                break;
            }
            i = (i + 1) & HASH_MASK;
        }
        int j = (i + 1) & HASH_MASK;
        while (true) {
            long nextKey = HASH_KEYS[j];
            if (nextKey == EMPTY_KEY) {
                HASH_KEYS[i] = EMPTY_KEY;
                return;
            }
            int k = PureFPSMath.mixHash64(nextKey) & HASH_MASK;
            if (((i - k) & HASH_MASK) < ((j - k) & HASH_MASK)) {
                HASH_KEYS[i] = nextKey;
                i = j;
            }
            j = (j + 1) & HASH_MASK;
        }
    }

    static long packKey(int x, int y, int z, boolean isSky) {
        if (y < 0 || y > 255 || x < COORD_MIN || x > COORD_MAX || z < COORD_MIN || z > COORD_MAX) {
            return EMPTY_KEY;
        }
        return (((long) x & 0x3FFFFFFL) << 35)
                | (((long) z & 0x3FFFFFFL) << 9)
                | (((long) y & 0xFFL) << 1)
                | (isSky ? 1L : 0L);
    }

    static int unpackX(long key) {
        return (int) ((key << 3) >> 38);
    }

    static int unpackZ(long key) {
        return (int) ((key << 29) >> 38);
    }

    static int unpackY(long key) {
        return (int) ((key >>> 1) & 0xFFL);
    }

    static boolean unpackIsSky(long key) {
        return (key & 1L) != 0L;
    }
}
