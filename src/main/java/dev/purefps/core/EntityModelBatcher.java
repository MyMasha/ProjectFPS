package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.mixin.MixinModelBoxAccessor;
import dev.purefps.mixin.MixinTexturedQuadAccessor;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelBox;
import net.minecraft.client.model.ModelDragon;
import net.minecraft.client.model.PositionTextureVertex;
import net.minecraft.client.model.TexturedQuad;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.util.Vec3;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Arrays;
import java.util.List;

/**
 * Batcher VBO streaming persistant GL_TRIANGLES + VAO GL30 + QuadIndexBuffer (4 sommets/quad) :
 * - Remplace les Display Lists GL_QUADS de ModelRenderer par un PersistentRingBuffer triple-bufférisé.
 * - Fusionne tous les membres d'une entité (tous les ModelBase vanilla hors ModelDragon), des slots
 *   d'armure layer_1 et des coffres en UN SEUL glDrawElementsBaseVertex(GL_TRIANGLES).
 * - Mode indexé 4 sommets/quad (128 octets/quad vs 192 octets/quad, -33 % bande passante upload/mémoire)
 *   avec découpe automatique si vertexCount > QuadIndexBuffer.MAX_USHORT_VERTICES et fallback arrays.
 * - Cache O(1) de normales locales pré-normalisées par ModelBox (évite Math.sqrt par face chaque frame).
 */
public final class EntityModelBatcher {

    // Format sommet (32 octets alignés) : XYZ (12B) + UV (8B) + Normal 3F (12B)
    public static final int VERTEX_STRIDE = 32;
    private static final int INDEXED_QUAD_BYTES = VERTEX_STRIDE * 4; // 128B (4 sommets/quad)
    private static final int ARRAY_QUAD_BYTES = VERTEX_STRIDE * 6;   // 192B (6 sommets/quad fallback)
    private static final int MAX_BATCH_VERTS = 16384; // 512 Ko CPU scratch (4096 quads indexés)
    private static final int RING_CAPACITY_VERTS = 65536; // 2 Mo par région (triple-bufférisé persistant = 6 Mo)
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE;

    private static final int MAX_STACK_DEPTH = 32;
    private static final float DEG_TO_RAD = 0.017453292519943295F;
    private static final String VANILLA_MODEL_PREFIX = "net.minecraft.client.model.";

    // Cache direct-mapped O(1) borné des normales locales normalisées par ModelBox
    private static final int NORMAL_CACHE_SIZE = 512;
    private static final int NORMAL_CACHE_MASK = NORMAL_CACHE_SIZE - 1;
    private static final int MAX_CACHED_QUADS_PER_BOX = 32;
    private static final ModelBox[] NORMAL_CACHE_KEYS = new ModelBox[NORMAL_CACHE_SIZE];
    private static final TexturedQuad[][] NORMAL_CACHE_QUADS = new TexturedQuad[NORMAL_CACHE_SIZE][];
    private static final float[][] NORMAL_CACHE_VALS = new float[NORMAL_CACHE_SIZE][];
    private static final int[] NORMAL_CACHE_INVERT_MASK = new int[NORMAL_CACHE_SIZE];

    /**
     * Vrai uniquement pendant qu'un batch ModelBase/ModelChest capture les transformations GlStateManager.
     */
    public static boolean capturing = false;
    private static int batchDepth = 0;
    private static boolean batchIndexed = false;

    // Pile matricielle 4x4 colonne-majeure (même convention qu'OpenGL)
    private static final float[] STACK = new float[MAX_STACK_DEPTH * 16];
    private static int stackTop = 0;
    private static int stackOverflowDepth = 0;
    private static final float[] TMP_MAT = new float[16];

