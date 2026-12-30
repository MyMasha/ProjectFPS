package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.Vec3;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLContext;

import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Moteur GPU Ultra-Haute-Fréquence d'Arènes Régionales MultiDraw Indirect + VAO GL 3.0 (MashClient Wave 2) :
 * - Tier-1 (OpenGL 4.3 / ARB_multi_draw_indirect) : stocke 4 sommets/quad (-33 % VRAM, bande passante et VS)
 *   + EBO 16-bit partagé (QuadIndexBuffer) lié dans le VAO GL30 + GL43.glMultiDrawElementsIndirect (1 draw/région).
 * - Tier-2 (OpenGL 1.4-4.2) : repli 6 sommets/quad GL14.glMultiDrawArrays(GL_TRIANGLES).
 * - Uploads zéro-stall : VBO arène GL_STATIC_DRAW + staging VBO orphelin + GL31.glCopyBufferSubData + libération
 *   différée 3 frames (zéro hazard mémoire GPU).
 * - Élimine les 2 fuites VRAM (libération off-thread drainée sur le thread principal + destruction des arènes vides > 5 s).
 */
public final class ChunkRegionManager {

    public static final int REGION_SHIFT = 7;
    public static final int REGION_SIZE = 1 << REGION_SHIFT; // 128
    public static final int REGION_MASK = REGION_SIZE - 1;   // 127

    public static final float ANTI_SEAM_SCALE = 1.000001F;
    private static final float ANTI_SEAM_BIAS = 8.0F - 8.0F * ANTI_SEAM_SCALE;
    public static final int INDIRECT_CMD_BYTES = 20;
    public static final int INDIRECT_RING_CAPACITY_CMDS_GL = 131072;   // 2.5 Mo x 3 = 7.5 Mo (RD=16 360° Freelook sans wrap)
    public static final int INDIRECT_RING_CAPACITY_CMDS_ZINK = 65536;  // 1.25 Mo x 3 = 3.75 Mo (Zink BAR heap=3 friendly)

    public static final float[] STATIC_ANTI_SEAM_MATRIX = computeStaticAntiSeamMatrix();

