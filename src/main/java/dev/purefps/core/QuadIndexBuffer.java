package dev.purefps.core;

import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;

/**
 * Tampon d'indices GPU statique partagé (GL_ELEMENT_ARRAY_BUFFER) convertissant les GL_QUADS
 * en GL_TRIANGLES matériels natifs ({0,1,2, 2,3,0, ...}) :
 * - Élimine l'émulation logicielle des quads dans le pilote OpenGL (nvoglv64 / amdvlk / igxelpicd).
 * - Utilise GL_UNSIGNED_SHORT (2 octets/indice, bande passante divisée par 2) jusqu'à 65 536 sommets,
 *   et bascule automatiquement sur GL_UNSIGNED_INT au-delà.
 */
public final class QuadIndexBuffer {

    public static final int MAX_USHORT_VERTICES = 65536;
    public static final int MAX_USHORT_QUADS = MAX_USHORT_VERTICES >> 2;
    public static final int MAX_UINT_QUADS = Integer.MAX_VALUE / 24;
    public static final int MAX_UINT_VERTICES = MAX_UINT_QUADS << 2;

    private static volatile int gl15State = 0; // 0 = inconnu, 1 = supporté, -1 = non supporté
    private static int ushortEboId = -1;
    private static int uintEboId = -1;
    private static int uintQuadCapacity = 0;

    private QuadIndexBuffer() {
    }

    public static boolean isSupported() {
        if (gl15State == 0) {
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                gl15State = (caps != null && caps.OpenGL15) ? 1 : -1;
            } catch (Exception | LinkageError t) {
                gl15State = -1;
            }
        }
        return gl15State == 1;
    }

    public static int quadVertexCountToIndexCount(int vertexCount) {
        if (vertexCount <= 0) {
            return 0;
        }
        int quads = vertexCount >>> 2;
        if (quads > Integer.MAX_VALUE / 6) {
            return Integer.MAX_VALUE - (Integer.MAX_VALUE % 6);
        }
        return quads * 6;
    }

    public static void fillUshortIndices(ShortBuffer dst, int quadCount) {
        if (dst == null) {
            return;
        }
        dst.clear();
        if (quadCount <= 0) {
            dst.flip();
            return;
        }
        int maxByCap = dst.capacity() / 6;
        int clamped = Math.min(Math.min(quadCount, MAX_USHORT_QUADS), maxByCap);
        for (int q = 0; q < clamped; q++) {
            int base = q << 2;
            dst.put((short) base);
            dst.put((short) (base + 1));
            dst.put((short) (base + 2));
            dst.put((short) (base + 2));
            dst.put((short) (base + 3));
            dst.put((short) base);
        }
        dst.flip();
    }

    public static void fillUintIndices(IntBuffer dst, int quadCount) {
        if (dst == null) {
            return;
        }
        dst.clear();
        if (quadCount <= 0) {
            dst.flip();
            return;
        }
        int maxByCap = dst.capacity() / 6;
        int clamped = Math.min(Math.min(quadCount, MAX_UINT_QUADS), maxByCap);
        for (int q = 0; q < clamped; q++) {
            int base = q << 2;
            dst.put(base);
            dst.put(base + 1);
            dst.put(base + 2);
            dst.put(base + 2);
            dst.put(base + 3);
            dst.put(base);
        }
        dst.flip();
    }

    /**
     * Prépare l'EBO sur le contexte GL (à appeler lorsque VAO == 0 afin de ne pas polluer un VAO actif)
     * et retourne l'identifiant du buffer GL_ELEMENT_ARRAY_BUFFER adapté à vertexCount.
     */
    public static int ensureIndexBufferReady(int vertexCount) {
        if (vertexCount <= 0 || !isSupported()) {
            return -1;
        }
        if (vertexCount <= MAX_USHORT_VERTICES) {
            if (ushortEboId <= 0) {
                GlStateCache.unbindVertexArray();
                int id = GL15.glGenBuffers();
                if (id <= 0) {
                    return -1;
                }
                boolean bound = false;
                try {
                    ByteBuffer raw = ByteBuffer.allocateDirect(MAX_USHORT_QUADS * 6 * 2).order(ByteOrder.nativeOrder());
                    ShortBuffer sb = raw.asShortBuffer();
                    fillUshortIndices(sb, MAX_USHORT_QUADS);
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, id);
                    bound = true;
                    GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, sb, GL15.GL_STATIC_DRAW);
                    ushortEboId = id;
                } catch (RuntimeException | Error t) {
                    GlStateCache.deleteBufferSafe(id);
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                    return -1;
                } finally {
                    if (bound) {
                        try {
                            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                        } catch (Exception | LinkageError ignored) {
                        }
                    }
                }
            }
            return ushortEboId;
        }

        int neededQuads = ((vertexCount - 1) >>> 2) + 1;
        if (neededQuads <= 0 || neededQuads > MAX_UINT_QUADS) {
            return -1;
        }
        if (uintEboId <= 0 || uintQuadCapacity < neededQuads) {
            GlStateCache.unbindVertexArray();
            int targetId = uintEboId;
            boolean newlyAllocated = false;
            if (targetId <= 0) {
                targetId = GL15.glGenBuffers();
                if (targetId <= 0) {
                    return -1;
                }
                newlyAllocated = true;
            }

            long doubled = (long) Integer.highestOneBit(Math.max(1, neededQuads - 1)) << 1;
            int newCap = (int) Math.min(Math.max(32768L, doubled), (long) MAX_UINT_QUADS);
            if (newCap < neededQuads) {
                newCap = neededQuads;
            }
            long byteSizeLong = (long) newCap * 24L;
            if (byteSizeLong <= 0L || byteSizeLong > Integer.MAX_VALUE) {
                if (newlyAllocated) {
                    GlStateCache.deleteBufferSafe(targetId);
                }
                return -1;
            }

            boolean bound = false;
            try {
                ByteBuffer raw = ByteBuffer.allocateDirect((int) byteSizeLong).order(ByteOrder.nativeOrder());
                IntBuffer ib = raw.asIntBuffer();
                fillUintIndices(ib, newCap);
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, targetId);
                bound = true;
                GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, ib, GL15.GL_STATIC_DRAW);
                uintEboId = targetId;
                uintQuadCapacity = newCap;
            } catch (RuntimeException | Error t) {
                if (newlyAllocated) {
                    GlStateCache.deleteBufferSafe(targetId);
                }
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return -1;
            } finally {
                if (bound) {
                    try {
                        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
        }
        return uintEboId;
    }

    public static int resolveIndexType(int vertexCount) {
        return vertexCount <= MAX_USHORT_VERTICES ? GL11.GL_UNSIGNED_SHORT : GL11.GL_UNSIGNED_INT;
    }

    /**
     * Libère l'EBO 32-bit de grande taille (utilisé uniquement pour des chunks > 65 536 sommets)
     * sans toucher à l'EBO 16-bit partagé par les menus / FastFontBatcher.
     */
    public static void releaseLargeIndexBuffer() {
        uintEboId = GlStateCache.deleteBufferSafe(uintEboId);
        uintQuadCapacity = 0;
    }

    public static void destroy() {
        ushortEboId = GlStateCache.deleteBufferSafe(ushortEboId);
        releaseLargeIndexBuffer();
        gl15State = 0;
    }

    public static void cleanup() {
        destroy();
    }
}
