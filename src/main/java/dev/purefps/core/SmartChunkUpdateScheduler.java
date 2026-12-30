package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.chunk.SetVisibility;
import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.EntityDragon;
import net.minecraft.entity.boss.EntityWither;
import net.minecraft.entity.item.EntityFallingBlock;
import net.minecraft.entity.item.EntityTNTPrimed;
import net.minecraft.entity.monster.EntityCreeper;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityFireball;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.MathHelper;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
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

    private static final int INITIAL_SCAN_SLOTS_PER_FRAME = 512;
    private static final int INITIAL_DISPATCH_MAX_PER_FRAME = 16;
    private static final int INITIAL_DISPATCH_MIN_PER_FRAME = 4;
    private static final int RING_NEAR_MAX_CHUNKS = 6;
    private static final int RING_MID_MAX_CHUNKS = 11;
    private static final int MAX_DESTRUCTIVE_ENTITIES = 256;

    /**
     * Singleton immuable pour les sous-chunks 100 % air (visibilité ouverte 6 faces, 0 géométrie, 0 TE) :
     * évite de laisser ~12 000 sections d'air à RD=16 en CompiledChunk.DUMMY (qui retourne isVisible() == false
     * et bloquait le BFS 360° ou créait des milliers de tâches worker inutiles lors du Freelook).
     */
    public static final CompiledChunk EMPTY_OPEN_COMPILED_CHUNK = new EmptyOpenCompiledChunk();

    private static final class EmptyOpenCompiledChunk extends CompiledChunk {
        EmptyOpenCompiledChunk() {
            super();
            super.setVisibility(IslandCoreCuller.allOpenVisibility());
        }

        @Override
        public boolean isEmpty() {
            return true;
        }

        @Override
        public boolean isLayerEmpty(EnumWorldBlockLayer layer) {
            return true;
        }

        @Override
        public boolean isLayerStarted(EnumWorldBlockLayer layer) {
            return false;
        }

        @Override
        public List<TileEntity> getTileEntities() {
            return Collections.emptyList();
        }

        @Override
        public boolean isVisible(EnumFacing facing1, EnumFacing facing2) {
            return true;
        }

        @Override
        protected void setLayerUsed(EnumWorldBlockLayer layer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setLayerStarted(EnumWorldBlockLayer layer) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addTileEntity(TileEntity tileEntityIn) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setVisibility(SetVisibility visibility) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void setState(WorldRenderer.State stateIn) {
            throw new UnsupportedOperationException();
        }
    }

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
    private static final int IN_FLIGHT_SIZE = 2048;
    private static final int IN_FLIGHT_MASK = IN_FLIGHT_SIZE - 1;
    private static final long[] IN_FLIGHT_BAKE_KEYS = new long[IN_FLIGHT_SIZE];
    private static final long[] IN_FLIGHT_BAKE_EXPIRY = new long[IN_FLIGHT_SIZE];

    private static volatile int[] activePlayerChunkX = new int[32];
    private static volatile int[] activePlayerChunkZ = new int[32];
    private static volatile int activePlayerCount = 0;

    private static int initialBakeCursor = 0;
    private static int initialBakeColCursor = 0;
    private static int radialRingStage = 0;
    private static int radialRingScannedSlots = 0;
    private static boolean radialRingSawPendingInStage = false;
    private static volatile int cleanSweepSlots = 0;
    private static volatile int pendingDirtySubchunks = 0;
    private static volatile boolean initialBakePending = true;
    private static volatile boolean airPromotedToOpen = false;
    private static volatile long lastChunkLoadMs = 0L;
    private static final AtomicInteger TERRAIN_MUTATION_REVISION = new AtomicInteger(1);
    private static long lastEntitySnapshotMs = 0L;

    // Télémétrie légère du ChunkRenderDispatcher (mise à jour par MixinChunkRenderDispatcher)
    private static volatile int dispatcherQueuedUpdates = 0;
    private static volatile int dispatcherQueueCapacity = 512;
    private static volatile int dispatcherFreeBuilders = 4;
    private static volatile int dispatcherPendingUploads = 0;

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
        initialBakeColCursor = 0;
        radialRingStage = 0;
        radialRingScannedSlots = 0;
        radialRingSawPendingInStage = false;
        cleanSweepSlots = 0;
        pendingDirtySubchunks = 0;
        initialBakePending = true;
        airPromotedToOpen = false;
        lastChunkLoadMs = System.currentTimeMillis();
        lastEntitySnapshotMs = 0L;
        dispatcherQueuedUpdates = 0;
        dispatcherPendingUploads = 0;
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

    public static void updateDispatcherTelemetry(int queuedUpdates, int queueCapacity, int freeBuilders, int pendingUploads) {
        dispatcherQueuedUpdates = Math.max(0, queuedUpdates);
        if (queueCapacity > 0) {
            dispatcherQueueCapacity = queueCapacity;
        }
        dispatcherFreeBuilders = Math.max(0, freeBuilders);
        dispatcherPendingUploads = Math.max(0, pendingUploads);
    }

    public static boolean consumeAirPromotedToOpen() {
        if (!airPromotedToOpen) {
            return false;
        }
        airPromotedToOpen = false;
        return true;
    }

    public static int getPendingDirtySubchunksEstimate() {
        return pendingDirtySubchunks;
    }

    private static void wakeBackgroundSweep() {
        radialRingStage = 0;
        radialRingScannedSlots = 0;
        radialRingSawPendingInStage = false;
        cleanSweepSlots = 0;
        initialBakePending = true;
    }

    public static void onViewFrustumShifted() {
        wakeBackgroundSweep();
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
        wakeBackgroundSweep();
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
        if (!initialBakePending) {
            wakeBackgroundSweep();
        }
    }

    /**
     * Dégèle immédiatement les chunks touchés par une explosion (Fireball, TNT, Creeper, Lit) même à 100+ blocs.
     */
    public static void markExplosion(double x, double y, double z, float strength, List<BlockPos> affectedPositions) {
        long expiry = System.currentTimeMillis() + EXPLOSION_TTL_MS;
        TERRAIN_MUTATION_REVISION.incrementAndGet();
        if (!initialBakePending) {
            wakeBackgroundSweep();
        }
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
                Chunk loadedChunk = (world != null) ? world.getChunkFromChunkCoords(cx, cz) : null;
                if (world != null && (loadedChunk == null || loadedChunk.isEmpty())) {
                    rc.setNeedsUpdate(false);
                    it.remove();
                    continue;
                }

                boolean uncompiled = (rc.getCompiledChunk() == CompiledChunk.DUMMY);
                // Promotion O(1) des sous-chunks d'air vides même dans le frustum (0 tâche worker inutile)
                if (uncompiled && loadedChunk != null && isAirSection(loadedChunk, cy)) {
                    rc.setCompiledChunk(EMPTY_OPEN_COMPILED_CHUNK);
                    rc.setNeedsUpdate(false);
                    it.remove();
                    airPromotedToOpen = true;
                    continue;
                }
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
            stepInitialFullMapBake(chunksToUpdate, viewFrustum, world, dispatcher, viewer, effectiveDeadline, nowMs);
        }
    }

    private static boolean isAirSection(Chunk chunk, int cy) {
        if (cy < 0 || cy >= 16) {
            return true;
        }
        ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
        return storages == null || cy >= storages.length || storages[cy] == null || storages[cy].isEmpty();
    }

    /**
     * Pré-compile à 360° autour du joueur (anneaux radiaux proches -> moyens -> lointains RD=16) tous les
     * sous-chunks chargés hors frustum pour un Freelook instantané sans pop-in ni déchargement :
     * - Priorité 1 : chunks dans chunksToUpdate (frustum) — jamais court-circuités.
     * - Priorité 2 : anneaux radiaux 360° (<=6, <=11, <=16+) avec budget doux par frame.
     * - Promotion O(1) des ~12 000 sous-chunks d'air vers EMPTY_OPEN_COMPILED_CHUNK (6 faces ouvertes).
     * - Ne bloque jamais sur rc.isNeedsUpdate() hors frustum et maintient un suivi exact pour canSkipDirtyScan.
     */
    private static void stepInitialFullMapBake(
            Set<RenderChunk> chunksToUpdate,
            ViewFrustum viewFrustum,
            WorldClient world,
            ChunkRenderDispatcher dispatcher,
            Entity viewer,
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
        int viewerCx;
        int viewerCz;
        if (viewer != null && Double.isFinite(viewer.posX) && Double.isFinite(viewer.posZ)) {
            viewerCx = MathHelper.floor_double(viewer.posX) >> 4;
            viewerCz = MathHelper.floor_double(viewer.posZ) >> 4;
        } else if (activePlayerCount > 0) {
            viewerCx = activePlayerChunkX[0];
            viewerCz = activePlayerChunkZ[0];
        } else {
            viewerCx = 0;
            viewerCz = 0;
        }

        boolean frustumBacklog = (chunksToUpdate != null && !chunksToUpdate.isEmpty());
        int queueCap = Math.max(64, dispatcherQueueCapacity);
        int maxBgQueued = Math.max(24, queueCap >> 1);
        int estQueued = dispatcherQueuedUpdates;
        int maxDispatchThisFrame;
        if (frustumBacklog || dispatcherPendingUploads >= 96 || estQueued >= maxBgQueued) {
            maxDispatchThisFrame = 0;
        } else {
            int availQueue = maxBgQueued - estQueued;
            int targetMax = (dispatcherFreeBuilders > 0) ? INITIAL_DISPATCH_MAX_PER_FRAME : INITIAL_DISPATCH_MIN_PER_FRAME;
            maxDispatchThisFrame = Math.min(targetMax, availQueue);
        }

        long sinceLoad = nowMs - lastChunkLoadMs;
        boolean perimeterSettled = sinceLoad < 0L || sinceLoad >= PERIMETER_NEIGHBOR_WAIT_MS;
        int dispatched = 0;
        int pendingDirtySeen = 0;
        int sweep = cleanSweepSlots;
        int ringLimit = (radialRingStage == 0)
                ? RING_NEAR_MAX_CHUNKS
                : (radialRingStage == 1 ? RING_MID_MAX_CHUNKS : Integer.MAX_VALUE);

        int colsTotal = ((total & 15) == 0) ? (total >>> 4) : 0;
        int horiz = (colsTotal > 0) ? (int) Math.round(Math.sqrt((double) colsTotal)) : 0;
        boolean columnMajor = (horiz > 0 && horiz * horiz * 16 == total);

        if (columnMajor) {
            if (initialBakeColCursor < 0 || initialBakeColCursor >= colsTotal) {
                initialBakeColCursor = 0;
            }
            int colsPerFrame = Math.min(colsTotal, Math.max(1, INITIAL_SCAN_SLOTS_PER_FRAME >>> 4));

            for (int cStep = 0; cStep < colsPerFrame; cStep++) {
                int col = initialBakeColCursor;
                initialBakeColCursor = (col + 1 < colsTotal) ? (col + 1) : 0;
                int lx = col % horiz;
                int lz = col / horiz;
                int colBase = (lz << 4) * horiz + lx;

                // Balayage rapide : si les 16 sections de la colonne sont déjà compilées et propres -> 0 lookup Chunk !
                boolean columnNeedsWork = false;
                BlockPos samplePos = null;
                for (int ly = 0; ly < 16; ly++) {
                    RenderChunk rc = allChunks[colBase + ly * horiz];
                    if (rc != null) {
                        if (samplePos == null) {
                            samplePos = rc.getPosition();
                        }
                        if (rc.getCompiledChunk() == CompiledChunk.DUMMY || rc.isNeedsUpdate()) {
                            columnNeedsWork = true;
                            break;
                        }
                    }
                }
                if (!columnNeedsWork || samplePos == null) {
                    sweep = Math.min(total, sweep + 16);
                    radialRingScannedSlots += 16;
                    if (radialRingScannedSlots >= total) {
                        if (radialRingStage < 2 && !radialRingSawPendingInStage) {
                            radialRingStage++;
                            ringLimit = (radialRingStage == 1) ? RING_MID_MAX_CHUNKS : Integer.MAX_VALUE;
                        }
                        radialRingScannedSlots = 0;
                        radialRingSawPendingInStage = false;
                    }
                    continue;
                }

                int cx = samplePos.getX() >> 4;
                int cz = samplePos.getZ() >> 4;
                Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
                if (chunk == null || chunk.isEmpty()) {
                    sweep = Math.min(total, sweep + 16);
                    radialRingScannedSlots += 16;
                    if (radialRingScannedSlots >= total) {
                        if (radialRingStage < 2 && !radialRingSawPendingInStage) {
                            radialRingStage++;
                            ringLimit = (radialRingStage == 1) ? RING_MID_MAX_CHUNKS : Integer.MAX_VALUE;
                        }
                        radialRingScannedSlots = 0;
                        radialRingSawPendingInStage = false;
                    }
                    continue;
                }

                ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
                int ringDist = Math.max(Math.abs(cx - viewerCx), Math.abs(cz - viewerCz));
                boolean inCurrentRing = (ringDist <= ringLimit);
                boolean neighborsChecked = false;
                boolean neighborsLoaded = false;

                for (int ly = 0; ly < 16; ly++) {
                    RenderChunk rc = allChunks[colBase + ly * horiz];
                    radialRingScannedSlots++;
                    if (rc == null) {
                        if (sweep < total) {
                            sweep++;
                        }
                        continue;
                    }
                    CompiledChunk cc = rc.getCompiledChunk();
                    boolean isDummy = (cc == CompiledChunk.DUMMY);
                    boolean needsUpd = rc.isNeedsUpdate();
                    if (!isDummy && !needsUpd) {
                        if (sweep < total) {
                            sweep++;
                        }
                        continue;
                    }

                    // Fix L584 : ne sauter que si réellement pris en charge par chunksToUpdate (frustum Passe 1)
                    if (chunksToUpdate != null && chunksToUpdate.contains(rc)) {
                        sweep = 0;
                        pendingDirtySeen++;
                        if (inCurrentRing) {
                            radialRingSawPendingInStage = true;
                        }
                        continue;
                    }

                    // Fix L614 : promouvoir en O(1) les sous-chunks 100 % air vers EMPTY_OPEN_COMPILED_CHUNK
                    boolean airSection = (storages == null || ly >= storages.length
                            || storages[ly] == null || storages[ly].isEmpty());
                    if (airSection) {
                        if (isDummy || shouldRebuildCompiledSubchunk(cx, ly, cz, nowMs)) {
                            rc.setCompiledChunk(EMPTY_OPEN_COMPILED_CHUNK);
                            rc.setNeedsUpdate(false);
                            airPromotedToOpen = true;
                        } else {
                            rc.setNeedsUpdate(false);
                            PureFPSConfig.throttledStaticUpdatesTotal++;
                        }
                        if (sweep < total) {
                            sweep++;
                        }
                        continue;
                    }

                    if (!isDummy && !shouldRebuildCompiledSubchunk(cx, ly, cz, nowMs)) {
                        // Chunk déjà compilé gelé hors frustum : efface le flag needsUpdate résiduel
                        rc.setNeedsUpdate(false);
                        PureFPSConfig.throttledStaticUpdatesTotal++;
                        if (sweep < total) {
                            sweep++;
                        }
                        continue;
                    }

                    sweep = 0;
                    pendingDirtySeen++;
                    if (!inCurrentRing) {
                        continue;
                    }
                    radialRingSawPendingInStage = true;

                    if (dispatched >= maxDispatchThisFrame) {
                        continue;
                    }

                    if (!perimeterSettled) {
                        if (!neighborsChecked) {
                            neighborsChecked = true;
                            neighborsLoaded = areCardinalNeighborsLoaded(world, cx, cz);
                        }
                        if (!neighborsLoaded) {
                            continue;
                        }
                    }

                    long subKey = packSubchunkKey(cx, ly, cz);
                    if (isInFlightBake(subKey, nowMs)) {
                        continue;
                    }

                    if (!dispatcher.updateChunkLater(rc)) {
                        maxDispatchThisFrame = 0;
                        continue;
                    }
                    markInFlightBake(subKey, nowMs + IN_FLIGHT_BAKE_COOLDOWN_MS);
                    rc.setNeedsUpdate(false);
                    dispatched++;

                    if (dispatched >= INITIAL_DISPATCH_MIN_PER_FRAME
                            && effectiveDeadline != 0L
                            && (effectiveDeadline - System.nanoTime()) < 0L) {
                        maxDispatchThisFrame = 0;
                    }
                }

                if (radialRingScannedSlots >= total) {
                    if (radialRingStage < 2 && !radialRingSawPendingInStage) {
                        radialRingStage++;
                        ringLimit = (radialRingStage == 1) ? RING_MID_MAX_CHUNKS : Integer.MAX_VALUE;
                    }
                    radialRingScannedSlots = 0;
                    radialRingSawPendingInStage = false;
                }
                if (dispatched > 0 && maxDispatchThisFrame == 0) {
                    break;
                }
            }
        } else {
            if (initialBakeCursor < 0 || initialBakeCursor >= total) {
                initialBakeCursor = 0;
            }
            int maxScan = Math.min(total, INITIAL_SCAN_SLOTS_PER_FRAME);
            int cachedCx = Integer.MIN_VALUE;
            int cachedCz = Integer.MIN_VALUE;
            Chunk cachedChunk = null;
            boolean cachedLoaded = false;

            for (int step = 0; step < maxScan; step++) {
                int idx = initialBakeCursor;
                initialBakeCursor = (idx + 1 < total) ? (idx + 1) : 0;
                radialRingScannedSlots++;

                RenderChunk rc = allChunks[idx];
                if (rc == null) {
                    if (sweep < total) {
                        sweep++;
                    }
                    continue;
                }
                CompiledChunk cc = rc.getCompiledChunk();
                boolean isDummy = (cc == CompiledChunk.DUMMY);
                boolean needsUpd = rc.isNeedsUpdate();
                if (!isDummy && !needsUpd) {
                    if (sweep < total) {
                        sweep++;
                    }
                    continue;
                }
                if (chunksToUpdate != null && chunksToUpdate.contains(rc)) {
                    sweep = 0;
                    pendingDirtySeen++;
                    radialRingSawPendingInStage = true;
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

                if (isAirSection(cachedChunk, cy)) {
                    if (isDummy || shouldRebuildCompiledSubchunk(cx, cy, cz, nowMs)) {
                        rc.setCompiledChunk(EMPTY_OPEN_COMPILED_CHUNK);
                        rc.setNeedsUpdate(false);
                        airPromotedToOpen = true;
                    } else {
                        rc.setNeedsUpdate(false);
                        PureFPSConfig.throttledStaticUpdatesTotal++;
                    }
                    if (sweep < total) {
                        sweep++;
                    }
                    continue;
                }

                if (!isDummy && !shouldRebuildCompiledSubchunk(cx, cy, cz, nowMs)) {
                    rc.setNeedsUpdate(false);
                    PureFPSConfig.throttledStaticUpdatesTotal++;
                    if (sweep < total) {
                        sweep++;
                    }
                    continue;
                }

                sweep = 0;
                pendingDirtySeen++;
                int ringDist = Math.max(Math.abs(cx - viewerCx), Math.abs(cz - viewerCz));
                if (ringDist > ringLimit) {
                    continue;
                }
                radialRingSawPendingInStage = true;

                if (dispatched >= maxDispatchThisFrame) {
                    continue;
                }
                if (!perimeterSettled && !areCardinalNeighborsLoaded(world, cx, cz)) {
                    continue;
                }

                long subKey = packSubchunkKey(cx, cy, cz);
                if (isInFlightBake(subKey, nowMs)) {
                    continue;
                }

                if (!dispatcher.updateChunkLater(rc)) {
                    maxDispatchThisFrame = 0;
                    continue;
                }
                markInFlightBake(subKey, nowMs + IN_FLIGHT_BAKE_COOLDOWN_MS);
                rc.setNeedsUpdate(false);
                dispatched++;

                if (dispatched >= INITIAL_DISPATCH_MIN_PER_FRAME
                        && effectiveDeadline != 0L
                        && (effectiveDeadline - System.nanoTime()) < 0L) {
                    break;
                }
            }

            if (radialRingScannedSlots >= total) {
                if (radialRingStage < 2 && !radialRingSawPendingInStage) {
                    radialRingStage++;
                }
                radialRingScannedSlots = 0;
                radialRingSawPendingInStage = false;
            }
        }

        cleanSweepSlots = sweep;
        pendingDirtySubchunks = pendingDirtySeen;
        if (sweep >= total && (sinceLoad < 0L || sinceLoad >= 1_000L)) {
            initialBakePending = false;
            radialRingStage = 2;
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
        int slot = PureFPSMath.mixHash64(safeKey) & IN_FLIGHT_MASK;
        for (int probe = 0; probe < 4; probe++) {
            int idx = (slot + probe) & IN_FLIGHT_MASK;
            long k = IN_FLIGHT_BAKE_KEYS[idx];
            if (k == EMPTY_KEY) {
                return false;
            }
            if (k == safeKey) {
                return IN_FLIGHT_BAKE_EXPIRY[idx] >= nowMs;
            }
        }
        return false;
    }

    private static void markInFlightBake(long key, long expiryMs) {
        long safeKey = sanitizeKey(key);
        int slot = PureFPSMath.mixHash64(safeKey) & IN_FLIGHT_MASK;
        int oldestIdx = slot;
        long oldestExp = Long.MAX_VALUE;
        for (int probe = 0; probe < 4; probe++) {
            int idx = (slot + probe) & IN_FLIGHT_MASK;
            long k = IN_FLIGHT_BAKE_KEYS[idx];
            if (k == safeKey || k == EMPTY_KEY) {
                IN_FLIGHT_BAKE_KEYS[idx] = safeKey;
                IN_FLIGHT_BAKE_EXPIRY[idx] = expiryMs;
                return;
            }
            long exp = IN_FLIGHT_BAKE_EXPIRY[idx];
            if (exp < oldestExp) {
                oldestExp = exp;
                oldestIdx = idx;
            }
        }
        IN_FLIGHT_BAKE_KEYS[oldestIdx] = safeKey;
        IN_FLIGHT_BAKE_EXPIRY[oldestIdx] = expiryMs;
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