    private static final Set<ByteBuffer> WORKER_BAKED_BUFFERS =
            Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<ByteBuffer, Boolean>()));

    private static final Map<Long, RegionLayerArena> ARENAS = new HashMap<Long, RegionLayerArena>(128);
    private static final List<RegionLayerArena> ACTIVE_BATCH_ARENAS = new ArrayList<RegionLayerArena>(32);
    private static double[] arenaSortDistScratch = new double[64];

    // Pool lock-free partitionné en 3 buckets (64 Ko / 256 Ko / 512 Ko) pour éliminer les rejets de taille
    private static final int[] BUCKET_MAX = {64 * 1024, 256 * 1024, 512 * 1024};
    private static final int MAX_PER_BUCKET = 8;
    @SuppressWarnings("unchecked")
    private static final ConcurrentLinkedQueue<ByteBuffer>[] POOLS = new ConcurrentLinkedQueue[]{
            new ConcurrentLinkedQueue<ByteBuffer>(),
            new ConcurrentLinkedQueue<ByteBuffer>(),
            new ConcurrentLinkedQueue<ByteBuffer>()
    };
    private static final AtomicInteger[] POOL_COUNTS = {
            new AtomicInteger(0), new AtomicInteger(0), new AtomicInteger(0)
    };

    // File thread-safe pour libérer sur le thread GL les couches devenues vides depuis un worker (Fuite VRAM #1)
    private static final ConcurrentLinkedQueue<RenderChunk> PENDING_EMPTY_LAYER_CHUNKS =
            new ConcurrentLinkedQueue<RenderChunk>();

    // File de libération différée 3 frames (zéro hazard mémoire si le GPU lit encore frames N-1 / N-2)
    public static final int DEFERRED_FREE_FRAMES = 3;
    private static final ArrayDeque<DeferredSlotFree> DEFERRED_FREES = new ArrayDeque<DeferredSlotFree>(64);
    private static final ArrayDeque<DeferredGlDelete> DEFERRED_BUFFER_DELETES = new ArrayDeque<DeferredGlDelete>(32);
    private static final ArrayDeque<DeferredGlDelete> DEFERRED_VAO_DELETES = new ArrayDeque<DeferredGlDelete>(32);
    private static final List<RecycledArenaBuffer> RECYCLED_ARENAS = new ArrayList<RecycledArenaBuffer>(16);
    private static final int MAX_RECYCLED_ARENAS = 16;
    private static long currentFrameIndex = 0L;
    private static long lastArenaPruneMs = 0L;
    private static final long EMPTY_ARENA_GRACE_MS = 1_500L;
    private static final long EMPTY_ARENA_IN_RADIUS_GRACE_MS = 15_000L;
    private static final long EMPTY_ARENA_RECYCLE_TTL_MS = 10_000L;
    private static final int DENSE_FACE_CULL_THRESHOLD_QUADS = 256;
    public static final double FACE_CULL_MARGIN = 2.05D;

    // Suivi du lot d'uploads courant (distingue RESORT_TRANSPARENCY index-only d'un upload structurel)
    private static int batchStructuralUploads = 0;
    private static int batchIndexOnlyTranslucentUploads = 0;

    // Cache O(12 arènes) par couche opaque (0..2) : évite le scan O(1500) sur les frames sans BFS
    private static int arenaMutationRev = 1;
    private static boolean currentLayerListRevValid = false;
    private static int currentLayerListOrd = -1;
    private static int currentLayerListRev = 0;
    private static int currentLayerListCount = -1;

    private static final class LayerArenaCache {
        final ArrayList<RegionLayerArena> arenas = new ArrayList<RegionLayerArena>(32);
        int drawnSections = 0;
        int layerListRev = Integer.MIN_VALUE;
        int renderChunksCount = -1;
        int arenaMutationRev = Integer.MIN_VALUE;
        boolean canFaceCull = false;
        int camCellX = 0;
        int camCellY = 0;
        int camCellZ = 0;
        boolean valid = false;

        void clear() {
            arenas.clear();
            drawnSections = 0;
            layerListRev = Integer.MIN_VALUE;
            renderChunksCount = -1;
            arenaMutationRev = Integer.MIN_VALUE;
            canFaceCull = false;
            valid = false;
        }
    }

    private static final LayerArenaCache[] LAYER_ARENA_CACHES = new LayerArenaCache[]{
            new LayerArenaCache(), new LayerArenaCache(), new LayerArenaCache()
    };

    // Centre de rétention 360° (aucune région dans le rayon renderDistance + marge n'est évincée derrière la caméra)
    private static double retentionCenterX = Double.NaN;
    private static double retentionCenterZ = Double.NaN;
    private static int retentionRenderDistanceChunks = 16;

    // État du tri alpha index-only (EBO 16-bit + VAO par chunk TRANSLUCENT)
    private static final int TRANSLUCENT_INDEX_POOL_CAP = 32;
    private static final int TRANSLUCENT_INDEX_DEFAULT_BYTES = 16384; // ~1365 quads
    private static final ConcurrentLinkedQueue<ByteBuffer> TRANSLUCENT_INDEX_POOL =
            new ConcurrentLinkedQueue<ByteBuffer>();
    private static final AtomicInteger TRANSLUCENT_INDEX_POOL_COUNT = new AtomicInteger(0);
    private static final Map<WorldRenderer, SortedTranslucentIndices> PENDING_TRANSLUCENT_INDICES =
            new WeakHashMap<WorldRenderer, SortedTranslucentIndices>();
    private static final Map<VertexBuffer, TranslucentState> TRANSLUCENT_STATES =
            new WeakHashMap<VertexBuffer, TranslucentState>();
    private static final SortedTranslucentIndices SINGLE_QUAD_TRANSLUCENT_INDICES =
            new SortedTranslucentIndices(null, 4, 1);
    private static boolean pendingStaticTranslucentVbo = false;

    private static final ThreadLocal<TranslucentSortScratch> TRANSLUCENT_SORT_SCRATCH =
            ThreadLocal.withInitial(TranslucentSortScratch::new);

    // Staging Ring persistant triple-bufférisé pour batcher les copies vers les arènes régionales
    private static final int STAGING_RING_REGION_BYTES = 2 * 1024 * 1024; // 2 Mo x 3 = 6 Mo (Zink BAR friendly)
    private static final int STAGING_RING_ALIGN_BYTES = 16;
    private static final int COPY_BOXES_SUBDATA_THRESHOLD = 64;
    private static final int COPY_BOXES_QUIET_DRAWS = 32;
    private static final long COPY_BOXES_QUIET_FRAMES = 32L;
    private static final PersistentRingBuffer STAGING_RING =
            new PersistentRingBuffer(GL31.GL_COPY_READ_BUFFER, STAGING_RING_REGION_BYTES, STAGING_RING_ALIGN_BYTES);
    private static final List<RegionLayerArena> PENDING_UPLOAD_ARENAS = new ArrayList<RegionLayerArena>(32);
    private static final Map<RegionLayerArena, CopyBoxState> ARENA_COPY_BOXES =
            new IdentityHashMap<RegionLayerArena, CopyBoxState>();
    private static int pendingArenaCopyCount = 0;
    private static int stagingTrackedOffset = 0;
    private static int pendingStagingBufId = -1;
    private static int pendingStagingGen = -1;
    private static volatile boolean stagingRingFailed = false;

    private static final class CopyBoxState {
        int vboId;
        int copyBoxesSinceDraw;
        int drawsSinceLastCopy;
        long lastCopyFrame;

        CopyBoxState(int vboId) {
            this.vboId = vboId;
        }
    }

    // Passage zéro-allocation entre ChunkUploadTask.run() et uploadChunkLayerToArena() sur le thread GL principal
    private static ByteBuffer pendingPrebakedBuf = null;
    private static int pendingPrebakedVerts = 0;
    private static boolean pendingPrebakedIndexed = false;
    private static int pendingPrebakedPosX = 0;
    private static int pendingPrebakedPosY = 0;
    private static int pendingPrebakedPosZ = 0;
    private static int[] pendingPrebakedFaceStarts = null;
    private static int[] pendingPrebakedFaceCounts = null;
    private static final int[][] CONSUMED_FACE_RANGES = new int[2][];

    public static final int FACE_DOWN = 0;
    public static final int FACE_UP = 1;
    public static final int FACE_NORTH = 2;
    public static final int FACE_SOUTH = 3;
    public static final int FACE_WEST = 4;
    public static final int FACE_EAST = 5;
    public static final int FACE_UNASSIGNED = 6;
    public static final int FACE_BUCKET_COUNT = 7;

    public static void beginChunkUploadBatch() {
        batchStructuralUploads = 0;
        batchIndexOnlyTranslucentUploads = 0;
    }

    public static boolean wasLastUploadBatchIndexOnlyTranslucent() {
        return batchIndexOnlyTranslucentUploads > 0 && batchStructuralUploads == 0;
    }

    public static void setCurrentLayerListRevision(int layerOrd, int revision, int count) {
        currentLayerListOrd = layerOrd;
        currentLayerListRev = revision;
        currentLayerListCount = count;
        currentLayerListRevValid = (layerOrd >= 0 && layerOrd < 3 && count > 0);
    }

    public static void clearCurrentLayerListRevision() {
        currentLayerListRevValid = false;
        currentLayerListOrd = -1;
        currentLayerListCount = -1;
    }

    /**
     * Calcule le masque 7 bits des seaux de faces visibles d'un sous-chunk [min, min+16] depuis la position
     * réelle de la caméra monde (camX, camY, camZ), avec une marge conservatrice de 2.05 blocs couvrant
     * zNear (0.05) et les modèles 3D JSON débordant hors [0..1] ([-16..32]/16).
     */
    public static int computeVisibleFaceMask(double camX, double camY, double camZ, int minX, int minY, int minZ) {
        return computeVisibleFaceMaskWithMargin(camX, camY, camZ, minX, minY, minZ, FACE_CULL_MARGIN);
    }

    private static int computeVisibleFaceMaskWithMargin(
            double camX, double camY, double camZ, int minX, int minY, int minZ, double margin
    ) {
        if (!Double.isFinite(camX) || !Double.isFinite(camY) || !Double.isFinite(camZ)) {
            return 0x7F;
        }
        int mask = 1 << FACE_UNASSIGNED;
        if (camY < (double) (minY + 16) + margin) mask |= (1 << FACE_DOWN);
        if (camY > (double) minY - margin)        mask |= (1 << FACE_UP);
        if (camZ < (double) (minZ + 16) + margin) mask |= (1 << FACE_NORTH);
        if (camZ > (double) minZ - margin)        mask |= (1 << FACE_SOUTH);
        if (camX < (double) (minX + 16) + margin) mask |= (1 << FACE_WEST);
        if (camX > (double) minX - margin)        mask |= (1 << FACE_EAST);
        return mask;
    }

    private static final class WorkerScratch {
        byte[] buckets = new byte[4096];
        final int[] quadCounts = new int[FACE_BUCKET_COUNT];
        final int[] writeByteOff = new int[FACE_BUCKET_COUNT];

        byte[] ensureBuckets(int quadCount) {
            if (quadCount <= 0) {
                return buckets;
            }
            if (buckets.length < quadCount) {
                long doubled = (long) buckets.length << 1;
                int newCap = (int) Math.min(Math.max((long) quadCount, doubled), (long) (Integer.MAX_VALUE - 8));
                buckets = new byte[newCap];
            }
            return buckets;
        }
    }

    private static final ThreadLocal<WorkerScratch> WORKER_SCRATCH = ThreadLocal.withInitial(WorkerScratch::new);

    private static final int INITIAL_STAGING_BUFFER_BYTES = 262144;
    private static final int MAX_STAGING_BUFFER_BYTES = 16 * 1024 * 1024;
    private static final int INITIAL_INDIRECT_SCRATCH_CMDS = 8192;
    private static final int INITIAL_INDIRECT_SCRATCH_BYTES = INITIAL_INDIRECT_SCRATCH_CMDS * INDIRECT_CMD_BYTES;
    private static final int MAX_INDIRECT_SCRATCH_BYTES = 8 * 1024 * 1024;
    private static final int INITIAL_MULTIDRAW_SCRATCH_INTS = 1024;

    private static ByteBuffer stagingBuffer = ByteBuffer.allocateDirect(INITIAL_STAGING_BUFFER_BYTES).order(ByteOrder.nativeOrder());
    private static ByteBuffer indirectCmdScratch = ByteBuffer.allocateDirect(INITIAL_INDIRECT_SCRATCH_BYTES).order(ByteOrder.nativeOrder());
    private static IntBuffer multiFirstBuf = BufferUtils.createIntBuffer(INITIAL_MULTIDRAW_SCRATCH_INTS);
    private static IntBuffer multiCountBuf = BufferUtils.createIntBuffer(INITIAL_MULTIDRAW_SCRATCH_INTS);

    private static PersistentRingBuffer indirectRing = null;
    private static volatile boolean indirectRingFailed = false;

    private static PersistentRingBuffer getIndirectRing() {
        PersistentRingBuffer ring = indirectRing;
        if (ring == null) {
            int cmds = VulkanBackendHelper.isVulkanActive()
                    ? INDIRECT_RING_CAPACITY_CMDS_ZINK
                    : INDIRECT_RING_CAPACITY_CMDS_GL;
            ring = new PersistentRingBuffer(
                    GL40.GL_DRAW_INDIRECT_BUFFER,
                    cmds * INDIRECT_CMD_BYTES,
                    INDIRECT_CMD_BYTES
            );
            indirectRing = ring;
        }
        return ring;
    }

    /**
     * Met à jour la position du joueur et la render distance active afin de garantir la rétention VRAM 360°
     * de toutes les régions dans le rayon autour du joueur (Freelook instantané sans éviction prématurée).
     */
    public static void updateRetentionCenter(double viewX, double viewZ, int renderDistanceChunks) {
        if (Double.isFinite(viewX) && Double.isFinite(viewZ)) {
            retentionCenterX = viewX;
            retentionCenterZ = viewZ;
        }
        if (renderDistanceChunks > 0) {
            retentionRenderDistanceChunks = renderDistanceChunks;
        }
    }

    static boolean isArenaWithinRetentionRadius(RegionLayerArena arena) {
        if (arena == null || !Double.isFinite(retentionCenterX) || !Double.isFinite(retentionCenterZ)) {
            return false;
        }
        double radius = (double) (Math.max(8, retentionRenderDistanceChunks) + 2) * 16.0D + (double) REGION_SIZE;
        double centerX = (double) arena.originX + 64.0D;
        double centerZ = (double) arena.originZ + 64.0D;
        return Math.abs(centerX - retentionCenterX) <= radius
                && Math.abs(centerZ - retentionCenterZ) <= radius;
    }

    /**
     * Trie les arènes opaques visibles par distance² croissante à la caméra (Front-to-Back, zéro allocation)
     * afin de maximiser le rejet Early-Z / Hi-Z matériel GPU sur la couche SOLID sans discard.
     */
    static void sortArenasFrontToBack(List<RegionLayerArena> arenas, double refX, double refZ) {
        if (arenas == null || !Double.isFinite(refX) || !Double.isFinite(refZ)) {
            return;
        }
        int n = arenas.size();
        if (n <= 1) {
            return;
        }
        if (arenaSortDistScratch.length < n) {
            arenaSortDistScratch = new double[Math.max(n, arenaSortDistScratch.length << 1)];
        }
        double[] dists = arenaSortDistScratch;
        for (int i = 0; i < n; i++) {
            RegionLayerArena arena = arenas.get(i);
            double minX = (double) arena.originX;
            double maxX = minX + (double) REGION_SIZE;
            double minZ = (double) arena.originZ;
            double maxZ = minZ + (double) REGION_SIZE;
            double cx = refX < minX ? minX : (refX > maxX ? maxX : refX);
            double cz = refZ < minZ ? minZ : (refZ > maxZ ? maxZ : refZ);
            double dx = refX - cx;
            double dz = refZ - cz;
            double cdx = (minX + 64.0D) - refX;
            double cdz = (minZ + 64.0D) - refZ;
            dists[i] = (dx * dx + dz * dz) + (cdx * cdx + cdz * cdz) * 1.0E-4D;
        }
        for (int i = 1; i < n; i++) {
            RegionLayerArena keyArena = arenas.get(i);
            double keyDist = dists[i];
            int j = i - 1;
            while (j >= 0 && dists[j] > keyDist) {
                arenas.set(j + 1, arenas.get(j));
                dists[j + 1] = dists[j];
                j--;
            }
            arenas.set(j + 1, keyArena);
            dists[j + 1] = keyDist;
        }
    }

    private static volatile boolean glCapsInitialized = false;
    private static volatile boolean hasGL15 = false;
    private static volatile boolean hasGL14 = false;
    private static volatile boolean hasGL30Vao = false;
    private static volatile boolean hasGL31Copy = false;
    private static volatile boolean hasGL43Indirect = false;
    private static volatile boolean hasArbIndirect = false;

    private static final class DeferredSlotFree {
        final RegionLayerArena arena;
        final int firstVertex;
        final int allocVertices;
        final long retireFrame;

        DeferredSlotFree(RegionLayerArena arena, int firstVertex, int allocVertices, long retireFrame) {
            this.arena = arena;
            this.firstVertex = firstVertex;
            this.allocVertices = allocVertices;
            this.retireFrame = retireFrame;
        }
    }

    private static final class DeferredGlDelete {
        final int id;
        final long retireFrame;

        DeferredGlDelete(int id, long retireFrame) {
            this.id = id;
            this.retireFrame = retireFrame;
        }
    }

    private static final class RecycledArenaBuffer {
        final int vboId;
        final int vaoId;
        final int capacityVertices;
        final boolean indexedQuads;
        final long idleSinceMs;

        RecycledArenaBuffer(int vboId, int vaoId, int capacityVertices, boolean indexedQuads, long idleSinceMs) {
            this.vboId = vboId;
            this.vaoId = vaoId;
            this.capacityVertices = capacityVertices;
            this.indexedQuads = indexedQuads;
            this.idleSinceMs = idleSinceMs;
        }
    }

    private static final class SortedTranslucentIndices {
        final ByteBuffer indexBuffer;
        final int vertexCount;
        final int quadCount;

        SortedTranslucentIndices(ByteBuffer indexBuffer, int vertexCount, int quadCount) {
            this.indexBuffer = indexBuffer;
            this.vertexCount = vertexCount;
            this.quadCount = quadCount;
        }
    }

    private static final class TranslucentState {
        WeakReference<CompiledChunk> compiledChunk;
        int vboId = -1;
        int eboId = -1;
        int vaoId = -1;
        int vaoVboId = -1;
        int vaoEboId = -1;
        boolean vaoFailed = false;
        int vertexVersion = 0;
        int indexVersion = 0;
        final TranslucentBatch.Slot slot = new TranslucentBatch.Slot();

        TranslucentState(CompiledChunk cc) {
            this.compiledChunk = new WeakReference<CompiledChunk>(cc);
        }
    }

    private static final class TranslucentSortScratch {
        float[] distances = new float[512];
        int[] indices = new int[512];

        void ensureCapacity(int quadCount) {
            if (distances.length < quadCount) {
                int newCap = Math.max(quadCount, (int) Math.min(Integer.MAX_VALUE, (long) distances.length * 2L));
                distances = new float[newCap];
                indices = new int[newCap];
            }
        }
    }

    private ChunkRegionManager() {
    }

    public static float[] computeStaticAntiSeamMatrix() {
        float f = ANTI_SEAM_SCALE;
        float t = 8.0F * f - 8.0F;
        return new float[]{
                f, 0.0F, 0.0F, 0.0F,
                0.0F, f, 0.0F, 0.0F,
                0.0F, 0.0F, f, 0.0F,
                t, t, t, 1.0F
        };
    }

    public static void fillStaticAntiSeamMatrix(FloatBuffer dst) {
        if (dst == null || dst.capacity() < 16) {
            return;
        }
        dst.clear();
        dst.put(STATIC_ANTI_SEAM_MATRIX, 0, 16);
        dst.flip();
    }

    /**
     * Initialise les capacités OpenGL dès la création du contexte (sans verrouiller OpenGlHelper.useVbo()).
     */
    public static void initCapabilitiesEarly() {
        if (glCapsInitialized) {
            return;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null) {
                return;
            }
            hasGL15 = caps.OpenGL15;
            hasGL14 = caps.OpenGL14;
            hasGL30Vao = caps.OpenGL30;
            hasGL31Copy = caps.OpenGL31;
            hasGL43Indirect = caps.OpenGL43;
            hasArbIndirect = caps.GL_ARB_multi_draw_indirect;
            glCapsInitialized = true;
        } catch (Exception | LinkageError ignored) {
        }
    }

    public static boolean isSupported() {
        if (!glCapsInitialized) {
            initCapabilitiesEarly();
        }
        return glCapsInitialized && hasGL15 && OpenGlHelper.useVbo();
    }

    public static boolean isMultiDrawSupported() {
        if (!glCapsInitialized) {
            initCapabilitiesEarly();
        }
        return glCapsInitialized && hasGL15 && hasGL14 && OpenGlHelper.useVbo();
    }

    public static boolean isIndirectDrawSupported() {
        if (!glCapsInitialized) {
            initCapabilitiesEarly();
        }
        return glCapsInitialized
                && (hasGL43Indirect || hasArbIndirect)
                && hasGL30Vao
                && !indirectRingFailed
                && PureFPSConfig.hardwareRegionVao
                && QuadIndexBuffer.isSupported()
                && OpenGlHelper.useVbo();
    }

    /**
     * Lecture thread-safe depuis les threads workers (ne touche jamais GLContext).
     */
    public static boolean isMultiDrawReadyForWorkers() {
        return glCapsInitialized && hasGL15 && hasGL14;
    }

    public static boolean isIndirectReadyForWorkers() {
        return glCapsInitialized
                && (hasGL43Indirect || hasArbIndirect)
                && hasGL30Vao
                && !indirectRingFailed
                && PureFPSConfig.hardwareRegionVao;
    }

    public static boolean isTranslucentIndexSortReadyForWorkers() {
        return glCapsInitialized && hasGL15 && OpenGlHelper.useVbo();
    }

    public static boolean canSkipVao0ClientStates(EnumWorldBlockLayer layer) {
        return PureFPSConfig.enabled
                && PureFPSConfig.regionMultiDraw
                && hasGL30Vao
                && PureFPSConfig.hardwareRegionVao
                && (layer == EnumWorldBlockLayer.TRANSLUCENT ? isSupported() : isMultiDrawSupported());
    }

    public static void enableBlockClientStates() {
        setBlockClientStates(true);
    }

    public static void disableBlockClientStates() {
        setBlockClientStates(false);
        GlStateManager.resetColor();
    }

    private static void setBlockClientStates(boolean enable) {
        setClientState(GL11.GL_VERTEX_ARRAY, enable);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        setClientState(GL11.GL_TEXTURE_COORD_ARRAY, enable);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        setClientState(GL11.GL_TEXTURE_COORD_ARRAY, enable);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        setClientState(GL11.GL_COLOR_ARRAY, enable);
    }

    private static void setClientState(int cap, boolean enable) {
        if (enable) {
            GL11.glEnableClientState(cap);
        } else {
            GL11.glDisableClientState(cap);
        }
    }

    /**
     * Enqueue un RenderChunk depuis un worker thread afin de libérer ses couches devenues vides sur le thread GL.
     */
    public static void enqueueDeferredEmptyLayerCheck(RenderChunk chunk) {
        if (chunk != null) {
            PENDING_EMPTY_LAYER_CHUNKS.offer(chunk);
        }
    }

    /**
     * Draine sur le thread GL principal les libérations de couches vides signalées par les workers.
     */
    public static void drainPendingEmptyLayerChecks() {
        RenderChunk rc;
        EnumWorldBlockLayer[] layers = WorldLookupCaches.BLOCK_LAYERS;
        while ((rc = PENDING_EMPTY_LAYER_CHUNKS.poll()) != null) {
            CompiledChunk compiled = rc.getCompiledChunk();
            for (int i = 0; i < 3; i++) {
                if (compiled == null || compiled == CompiledChunk.DUMMY || compiled.isLayerEmpty(layers[i])) {
                    VertexBuffer vb = rc.getVertexBufferByLayer(i);
                    if (vb != null) {
                        MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
                        if (fvb.purefps$getArena() != null) {
                            fvb.purefps$releaseArenaSlot();
                            fvb.purefps$setVertexCount(0);
                            batchStructuralUploads++;
                            arenaMutationRev++;
                        }
                    }
                }
            }
        }
    }

    public static void scheduleArenaSlotFree(RegionLayerArena arena, int firstVertex, int allocVertices) {
        if (arena == null || arena.vboId <= 0 || firstVertex < 0 || allocVertices <= 0) {
            return;
        }
        arenaMutationRev++;
        DEFERRED_FREES.addLast(new DeferredSlotFree(arena, firstVertex, allocVertices, currentFrameIndex + DEFERRED_FREE_FRAMES));
    }

    public static void scheduleBufferDelete(int bufferId) {
        if (bufferId <= 0) {
            return;
        }
        GlStateCache.onBufferDeleted(bufferId);
        DEFERRED_BUFFER_DELETES.addLast(new DeferredGlDelete(bufferId, currentFrameIndex + DEFERRED_FREE_FRAMES));
    }

    public static void scheduleVaoDelete(int vaoId) {
        if (vaoId <= 0) {
            return;
        }
        DEFERRED_VAO_DELETES.addLast(new DeferredGlDelete(vaoId, currentFrameIndex + DEFERRED_FREE_FRAMES));
    }

    public static void onFrameStart() {
        currentFrameIndex++;
        SmartAnimations.onFrameStart();
        drainDeferredFrees(currentFrameIndex, System.currentTimeMillis());
    }

    static void drainDeferredFrees(long frameIndex, long nowMs) {
        while (!DEFERRED_FREES.isEmpty()) {
            DeferredSlotFree head = DEFERRED_FREES.peekFirst();
            if (head == null) {
                DEFERRED_FREES.pollFirst();
                continue;
            }
            if (head.retireFrame > frameIndex) {
                break;
            }
            DEFERRED_FREES.pollFirst();
            if (head.arena != null && head.arena.vboId > 0) {
                head.arena.allocator.free(head.firstVertex, head.allocVertices);
                head.arena.markFreeCheck(nowMs);
            }
        }

        while (!DEFERRED_BUFFER_DELETES.isEmpty()) {
            DeferredGlDelete head = DEFERRED_BUFFER_DELETES.peekFirst();
            if (head == null) {
                DEFERRED_BUFFER_DELETES.pollFirst();
                continue;
            }
            if (head.retireFrame > frameIndex) {
                break;
            }
            DEFERRED_BUFFER_DELETES.pollFirst();
            GlStateCache.deleteBufferSafe(head.id);
        }

        while (!DEFERRED_VAO_DELETES.isEmpty()) {
            DeferredGlDelete head = DEFERRED_VAO_DELETES.peekFirst();
            if (head == null) {
                DEFERRED_VAO_DELETES.pollFirst();
                continue;
            }
            if (head.retireFrame > frameIndex) {
                break;
            }
            DEFERRED_VAO_DELETES.pollFirst();
            GlStateCache.deleteVaoSafe(head.id);
        }

        if ((!ARENAS.isEmpty() || !RECYCLED_ARENAS.isEmpty()) && (nowMs - lastArenaPruneMs >= 250L || nowMs < lastArenaPruneMs)) {
            lastArenaPruneMs = nowMs;
            Iterator<Map.Entry<Long, RegionLayerArena>> it = ARENAS.entrySet().iterator();
            while (it.hasNext()) {
                RegionLayerArena arena = it.next().getValue();
                if (arena == null) {
                    it.remove();
                    continue;
                }
                if (arena.allocator.getLiveAllocations() == 0
                        && !arena.pendingUploadQueued
                        && arena.pendingCopyCount == 0
                        && !hasPendingDeferredFree(arena)) {
                    long graceMs = isArenaWithinRetentionRadius(arena)
                            ? EMPTY_ARENA_IN_RADIUS_GRACE_MS
                            : EMPTY_ARENA_GRACE_MS;
                    if (arena.emptySinceMs == 0L || nowMs < arena.emptySinceMs) {
                        arena.emptySinceMs = nowMs;
                    } else if ((nowMs - arena.emptySinceMs) >= graceMs) {
                        if (arena.vboId > 0 && RECYCLED_ARENAS.size() < MAX_RECYCLED_ARENAS) {
                            RECYCLED_ARENAS.add(new RecycledArenaBuffer(
                                    arena.vboId, arena.vaoId, arena.capacityVertices, arena.indexedQuads, nowMs
                            ));
                            arena.vboId = -1;
                            arena.vaoId = -1;
                            arena.capacityVertices = 0;
                            arena.batchSize = 0;
                            arena.allocator.reset();
                        } else {
                            arena.destroy();
                        }
                        ARENA_COPY_BOXES.remove(arena);
                        it.remove();
                        arenaMutationRev++;
                    }
                } else {
                    arena.emptySinceMs = 0L;
                }
            }

            if (!RECYCLED_ARENAS.isEmpty()) {
                for (int i = RECYCLED_ARENAS.size() - 1; i >= 0; i--) {
                    RecycledArenaBuffer rec = RECYCLED_ARENAS.get(i);
                    if (rec == null) {
                        RECYCLED_ARENAS.remove(i);
                        continue;
                    }
                    if (nowMs < rec.idleSinceMs || (nowMs - rec.idleSinceMs) >= EMPTY_ARENA_RECYCLE_TTL_MS) {
                        GlStateCache.deleteVaoSafe(rec.vaoId);
                        GlStateCache.deleteBufferSafe(rec.vboId);
                        RECYCLED_ARENAS.remove(i);
                    }
                }
            }
        }
    }

    private static boolean hasPendingDeferredFree(RegionLayerArena arena) {
        if (DEFERRED_FREES.isEmpty() || arena == null) {
            return false;
        }
        for (DeferredSlotFree d : DEFERRED_FREES) {
            if (d != null && d.arena == arena) {
                return true;
            }
        }
        return false;
    }

    private static RecycledArenaBuffer pollRecycledArenaBuffer(boolean indexedQuads, int requiredVertices) {
        if (RECYCLED_ARENAS.isEmpty()) {
            return null;
        }
        int bestIdx = -1;
        int bestCap = Integer.MAX_VALUE;
        int fallbackIdx = -1;
        int fallbackCap = -1;
        for (int i = 0; i < RECYCLED_ARENAS.size(); i++) {
            RecycledArenaBuffer r = RECYCLED_ARENAS.get(i);
            if (r == null || r.indexedQuads != indexedQuads || r.vboId <= 0) {
                continue;
            }
            if (r.capacityVertices >= requiredVertices) {
                if (r.capacityVertices < bestCap) {
                    bestCap = r.capacityVertices;
                    bestIdx = i;
                }
            } else if (r.capacityVertices > fallbackCap) {
                fallbackCap = r.capacityVertices;
                fallbackIdx = i;
            }
        }
        int pick = (bestIdx >= 0) ? bestIdx : fallbackIdx;
        return (pick >= 0) ? RECYCLED_ARENAS.remove(pick) : null;
    }

    // --- Helpers de tests unitaires ---
    static void scheduleDeferredFreeForTest(RegionLayerArena arena, int firstVert, int allocVerts, long currentFrame) {
        currentFrameIndex = currentFrame;
        DEFERRED_FREES.addLast(new DeferredSlotFree(arena, firstVert, allocVerts, currentFrame + DEFERRED_FREE_FRAMES));
    }

    static void clearDeferredFreesForTest() {
        DEFERRED_FREES.clear();
        DEFERRED_BUFFER_DELETES.clear();
        DEFERRED_VAO_DELETES.clear();
        currentFrameIndex = 0L;
    }

    public static ByteBuffer acquireWorkerTriBuffer(int requiredBytes) {
        if (requiredBytes <= 0) {
            return ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder());
        }
        for (int i = 0; i < BUCKET_MAX.length; i++) {
            if (requiredBytes <= BUCKET_MAX[i]) {
                ByteBuffer b = pollBucket(POOLS[i], POOL_COUNTS[i], requiredBytes);
                return b != null ? b : ByteBuffer.allocateDirect(BUCKET_MAX[i]).order(ByteOrder.nativeOrder());
            }
        }
        return ByteBuffer.allocateDirect(requiredBytes).order(ByteOrder.nativeOrder());
    }

    private static void decrementNonNegative(AtomicInteger count) {
        int c;
        do {
            c = count.get();
            if (c <= 0) {
                return;
            }
        } while (!count.compareAndSet(c, c - 1));
    }

    private static ByteBuffer pollBucket(ConcurrentLinkedQueue<ByteBuffer> queue, AtomicInteger count, int requiredBytes) {
        ByteBuffer candidate = queue.poll();
        if (candidate != null) {
            decrementNonNegative(count);
            if (candidate.capacity() >= requiredBytes) {
                candidate.clear();
                return candidate;
            }
        }
        return null;
    }

    public static void releaseWorkerTriBuffer(ByteBuffer buf) {
        if (buf == null || !buf.isDirect() || buf.isReadOnly()) {
            return;
        }
        int cap = buf.capacity();
        if (cap < BUCKET_MAX[0] || cap > BUCKET_MAX[BUCKET_MAX.length - 1]) {
            return;
        }
        buf.clear();
        for (int i = BUCKET_MAX.length - 1; i >= 0; i--) {
            if (cap >= BUCKET_MAX[i]) {
                offerBucket(POOLS[i], POOL_COUNTS[i], buf);
                return;
            }
        }
    }

    private static void offerBucket(ConcurrentLinkedQueue<ByteBuffer> queue, AtomicInteger count, ByteBuffer buf) {
        if (count.get() >= MAX_PER_BUCKET) {
            return;
        }
        if (count.incrementAndGet() <= MAX_PER_BUCKET) {
            queue.offer(buf);
        } else {
            decrementNonNegative(count);
        }
    }

    public static final class PrebakedChunk {
        public final ByteBuffer buffer;
        public final int vertices;
        public final boolean indexedQuads;
        public final int[] faceStarts;
        public final int[] faceCounts;

        PrebakedChunk(ByteBuffer buffer, int vertices, boolean indexedQuads, int[] faceStarts, int[] faceCounts) {
            this.buffer = buffer;
            this.vertices = vertices;
            this.indexedQuads = indexedQuads;
            this.faceStarts = faceStarts;
            this.faceCounts = faceCounts;
        }
    }

    /**
     * Classifie un quad (4 sommets de 28 octets) dans l'un des 7 seaux de direction par sa normale
     * géométrique (v1 - v0) x (v2 - v0) :
     * 0=DOWN(-Y), 1=UP(+Y), 2=NORTH(-Z), 3=SOUTH(+Z), 4=WEST(-X), 5=EAST(+X), 6=UNASSIGNED (diagonales/pentes).
     */
    public static int classifyQuadFace(ByteBuffer srcBytes, int quadByteOffset) {
        if (srcBytes == null || quadByteOffset < 0 || quadByteOffset > srcBytes.capacity() - 112) {
            return FACE_UNASSIGNED;
        }
        float x0 = srcBytes.getFloat(quadByteOffset);
        float y0 = srcBytes.getFloat(quadByteOffset + 4);
        float z0 = srcBytes.getFloat(quadByteOffset + 8);

        float e1x = srcBytes.getFloat(quadByteOffset + 28) - x0;
        float e1y = srcBytes.getFloat(quadByteOffset + 32) - y0;
        float e1z = srcBytes.getFloat(quadByteOffset + 36) - z0;

        float e2x = srcBytes.getFloat(quadByteOffset + 56) - x0;
        float e2y = srcBytes.getFloat(quadByteOffset + 60) - y0;
        float e2z = srcBytes.getFloat(quadByteOffset + 64) - z0;

        float nx = e1y * e2z - e1z * e2y;
        float ny = e1z * e2x - e1x * e2z;
        float nz = e1x * e2y - e1y * e2x;

        float nx2 = nx * nx;
        float ny2 = ny * ny;
        float nz2 = nz * nz;
        float lenSq = nx2 + ny2 + nz2;
        if (!(lenSq >= 1.0E-8F) || Float.isInfinite(lenSq)) {
            return FACE_UNASSIGNED;
        }
        float axisThreshold = lenSq * 0.998F;
        if (ny2 >= axisThreshold) {
            return ny < 0.0F ? FACE_DOWN : FACE_UP;
        }
        if (nz2 >= axisThreshold) {
            return nz < 0.0F ? FACE_NORTH : FACE_SOUTH;
        }
        if (nx2 >= axisThreshold) {
            return nx < 0.0F ? FACE_WEST : FACE_EAST;
        }
        return FACE_UNASSIGNED;
    }

    private static byte[] classifyAndPlanBuckets(
            ByteBuffer srcBytes,
            int quadCount,
            int vertsPerQuad,
            WorkerScratch scratch,
            int[] outFaceStarts,
            int[] outFaceCounts
    ) {
        byte[] buckets = scratch.ensureBuckets(quadCount);
        int[] quadCounts = scratch.quadCounts;
        Arrays.fill(quadCounts, 0);
        for (int q = 0; q < quadCount; q++) {
            int b = classifyQuadFace(srcBytes, q * 112);
            buckets[q] = (byte) b;
            quadCounts[b]++;
        }
        int[] writeByteOff = scratch.writeByteOff;
        int runningVert = 0;
        for (int b = 0; b < FACE_BUCKET_COUNT; b++) {
            int verts = quadCounts[b] * vertsPerQuad;
            outFaceStarts[b] = runningVert;
            outFaceCounts[b] = verts;
            writeByteOff[b] = runningVert * RegionLayerArena.VERTEX_STRIDE_BYTES;
            runningVert += verts;
        }
        return buckets;
    }

    private static void writeVertex(ByteBuffer dst, int off, float x, float y, float z, long a, long b) {
        dst.putFloat(off, x);
        dst.putFloat(off + 4, y);
        dst.putFloat(off + 8, z);
        dst.putLong(off + 12, a);
        dst.putLong(off + 20, b);
    }

    private static void writeQuadAsTriangles(
            ByteBuffer src, int srcOff, ByteBuffer dst, int dstOff,
            float biasX, float biasY, float biasZ
    ) {
        float x0 = src.getFloat(srcOff) * ANTI_SEAM_SCALE + biasX;
        float y0 = src.getFloat(srcOff + 4) * ANTI_SEAM_SCALE + biasY;
        float z0 = src.getFloat(srcOff + 8) * ANTI_SEAM_SCALE + biasZ;
        long a0 = src.getLong(srcOff + 12);
        long b0 = src.getLong(srcOff + 20);

        float x1 = src.getFloat(srcOff + 28) * ANTI_SEAM_SCALE + biasX;
        float y1 = src.getFloat(srcOff + 32) * ANTI_SEAM_SCALE + biasY;
        float z1 = src.getFloat(srcOff + 36) * ANTI_SEAM_SCALE + biasZ;
        long a1 = src.getLong(srcOff + 40);
        long b1 = src.getLong(srcOff + 48);

        float x2 = src.getFloat(srcOff + 56) * ANTI_SEAM_SCALE + biasX;
        float y2 = src.getFloat(srcOff + 60) * ANTI_SEAM_SCALE + biasY;
        float z2 = src.getFloat(srcOff + 64) * ANTI_SEAM_SCALE + biasZ;
        long a2 = src.getLong(srcOff + 68);
        long b2 = src.getLong(srcOff + 76);

        float x3 = src.getFloat(srcOff + 84) * ANTI_SEAM_SCALE + biasX;
        float y3 = src.getFloat(srcOff + 88) * ANTI_SEAM_SCALE + biasY;
        float z3 = src.getFloat(srcOff + 92) * ANTI_SEAM_SCALE + biasZ;
        long a3 = src.getLong(srcOff + 96);
        long b3 = src.getLong(srcOff + 104);

        writeVertex(dst, dstOff, x0, y0, z0, a0, b0);
        writeVertex(dst, dstOff + 28, x1, y1, z1, a1, b1);
        writeVertex(dst, dstOff + 56, x2, y2, z2, a2, b2);
        writeVertex(dst, dstOff + 84, x2, y2, z2, a2, b2);
        writeVertex(dst, dstOff + 112, x3, y3, z3, a3, b3);
        writeVertex(dst, dstOff + 140, x0, y0, z0, a0, b0);
    }

    /**
     * Partitionne les quads en 7 plages contiguës (6 directions + UNASSIGNED) et applique la transformation
     * régionale anti-couture en 4 sommets/quad (Tier-1 glMultiDrawElementsIndirect).
     */
    public static void partitionAndTransformQuads(
            ByteBuffer srcBytes,
            int quadVertexCount,
            float localOffsetX,
            float localOffsetY,
            float localOffsetZ,
            ByteBuffer dstBytes,
            int[] outFaceStarts,
            int[] outFaceCounts
    ) {
        if (srcBytes == null || dstBytes == null || outFaceStarts == null || outFaceCounts == null
                || outFaceStarts.length < FACE_BUCKET_COUNT || outFaceCounts.length < FACE_BUCKET_COUNT
                || quadVertexCount < 4) {
            if (dstBytes != null) {
                dstBytes.clear();
                dstBytes.limit(0);
            }
            return;
        }
        int quadCount = quadVertexCount >>> 2;
        long requiredBytesLong = (long) quadCount * (RegionLayerArena.VERTEX_STRIDE_BYTES * 4L);
        if (requiredBytesLong <= 0L || requiredBytesLong > srcBytes.capacity() || requiredBytesLong > dstBytes.capacity()) {
            dstBytes.clear();
            dstBytes.limit(0);
            return;
        }
        int requiredBytes = (int) requiredBytesLong;
        WorkerScratch scratch = WORKER_SCRATCH.get();

        int prevPos = srcBytes.position();
        int prevLimit = srcBytes.limit();
        try {
            if (prevLimit < requiredBytes) {
                srcBytes.limit(requiredBytes);
            }
            srcBytes.position(0);

            byte[] buckets = classifyAndPlanBuckets(srcBytes, quadCount, 4, scratch, outFaceStarts, outFaceCounts);
            int[] writeByteOff = scratch.writeByteOff;

            dstBytes.clear();
            float biasX = ANTI_SEAM_BIAS + localOffsetX;
            float biasY = ANTI_SEAM_BIAS + localOffsetY;
            float biasZ = ANTI_SEAM_BIAS + localOffsetZ;

            int srcOff = 0;
            for (int q = 0; q < quadCount; q++) {
                int b = buckets[q] & 7;
                if (b >= FACE_BUCKET_COUNT) {
                    b = FACE_UNASSIGNED;
                }
                int dstOff = writeByteOff[b];
                for (int v = 0; v < 4; v++) {
                    int so = srcOff + v * 28;
                    int doff = dstOff + v * 28;
                    dstBytes.putFloat(doff, srcBytes.getFloat(so) * ANTI_SEAM_SCALE + biasX);
                    dstBytes.putFloat(doff + 4, srcBytes.getFloat(so + 4) * ANTI_SEAM_SCALE + biasY);
                    dstBytes.putFloat(doff + 8, srcBytes.getFloat(so + 8) * ANTI_SEAM_SCALE + biasZ);
                    dstBytes.putLong(doff + 12, srcBytes.getLong(so + 12));
                    dstBytes.putLong(doff + 20, srcBytes.getLong(so + 20));
                }
                writeByteOff[b] = dstOff + 112;
                srcOff += 112;
            }

            dstBytes.position(0);
            dstBytes.limit(requiredBytes);
        } finally {
            srcBytes.position(0);
            srcBytes.limit(prevLimit);
            srcBytes.position(prevPos);
        }
    }

    /**
     * Partitionne les quads en 7 plages contiguës (6 directions + UNASSIGNED) et les déplie en 6 sommets/quad
     * GL_TRIANGLES avec transformation régionale anti-couture (Tier-2 glMultiDrawArrays).
     */
    public static int partitionAndTransformQuadsToTriangles(
            ByteBuffer srcBytes,
            int quadVertexCount,
            float localOffsetX,
            float localOffsetY,
            float localOffsetZ,
            ByteBuffer dstBytes,
            int[] outFaceStarts,
            int[] outFaceCounts
    ) {
        if (srcBytes == null || dstBytes == null || outFaceStarts == null || outFaceCounts == null
                || outFaceStarts.length < FACE_BUCKET_COUNT || outFaceCounts.length < FACE_BUCKET_COUNT
                || quadVertexCount < 4) {
            if (dstBytes != null) {
                dstBytes.clear();
                dstBytes.limit(0);
            }
            return 0;
        }
        int quadCount = quadVertexCount >>> 2;
        long triVertexCountLong = (long) quadCount * 6L;
        long requiredSrcBytesLong = (long) quadCount * (RegionLayerArena.VERTEX_STRIDE_BYTES * 4L);
        long requiredDstBytesLong = triVertexCountLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (triVertexCountLong <= 0L || triVertexCountLong > Integer.MAX_VALUE
                || requiredSrcBytesLong <= 0L || requiredSrcBytesLong > srcBytes.capacity()
                || requiredDstBytesLong <= 0L || requiredDstBytesLong > dstBytes.capacity()) {
            dstBytes.clear();
            dstBytes.limit(0);
            return 0;
        }
        int triVertexCount = (int) triVertexCountLong;
        int requiredSrcBytes = (int) requiredSrcBytesLong;
        int requiredDstBytes = (int) requiredDstBytesLong;
        WorkerScratch scratch = WORKER_SCRATCH.get();

        int prevPos = srcBytes.position();
        int prevLimit = srcBytes.limit();
        try {
            if (prevLimit < requiredSrcBytes) {
                srcBytes.limit(requiredSrcBytes);
            }
            srcBytes.position(0);

            byte[] buckets = classifyAndPlanBuckets(srcBytes, quadCount, 6, scratch, outFaceStarts, outFaceCounts);
            int[] writeByteOff = scratch.writeByteOff;

            dstBytes.clear();
            float biasX = ANTI_SEAM_BIAS + localOffsetX;
            float biasY = ANTI_SEAM_BIAS + localOffsetY;
            float biasZ = ANTI_SEAM_BIAS + localOffsetZ;

            int srcOff = 0;
            for (int q = 0; q < quadCount; q++) {
                int b = buckets[q] & 7;
                if (b >= FACE_BUCKET_COUNT) {
                    b = FACE_UNASSIGNED;
                }
                int dstOff = writeByteOff[b];
                writeQuadAsTriangles(srcBytes, srcOff, dstBytes, dstOff, biasX, biasY, biasZ);
                writeByteOff[b] = dstOff + 168;
                srcOff += 112;
            }

            dstBytes.position(0);
            dstBytes.limit(requiredDstBytes);
            return triVertexCount;
        } finally {
            srcBytes.position(0);
            srcBytes.limit(prevLimit);
            srcBytes.position(prevPos);
        }
    }

    /**
     * Exécuté sur ChunkRenderWorker : partitionne en 6-directions + UNASSIGNED et cuit hors thread OpenGL.
     */
    public static PrebakedChunk bakeChunkToRegionPartitioned(
            ByteBuffer srcBytes,
            int posX,
            int posY,
            int posZ,
            boolean indexedQuads
    ) {
        if (srcBytes == null || srcBytes.limit() <= 0) {
            return null;
        }
        int quadVertexCount = (srcBytes.limit() / RegionLayerArena.VERTEX_STRIDE_BYTES) & ~3;
        if (quadVertexCount <= 0) {
            return null;
        }
        long outVertsLong = indexedQuads ? (long) quadVertexCount : ((long) (quadVertexCount >>> 2) * 6L);
        long outBytesLong = outVertsLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (outVertsLong <= 0L || outVertsLong > Integer.MAX_VALUE || outBytesLong <= 0L || outBytesLong > Integer.MAX_VALUE) {
            return null;
        }
        int outVerts = (int) outVertsLong;
        float localX = (float) (posX & REGION_MASK);
        float localY = (float) posY;
        float localZ = (float) (posZ & REGION_MASK);

        ByteBuffer dst = acquireWorkerTriBuffer((int) outBytesLong);
        try {
            int[] faceStarts = new int[FACE_BUCKET_COUNT];
            int[] faceCounts = new int[FACE_BUCKET_COUNT];
            if (indexedQuads) {
                partitionAndTransformQuads(srcBytes, quadVertexCount, localX, localY, localZ, dst, faceStarts, faceCounts);
            } else {
                partitionAndTransformQuadsToTriangles(srcBytes, quadVertexCount, localX, localY, localZ, dst, faceStarts, faceCounts);
            }
            return new PrebakedChunk(dst, outVerts, indexedQuads, faceStarts, faceCounts);
        } catch (RuntimeException | Error t) {
            releaseWorkerTriBuffer(dst);
            throw t;
        }
    }

    /**
     * Exécuté sur ChunkRenderWorker (Tier-2 Fallback) : convertit les quads en triangles régionaux hors thread OpenGL.
     */
    public static ByteBuffer bakeChunkToRegionTriangles(ByteBuffer srcBytes, int posX, int posY, int posZ) {
        if (srcBytes == null || srcBytes.limit() <= 0) {
            return null;
        }
        int quadVertexCount = srcBytes.limit() / RegionLayerArena.VERTEX_STRIDE_BYTES;
        long triVertexCountLong = (long) (quadVertexCount >>> 2) * 6L;
        long outBytesLong = triVertexCountLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (triVertexCountLong <= 0L || triVertexCountLong > Integer.MAX_VALUE || outBytesLong <= 0L || outBytesLong > Integer.MAX_VALUE) {
            return null;
        }
        ByteBuffer dst = acquireWorkerTriBuffer((int) outBytesLong);
        try {
            transformBlockQuadsToTriangles(srcBytes, quadVertexCount, (float) (posX & REGION_MASK), (float) posY, (float) (posZ & REGION_MASK), dst);
            return dst;
        } catch (RuntimeException | Error t) {
            releaseWorkerTriBuffer(dst);
            throw t;
        }
    }

    public static void setPendingPrebakedUpload(
            ByteBuffer buf,
            int verts,
            boolean indexedQuads,
            int posX,
            int posY,
            int posZ,
            int[] faceStarts,
            int[] faceCounts
    ) {
        pendingPrebakedBuf = buf;
        pendingPrebakedVerts = verts;
        pendingPrebakedIndexed = indexedQuads;
        pendingPrebakedPosX = posX;
        pendingPrebakedPosY = posY;
        pendingPrebakedPosZ = posZ;
        pendingPrebakedFaceStarts = faceStarts;
        pendingPrebakedFaceCounts = faceCounts;
    }

    public static void clearPendingPrebakedUpload() {
        pendingPrebakedBuf = null;
        pendingPrebakedVerts = 0;
        pendingPrebakedIndexed = false;
        pendingPrebakedFaceStarts = null;
        pendingPrebakedFaceCounts = null;
    }

    private static ByteBuffer consumePendingPrebakedUpload(
            int posX,
            int posY,
            int posZ,
            int verts,
            boolean wantIndexed,
            int[][] outFaceRanges
    ) {
        ByteBuffer buf = pendingPrebakedBuf;
        int[] fs = pendingPrebakedFaceStarts;
        int[] fc = pendingPrebakedFaceCounts;
        pendingPrebakedBuf = null;
        pendingPrebakedFaceStarts = null;
        pendingPrebakedFaceCounts = null;
        if (buf != null
                && pendingPrebakedIndexed == wantIndexed
                && pendingPrebakedVerts == verts
                && pendingPrebakedPosX == posX
                && pendingPrebakedPosY == posY
                && pendingPrebakedPosZ == posZ) {
            outFaceRanges[0] = fs;
            outFaceRanges[1] = fc;
            return buf;
        }
        outFaceRanges[0] = null;
        outFaceRanges[1] = null;
        return null;
    }

    public static long packRegionLayerKey(int blockX, int blockZ, int layerOrdinal) {
        int rx = blockX >> REGION_SHIFT;
        int rz = blockZ >> REGION_SHIFT;
        return (((long) rx & 0xFFFFFFFL) << 36) | (((long) rz & 0xFFFFFFFL) << 8) | ((long) layerOrdinal & 0xFFL);
    }

    public static long packRegionKeyForTest(int blockX, int blockZ) {
        return packRegionLayerKey(blockX, blockZ, 0);
    }

    public static void bakeAntiSeamInPlace(FloatBuffer floatBuf, ByteBuffer backingByteBuf, int vertexCount) {
        if (vertexCount <= 0) {
            return;
        }
        if (backingByteBuf != null && !backingByteBuf.isReadOnly()) {
            long requiredBytesLong = (long) vertexCount * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
            if (requiredBytesLong <= 0L || requiredBytesLong > backingByteBuf.capacity()) {
                return;
            }
            int requiredBytes = (int) requiredBytesLong;
            int prevPos = backingByteBuf.position();
            int prevLimit = backingByteBuf.limit();
            try {
                if (prevLimit < requiredBytes) {
                    backingByteBuf.limit(requiredBytes);
                }
                for (int v = 0, byteOff = 0; v < vertexCount; v++, byteOff += RegionLayerArena.VERTEX_STRIDE_BYTES) {
                    backingByteBuf.putFloat(byteOff, backingByteBuf.getFloat(byteOff) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                    backingByteBuf.putFloat(byteOff + 4, backingByteBuf.getFloat(byteOff + 4) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                    backingByteBuf.putFloat(byteOff + 8, backingByteBuf.getFloat(byteOff + 8) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                }
                if (WORKER_BAKED_BUFFERS.size() > 4096) {
                    WORKER_BAKED_BUFFERS.clear();
                }
                WORKER_BAKED_BUFFERS.add(backingByteBuf);
            } finally {
                backingByteBuf.position(0);
                backingByteBuf.limit(prevLimit);
                backingByteBuf.position(prevPos);
            }
        } else if (floatBuf != null && !floatBuf.isReadOnly()) {
            long requiredFloatsLong = (long) vertexCount * 7L;
            if (requiredFloatsLong <= 0L || requiredFloatsLong > floatBuf.capacity()) {
                return;
            }
            int requiredFloats = (int) requiredFloatsLong;
            int prevPos = floatBuf.position();
            int prevLimit = floatBuf.limit();
            try {
                if (prevLimit < requiredFloats) {
                    floatBuf.limit(requiredFloats);
                }
                for (int v = 0, floatOff = 0; v < vertexCount; v++, floatOff += 7) {
                    floatBuf.put(floatOff, floatBuf.get(floatOff) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                    floatBuf.put(floatOff + 1, floatBuf.get(floatOff + 1) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                    floatBuf.put(floatOff + 2, floatBuf.get(floatOff + 2) * ANTI_SEAM_SCALE + ANTI_SEAM_BIAS);
                }
            } finally {
                floatBuf.position(0);
                floatBuf.limit(prevLimit);
                floatBuf.position(prevPos);
            }
        }
    }

    public static boolean consumeWorkerBakedFlag(ByteBuffer byteBuf) {
        return byteBuf != null && WORKER_BAKED_BUFFERS.remove(byteBuf);
    }

    private static void ensureStagingCapacity(int requiredBytes) {
        if (requiredBytes <= 0 || stagingBuffer.capacity() >= requiredBytes) {
            return;
        }
        long doubled = (long) stagingBuffer.capacity() << 1;
        long target = Math.max(doubled, (long) requiredBytes);
        int cap = (int) Math.min(target, (long) Math.max(MAX_STAGING_BUFFER_BYTES, requiredBytes));
        stagingBuffer = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
    }

    public static ByteBuffer prepareChunkAntiSeamBuffer(ByteBuffer srcBytes, int vertexCount) {
        if (srcBytes == null || vertexCount <= 0) {
            stagingBuffer.clear();
            stagingBuffer.limit(0);
            return stagingBuffer;
        }
        long requiredBytesLong = (long) vertexCount * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (requiredBytesLong <= 0L || requiredBytesLong > Integer.MAX_VALUE) {
            stagingBuffer.clear();
            stagingBuffer.limit(0);
            return stagingBuffer;
        }
        ensureStagingCapacity((int) requiredBytesLong);
        transformBlockVertices(srcBytes, vertexCount, 0.0F, 0.0F, 0.0F, stagingBuffer);
        return stagingBuffer;
    }

    public static ByteBuffer prepareChunkTrianglesBuffer(ByteBuffer srcBytes, int quadVertexCount) {
        if (srcBytes == null || quadVertexCount < 4) {
            stagingBuffer.clear();
            stagingBuffer.limit(0);
            return stagingBuffer;
        }
        long triVertsLong = (long) (quadVertexCount >>> 2) * 6L;
        long requiredBytesLong = triVertsLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (requiredBytesLong <= 0L || requiredBytesLong > Integer.MAX_VALUE) {
            stagingBuffer.clear();
            stagingBuffer.limit(0);
            return stagingBuffer;
        }
        ensureStagingCapacity((int) requiredBytesLong);
        transformBlockQuadsToTriangles(srcBytes, quadVertexCount, 0.0F, 0.0F, 0.0F, stagingBuffer);
        return stagingBuffer;
    }

    public static void translateBakedVertices(
            ByteBuffer srcBytes,
            int vertexCount,
            float localOffsetX,
            float localOffsetY,
            float localOffsetZ,
            ByteBuffer dstBytes
    ) {
        if (srcBytes == null || dstBytes == null || vertexCount <= 0) {
            if (dstBytes != null) {
                dstBytes.clear();
                dstBytes.limit(0);
            }
            return;
        }
        long requiredBytesLong = (long) vertexCount * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (requiredBytesLong <= 0L || requiredBytesLong > srcBytes.capacity() || requiredBytesLong > dstBytes.capacity()) {
            dstBytes.clear();
            dstBytes.limit(0);
            return;
        }
        int requiredBytes = (int) requiredBytesLong;
        int prevPos = srcBytes.position();
        int prevLimit = srcBytes.limit();
        try {
            if (prevLimit < requiredBytes) {
                srcBytes.limit(requiredBytes);
            }
            srcBytes.position(0);
            dstBytes.clear();

            for (int v = 0, byteOff = 0; v < vertexCount; v++, byteOff += RegionLayerArena.VERTEX_STRIDE_BYTES) {
                dstBytes.putFloat(byteOff, srcBytes.getFloat(byteOff) + localOffsetX);
                dstBytes.putFloat(byteOff + 4, srcBytes.getFloat(byteOff + 4) + localOffsetY);
                dstBytes.putFloat(byteOff + 8, srcBytes.getFloat(byteOff + 8) + localOffsetZ);
                dstBytes.putLong(byteOff + 12, srcBytes.getLong(byteOff + 12));
                dstBytes.putLong(byteOff + 20, srcBytes.getLong(byteOff + 20));
            }

            dstBytes.position(0);
            dstBytes.limit(requiredBytes);
        } finally {
            srcBytes.position(0);
            srcBytes.limit(prevLimit);
            srcBytes.position(prevPos);
        }
    }

    public static void transformBlockVertices(
            ByteBuffer srcBytes,
            int vertexCount,
            float localOffsetX,
            float localOffsetY,
            float localOffsetZ,
            ByteBuffer dstBytes
    ) {
        if (srcBytes == null || dstBytes == null || vertexCount <= 0) {
            if (dstBytes != null) {
                dstBytes.clear();
                dstBytes.limit(0);
            }
            return;
        }
        long requiredBytesLong = (long) vertexCount * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (requiredBytesLong <= 0L || requiredBytesLong > srcBytes.capacity() || requiredBytesLong > dstBytes.capacity()) {
            dstBytes.clear();
            dstBytes.limit(0);
            return;
        }
        int requiredBytes = (int) requiredBytesLong;
        int prevPos = srcBytes.position();
        int prevLimit = srcBytes.limit();
        try {
            if (prevLimit < requiredBytes) {
                srcBytes.limit(requiredBytes);
            }
            srcBytes.position(0);
            dstBytes.clear();

            float biasX = ANTI_SEAM_BIAS + localOffsetX;
            float biasY = ANTI_SEAM_BIAS + localOffsetY;
            float biasZ = ANTI_SEAM_BIAS + localOffsetZ;

            for (int v = 0, byteOff = 0; v < vertexCount; v++, byteOff += RegionLayerArena.VERTEX_STRIDE_BYTES) {
                dstBytes.putFloat(byteOff, srcBytes.getFloat(byteOff) * ANTI_SEAM_SCALE + biasX);
                dstBytes.putFloat(byteOff + 4, srcBytes.getFloat(byteOff + 4) * ANTI_SEAM_SCALE + biasY);
                dstBytes.putFloat(byteOff + 8, srcBytes.getFloat(byteOff + 8) * ANTI_SEAM_SCALE + biasZ);
                dstBytes.putLong(byteOff + 12, srcBytes.getLong(byteOff + 12));
                dstBytes.putLong(byteOff + 20, srcBytes.getLong(byteOff + 20));
            }

            dstBytes.position(0);
            dstBytes.limit(requiredBytes);
        } finally {
            srcBytes.position(0);
            srcBytes.limit(prevLimit);
            srcBytes.position(prevPos);
        }
    }

    public static int transformBlockQuadsToTriangles(
            ByteBuffer srcBytes,
            int quadVertexCount,
            float localOffsetX,
            float localOffsetY,
            float localOffsetZ,
            ByteBuffer dstBytes
    ) {
        if (srcBytes == null || dstBytes == null || quadVertexCount < 4) {
            if (dstBytes != null) {
                dstBytes.clear();
                dstBytes.limit(0);
            }
            return 0;
        }
        int quadCount = quadVertexCount >>> 2;
        long triVertexCountLong = (long) quadCount * 6L;
        long requiredSrcBytesLong = (long) quadCount * (RegionLayerArena.VERTEX_STRIDE_BYTES * 4L);
        long requiredDstBytesLong = triVertexCountLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (triVertexCountLong <= 0L || triVertexCountLong > Integer.MAX_VALUE
                || requiredSrcBytesLong <= 0L || requiredSrcBytesLong > srcBytes.capacity()
                || requiredDstBytesLong <= 0L || requiredDstBytesLong > dstBytes.capacity()) {
            dstBytes.clear();
            dstBytes.limit(0);
            return 0;
        }
        int triVertexCount = (int) triVertexCountLong;
        int requiredSrcBytes = (int) requiredSrcBytesLong;
        int requiredDstBytes = (int) requiredDstBytesLong;

        int prevPos = srcBytes.position();
        int prevLimit = srcBytes.limit();
        try {
            if (prevLimit < requiredSrcBytes) {
                srcBytes.limit(requiredSrcBytes);
            }
            srcBytes.position(0);
            dstBytes.clear();

            float biasX = ANTI_SEAM_BIAS + localOffsetX;
            float biasY = ANTI_SEAM_BIAS + localOffsetY;
            float biasZ = ANTI_SEAM_BIAS + localOffsetZ;

            for (int q = 0, srcOff = 0, dstOff = 0; q < quadCount; q++, srcOff += 112, dstOff += 168) {
                writeQuadAsTriangles(srcBytes, srcOff, dstBytes, dstOff, biasX, biasY, biasZ);
            }

            dstBytes.position(0);
            dstBytes.limit(requiredDstBytes);
            return triVertexCount;
        } finally {
            srcBytes.position(0);
            srcBytes.limit(prevLimit);
            srcBytes.position(prevPos);
        }
    }

    /**
     * Encode les commandes DrawElementsIndirectCommand (20 octets chacune) pour Tier-1 glMultiDrawElementsIndirect.
     * Découpe proprement toute section > 65 536 sommets pour rester 100 % compatible avec QuadIndexBuffer uint16.
     */
    public static int encodeIndirectCommands(int[] firstVerts, int[] vertCounts, int batchCount, ByteBuffer dst) {
        if (dst == null) {
            return 0;
        }
        dst.clear();
        if (firstVerts == null || vertCounts == null || batchCount <= 0) {
            dst.limit(0);
            return 0;
        }
        int safeCount = Math.min(batchCount, Math.min(firstVerts.length, vertCounts.length));
        int cap = dst.capacity();
        int emitted = 0;
        int off = 0;
        for (int i = 0; i < safeCount; i++) {
            int base = firstVerts[i];
            int vc = vertCounts[i];
            if (base < 0 || vc <= 0) {
                continue;
            }
            int rem = vc & ~3;
            while (rem > 0) {
                if (off > cap - INDIRECT_CMD_BYTES) {
                    break;
                }
                int sliceVerts = rem > QuadIndexBuffer.MAX_USHORT_VERTICES
                        ? QuadIndexBuffer.MAX_USHORT_VERTICES
                        : rem;
                int indexCount = (sliceVerts >>> 2) * 6;
                dst.putInt(off, indexCount);      // count
                dst.putInt(off + 4, 1);           // instanceCount
                dst.putInt(off + 8, 0);           // firstIndex (toujours 0 dans QuadIndexBuffer)
                dst.putInt(off + 12, base);       // baseVertex
                dst.putInt(off + 16, 0);          // baseInstance
                off += INDIRECT_CMD_BYTES;
                emitted++;
                if ((long) base + (long) sliceVerts > Integer.MAX_VALUE) {
                    break;
                }
                base += sliceVerts;
                rem -= sliceVerts;
            }
        }
        dst.position(0);
        dst.limit(off);
        return emitted;
    }

    private static int alignUpStaging(int value) {
        if (value <= 0) {
            return 0;
        }
        int rem = value & (STAGING_RING_ALIGN_BYTES - 1);
        if (rem == 0) {
            return value;
        }
        long aligned = (long) value + (long) (STAGING_RING_ALIGN_BYTES - rem);
        return aligned > Integer.MAX_VALUE ? -1 : (int) aligned;
    }

    private static CopyBoxState getOrCreateCopyBoxState(RegionLayerArena arena) {
        CopyBoxState st = ARENA_COPY_BOXES.get(arena);
        if (st == null) {
            st = new CopyBoxState(arena.vboId);
            ARENA_COPY_BOXES.put(arena, st);
        } else if (st.vboId != arena.vboId) {
            st.vboId = arena.vboId;
            st.copyBoxesSinceDraw = 0;
            st.drawsSinceLastCopy = 0;
            st.lastCopyFrame = currentFrameIndex;
        }
        return st;
    }

    private static void onArenaDrawn(RegionLayerArena arena) {
        CopyBoxState st = ARENA_COPY_BOXES.get(arena);
        if (st == null || st.copyBoxesSinceDraw == 0) {
            return;
        }
        if (st.vboId != arena.vboId) {
            st.vboId = arena.vboId;
            st.copyBoxesSinceDraw = 0;
            st.drawsSinceLastCopy = 0;
            st.lastCopyFrame = currentFrameIndex;
            return;
        }
        st.drawsSinceLastCopy++;
        long elapsedFrames = currentFrameIndex - st.lastCopyFrame;
        if (elapsedFrames < 0L || (elapsedFrames >= COPY_BOXES_QUIET_FRAMES && st.drawsSinceLastCopy >= COPY_BOXES_QUIET_DRAWS)) {
            st.copyBoxesSinceDraw = 0;
            st.drawsSinceLastCopy = 0;
        }
    }

    private static boolean hasPendingCopyAtDst(RegionLayerArena arena, long dstByteOffset) {
        int n = arena.pendingCopyCount;
        long[] dsts = arena.pendingCopyDst;
        for (int i = 0; i < n; i++) {
            if (dsts[i] == dstByteOffset) {
                return true;
            }
        }
        return false;
    }

    /**
     * Déduplique les copies en attente visant le même créneau (arena, dstByteOffset) dans la même frame.
     * @return true si une nouvelle entrée a été ajoutée, false si un créneau existant a été remplacé.
     */
    private static boolean queueOrReplacePendingCopy(RegionLayerArena arena, long srcOffset, long dstByteOffset, int byteLen) {
        int n = arena.pendingCopyCount;
        long[] dsts = arena.pendingCopyDst;
        for (int i = 0; i < n; i++) {
            if (dsts[i] == dstByteOffset) {
                arena.pendingCopySrc[i] = srcOffset;
                arena.pendingCopyLen[i] = byteLen;
                return false;
            }
        }
        int before = arena.pendingCopyCount;
        arena.queuePendingCopy(srcOffset, dstByteOffset, byteLen);
        return arena.pendingCopyCount > before;
    }

    /**
     * Annule toute copie staging non-flushée visant un ancien créneau remplacé avant flush.
     */
    private static void cancelPendingCopyForSlot(RegionLayerArena arena, long dstByteOffset) {
        if (arena == null || arena.pendingCopyCount <= 0 || dstByteOffset < 0L) {
            return;
        }
        for (int i = arena.pendingCopyCount - 1; i >= 0; i--) {
            if (arena.pendingCopyDst[i] == dstByteOffset) {
                int last = arena.pendingCopyCount - 1;
                if (i < last) {
                    arena.pendingCopySrc[i] = arena.pendingCopySrc[last];
                    arena.pendingCopyDst[i] = arena.pendingCopyDst[last];
                    arena.pendingCopyLen[i] = arena.pendingCopyLen[last];
                }
                arena.pendingCopyCount = last;
                if (pendingArenaCopyCount > 0) {
                    pendingArenaCopyCount--;
                }
            }
        }
        if (arena.pendingCopyCount == 0 && arena.pendingUploadQueued) {
            arena.clearPendingCopies();
            PENDING_UPLOAD_ARENAS.remove(arena);
        }
    }

    private static void uploadToArenaZeroStall(RegionLayerArena arena, long dstByteOffset, ByteBuffer uploadBuf) {
        if (arena == null || arena.vboId <= 0 || dstByteOffset < 0L || uploadBuf == null) {
            return;
        }
        int byteLen = uploadBuf.remaining();
        if (byteLen <= 0) {
            return;
        }
        CopyBoxState copyState = getOrCreateCopyBoxState(arena);
        boolean duplicatePendingDst = arena.pendingCopyCount > 0 && hasPendingCopyAtDst(arena, dstByteOffset);
        boolean copyBurstThresholdReached = copyState.copyBoxesSinceDraw >= COPY_BOXES_SUBDATA_THRESHOLD
                || (!duplicatePendingDst
                && (copyState.copyBoxesSinceDraw + arena.pendingCopyCount) >= COPY_BOXES_SUBDATA_THRESHOLD);

        int alignedLen = alignUpStaging(byteLen);
        // Garde BAR Zink + anti-warning "> 100 copy boxes" :
        // si un chunk géant dépasse la région du ring (2 Mo) ou si l'arène accumule > 64 copy boxes en rafale,
        // bascule proprement sur GL15.glBufferSubData direct (VAO et INDIRECT_RING intacts).
        if (!copyBurstThresholdReached && hasGL31Copy && !stagingRingFailed && alignedLen > 0 && alignedLen <= STAGING_RING_REGION_BYTES) {
            int regionBytes = STAGING_RING.getRegionBytes();
            boolean ringActive = (STAGING_RING.getBufferId() > 0);
            // Flush préventif avant tout wrap/grow pour ne jamais écraser/orphaner une copie en attente
            if (pendingArenaCopyCount > 0 && (!ringActive
                    || alignedLen > regionBytes
                    || stagingTrackedOffset > regionBytes - alignedLen)) {
                flushPendingArenaUploads();
                regionBytes = STAGING_RING.getRegionBytes();
            }

            // Re-vérifie le seuil après un éventuel flush préventif (qui a pu incrémenter copyBoxesSinceDraw).
            boolean postFlushDuplicate = arena.pendingCopyCount > 0 && hasPendingCopyAtDst(arena, dstByteOffset);
            if (copyState.copyBoxesSinceDraw < COPY_BOXES_SUBDATA_THRESHOLD
                    && (postFlushDuplicate
                    || (copyState.copyBoxesSinceDraw + arena.pendingCopyCount) < COPY_BOXES_SUBDATA_THRESHOLD)) {
                long srcOffset = STAGING_RING.upload(uploadBuf, byteLen, false);
                if (srcOffset >= 0L) {
                    int curBufId = STAGING_RING.getBufferId();
                    int curGen = STAGING_RING.getGeneration();
                    int curRegionBytes = STAGING_RING.getRegionBytes();
                    if (pendingArenaCopyCount > 0 && (curBufId != pendingStagingBufId || curGen != pendingStagingGen)) {
                        // Cas défensif : ne devrait pas arriver grâce au flush préventif ci-dessus
                        flushPendingArenaUploads();
                    }
                    pendingStagingBufId = curBufId;
                    pendingStagingGen = curGen;
                    stagingTrackedOffset = (curRegionBytes > 0)
                            ? ((int) (srcOffset % (long) curRegionBytes) + alignedLen)
                            : 0;

                    if (!arena.pendingUploadQueued) {
                        arena.pendingUploadQueued = true;
                        PENDING_UPLOAD_ARENAS.add(arena);
                    }
                    if (queueOrReplacePendingCopy(arena, srcOffset, dstByteOffset, byteLen)) {
                        pendingArenaCopyCount++;
                    }
                    copyState.lastCopyFrame = currentFrameIndex;
                    copyState.drawsSinceLastCopy = 0;
                    return;
                }
                if (STAGING_RING.isFailed()) {
                    stagingRingFailed = true;
                }
            }
        }
        // Garantit l'ordre strict avant un glBufferSubData direct si d'anciennes copies sont encore en file.
        if (arena.pendingCopyCount > 0) {
            cancelPendingCopyForSlot(arena, dstByteOffset);
            if (arena.pendingCopyCount > 0) {
                flushPendingArenaUploads();
            }
        }
        copyState.lastCopyFrame = currentFrameIndex;
        copyState.drawsSinceLastCopy = 0;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arena.vboId);
            GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, dstByteOffset, uploadBuf);
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    /**
     * Vide en une seule séquence groupée toutes les copies en attente depuis STAGING_RING vers les arènes
     * (1 glBindBuffer(GL_COPY_READ_BUFFER) par frame + 1 glBindBuffer(GL_COPY_WRITE_BUFFER) par arène modifiée).
     */
    public static void flushPendingArenaUploads() {
        if (pendingArenaCopyCount <= 0) {
            return;
        }
        int arenaListSize = PENDING_UPLOAD_ARENAS.size();
        if (arenaListSize == 0) {
            pendingArenaCopyCount = 0;
            return;
        }
        int stagingBufId = pendingStagingBufId;
        boolean readBound = false;
        boolean writeBound = false;
        try {
            if (stagingBufId > 0) {
                GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, stagingBufId);
                readBound = true;
                for (int a = 0; a < arenaListSize; a++) {
                    RegionLayerArena arena = PENDING_UPLOAD_ARENAS.get(a);
                    if (arena == null) {
                        continue;
                    }
                    int n = arena.pendingCopyCount;
                    if (n > 0 && arena.vboId > 0) {
                        CopyBoxState copyState = getOrCreateCopyBoxState(arena);
                        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, arena.vboId);
                        writeBound = true;
                        for (int i = 0; i < n; i++) {
                            GL31.glCopyBufferSubData(
                                    GL31.GL_COPY_READ_BUFFER,
                                    GL31.GL_COPY_WRITE_BUFFER,
                                    arena.pendingCopySrc[i],
                                    arena.pendingCopyDst[i],
                                    arena.pendingCopyLen[i]
                            );
                        }
                        copyState.copyBoxesSinceDraw += n;
                        copyState.lastCopyFrame = currentFrameIndex;
                        copyState.drawsSinceLastCopy = 0;
                    }
                    arena.clearPendingCopies();
                }
            } else {
                for (int a = 0; a < arenaListSize; a++) {
                    RegionLayerArena arena = PENDING_UPLOAD_ARENAS.get(a);
                    if (arena != null) {
                        arena.clearPendingCopies();
                    }
                }
            }
        } finally {
            if (writeBound) {
                try {
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (readBound) {
                try {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            for (int a = 0; a < arenaListSize; a++) {
                RegionLayerArena arena = PENDING_UPLOAD_ARENAS.get(a);
                if (arena != null) {
                    arena.clearPendingCopies();
                }
            }
            PENDING_UPLOAD_ARENAS.clear();
            pendingArenaCopyCount = 0;
        }
    }

    // --- Tri alpha TRANSLUCENT index-only (EBO 16-bit + VAO par chunk) ---

    private static ByteBuffer acquireTranslucentIndexBuffer(int requiredBytes) {
        ByteBuffer candidate = TRANSLUCENT_INDEX_POOL.poll();
        if (candidate != null) {
            decrementNonNegative(TRANSLUCENT_INDEX_POOL_COUNT);
            if (candidate.capacity() >= requiredBytes) {
                candidate.clear();
                return candidate;
            }
        }
        int cap = Math.max(TRANSLUCENT_INDEX_DEFAULT_BYTES, requiredBytes);
        return ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
    }

    private static void releaseTranslucentIndexBuffer(ByteBuffer buf) {
        if (buf == null || !buf.isDirect() || buf.isReadOnly() || buf.capacity() < TRANSLUCENT_INDEX_DEFAULT_BYTES) {
            return;
        }
        if (TRANSLUCENT_INDEX_POOL_COUNT.get() >= TRANSLUCENT_INDEX_POOL_CAP) {
            return;
        }
        buf.clear();
        if (TRANSLUCENT_INDEX_POOL_COUNT.incrementAndGet() <= TRANSLUCENT_INDEX_POOL_CAP) {
            TRANSLUCENT_INDEX_POOL.offer(buf);
        } else {
            decrementNonNegative(TRANSLUCENT_INDEX_POOL_COUNT);
        }
    }

    private static void swapInts(int[] arr, int a, int b) {
        int tmp = arr[a];
        arr[a] = arr[b];
        arr[b] = tmp;
    }

    private static void sortIndicesDesc(int[] indices, float[] distances, int low, int high) {
        while (low < high) {
            if (high - low < 24) {
                for (int i = low + 1; i <= high; i++) {
                    int idx = indices[i];
                    float dist = distances[idx];
                    int j = i - 1;
                    while (j >= low && dist > distances[indices[j]]) {
                        indices[j + 1] = indices[j];
                        j--;
                    }
                    indices[j + 1] = idx;
                }
                return;
            }
            int mid = (low + high) >>> 1;
            if (distances[indices[mid]] > distances[indices[low]]) swapInts(indices, low, mid);
            if (distances[indices[high]] > distances[indices[low]]) swapInts(indices, low, high);
            if (distances[indices[high]] > distances[indices[mid]]) swapInts(indices, mid, high);

            float pivotDist = distances[indices[mid]];
            int i = low;
            int j = high;
            while (i <= j) {
                while (i <= high && distances[indices[i]] > pivotDist) i++;
                while (j >= low && distances[indices[j]] < pivotDist) j--;
                if (i <= j) {
                    swapInts(indices, i, j);
                    i++;
                    j--;
                }
            }
            if (j - low < high - i) {
                if (low < j) sortIndicesDesc(indices, distances, low, j);
                low = i;
            } else {
                if (i < high) sortIndicesDesc(indices, distances, i, high);
                high = j;
            }
        }
    }

    /**
     * Calcule l'EBO 16-bit trié du plus loin au plus proche (12 octets/quad) sans permuter le VBO source.
     */
    public static int computeSortedTranslucentUshortIndices(
            FloatBuffer rawFloatBuffer,
            int vertexCount,
            int vertexIntSize,
            float cameraX,
            float cameraY,
            float cameraZ,
            ByteBuffer outUshortIndices
    ) {
        if (rawFloatBuffer == null || outUshortIndices == null || vertexIntSize < 3
                || !Float.isFinite(cameraX) || !Float.isFinite(cameraY) || !Float.isFinite(cameraZ)) {
            return 0;
        }
        int quadCount = vertexCount >>> 2;
        if (quadCount <= 0 || quadCount > QuadIndexBuffer.MAX_USHORT_QUADS) {
            return 0;
        }
        long quadIntStrideLong = (long) vertexIntSize * 4L;
        long requiredIntsLong = (long) quadCount * quadIntStrideLong;
        int outBytes = quadCount * 12;
        if (quadIntStrideLong > Integer.MAX_VALUE || requiredIntsLong <= 0L
                || requiredIntsLong > rawFloatBuffer.capacity() || outBytes > outUshortIndices.capacity()) {
            return 0;
        }
        int quadIntStride = (int) quadIntStrideLong;
        int requiredInts = (int) requiredIntsLong;

        TranslucentSortScratch scratch = TRANSLUCENT_SORT_SCRATCH.get();
        scratch.ensureCapacity(quadCount);
        float[] distances = scratch.distances;
        int[] indices = scratch.indices;

        int savedLimit = rawFloatBuffer.limit();
        int savedPos = rawFloatBuffer.position();
        try {
            if (savedLimit < requiredInts) {
                rawFloatBuffer.limit(requiredInts);
            }
            for (int i = 0; i < quadCount; i++) {
                int base = i * quadIntStride;
                float x0 = rawFloatBuffer.get(base);
                float y0 = rawFloatBuffer.get(base + 1);
                float z0 = rawFloatBuffer.get(base + 2);
                int v1 = base + vertexIntSize;
                float x1 = rawFloatBuffer.get(v1);
                float y1 = rawFloatBuffer.get(v1 + 1);
                float z1 = rawFloatBuffer.get(v1 + 2);
                int v2 = v1 + vertexIntSize;
                float x2 = rawFloatBuffer.get(v2);
                float y2 = rawFloatBuffer.get(v2 + 1);
                float z2 = rawFloatBuffer.get(v2 + 2);
                int v3 = v2 + vertexIntSize;
                float x3 = rawFloatBuffer.get(v3);
                float y3 = rawFloatBuffer.get(v3 + 1);
                float z3 = rawFloatBuffer.get(v3 + 2);

                float dx = (x0 + x1 + x2 + x3) * 0.25F - cameraX;
                float dy = (y0 + y1 + y2 + y3) * 0.25F - cameraY;
                float dz = (z0 + z1 + z2 + z3) * 0.25F - cameraZ;
                float dist = dx * dx + dy * dy + dz * dz;
                distances[i] = Float.isNaN(dist) ? 0.0F : (Float.isInfinite(dist) ? Float.MAX_VALUE : dist);
                indices[i] = i;
            }
        } finally {
            rawFloatBuffer.position(0);
            rawFloatBuffer.limit(savedLimit);
            rawFloatBuffer.position(savedPos);
        }

        if (quadCount > 1) {
            sortIndicesDesc(indices, distances, 0, quadCount - 1);
        }

        outUshortIndices.clear();
        for (int i = 0, off = 0; i < quadCount; i++, off += 12) {
            int base = indices[i] << 2;
            outUshortIndices.putShort(off, (short) base);
            outUshortIndices.putShort(off + 2, (short) (base + 1));
            outUshortIndices.putShort(off + 4, (short) (base + 2));
            outUshortIndices.putShort(off + 6, (short) (base + 2));
            outUshortIndices.putShort(off + 8, (short) (base + 3));
            outUshortIndices.putShort(off + 10, (short) base);
        }
        outUshortIndices.position(0);
        outUshortIndices.limit(outBytes);
        return quadCount;
    }

    public static boolean sortTranslucentToPendingIndices(
            WorldRenderer wr,
            FloatBuffer rawFloatBuffer,
            int vertexCount,
            int vertexIntSize,
            float cameraX,
            float cameraY,
            float cameraZ
    ) {
        if (wr == null || rawFloatBuffer == null) {
            return false;
        }
        int quadCount = vertexCount >>> 2;
        if (quadCount <= 0 || quadCount > QuadIndexBuffer.MAX_USHORT_QUADS) {
            clearPendingTranslucentIndices(wr);
            return false;
        }
        if (quadCount == 1 && vertexCount == 4) {
            SortedTranslucentIndices prev;
            synchronized (PENDING_TRANSLUCENT_INDICES) {
                prev = PENDING_TRANSLUCENT_INDICES.put(wr, SINGLE_QUAD_TRANSLUCENT_INDICES);
            }
            if (prev != null) {
                releaseTranslucentIndexBuffer(prev.indexBuffer);
            }
            return true;
        }
        ByteBuffer idxBuf = acquireTranslucentIndexBuffer(quadCount * 12);
        int written = computeSortedTranslucentUshortIndices(
                rawFloatBuffer, vertexCount, vertexIntSize, cameraX, cameraY, cameraZ, idxBuf
        );
        if (written != quadCount) {
            releaseTranslucentIndexBuffer(idxBuf);
            clearPendingTranslucentIndices(wr);
            return false;
        }
        SortedTranslucentIndices prev;
        synchronized (PENDING_TRANSLUCENT_INDICES) {
            prev = PENDING_TRANSLUCENT_INDICES.put(wr, new SortedTranslucentIndices(idxBuf, vertexCount, quadCount));
        }
        if (prev != null) {
            releaseTranslucentIndexBuffer(prev.indexBuffer);
        }
        return true;
    }

    public static void clearPendingTranslucentIndices(WorldRenderer wr) {
        if (wr == null) {
            return;
        }
        SortedTranslucentIndices prev;
        synchronized (PENDING_TRANSLUCENT_INDICES) {
            prev = PENDING_TRANSLUCENT_INDICES.remove(wr);
        }
        if (prev != null) {
            releaseTranslucentIndexBuffer(prev.indexBuffer);
        }
    }

    public static boolean consumePendingStaticTranslucentVbo() {
        boolean v = pendingStaticTranslucentVbo;
        pendingStaticTranslucentVbo = false;
        return v;
    }

    public static void unbindVaoIfSupported() {
        if (hasGL30Vao) {
            GlStateCache.unbindVertexArray();
        }
    }

    private static TranslucentState getTranslucentState(VertexBuffer vb) {
        if (vb instanceof MixinBridges.TranslucentStateHolder) {
            Object raw = ((MixinBridges.TranslucentStateHolder) vb).purefps$getTranslucentState();
            return raw instanceof TranslucentState ? (TranslucentState) raw : null;
        }
        return TRANSLUCENT_STATES.get(vb);
    }

    private static void putTranslucentState(VertexBuffer vb, TranslucentState state) {
        if (vb instanceof MixinBridges.TranslucentStateHolder) {
            ((MixinBridges.TranslucentStateHolder) vb).purefps$setTranslucentState(state);
        }
        TRANSLUCENT_STATES.put(vb, state);
    }

    public static void invalidateTranslucentState(VertexBuffer vb) {
        batchStructuralUploads++;
        if (vb == null) {
            return;
        }
        TranslucentState st = null;
        if (vb instanceof MixinBridges.TranslucentStateHolder) {
            MixinBridges.TranslucentStateHolder holder = (MixinBridges.TranslucentStateHolder) vb;
            Object raw = holder.purefps$getTranslucentState();
            if (raw instanceof TranslucentState) {
                st = (TranslucentState) raw;
            }
            holder.purefps$setTranslucentState(null);
        }
        TranslucentState mapSt = TRANSLUCENT_STATES.remove(vb);
        if (st == null) {
            st = mapSt;
        }
        if (st != null && st.vaoId > 0) {
            scheduleVaoDelete(st.vaoId);
            st.vaoId = -1;
        }
    }

    private static void rebuildTranslucentVao(TranslucentState st, int vboId, int eboId) {
        if (st == null || vboId <= 0 || eboId <= 0 || st.vaoFailed || !hasGL30Vao) {
            return;
        }
        boolean boundVao = false;
        try {
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            if (st.vaoId <= 0) {
                st.vaoId = GL30.glGenVertexArrays();
            }
            if (st.vaoId <= 0) {
                st.vaoFailed = true;
                return;
            }
            GlStateCache.bindVertexArray(st.vaoId);
            boundVao = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            enableBlockClientStates();
            setupBlockArrayPointers();
            GlStateCache.unbindVertexArray();
            boundVao = false;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            st.vaoVboId = vboId;
            st.vaoEboId = eboId;
        } catch (Exception | LinkageError ignored) {
            try {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            } catch (Exception | LinkageError ignored2) {
            }
            if (boundVao) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored2) {
            }
            GlStateCache.invalidateArrayBuffer();
            if (st.vaoId > 0) {
                scheduleVaoDelete(st.vaoId);
                st.vaoId = -1;
            }
            st.vaoFailed = true;
        }
    }

    /**
     * Upload TRANSLUCENT sur le thread GL principal :
     * - Rebuild : uploade le VBO statique (GL_STATIC_DRAW) + l'EBO 16-bit trié + VAO.
     * - ResortTransparency : réutilise le VBO GPU existant (0 octet vertex ré-uploadé) et ne met à jour
     *   que l'EBO 16-bit (12 B/quad, 9,3x plus léger que le VBO).
     */
    public static boolean uploadTranslucentChunk(WorldRenderer wr, VertexBuffer vb, CompiledChunk compiledChunk) {
        if (wr == null || vb == null) {
            return false;
        }
        SortedTranslucentIndices entry;
        synchronized (PENDING_TRANSLUCENT_INDICES) {
            entry = PENDING_TRANSLUCENT_INDICES.remove(wr);
        }
        if (entry == null) {
            return false;
        }
        try {
            ByteBuffer srcBytes = wr.getByteBuffer();
            int quadCount = entry.quadCount;
            int quadVertexCount = quadCount << 2;
            boolean singleQuad = (quadCount == 1);
            if (quadCount <= 0
                    || quadCount > QuadIndexBuffer.MAX_USHORT_QUADS
                    || srcBytes == null
                    || wr.getVertexCount() != entry.vertexCount
                    || srcBytes.limit() < quadCount * 112
                    || (!singleQuad && (entry.indexBuffer == null || entry.indexBuffer.limit() != quadCount * 12))
                    || !QuadIndexBuffer.isSupported()) {
                return false;
            }

            MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
            TranslucentState state = getTranslucentState(vb);
            int curVbo = fvb.purefps$getGlBufferId();
            boolean vboMatches = (state != null
                    && compiledChunk != null
                    && state.compiledChunk.get() == compiledChunk
                    && curVbo > 0
                    && state.vboId == curVbo
                    && fvb.purefps$getVertexCount() == quadVertexCount
                    && !fvb.purefps$isTriangleBuffer());

            if (!vboMatches) {
                pendingStaticTranslucentVbo = true;
                boolean vboUploaded = false;
                try {
                    vb.bufferData(srcBytes);
                    vboUploaded = true;
                } finally {
                    pendingStaticTranslucentVbo = false;
                    if (!vboUploaded) {
                        fvb.purefps$uploadCustomIndexBuffer(null, 0);
                        invalidateTranslucentState(vb);
                    }
                }
                curVbo = fvb.purefps$getGlBufferId();
                if (curVbo <= 0 || fvb.purefps$getVertexCount() != quadVertexCount || fvb.purefps$isTriangleBuffer()) {
                    fvb.purefps$uploadCustomIndexBuffer(null, 0);
                    invalidateTranslucentState(vb);
                    return true;
                }
            }

            int eboId;
            if (singleQuad) {
                // 1 seul quad : réutilise l'EBO statique partagé (zéro allocation d'EBO dynamique)
                fvb.purefps$uploadCustomIndexBuffer(null, 0);
                unbindVaoIfSupported();
                eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
            } else {
                fvb.purefps$uploadCustomIndexBuffer(entry.indexBuffer, quadCount);
                eboId = fvb.purefps$getCustomIndexBufferId();
            }
            if (eboId <= 0) {
                invalidateTranslucentState(vb);
                return true;
            }

            if (state == null) {
                state = new TranslucentState(compiledChunk);
                putTranslucentState(vb, state);
            } else if (state.compiledChunk.get() != compiledChunk) {
                state.compiledChunk = new WeakReference<CompiledChunk>(compiledChunk);
            }
            state.vboId = curVbo;
            state.eboId = eboId;
            state.indexVersion++;
            if (!vboMatches) {
                state.vertexVersion++;
            }

            if (hasGL30Vao && PureFPSConfig.hardwareRegionVao && !state.vaoFailed
                    && (state.vaoId <= 0 || state.vaoVboId != curVbo || state.vaoEboId != eboId)) {
                rebuildTranslucentVao(state, curVbo, eboId);
            }
            if (vboMatches) {
                batchIndexOnlyTranslucentUploads++;
            } else {
                batchStructuralUploads++;
            }
            return true;
        } finally {
            releaseTranslucentIndexBuffer(entry.indexBuffer);
        }
    }

    /**
     * Loge la géométrie d'une section de chunk dans l'arène VBO contiguë de sa région 128x128 :
     * - Tier-1 (glMultiDrawElementsIndirect) : 4 sommets/quad (-33 % VRAM & bande passante).
     * - Tier-2 (glMultiDrawArrays) : 6 sommets/quad (triangles).
     * - Libération différée de 3 frames sur l'ancien créneau + copie GPU via staging VBO.
     */
    public static void uploadChunkLayerToArena(MixinBridges.FastVertexBuffer fvb, RenderChunk rc, ByteBuffer srcBytes) {
        batchStructuralUploads++;
        arenaMutationRev++;
        if (fvb == null) {
            return;
        }
        int byteLimit = (srcBytes != null) ? srcBytes.limit() : 0;
        int quadVertexCount = (byteLimit / RegionLayerArena.VERTEX_STRIDE_BYTES) & ~3;
        if (quadVertexCount <= 0 || rc == null || rc.getPosition() == null) {
            fvb.purefps$setVertexCount(0);
            fvb.purefps$setIndexedArenaChunk(false);
            fvb.purefps$releaseArenaSlot();
            return;
        }

        BlockPos pos = rc.getPosition();
        int posX = pos.getX();
        int posY = pos.getY();
        int posZ = pos.getZ();
        int layerOrd = fvb.purefps$getLayerOrdinal();
        long key = packRegionLayerKey(posX, posZ, layerOrd);

        RegionLayerArena arena = ARENAS.get(key);
        boolean wantIndexed = isIndirectDrawSupported();
        boolean indexedMode = (arena != null) ? arena.indexedQuads : wantIndexed;
        long storedVertexCountLong = indexedMode ? (long) quadVertexCount : ((long) (quadVertexCount >>> 2) * 6L);
        long requiredBytesLong = storedVertexCountLong * (long) RegionLayerArena.VERTEX_STRIDE_BYTES;
        if (storedVertexCountLong <= 0L || storedVertexCountLong > Integer.MAX_VALUE
                || requiredBytesLong <= 0L || requiredBytesLong > Integer.MAX_VALUE) {
            fvb.purefps$setVertexCount(0);
            fvb.purefps$setIndexedArenaChunk(false);
            fvb.purefps$releaseArenaSlot();
            return;
        }
        int storedVertexCount = (int) storedVertexCountLong;

        if (arena == null) {
            int originX = posX & ~REGION_MASK;
            int originZ = posZ & ~REGION_MASK;
            arena = new RegionLayerArena(key, layerOrd, originX, originZ, wantIndexed);
            RecycledArenaBuffer recycled = pollRecycledArenaBuffer(wantIndexed, storedVertexCount);
            if (recycled != null) {
                arena.adoptRecycledBuffer(recycled.vboId, recycled.vaoId, recycled.capacityVertices);
            }
            ARENAS.put(key, arena);
        }

        float localX = (float) (posX - arena.originX);
        float localY = (float) posY;
        float localZ = (float) (posZ - arena.originZ);

        ByteBuffer uploadBuf = consumePendingPrebakedUpload(posX, posY, posZ, storedVertexCount, indexedMode, CONSUMED_FACE_RANGES);
        int[] faceStarts = CONSUMED_FACE_RANGES[0];
        int[] faceCounts = CONSUMED_FACE_RANGES[1];
        CONSUMED_FACE_RANGES[0] = null;
        CONSUMED_FACE_RANGES[1] = null;
        if (uploadBuf == null) {
            ensureStagingCapacity((int) requiredBytesLong);
            faceStarts = new int[FACE_BUCKET_COUNT];
            faceCounts = new int[FACE_BUCKET_COUNT];
            if (indexedMode) {
                partitionAndTransformQuads(srcBytes, quadVertexCount, localX, localY, localZ, stagingBuffer, faceStarts, faceCounts);
            } else {
                partitionAndTransformQuadsToTriangles(srcBytes, quadVertexCount, localX, localY, localZ, stagingBuffer, faceStarts, faceCounts);
            }
            uploadBuf = stagingBuffer;
        }

        RegionLayerArena prevArena = fvb.purefps$getArena();
        int prevFirst = fvb.purefps$getArenaFirstVertex();
        int prevAlloc = fvb.purefps$getArenaAllocVertices();

        int prevHwm = arena.allocator.getHighWaterMark();
        int alignedVerts = FreeRangeAllocator.alignVertices(storedVertexCount);
        int newFirst = arena.allocator.allocate(alignedVerts);
        int requiredCap = arena.allocator.getHighWaterMark();
        boolean useVao = hasGL30Vao && PureFPSConfig.hardwareRegionVao;
        if (newFirst >= 0) {
            // Si un resize va copier oldVbo -> newVbo, s'assurer que les copies staging en attente sont déjà appliquées
            if (arena.vboId > 0 && requiredCap > arena.capacityVertices && pendingArenaCopyCount > 0) {
                flushPendingArenaUploads();
            }
            arena.ensureCapacity(requiredCap, prevHwm, hasGL31Copy, useVao);
        }

        if (arena.vboId <= 0 || newFirst < 0 || alignedVerts <= 0
                || (long) newFirst + (long) alignedVerts > (long) arena.capacityVertices) {
            if (newFirst >= 0 && alignedVerts > 0) {
                arena.allocator.free(newFirst, alignedVerts);
            }
            fvb.purefps$setVertexCount(0);
            fvb.purefps$setIndexedArenaChunk(false);
            fvb.purefps$releaseArenaSlot();
            return;
        }

        // Diffère la libération de l'ancien slot de 3 frames (zéro hazard mémoire GPU)
        if (prevArena != null && prevArena.vboId > 0 && prevFirst >= 0 && prevAlloc > 0) {
            cancelPendingCopyForSlot(prevArena, (long) prevFirst * (long) RegionLayerArena.VERTEX_STRIDE_BYTES);
            scheduleArenaSlotFree(prevArena, prevFirst, prevAlloc);
        }

        uploadToArenaZeroStall(
                arena,
                (long) newFirst * (long) RegionLayerArena.VERTEX_STRIDE_BYTES,
                uploadBuf
        );

        fvb.purefps$setVertexCount(storedVertexCount);
        fvb.purefps$setIndexedArenaChunk(indexedMode);
        fvb.purefps$setArenaSlot(arena, newFirst, alignedVerts);
        fvb.purefps$setFaceRanges(faceStarts, faceCounts);
    }

    /** Vrai si des commandes envoyées avec ce jeton sont toujours en place dans leur région de l'anneau. */
    static boolean isIndirectOffsetValid(int[] token) {
        PersistentRingBuffer ring = indirectRing;
        if (ring == null || token == null || token.length < 4) {
            return false;
        }
        int savedRegion = token[2];
        return ring.isPersistent()
                && token[0] > 0
                && token[0] == ring.getBufferId()
                && token[1] == ring.getGeneration()
                && savedRegion >= 0
                && token[3] >= 0
                && token[3] == ring.getRegionEpoch(savedRegion);
    }

    static void captureIndirectToken(int[] token) {
        PersistentRingBuffer ring = getIndirectRing();
        int region = ring.getRegionIndex();
        token[0] = ring.getBufferId();
        token[1] = ring.getGeneration();
        token[2] = region;
        token[3] = ring.getRegionEpoch(region);
    }

    /**
     * Dessine toute la couche transparente en un seul appel, dans l'ordre de la liste.
     *
     * @return nombre de sections dessinées, ou -1 si l'une d'elles ne s'y prête pas : rien n'est alors dessiné
     */
    private static int renderTranslucentBatched(
            List<RenderChunk> renderChunks,
            int count,
            boolean trackAnims,
            double viewX,
            double viewY,
            double viewZ
    ) {
        if (indirectRingFailed || !TranslucentBatch.isSupported()) {
            return -1;
        }
        int layerOrd = EnumWorldBlockLayer.TRANSLUCENT.ordinal();
        TranslucentBatch.updateAnchor(viewX, viewZ);
        int sharedEbo = -1;
        int visible = 0;
        int visibleVertices = 0;
        int missing = 0;
        int missingVertices = 0;
        for (int i = 0; i < count; i++) {
            RenderChunk rc = renderChunks.get(i);
            VertexBuffer vb = rc == null ? null : rc.getVertexBufferByLayer(layerOrd);
            if (vb == null) {
                continue;
            }
            MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
            int vCount = fvb.purefps$getVertexCount();
            int glBuf = fvb.purefps$getGlBufferId();
            if (vCount <= 0 || glBuf <= 0) {
                continue;
            }
            TranslucentState ts = getTranslucentState(vb);
            if (ts == null || ts.vboId != glBuf || ts.eboId <= 0 || rc.getPosition() == null
                    || (vCount & 3) != 0 || fvb.purefps$isTriangleBuffer()) {
                return -1;
            }
            int customEbo = fvb.purefps$getCustomIndexBufferId();
            if (customEbo > 0) {
                if (customEbo != ts.eboId) {
                    return -1;
                }
            } else {
                // Un seul quad : l'index partagé peut avoir été recréé, on relit son numéro.
                if (vCount != 4) {
                    return -1;
                }
                if (sharedEbo <= 0) {
                    unbindVaoIfSupported();
                    sharedEbo = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
                    if (sharedEbo <= 0) {
                        return -1;
                    }
                }
                ts.eboId = sharedEbo;
            }
            int aligned = TranslucentBatch.alignVertices(vCount);
            visible++;
            visibleVertices += aligned;
            if (!TranslucentBatch.isPlaced(ts.slot, vCount)) {
                missing++;
                missingVertices += aligned;
            }
        }
        if (visible == 0) {
            return 0;
        }
        if (!TranslucentBatch.reserve(missingVertices, missing, visibleVertices, visible)) {
            return -1;
        }
        int n = 0;
        for (int i = 0; i < count; i++) {
            RenderChunk rc = renderChunks.get(i);
            VertexBuffer vb = rc == null ? null : rc.getVertexBufferByLayer(layerOrd);
            if (vb == null) {
                continue;
            }
            MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
            int vCount = fvb.purefps$getVertexCount();
            if (vCount <= 0 || fvb.purefps$getGlBufferId() <= 0) {
                continue;
            }
            TranslucentState ts = getTranslucentState(vb);
            BlockPos pos = rc.getPosition();
            TranslucentBatch.place(ts.slot, ts.vboId, ts.eboId, vCount, ts.vertexVersion, ts.indexVersion,
                    pos.getX(), pos.getY(), pos.getZ());
            TranslucentBatch.setCommand(n++, ts.slot, vCount);
        }
        TranslucentBatch.flushCopies();
        if (!TerrainShaderProgram.beginLayer(true)) {
            return -1;
        }
        try {
            TerrainShaderProgram.setRegionOrigin(
                    TranslucentBatch.originX(viewX), (float) -viewY, TranslucentBatch.originZ(viewZ));
            if (!TranslucentBatch.draw(n)) {
                return -1;
            }
        } finally {
            TerrainShaderProgram.endLayer();
        }
        return n;
    }

    static long uploadIndirectCommandsToRing(ByteBuffer cmdBytes, int cmdCount) {
        if (cmdBytes == null || cmdCount <= 0) {
            return -1L;
        }
        long byteLenLong = (long) cmdCount * (long) INDIRECT_CMD_BYTES;
        if (byteLenLong <= 0L || byteLenLong > Integer.MAX_VALUE || cmdBytes.remaining() < (int) byteLenLong) {
            return -1L;
        }
        int byteLen = (int) byteLenLong;

        try {
            PersistentRingBuffer ring = getIndirectRing();
            long byteOffset = ring.upload(cmdBytes, byteLen, true);
            if (byteOffset < 0L) {
                if (ring.isFailed()) {
                    indirectRingFailed = true;
                }
                return -1L;
            }
            return byteOffset;
        } catch (RuntimeException | Error t) {
            try {
                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
            indirectRingFailed = true;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return -1L;
        }
    }

    public static void renderLayer(
            EnumWorldBlockLayer layer,
            List<RenderChunk> renderChunks,
            double viewX,
            double viewY,
            double viewZ
    ) {
        if (layer == null || renderChunks == null) {
            return;
        }
        int count = renderChunks.size();
        if (count == 0) {
            return;
        }

        if (pendingArenaCopyCount > 0) {
            flushPendingArenaUploads();
        }

        int layerOrd = layer.ordinal();
        boolean hasLayerRev = currentLayerListRevValid
                && currentLayerListOrd == layerOrd
                && currentLayerListCount == count;
        int activeLayerListRev = currentLayerListRev;
        currentLayerListRevValid = false;

        boolean useMultiDraw = layerOrd < 3 && PureFPSConfig.regionMultiDraw && isMultiDrawSupported();
        boolean trackAnims = PureFPSConfig.enabled && PureFPSConfig.smartAnimations;
        boolean callerSkippedVao0 = canSkipVao0ClientStates(layer);
        boolean vao0StatesEnabledHere = false;

        int drawnSections = 0;
        boolean hasFallbackChunks = false;

        if (useMultiDraw) {
            if (!Double.isFinite(retentionCenterX) && Double.isFinite(viewX) && Double.isFinite(viewZ)) {
                retentionCenterX = viewX;
                retentionCenterZ = viewZ;
            }
            // viewX/viewY/viewZ sont les coordonnées interpolées des pieds (utilisées pour uRegionOrigin/glTranslatef).
            // Pour le culling directionnel des 6 faces, on reconstruit la vraie position caméra monde via ActiveRenderInfo.
            boolean canFaceCull = false;
            double camX = viewX;
            double camY = viewY;
            double camZ = viewZ;
            Vec3 camOff = ActiveRenderInfo.getPosition();
            if (camOff != null
                    && Double.isFinite(viewX) && Double.isFinite(viewY) && Double.isFinite(viewZ)
                    && Double.isFinite(camOff.xCoord)
                    && Double.isFinite(camOff.yCoord)
                    && Double.isFinite(camOff.zCoord)) {
                double resolvedCamX = viewX + camOff.xCoord;
                double resolvedCamY = viewY + camOff.yCoord;
                double resolvedCamZ = viewZ + camOff.zCoord;
                if (Double.isFinite(resolvedCamX) && Double.isFinite(resolvedCamY) && Double.isFinite(resolvedCamZ)) {
                    camX = resolvedCamX;
                    camY = resolvedCamY;
                    camZ = resolvedCamZ;
                    canFaceCull = true;
                }
            }

            // Cellule quantifiée 4x4x4 blocs avec marge conservatrice FACE_CULL_MARGIN + 2.0D = 4.05D
            // (sur-ensemble strict de 2.05D pour tout point dans la cellule : préserve 100 % Invariant FACE_UP).
            int camCellX = 0;
            int camCellY = 0;
            int camCellZ = 0;
            double faceCullX = camX;
            double faceCullY = camY;
            double faceCullZ = camZ;
            double faceCullMargin = FACE_CULL_MARGIN;
            if (canFaceCull) {
                camCellX = (int) Math.floor(camX * 0.25D);
                camCellY = (int) Math.floor(camY * 0.25D);
                camCellZ = (int) Math.floor(camZ * 0.25D);
                if (hasLayerRev) {
                    faceCullX = (double) (camCellX << 2) + 2.0D;
                    faceCullY = (double) (camCellY << 2) + 2.0D;
                    faceCullZ = (double) (camCellZ << 2) + 2.0D;
                    faceCullMargin = FACE_CULL_MARGIN + 2.0D;
                }
            }

            boolean allowVao = hasGL30Vao && PureFPSConfig.hardwareRegionVao;
            boolean allowIndirect = allowVao && (hasGL43Indirect || hasArbIndirect) && !indirectRingFailed;
            LayerArenaCache layerCache = (layerOrd >= 0 && layerOrd < 3) ? LAYER_ARENA_CACHES[layerOrd] : null;

            // Fast-path O(12 arènes) : réutilise directement les arènes et commandes indirectes en anneau
            // sans parcourir les ~1 500 sections quand la liste de couche, les arènes et la cellule 4x4x4 n'ont pas changé.
            if (hasLayerRev && allowIndirect && layerCache != null && layerCache.valid
                    && layerCache.layerListRev == activeLayerListRev
                    && layerCache.renderChunksCount == count
                    && layerCache.arenaMutationRev == arenaMutationRev
                    && layerCache.canFaceCull == canFaceCull
                    && (!canFaceCull
                            || (layerCache.camCellX == camCellX
                                    && layerCache.camCellY == camCellY
                                    && layerCache.camCellZ == camCellZ))) {
                PersistentRingBuffer ring = indirectRing;
                int cachedCount = layerCache.arenas.size();
                if (ring != null && ring.isPersistent() && ring.getBufferId() > 0 && cachedCount > 0) {
                    boolean allCachedValid = true;
                    for (int a = 0; a < cachedCount; a++) {
                        RegionLayerArena arena = layerCache.arenas.get(a);
                        if (arena == null || arena.vboId <= 0 || arena.vaoId <= 0
                                || !arena.indexedQuads || !arena.isCachedIndirectBatchValid(ring)) {
                            allCachedValid = false;
                            break;
                        }
                    }
                    if (allCachedValid) {
                        if (cachedCount > 1) {
                            sortArenasFrontToBack(layerCache.arenas, camX, camZ);
                        }
                        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                        boolean usingShader = TerrainShaderProgram.beginLayer();
                        if (!usingShader) {
                            GlStateManager.pushMatrix();
                        }
                        boolean fastNormalExit = false;
                        boolean indirectBound = false;
                        try {
                            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, ring.getBufferId());
                            indirectBound = true;
                            boolean hasPrevOrigin = false;
                            float prevTx = 0.0F;
                            float prevTy = 0.0F;
                            float prevTz = 0.0F;
                            final float ty = (float) (-viewY);
                            for (int a = 0; a < cachedCount; a++) {
                                RegionLayerArena arena = layerCache.arenas.get(a);
                                float tx = (float) ((double) arena.originX - viewX);
                                float tz = (float) ((double) arena.originZ - viewZ);
                                if (usingShader) {
                                    if (!hasPrevOrigin || tx != prevTx || ty != prevTy || tz != prevTz) {
                                        TerrainShaderProgram.setRegionOrigin(tx, ty, tz);
                                        prevTx = tx;
                                        prevTy = ty;
                                        prevTz = tz;
                                        hasPrevOrigin = true;
                                    }
                                } else {
                                    float dx = tx - prevTx;
                                    float dy = ty - prevTy;
                                    float dz = tz - prevTz;
                                    if (dx != 0.0F || dy != 0.0F || dz != 0.0F) {
                                        GL11.glTranslatef(dx, dy, dz);
                                        prevTx = tx;
                                        prevTy = ty;
                                        prevTz = tz;
                                    }
                                }
                                GlStateCache.bindVertexArray(arena.vaoId);
                                if (hasGL43Indirect) {
                                    GL43.glMultiDrawElementsIndirect(
                                            GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT,
                                            arena.cachedIndirectOffset, arena.cachedIndirectEmitted, 0
                                    );
                                } else {
                                    ARBMultiDrawIndirect.glMultiDrawElementsIndirect(
                                            GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT,
                                            arena.cachedIndirectOffset, arena.cachedIndirectEmitted, 0
                                    );
                                }
                                onArenaDrawn(arena);
                                PureFPSConfig.frameMultiDrawsAccumulator++;
                            }
                            fastNormalExit = true;
                        } finally {
                            if (indirectBound) {
                                GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
                            }
                            GlStateCache.unbindVertexArray();
                            if (usingShader) {
                                if (fastNormalExit) {
                                    TerrainShaderProgram.endLayer(true);
                                } else {
                                    TerrainShaderProgram.endOpaqueTerrainPass();
                                }
                            } else {
                                GlStateManager.popMatrix();
                            }
                        }
                        if (layerCache.drawnSections > 0) {
                            PureFPSConfig.frameChunksBatchedAccumulator += layerCache.drawnSections;
                        }
                        return;
                    }
                }
            }

            ACTIVE_BATCH_ARENAS.clear();
            for (int i = 0; i < count; i++) {
                RenderChunk rc = renderChunks.get(i);
                if (rc == null) {
                    continue;
                }
                VertexBuffer vb = rc.getVertexBufferByLayer(layerOrd);
                if (vb == null) {
                    continue;
                }
                MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
                int vCount = fvb.purefps$getVertexCount();
                if (vCount <= 0) {
                    continue;
                }
                RegionLayerArena arena = fvb.purefps$getArena();
                int firstVert = fvb.purefps$getArenaFirstVertex();
                if (arena != null && arena.vboId > 0 && firstVert >= 0) {
                    boolean wasEmpty = (arena.batchSize == 0);
                    // Coalescing MDI : ne découper en 6 directions que les sections denses (> 256 quads)
                    // afin de laisser addDrawCommand fusionner les plages contiguës (-3x à -4x commandes MDI).
                    int denseThresholdVerts = arena.indexedQuads
                            ? (DENSE_FACE_CULL_THRESHOLD_QUADS << 2)
                            : (DENSE_FACE_CULL_THRESHOLD_QUADS * 6);
                    int[] faceStarts = fvb.purefps$getFaceStarts();
                    int[] faceCounts = fvb.purefps$getFaceCounts();
                    BlockPos bp = rc.getPosition();
                    if (canFaceCull && vCount > denseThresholdVerts
                            && faceStarts != null && faceCounts != null
                            && faceStarts.length >= FACE_BUCKET_COUNT
                            && faceCounts.length >= FACE_BUCKET_COUNT
                            && bp != null) {
                        int minX = bp.getX(), minY = bp.getY(), minZ = bp.getZ();
                        int visibleMask = computeVisibleFaceMaskWithMargin(
                                faceCullX, faceCullY, faceCullZ, minX, minY, minZ, faceCullMargin
                        );
                        if (faceCounts[0] > 0 && (visibleMask & (1 << FACE_DOWN)) != 0)  arena.addDrawCommand(firstVert + faceStarts[0], faceCounts[0]);
                        if (faceCounts[1] > 0 && (visibleMask & (1 << FACE_UP)) != 0)    arena.addDrawCommand(firstVert + faceStarts[1], faceCounts[1]);
                        if (faceCounts[2] > 0 && (visibleMask & (1 << FACE_NORTH)) != 0) arena.addDrawCommand(firstVert + faceStarts[2], faceCounts[2]);
                        if (faceCounts[3] > 0 && (visibleMask & (1 << FACE_SOUTH)) != 0) arena.addDrawCommand(firstVert + faceStarts[3], faceCounts[3]);
                        if (faceCounts[4] > 0 && (visibleMask & (1 << FACE_WEST)) != 0)  arena.addDrawCommand(firstVert + faceStarts[4], faceCounts[4]);
                        if (faceCounts[5] > 0 && (visibleMask & (1 << FACE_EAST)) != 0)  arena.addDrawCommand(firstVert + faceStarts[5], faceCounts[5]);
                        if (faceCounts[6] > 0)                                           arena.addDrawCommand(firstVert + faceStarts[6], faceCounts[6]);
                    } else {
                        arena.addDrawCommand(firstVert, vCount);
                    }
                    if (wasEmpty && arena.batchSize > 0) {
                        ACTIVE_BATCH_ARENAS.add(arena);
                    }
                    drawnSections++;
                } else {
                    hasFallbackChunks = true;
                }
            }

            int arenaCount = ACTIVE_BATCH_ARENAS.size();
            boolean allArenasIndirectCached = hasLayerRev && allowIndirect && !hasFallbackChunks && arenaCount > 0;
            if (arenaCount > 0) {
                // Tri Front-to-Back zéro-allocation des régions opaques pour maximiser Early-Z / Hi-Z matériel
                if (arenaCount > 1) {
                    sortArenasFrontToBack(ACTIVE_BATCH_ARENAS, camX, camZ);
                }
                boolean anyVaoBound = false;
                boolean vaoCurrentlyBound = false;
                boolean indirectBufferBound = false;
                int boundIndirectBufId = -1;
                boolean arrayBufferBound = false;
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);

                boolean usingShader = TerrainShaderProgram.beginLayer();
                if (!usingShader) {
                    GlStateManager.pushMatrix();
                }
                boolean multiDrawNormalExit = false;
                try {
                    boolean hasPrevOrigin = false;
                    float prevTx = 0.0F;
                    float prevTy = 0.0F;
                    float prevTz = 0.0F;
                    final float ty = (float) (-viewY);

                    for (int a = 0; a < arenaCount; a++) {
                        RegionLayerArena arena = ACTIVE_BATCH_ARENAS.get(a);
                        int n = arena.batchSize;
                        arena.batchSize = 0;
                        if (n <= 0 || arena.vboId <= 0) {
                            allArenasIndirectCached = false;
                            continue;
                        }

                        float tx = (float) ((double) arena.originX - viewX);
                        float tz = (float) ((double) arena.originZ - viewZ);
                        if (usingShader) {
                            if (!hasPrevOrigin || tx != prevTx || ty != prevTy || tz != prevTz) {
                                TerrainShaderProgram.setRegionOrigin(tx, ty, tz);
                                prevTx = tx;
                                prevTy = ty;
                                prevTz = tz;
                                hasPrevOrigin = true;
                            }
                        } else {
                            float dx = tx - prevTx;
                            float dy = ty - prevTy;
                            float dz = tz - prevTz;
                            if (dx != 0.0F || dy != 0.0F || dz != 0.0F) {
                                GL11.glTranslatef(dx, dy, dz);
                                prevTx = tx;
                                prevTy = ty;
                                prevTz = tz;
                            }
                        }

                        if (allowVao && arena.vaoId > 0) {
                            GlStateCache.bindVertexArray(arena.vaoId);
                            vaoCurrentlyBound = true;
                            anyVaoBound = true;
                        } else {
                            allArenasIndirectCached = false;
                            if (vaoCurrentlyBound) {
                                GlStateCache.unbindVertexArray();
                                vaoCurrentlyBound = false;
                            }
                            if (callerSkippedVao0 && !vao0StatesEnabledHere) {
                                enableBlockClientStates();
                                vao0StatesEnabledHere = true;
                            }
                            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arena.vboId);
                            arrayBufferBound = true;
                            setupBlockArrayPointers();
                        }

                        if (arena.indexedQuads && vaoCurrentlyBound && (hasGL43Indirect || hasArbIndirect) && !indirectRingFailed) {
                            PersistentRingBuffer ring = getIndirectRing();
                            int ringBufId = ring.getBufferId();
                            // Validation par époque de la région stockée (aucune invalidation globale au wrap de l'anneau)
                            boolean cacheHit = ring.isPersistent()
                                    && ringBufId > 0
                                    && arena.matchesCachedIndirectBatch(n, ring);
                            if (cacheHit) {
                                if (!indirectBufferBound || boundIndirectBufId != ringBufId) {
                                    GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, ringBufId);
                                    indirectBufferBound = true;
                                    boundIndirectBufId = ringBufId;
                                }
                                long byteOffset = arena.cachedIndirectOffset;
                                int emitted = arena.cachedIndirectEmitted;
                                if (hasGL43Indirect) {
                                    GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, emitted, 0);
                                } else {
                                    ARBMultiDrawIndirect.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, emitted, 0);
                                }
                            } else {
                                long neededCmdsLong = 0L;
                                for (int k = 0; k < n; k++) {
                                    int vc = arena.batchCount[k] & ~3;
                                    if (vc > 0) {
                                        neededCmdsLong += ((long) vc + QuadIndexBuffer.MAX_USHORT_VERTICES - 1L) / QuadIndexBuffer.MAX_USHORT_VERTICES;
                                    }
                                }
                                long maxCmdBytesLong = Math.max(neededCmdsLong, (long) n) * (long) INDIRECT_CMD_BYTES;
                                boolean uploadedOk = false;
                                if (maxCmdBytesLong > 0L && maxCmdBytesLong <= Integer.MAX_VALUE) {
                                    int maxCmdBytes = (int) maxCmdBytesLong;
                                    if (indirectCmdScratch.capacity() < maxCmdBytes) {
                                        long doubled = (long) indirectCmdScratch.capacity() << 1;
                                        int newCap = (int) Math.min(Math.max(doubled, maxCmdBytesLong), (long) Math.max(MAX_INDIRECT_SCRATCH_BYTES, maxCmdBytes));
                                        indirectCmdScratch = ByteBuffer.allocateDirect(newCap).order(ByteOrder.nativeOrder());
                                    }
                                    int emitted = encodeIndirectCommands(arena.batchFirst, arena.batchCount, n, indirectCmdScratch);
                                    if (emitted > 0) {
                                        long byteOffset = uploadIndirectCommandsToRing(indirectCmdScratch, emitted);
                                        if (byteOffset >= 0L) {
                                            int postBufId = ring.getBufferId();
                                            int postGen = ring.getGeneration();
                                            int postRegion = ring.getRegionIndex();
                                            int postEpoch = ring.getRegionEpoch(postRegion);
                                            indirectBufferBound = true;
                                            boundIndirectBufId = postBufId;
                                            if (ring.isPersistent()) {
                                                arena.storeCachedIndirectBatch(n, byteOffset, emitted, postBufId, postGen, postRegion, postEpoch);
                                                uploadedOk = true;
                                            }
                                            if (hasGL43Indirect) {
                                                GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, emitted, 0);
                                            } else {
                                                ARBMultiDrawIndirect.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, emitted, 0);
                                            }
                                        }
                                    }
                                }
                                if (!uploadedOk) {
                                    allArenasIndirectCached = false;
                                }
                            }
                        } else if (arena.indexedQuads) {
                            allArenasIndirectCached = false;
                            // Repli sécurisé si VAO indisponible ou indirect non disponible sur une arène indexée
                            if (!vaoCurrentlyBound) {
                                GlStateCache.unbindVertexArray();
                            }
                            int eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
                            if (vaoCurrentlyBound) {
                                GlStateCache.bindVertexArray(arena.vaoId);
                            }
                            if (eboId > 0) {
                                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                                try {
                                    for (int k = 0; k < n; k++) {
                                        int base = arena.batchFirst[k];
                                        int rem = arena.batchCount[k] & ~3;
                                        while (rem > 0) {
                                            int slice = Math.min(rem, QuadIndexBuffer.MAX_USHORT_VERTICES);
                                            GL32.glDrawElementsBaseVertex(
                                                    GL11.GL_TRIANGLES, (slice >>> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, base
                                            );
                                            base += slice;
                                            rem -= slice;
                                        }
                                    }
                                } finally {
                                    if (!vaoCurrentlyBound) {
                                        GlStateCache.unbindVertexArray();
                                        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                                    }
                                }
                            }
                        } else {
                            allArenasIndirectCached = false;
                            if (n == 1) {
                                GL11.glDrawArrays(GL11.GL_TRIANGLES, arena.batchFirst[0], arena.batchCount[0]);
                            } else {
                                if (multiFirstBuf.capacity() < n) {
                                    long doubled = (long) multiFirstBuf.capacity() << 1;
                                    int newCap = (int) Math.min(Math.max(doubled, (long) n), (long) (Integer.MAX_VALUE >> 2));
                                    multiFirstBuf = BufferUtils.createIntBuffer(newCap);
                                    multiCountBuf = BufferUtils.createIntBuffer(newCap);
                                }
                                multiFirstBuf.clear();
                                multiFirstBuf.put(arena.batchFirst, 0, n);
                                multiFirstBuf.flip();

                                multiCountBuf.clear();
                                multiCountBuf.put(arena.batchCount, 0, n);
                                multiCountBuf.flip();

                                GL14.glMultiDrawArrays(GL11.GL_TRIANGLES, multiFirstBuf, multiCountBuf);
                            }
                        }

                        onArenaDrawn(arena);
                        PureFPSConfig.frameMultiDrawsAccumulator++;
                    }
                    multiDrawNormalExit = true;
                } finally {
                    for (int a = 0; a < arenaCount; a++) {
                        ACTIVE_BATCH_ARENAS.get(a).batchSize = 0;
                    }
                    if (indirectBufferBound) {
                        GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
                    }
                    if (anyVaoBound) {
                        GlStateCache.unbindVertexArray();
                    }
                    if (arrayBufferBound) {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    }
                    if (usingShader) {
                        if (multiDrawNormalExit) {
                            TerrainShaderProgram.endLayer(true);
                        } else {
                            TerrainShaderProgram.endOpaqueTerrainPass();
                        }
                    } else {
                        GlStateManager.popMatrix();
                    }
                    if (layerCache != null) {
                        if (multiDrawNormalExit && allArenasIndirectCached) {
                            layerCache.arenas.clear();
                            layerCache.arenas.addAll(ACTIVE_BATCH_ARENAS);
                            layerCache.drawnSections = drawnSections;
                            layerCache.layerListRev = activeLayerListRev;
                            layerCache.renderChunksCount = count;
                            layerCache.arenaMutationRev = arenaMutationRev;
                            layerCache.canFaceCull = canFaceCull;
                            layerCache.camCellX = camCellX;
                            layerCache.camCellY = camCellY;
                            layerCache.camCellZ = camCellZ;
                            layerCache.valid = true;
                        } else {
                            layerCache.valid = false;
                        }
                    }
                    ACTIVE_BATCH_ARENAS.clear();
                }
            } else if (layerCache != null) {
                layerCache.valid = false;
            }

            if (!hasFallbackChunks) {
                if (vao0StatesEnabledHere) {
                    disableBlockClientStates();
                }
                if (drawnSections > 0) {
                    PureFPSConfig.frameChunksBatchedAccumulator += drawnSections;
                }
                return;
            }
        }

        boolean allowChunkVao = (layerOrd == 3)
                && PureFPSConfig.enabled
                && PureFPSConfig.regionMultiDraw
                && hasGL30Vao
                && PureFPSConfig.hardwareRegionVao;
        if (allowChunkVao) {
            int batched = -1;
            try {
                batched = renderTranslucentBatched(renderChunks, count, trackAnims, viewX, viewY, viewZ);
            } catch (RuntimeException | LinkageError e) {
                TranslucentBatch.markFailed(e);
            }
            if (batched >= 0) {
                if (batched > 0) {
                    PureFPSConfig.frameChunksBatchedAccumulator += batched;
                    PureFPSConfig.frameMultiDrawsAccumulator++;
                }
                return;
            }
        }
        int boundChunkVaoId = -1;
        int boundFallbackVboId = -1;
        boolean indexSupported = false;
        boolean indexChecked = false;
        int ushortEbo = -1;
        int boundEbo = -1;
        boolean vao0HasEboBound = false;
        boolean fallbackVboBound = false;
        boolean clientTexInitialized = false;

        // Pré-initialise l'EBO partagé avant toute liaison VAO afin d'éviter un glBindVertexArray(0) en milieu de boucle
        if (allowChunkVao) {
            indexSupported = QuadIndexBuffer.isSupported();
            if (indexSupported) {
                ushortEbo = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
            }
            indexChecked = true;
        }

        boolean usingShader = TerrainShaderProgram.beginLayer(true);
        if (!usingShader) {
            GlStateManager.pushMatrix();
        }
        int fallbackDrawn = 0;
        boolean onLightmapUnit = false;
        boolean fallbackNormalExit = false;
        try {
            boolean hasPrevPos = false;
            int prevPosX = 0;
            int prevPosY = 0;
            int prevPosZ = 0;
            float prevX = 0.0F;
            float prevY = 0.0F;
            float prevZ = 0.0F;

            for (int i = 0; i < count; i++) {
                RenderChunk rc = renderChunks.get(i);
                if (rc == null) {
                    continue;
                }
                VertexBuffer vb = rc.getVertexBufferByLayer(layerOrd);
                if (vb == null) {
                    continue;
                }
                MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
                if (useMultiDraw) {
                    RegionLayerArena fvbArena = fvb.purefps$getArena();
                    if (fvbArena != null && fvbArena.vboId > 0) {
                        continue;
                    }
                }
                int vCount = fvb.purefps$getVertexCount();
                int glBuf = fvb.purefps$getGlBufferId();
                if (vCount <= 0 || glBuf <= 0) {
                    continue;
                }

                BlockPos pos = rc.getPosition();
                if (pos == null) {
                    continue;
                }
                int posX = pos.getX();
                int posY = pos.getY();
                int posZ = pos.getZ();
                if (!hasPrevPos || posX != prevPosX || posY != prevPosY || posZ != prevPosZ) {
                    float targetX = (float) ((double) posX - viewX);
                    float targetY = (float) ((double) posY - viewY);
                    float targetZ = (float) ((double) posZ - viewZ);
                    if (usingShader) {
                        if (!hasPrevPos || targetX != prevX || targetY != prevY || targetZ != prevZ) {
                            TerrainShaderProgram.setRegionOrigin(targetX, targetY, targetZ);
                            prevX = targetX;
                            prevY = targetY;
                            prevZ = targetZ;
                        }
                    } else {
                        float dx = targetX - prevX;
                        float dy = targetY - prevY;
                        float dz = targetZ - prevZ;
                        if (dx != 0.0F || dy != 0.0F || dz != 0.0F) {
                            GL11.glTranslatef(dx, dy, dz);
                            prevX = targetX;
                            prevY = targetY;
                            prevZ = targetZ;
                        }
                    }
                    prevPosX = posX;
                    prevPosY = posY;
                    prevPosZ = posZ;
                    hasPrevPos = true;
                }

                boolean isTriBuf = fvb.purefps$isTriangleBuffer();
                int customEbo = fvb.purefps$getCustomIndexBufferId();
                int chunkEbo = customEbo;
                if (chunkEbo <= 0 && vCount == 4 && allowChunkVao && !isTriBuf) {
                    chunkEbo = ushortEbo;
                }
                if (allowChunkVao && chunkEbo > 0 && !isTriBuf && (vCount & 3) == 0) {
                    TranslucentState ts = getTranslucentState(vb);
                    if (ts != null && !ts.vaoFailed && (ts.vaoId <= 0 || ts.vaoVboId != glBuf || ts.vaoEboId != chunkEbo)) {
                        if (boundChunkVaoId > 0) {
                            GlStateCache.unbindVertexArray();
                            boundChunkVaoId = -1;
                        }
                        if (onLightmapUnit) {
                            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                            onLightmapUnit = false;
                        }
                        rebuildTranslucentVao(ts, glBuf, chunkEbo);
                        clientTexInitialized = true;
                        boundFallbackVboId = -1;
                        boundEbo = -1;
                        fallbackVboBound = false;
                    }
                    if (ts != null && ts.vaoId > 0) {
                        if (boundChunkVaoId != ts.vaoId) {
                            GlStateCache.bindVertexArray(ts.vaoId);
                            boundChunkVaoId = ts.vaoId;
                            boundFallbackVboId = -1;
                            boundEbo = -1;
                        }
                        GL11.glDrawElements(
                                GL11.GL_TRIANGLES,
                                QuadIndexBuffer.quadVertexCountToIndexCount(vCount),
                                GL11.GL_UNSIGNED_SHORT,
                                0L
                        );
                        fallbackDrawn++;
                        continue;
                    }
                }

                // Toujours délier tout VAO (y compris un VAO lazy de l'appelant) avant de toucher GL_ELEMENT_ARRAY_BUFFER non-VAO
                GlStateCache.unbindVertexArray();
                if (boundChunkVaoId > 0) {
                    boundChunkVaoId = -1;
                    boundFallbackVboId = -1;
                    boundEbo = -1;
                }

                if (callerSkippedVao0 && !vao0StatesEnabledHere) {
                    enableBlockClientStates();
                    vao0StatesEnabledHere = true;
                    onLightmapUnit = false;
                    clientTexInitialized = true;
                } else if (!clientTexInitialized) {
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    clientTexInitialized = true;
                    onLightmapUnit = false;
                }

                if (boundFallbackVboId != glBuf) {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, glBuf);
                    fallbackVboBound = true;
                    boundFallbackVboId = glBuf;
                    GL11.glVertexPointer(3, GL11.GL_FLOAT, 28, 0L);
                    GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 28, 12L);
                    if (!onLightmapUnit) {
                        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 28, 16L);
                        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
                        GL11.glTexCoordPointer(2, GL11.GL_SHORT, 28, 24L);
                        onLightmapUnit = true;
                    } else {
                        GL11.glTexCoordPointer(2, GL11.GL_SHORT, 28, 24L);
                        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 28, 16L);
                        onLightmapUnit = false;
                    }
                }

                if (isTriBuf) {
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, vCount);
                } else {
                    if (customEbo > 0 && (vCount & 3) == 0) {
                        if (customEbo != boundEbo) {
                            boundEbo = customEbo;
                            vao0HasEboBound = true;
                            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, boundEbo);
                        }
                        GL11.glDrawElements(
                                GL11.GL_TRIANGLES,
                                QuadIndexBuffer.quadVertexCountToIndexCount(vCount),
                                GL11.GL_UNSIGNED_SHORT,
                                0L
                        );
                    } else {
                        if (!indexChecked) {
                            indexSupported = QuadIndexBuffer.isSupported();
                            if (indexSupported) {
                                ushortEbo = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
                            }
                            indexChecked = true;
                        }
                        int neededEbo = -1;
                        if (indexSupported && (vCount & 3) == 0) {
                            neededEbo = vCount <= QuadIndexBuffer.MAX_USHORT_VERTICES
                                    ? ushortEbo
                                    : QuadIndexBuffer.ensureIndexBufferReady(vCount);
                        }
                        if (neededEbo > 0) {
                            if (neededEbo != boundEbo) {
                                boundEbo = neededEbo;
                                vao0HasEboBound = true;
                                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, boundEbo);
                            }
                            GL11.glDrawElements(
                                    GL11.GL_TRIANGLES,
                                    QuadIndexBuffer.quadVertexCountToIndexCount(vCount),
                                    QuadIndexBuffer.resolveIndexType(vCount),
                                    0L
                            );
                        } else {
                            GL11.glDrawArrays(GL11.GL_QUADS, 0, vCount);
                        }
                    }
                }
                fallbackDrawn++;
            }
            fallbackNormalExit = true;
        } finally {
            // Délier tout VAO AVANT de toucher GL_ELEMENT_ARRAY_BUFFER pour ne jamais corrompre son EBO
            GlStateCache.unbindVertexArray();
            if (vao0HasEboBound) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            if (fallbackVboBound) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            if (onLightmapUnit) {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            }
            if (usingShader) {
                if (fallbackNormalExit && layerOrd < 3) {
                    TerrainShaderProgram.endLayer(true);
                } else {
                    TerrainShaderProgram.endLayer();
                }
            } else {
                GlStateManager.popMatrix();
            }
            if (vao0StatesEnabledHere) {
                disableBlockClientStates();
            }
        }

        int totalDrawn = drawnSections + fallbackDrawn;
        if (totalDrawn > 0) {
            PureFPSConfig.frameChunksBatchedAccumulator += totalDrawn;
            if (fallbackDrawn > 0) {
                PureFPSConfig.frameMultiDrawsAccumulator += fallbackDrawn;
            }
        }
    }

    public static void setupBlockArrayPointers() {
        GL11.glVertexPointer(3, GL11.GL_FLOAT, 28, 0L);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 28, 12L);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, 28, 16L);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glTexCoordPointer(2, GL11.GL_SHORT, 28, 24L);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    public static void clearAll() {
        clearPendingPrebakedUpload();
        beginChunkUploadBatch();
        clearCurrentLayerListRevision();
        arenaMutationRev++;
        for (int i = 0; i < LAYER_ARENA_CACHES.length; i++) {
            LAYER_ARENA_CACHES[i].clear();
        }
        pendingStaticTranslucentVbo = false;
        PENDING_EMPTY_LAYER_CHUNKS.clear();
        WORKER_BAKED_BUFFERS.clear();
        DEFERRED_FREES.clear();
        ACTIVE_BATCH_ARENAS.clear();
        for (int a = 0; a < PENDING_UPLOAD_ARENAS.size(); a++) {
            RegionLayerArena arena = PENDING_UPLOAD_ARENAS.get(a);
            if (arena != null) {
                arena.clearPendingCopies();
            }
        }
        PENDING_UPLOAD_ARENAS.clear();
        ARENA_COPY_BOXES.clear();
        pendingArenaCopyCount = 0;
        stagingTrackedOffset = 0;
        pendingStagingBufId = -1;
        pendingStagingGen = -1;
        synchronized (PENDING_TRANSLUCENT_INDICES) {
            PENDING_TRANSLUCENT_INDICES.clear();
        }
        while (TRANSLUCENT_INDEX_POOL.poll() != null) {
            decrementNonNegative(TRANSLUCENT_INDEX_POOL_COUNT);
        }
        if (!TRANSLUCENT_STATES.isEmpty()) {
            for (Map.Entry<VertexBuffer, TranslucentState> e : TRANSLUCENT_STATES.entrySet()) {
                VertexBuffer vb = e.getKey();
                if (vb instanceof MixinBridges.FastVertexBuffer) {
                    ((MixinBridges.FastVertexBuffer) vb).purefps$uploadCustomIndexBuffer(null, 0);
                }
                if (vb instanceof MixinBridges.TranslucentStateHolder) {
                    ((MixinBridges.TranslucentStateHolder) vb).purefps$setTranslucentState(null);
                }
                TranslucentState st = e.getValue();
                if (st != null) {
                    if (st.vaoId > 0) {
                        GlStateCache.deleteVaoSafe(st.vaoId);
                        st.vaoId = -1;
                    }
                    st.eboId = -1;
                    st.vboId = -1;
                    st.vaoVboId = -1;
                    st.vaoEboId = -1;
                }
            }
            TRANSLUCENT_STATES.clear();
        }
        while (!DEFERRED_BUFFER_DELETES.isEmpty()) {
            DeferredGlDelete d = DEFERRED_BUFFER_DELETES.pollFirst();
            if (d != null) {
                GlStateCache.deleteBufferSafe(d.id);
            }
        }
        while (!DEFERRED_VAO_DELETES.isEmpty()) {
            DeferredGlDelete d = DEFERRED_VAO_DELETES.pollFirst();
            if (d != null) {
                GlStateCache.deleteVaoSafe(d.id);
            }
        }
        currentFrameIndex = 0L;
        lastArenaPruneMs = 0L;
        for (int i = 0; i < POOLS.length; i++) {
            while (POOLS[i].poll() != null) {
                decrementNonNegative(POOL_COUNTS[i]);
            }
        }
        if (!ARENAS.isEmpty()) {
            for (RegionLayerArena arena : ARENAS.values()) {
                if (arena != null) {
                    arena.destroy();
                }
            }
            ARENAS.clear();
        }
        if (!RECYCLED_ARENAS.isEmpty()) {
            for (int i = 0; i < RECYCLED_ARENAS.size(); i++) {
                RecycledArenaBuffer rec = RECYCLED_ARENAS.get(i);
                if (rec != null) {
                    GlStateCache.deleteVaoSafe(rec.vaoId);
                    GlStateCache.deleteBufferSafe(rec.vboId);
                }
            }
            RECYCLED_ARENAS.clear();
        }
        if (stagingBuffer.capacity() > INITIAL_STAGING_BUFFER_BYTES) {
            stagingBuffer = ByteBuffer.allocateDirect(INITIAL_STAGING_BUFFER_BYTES).order(ByteOrder.nativeOrder());
        } else {
            stagingBuffer.clear();
        }
        if (indirectCmdScratch.capacity() > INITIAL_INDIRECT_SCRATCH_BYTES) {
            indirectCmdScratch = ByteBuffer.allocateDirect(INITIAL_INDIRECT_SCRATCH_BYTES).order(ByteOrder.nativeOrder());
        } else {
            indirectCmdScratch.clear();
        }
        if (multiFirstBuf.capacity() > INITIAL_MULTIDRAW_SCRATCH_INTS) {
            multiFirstBuf = BufferUtils.createIntBuffer(INITIAL_MULTIDRAW_SCRATCH_INTS);
            multiCountBuf = BufferUtils.createIntBuffer(INITIAL_MULTIDRAW_SCRATCH_INTS);
        } else {
            multiFirstBuf.clear();
            multiCountBuf.clear();
        }
        TranslucentBatch.destroy();
        STAGING_RING.destroy();
        stagingRingFailed = false;
        if (indirectRing != null) {
            indirectRing.destroy();
            indirectRing = null;
        }
        indirectRingFailed = false;
        retentionCenterX = Double.NaN;
        retentionCenterZ = Double.NaN;
        QuadIndexBuffer.releaseLargeIndexBuffer();
    }
}
