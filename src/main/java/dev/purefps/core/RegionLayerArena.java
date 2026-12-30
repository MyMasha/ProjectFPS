package dev.purefps.core;

import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Arène VBO GL_STATIC_DRAW + VAO matériel OpenGL 3.0 sur le GPU pour une couche (EnumWorldBlockLayer)
 * d'une région 128x128 blocs :
 * - Tier-1 (OpenGL 4.3 / ARB_multi_draw_indirect) : stocke 4 sommets/quad (-33 % VRAM / bande passante / VS)
 *   et lie l'EBO 16-bit partagé (QuadIndexBuffer) directement dans le VAO GL30 pour glMultiDrawElementsIndirect.
 * - Tier-2 (OpenGL 1.4-4.2) : stocke 6 sommets/quad (GL_TRIANGLES) pour GL14.glMultiDrawArrays.
 * - Suit emptySinceMs pour détruire automatiquement les arènes vides après 5 s (zéro fuite VRAM).
 */
public final class RegionLayerArena {

    public static final int VERTEX_STRIDE_BYTES = 28;
    public static final int INITIAL_SOLID_VERTICES = 32768;          // ~896 Ko (Zink BAR heap=3 friendly, région 128x128)
    public static final int INITIAL_CUTOUT_MIPPED_VERTICES = 16384;  // ~448 Ko (Zink BAR heap=3 friendly)
    public static final int INITIAL_ALPHA_VERTICES = 8192;           // ~224 Ko (Zink BAR heap=3 friendly)
    public static final int DOUBLING_THRESHOLD_VERTICES = 262144;    // 7 Mio (seuil de fin du doublement x2)
    public static final int LINEAR_GROWTH_STEP_VERTICES = 131072;    // +3.5 Mio au-delà de 262144 sommets
    public static final int MAX_SOFT_CAPACITY_VERTICES = 524288 - 4096; // 520192 (< 524288, ~13.89 Mio max auto-croissance)
    private static final int OVERFLOW_STEP_VERTICES = 32768;         // ~896 Ko si région 128x128 exceptionnellement dense

    public final long regionLayerKey;
    public final int layerOrdinal;
    public final int originX;
    public final int originZ;
    public final boolean indexedQuads;

    public int vboId = -1;
    public int vaoId = -1;
    private boolean vaoFailed = false;
    public int capacityVertices = 0;
    public long emptySinceMs = 0L;
    public final FreeRangeAllocator allocator = new FreeRangeAllocator();

    // Tampons primitifs réutilisés chaque frame pour le batching MultiDraw / Indirect (zéro allocation)
    public int[] batchFirst = new int[256];
    public int[] batchCount = new int[256];
    public int batchSize = 0;

    // Cache des commandes indirectes encodées dans INDIRECT_RING (évite re-encode + upload chaque frame)
    public int[] cachedBatchFirst = null;
    public int[] cachedBatchCount = null;
    public int cachedBatchSize = 0;
    public long cachedIndirectOffset = -1L;
    public int cachedIndirectEmitted = 0;
    public int cachedIndirectRingBufId = -1;
    public int cachedIndirectRingGen = -1;
    public int cachedIndirectRingRegion = -1;
    public int cachedIndirectRingEpoch = -1;

    // File de copies staging -> arène batchées par frame (1 glBindBuffer(GL_COPY_WRITE_BUFFER) par arène)
    public long[] pendingCopySrc = new long[32];
    public long[] pendingCopyDst = new long[32];
    public int[] pendingCopyLen = new int[32];
    public int pendingCopyCount = 0;
    public boolean pendingUploadQueued = false;

    public RegionLayerArena(long regionLayerKey, int layerOrdinal, int originX, int originZ) {
        this(regionLayerKey, layerOrdinal, originX, originZ, false);
    }

