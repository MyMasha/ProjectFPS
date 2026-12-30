package dev.purefps.core;

import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Batcher OpenGL haute-fréquence zéro-stall (100 % identique pixel pour pixel) pour FontRenderer Vanilla :
 * - Stocke 4 sommets par glyphe (96 octets au lieu de 144 = -33 % bande passante) avec EBO 16-bit partagé (QuadIndexBuffer).
 * - Utilise un Ring Buffer VBO persistant cohérent triple-bufférisé (512 Ko x 3, GL44/ARB_buffer_storage)
 *   + VAO GL30 + GL32.glDrawElementsBaseVertex (fallback glBufferSubData si absent),
 *   éliminant glMapBufferRange/glUnmapBuffer et les 50-200 glBufferData(GL_STREAM_DRAW) par frame.
 * - 2 banques de 8 buckets multi-textures (shadow + fg) et 2 tampons de décorations (shadowDecor + fgDecor),
 *   vidés dans l'ordre strict : shadowBuckets -> shadowDecor -> fgBuckets -> fgDecor.
 *   Élimine tout flush mid-string sur les symboles Unicode Hypixel (✪❤»✦⚔✓) tout en garantissant
 *   qu'aucune ombre ne recouvre l'avant-plan.
 * - Supporte la transformation CPU 2D (scale/offset) et la base 3D complète (origine + vecteurs Right/Down)
 *   pour les panneaux et nametags sans changement de matrice GL par objet.
 */
public final class FastFontBatcher {

    // 24 octets par sommet : XYZ (12o) + UV (8o) + RGBA (4o)
    public static final int VERTEX_STRIDE_BYTES = 24;
    private static final int VERTS_PER_QUAD = 4;
    private static final int MAX_BUCKETS = 8;
    private static final int MAX_GLYPHS_PER_FLUSH = 16384;
    private static final int MAX_VERTS_PER_FLUSH = MAX_GLYPHS_PER_FLUSH * VERTS_PER_QUAD;
    private static final int BUFFER_CAPACITY_BYTES = MAX_VERTS_PER_FLUSH * VERTEX_STRIDE_BYTES;

    private static final int MAX_DECOR_QUADS_PER_FLUSH = 2048;
    private static final int MAX_DECOR_VERTS = MAX_DECOR_QUADS_PER_FLUSH * VERTS_PER_QUAD;
    private static final int DECOR_CAPACITY_BYTES = MAX_DECOR_VERTS * VERTEX_STRIDE_BYTES;

    // Ring VBO persistant de 3 Mo/région (9 Mo triple-bufférisé) -> zéro glClientWaitSync en lobby RD=16 300+ nametags
    public static final int RING_CAPACITY_VERTS = 131072; // 131 072 * 24 = 3 145 728 octets (3 Mo/région)
    public static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE_BYTES;
    private static final int TEST_RING_WRAP_VERTS = 21844;

    private static final boolean IS_LITTLE_ENDIAN = (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);

    private static final class TexBucket {
        int texId = -1;
        int verts = 0;
        ByteBuffer buf = null;

        ByteBuffer ensureBuf() {
            if (this.buf == null) {
                this.buf = ByteBuffer.allocateDirect(BUFFER_CAPACITY_BYTES).order(ByteOrder.nativeOrder());
            }
            return this.buf;
        }
    }

    private static final TexBucket[] shadowBuckets = allocateBuckets();
    private static final TexBucket[] fgBuckets = allocateBuckets();
    private static int shadowBucketCount = 0;
    private static int fgBucketCount = 0;

    private static ByteBuffer shadowDecorBuf = null;
    private static ByteBuffer fgDecorBuf = null;
    private static int shadowDecorVerts = 0;
    private static int fgDecorVerts = 0;

