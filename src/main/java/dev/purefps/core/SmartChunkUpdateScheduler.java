package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.EntityDragon;
import net.minecraft.entity.boss.EntityWither;
import net.minecraft.entity.item.EntityFallingBlock;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.entity.monster.EntityCreeper;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * Ordonnanceur de chunks "Bake Once + Freeze" (MashClient 4.4.2) :
 * 1. À la connexion, compile l'intégralité de la carte une seule fois (360°, y compris hors frustum
 *    dès que le chunk et ses voisins sont reçus du serveur) afin d'éliminer tout pop-in ou pic de lag
 *    en se retournant.
 * 2. Une fois compilé, un chunk est totalement GELÉ (0 recompilation CPU/GPU, 0 recalcul lumineux)
 *    SAUF dans deux cas :
 *    - Un joueur (local ou distant) se trouve dans ce chunk ou à 1 chunk adjacent (grille 3x3 autour
 *      de chaque joueur).
 *    - Une modification dynamique du monde s'y produit (Fireball, TNT, explosion S27, modification
 *      serveur S23/S22, piston, lit cassé/défendu, bloc posé/cassé).
 */
public final class SmartChunkUpdateScheduler {

    private static final int TABLE_SIZE = 2048;
    private static final int TABLE_MASK = TABLE_SIZE - 1;
    private static final long EMPTY_KEY = Long.MIN_VALUE;

    private static final int COL_TABLE_SIZE = 1024;
    private static final int COL_TABLE_MASK = COL_TABLE_SIZE - 1;

    private static final long DYNAMIC_MOD_TTL_MS = 8_000L;
    private static final long BED_MOD_TTL_MS = 14_000L;
    private static final long EXPLOSION_TTL_MS = 10_000L;
    private static final long PROJECTILE_TTL_MS = 4_000L;
    private static final long INITIAL_COLUMN_GRACE_MS = 2_500L;
    private static final long STATIC_LIGHT_COOLDOWN_MS = 1_500L;
    private static final long IN_FLIGHT_BAKE_COOLDOWN_MS = 500L;
    private static final long PERIMETER_NEIGHBOR_WAIT_MS = 650L;

    private static final int INITIAL_SCAN_SLOTS_PER_FRAME = 128;
    private static final int INITIAL_DISPATCH_MAX_PER_FRAME = 6;
    private static final int INITIAL_DISPATCH_MIN_PER_FRAME = 2;
    private static final int MAX_DESTRUCTIVE_ENTITIES = 256;

    private static final ArrayList<Entity> DESTRUCTIVE_ENTITIES = new ArrayList<Entity>(32);

    private static final AtomicLongArray URGENT_KEYS = new AtomicLongArray(TABLE_SIZE);
    private static final AtomicLongArray URGENT_EXPIRY = new AtomicLongArray(TABLE_SIZE);

    private static final AtomicLongArray INITIAL_COL_KEYS = new AtomicLongArray(COL_TABLE_SIZE);
    private static final AtomicLongArray INITIAL_COL_EXPIRY = new AtomicLongArray(COL_TABLE_SIZE);

    private static final int BED_SIZE = 512;
    private static final int BED_MASK = BED_SIZE - 1;
    private static final AtomicLongArray BED_KEYS = new AtomicLongArray(BED_SIZE);

    private static final int LIGHT_SIZE = 512;
    private static final int LIGHT_MASK = LIGHT_SIZE - 1;
    private static final AtomicLongArray STATIC_LIGHT_KEYS = new AtomicLongArray(LIGHT_SIZE);
    private static final AtomicLongArray STATIC_LIGHT_LAST_MS = new AtomicLongArray(LIGHT_SIZE);

    // État accédé sur le thread principal de rendu (ou par les tests unitaires)
    private static final int IN_FLIGHT_SIZE = 512;
    private static final int IN_FLIGHT_MASK = IN_FLIGHT_SIZE - 1;
    private static final long[] IN_FLIGHT_BAKE_KEYS = new long[IN_FLIGHT_SIZE];
    private static final long[] IN_FLIGHT_BAKE_EXPIRY = new long[IN_FLIGHT_SIZE];

    private static volatile int[] activePlayerChunkX = new int[32];
    private static volatile int[] activePlayerChunkZ = new int[32];
    private static volatile int activePlayerCount = 0;

