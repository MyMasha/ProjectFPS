package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * VBO + VAO GL30 statique pré-baké pour les crânes vanilla (ModelSkeletonHead 64x32 et ModelHumanoidHead 64x64) :
 * - Layout 32B identique à EntityModelBatcher : XYZ (12B) + UV (8B) + Normal 3F (12B), échelle 0.0625F pré-bakée.
 * - Utilise l'EBO partagé QuadIndexBuffer (indices GL_UNSIGNED_SHORT {0,1,2, 2,3,0, ...}), sans GL32 requis :
 *   * Tranche 0 (SKELETON_64x32) : 24 sommets (6 quads), offset 0, 36 indices à offset 0L.
 *   * Tranche 1 (HUMANOID_64x64) : 48 sommets (12 quads = tête + overlay hat +0.25F), offset 24, 72 indices à offset 72L.
 * - Zéro transformation sommet CPU et zéro upload ring-buffer par crâne.
 */
public final class StaticSkullVbo {

    public static final int VERTEX_STRIDE = EntityModelBatcher.VERTEX_STRIDE; // 32 bytes
    public static final int SKELETON_VERTS = 24;
    public static final int HUMANOID_VERTS = 48;
    public static final int TOTAL_VERTS = SKELETON_VERTS + HUMANOID_VERTS; // 72

    private static final int SKELETON_INDEX_COUNT = 36; // 6 quads * 6 indices
    private static final long SKELETON_INDEX_BYTE_OFFSET = 0L;
    private static final int HUMANOID_INDEX_COUNT = 72; // 12 quads * 6 indices
    private static final long HUMANOID_INDEX_BYTE_OFFSET = (long) SKELETON_INDEX_COUNT * 2L; // 72L

    private static final float MODEL_SCALE = 0.0625F;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean glFailed = false;

    private static int vboId = -1;
    private static int vaoId = -1;
    private static int boundEboId = -1;

    private StaticSkullVbo() {
    }

    public static int getVertexCountForTest(boolean humanoidHead) {
        return humanoidHead ? HUMANOID_VERTS : SKELETON_VERTS;
    }

    /**
     * Construit la géométrie statique (72 sommets × 32B = 2304B) en mémoire directe.
     * Exposé pour les vérifications unitaires hors contexte OpenGL.
     */
    public static ByteBuffer buildGeometryForTest() {
        ByteBuffer buf = ByteBuffer.allocateDirect(TOTAL_VERTS * VERTEX_STRIDE).order(ByteOrder.nativeOrder());
        int off = 0;
        // Tranche 0 : ModelSkeletonHead(0, 0, 64, 32) -> box(-4, -8, -4, 8, 8, 8, 0.0F)
        off = emitModelBox(buf, off, 0, 0, 64.0F, 32.0F, -4.0F, -8.0F, -4.0F, 8, 8, 8, 0.0F);
        // Tranche 1 : ModelHumanoidHead() -> base(0, 0, 64, 64, 0.0F) + hat(32, 0, 64, 64, 0.25F)
        off = emitModelBox(buf, off, 0, 0, 64.0F, 64.0F, -4.0F, -8.0F, -4.0F, 8, 8, 8, 0.0F);
        off = emitModelBox(buf, off, 32, 0, 64.0F, 64.0F, -4.0F, -8.0F, -4.0F, 8, 8, 8, 0.25F);
        buf.position(0);
        buf.limit(off);
        return buf;
    }

