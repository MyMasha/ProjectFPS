package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.particle.EntityCloudFX;
import net.minecraft.client.particle.EntityCrit2FX;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.particle.EntityFirework;
import net.minecraft.client.particle.EntityFlameFX;
import net.minecraft.client.particle.EntityHeartFX;
import net.minecraft.client.particle.EntityLavaFX;
import net.minecraft.client.particle.EntityNoteFX;
import net.minecraft.client.particle.EntityPortalFX;
import net.minecraft.client.particle.EntityReddustFX;
import net.minecraft.client.particle.EntitySmokeFX;
import net.minecraft.client.particle.EntitySnowShovelFX;
import net.minecraft.client.particle.EntitySpellParticleFX;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.entity.Entity;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Batcher direct zéro-overhead pour les particules standard ({@link EntityFX}) :
 * - Format sommet 28 octets strictement identique à {@code PARTICLE_POSITION_TEX_COLOR_LMAP} :
 *   XYZ (12o) + UV tex0 (8o) + RGBA4UB (4o) + Lightmap 2S (4o : blockLight puis skyLight).
 * - Élimine les 20 appels virtuels {@code WorldRenderer} par particule et la double copie
 *   {@code WorldRenderer.byteBuffer -> ImmediateVboUploader}.
 * - Utilise un {@link PersistentRingBuffer} triple-bufférisé + VAO GL30 + {@code QuadIndexBuffer} uint16
 *   ({@code glDrawElementsBaseVertex}), avec repli propre non-VAO pour OpenGL 2.1–3.1 et compatibilité Vulkan Zink.
 * - Garantit {@link GlStateCache#unbindVertexArray()} en {@code finally} sur chaque draw VAO (Invariant 3).
 */
public final class ParticleBatcher {

    public static final int VERTEX_STRIDE = 28;
    private static final int VERTS_PER_QUAD = 4;
    private static final int QUAD_BYTES = VERTEX_STRIDE * VERTS_PER_QUAD; // 112 B
    private static final int MAX_BATCH_VERTS = 16384; // 4096 particules/flush (458 Ko scratch CPU)
    private static final int RING_CAPACITY_VERTS = 32768; // 917 Ko/région x 3 régions persistantes
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE;

    private static final boolean IS_LITTLE_ENDIAN = (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);

    // Cache 2-way 64 entrées (32 paires alignées) indiquant si une sous-classe EntityFX passe par EntityFX.renderParticle
    private static final int CLASS_CACHE_SIZE = 64;
    private static final int CLASS_CACHE_MASK = CLASS_CACHE_SIZE - 1;
    private static final Class<?>[] CLASS_CACHE_KEYS = new Class<?>[CLASS_CACHE_SIZE];
    private static final byte[] CLASS_CACHE_VALS = new byte[CLASS_CACHE_SIZE]; // 1 = direct, -1 = fallback WorldRenderer

    private static final ByteBuffer CPU_BUF = ByteBuffer.allocateDirect(MAX_BATCH_VERTS * VERTEX_STRIDE)
            .order(ByteOrder.nativeOrder());
    private static int queuedVerts = 0;
    private static int writeByteOffset = 0;
    private static boolean capturing = false;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean gl32Supported = false;
    private static boolean glFailed = false;

    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERTEX_STRIDE);
    private static int ringVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;

    private ParticleBatcher() {
    }

    public static boolean isSupported() {
        if (!PureFPSConfig.enabled || glFailed) {
            return false;
        }
        if (!capsChecked) {
            capsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                vboSupported = caps != null && caps.OpenGL15 && QuadIndexBuffer.isSupported();
                vaoSupported = caps != null && caps.OpenGL30;
                gl32Supported = caps != null && caps.OpenGL32;
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
                gl32Supported = false;
            }
        }
        return vboSupported;
    }

    public static boolean isCapturing() {
        return capturing;
    }

    public static void setCapturing(boolean active) {
        capturing = active;
    }

    public static boolean hasPending() {
        return queuedVerts > 0;
    }

    /**
     * Détermine en O(1) (sans nom de méthode en dur -> 100 % compatible SRG/obfusqué) si cette instance
     * {@link EntityFX} délègue le dessin de son quad à {@code EntityFX.renderParticle}.
     */
    public static boolean canCaptureDirect(EntityFX fx) {
        if (fx == null) {
            return false;
        }
        Class<?> cls = fx.getClass();
        if (cls == EntityFX.class) {
            return true;
        }
        int h = System.identityHashCode(cls);
        int s0 = ((h ^ (h >>> 7)) & CLASS_CACHE_MASK) & ~1;
        if (CLASS_CACHE_KEYS[s0] == cls) {
            return CLASS_CACHE_VALS[s0] > 0;
        }
        int s1 = s0 | 1;
        if (CLASS_CACHE_KEYS[s1] == cls) {
            return CLASS_CACHE_VALS[s1] > 0;
        }

        boolean direct = classifyParticleClass(cls);
        Class<?> prev0 = CLASS_CACHE_KEYS[s0];
        if (prev0 != null && prev0 != cls) {
            CLASS_CACHE_KEYS[s1] = prev0;
            CLASS_CACHE_VALS[s1] = CLASS_CACHE_VALS[s0];
        }
        CLASS_CACHE_KEYS[s0] = cls;
        CLASS_CACHE_VALS[s0] = direct ? (byte) 1 : (byte) -1;
        return direct;
    }

    private static boolean classifyParticleClass(Class<?> cls) {
        // Sous-classes vanilla vérifiées par bytecode qui ajustent particleScale/Alpha puis appellent super.renderParticle()
        if (cls == EntitySmokeFX.class
                || cls == EntityReddustFX.class
                || cls == EntityFlameFX.class
                || cls == EntityCrit2FX.class
                || cls == EntityCloudFX.class
                || cls == EntitySpellParticleFX.class
                || cls == EntityPortalFX.class
                || cls == EntityHeartFX.class
                || cls == EntitySnowShovelFX.class
                || cls == EntityNoteFX.class
                || cls == EntityLavaFX.class
                || cls == EntityFirework.SparkFX.class) {
            return true;
        }
        // Pour toute autre sous-classe (vanilla ou moddée), vérifie par signature de paramètres (indépendant SRG)
        // qu'aucune classe fille n'a surchargé renderParticle(WorldRenderer, Entity, f, f, f, f, f, f).
        try {
            for (Class<?> cur = cls; cur != null && cur != EntityFX.class; cur = cur.getSuperclass()) {
                Method[] methods = cur.getDeclaredMethods();
                for (int i = 0; i < methods.length; i++) {
                    Method m = methods[i];
                    if (m.getReturnType() != void.class) {
                        continue;
                    }
                    Class<?>[] params = m.getParameterTypes();
                    if (params.length == 8
                            && params[0] == WorldRenderer.class
                            && params[1] == Entity.class
                            && params[2] == float.class
                            && params[3] == float.class
                            && params[4] == float.class
                            && params[5] == float.class
                            && params[6] == float.class
                            && params[7] == float.class) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Émet directement un quad de particule (4 sommets × 28 octets) dans le scratch CPU.
     * Flushe automatiquement si le tampon de 4 096 particules est plein.
     */
    public static void appendQuad(
            float cx, float cy, float cz,
            float halfSize,
            float rotX, float rotXZ, float rotZ, float rotYZ, float rotXY,
            float u0, float v0, float u1, float v1,
            float r, float g, float b, float a,
            int combinedLight
    ) {
        if (queuedVerts + VERTS_PER_QUAD > MAX_BATCH_VERTS) {
            flush();
        }
        int off = writeByteOffset;
        ByteBuffer buf = CPU_BUF;
        if (off < 0 || off + QUAD_BYTES > buf.capacity()) {
            return;
        }
        if (queuedVerts == 0 || buf.limit() < off + QUAD_BYTES) {
            buf.clear();
        }

        float rx = rotX * halfSize;
        float rxz = rotXZ * halfSize;
        float rz = rotZ * halfSize;
        float ryz = rotYZ * halfSize;
        float rxy = rotXY * halfSize;

        int rgba = packRgba(r, g, b, a);
        short blockLight = (short) (combinedLight & 0xFFFF);
        short skyLight = (short) ((combinedLight >>> 16) & 0xFFFF);

        // Ordre exact des 4 sommets de EntityFX.renderParticle (correspond à QuadIndexBuffer {0,1,2, 2,3,0})
        putVert(buf, off,      cx - rx - ryz, cy - rxz, cz - rz - rxy, u1, v1, rgba, blockLight, skyLight);
        putVert(buf, off + 28, cx - rx + ryz, cy + rxz, cz - rz + rxy, u1, v0, rgba, blockLight, skyLight);
        putVert(buf, off + 56, cx + rx + ryz, cy + rxz, cz + rz + rxy, u0, v0, rgba, blockLight, skyLight);
        putVert(buf, off + 84, cx + rx - ryz, cy - rxz, cz + rz - rxy, u0, v1, rgba, blockLight, skyLight);

        writeByteOffset = off + QUAD_BYTES;
        queuedVerts += VERTS_PER_QUAD;
    }

    private static void putVert(
            ByteBuffer buf, int off,
            float x, float y, float z,
            float u, float v,
            int rgba,
            short blockLight, short skyLight
    ) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putFloat(off + 12, u);
        buf.putFloat(off + 16, v);
        buf.putInt(off + 20, rgba);
        buf.putShort(off + 24, blockLight);
        buf.putShort(off + 26, skyLight);
    }

    private static int packRgba(float r, float g, float b, float a) {
        int ir = PureFPSMath.clampByte((int) (r * 255.0F));
        int ig = PureFPSMath.clampByte((int) (g * 255.0F));
        int ib = PureFPSMath.clampByte((int) (b * 255.0F));
        int ia = PureFPSMath.clampByte((int) (a * 255.0F));
        return IS_LITTLE_ENDIAN
                ? ((ia << 24) | (ib << 16) | (ig << 8) | ir)
                : ((ir << 24) | (ig << 16) | (ib << 8) | ia);
    }

    private static void enableClientPointers(long baseOffsetBytes) {
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseOffsetBytes);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseOffsetBytes + 12L);

        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE, baseOffsetBytes + 20L);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glTexCoordPointer(2, GL11.GL_SHORT, VERTEX_STRIDE, baseOffsetBytes + 24L);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
    }

    private static void disableClientPointers() {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.lightmapTexUnit);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);

        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
    }

    private static boolean syncRingVao(int vboId, int generation, int eboId) {
        if (!vaoSupported || !gl32Supported || vboId <= 0 || eboId <= 0) {
            return false;
        }
        if (ringVaoId > 0 && vaoRingGeneration == generation && vaoEboId == eboId) {
            return true;
        }
        boolean vaoBound = false;
        boolean arrayBound = false;
        try {
            if (ringVaoId <= 0) {
                ringVaoId = GL30.glGenVertexArrays();
                if (ringVaoId <= 0) {
                    return false;
                }
            }
            GlStateCache.bindVertexArray(ringVaoId);
            vaoBound = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            arrayBound = true;
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            enableClientPointers(0L);
            vaoRingGeneration = generation;
            vaoEboId = eboId;
            return true;
        } catch (RuntimeException | Error t) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
                vaoBound = false;
            }
            GlStateCache.onVaoDeleted(ringVaoId);
            ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
            vaoRingGeneration = -1;
            vaoEboId = -1;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
            try {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            } catch (Exception | LinkageError ignored) {
            }
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (arrayBound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
    }

    public static void flush() {
        int count = queuedVerts & ~3;
        int byteLen = count * VERTEX_STRIDE;
        queuedVerts = 0;
        writeByteOffset = 0;
        if (count <= 0) {
            CPU_BUF.clear();
            return;
        }
        if (!isSupported()) {
            CPU_BUF.clear();
            return;
        }

        CPU_BUF.position(0);
        CPU_BUF.limit(byteLen);
        try {
            int eboId = (vaoEboId > 0 && count <= MAX_BATCH_VERTS)
                    ? vaoEboId
                    : QuadIndexBuffer.ensureIndexBufferReady(Math.min(Math.max(count, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES));
            if (eboId <= 0) {
                return;
            }
            boolean wantVao = vaoSupported && gl32Supported;
            boolean keepBound = !wantVao;
            long byteOff = RING.upload(CPU_BUF, byteLen, keepBound);
            if (byteOff < 0L) {
                if (RING.isFailed()) {
                    glFailed = true;
                }
                return;
            }
            int firstVert = (int) (byteOff / VERTEX_STRIDE);

            if (wantVao && syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId)) {
                GlStateCache.bindVertexArray(ringVaoId);
                try {
                    drawBaseVertexSlices(firstVert, count);
                } finally {
                    GlStateCache.unbindVertexArray();
                    GlStateManager.resetColor();
                }
            } else {
                drawNonVao(RING.getBufferId(), eboId, firstVert, count, keepBound);
            }
        } finally {
            CPU_BUF.clear();
        }
    }

    private static void drawBaseVertexSlices(int firstVert, int vertexCount) {
        int remaining = vertexCount;
        int baseVert = firstVert;
        while (remaining >= 4) {
            int sliceVerts = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                    ? QuadIndexBuffer.MAX_USHORT_VERTICES
                    : remaining;
            int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(sliceVerts);
            if (idxCount > 0) {
                GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
            }
            baseVert += sliceVerts;
            remaining -= sliceVerts;
        }
    }

    private static void drawNonVao(int vboId, int eboId, int firstVert, int vertexCount, boolean alreadyBound) {
        GlStateCache.unbindVertexArray();
        if (!alreadyBound) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        }
        boolean eboBound = false;
        boolean pointersEnabled = false;
        try {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            eboBound = true;
            if (gl32Supported) {
                enableClientPointers(0L);
                pointersEnabled = true;
                drawBaseVertexSlices(firstVert, vertexCount);
            } else {
                int remaining = vertexCount;
                int curVert = firstVert;
                while (remaining >= 4) {
                    int sliceVerts = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                            ? QuadIndexBuffer.MAX_USHORT_VERTICES
                            : remaining;
                    long baseByteOff = (long) curVert * VERTEX_STRIDE;
                    enableClientPointers(baseByteOff);
                    pointersEnabled = true;
                    int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(sliceVerts);
                    if (idxCount > 0) {
                        GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
                    }
                    curVert += sliceVerts;
                    remaining -= sliceVerts;
                }
            }
        } finally {
            if (pointersEnabled) {
                disableClientPointers();
            }
            GlStateManager.resetColor();
            if (eboBound) {
                try {
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    public static void abort() {
        capturing = false;
        queuedVerts = 0;
        writeByteOffset = 0;
        CPU_BUF.clear();
    }

    public static void cleanup() {
        abort();
        GlStateCache.onVaoDeleted(ringVaoId);
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        RING.destroy();
        Arrays.fill(CLASS_CACHE_KEYS, null);
        Arrays.fill(CLASS_CACHE_VALS, (byte) 0);
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        gl32Supported = false;
        glFailed = false;
    }
}