    private static int initialBakeCursor = 0;
    private static volatile int cleanSweepSlots = 0;
    private static volatile boolean initialBakePending = true;
    private static volatile long lastChunkLoadMs = 0L;
    private static final AtomicInteger TERRAIN_MUTATION_REVISION = new AtomicInteger(1);
    private static long lastEntitySnapshotMs = 0L;

    static {
        clear();
    }

    private SmartChunkUpdateScheduler() {
    }

    public static int getTerrainMutationRevision() {
        return TERRAIN_MUTATION_REVISION.get();
    }

    private static void clearAtomicTable(AtomicLongArray keys, AtomicLongArray vals) {
        for (int i = 0, len = keys.length(); i < len; i++) {
            keys.set(i, EMPTY_KEY);
            if (vals != null) {
                vals.set(i, 0L);
            }
        }
    }

    public static void clear() {
        clearAtomicTable(URGENT_KEYS, URGENT_EXPIRY);
        clearAtomicTable(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY);
        clearAtomicTable(BED_KEYS, null);
        clearAtomicTable(STATIC_LIGHT_KEYS, STATIC_LIGHT_LAST_MS);
        Arrays.fill(IN_FLIGHT_BAKE_KEYS, EMPTY_KEY);
        Arrays.fill(IN_FLIGHT_BAKE_EXPIRY, 0L);
        activePlayerCount = 0;
        initialBakeCursor = 0;
        cleanSweepSlots = 0;
        initialBakePending = true;
        lastChunkLoadMs = System.currentTimeMillis();
        lastEntitySnapshotMs = 0L;
        TERRAIN_MUTATION_REVISION.incrementAndGet();
        synchronized (DESTRUCTIVE_ENTITIES) {
            DESTRUCTIVE_ENTITIES.clear();
        }
    }

    private static boolean isTrackedDestructiveEntity(Entity e) {
        return e instanceof EntityTNTPrimed
                || e instanceof EntityCreeper
                || e instanceof EntityFireball
                || e instanceof EntityWitherSkull
                || e instanceof EntityDragon
                || e instanceof EntityWither
                || e instanceof EntityFallingBlock;
    }

    public static void onEntityAdded(Entity entity) {
        if (entity == null || !isTrackedDestructiveEntity(entity)) {
            return;
        }
        // Note: on enregistre TOUS les EntityWither même invisibles au spawn (metadata S1C Hypixel BossBar)
        synchronized (DESTRUCTIVE_ENTITIES) {
            int size = DESTRUCTIVE_ENTITIES.size();
            if (size >= MAX_DESTRUCTIVE_ENTITIES) {
                return;
            }
            for (int i = 0; i < size; i++) {
                if (DESTRUCTIVE_ENTITIES.get(i) == entity) {
                    return;
                }
            }
            DESTRUCTIVE_ENTITIES.add(entity);
        }
    }

    public static void onEntityRemoved(Entity entity) {
        if (entity == null) {
            return;
        }
        synchronized (DESTRUCTIVE_ENTITIES) {
            int lastIdx = DESTRUCTIVE_ENTITIES.size() - 1;
            for (int i = lastIdx; i >= 0; i--) {
                if (DESTRUCTIVE_ENTITIES.get(i) == entity) {
                    if (i != lastIdx) {
                        DESTRUCTIVE_ENTITIES.set(i, DESTRUCTIVE_ENTITIES.get(lastIdx));
                    }
                    DESTRUCTIVE_ENTITIES.remove(lastIdx);
                    return;
                }
            }
        }
    }

    public static void onViewFrustumShifted() {
        cleanSweepSlots = 0;
        initialBakePending = true;
    }

    public static boolean hasPendingInitialBake() {
        return initialBakePending;
    }

    public static long packSubchunkKey(int cx, int cy, int cz) {
        return (((long) cx & 0x3FFFFFL) << 42)
                | (((long) cz & 0x3FFFFFL) << 20)
                | ((long) cy & 0xFFFFFL);
    }

    public static long packColumnKey(int cx, int cz) {
        return (((long) cx & 0xFFFFFFFFL) << 32) | ((long) cz & 0xFFFFFFFFL);
    }

