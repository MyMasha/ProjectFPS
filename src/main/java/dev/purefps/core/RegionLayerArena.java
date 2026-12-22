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
 * d'une région 256x256 blocs :
 * - Tier-1 (OpenGL 4.3 / ARB_multi_draw_indirect) : stocke 4 sommets/quad (-33 % VRAM / bande passante / VS)
 *   et lie l'EBO 16-bit partagé (QuadIndexBuffer) directement dans le VAO GL30 pour glMultiDrawElementsIndirect.
 * - Tier-2 (OpenGL 1.4-4.2) : stocke 6 sommets/quad (GL_TRIANGLES) pour GL14.glMultiDrawArrays.
 * - Suit emptySinceMs pour détruire automatiquement les arènes vides après 5 s (zéro fuite VRAM).
 */
public final class RegionLayerArena {

    public static final int VERTEX_STRIDE_BYTES = 28;
    private static final int INITIAL_SOLID_VERTICES = 262144;     // ~7 Mo (évite 5-6 resizes au chargement)
    private static final int INITIAL_ALPHA_VERTICES = 32768;      // ~896 Ko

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

    private static int nextSafeCapacity(int currentCap, int requiredVertices) {
        if (requiredVertices <= 0) {
            return currentCap;
        }
        int target = Math.min(requiredVertices, MAX_CAPACITY_VERTICES);
        int cap = Math.max(1, currentCap);
        while (cap < target) {
            if (cap >= (MAX_CAPACITY_VERTICES >> 1)) {
                return MAX_CAPACITY_VERTICES;
            }
            cap <<= 1;
        }
        return cap;
    }

    public void ensureCapacity(int requiredVertices, int previousHighWaterMark, boolean hasGL31, boolean hasGL30Vao) {
        if (requiredVertices <= 0 || requiredVertices > MAX_CAPACITY_VERTICES) {
            return;
        }
        emptySinceMs = 0L;
        if (vboId <= 0) {
            int initCap = (layerOrdinal <= 1) ? INITIAL_SOLID_VERTICES : INITIAL_ALPHA_VERTICES;
            int cap = nextSafeCapacity(initCap, requiredVertices);
            int genVbo = OpenGlHelper.glGenBuffers();
            if (genVbo <= 0) {
                return;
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
                return;
            } finally {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            if (!allocated) {
                GlStateCache.deleteBufferSafe(genVbo);
                return;
            }
            vboId = genVbo;
            capacityVertices = cap;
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
        int newVbo = OpenGlHelper.glGenBuffers();
        if (newVbo <= 0) {
            return;
        }

        boolean copyBound = false;
        boolean succeeded = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE_BYTES, GL15.GL_STATIC_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);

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
            return;
        } finally {
            if (copyBound) {
                try {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
        }

        if (!succeeded) {
            GlStateCache.deleteBufferSafe(newVbo);
            return;
        }

        int oldVbo = vboId;
        vboId = newVbo;
        capacityVertices = newCap;
        GlStateCache.deleteBufferSafe(oldVbo);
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
            GL30.glBindVertexArray(vaoId);
            boundVao = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            if (indexedQuads) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            }

            ChunkRegionManager.enableBlockClientStates();
            ChunkRegionManager.setupBlockArrayPointers();
            GL30.glBindVertexArray(0);
            boundVao = false;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        } catch (Exception | LinkageError ignored) {
            try {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            } catch (Exception | LinkageError ignored2) {
            }
            if (boundVao) {
                try {
                    GL30.glBindVertexArray(0);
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

    public void destroy() {
        vaoId = GlStateCache.deleteVaoSafe(vaoId);
        vaoFailed = false;
        vboId = GlStateCache.deleteBufferSafe(vboId);
        capacityVertices = 0;
        batchSize = 0;
        emptySinceMs = 0L;
        allocator.reset();
    }
}