    private static final ByteBuffer CPU_BUF = ByteBuffer.allocateDirect(MAX_BATCH_VERTS * VERTEX_STRIDE)
            .order(ByteOrder.nativeOrder());
    private static int queuedVerts = 0;
    private static int writeByteOffset = 0;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean gl32Supported = false;
    private static boolean indexedSupported = false;
    private static boolean glFailed = false;

    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERTEX_STRIDE);
    private static int ringVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;
    private static boolean vaoIndexed = false;

    // État de la dernière tranche GPU retenue pour replay multi-passes (ex. glint armure 2 passes / 1 upload)
    private static int sliceOverflowFlushes = 0;
    private static boolean lastSliceValid = false;
    private static int lastSliceVboId = -1;
    private static int lastSliceGeneration = -1;
    private static int lastSliceEboId = -1;
    private static int lastSliceFirstVert = 0;
    private static int lastSliceVertCount = 0;
    private static boolean lastSliceIndexed = false;
    private static boolean lastSliceUseVao = false;

    static {
        setIdentity(0);
    }

    private EntityModelBatcher() {
    }

    /**
     * Autorise tous les ModelBase vanilla (joueurs, bipèdes, cochons, vaches, moutons, creepers,
     * loups, chevaux, porte-armures, etc.) sauf ModelDragon qui modifie enableCull/cullFace en cours de render().
     * Les modèles moddés hors package vanilla sont exclus par sécurité (texture/blend/cull/Tessellator directs).
     */
    public static boolean isBatchableLivingModel(ModelBase model) {
        if (model == null || model instanceof ModelDragon) {
            return false;
        }
        return model.getClass().getName().startsWith(VANILLA_MODEL_PREFIX);
    }

    public static boolean isSupported() {
        if (!PureFPSConfig.enabled || glFailed) {
            return false;
        }
        if (!capsChecked) {
            capsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                vboSupported = caps != null && caps.OpenGL15;
                vaoSupported = caps != null && caps.OpenGL30;
                gl32Supported = caps != null && caps.OpenGL32;
                indexedSupported = vboSupported && QuadIndexBuffer.isSupported();
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
                gl32Supported = false;
                indexedSupported = false;
            }
        }
        return vboSupported;
    }

    private static boolean ensureIndexedReady() {
        if (!indexedSupported) {
            return false;
        }
        int eboCap = Math.min(MAX_BATCH_VERTS, QuadIndexBuffer.MAX_USHORT_VERTICES);
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
        if (eboId <= 0) {
            indexedSupported = false;
            return false;
        }
        return true;
    }

    public static boolean isBatching() {
        return batchDepth > 0;
    }

    public static boolean isCapturing() {
        return capturing;
    }

    public static int getBatchDepth() {
        return batchDepth;
    }

    public static int getStackDepth() {
        return stackTop + stackOverflowDepth;
    }

    public static boolean hasPendingVerts() {
        return queuedVerts > 0;
    }

    private static void resetStack() {
        stackTop = 0;
        stackOverflowDepth = 0;
        setIdentity(0);
    }

    public static void beginBatch() {
        if (!isSupported()) {
            return;
        }
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        if (batchDepth == 0) {
            resetStack();
            queuedVerts = 0;
            writeByteOffset = 0;
            sliceOverflowFlushes = 0;
            clearLastSlice();
            CPU_BUF.clear();
            batchIndexed = ensureIndexedReady();
            capturing = true;
        }
        batchDepth++;
    }

    public static void endBatch() {
        if (batchDepth <= 0) {
            return;
        }
        batchDepth--;
        if (batchDepth == 0) {
            capturing = false;
            try {
                flush();
            } finally {
                resetStack();
            }
        }
    }

    public static void abortBatch() {
        capturing = false;
        batchDepth = 0;
        batchIndexed = false;
        queuedVerts = 0;
        writeByteOffset = 0;
        sliceOverflowFlushes = 0;
        clearLastSlice();
        CPU_BUF.clear();
        resetStack();
    }

    /**
     * Termine un batch et upload ses sommets UNE seule fois dans le ring buffer GPU sans dessiner,
     * afin de pouvoir redessiner la même tranche plusieurs fois via {@link #drawLastSlice()}.
     * Retourne le nombre de sommets retenus (> 0), 0 si vide, ou -1 en cas d'overflow/échec.
     */
    public static int endBatchAndUploadSlice() {
        if (batchDepth <= 0) {
            return 0;
        }
        batchDepth--;
        if (batchDepth > 0) {
            return 0;
        }
        capturing = false;
        clearLastSlice();
        try {
            int count = queuedVerts;
            int byteLen = writeByteOffset;
            boolean overflowed = sliceOverflowFlushes > 0;
            queuedVerts = 0;
            writeByteOffset = 0;
            sliceOverflowFlushes = 0;

            if (overflowed) {
                if (count > 0) {
                    queuedVerts = count;
                    writeByteOffset = byteLen;
                    flush();
                } else {
                    CPU_BUF.clear();
                }
                return -1;
            }
            if (count <= 0 || !isSupported()) {
                CPU_BUF.clear();
                return 0;
            }
            final boolean useIndexed = batchIndexed;
            if (useIndexed) {
                count &= ~3;
                if (count <= 0) {
                    CPU_BUF.clear();
                    return 0;
                }
            }
            CPU_BUF.position(0);
            CPU_BUF.limit(byteLen);
            int eboId = -1;
            if (useIndexed) {
                int eboCap = Math.min(Math.max(count, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
                eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
                if (eboId <= 0) {
                    indexedSupported = false;
                    return -1;
                }
            }
            boolean wantVao = vaoSupported && (!useIndexed || gl32Supported);
            boolean keepBound = !wantVao;
            long byteOff = RING.upload(CPU_BUF, byteLen, keepBound);
            if (keepBound) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            if (byteOff < 0L) {
                if (RING.isFailed()) {
                    glFailed = true;
                }
                return -1;
            }
            int vboId = RING.getBufferId();
            int gen = RING.getGeneration();
            boolean useVao = wantVao && syncRingVao(vboId, gen, eboId, useIndexed);
            lastSliceVboId = vboId;
            lastSliceGeneration = gen;
            lastSliceEboId = eboId;
            lastSliceFirstVert = (int) (byteOff / VERTEX_STRIDE);
            lastSliceVertCount = count;
            lastSliceIndexed = useIndexed;
            lastSliceUseVao = useVao;
            lastSliceValid = true;
            return count;
        } finally {
            CPU_BUF.clear();
            resetStack();
        }
    }

    /**
     * Redessine la dernière tranche uploadée par {@link #endBatchAndUploadSlice()} sans aucun re-upload GPU.
     */
    public static void drawLastSlice() {
        if (!lastSliceValid || lastSliceVertCount <= 0 || glFailed) {
            return;
        }
        if (RING.getBufferId() != lastSliceVboId || RING.getGeneration() != lastSliceGeneration) {
            clearLastSlice();
            return;
        }
        if (lastSliceUseVao && ringVaoId > 0
                && vaoRingGeneration == lastSliceGeneration
                && vaoIndexed == lastSliceIndexed
                && (!lastSliceIndexed || vaoEboId == lastSliceEboId)) {
            GlStateCache.bindVertexArray(ringVaoId);
            try {
                if (lastSliceIndexed) {
                    drawIndexedBaseVertexSlices(lastSliceFirstVert, lastSliceVertCount);
                } else {
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, lastSliceFirstVert, lastSliceVertCount);
                }
            } finally {
                GlStateCache.unbindVertexArray();
            }
        } else if (lastSliceIndexed) {
            drawIndexedNonVao(lastSliceVboId, lastSliceEboId, lastSliceFirstVert, lastSliceVertCount, false);
        } else {
            drawNonVao(lastSliceVboId, lastSliceFirstVert, lastSliceVertCount, false);
        }
    }

    public static void clearLastSlice() {
        lastSliceValid = false;
        lastSliceVboId = -1;
        lastSliceGeneration = -1;
        lastSliceEboId = -1;
        lastSliceFirstVert = 0;
        lastSliceVertCount = 0;
        lastSliceIndexed = false;
        lastSliceUseVao = false;
    }

    // ---- Pile matricielle CPU (compatible OpenGL column-major) ----

    public static void onPushMatrix() {
        if (stackTop + 1 >= MAX_STACK_DEPTH) {
            stackOverflowDepth++;
            return;
        }
        int src = stackTop * 16;
        stackTop++;
        System.arraycopy(STACK, src, STACK, stackTop * 16, 16);
    }

    public static void onPopMatrix() {
        if (stackOverflowDepth > 0) {
            stackOverflowDepth--;
            return;
        }
        if (stackTop > 0) {
            stackTop--;
        }
    }

    public static void onLoadIdentity() {
        setIdentity(stackTop * 16);
    }

    public static void onMultMatrix(FloatBuffer buf) {
        if (buf == null || buf.remaining() < 16) {
            return;
        }
        int pos = buf.position();
        int o = stackTop * 16;
        for (int col = 0; col < 4; col++) {
            float b0 = buf.get(pos + col * 4);
            float b1 = buf.get(pos + col * 4 + 1);
            float b2 = buf.get(pos + col * 4 + 2);
            float b3 = buf.get(pos + col * 4 + 3);
            if (!Float.isFinite(b0) || !Float.isFinite(b1) || !Float.isFinite(b2) || !Float.isFinite(b3)) {
                return;
            }
            for (int row = 0; row < 4; row++) {
                TMP_MAT[col * 4 + row] =
                        STACK[o + row] * b0
                                + STACK[o + 4 + row] * b1
                                + STACK[o + 8 + row] * b2
                                + STACK[o + 12 + row] * b3;
            }
        }
        System.arraycopy(TMP_MAT, 0, STACK, o, 16);
    }

    public static void onTranslate(float x, float y, float z) {
        if ((x == 0.0F && y == 0.0F && z == 0.0F)
                || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            return;
        }
        int o = stackTop * 16;
        STACK[o + 12] += STACK[o] * x + STACK[o + 4] * y + STACK[o + 8] * z;
        STACK[o + 13] += STACK[o + 1] * x + STACK[o + 5] * y + STACK[o + 9] * z;
        STACK[o + 14] += STACK[o + 2] * x + STACK[o + 6] * y + STACK[o + 10] * z;
        STACK[o + 15] += STACK[o + 3] * x + STACK[o + 7] * y + STACK[o + 11] * z;
    }

    public static void onScale(float x, float y, float z) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            return;
        }
        int o = stackTop * 16;
        STACK[o] *= x;     STACK[o + 1] *= x;  STACK[o + 2] *= x;  STACK[o + 3] *= x;
        STACK[o + 4] *= y; STACK[o + 5] *= y;  STACK[o + 6] *= y;  STACK[o + 7] *= y;
        STACK[o + 8] *= z; STACK[o + 9] *= z;  STACK[o + 10] *= z; STACK[o + 11] *= z;
    }

    public static void onRotateDegrees(float angleDeg, float ax, float ay, float az) {
        if (angleDeg == 0.0F
                || !Float.isFinite(angleDeg)
                || !Float.isFinite(ax) || !Float.isFinite(ay) || !Float.isFinite(az)) {
            return;
        }
        float rad = angleDeg * DEG_TO_RAD;
        if (ax == 0.0F && ay == 0.0F && az == 1.0F) {
            rotateRadiansZ(rad);
            return;
        }
        if (ax == 0.0F && ay == 1.0F && az == 0.0F) {
            rotateRadiansY(rad);
            return;
        }
        if (ax == 1.0F && ay == 0.0F && az == 0.0F) {
            rotateRadiansX(rad);
            return;
        }
        double lenSq = (double) ax * (double) ax + (double) ay * (double) ay + (double) az * (double) az;
        if (!Double.isFinite(lenSq) || lenSq < 1e-10D) {
            return;
        }
        float invLen = (float) (1.0D / Math.sqrt(lenSq));
        float x = ax * invLen;
        float y = ay * invLen;
        float z = az * invLen;
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        float t = 1.0F - c;

        multiplyUpper3x3(
                t * x * x + c, t * x * y + s * z, t * x * z - s * y,
                t * x * y - s * z, t * y * y + c, t * y * z + s * x,
                t * x * z + s * y, t * y * z - s * x, t * z * z + c
        );
    }

    public static void rotateRadiansX(float rad) {
        if (rad == 0.0F || !Float.isFinite(rad)) {
            return;
        }
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        int o = stackTop * 16;
        for (int row = 0; row < 4; row++) {
            float m1 = STACK[o + 4 + row];
            float m2 = STACK[o + 8 + row];
            STACK[o + 4 + row] = m1 * c + m2 * s;
            STACK[o + 8 + row] = m2 * c - m1 * s;
        }
    }

    public static void rotateRadiansY(float rad) {
        if (rad == 0.0F || !Float.isFinite(rad)) {
            return;
        }
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        int o = stackTop * 16;
        for (int row = 0; row < 4; row++) {
            float m0 = STACK[o + row];
            float m2 = STACK[o + 8 + row];
            STACK[o + row] = m0 * c - m2 * s;
            STACK[o + 8 + row] = m0 * s + m2 * c;
        }
    }

    public static void rotateRadiansZ(float rad) {
        if (rad == 0.0F || !Float.isFinite(rad)) {
            return;
        }
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        int o = stackTop * 16;
        for (int row = 0; row < 4; row++) {
            float m0 = STACK[o + row];
            float m1 = STACK[o + 4 + row];
            STACK[o + row] = m0 * c + m1 * s;
            STACK[o + 4 + row] = m1 * c - m0 * s;
        }
    }

    private static void multiplyUpper3x3(
            float c0r0, float c0r1, float c0r2,
            float c1r0, float c1r1, float c1r2,
            float c2r0, float c2r1, float c2r2
    ) {
        int o = stackTop * 16;
        for (int row = 0; row < 4; row++) {
            float a0 = STACK[o + row];
            float a1 = STACK[o + 4 + row];
            float a2 = STACK[o + 8 + row];
            TMP_MAT[row] = a0 * c0r0 + a1 * c0r1 + a2 * c0r2;
            TMP_MAT[4 + row] = a0 * c1r0 + a1 * c1r1 + a2 * c1r2;
            TMP_MAT[8 + row] = a0 * c2r0 + a1 * c2r1 + a2 * c2r2;
        }
        System.arraycopy(TMP_MAT, 0, STACK, o, 12);
    }

    private static void setIdentity(int baseOffset) {
        Arrays.fill(STACK, baseOffset, baseOffset + 16, 0.0F);
        STACK[baseOffset] = 1.0F;
        STACK[baseOffset + 5] = 1.0F;
        STACK[baseOffset + 10] = 1.0F;
        STACK[baseOffset + 15] = 1.0F;
    }

    // ---- Cache de normales locales par ModelBox ----

    private static void clearNormalCache() {
        Arrays.fill(NORMAL_CACHE_KEYS, null);
        Arrays.fill(NORMAL_CACHE_QUADS, null);
        Arrays.fill(NORMAL_CACHE_VALS, null);
        Arrays.fill(NORMAL_CACHE_INVERT_MASK, 0);
    }

    private static int getNormalCacheSlot(ModelBox box) {
        int h = System.identityHashCode(box);
        return (h ^ (h >>> 9)) & NORMAL_CACHE_MASK;
    }

    private static float[] getOrBuildBoxNormals(ModelBox box, TexturedQuad[] quads, int slot) {
        int qLen = quads.length;
        if (qLen <= 0 || qLen > MAX_CACHED_QUADS_PER_BOX) {
            return null;
        }
        float[] cached = NORMAL_CACHE_VALS[slot];
        if (NORMAL_CACHE_KEYS[slot] == box
                && NORMAL_CACHE_QUADS[slot] == quads
                && cached != null
                && cached.length == qLen * 3) {
            return cached;
        }
        float[] normals = new float[qLen * 3];
        int invertMask = 0;
        for (int q = 0; q < qLen; q++) {
            TexturedQuad quad = quads[q];
            if (quad == null || quad.vertexPositions == null || quad.vertexPositions.length < 4) {
                continue;
            }
            PositionTextureVertex pv0 = quad.vertexPositions[0];
            PositionTextureVertex pv1 = quad.vertexPositions[1];
            PositionTextureVertex pv2 = quad.vertexPositions[2];
            if (pv0 == null || pv1 == null || pv2 == null) {
                continue;
            }
            Vec3 v0 = pv0.vector3D;
            Vec3 v1 = pv1.vector3D;
            Vec3 v2 = pv2.vector3D;
            if (v0 == null || v1 == null || v2 == null) {
                continue;
            }
            boolean inv = ((MixinTexturedQuadAccessor) quad).purefps$isInvertNormal();
            if (inv) {
                invertMask |= (1 << q);
            }
            computeNormalizedQuadNormal(v0, v1, v2, inv, normals, q * 3);
        }
        NORMAL_CACHE_KEYS[slot] = box;
        NORMAL_CACHE_QUADS[slot] = quads;
        NORMAL_CACHE_VALS[slot] = normals;
        NORMAL_CACHE_INVERT_MASK[slot] = invertMask;
        return normals;
    }

    private static void computeNormalizedQuadNormal(
            Vec3 v0, Vec3 v1, Vec3 v2, boolean invert, float[] out, int outOff
    ) {
        // Normale locale exacte de Vanilla TexturedQuad.draw : (v2 - v1) x (v0 - v1)
        float e1x = (float) (v2.xCoord - v1.xCoord);
        float e1y = (float) (v2.yCoord - v1.yCoord);
        float e1z = (float) (v2.zCoord - v1.zCoord);
        float e2x = (float) (v0.xCoord - v1.xCoord);
        float e2y = (float) (v0.yCoord - v1.yCoord);
        float e2z = (float) (v0.zCoord - v1.zCoord);
        float nx = e1y * e2z - e1z * e2y;
        float ny = e1z * e2x - e1x * e2z;
        float nz = e1x * e2y - e1y * e2x;
        if (invert) {
            nx = -nx;
            ny = -ny;
            nz = -nz;
        }
        double nLenSq = (double) nx * (double) nx + (double) ny * (double) ny + (double) nz * (double) nz;
        if (Double.isFinite(nLenSq) && nLenSq > 1e-12D) {
            float invN = (float) (1.0D / Math.sqrt(nLenSq));
            nx *= invN;
            ny *= invN;
            nz *= invN;
        } else if (!Double.isFinite(nLenSq)) {
            nx = 0.0F;
            ny = 1.0F;
            nz = 0.0F;
        } else {
            nx = 0.0F;
            ny = 0.0F;
            nz = 0.0F;
        }
        out[outOff] = nx;
        out[outOff + 1] = ny;
        out[outOff + 2] = nz;
    }

    // ---- Émission de géométrie ModelBox (GL_TRIANGLES indexés ou arrays fallback) ----

    public static boolean areAllStandardModelBoxes(List<ModelBox> cubes) {
        if (cubes == null || cubes.isEmpty()) {
            return true;
        }
        for (int i = 0, sz = cubes.size(); i < sz; i++) {
            ModelBox box = cubes.get(i);
            if (box == null || box.getClass() != ModelBox.class) {
                return false;
            }
        }
        return true;
    }

    /**
     * Émet tous les quads d'une cubeList dans le batch courant (transformés par la matrice CPU au sommet de pile).
     */
    public static void emitCubesTransformed(List<ModelBox> cubes, float scale) {
        emitCubesInternal(cubes, scale, true);
    }

    /**
     * Rend immédiatement une cubeList (hors batch) via le VBO GL_TRIANGLES + VAO (0 Display List GL_QUADS).
     */
    public static boolean drawCubesImmediate(List<ModelBox> cubes, float scale) {
        if (!isSupported() || !areAllStandardModelBoxes(cubes)) {
            return false;
        }
        queuedVerts = 0;
        writeByteOffset = 0;
        CPU_BUF.clear();
        batchIndexed = ensureIndexedReady();
        emitCubesInternal(cubes, scale, false);
        flush();
        return true;
    }

    private static void emitCubesInternal(List<ModelBox> cubes, float scale, boolean applyMatrix) {
        if (cubes == null || cubes.isEmpty() || !Float.isFinite(scale)) {
            return;
        }
        final boolean useIndexed = batchIndexed;
        final int vertsPerQuad = useIndexed ? 4 : 6;

        float m00 = 1.0F, m10 = 0.0F, m20 = 0.0F;
        float m01 = 0.0F, m11 = 1.0F, m21 = 0.0F;
        float m02 = 0.0F, m12 = 0.0F, m22 = 1.0F;
        float m03 = 0.0F, m13 = 0.0F, m23 = 0.0F;
        boolean hasUniformScale = false;
        float uniformInvScale = 1.0F;
        if (applyMatrix) {
            int o = stackTop * 16;
            m00 = STACK[o];      m10 = STACK[o + 1];  m20 = STACK[o + 2];
            m01 = STACK[o + 4];  m11 = STACK[o + 5];  m21 = STACK[o + 6];
            m02 = STACK[o + 8];  m12 = STACK[o + 9];  m22 = STACK[o + 10];
            m03 = STACK[o + 12]; m13 = STACK[o + 13]; m23 = STACK[o + 14];

            double c0 = (double) m00 * m00 + (double) m10 * m10 + (double) m20 * m20;
            double c1 = (double) m01 * m01 + (double) m11 * m11 + (double) m21 * m21;
            double c2 = (double) m02 * m02 + (double) m12 * m12 + (double) m22 * m22;
            if (Double.isFinite(c0) && c0 > 1e-12D
                    && Math.abs(c0 - c1) <= c0 * 1e-3D
                    && Math.abs(c0 - c2) <= c0 * 1e-3D) {
                hasUniformScale = true;
                uniformInvScale = Math.abs(c0 - 1.0D) <= 1e-3D ? 1.0F : (float) (1.0D / Math.sqrt(c0));
            }
        }

        for (int c = 0, cCount = cubes.size(); c < cCount; c++) {
            ModelBox box = cubes.get(c);
            if (box == null) {
                continue;
            }
            TexturedQuad[] quads = ((MixinModelBoxAccessor) box).purefps$getQuadList();
            if (quads == null || quads.length == 0) {
                continue;
            }
            int slot = getNormalCacheSlot(box);
            float[] boxNormals = getOrBuildBoxNormals(box, quads, slot);
            int invertMask = boxNormals != null ? NORMAL_CACHE_INVERT_MASK[slot] : 0;

            for (int q = 0; q < quads.length; q++) {
                TexturedQuad quad = quads[q];
                if (quad == null || quad.vertexPositions == null || quad.vertexPositions.length < 4) {
                    continue;
                }
                if (queuedVerts + vertsPerQuad > MAX_BATCH_VERTS) {
                    flush();
                }

                PositionTextureVertex pv0 = quad.vertexPositions[0];
                PositionTextureVertex pv1 = quad.vertexPositions[1];
                PositionTextureVertex pv2 = quad.vertexPositions[2];
                PositionTextureVertex pv3 = quad.vertexPositions[3];
                if (pv0 == null || pv1 == null || pv2 == null || pv3 == null) {
                    continue;
                }

                Vec3 v0 = pv0.vector3D;
                Vec3 v1 = pv1.vector3D;
                Vec3 v2 = pv2.vector3D;
                Vec3 v3 = pv3.vector3D;
                if (v0 == null || v1 == null || v2 == null || v3 == null) {
                    continue;
                }

                float nx, ny, nz;
                if (boxNormals != null) {
                    int nOff = q * 3;
                    boolean invNow = ((MixinTexturedQuadAccessor) quad).purefps$isInvertNormal();
                    boolean invCached = ((invertMask >>> q) & 1) != 0;
                    if (invNow != invCached) {
                        computeNormalizedQuadNormal(v0, v1, v2, invNow, boxNormals, nOff);
                        if (invNow) {
                            invertMask |= (1 << q);
                        } else {
                            invertMask &= ~(1 << q);
                        }
                        NORMAL_CACHE_INVERT_MASK[slot] = invertMask;
                    }
                    nx = boxNormals[nOff];
                    ny = boxNormals[nOff + 1];
                    nz = boxNormals[nOff + 2];
                } else {
                    float e1x = (float) (v2.xCoord - v1.xCoord);
                    float e1y = (float) (v2.yCoord - v1.yCoord);
                    float e1z = (float) (v2.zCoord - v1.zCoord);
                    float e2x = (float) (v0.xCoord - v1.xCoord);
                    float e2y = (float) (v0.yCoord - v1.yCoord);
                    float e2z = (float) (v0.zCoord - v1.zCoord);
                    nx = e1y * e2z - e1z * e2y;
                    ny = e1z * e2x - e1x * e2z;
                    nz = e1x * e2y - e1y * e2x;
                    if (((MixinTexturedQuadAccessor) quad).purefps$isInvertNormal()) {
                        nx = -nx;
                        ny = -ny;
                        nz = -nz;
                    }
                }

                if (applyMatrix) {
                    float tnx = m00 * nx + m01 * ny + m02 * nz;
                    float tny = m10 * nx + m11 * ny + m12 * nz;
                    float tnz = m20 * nx + m21 * ny + m22 * nz;
                    if (hasUniformScale) {
                        nx = tnx * uniformInvScale;
                        ny = tny * uniformInvScale;
                        nz = tnz * uniformInvScale;
                        double nLenSq = (double) nx * nx + (double) ny * ny + (double) nz * nz;
                        // Garde contre un cisaillement éventuel malgré des colonnes de même longueur
                        if (Math.abs(nLenSq - 1.0D) > 2e-3D) {
                            if (Double.isFinite(nLenSq) && nLenSq > 1e-12D) {
                                float invN = (float) (1.0D / Math.sqrt(nLenSq));
                                nx *= invN;
                                ny *= invN;
                                nz *= invN;
                            } else if (!Double.isFinite(nLenSq)) {
                                nx = 0.0F;
                                ny = 1.0F;
                                nz = 0.0F;
                            }
                        }
                    } else {
                        nx = tnx;
                        ny = tny;
                        nz = tnz;
                        double nLenSq = (double) nx * nx + (double) ny * ny + (double) nz * nz;
                        if (Double.isFinite(nLenSq) && nLenSq > 1e-12D) {
                            float invN = (float) (1.0D / Math.sqrt(nLenSq));
                            nx *= invN;
                            ny *= invN;
                            nz *= invN;
                        } else if (!Double.isFinite(nLenSq)) {
                            nx = 0.0F;
                            ny = 1.0F;
                            nz = 0.0F;
                        }
                    }
                } else if (boxNormals == null) {
                    double nLenSq = (double) nx * nx + (double) ny * ny + (double) nz * nz;
                    if (Double.isFinite(nLenSq) && nLenSq > 1e-12D) {
                        float invN = (float) (1.0D / Math.sqrt(nLenSq));
                        nx *= invN;
                        ny *= invN;
                        nz *= invN;
                    } else if (!Double.isFinite(nLenSq)) {
                        nx = 0.0F;
                        ny = 1.0F;
                        nz = 0.0F;
                    }
                }

                float lx0 = (float) v0.xCoord * scale, ly0 = (float) v0.yCoord * scale, lz0 = (float) v0.zCoord * scale;
                float lx1 = (float) v1.xCoord * scale, ly1 = (float) v1.yCoord * scale, lz1 = (float) v1.zCoord * scale;
                float lx2 = (float) v2.xCoord * scale, ly2 = (float) v2.yCoord * scale, lz2 = (float) v2.zCoord * scale;
                float lx3 = (float) v3.xCoord * scale, ly3 = (float) v3.yCoord * scale, lz3 = (float) v3.zCoord * scale;

                if (applyMatrix) {
                    float wx0 = m00 * lx0 + m01 * ly0 + m02 * lz0 + m03;
                    float wy0 = m10 * lx0 + m11 * ly0 + m12 * lz0 + m13;
                    float wz0 = m20 * lx0 + m21 * ly0 + m22 * lz0 + m23;
                    float wx1 = m00 * lx1 + m01 * ly1 + m02 * lz1 + m03;
                    float wy1 = m10 * lx1 + m11 * ly1 + m12 * lz1 + m13;
                    float wz1 = m20 * lx1 + m21 * ly1 + m22 * lz1 + m23;
                    float wx2 = m00 * lx2 + m01 * ly2 + m02 * lz2 + m03;
                    float wy2 = m10 * lx2 + m11 * ly2 + m12 * lz2 + m13;
                    float wz2 = m20 * lx2 + m21 * ly2 + m22 * lz2 + m23;
                    float wx3 = m00 * lx3 + m01 * ly3 + m02 * lz3 + m03;
                    float wy3 = m10 * lx3 + m11 * ly3 + m12 * lz3 + m13;
                    float wz3 = m20 * lx3 + m21 * ly3 + m22 * lz3 + m23;
                    if (useIndexed) {
                        putIndexedQuad(
                                wx0, wy0, wz0, pv0.texturePositionX, pv0.texturePositionY,
                                wx1, wy1, wz1, pv1.texturePositionX, pv1.texturePositionY,
                                wx2, wy2, wz2, pv2.texturePositionX, pv2.texturePositionY,
                                wx3, wy3, wz3, pv3.texturePositionX, pv3.texturePositionY,
                                nx, ny, nz
                        );
                    } else {
                        putTriQuad(
                                wx0, wy0, wz0, pv0.texturePositionX, pv0.texturePositionY,
                                wx1, wy1, wz1, pv1.texturePositionX, pv1.texturePositionY,
                                wx2, wy2, wz2, pv2.texturePositionX, pv2.texturePositionY,
                                wx3, wy3, wz3, pv3.texturePositionX, pv3.texturePositionY,
                                nx, ny, nz
                        );
                    }
                } else {
                    if (useIndexed) {
                        putIndexedQuad(
                                lx0, ly0, lz0, pv0.texturePositionX, pv0.texturePositionY,
                                lx1, ly1, lz1, pv1.texturePositionX, pv1.texturePositionY,
                                lx2, ly2, lz2, pv2.texturePositionX, pv2.texturePositionY,
                                lx3, ly3, lz3, pv3.texturePositionX, pv3.texturePositionY,
                                nx, ny, nz
                        );
                    } else {
                        putTriQuad(
                                lx0, ly0, lz0, pv0.texturePositionX, pv0.texturePositionY,
                                lx1, ly1, lz1, pv1.texturePositionX, pv1.texturePositionY,
                                lx2, ly2, lz2, pv2.texturePositionX, pv2.texturePositionY,
                                lx3, ly3, lz3, pv3.texturePositionX, pv3.texturePositionY,
                                nx, ny, nz
                        );
                    }
                }
            }
        }
    }

    private static void putIndexedQuad(
            float x0, float y0, float z0, float u0, float v0,
            float x1, float y1, float z1, float u1, float v1,
            float x2, float y2, float z2, float u2, float v2,
            float x3, float y3, float z3, float u3, float v3,
            float nx, float ny, float nz
    ) {
        int off = writeByteOffset;
        ByteBuffer b = CPU_BUF;
        if (off < 0 || off + INDEXED_QUAD_BYTES > b.capacity()) {
            return;
        }
        if (off + INDEXED_QUAD_BYTES > b.limit()) {
            b.clear();
        }
        // Ordre {0, 1, 2, 2, 3, 0} identique à QuadIndexBuffer
        putVert(b, off,      x0, y0, z0, u0, v0, nx, ny, nz);
        putVert(b, off + 32, x1, y1, z1, u1, v1, nx, ny, nz);
        putVert(b, off + 64, x2, y2, z2, u2, v2, nx, ny, nz);
        putVert(b, off + 96, x3, y3, z3, u3, v3, nx, ny, nz);

        writeByteOffset = off + INDEXED_QUAD_BYTES;
        queuedVerts += 4;
    }

    private static void putTriQuad(
            float x0, float y0, float z0, float u0, float v0,
            float x1, float y1, float z1, float u1, float v1,
            float x2, float y2, float z2, float u2, float v2,
            float x3, float y3, float z3, float u3, float v3,
            float nx, float ny, float nz
    ) {
        int off = writeByteOffset;
        ByteBuffer b = CPU_BUF;
        if (off < 0 || off + ARRAY_QUAD_BYTES > b.capacity()) {
            return;
        }
        if (off + ARRAY_QUAD_BYTES > b.limit()) {
            b.clear();
        }
        // Triangle 1 : 0, 1, 2
        putVert(b, off,       x0, y0, z0, u0, v0, nx, ny, nz);
        putVert(b, off + 32,  x1, y1, z1, u1, v1, nx, ny, nz);
        putVert(b, off + 64,  x2, y2, z2, u2, v2, nx, ny, nz);
        // Triangle 2 : 2, 3, 0
        putVert(b, off + 96,  x2, y2, z2, u2, v2, nx, ny, nz);
        putVert(b, off + 128, x3, y3, z3, u3, v3, nx, ny, nz);
        putVert(b, off + 160, x0, y0, z0, u0, v0, nx, ny, nz);

        writeByteOffset = off + ARRAY_QUAD_BYTES;
        queuedVerts += 6;
    }

    /**
     * Utilitaire de test unitaire sans contexte OpenGL : émet N quads indexés sur CPU_BUF puis
     * simule le découpage limit(byteLen) d'un flush afin de vérifier la réinitialisation du tampon.
     * Retourne le nombre d'indices triangles rendus (quadCount * 6) pour compatibilité contractuelle.
     */
    public static int emitQuadsAndSimulateFlushForTest(int quadCount, boolean leaveShrunkLimitBeforeEmit) {
        queuedVerts = 0;
        writeByteOffset = 0;
        if (!leaveShrunkLimitBeforeEmit) {
            CPU_BUF.clear();
        }
        for (int i = 0; i < quadCount; i++) {
            putIndexedQuad(
                    0.0F, 0.0F, 0.0F, 0.0F, 0.0F,
                    1.0F, 0.0F, 0.0F, 1.0F, 0.0F,
                    1.0F, 1.0F, 0.0F, 1.0F, 1.0F,
                    0.0F, 1.0F, 0.0F, 0.0F, 1.0F,
                    0.0F, 0.0F, 1.0F
            );
        }
        int verts = queuedVerts;
        int byteLen = writeByteOffset;
        CPU_BUF.position(0);
        CPU_BUF.limit(byteLen);
        queuedVerts = 0;
        writeByteOffset = 0;
        if (!leaveShrunkLimitBeforeEmit) {
            CPU_BUF.clear();
        }
        return QuadIndexBuffer.quadVertexCountToIndexCount(verts);
    }

    private static void putVert(
            ByteBuffer b, int off,
            float x, float y, float z,
            float u, float v,
            float nx, float ny, float nz
    ) {
        b.putFloat(off, x);
        b.putFloat(off + 4, y);
        b.putFloat(off + 8, z);
        b.putFloat(off + 12, u);
        b.putFloat(off + 16, v);
        b.putFloat(off + 20, nx);
        b.putFloat(off + 24, ny);
        b.putFloat(off + 28, nz);
    }

    private static void enableClientPointers(long baseOffsetBytes) {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseOffsetBytes);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseOffsetBytes + 12L);
        GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, baseOffsetBytes + 20L);
    }

    private static void disableClientPointers() {
        GL11.glDisableClientState(GL11.GL_NORMAL_ARRAY);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
    }

    private static boolean syncRingVao(int vboId, int generation, int eboId, boolean indexed) {
        if (!vaoSupported || vboId <= 0) {
            return false;
        }
        if (indexed && (!gl32Supported || eboId <= 0)) {
            return false;
        }
        if (ringVaoId > 0
                && vaoRingGeneration == generation
                && vaoIndexed == indexed
                && (!indexed || vaoEboId == eboId)) {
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
            if (indexed) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            } else {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            enableClientPointers(0L);
            vaoRingGeneration = generation;
            vaoEboId = indexed ? eboId : -1;
            vaoIndexed = indexed;
            return true;
        } catch (RuntimeException | Error ignored) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
                vaoBound = false;
            }
            GlStateCache.onVaoDeleted(ringVaoId);
            ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
            vaoRingGeneration = -1;
            vaoEboId = -1;
            vaoIndexed = false;
            if (ignored instanceof VirtualMachineError) {
                throw (VirtualMachineError) ignored;
            }
            return false;
        } finally {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
            }
            if (arrayBound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
        }
    }

    private static void drawIndexedBaseVertexSlices(int firstVert, int vertexCount) {
        int remaining = vertexCount;
        int baseVert = firstVert;
        while (remaining > 0) {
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

    private static void drawIndexedNonVao(int vboId, int eboId, int firstVert, int vertexCount, boolean alreadyBound) {
        GlStateCache.unbindVertexArray();
        if (!alreadyBound) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        }
        boolean eboBound = false;
        boolean clientEnabled = false;
        try {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            eboBound = true;
            if (gl32Supported) {
                enableClientPointers(0L);
                clientEnabled = true;
                drawIndexedBaseVertexSlices(firstVert, vertexCount);
            } else {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
                clientEnabled = true;
                int remaining = vertexCount;
                int curVert = firstVert;
                while (remaining > 0) {
                    int sliceVerts = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                            ? QuadIndexBuffer.MAX_USHORT_VERTICES
                            : remaining;
                    long baseByteOff = (long) curVert * VERTEX_STRIDE;
                    GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff);
                    GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 12L);
                    GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 20L);
                    int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(sliceVerts);
                    if (idxCount > 0) {
                        GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
                    }
                    curVert += sliceVerts;
                    remaining -= sliceVerts;
                }
            }
        } finally {
            if (clientEnabled) {
                disableClientPointers();
            }
            if (eboBound) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static void drawNonVao(int vboId, int firstVert, int count, boolean alreadyBound) {
        GlStateCache.unbindVertexArray();
        if (!alreadyBound) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        }
        try {
            enableClientPointers(0L);
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, count);
            } finally {
                disableClientPointers();
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    public static void flush() {
        clearLastSlice();
        if (batchDepth > 0) {
            sliceOverflowFlushes++;
        }
        int count = queuedVerts;
        if (count <= 0) {
            CPU_BUF.clear();
            return;
        }
        int byteLen = writeByteOffset;
        queuedVerts = 0;
        writeByteOffset = 0;

        if (!isSupported()) {
            CPU_BUF.clear();
            return;
        }

        final boolean useIndexed = batchIndexed;
        if (useIndexed) {
            count &= ~3;
            if (count <= 0) {
                CPU_BUF.clear();
                return;
            }
        }

        CPU_BUF.position(0);
        CPU_BUF.limit(byteLen);

        try {
            int eboId = -1;
            if (useIndexed) {
                // Prépare l'EBO hors VAO pour éviter toute pollution d'un VAO actif
                int eboCap = Math.min(Math.max(count, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
                eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
                if (eboId <= 0) {
                    indexedSupported = false;
                    return;
                }
            }

            boolean wantVao = vaoSupported && (!useIndexed || gl32Supported);
            boolean keepBound = !wantVao;
            long byteOff = RING.upload(CPU_BUF, byteLen, keepBound);
            if (byteOff < 0L) {
                if (RING.isFailed()) {
                    glFailed = true;
                }
                return;
            }
            int firstVert = (int) (byteOff / VERTEX_STRIDE);

            if (wantVao && syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId, useIndexed)) {
                GlStateCache.bindVertexArray(ringVaoId);
                try {
                    if (useIndexed) {
                        drawIndexedBaseVertexSlices(firstVert, count);
                    } else {
                        GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, count);
                    }
                } finally {
                    GlStateCache.unbindVertexArray();
                }
            } else if (useIndexed) {
                drawIndexedNonVao(RING.getBufferId(), eboId, firstVert, count, keepBound);
            } else {
                drawNonVao(RING.getBufferId(), firstVert, count, keepBound);
            }
        } finally {
            CPU_BUF.clear();
        }
    }

    public static void cleanup() {
        abortBatch();
        GlStateCache.onVaoDeleted(ringVaoId);
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        vaoIndexed = false;
        RING.destroy();
        clearNormalCache();
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        gl32Supported = false;
        indexedSupported = false;
        glFailed = false;
    }
}