    /**
     * Appelé à la réception d'un chunk serveur (S21PacketChunkData / S26PacketMapChunkBulk) :
     * autorise la compilation initiale du chunk et la mise à jour unique de couture avec ses 4 voisins.
     */
    public static void markChunkColumnLoaded(int chunkX, int chunkZ) {
        long now = System.currentTimeMillis();
        long expiry = now + INITIAL_COLUMN_GRACE_MS;
        lastChunkLoadMs = now;
        cleanSweepSlots = 0;
        initialBakePending = true;
        TERRAIN_MUTATION_REVISION.incrementAndGet();

        putTtlLockFree(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(chunkX, chunkZ), expiry);
        putTtlLockFree(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(chunkX - 1, chunkZ), expiry);
        putTtlLockFree(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(chunkX + 1, chunkZ), expiry);
        putTtlLockFree(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(chunkX, chunkZ - 1), expiry);
        putTtlLockFree(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(chunkX, chunkZ + 1), expiry);
    }

    public static boolean isInitialColumnGraceActive(int cx, int cz, long nowMs) {
        return isTtlActive(INITIAL_COL_KEYS, INITIAL_COL_EXPIRY, COL_TABLE_MASK, packColumnKey(cx, cz), nowMs);
    }

    public static void markDynamicBlockChange(int blockX, int blockY, int blockZ, boolean isBed) {
        long now = System.currentTimeMillis();
        TERRAIN_MUTATION_REVISION.incrementAndGet();
        int cx = blockX >> 4;
        int cy = blockY >> 4;
        int cz = blockZ >> 4;
        if (isBed) {
            registerBedSubchunk(cx, cy, cz);
        }
        long ttl = (isBed || containsBedLockFree(packSubchunkKey(cx, cy, cz))) ? BED_MOD_TTL_MS : DYNAMIC_MOD_TTL_MS;
        markUrgentWithNeighbors(cx, cy, cz, now + ttl);
    }

    /**
     * Dégèle immédiatement les chunks touchés par une explosion (Fireball, TNT, Creeper, Lit) même à 100+ blocs.
     */
    public static void markExplosion(double x, double y, double z, float strength, List<BlockPos> affectedPositions) {
        long expiry = System.currentTimeMillis() + EXPLOSION_TTL_MS;
        TERRAIN_MUTATION_REVISION.incrementAndGet();
        if (Double.isFinite(x) && Double.isFinite(y) && Double.isFinite(z)) {
            int centerCx = MathHelper.floor_double(x) >> 4;
            int centerCy = MathHelper.floor_double(y) >> 4;
            int centerCz = MathHelper.floor_double(z) >> 4;
            for (int dx = -1; dx <= 1; dx++) {
                for (int dy = -1; dy <= 1; dy++) {
                    for (int dz = -1; dz <= 1; dz++) {
                        putUrgentLockFree(packSubchunkKey(centerCx + dx, centerCy + dy, centerCz + dz), expiry);
                    }
                }
            }
        }

        if (affectedPositions != null && !affectedPositions.isEmpty()) {
            int lastCx = Integer.MIN_VALUE;
            int lastCy = Integer.MIN_VALUE;
            int lastCz = Integer.MIN_VALUE;
            for (int i = 0, n = affectedPositions.size(); i < n; i++) {
                BlockPos pos = affectedPositions.get(i);
                if (pos == null) {
                    continue;
                }
                int cx = pos.getX() >> 4;
                int cy = pos.getY() >> 4;
                int cz = pos.getZ() >> 4;
                if (cx == lastCx && cy == lastCy && cz == lastCz) {
                    continue;
                }
                lastCx = cx;
                lastCy = cy;
                lastCz = cz;
                markUrgentWithNeighbors(cx, cy, cz, expiry);
            }
        }
    }