    public RegionLayerArena(long regionLayerKey, int layerOrdinal, int originX, int originZ, boolean indexedQuads) {
        this.regionLayerKey = regionLayerKey;
        this.layerOrdinal = layerOrdinal;
        this.originX = originX;
        this.originZ = originZ;
        this.indexedQuads = indexedQuads;
    }

    private static final int MAX_CAPACITY_VERTICES = 1 << 30;
    private static final int MAX_BATCH_ARRAY_SIZE = Integer.MAX_VALUE - 8;

    /**
     * Calcule la nouvelle capacité d'arène sans explosion mémoire BAR Zink heap=3 :
     * - Doublement x2 jusqu'à 262 144 sommets (~7 Mio).
     * - Pas linéaire borné +131 072 sommets au-delà, plafonné strictement à MAX_SOFT_CAPACITY_VERTICES (< 524 288, ~13.89 Mio).
     * - Si une région 128x128 exceptionnellement dense dépasse ce plafond, croissance par pas serrés de 32 768 sommets (~896 Ko)
     *   afin d'éviter à la fois l'explosion à 28 Mio (1 048 576 sommets) et la disparition de chunks.
     */
    public static int computeGrownCapacity(int currentCap, int neededVerts) {
        if (neededVerts <= 0) {
            return currentCap;
        }
        int target = Math.min(neededVerts, MAX_CAPACITY_VERTICES);
        if (currentCap >= target) {
            return currentCap;
        }
        int cap = Math.max(1, currentCap);
        while (cap < target) {
            if (cap < DOUBLING_THRESHOLD_VERTICES) {
                long doubled = (long) cap << 1;
                cap = (int) Math.min(doubled, (long) DOUBLING_THRESHOLD_VERTICES);
            } else if (cap < MAX_SOFT_CAPACITY_VERTICES) {
                long stepped = (long) cap + (long) LINEAR_GROWTH_STEP_VERTICES;
                cap = (int) Math.min(stepped, (long) MAX_SOFT_CAPACITY_VERTICES);
            } else {
                long aligned = ((long) target + (OVERFLOW_STEP_VERTICES - 1L)) & ~(OVERFLOW_STEP_VERTICES - 1L);
                if (aligned < (long) target || aligned > (long) MAX_CAPACITY_VERTICES) {
                    return target;
                }
                return (int) aligned;
            }
        }
        return cap;
    }

    private static int nextSafeCapacity(int currentCap, int requiredVertices) {
        return computeGrownCapacity(currentCap, requiredVertices);
    }

    private static int alignTightCapacity(int requiredVertices) {
        int aligned = (requiredVertices + 4095) & ~4095;
        if (aligned < requiredVertices || aligned <= 0) {
            return requiredVertices;
        }
        return Math.min(aligned, MAX_CAPACITY_VERTICES);
    }