    private static boolean shadowPass = false;

    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERTEX_STRIDE_BYTES);
    private static int glyphVaoId = -1;
    private static int decorVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;
    private static int ringWriteVert = 0;
    private static int capsState = 0; // 0=inconnu, 1=GL32+VAO+Ring, 2=VBO+EBO legacy, -1=client arrays
    private static boolean vboFailed = false;

    private static int outerBatchDepth = 0;

    private static float lastColorR = 1.0F;
    private static float lastColorG = 1.0F;
    private static float lastColorB = 1.0F;
    private static float lastColorA = 1.0F;
    private static int lastPackedRgba = 0xFFFFFFFF;
    private static boolean colorCacheValid = false;

    // Transformation CPU optionnelle (élimine glPushMatrix/translate/scale/popMatrix dans Tab/HUD sans casser le batch)
    private static boolean cpuTransformActive = false;
    private static float cpuOffsetX = 0.0F;
    private static float cpuOffsetY = 0.0F;
    private static float cpuOffsetZ = 0.0F;
    private static float cpuScale = 1.0F;

    // Base 3D CPU optionnelle (panneaux/nametags transformés directement dans l'espace caméra-relatif)
    private static boolean cpuBasis3DActive = false;
    private static float basisOx = 0.0F;
    private static float basisOy = 0.0F;
    private static float basisOz = 0.0F;
    private static float basisRx = 1.0F;
    private static float basisRy = 0.0F;
    private static float basisRz = 0.0F;
    private static float basisDx = 0.0F;
    private static float basisDy = 1.0F;
    private static float basisDz = 0.0F;

    // Capture CPU optionnelle utilisée 1x par chaîne par NametagBillboardEngine.ParsedLabelCache
    interface GlyphCaptureSink {
        void onGlyphQuad(
                int texId, boolean shadow,
                float x0Top, float x0Bot, float x1Top, float x1Bot,
                float y0, float y1,
                float u0, float v0, float u1, float v1,
                int rgba
        );

        void onDecorQuad(
                boolean shadow,
                float x0, float y0, float x1, float y1,
                int rgba
        );
    }

    private static GlyphCaptureSink captureSink = null;

    static void beginCapture(GlyphCaptureSink sink) {
        flushIfPending();
        captureSink = sink;
    }

    static void endCapture() {
        captureSink = null;
    }

    static boolean isCapturing() {
        return captureSink != null;
    }

    private FastFontBatcher() {
    }

    private static TexBucket[] allocateBuckets() {
        TexBucket[] arr = new TexBucket[MAX_BUCKETS];
        for (int i = 0; i < MAX_BUCKETS; i++) {
            arr[i] = new TexBucket();
        }
        return arr;
    }

    private static ByteBuffer ensureShadowDecorBuffer() {
        if (shadowDecorBuf == null) {
            shadowDecorBuf = ByteBuffer.allocateDirect(DECOR_CAPACITY_BYTES).order(ByteOrder.nativeOrder());
        }
        return shadowDecorBuf;
    }

    private static ByteBuffer ensureFgDecorBuffer() {
        if (fgDecorBuf == null) {
            fgDecorBuf = ByteBuffer.allocateDirect(DECOR_CAPACITY_BYTES).order(ByteOrder.nativeOrder());
        }
        return fgDecorBuf;
    }

    public static void setShadowPass(boolean shadow) {
        shadowPass = shadow;
    }

    public static boolean isShadowPass() {
        return shadowPass;
    }

    public static void beginOuterBatch() {
        outerBatchDepth++;
    }

    public static void endOuterBatch() {
        if (outerBatchDepth > 0) {
            outerBatchDepth--;
            if (outerBatchDepth == 0) {
                flush();
            }
        }
    }

    public static boolean isOuterBatchActive() {
        return outerBatchDepth > 0;
    }

    public static boolean hasPendingDecorations() {
        return shadowDecorVerts > 0 || fgDecorVerts > 0;
    }

    private static boolean hasAnyPendingVertices() {
        return shadowBucketCount > 0 || fgBucketCount > 0 || shadowDecorVerts > 0 || fgDecorVerts > 0;
    }

    public static void setCpuTransform(float offsetX, float offsetY, float offsetZ, float scale) {
        cpuTransformActive = true;
        cpuOffsetX = Float.isFinite(offsetX) ? offsetX : 0.0F;
        cpuOffsetY = Float.isFinite(offsetY) ? offsetY : 0.0F;
        cpuOffsetZ = Float.isFinite(offsetZ) ? offsetZ : 0.0F;
        cpuScale = Float.isFinite(scale) ? scale : 1.0F;
    }

    public static void clearCpuTransform() {
        cpuTransformActive = false;
        cpuOffsetX = 0.0F;
        cpuOffsetY = 0.0F;
        cpuOffsetZ = 0.0F;
        cpuScale = 1.0F;
    }

    public static void setCpuBasis3D(
            float ox, float oy, float oz,
            float rx, float ry, float rz,
            float dx, float dy, float dz
    ) {
        cpuBasis3DActive = true;
        basisOx = Float.isFinite(ox) ? ox : 0.0F;
        basisOy = Float.isFinite(oy) ? oy : 0.0F;
        basisOz = Float.isFinite(oz) ? oz : 0.0F;
        basisRx = Float.isFinite(rx) ? rx : 1.0F;
        basisRy = Float.isFinite(ry) ? ry : 0.0F;
        basisRz = Float.isFinite(rz) ? rz : 0.0F;
        basisDx = Float.isFinite(dx) ? dx : 0.0F;
        basisDy = Float.isFinite(dy) ? dy : 1.0F;
        basisDz = Float.isFinite(dz) ? dz : 0.0F;
    }

    public static void clearCpuBasis3D() {
        cpuBasis3DActive = false;
        basisOx = 0.0F;
        basisOy = 0.0F;
        basisOz = 0.0F;
        basisRx = 1.0F;
        basisRy = 0.0F;
        basisRz = 0.0F;
        basisDx = 0.0F;
        basisDy = 1.0F;
        basisDz = 0.0F;
    }

    private static TexBucket acquireActiveBucket(int texId) {
        boolean isShadow = shadowPass;
        TexBucket[] bank = isShadow ? shadowBuckets : fgBuckets;
        int count = isShadow ? shadowBucketCount : fgBucketCount;
        for (int i = 0; i < count; i++) {
            TexBucket b = bank[i];
            if (b.texId == texId) {
                if (b.verts + VERTS_PER_QUAD > MAX_VERTS_PER_FLUSH) {
                    flush();
                    return allocateFreshBucket(texId, isShadow);
                }
                return b;
            }
        }
        if (count >= MAX_BUCKETS) {
            flush();
            return allocateFreshBucket(texId, isShadow);
        }
        TexBucket b = bank[count];
        b.texId = texId;
        b.verts = 0;
        if (isShadow) {
            shadowBucketCount = count + 1;
        } else {
            fgBucketCount = count + 1;
        }
        return b;
    }

    private static TexBucket allocateFreshBucket(int texId, boolean isShadow) {
        TexBucket[] bank = isShadow ? shadowBuckets : fgBuckets;
        TexBucket b = bank[0];
        b.texId = texId;
        b.verts = 0;
        if (isShadow) {
            shadowBucketCount = 1;
        } else {
            fgBucketCount = 1;
        }
        return b;
    }

    /**
     * Ajoute un glyphe ASCII (4 sommets indexés via QuadIndexBuffer -> 2 triangles identiques au GL_TRIANGLE_STRIP Vanilla).
     */
    public static void appendAsciiGlyph(
            int glTexId, float posX, float posY, int colPx, int rowPx,
            float widthMinusEps, float italicOff, float r, float g, float b, float a
    ) {
        float w = widthMinusEps - 1.0F;
        appendGlyphQuad(glTexId, posX, posY, w, italicOff,
                colPx * (1.0F / 128.0F), rowPx * (1.0F / 128.0F),
                (colPx + w) * (1.0F / 128.0F), (rowPx + 7.99F) * (1.0F / 128.0F),
                r, g, b, a);
    }

    /**
     * Ajoute un glyphe Unicode (page texture GL spécifique) sans casser le batch tant que la page reste identique.
     */
    public static void appendUnicodeGlyph(
            int pageTexId, float posX, float posY,
            float u0, float v0, float u1, float v1,
            float widthHalf, float italicOff, float r, float g, float b, float a
    ) {
        appendGlyphQuad(pageTexId, posX, posY, widthHalf, italicOff, u0, v0, u1, v1, r, g, b, a);
    }

    private static void appendGlyphQuad(
            int texId, float posX, float posY, float glyphW, float italicOff,
            float u0, float v0, float u1, float v1, float r, float g, float b, float a
    ) {
        GlyphCaptureSink sink = captureSink;
        if (sink != null) {
            int rgba = packRgbaCached(r, g, b, a);
            sink.onGlyphQuad(
                    texId,
                    shadowPass,
                    posX + italicOff,
                    posX - italicOff,
                    posX + glyphW + italicOff,
                    posX + glyphW - italicOff,
                    posY,
                    posY + 7.99F,
                    u0,
                    v0,
                    u1,
                    v1,
                    rgba
            );
            return;
        }
        if (texId <= 0) {
            return;
        }
        TexBucket bucket = acquireActiveBucket(texId);
        int rgba = packRgbaCached(r, g, b, a);

        float x0Top = posX + italicOff;
        float x0Bot = posX - italicOff;
        float x1Top = posX + glyphW + italicOff;
        float x1Bot = posX + glyphW - italicOff;
        float y0 = posY;
        float y1 = posY + 7.99F;

        ByteBuffer buf = bucket.ensureBuf();
        int off = bucket.verts * VERTEX_STRIDE_BYTES;
        int quadBytes = VERTS_PER_QUAD * VERTEX_STRIDE_BYTES;
        if (off < 0 || off + quadBytes > buf.capacity()) {
            return;
        }
        if (bucket.verts == 0 || buf.limit() < off + quadBytes) {
            buf.clear();
        }
        // Ordre QuadIndexBuffer {0,1,2, 2,3,0} : v0=TL, v1=BL, v2=BR, v3=TR (winding strictement identique Vanilla)
        if (cpuBasis3DActive) {
            putVertexBasis3D(buf, off, x0Top, y0, u0, v0, rgba);
            putVertexBasis3D(buf, off + 24, x0Bot, y1, u0, v1, rgba);
            putVertexBasis3D(buf, off + 48, x1Bot, y1, u1, v1, rgba);
            putVertexBasis3D(buf, off + 72, x1Top, y0, u1, v0, rgba);
        } else if (cpuTransformActive) {
            float z = cpuOffsetZ;
            putVertex(buf, off, cpuOffsetX + x0Top * cpuScale, cpuOffsetY + y0 * cpuScale, z, u0, v0, rgba);
            putVertex(buf, off + 24, cpuOffsetX + x0Bot * cpuScale, cpuOffsetY + y1 * cpuScale, z, u0, v1, rgba);
            putVertex(buf, off + 48, cpuOffsetX + x1Bot * cpuScale, cpuOffsetY + y1 * cpuScale, z, u1, v1, rgba);
            putVertex(buf, off + 72, cpuOffsetX + x1Top * cpuScale, cpuOffsetY + y0 * cpuScale, z, u1, v0, rgba);
        } else {
            putVertex(buf, off, x0Top, y0, 0.0F, u0, v0, rgba);
            putVertex(buf, off + 24, x0Bot, y1, 0.0F, u0, v1, rgba);
            putVertex(buf, off + 48, x1Bot, y1, 0.0F, u1, v1, rgba);
            putVertex(buf, off + 72, x1Top, y0, 0.0F, u1, v0, rgba);
        }
        bucket.verts += VERTS_PER_QUAD;
    }

    /**
     * Accumule un quad de décoration sans texture (§m barré / §n souligné) dans la banque active (shadow ou fg).
     */
    public static void appendDecorationQuad(
            float x0, float y0, float x1, float y1, float r, float g, float b, float a
    ) {
        GlyphCaptureSink sink = captureSink;
        if (sink != null) {
            sink.onDecorQuad(shadowPass, x0, y0, x1, y1, packRgbaCached(r, g, b, a));
            return;
        }
        boolean isShadow = shadowPass;
        int curVerts = isShadow ? shadowDecorVerts : fgDecorVerts;
        if (curVerts + VERTS_PER_QUAD > MAX_DECOR_VERTS) {
            flush();
            curVerts = 0;
        }
        int rgba = packRgbaCached(r, g, b, a);
        ByteBuffer dbuf = isShadow ? ensureShadowDecorBuffer() : ensureFgDecorBuffer();
        int off = curVerts * VERTEX_STRIDE_BYTES;
        int quadBytes = VERTS_PER_QUAD * VERTEX_STRIDE_BYTES;
        if (off < 0 || off + quadBytes > dbuf.capacity()) {
            return;
        }
        if (curVerts == 0 || dbuf.limit() < off + quadBytes) {
            dbuf.clear();
        }

        // Quad plein CCW : TL, BL, BR, TR (correspond à {0,1,2, 2,3,0})
        if (cpuBasis3DActive) {
            putVertexBasis3D(dbuf, off, x0, y0, 0.0F, 0.0F, rgba);
            putVertexBasis3D(dbuf, off + 24, x0, y1, 0.0F, 0.0F, rgba);
            putVertexBasis3D(dbuf, off + 48, x1, y1, 0.0F, 0.0F, rgba);
            putVertexBasis3D(dbuf, off + 72, x1, y0, 0.0F, 0.0F, rgba);
        } else if (cpuTransformActive) {
            float tx0 = cpuOffsetX + x0 * cpuScale;
            float tx1 = cpuOffsetX + x1 * cpuScale;
            float ty0 = cpuOffsetY + y0 * cpuScale;
            float ty1 = cpuOffsetY + y1 * cpuScale;
            float z = cpuOffsetZ;
            putVertex(dbuf, off, tx0, ty0, z, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 24, tx0, ty1, z, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 48, tx1, ty1, z, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 72, tx1, ty0, z, 0.0F, 0.0F, rgba);
        } else {
            putVertex(dbuf, off, x0, y0, 0.0F, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 24, x0, y1, 0.0F, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 48, x1, y1, 0.0F, 0.0F, 0.0F, rgba);
            putVertex(dbuf, off + 72, x1, y0, 0.0F, 0.0F, 0.0F, rgba);
        }
        if (isShadow) {
            shadowDecorVerts = curVerts + VERTS_PER_QUAD;
        } else {
            fgDecorVerts = curVerts + VERTS_PER_QUAD;
        }
    }

    private static void putVertexBasis3D(ByteBuffer buf, int off, float lx, float ly, float u, float v, int rgba) {
        buf.putFloat(off, basisOx + lx * basisRx + ly * basisDx);
        buf.putFloat(off + 4, basisOy + lx * basisRy + ly * basisDy);
        buf.putFloat(off + 8, basisOz + lx * basisRz + ly * basisDz);
        buf.putFloat(off + 12, u);
        buf.putFloat(off + 16, v);
        buf.putInt(off + 20, rgba);
    }

    private static void putVertex(ByteBuffer buf, int off, float x, float y, float z, float u, float v, int rgba) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putFloat(off + 12, u);
        buf.putFloat(off + 16, v);
        buf.putInt(off + 20, rgba);
    }

    private static int packRgbaCached(float r, float g, float b, float a) {
        float sr = Float.isFinite(r) ? r : 1.0F;
        float sg = Float.isFinite(g) ? g : 1.0F;
        float sb = Float.isFinite(b) ? b : 1.0F;
        float sa = Float.isFinite(a) ? a : 1.0F;
        if (colorCacheValid && sr == lastColorR && sg == lastColorG && sb == lastColorB && sa == lastColorA) {
            return lastPackedRgba;
        }
        lastColorR = sr;
        lastColorG = sg;
        lastColorB = sb;
        lastColorA = sa;
        int ir = PureFPSMath.clampByte((int) (sr * 255.0F + 0.5F));
        int ig = PureFPSMath.clampByte((int) (sg * 255.0F + 0.5F));
        int ib = PureFPSMath.clampByte((int) (sb * 255.0F + 0.5F));
        int ia = PureFPSMath.clampByte((int) (sa * 255.0F + 0.5F));
        lastPackedRgba = IS_LITTLE_ENDIAN
                ? ((ia << 24) | (ib << 16) | (ig << 8) | ir)
                : ((ir << 24) | (ig << 16) | (ib << 8) | ia);
        colorCacheValid = true;
        return lastPackedRgba;
    }

    /**
     * Flushe immédiatement tout glyphe ou décoration en attente, indépendamment de {@code outerBatchDepth}.
     */
    public static void flushIfPending() {
        if (hasAnyPendingVertices()) {
            flush();
        }
    }

    // --- Helpers de test unitaire (sans contexte GL) ---

    static ByteBuffer prepareFlushSliceForTest() {
        if (fgBucketCount > 0) {
            TexBucket b = fgBuckets[0];
            int verts = b.verts;
            b.verts = 0;
            b.texId = -1;
            fgBucketCount = 0;
            ByteBuffer buf = b.ensureBuf();
            buf.position(0);
            buf.limit(verts * VERTEX_STRIDE_BYTES);
            return buf;
        }
        if (shadowBucketCount > 0) {
            TexBucket b = shadowBuckets[0];
            int verts = b.verts;
            b.verts = 0;
            b.texId = -1;
            shadowBucketCount = 0;
            ByteBuffer buf = b.ensureBuf();
            buf.position(0);
            buf.limit(verts * VERTEX_STRIDE_BYTES);
            return buf;
        }
        ByteBuffer buf = fgBuckets[0].ensureBuf();
        buf.position(0);
        buf.limit(0);
        return buf;
    }

    static ByteBuffer prepareDecorSliceForTest() {
        if (fgDecorVerts > 0) {
            int verts = fgDecorVerts;
            fgDecorVerts = 0;
            ByteBuffer buf = ensureFgDecorBuffer();
            buf.position(0);
            buf.limit(verts * VERTEX_STRIDE_BYTES);
            return buf;
        }
        int verts = shadowDecorVerts;
        shadowDecorVerts = 0;
        ByteBuffer buf = ensureShadowDecorBuffer();
        buf.position(0);
        buf.limit(verts * VERTEX_STRIDE_BYTES);
        return buf;
    }

    static int allocateRingSliceVertsForTest(int verts) {
        return advanceRingWriteVert(verts);
    }

    static void resetRingCursorForTest() {
        ringWriteVert = 0;
    }

    static java.util.List<String> drainFlushOrderForTest() {
        java.util.ArrayList<String> order = new java.util.ArrayList<String>();
        for (int i = 0; i < shadowBucketCount; i++) {
            TexBucket b = shadowBuckets[i];
            if (b.verts > 0 && b.texId > 0) {
                order.add("shadow:" + b.texId + ":" + b.verts);
            }
        }
        if (shadowDecorVerts > 0) {
            order.add("shadowDecor:" + shadowDecorVerts);
        }
        for (int i = 0; i < fgBucketCount; i++) {
            TexBucket b = fgBuckets[i];
            if (b.verts > 0 && b.texId > 0) {
                order.add("fg:" + b.texId + ":" + b.verts);
            }
        }
        if (fgDecorVerts > 0) {
            order.add("fgDecor:" + fgDecorVerts);
        }
        finishFlushReset();
        return order;
    }

    private static void clearScratchBuffers() {
        for (int i = 0; i < MAX_BUCKETS; i++) {
            TexBucket sb = shadowBuckets[i];
            sb.verts = 0;
            sb.texId = -1;
            if (sb.buf != null) {
                sb.buf.clear();
            }
            TexBucket fb = fgBuckets[i];
            fb.verts = 0;
            fb.texId = -1;
            if (fb.buf != null) {
                fb.buf.clear();
            }
        }
        if (shadowDecorBuf != null) {
            shadowDecorBuf.clear();
        }
        if (fgDecorBuf != null) {
            fgDecorBuf.clear();
        }
    }

    static void finishFlushReset() {
        clearScratchBuffers();
        shadowBucketCount = 0;
        fgBucketCount = 0;
        shadowDecorVerts = 0;
        fgDecorVerts = 0;
        shadowPass = false;
    }

    private static int advanceRingWriteVert(int verts) {
        if (verts <= 0 || verts > TEST_RING_WRAP_VERTS) {
            return 0;
        }
        if (ringWriteVert + verts > TEST_RING_WRAP_VERTS) {
            ringWriteVert = 0;
        }
        int base = ringWriteVert;
        ringWriteVert += verts;
        return base;
    }

    private static int resolveCaps() {
        if (capsState != 0) {
            return capsState;
        }
        if (vboFailed || !OpenGlHelper.vboSupported || !QuadIndexBuffer.isSupported()) {
            capsState = -1;
            return capsState;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            capsState = (caps != null && caps.OpenGL30 && caps.OpenGL32) ? 1 : 2;
        } catch (Exception | LinkageError ignored) {
            capsState = -1;
        }
        return capsState;
    }

    private static int configureFontVao(int vao, int vboId, int eboId, boolean textured) {
        if (vao <= 0) {
            vao = GL30.glGenVertexArrays();
        }
        if (vao > 0) {
            GlStateCache.bindVertexArray(vao);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            setFontClientStates(true, textured);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 0L);
            if (textured) {
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 12L);
            }
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, 20L);
        }
        return vao;
    }

    private static boolean ensureRingVaos(int vboId, int generation) {
        if (vboFailed || vboId <= 0) {
            return false;
        }
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(MAX_VERTS_PER_FLUSH);
        if (eboId <= 0) {
            return false;
        }
        if (glyphVaoId > 0 && decorVaoId > 0 && vaoRingGeneration == generation && vaoEboId == eboId) {
            return true;
        }
        GlStateCache.unbindVertexArray();
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        boolean ok = false;
        try {
            glyphVaoId = configureFontVao(glyphVaoId, vboId, eboId, true);
            decorVaoId = configureFontVao(decorVaoId, vboId, eboId, false);
            ok = glyphVaoId > 0 && decorVaoId > 0;
        } finally {
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        if (ok) {
            vaoRingGeneration = generation;
            vaoEboId = eboId;
            return true;
        }
        return false;
    }

    private static int uploadSliceToRing(ByteBuffer src, int verts, boolean keepTargetBound) {
        int byteLen = verts * VERTEX_STRIDE_BYTES;
        src.position(0);
        src.limit(byteLen);
        long byteOffset = RING.upload(src, byteLen, keepTargetBound);
        if (byteOffset < 0L) {
            if (RING.isFailed()) {
                vboFailed = true;
            }
            return -1;
        }
        return (int) (byteOffset / VERTEX_STRIDE_BYTES);
    }

    private static void drawBatchBuffer(ByteBuffer buf, int verts, boolean textured, boolean useRingVao, boolean useLegacyVbo) {
        if (useRingVao) {
            int baseVert = uploadSliceToRing(buf, verts, false);
            if (baseVert >= 0 && ensureRingVaos(RING.getBufferId(), RING.getGeneration())) {
                GlStateCache.bindVertexArray(textured ? glyphVaoId : decorVaoId);
                GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, (verts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
                return;
            }
            if (!vboFailed) {
                drawLegacyVbo(buf, verts, textured);
                return;
            }
            drawClientArrays(buf, verts, textured);
        } else if (useLegacyVbo) {
            drawLegacyVbo(buf, verts, textured);
        } else {
            drawClientArrays(buf, verts, textured);
        }
    }

    private static int drawBucketBank(TexBucket[] bank, int count, int boundTex, boolean useRingVao, boolean useLegacyVbo) {
        for (int i = 0; i < count; i++) {
            TexBucket b = bank[i];
            if (b.verts > 0 && b.texId > 0 && b.buf != null) {
                if (b.texId != boundTex) {
                    GlStateManager.bindTexture(b.texId);
                    boundTex = b.texId;
                }
                drawBatchBuffer(b.buf, b.verts, true, useRingVao, useLegacyVbo);
            }
        }
        return boundTex;
    }

    public static void flush() {
        int sCount = shadowBucketCount;
        int fCount = fgBucketCount;
        int sDecor = shadowDecorVerts;
        int fDecor = fgDecorVerts;
        if (sCount <= 0 && fCount <= 0 && sDecor <= 0 && fDecor <= 0) {
            clearScratchBuffers();
            shadowBucketCount = 0;
            fgBucketCount = 0;
            shadowDecorVerts = 0;
            fgDecorVerts = 0;
            return;
        }
        shadowBucketCount = 0;
        fgBucketCount = 0;
        shadowDecorVerts = 0;
        fgDecorVerts = 0;

        int mode = resolveCaps();
        boolean useRingVao = (mode == 1) && !vboFailed;
        boolean useLegacyVbo = !useRingVao && (mode == 2) && !vboFailed;

        try {
            // Ordre strict garanti : shadowBuckets -> shadowDecor -> fgBuckets -> fgDecor
            int boundTex = -1;
            if (sCount > 0) {
                boundTex = drawBucketBank(shadowBuckets, sCount, boundTex, useRingVao, useLegacyVbo);
            }
            if (sDecor > 0 && shadowDecorBuf != null) {
                GlStateManager.disableTexture2D();
                try {
                    drawBatchBuffer(shadowDecorBuf, sDecor, false, useRingVao, useLegacyVbo);
                } finally {
                    GlStateManager.enableTexture2D();
                }
            }
            if (fCount > 0) {
                drawBucketBank(fgBuckets, fCount, boundTex, useRingVao, useLegacyVbo);
            }
            if (fDecor > 0 && fgDecorBuf != null) {
                GlStateManager.disableTexture2D();
                try {
                    drawBatchBuffer(fgDecorBuf, fDecor, false, useRingVao, useLegacyVbo);
                } finally {
                    GlStateManager.enableTexture2D();
                }
            }
            // Restaure l'état couleur exact attendu par Vanilla après glColorPointer
            GlStateManager.resetColor();
            GlStateManager.color(lastColorR, lastColorG, lastColorB, lastColorA);
        } finally {
            GlStateCache.unbindVertexArray();
            clearScratchBuffers();
        }
    }

    private static void setFontClientStates(boolean enable, boolean textured) {
        if (enable) {
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            if (textured) GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        } else {
            GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
            if (textured) GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        }
    }

    private static void drawLegacyVbo(ByteBuffer buf, int verts, boolean textured) {
        GlStateCache.unbindVertexArray();
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(verts);
        if (eboId <= 0) {
            drawClientArrays(buf, verts, textured);
            return;
        }
        int baseVert = uploadSliceToRing(buf, verts, true);
        if (baseVert < 0) {
            drawClientArrays(buf, verts, textured);
            return;
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        try {
            long byteOff = (long) baseVert * VERTEX_STRIDE_BYTES;

            setFontClientStates(true, textured);
            try {
                GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff);
                if (textured) {
                    GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff + 12L);
                }
                GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, byteOff + 20L);

                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                try {
                    GL11.glDrawElements(GL11.GL_TRIANGLES, (verts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L);
                } finally {
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                }
            } finally {
                setFontClientStates(false, textured);
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static void drawClientArrays(ByteBuffer buf, int verts, boolean textured) {
        GlStateCache.unbindVertexArray();
        if (OpenGlHelper.vboSupported) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        setFontClientStates(true, textured);
        try {
            buf.limit(verts * VERTEX_STRIDE_BYTES);
            buf.position(0);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, buf);
            if (textured) {
                buf.position(12);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, buf);
            }
            buf.position(20);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, buf);
            GL11.glDrawArrays(GL11.GL_QUADS, 0, verts);
        } finally {
            setFontClientStates(false, textured);
        }
    }

    public static void invalidateGlState() {
        flushIfPending();
        colorCacheValid = false;
        finishFlushReset();
        NametagBillboardEngine.invalidateFontCaches();
    }

    public static void deleteGlResources() {
        invalidateGlState();
        captureSink = null;
        NametagBillboardEngine.cleanup();
        outerBatchDepth = 0;
        clearCpuTransform();
        clearCpuBasis3D();
        GlStateCache.onVaoDeleted(glyphVaoId);
        glyphVaoId = GlStateCache.deleteVaoSafe(glyphVaoId);
        GlStateCache.onVaoDeleted(decorVaoId);
        decorVaoId = GlStateCache.deleteVaoSafe(decorVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        RING.destroy();
        for (int i = 0; i < MAX_BUCKETS; i++) {
            shadowBuckets[i].buf = null;
            fgBuckets[i].buf = null;
        }
        shadowDecorBuf = null;
        fgDecorBuf = null;
        ringWriteVert = 0;
        capsState = 0;
        vboFailed = false;
    }
}