    private static int emitModelBox(
            ByteBuffer buf, int off,
            int texOffX, int texOffY, float texW, float texH,
            float x, float y, float z, int dx, int dy, int dz, float delta
    ) {
        float x1 = (x - delta) * MODEL_SCALE;
        float y1 = (y - delta) * MODEL_SCALE;
        float z1 = (z - delta) * MODEL_SCALE;
        float x2 = (x + dx + delta) * MODEL_SCALE;
        float y2 = (y + dy + delta) * MODEL_SCALE;
        float z2 = (z + dz + delta) * MODEL_SCALE;

        // 8 sommets identiques à vanilla ModelBox (mirror = false)
        // v0=(x1,y1,z1), v1=(x2,y1,z1), v2=(x2,y2,z1), v3=(x1,y2,z1)
        // v4=(x1,y1,z2), v5=(x2,y1,z2), v6=(x2,y2,z2), v7=(x1,y2,z2)

        // Quad 0 (+X) : [v5, v1, v2, v6], UV (u+dz+dx, v+dz, u+dz+dx+dz, v+dz+dy)
        off = putQuad(buf, off,
                x2, y1, z2, x2, y1, z1, x2, y2, z1, x2, y2, z2,
                texOffX + dz + dx, texOffY + dz, texOffX + dz + dx + dz, texOffY + dz + dy, texW, texH,
                1.0F, 0.0F, 0.0F);
        // Quad 1 (-X) : [v0, v4, v7, v3], UV (u, v+dz, u+dz, v+dz+dy)
        off = putQuad(buf, off,
                x1, y1, z1, x1, y1, z2, x1, y2, z2, x1, y2, z1,
                texOffX, texOffY + dz, texOffX + dz, texOffY + dz + dy, texW, texH,
                -1.0F, 0.0F, 0.0F);
        // Quad 2 (-Y / top) : [v5, v4, v0, v1], UV (u+dz, v, u+dz+dx, v+dz)
        off = putQuad(buf, off,
                x2, y1, z2, x1, y1, z2, x1, y1, z1, x2, y1, z1,
                texOffX + dz, texOffY, texOffX + dz + dx, texOffY + dz, texW, texH,
                0.0F, -1.0F, 0.0F);
        // Quad 3 (+Y / bottom) : [v2, v3, v7, v6], UV (u+dz+dx, v+dz, u+dz+dx+dx, v) — v1 > v2 exact vanilla
        off = putQuad(buf, off,
                x2, y2, z1, x1, y2, z1, x1, y2, z2, x2, y2, z2,
                texOffX + dz + dx, texOffY + dz, texOffX + dz + dx + dx, texOffY, texW, texH,
                0.0F, 1.0F, 0.0F);
        // Quad 4 (-Z / front) : [v1, v0, v3, v2], UV (u+dz, v+dz, u+dz+dx, v+dz+dy)
        off = putQuad(buf, off,
                x2, y1, z1, x1, y1, z1, x1, y2, z1, x2, y2, z1,
                texOffX + dz, texOffY + dz, texOffX + dz + dx, texOffY + dz + dy, texW, texH,
                0.0F, 0.0F, -1.0F);
        // Quad 5 (+Z / back) : [v4, v5, v6, v7], UV (u+dz+dx+dz, v+dz, u+dz+dx+dz+dx, v+dz+dy)
        off = putQuad(buf, off,
                x1, y1, z2, x2, y1, z2, x2, y2, z2, x1, y2, z2,
                texOffX + dz + dx + dz, texOffY + dz, texOffX + dz + dx + dz + dx, texOffY + dz + dy, texW, texH,
                0.0F, 0.0F, 1.0F);
        return off;
    }

    private static int putQuad(
            ByteBuffer buf, int off,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            int u1Px, int v1Px, int u2Px, int v2Px, float texW, float texH,
            float nx, float ny, float nz
    ) {
        float u1 = u1Px / texW;
        float v1 = v1Px / texH;
        float u2 = u2Px / texW;
        float v2 = v2Px / texH;
        // Identique à TexturedQuad(verts, u1, v1, u2, v2, tw, th) :
        // [0] -> (u2, v1), [1] -> (u1, v1), [2] -> (u1, v2), [3] -> (u2, v2)
        putVert(buf, off, x0, y0, z0, u2, v1, nx, ny, nz);
        putVert(buf, off + 32, x1, y1, z1, u1, v1, nx, ny, nz);
        putVert(buf, off + 64, x2, y2, z2, u1, v2, nx, ny, nz);
        putVert(buf, off + 96, x3, y3, z3, u2, v2, nx, ny, nz);
        return off + 128;
    }