    /**
     * Dégèle par anticipation les chunks traversés par une Fireball, TNT amorcée, bloc tombant ou Dragon.
     */
    public static void markDestructiveEntityActivity(double x, double y, double z) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        long expiry = System.currentTimeMillis() + PROJECTILE_TTL_MS;
        int cx = MathHelper.floor_double(x) >> 4;
        int cy = MathHelper.floor_double(y) >> 4;
        int cz = MathHelper.floor_double(z) >> 4;
        markUrgentWithNeighbors(cx, cy, cz, expiry);
    }

    public static void registerBedSubchunk(int cx, int cy, int cz) {
        putBedLockFree(packSubchunkKey(cx, cy, cz));
        putBedLockFree(packSubchunkKey(cx - 1, cy, cz));
        putBedLockFree(packSubchunkKey(cx + 1, cy, cz));
        putBedLockFree(packSubchunkKey(cx, cy, cz - 1));
        putBedLockFree(packSubchunkKey(cx, cy, cz + 1));
        putBedLockFree(packSubchunkKey(cx, cy - 1, cz));
        putBedLockFree(packSubchunkKey(cx, cy + 1, cz));
    }

    /**
     * Retourne true si (cx, cz) contient un joueur ou est à <= 1 chunk d'un joueur (zone active 3x3).
     */
    public static boolean isWithinActivePlayerRadius(
            int cx,
            int cz,
            int[] playerChunkX,
            int[] playerChunkZ,
            int playerCount
    ) {
        if (playerChunkX == null || playerChunkZ == null || playerCount <= 0) {
            return false;
        }
        int limit = Math.min(playerCount, Math.min(playerChunkX.length, playerChunkZ.length));
        for (int i = 0; i < limit; i++) {
            long dx = (long) cx - (long) playerChunkX[i];
            long dz = (long) cz - (long) playerChunkZ[i];
            if (dx >= -1L && dx <= 1L && dz >= -1L && dz <= 1L) {
                return true;
            }
        }
        return false;
    }

    public static boolean isWithinOneChunkOfAnyPlayer(int cx, int cz) {
        int count = activePlayerCount;
        if (count <= 0) {
            return false;
        }
        int[] xs = activePlayerChunkX;
        int[] zs = activePlayerChunkZ;
        return isWithinActivePlayerRadius(cx, cz, xs, zs, count);
    }

    static void setActivePlayersForTest(int[] chunkX, int[] chunkZ, int count) {
        if (chunkX == null || chunkZ == null || count <= 0) {
            activePlayerCount = 0;
            return;
        }
        int safeCount = Math.min(count, Math.min(chunkX.length, chunkZ.length));
        int[] xs = activePlayerChunkX;
        int[] zs = activePlayerChunkZ;
        if (safeCount > xs.length || safeCount > zs.length) {
            int nextCap = computeNextPlayerCapacity(xs.length, safeCount);
            xs = new int[nextCap];
            zs = new int[nextCap];
            System.arraycopy(chunkX, 0, xs, 0, safeCount);
            System.arraycopy(chunkZ, 0, zs, 0, safeCount);
            activePlayerCount = 0;
            activePlayerChunkX = xs;
            activePlayerChunkZ = zs;
            activePlayerCount = safeCount;
        } else {
            System.arraycopy(chunkX, 0, xs, 0, safeCount);
            System.arraycopy(chunkZ, 0, zs, 0, safeCount);
            activePlayerCount = safeCount;
        }
    }

    static int getTrackedDestructiveEntityCountForTest() {
        synchronized (DESTRUCTIVE_ENTITIES) {
            return DESTRUCTIVE_ENTITIES.size();
        }
    }

    static boolean containsTrackedDestructiveEntityForTest(Entity entity) {
        synchronized (DESTRUCTIVE_ENTITIES) {
            for (int i = 0, size = DESTRUCTIVE_ENTITIES.size(); i < size; i++) {
                if (DESTRUCTIVE_ENTITIES.get(i) == entity) {
                    return true;
                }
            }
            return false;
        }
    }

    static void snapshotWorldPlayersAndProjectilesForTest(WorldClient world, long nowMs) {
        snapshotWorldPlayersAndProjectiles(world, null, nowMs);
    }

    private static void markUrgentWithNeighbors(int cx, int cy, int cz, long expiryMs) {
        putUrgentLockFree(packSubchunkKey(cx, cy, cz), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx - 1, cy, cz), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx + 1, cy, cz), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx, cy - 1, cz), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx, cy + 1, cz), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx, cy, cz - 1), expiryMs);
        putUrgentLockFree(packSubchunkKey(cx, cy, cz + 1), expiryMs);
    }

    public static boolean isUrgentSubchunk(int cx, int cy, int cz, long nowMs) {
        return isTtlActive(URGENT_KEYS, URGENT_EXPIRY, TABLE_MASK, packSubchunkKey(cx, cy, cz), nowMs);
    }

    /**
     * Décide si un sous-chunk DÉJÀ compilé a le droit d'être recompilé :
     * - Joueur présent dans le chunk ou à 1 chunk adjacent (3x3), OU
     * - Modification dynamique (Fireball, TNT, explosion, changement de bloc), OU
     * - Couture initiale juste après réception réseau du chunk voisin.
     * Sinon, le chunk reste strictement gelé.
     */
    public static boolean shouldRebuildCompiledSubchunk(int cx, int cy, int cz, long nowMs) {
        return isWithinOneChunkOfAnyPlayer(cx, cz)
                || isUrgentSubchunk(cx, cy, cz, nowMs)
                || isInitialColumnGraceActive(cx, cz, nowMs);
    }

    /**
     * Décide si une notification purement lumineuse (notifyLightSet) doit invalider un chunk déjà compilé.
     * Autorise les mises à jour de couture lumineuse pendant la grâce initiale du chunk, puis gèle les zones statiques.
     */
    public static boolean shouldAllowLightRebuild(int blockX, int blockY, int blockZ, long nowMs) {
        int cx = blockX >> 4;
        int cy = blockY >> 4;
        int cz = blockZ >> 4;
        if (isUrgentSubchunk(cx, cy, cz, nowMs) || isInitialColumnGraceActive(cx, cz, nowMs)) {
            return true;
        }
        if (!isWithinOneChunkOfAnyPlayer(cx, cz) || PureFPSConfig.activeProfile == PureFPSProfile.FPS) {
            PureFPSConfig.throttledStaticUpdatesTotal++;
            return false;
        }

        long key = sanitizeKey(packSubchunkKey(cx, cy, cz));
        int slot = PureFPSMath.mixHash64(key) & LIGHT_MASK;
        int targetIdx = slot;
        for (int probe = 0; probe < 4; probe++) {
            int idx = (slot + probe) & LIGHT_MASK;
            long k = STATIC_LIGHT_KEYS.get(idx);
            if (k == key) {
                long elapsed = nowMs - STATIC_LIGHT_LAST_MS.get(idx);
                if (elapsed >= 0L && elapsed < STATIC_LIGHT_COOLDOWN_MS) {
                    PureFPSConfig.throttledStaticUpdatesTotal++;
                    return false;
                }
                STATIC_LIGHT_LAST_MS.set(idx, nowMs);
                return true;
            }
            if (k == EMPTY_KEY) {
                targetIdx = idx;
                break;
            }
        }
        STATIC_LIGHT_KEYS.set(targetIdx, key);
        STATIC_LIGHT_LAST_MS.set(targetIdx, nowMs);
        return true;
    }

    public static void dispatchPrioritizedUpdates(
            Set<RenderChunk> chunksToUpdate,
            ViewFrustum viewFrustum,
            WorldClient world,
            ChunkRenderDispatcher dispatcher,
            long finishTimeNano,
            Entity viewer,
            boolean menuDimmed
    ) {
        if (dispatcher == null) {
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastEntitySnapshotMs >= 50L || nowMs < lastEntitySnapshotMs || activePlayerCount == 0) {
            lastEntitySnapshotMs = nowMs;
            snapshotWorldPlayersAndProjectiles(world, viewer, nowMs);
        }

        long autonomousDeadline = System.nanoTime() + 750_000L;
        long effectiveDeadline = (finishTimeNano != 0L && (finishTimeNano - autonomousDeadline) < 0L)
                ? finishTimeNano
                : autonomousDeadline;

        if (chunksToUpdate != null && !chunksToUpdate.isEmpty()) {
            Iterator<RenderChunk> it = chunksToUpdate.iterator();
            int compiledDispatched = 0;
            while (it.hasNext()) {
                RenderChunk rc = it.next();
                if (rc == null) {
                    it.remove();
                    continue;
                }
                BlockPos pos = rc.getPosition();
                if (pos == null) {
                    rc.setNeedsUpdate(false);
                    it.remove();
                    continue;
                }

                int cx = pos.getX() >> 4;
                int cy = pos.getY() >> 4;
                int cz = pos.getZ() >> 4;

                // Ne compile jamais un EmptyChunk pas encore arrivé du serveur (évite de figer un maillage vide)
                if (world != null && !isClientChunkLoaded(world, cx, cz)) {
                    rc.setNeedsUpdate(false);
                    it.remove();
                    continue;
                }

                boolean uncompiled = (rc.getCompiledChunk() == CompiledChunk.DUMMY);
                if (!uncompiled && !shouldRebuildCompiledSubchunk(cx, cy, cz, nowMs)) {
                    rc.setNeedsUpdate(false);
                    it.remove();
                    PureFPSConfig.throttledStaticUpdatesTotal++;
                    continue;
                }

                if (!dispatcher.updateChunkLater(rc)) {
                    break;
                }
                if (uncompiled) {
                    markInFlightBake(packSubchunkKey(cx, cy, cz), nowMs + IN_FLIGHT_BAKE_COOLDOWN_MS);
                } else {
                    compiledDispatched++;
                }
                rc.setNeedsUpdate(false);
                it.remove();

                if (!uncompiled
                        && compiledDispatched >= 4
                        && (effectiveDeadline - System.nanoTime()) < 0L) {
                    break;
                }
            }
        }

        if (!menuDimmed && initialBakePending) {
            stepInitialFullMapBake(viewFrustum, world, dispatcher, effectiveDeadline, nowMs);
        }
    }

    /**
     * Pré-compile une seule fois les chunks hors frustum (360° autour du joueur) dès que leurs données
     * réseau sont présentes, en sautant immédiatement les sous-chunks d'air (ExtendedBlockStorage null/vide).
     */
    private static void stepInitialFullMapBake(
            ViewFrustum viewFrustum,
            WorldClient world,
            ChunkRenderDispatcher dispatcher,
            long effectiveDeadline,
            long nowMs
    ) {
        if (viewFrustum == null || world == null || dispatcher == null) {
            return;
        }
        RenderChunk[] allChunks = viewFrustum.renderChunks;
        if (allChunks == null || allChunks.length == 0) {
            return;
        }

        int total = allChunks.length;
        if (initialBakeCursor < 0 || initialBakeCursor >= total) {
            initialBakeCursor = 0;
        }
        int maxScan = Math.min(total, INITIAL_SCAN_SLOTS_PER_FRAME);
        long sinceLoad = nowMs - lastChunkLoadMs;
        boolean perimeterSettled = sinceLoad < 0L || sinceLoad >= PERIMETER_NEIGHBOR_WAIT_MS;
        int dispatched = 0;

        int cachedCx = Integer.MIN_VALUE;
        int cachedCz = Integer.MIN_VALUE;
        Chunk cachedChunk = null;
        boolean cachedLoaded = false;
        int sweep = cleanSweepSlots;

        for (int step = 0; step < maxScan; step++) {
            int idx = initialBakeCursor;
            initialBakeCursor = (idx + 1 < total) ? (idx + 1) : 0;

            RenderChunk rc = allChunks[idx];
            if (rc == null || rc.getCompiledChunk() != CompiledChunk.DUMMY) {
                if (sweep < total) {
                    sweep++;
                }
                continue;
            }
            if (rc.isNeedsUpdate()) {
                // Déjà pris en charge par chunksToUpdate (Passe 1)
                sweep = 0;
                continue;
            }

            BlockPos pos = rc.getPosition();
            if (pos == null) {
                if (sweep < total) {
                    sweep++;
                }
                continue;
            }

            int cx = pos.getX() >> 4;
            int cy = pos.getY() >> 4;
            int cz = pos.getZ() >> 4;

            if (cx != cachedCx || cz != cachedCz) {
                cachedCx = cx;
                cachedCz = cz;
                cachedChunk = world.getChunkFromChunkCoords(cx, cz);
                cachedLoaded = (cachedChunk != null && !cachedChunk.isEmpty());
            }

            if (!cachedLoaded || cy < 0 || cy >= 16) {
                if (sweep < total) {
                    sweep++;
                }
                continue;
            }

            // Saute instantanément les sous-chunks 100 % air sans envoyer de tâche worker inutile
            ExtendedBlockStorage[] storages = cachedChunk.getBlockStorageArray();
            if (storages == null || cy >= storages.length || storages[cy] == null || storages[cy].isEmpty()) {
                if (sweep < total) {
                    sweep++;
                }
                continue;
            }

            // Un chunk chargé non-vide encore DUMMY empêche l'endormissement du pré-bake 360°
            sweep = 0;

            if (!perimeterSettled && !areCardinalNeighborsLoaded(world, cx, cz)) {
                continue;
            }

            long subKey = packSubchunkKey(cx, cy, cz);
            if (isInFlightBake(subKey, nowMs)) {
                continue;
            }

            if (!dispatcher.updateChunkLater(rc)) {
                break;
            }
            markInFlightBake(subKey, nowMs + IN_FLIGHT_BAKE_COOLDOWN_MS);
            rc.setNeedsUpdate(false);
            dispatched++;

            if (dispatched >= INITIAL_DISPATCH_MAX_PER_FRAME
                    || (dispatched >= INITIAL_DISPATCH_MIN_PER_FRAME
                    && effectiveDeadline != 0L
                    && (effectiveDeadline - System.nanoTime()) < 0L)) {
                break;
            }
        }

        cleanSweepSlots = sweep;
        if (sweep >= total && (sinceLoad < 0L || sinceLoad >= 1_000L)) {
            initialBakePending = false;
        }
    }

    private static void snapshotWorldPlayersAndProjectiles(WorldClient world, Entity viewer, long nowMs) {
        if (world == null) {
            if (viewer != null && Double.isFinite(viewer.posX) && Double.isFinite(viewer.posZ)) {
                int[] xs = activePlayerChunkX;
                int[] zs = activePlayerChunkZ;
                if (xs.length < 1 || zs.length < 1) {
                    xs = new int[32];
                    zs = new int[32];
                    activePlayerCount = 0;
                    activePlayerChunkX = xs;
                    activePlayerChunkZ = zs;
                }
                xs[0] = MathHelper.floor_double(viewer.posX) >> 4;
                zs[0] = MathHelper.floor_double(viewer.posZ) >> 4;
                activePlayerCount = 1;
            } else {
                activePlayerCount = 0;
            }
            return;
        }

        List<EntityPlayer> players = world.playerEntities;
        int pSize = players != null ? players.size() : 0;
        int needed = pSize + 1;
        int[] xs = activePlayerChunkX;
        int[] zs = activePlayerChunkZ;
        boolean reallocated = false;
        if (needed > xs.length || needed > zs.length) {
            int nextCap = computeNextPlayerCapacity(xs.length, needed);
            xs = new int[nextCap];
            zs = new int[nextCap];
            reallocated = true;
        }

        int count = 0;
        boolean viewerIncluded = (viewer == null);

        if (players != null) {
            for (int i = 0; i < pSize && i < players.size() && count < xs.length; i++) {
                EntityPlayer p = players.get(i);
                if (p == null || p.isDead || !Double.isFinite(p.posX) || !Double.isFinite(p.posZ)) {
                    continue;
                }
                if (p == viewer) {
                    viewerIncluded = true;
                }
                xs[count] = MathHelper.floor_double(p.posX) >> 4;
                zs[count] = MathHelper.floor_double(p.posZ) >> 4;
                count++;
            }
        }

        if (!viewerIncluded && viewer != null && count < xs.length
                && Double.isFinite(viewer.posX) && Double.isFinite(viewer.posZ)) {
            xs[count] = MathHelper.floor_double(viewer.posX) >> 4;
            zs[count] = MathHelper.floor_double(viewer.posZ) >> 4;
            count++;
        }

        if (reallocated) {
            activePlayerCount = 0;
            activePlayerChunkX = xs;
            activePlayerChunkZ = zs;
        }
        activePlayerCount = count;

        synchronized (DESTRUCTIVE_ENTITIES) {
            int size = DESTRUCTIVE_ENTITIES.size();
            if (size > 0) {
                long expiry = nowMs + PROJECTILE_TTL_MS;
                for (int i = size - 1; i >= 0; i--) {
                    Entity e = DESTRUCTIVE_ENTITIES.get(i);
                    if (e == null || e.isDead || e.worldObj != world) {
                        int lastIdx = DESTRUCTIVE_ENTITIES.size() - 1;
                        if (i != lastIdx) {
                            DESTRUCTIVE_ENTITIES.set(i, DESTRUCTIVE_ENTITIES.get(lastIdx));
                        }
                        DESTRUCTIVE_ENTITIES.remove(lastIdx);
                        continue;
                    }
                    if (e.isInvisible()) {
                        continue;
                    }
                    if (Double.isFinite(e.posX) && Double.isFinite(e.posY) && Double.isFinite(e.posZ)) {
                        markUrgentWithNeighbors(
                                MathHelper.floor_double(e.posX) >> 4,
                                MathHelper.floor_double(e.posY) >> 4,
                                MathHelper.floor_double(e.posZ) >> 4,
                                expiry);
                    }
                }
            }
        }
    }

    private static int computeNextPlayerCapacity(int currentLen, int needed) {
        int safeNeeded = Math.max(1, needed);
        long doubled = (long) Math.max(16, currentLen) << 1;
        return (int) Math.min(Math.max(doubled, (long) safeNeeded), (long) (Integer.MAX_VALUE - 8));
    }

    private static boolean isClientChunkLoaded(WorldClient world, int cx, int cz) {
        Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
        return chunk != null && !chunk.isEmpty();
    }

    private static boolean areCardinalNeighborsLoaded(WorldClient world, int cx, int cz) {
        return isClientChunkLoaded(world, cx - 1, cz)
                && isClientChunkLoaded(world, cx + 1, cz)
                && isClientChunkLoaded(world, cx, cz - 1)
                && isClientChunkLoaded(world, cx, cz + 1);
    }

    private static long sanitizeKey(long key) {
        return key == EMPTY_KEY ? (EMPTY_KEY + 1L) : key;
    }

    private static boolean isInFlightBake(long key, long nowMs) {
        long safeKey = sanitizeKey(key);
        int idx = PureFPSMath.mixHash64(safeKey) & IN_FLIGHT_MASK;
        return IN_FLIGHT_BAKE_KEYS[idx] == safeKey && IN_FLIGHT_BAKE_EXPIRY[idx] >= nowMs;
    }

    private static void markInFlightBake(long key, long expiryMs) {
        long safeKey = sanitizeKey(key);
        int idx = PureFPSMath.mixHash64(safeKey) & IN_FLIGHT_MASK;
        IN_FLIGHT_BAKE_KEYS[idx] = safeKey;
        IN_FLIGHT_BAKE_EXPIRY[idx] = expiryMs;
    }

    private static boolean isTtlActive(AtomicLongArray keys, AtomicLongArray expiry, int mask, long key, long nowMs) {
        long safeKey = sanitizeKey(key);
        int slot = PureFPSMath.mixHash64(safeKey) & mask;
        for (int probe = 0; probe < 8; probe++) {
            int idx = (slot + probe) & mask;
            long k = keys.get(idx);
            if (k == EMPTY_KEY) {
                return false;
            }
            if (k == safeKey) {
                return expiry.get(idx) >= nowMs;
            }
        }
        return false;
    }

    private static void putUrgentLockFree(long key, long expiryMs) {
        putTtlLockFree(URGENT_KEYS, URGENT_EXPIRY, TABLE_MASK, key, expiryMs);
    }

    private static void updateExpiryMax(AtomicLongArray expiry, int idx, long newExpiry) {
        long cur;
        do {
            cur = expiry.get(idx);
            if (newExpiry <= cur) {
                return;
            }
        } while (!expiry.compareAndSet(idx, cur, newExpiry));
    }

    private static void putTtlLockFree(AtomicLongArray keys, AtomicLongArray expiry, int mask, long key, long expiryMs) {
        long safeKey = sanitizeKey(key);
        int slot = PureFPSMath.mixHash64(safeKey) & mask;
        int oldestIdx = slot;
        long oldestExp = Long.MAX_VALUE;
        for (int probe = 0; probe < 8; probe++) {
            int idx = (slot + probe) & mask;
            long k = keys.get(idx);
            if (k == safeKey) {
                updateExpiryMax(expiry, idx, expiryMs);
                return;
            }
            if (k == EMPTY_KEY) {
                if (keys.compareAndSet(idx, EMPTY_KEY, safeKey)) {
                    expiry.set(idx, expiryMs);
                    return;
                }
                if (keys.get(idx) == safeKey) {
                    updateExpiryMax(expiry, idx, expiryMs);
                    return;
                }
            }
            long exp = expiry.get(idx);
            if (exp < oldestExp) {
                oldestExp = exp;
                oldestIdx = idx;
            }
        }
        keys.set(oldestIdx, safeKey);
        expiry.set(oldestIdx, expiryMs);
    }

    private static void putBedLockFree(long key) {
        long safeKey = sanitizeKey(key);
        int slot = PureFPSMath.mixHash64(safeKey) & BED_MASK;
        for (int probe = 0; probe < 8; probe++) {
            int idx = (slot + probe) & BED_MASK;
            long k = BED_KEYS.get(idx);
            if (k == safeKey) {
                return;
            }
            if (k == EMPTY_KEY && (BED_KEYS.compareAndSet(idx, EMPTY_KEY, safeKey) || BED_KEYS.get(idx) == safeKey)) {
                return;
            }
        }
        BED_KEYS.set(slot, safeKey);
    }

    private static boolean containsBedLockFree(long key) {
        long safeKey = sanitizeKey(key);
        int slot = PureFPSMath.mixHash64(safeKey) & BED_MASK;
        for (int probe = 0; probe < 8; probe++) {
            int idx = (slot + probe) & BED_MASK;
            long k = BED_KEYS.get(idx);
            if (k == EMPTY_KEY) {
                return false;
            }
            if (k == safeKey) {
                return true;
            }
        }
        return false;
    }
}