    private boolean allocateInitialVbo(int cap) {
        int genVbo = OpenGlHelper.glGenBuffers();
        if (genVbo <= 0) {
            return false;
        }
        boolean allocated = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, genVbo);
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) cap * VERTEX_STRIDE_BYTES, GL15.GL_STATIC_DRAW);
            allocated = true;
        } catch (RuntimeException | Error t) {
            GlStateCache.deleteBufferSafe(genVbo);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        if (!allocated) {
            GlStateCache.deleteBufferSafe(genVbo);
            return false;
        }
        vboId = genVbo;
        capacityVertices = cap;
        return true;
    }

    private boolean tryResizeVbo(int newCap, int previousHighWaterMark, boolean hasGL31) {
        int newVbo = OpenGlHelper.glGenBuffers();
        if (newVbo <= 0) {
            return false;
        }

        boolean copyBound = false;
        boolean arrayBufferBound = false;
        boolean succeeded = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
            arrayBufferBound = true;
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE_BYTES, GL15.GL_STATIC_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            arrayBufferBound = false;

            int validVertices = Math.max(0, Math.min(previousHighWaterMark, capacityVertices));
            long copyBytes = (long) validVertices * VERTEX_STRIDE_BYTES;
            if (copyBytes > 0L) {
                if (hasGL31) {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, vboId);
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
                    copyBound = true;
                    GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0L, 0L, copyBytes);
                } else {
                    int chunkCap = (int) Math.min(copyBytes, 4L * 1024L * 1024L);
                    ByteBuffer tmp = ByteBuffer.allocateDirect(chunkCap).order(ByteOrder.nativeOrder());
                    long offset = 0L;
                    while (offset < copyBytes) {
                        int step = (int) Math.min((long) chunkCap, copyBytes - offset);
                        tmp.position(0);
                        tmp.limit(step);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
                        arrayBufferBound = true;
                        GL15.glGetBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, offset, tmp);
                        tmp.position(0);
                        tmp.limit(step);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
                        GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, offset, tmp);
                        offset += step;
                    }
                }
            }
            succeeded = true;
        } catch (RuntimeException | Error t) {
            GlStateCache.deleteBufferSafe(newVbo);
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
            if (copyBound) {
                try {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (arrayBufferBound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }

        if (!succeeded) {
            GlStateCache.deleteBufferSafe(newVbo);
            return false;
        }

        int oldVbo = vboId;
        vboId = newVbo;
        capacityVertices = newCap;
        // Destruction différée 3 frames : zéro stall synchrone sur un VBO encore lu par le GPU
        ChunkRegionManager.scheduleBufferDelete(oldVbo);
        return true;
    }

    public void adoptRecycledBuffer(int recycledVboId, int recycledVaoId, int recycledCapVertices) {
        this.vboId = recycledVboId;
        this.vaoId = recycledVaoId;
        this.vaoFailed = false;
        this.capacityVertices = recycledCapVertices;
        this.emptySinceMs = 0L;
        this.batchSize = 0;
        invalidateIndirectCache();
        clearPendingCopies();
        allocator.reset();
    }

    public void ensureCapacity(int requiredVertices, int previousHighWaterMark, boolean hasGL31, boolean hasGL30Vao) {
        if (requiredVertices <= 0 || requiredVertices > MAX_CAPACITY_VERTICES) {
            return;
        }
        emptySinceMs = 0L;
        if (vboId <= 0) {
            int initCap;
            if (layerOrdinal == 0) {
                initCap = INITIAL_SOLID_VERTICES;
            } else if (layerOrdinal == 1) {
                initCap = INITIAL_CUTOUT_MIPPED_VERTICES;
            } else {
                initCap = INITIAL_ALPHA_VERTICES;
            }
            int cap = nextSafeCapacity(initCap, requiredVertices);
            if (!allocateInitialVbo(cap)) {
                int tightCap = alignTightCapacity(requiredVertices);
                if (tightCap >= cap || !allocateInitialVbo(tightCap)) {
                    return;
                }
            }
            if (hasGL30Vao && !vaoFailed) {
                rebuildHardwareVao();
            }
            return;
        }

        if (requiredVertices <= capacityVertices || capacityVertices >= MAX_CAPACITY_VERTICES) {
            if (hasGL30Vao && vaoId <= 0 && !vaoFailed) {
                rebuildHardwareVao();
            }
            return;
        }

        int newCap = nextSafeCapacity(capacityVertices, requiredVertices);
        if (!tryResizeVbo(newCap, previousHighWaterMark, hasGL31)) {
            int tightCap = alignTightCapacity(requiredVertices);
            if (tightCap >= newCap || tightCap <= capacityVertices || !tryResizeVbo(tightCap, previousHighWaterMark, hasGL31)) {
                return;
            }
        }
        if (hasGL30Vao && !vaoFailed) {
            rebuildHardwareVao();
        }
    }

    private void rebuildHardwareVao() {
        if (vboId <= 0) {
            return;
        }
        boolean boundVao = false;
        try {
            // Prépare l'EBO avant de lier le VAO afin de ne jamais polluer le VAO courant
            int eboId = indexedQuads
                    ? QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES)
                    : -1;
            if (indexedQuads && eboId <= 0) {
                vaoId = GlStateCache.deleteVaoSafe(vaoId);
                vaoFailed = true;
                return;
            }
            if (vaoId <= 0) {
                vaoId = GL30.glGenVertexArrays();
            }
            if (vaoId <= 0) {
                vaoFailed = true;
                return;
            }
            GlStateCache.bindVertexArray(vaoId);
            boundVao = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            if (indexedQuads) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            }

            ChunkRegionManager.enableBlockClientStates();
            ChunkRegionManager.setupBlockArrayPointers();
            GlStateCache.unbindVertexArray();
            boundVao = false;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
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
            vaoId = GlStateCache.deleteVaoSafe(vaoId);
            vaoFailed = true;
        }
    }

    public void addDrawCommand(int firstVertex, int vertexCount) {
        if (firstVertex < 0 || vertexCount <= 0) {
            return;
        }
        if (batchSize > 0) {
            int prev = batchSize - 1;
            long prevEnd = (long) batchFirst[prev] + (long) batchCount[prev];
            if (prevEnd == (long) firstVertex
                    && (long) batchCount[prev] + (long) vertexCount <= Integer.MAX_VALUE) {
                batchCount[prev] += vertexCount;
                return;
            }
        }
        if (batchSize == batchFirst.length) {
            int oldLen = batchFirst.length;
            if (oldLen >= MAX_BATCH_ARRAY_SIZE) {
                return;
            }
            int newLen = (oldLen >= (MAX_BATCH_ARRAY_SIZE >> 1)) ? MAX_BATCH_ARRAY_SIZE : (oldLen << 1);
            batchFirst = Arrays.copyOf(batchFirst, newLen);
            batchCount = Arrays.copyOf(batchCount, newLen);
        }
        batchFirst[batchSize] = firstVertex;
        batchCount[batchSize] = vertexCount;
        batchSize++;
    }

    public void markFreeCheck(long nowMs) {
        if (allocator.getLiveAllocations() == 0) {
            if (emptySinceMs == 0L) {
                emptySinceMs = nowMs;
            }
        } else {
            emptySinceMs = 0L;
        }
    }

    public void queuePendingCopy(long srcOffset, long dstOffset, int byteLen) {
        if (srcOffset < 0L || dstOffset < 0L || byteLen <= 0) {
            return;
        }
        if (pendingCopyCount == pendingCopySrc.length) {
            int oldLen = pendingCopySrc.length;
            if (oldLen >= MAX_BATCH_ARRAY_SIZE) {
                return;
            }
            int newLen = (oldLen >= (MAX_BATCH_ARRAY_SIZE >> 1)) ? MAX_BATCH_ARRAY_SIZE : (oldLen << 1);
            pendingCopySrc = Arrays.copyOf(pendingCopySrc, newLen);
            pendingCopyDst = Arrays.copyOf(pendingCopyDst, newLen);
            pendingCopyLen = Arrays.copyOf(pendingCopyLen, newLen);
        }
        pendingCopySrc[pendingCopyCount] = srcOffset;
        pendingCopyDst[pendingCopyCount] = dstOffset;
        pendingCopyLen[pendingCopyCount] = byteLen;
        pendingCopyCount++;
    }

    /**
     * Vérifie que les commandes indirectes déjà écrites dans la région stockée de l'anneau persistant
     * sont toujours valides (validation par époque de la région stockée — zéro invalidation globale au wrap).
     */
    public boolean isCachedIndirectBatchValid(PersistentRingBuffer ring) {
        int savedRegion = this.cachedIndirectRingRegion;
        return ring != null
                && ring.isPersistent()
                && this.cachedIndirectOffset >= 0L
                && this.cachedIndirectEmitted > 0
                && this.cachedIndirectRingBufId > 0
                && this.cachedIndirectRingBufId == ring.getBufferId()
                && this.cachedIndirectRingGen == ring.getGeneration()
                && savedRegion >= 0
                && this.cachedIndirectRingEpoch >= 0
                && this.cachedIndirectRingEpoch == ring.getRegionEpoch(savedRegion);
    }

    public boolean matchesCachedIndirectBatch(int n, PersistentRingBuffer ring) {
        if (!isCachedIndirectBatchValid(ring)
                || this.cachedBatchSize != n
                || this.cachedBatchFirst == null
                || this.cachedBatchCount == null
                || this.cachedBatchFirst.length < n
                || this.cachedBatchCount.length < n) {
            return false;
        }
        int[] f = this.batchFirst;
        int[] c = this.batchCount;
        int[] cf = this.cachedBatchFirst;
        int[] cc = this.cachedBatchCount;
        for (int i = 0; i < n; i++) {
            if (f[i] != cf[i] || c[i] != cc[i]) {
                return false;
            }
        }
        return true;
    }

    public boolean matchesCachedIndirectBatch(int n, int ringBufId, int ringGen, int ringRegion, int ringEpoch) {
        if (this.cachedIndirectOffset < 0L
                || this.cachedIndirectEmitted <= 0
                || this.cachedBatchSize != n
                || this.cachedIndirectRingBufId != ringBufId
                || this.cachedIndirectRingGen != ringGen
                || this.cachedIndirectRingRegion != ringRegion
                || this.cachedIndirectRingEpoch != ringEpoch
                || this.cachedBatchFirst == null
                || this.cachedBatchCount == null
                || this.cachedBatchFirst.length < n
                || this.cachedBatchCount.length < n) {
            return false;
        }
        int[] f = this.batchFirst;
        int[] c = this.batchCount;
        int[] cf = this.cachedBatchFirst;
        int[] cc = this.cachedBatchCount;
        for (int i = 0; i < n; i++) {
            if (f[i] != cf[i] || c[i] != cc[i]) {
                return false;
            }
        }
        return true;
    }

    public void storeCachedIndirectBatch(int n, long byteOffset, int emitted, int ringBufId, int ringGen, int ringRegion, int ringEpoch) {
        if (n <= 0 || byteOffset < 0L || emitted <= 0) {
            invalidateIndirectCache();
            return;
        }
        if (this.cachedBatchFirst == null || this.cachedBatchFirst.length < n) {
            int allocLen = Math.max(n, this.batchFirst.length);
            this.cachedBatchFirst = new int[allocLen];
            this.cachedBatchCount = new int[allocLen];
        }
        System.arraycopy(this.batchFirst, 0, this.cachedBatchFirst, 0, n);
        System.arraycopy(this.batchCount, 0, this.cachedBatchCount, 0, n);
        this.cachedBatchSize = n;
        this.cachedIndirectOffset = byteOffset;
        this.cachedIndirectEmitted = emitted;
        this.cachedIndirectRingBufId = ringBufId;
        this.cachedIndirectRingGen = ringGen;
        this.cachedIndirectRingRegion = ringRegion;
        this.cachedIndirectRingEpoch = ringEpoch;
    }

    public void invalidateIndirectCache() {
        this.cachedBatchFirst = null;
        this.cachedBatchCount = null;
        this.cachedBatchSize = 0;
        this.cachedIndirectOffset = -1L;
        this.cachedIndirectEmitted = 0;
        this.cachedIndirectRingBufId = -1;
        this.cachedIndirectRingGen = -1;
        this.cachedIndirectRingRegion = -1;
        this.cachedIndirectRingEpoch = -1;
    }

    public void clearPendingCopies() {
        pendingCopyCount = 0;
        pendingUploadQueued = false;
    }

    public void destroy() {
        clearPendingCopies();
        invalidateIndirectCache();
        vaoId = GlStateCache.deleteVaoSafe(vaoId);
        vaoFailed = false;
        vboId = GlStateCache.deleteBufferSafe(vboId);
        capacityVertices = 0;
        batchSize = 0;
        emptySinceMs = 0L;
        allocator.reset();
    }
}