    private static void putVert(
            ByteBuffer buf, int off,
            float x, float y, float z,
            float u, float v,
            float nx, float ny, float nz
    ) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putFloat(off + 12, u);
        buf.putFloat(off + 16, v);
        buf.putFloat(off + 20, nx);
        buf.putFloat(off + 24, ny);
        buf.putFloat(off + 28, nz);
    }

    private static boolean checkCaps() {
        if (glFailed) {
            return false;
        }
        if (!capsChecked) {
            capsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                vboSupported = caps != null && caps.OpenGL15 && QuadIndexBuffer.isSupported();
                vaoSupported = caps != null && caps.OpenGL30;
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
            }
        }
        return vboSupported;
    }

    private static int ensureInitialized() {
        if (!checkCaps()) {
            return -1;
        }
        // Prépare l'EBO hors VAO pour éviter toute pollution d'un VAO actif
        GlStateCache.unbindVertexArray();
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(TOTAL_VERTS);
        if (eboId <= 0) {
            vboSupported = false;
            return -1;
        }

        if (vboId <= 0) {
            int newVbo = GL15.glGenBuffers();
            if (newVbo <= 0) {
                glFailed = true;
                return -1;
            }
            try {
                ByteBuffer data = buildGeometryForTest();
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, data, GL15.GL_STATIC_DRAW);
                vboId = newVbo;
            } catch (RuntimeException | Error t) {
                GlStateCache.deleteBufferSafe(newVbo);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                glFailed = true;
                return -1;
            } finally {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }

        if (vaoSupported && (vaoId <= 0 || boundEboId != eboId)) {
            if (vaoId > 0) {
                GlStateCache.onVaoDeleted(vaoId);
                vaoId = GlStateCache.deleteVaoSafe(vaoId);
                boundEboId = -1;
            }
            int newVao = 0;
            boolean vaoBound = false;
            try {
                newVao = GL30.glGenVertexArrays();
                if (newVao > 0) {
                    GlStateCache.bindVertexArray(newVao);
                    vaoBound = true;
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                    GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                    GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
                    GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
                    GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
                    GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
                    GlStateCache.unbindVertexArray();
                    vaoBound = false;
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    vaoId = newVao;
                    boundEboId = eboId;
                } else {
                    vaoSupported = false;
                }
            } catch (RuntimeException | Error t) {
                if (vaoBound) {
                    try {
                        GlStateCache.unbindVertexArray();
                    } catch (Exception | LinkageError ignored) {
                    }
                }
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
                if (newVao > 0) {
                    GlStateCache.onVaoDeleted(newVao);
                    GlStateCache.deleteVaoSafe(newVao);
                }
                vaoSupported = false;
                boundEboId = -1;
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
            }
        }
        return eboId;
    }

    /**
     * Dessine la tranche statique correspondant au type de crâne vanilla avec rotation Y en degrés.
     * Retourne false si désactivé, en cours de capture batcher, ou si le VBO n'est pas disponible.
     */
    public static boolean tryDrawStaticSkull(boolean humanoidHead, float rotationIn) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastSkullRendering
                || glFailed || EntityModelBatcher.isBatching() || !Float.isFinite(rotationIn)) {
            return false;
        }
        int eboId = ensureInitialized();
        if (eboId <= 0 || vboId <= 0) {
            return false;
        }

        int indexCount = humanoidHead ? HUMANOID_INDEX_COUNT : SKELETON_INDEX_COUNT;
        long indexByteOffset = humanoidHead ? HUMANOID_INDEX_BYTE_OFFSET : SKELETON_INDEX_BYTE_OFFSET;
        boolean hasRotation = rotationIn != 0.0F;

        if (hasRotation) {
            GlStateManager.pushMatrix();
            GlStateManager.rotate(rotationIn, 0.0F, 1.0F, 0.0F);
        }
        try {
            if (vaoSupported && vaoId > 0) {
                GlStateCache.bindVertexArray(vaoId);
                try {
                    GL11.glDrawElements(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, indexByteOffset);
                } finally {
                    GlStateCache.unbindVertexArray();
                }
            } else {
                drawNonVao(eboId, indexCount, indexByteOffset);
            }
            return true;
        } finally {
            if (hasRotation) {
                GlStateManager.popMatrix();
            }
        }
    }

    private static void drawNonVao(int eboId, int indexCount, long indexByteOffset) {
        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        boolean eboBound = false;
        boolean clientEnabled = false;
        try {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            eboBound = true;
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
            clientEnabled = true;
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
            GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
            GL11.glDrawElements(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, indexByteOffset);
        } finally {
            if (clientEnabled) {
                GL11.glDisableClientState(GL11.GL_NORMAL_ARRAY);
                GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
            if (eboBound) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    public static void cleanup() {
        if (vaoId > 0) {
            GlStateCache.onVaoDeleted(vaoId);
            vaoId = GlStateCache.deleteVaoSafe(vaoId);
        }
        vboId = GlStateCache.deleteBufferSafe(vboId);
        boundEboId = -1;
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        glFailed = false;
    }
}
