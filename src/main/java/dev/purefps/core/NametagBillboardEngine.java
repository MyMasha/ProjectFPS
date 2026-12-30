package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.entity.Entity;
import net.minecraft.world.World;
import org.lwjgl.opengl.ARBMultiDrawIndirect;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * Moteur GPU Billboard (#version 120, OpenGL 2.1–4.6 & Mesa3D Zink) + StaticHologramArena + ParsedLabelCache :
 * - Chaque sommet (32 octets) stocke (anchorX, anchorY, anchorZ, u, v, localPxX, localPxY, rgba).
 * - Le vertex shader projette directement sur GPU :
 *     worldPos = (anchor - uViewRel) + uCamRight * localX + uCamDown * localY + uCamNormal * uZOffset
 *   -> invariant à 360° Freelook (seuls les uniforms caméra changent, 0 octet ré-uploadé pour les hologrammes statiques !).
 * - Tier A (StaticHologramArena) : arènes VBO statiques persistantes par (pass, texId) avec FreeRangeAllocator,
 *   fusion de plages contiguës et glMultiDrawElementsIndirect / glDrawElementsBaseVertex (~1 draw call/bucket).
 * - Tier B (ParsedLabelCache + Ring VBO persistant 3 Mo x 3) : cache 2-way zéro-alloc des quads locaux pré-parsés
 *   pour les joueurs mobiles / entités dynamiques (0 appel FontRenderer.drawString* au hit).
 * - Fallback transparent vers FastNametagRenderer / FastFontBatcher si OpenGL < 2.1, shader indisponible,
 *   texte obfusqué §k, police custom/Bidi ou échec de capture.
 */
public final class NametagBillboardEngine {

    // Format sommet (32 octets) : XYZ ancre (12) + UV+LocalXY (16) + RGBA (4)
    public static final int VERTEX_STRIDE_BYTES = 32;
    private static final int VERTS_PER_QUAD = 4;
    private static final int MAX_QUADS_PER_DRAW = QuadIndexBuffer.MAX_USHORT_QUADS; // 16 384 quads = 65 536 sommets

    static final int PASS_BG = 0;
    static final int PASS_SHADOW_TEX = 1;
    static final int PASS_SHADOW_DECOR = 2;
    static final int PASS_FG_TEX = 3;
    static final int PASS_FG_DECOR = 4;

    private static final boolean IS_LITTLE_ENDIAN = (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);
    private static final int BG_RGBA_PACKED = packRgbaBytes(0, 0, 0, 63);
    private static final float SNEAK_Y_OFFSET = 9.374999F;

    private static final double ORIGIN_RECENTER_DIST = 4096.0D;
    private static final int STATIC_IDLE_EVICT_FRAMES = 600;
    private static final int STATIC_SWEEP_INTERVAL_FRAMES = 120;
    private static final int STATIC_DEMOTE_MUTATION_LIMIT = 4;
    private static final int STATIC_DEMOTE_WINDOW_FRAMES = 120;
    private static final int MAX_STATIC_TEXT_LEN = 192;
    private static final int MAX_BUCKETS_PER_PASS = 16;

    // Ring dynamique persistant (3 Mo/région x 3 = 9 Mo) -> zéro stall glClientWaitSync
    private static final int DYNAMIC_RING_VERTS = 98304;
    private static final int DYNAMIC_RING_BYTES = DYNAMIC_RING_VERTS * VERTEX_STRIDE_BYTES;

    // Ring de commandes indirectes MDI (20 octets/cmd x 4096 = 80 Ko/région x 3 = 240 Ko)
    private static final int INDIRECT_CMD_BYTES = 20;
    private static final int INDIRECT_RING_CMDS = 4096;
    private static final int INDIRECT_RING_BYTES = INDIRECT_RING_CMDS * INDIRECT_CMD_BYTES;

    private static final String VS_SRC =
            "#version 120\n"
            + "uniform vec3 uViewRel;\n"
            + "uniform vec3 uCamRight;\n"
            + "uniform vec3 uCamDown;\n"
            + "uniform vec3 uCamNormal;\n"
            + "uniform float uZOffset;\n"
            + "varying vec2 vUv;\n"
            + "varying vec4 vColor;\n"
            + "void main() {\n"
            + "    vec3 rel = gl_Vertex.xyz - uViewRel;\n"
            + "    vec3 worldPos = rel\n"
            + "        + uCamRight  * gl_MultiTexCoord0.z\n"
            + "        + uCamDown   * gl_MultiTexCoord0.w\n"
            + "        + uCamNormal * uZOffset;\n"
            + "    gl_Position = gl_ModelViewProjectionMatrix * vec4(worldPos, 1.0);\n"
            + "    vUv = gl_MultiTexCoord0.xy;\n"
            + "    vColor = gl_Color;\n"
            + "}\n";

    private static final String FS_SRC =
            "#version 120\n"
            + "uniform sampler2D uFontTex;\n"
            + "uniform int uTextured;\n"
            + "varying vec2 vUv;\n"
            + "varying vec4 vColor;\n"
            + "void main() {\n"
            + "    vec4 col = (uTextured != 0) ? (texture2D(uFontTex, vUv) * vColor) : vColor;\n"
            + "    if (col.a <= 0.1) discard;\n"
            + "    gl_FragColor = col;\n"
            + "}\n";

    // =========================================================================
    // État GPU / Shader / Capacités GL
    // =========================================================================
    private static int glState = 0; // 0=inconnu, 1=prêt, -1=indisponible
    private static boolean hasVaoBaseVertex = false;
    private static boolean hasGL31Copy = false;
    private static boolean hasGL43Indirect = false;
    private static boolean hasArbIndirect = false;
    private static boolean indirectRingFailed = false;
    private static boolean dynamicRingFailed = false;

    private static int programId = 0;
    private static int uViewRelLoc = -1;
    private static int uCamRightLoc = -1;
    private static int uCamDownLoc = -1;
    private static int uCamNormalLoc = -1;
    private static int uZOffsetLoc = -1;
    private static int uTexturedLoc = -1;

    private static float cachedViewRelX = Float.NaN;
    private static float cachedViewRelY = Float.NaN;
    private static float cachedViewRelZ = Float.NaN;
    private static float cachedZOffset = Float.NaN;
    private static int cachedTextured = Integer.MIN_VALUE;

    private static final PersistentRingBuffer DYNAMIC_RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, DYNAMIC_RING_BYTES, VERTEX_STRIDE_BYTES);
    private static int dynamicVaoId = -1;
    private static int dynamicVaoRingGen = -1;
    private static int dynamicVaoEboId = -1;

    private static final PersistentRingBuffer INDIRECT_RING =
            new PersistentRingBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, INDIRECT_RING_BYTES, INDIRECT_CMD_BYTES);
    private static ByteBuffer indirectScratchBuf = null;
    private static ByteBuffer uploadScratchBuf = null;

    // File de destruction différée (3 frames) pour les VBO statiques redimensionnés
    private static int[] retiredVboIds = new int[16];
    private static int[] retiredVboFrames = new int[16];
    private static int retiredVboCount = 0;

    // =========================================================================
    // Suivi du contexte monde / police / config pour invalidation instantanée
    // =========================================================================
    private static int frameId = 1;
    private static int lastSweepFrame = 0;
    private static World lastWorld = null;
    private static FontRenderer lastFontRenderer = null;
    private static boolean lastUnicodeFlag = false;
    private static boolean lastBidiFlag = false;
    private static boolean lastNickEnabled = false;
    private static String lastNickReplacement = null;
    private static String lastNickUsername = null;
    private static boolean lastStaticShadow = false;
    private static boolean lastStaticTransparentBg = false;
    private static int fontAtlasVersion = 0;
    private static int cachedFontAtlasVersion = -1;

    private static boolean originInitialized = false;
    private static double originX = 0.0D;
    private static double originY = 0.0D;
    private static double originZ = 0.0D;

    private static final FastNametagRenderer.BillboardBasis SHADER_BASIS = new FastNametagRenderer.BillboardBasis();

    // Indices des entrées à renvoyer au chemin de repli (ex: §k obfusqué)
    private static int[] fallbackIndices = new int[32];
    private static int fallbackCount = 0;

    // =========================================================================
    // Tier B : ParsedLabelCache (cache 2-way 512 entrées zéro-alloc au hit)
    // =========================================================================
    static final class QuadRun {
        final int passKind;
        final int texId;
        final int quadCount;
        // 10 floats par quad : x0Top, x0Bot, x1Top, x1Bot, y0, y1, u0, v0, u1, v1
        final float[] geom;
        final int[] rgba;

        QuadRun(int passKind, int texId, int quadCount, float[] geom, int[] rgba) {
            this.passKind = passKind;
            this.texId = texId;
            this.quadCount = quadCount;
            this.geom = geom;
            this.rgba = rgba;
        }
    }

    static final class ParsedLabel {
        final String text;
        final boolean shadow;
        final boolean sneaking;
        final int yOffset;
        final int halfWidth;
        final QuadRun[] runs;

        ParsedLabel(String text, boolean shadow, boolean sneaking, int yOffset, int halfWidth, QuadRun[] runs) {
            this.text = text;
            this.shadow = shadow;
            this.sneaking = sneaking;
            this.yOffset = yOffset;
            this.halfWidth = halfWidth;
            this.runs = runs;
        }
    }

    private static final int LABEL_CACHE_SIZE = 512;
    private static final int LABEL_CACHE_MASK = LABEL_CACHE_SIZE - 1;
    private static final ParsedLabel[] LABEL_CACHE = new ParsedLabel[LABEL_CACHE_SIZE];

    // Collecteur réutilisable pour FastFontBatcher Capture Mode (zéro alloc pendant la capture)
    private static final class CaptureRunScratch {
        int texId = -1;
        int quadCount = 0;
        float[] geom = new float[64 * 10];
        int[] rgba = new int[64];

        void reset(int texId) {
            this.texId = texId;
            this.quadCount = 0;
        }

        void append(float x0Top, float x0Bot, float x1Top, float x1Bot,
                    float y0, float y1, float u0, float v0, float u1, float v1, int packedRgba) {
            int q = this.quadCount;
            if (q >= this.rgba.length) {
                int newCap = this.rgba.length << 1;
                this.rgba = Arrays.copyOf(this.rgba, newCap);
                this.geom = Arrays.copyOf(this.geom, newCap * 10);
            }
            int gOff = q * 10;
            this.geom[gOff] = x0Top;
            this.geom[gOff + 1] = x0Bot;
            this.geom[gOff + 2] = x1Top;
            this.geom[gOff + 3] = x1Bot;
            this.geom[gOff + 4] = y0;
            this.geom[gOff + 5] = y1;
            this.geom[gOff + 6] = u0;
            this.geom[gOff + 7] = v0;
            this.geom[gOff + 8] = u1;
            this.geom[gOff + 9] = v1;
            this.rgba[q] = packedRgba;
            this.quadCount = q + 1;
        }

        QuadRun freeze(int passKind) {
            int q = this.quadCount;
            return new QuadRun(passKind, this.texId, q, Arrays.copyOf(this.geom, q * 10), Arrays.copyOf(this.rgba, q));
        }
    }

    private static final class CaptureCollector implements FastFontBatcher.GlyphCaptureSink {
        final CaptureRunScratch[] shadowTex = allocateScratchRuns();
        final CaptureRunScratch[] fgTex = allocateScratchRuns();
        final CaptureRunScratch shadowDecor = new CaptureRunScratch();
        final CaptureRunScratch fgDecor = new CaptureRunScratch();
        int shadowTexCount = 0;
        int fgTexCount = 0;
        float yShift = 0.0F;
        boolean overflow = false;

        private static CaptureRunScratch[] allocateScratchRuns() {
            CaptureRunScratch[] arr = new CaptureRunScratch[MAX_BUCKETS_PER_PASS];
            for (int i = 0; i < arr.length; i++) {
                arr[i] = new CaptureRunScratch();
            }
            return arr;
        }

        void reset(float yShift) {
            this.shadowTexCount = 0;
            this.fgTexCount = 0;
            this.shadowDecor.reset(0);
            this.fgDecor.reset(0);
            this.yShift = yShift;
            this.overflow = false;
        }

        @Override
        public void onGlyphQuad(
                int texId, boolean shadow,
                float x0Top, float x0Bot, float x1Top, float x1Bot,
                float y0, float y1,
                float u0, float v0, float u1, float v1,
                int rgba
        ) {
            if (this.overflow || texId <= 0) {
                this.overflow = true;
                return;
            }
            CaptureRunScratch[] bank = shadow ? this.shadowTex : this.fgTex;
            int count = shadow ? this.shadowTexCount : this.fgTexCount;
            CaptureRunScratch target = null;
            for (int i = 0; i < count; i++) {
                if (bank[i].texId == texId) {
                    target = bank[i];
                    break;
                }
            }
            if (target == null) {
                if (count >= bank.length) {
                    this.overflow = true;
                    return;
                }
                target = bank[count];
                target.reset(texId);
                if (shadow) {
                    this.shadowTexCount = count + 1;
                } else {
                    this.fgTexCount = count + 1;
                }
            }
            target.append(x0Top, x0Bot, x1Top, x1Bot, y0 + this.yShift, y1 + this.yShift, u0, v0, u1, v1, rgba);
        }

        @Override
        public void onDecorQuad(boolean shadow, float x0, float y0, float x1, float y1, int rgba) {
            if (this.overflow) {
                return;
            }
            CaptureRunScratch target = shadow ? this.shadowDecor : this.fgDecor;
            target.append(x0, x0, x1, x1, y0 + this.yShift, y1 + this.yShift, 0.0F, 0.0F, 0.0F, 0.0F, rgba);
        }

        QuadRun[] buildRuns() {
            if (this.overflow) {
                return null;
            }
            int total = this.shadowTexCount + (this.shadowDecor.quadCount > 0 ? 1 : 0)
                    + this.fgTexCount + (this.fgDecor.quadCount > 0 ? 1 : 0);
            if (total == 0) {
                return EMPTY_RUNS;
            }
            QuadRun[] out = new QuadRun[total];
            int idx = 0;
            for (int i = 0; i < this.shadowTexCount; i++) {
                out[idx++] = this.shadowTex[i].freeze(PASS_SHADOW_TEX);
            }
            if (this.shadowDecor.quadCount > 0) {
                out[idx++] = this.shadowDecor.freeze(PASS_SHADOW_DECOR);
            }
            for (int i = 0; i < this.fgTexCount; i++) {
                out[idx++] = this.fgTex[i].freeze(PASS_FG_TEX);
            }
            if (this.fgDecor.quadCount > 0) {
                out[idx++] = this.fgDecor.freeze(PASS_FG_DECOR);
            }
            return out;
        }
    }

    private static final QuadRun[] EMPTY_RUNS = new QuadRun[0];
    private static final CaptureCollector CAPTURE_COLLECTOR = new CaptureCollector();

    // =========================================================================
    // Tier A : StaticHologramArena (VBO statiques par (pass, texId) + table O(1))
    // =========================================================================
    static final class StaticArenaBucket {
        final int passKind;
        final int texId;
        final int initialCapVerts;
        final FreeRangeAllocator allocator = new FreeRangeAllocator();

        int vboId = -1;
        int vaoId = -1;
        int vaoVboId = -1;
        int vaoEboId = -1;
        int capacityVerts = 0;

        int[] batchFirst = new int[256];
        int[] batchCount = new int[256];
        int batchSize = 0;

        // Cache MDI des commandes indirectes
        int[] cachedFirst = null;
        int[] cachedCount = null;
        int cachedSize = 0;
        long cachedIndirectOffset = -1L;
        int cachedRingBufId = -1;
        int cachedRingGen = -1;
        int cachedRingRegion = -1;
        int cachedRingEpoch = -1;

        StaticArenaBucket(int passKind, int texId, int initialCapVerts) {
            this.passKind = passKind;
            this.texId = texId;
            this.initialCapVerts = initialCapVerts;
        }

        void addDrawRange(int firstVert, int vertCount) {
            int vc = vertCount & ~3;
            if (firstVert < 0 || vc <= 0) {
                return;
            }
            if (this.batchSize > 0) {
                int last = this.batchSize - 1;
                int prevFirst = this.batchFirst[last];
                int prevCount = this.batchCount[last];
                if (prevFirst + prevCount == firstVert
                        && (long) prevCount + (long) vc <= (long) QuadIndexBuffer.MAX_USHORT_VERTICES) {
                    this.batchCount[last] = prevCount + vc;
                    return;
                }
            }
            if (this.batchSize >= this.batchFirst.length) {
                int newCap = this.batchFirst.length << 1;
                this.batchFirst = Arrays.copyOf(this.batchFirst, newCap);
                this.batchCount = Arrays.copyOf(this.batchCount, newCap);
            }
            this.batchFirst[this.batchSize] = firstVert;
            this.batchCount[this.batchSize] = vc;
            this.batchSize++;
        }

        void invalidateIndirectCache() {
            this.cachedSize = 0;
            this.cachedIndirectOffset = -1L;
            this.cachedRingBufId = -1;
            this.cachedRingGen = -1;
            this.cachedRingRegion = -1;
            this.cachedRingEpoch = -1;
        }

        boolean matchesCachedIndirect(PersistentRingBuffer ring) {
            int n = this.batchSize;
            if (n <= 0 || n != this.cachedSize || this.cachedIndirectOffset < 0L
                    || !ring.isPersistent()
                    || this.cachedFirst == null || this.cachedCount == null) {
                return false;
            }
            if (ring.getBufferId() != this.cachedRingBufId
                    || ring.getGeneration() != this.cachedRingGen
                    || ring.getRegionEpoch(this.cachedRingRegion) != this.cachedRingEpoch) {
                return false;
            }
            for (int i = 0; i < n; i++) {
                if (this.batchFirst[i] != this.cachedFirst[i] || this.batchCount[i] != this.cachedCount[i]) {
                    return false;
                }
            }
            return true;
        }

        void storeCachedIndirect(int n, long offset, PersistentRingBuffer ring) {
            if (!ring.isPersistent()) {
                this.invalidateIndirectCache();
                return;
            }
            if (this.cachedFirst == null || this.cachedFirst.length < n) {
                int cap = Math.max(256, Integer.highestOneBit(Math.max(1, n - 1)) << 1);
                this.cachedFirst = new int[cap];
                this.cachedCount = new int[cap];
            }
            System.arraycopy(this.batchFirst, 0, this.cachedFirst, 0, n);
            System.arraycopy(this.batchCount, 0, this.cachedCount, 0, n);
            this.cachedSize = n;
            this.cachedIndirectOffset = offset;
            this.cachedRingBufId = ring.getBufferId();
            this.cachedRingGen = ring.getGeneration();
            this.cachedRingRegion = ring.getRegionIndex();
            this.cachedRingEpoch = ring.getRegionEpoch(this.cachedRingRegion);
        }

        boolean ensureCapacity(int requiredVerts, int prevHwm) {
            if (requiredVerts <= this.capacityVerts && this.vboId > 0) {
                return true;
            }
            int newCap = Math.max(this.initialCapVerts, Math.max(this.capacityVerts << 1, (requiredVerts + 1023) & ~1023));
            if (newCap < requiredVerts) {
                return false;
            }
            GlStateCache.unbindVertexArray();
            int newVbo = OpenGlHelper.glGenBuffers();
            if (newVbo <= 0) {
                return false;
            }
            boolean arrayBound = false;
            boolean copyBound = false;
            boolean ok = false;
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
                arrayBound = true;
                GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE_BYTES, GL15.GL_STATIC_DRAW);
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                arrayBound = false;

                int oldVbo = this.vboId;
                int validVerts = Math.max(0, Math.min(prevHwm, this.capacityVerts));
                long copyBytes = (long) validVerts * VERTEX_STRIDE_BYTES;
                if (oldVbo > 0 && copyBytes > 0L) {
                    if (hasGL31Copy) {
                        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, oldVbo);
                        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
                        copyBound = true;
                        GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0L, 0L, copyBytes);
                    } else {
                        int chunkCap = (int) Math.min(copyBytes, 1024L * 1024L);
                        ByteBuffer tmp = ByteBuffer.allocateDirect(chunkCap).order(ByteOrder.nativeOrder());
                        long off = 0L;
                        while (off < copyBytes) {
                            int step = (int) Math.min((long) chunkCap, copyBytes - off);
                            tmp.position(0);
                            tmp.limit(step);
                            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, oldVbo);
                            arrayBound = true;
                            GL15.glGetBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, off, tmp);
                            tmp.position(0);
                            tmp.limit(step);
                            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
                            GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, off, tmp);
                            off += step;
                        }
                    }
                }
                ok = true;
                this.vboId = newVbo;
                this.capacityVerts = newCap;
                this.vaoVboId = -1;
                this.invalidateIndirectCache();
                if (oldVbo > 0) {
                    scheduleVboRetire(oldVbo);
                }
                return true;
            } catch (RuntimeException | Error t) {
                if (!ok) {
                    GlStateCache.deleteBufferSafe(newVbo);
                }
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
                if (arrayBound) {
                    try {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
        }

        boolean uploadSlice(int firstVert, ByteBuffer src, int vertCount) {
            if (this.vboId <= 0 || firstVert < 0 || vertCount <= 0) {
                return false;
            }
            int byteLen = vertCount * VERTEX_STRIDE_BYTES;
            src.position(0);
            src.limit(byteLen);
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, this.vboId);
            try {
                GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, (long) firstVert * VERTEX_STRIDE_BYTES, src);
            } finally {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                src.clear();
            }
            return true;
        }

        boolean ensureVao(int eboId) {
            if (!hasVaoBaseVertex || this.vboId <= 0 || eboId <= 0) {
                return false;
            }
            if (this.vaoId > 0 && this.vaoVboId == this.vboId && this.vaoEboId == eboId) {
                return true;
            }
            int configured = configureBillboardVao(this.vaoId, this.vboId, eboId);
            if (configured <= 0) {
                return false;
            }
            this.vaoId = configured;
            this.vaoVboId = this.vboId;
            this.vaoEboId = eboId;
            return true;
        }

        void resetAllocationsKeepBuffer() {
            this.allocator.reset();
            this.batchSize = 0;
            this.invalidateIndirectCache();
        }

        void destroyGl() {
            this.allocator.reset();
            this.batchSize = 0;
            this.invalidateIndirectCache();
            GlStateCache.onVaoDeleted(this.vaoId);
            this.vaoId = GlStateCache.deleteVaoSafe(this.vaoId);
            this.vaoVboId = -1;
            this.vaoEboId = -1;
            this.vboId = GlStateCache.deleteBufferSafe(this.vboId);
            this.capacityVerts = 0;
        }
    }

    private static final class StaticSlot {
        int entityId;
        Entity entityRef;
        double wx;
        double wy;
        double wz;
        String lastText;
        boolean lastSneaking;
        int lastYOffset;
        int lastSeenFrame;
        int firstMutationFrame;
        int mutationCount;
        boolean demotedToDynamic;

        int bgFirstVert = -1;
        int bgVertCount = 0;
        int bgAllocVerts = 0;

        int sliceCount = 0;
        StaticArenaBucket[] sliceBuckets = new StaticArenaBucket[4];
        int[] sliceFirst = new int[4];
        int[] sliceCountVerts = new int[4];
        int[] sliceAllocVerts = new int[4];

        void releaseSlices() {
            if (this.bgFirstVert >= 0 && this.bgAllocVerts > 0 && staticBgBucket != null) {
                staticBgBucket.allocator.free(this.bgFirstVert, this.bgAllocVerts);
            }
            this.bgFirstVert = -1;
            this.bgVertCount = 0;
            this.bgAllocVerts = 0;
            for (int i = 0; i < this.sliceCount; i++) {
                StaticArenaBucket b = this.sliceBuckets[i];
                if (b != null && this.sliceFirst[i] >= 0 && this.sliceAllocVerts[i] > 0) {
                    b.allocator.free(this.sliceFirst[i], this.sliceAllocVerts[i]);
                }
                this.sliceBuckets[i] = null;
                this.sliceFirst[i] = -1;
                this.sliceCountVerts[i] = 0;
                this.sliceAllocVerts[i] = 0;
            }
            this.sliceCount = 0;
        }

        void appendSlice(StaticArenaBucket bucket, int first, int count, int alloc) {
            if (this.sliceCount >= this.sliceBuckets.length) {
                int newCap = this.sliceBuckets.length << 1;
                this.sliceBuckets = Arrays.copyOf(this.sliceBuckets, newCap);
                this.sliceFirst = Arrays.copyOf(this.sliceFirst, newCap);
                this.sliceCountVerts = Arrays.copyOf(this.sliceCountVerts, newCap);
                this.sliceAllocVerts = Arrays.copyOf(this.sliceAllocVerts, newCap);
            }
            int idx = this.sliceCount++;
            this.sliceBuckets[idx] = bucket;
            this.sliceFirst[idx] = first;
            this.sliceCountVerts[idx] = count;
            this.sliceAllocVerts[idx] = alloc;
        }

        void clearAll() {
            releaseSlices();
            this.entityId = Integer.MIN_VALUE;
            this.entityRef = null;
            this.lastText = null;
            this.demotedToDynamic = false;
            this.mutationCount = 0;
            this.firstMutationFrame = 0;
        }
    }

    // Table de hachage ouverte par entityId (zéro Integer boxing)
    private static int staticTableMask = 511;
    private static int[] staticKeys = createEmptyKeys(512);
    private static StaticSlot[] staticVals = new StaticSlot[512];
    private static int staticSlotCount = 0;
    private static final int EMPTY_KEY = Integer.MIN_VALUE;
    private static final int TOMBSTONE_KEY = Integer.MIN_VALUE + 1;

    private static StaticArenaBucket staticBgBucket = null;
    private static StaticArenaBucket staticShadowDecorBucket = null;
    private static StaticArenaBucket staticFgDecorBucket = null;
    private static final StaticArenaBucket[] staticShadowTexBuckets = new StaticArenaBucket[MAX_BUCKETS_PER_PASS];
    private static final StaticArenaBucket[] staticFgTexBuckets = new StaticArenaBucket[MAX_BUCKETS_PER_PASS];
    private static int staticShadowTexCount = 0;
    private static int staticFgTexCount = 0;

    // =========================================================================
    // Tier B : DynamicBucket (staging CPU -> PersistentRingBuffer 3 Mo x 3)
    // =========================================================================
    private static final class DynamicBucket {
        int texId = -1;
        int verts = 0;
        ByteBuffer buf = null;

        ByteBuffer ensureSpace(int extraVerts) {
            int neededBytes = (this.verts + extraVerts) * VERTEX_STRIDE_BYTES;
            if (this.buf == null) {
                int initialBytes = Math.max(neededBytes, 1024 * VERTEX_STRIDE_BYTES); // 32 Ko min
                this.buf = ByteBuffer.allocateDirect(initialBytes).order(ByteOrder.nativeOrder());
            } else if (neededBytes > this.buf.capacity()) {
                int newCap = Math.max(this.buf.capacity() << 1, neededBytes);
                ByteBuffer grown = ByteBuffer.allocateDirect(newCap).order(ByteOrder.nativeOrder());
                if (this.verts > 0) {
                    this.buf.position(0);
                    this.buf.limit(this.verts * VERTEX_STRIDE_BYTES);
                    grown.put(this.buf);
                }
                grown.clear();
                this.buf = grown;
            }
            if (this.verts == 0 || this.buf.limit() < neededBytes) {
                this.buf.clear();
            }
            return this.buf;
        }

        void reset() {
            this.verts = 0;
            this.texId = -1;
            if (this.buf != null) {
                this.buf.clear();
            }
        }
    }

    private static final DynamicBucket dynBgBucket = new DynamicBucket();
    private static final DynamicBucket dynShadowDecorBucket = new DynamicBucket();
    private static final DynamicBucket dynFgDecorBucket = new DynamicBucket();
    private static final DynamicBucket[] dynShadowTexBuckets = allocateDynBuckets();
    private static final DynamicBucket[] dynFgTexBuckets = allocateDynBuckets();
    private static int dynShadowTexCount = 0;
    private static int dynFgTexCount = 0;
    private static DynamicBucket[] resolvedRunBuckets = new DynamicBucket[MAX_BUCKETS_PER_PASS * 2 + 2];

    private NametagBillboardEngine() {
    }

    private static int[] createEmptyKeys(int cap) {
        int[] keys = new int[cap];
        Arrays.fill(keys, EMPTY_KEY);
        return keys;
    }

    private static DynamicBucket[] allocateDynBuckets() {
        DynamicBucket[] arr = new DynamicBucket[MAX_BUCKETS_PER_PASS];
        for (int i = 0; i < arr.length; i++) {
            arr[i] = new DynamicBucket();
        }
        return arr;
    }

    static int packRgbaBytes(int r, int g, int b, int a) {
        int ir = PureFPSMath.clampByte(r);
        int ig = PureFPSMath.clampByte(g);
        int ib = PureFPSMath.clampByte(b);
        int ia = PureFPSMath.clampByte(a);
        return IS_LITTLE_ENDIAN
                ? ((ia << 24) | (ib << 16) | (ig << 8) | ir)
                : ((ir << 24) | (ig << 16) | (ib << 8) | ia);
    }

    static boolean hasObfuscatedCode(String text) {
        if (text == null) {
            return false;
        }
        int len = text.length();
        for (int i = 0; i < len - 1; i++) {
            if (text.charAt(i) == '\u00a7') {
                char c = text.charAt(i + 1);
                if (c == 'k' || c == 'K') {
                    return true;
                }
                i++;
            }
        }
        return false;
    }

    /**
     * Méthode pure testable hors GL : calcule la position monde billboard exacte pour un sommet (localX, localY, zOff)
     * afin de vérifier l'équivalence algébrique bit-à-bit entre le shader GLSL et le pipeline Vanilla/BillboardBasis.
     */
    static void computeBillboardWorldPosForTest(
            float relX, float relY, float relZ,
            float viewYDeg, float viewXDeg,
            float localX, float localY, float zOffset,
            float[] outXyz
    ) {
        FastNametagRenderer.BillboardBasis b = new FastNametagRenderer.BillboardBasis();
        b.update(viewYDeg, viewXDeg, FastNametagRenderer.NAMETAG_SCALE);
        float s = b.scale;
        outXyz[0] = relX + (b.rUnitX * s) * localX + (b.dUnitX * s) * localY + (b.nUnitX * s) * zOffset;
        outXyz[1] = relY + (b.rUnitY * s) * localX + (b.dUnitY * s) * localY + (b.nUnitY * s) * zOffset;
        outXyz[2] = relZ + (b.rUnitZ * s) * localX + (b.dUnitZ * s) * localY + (b.nUnitZ * s) * zOffset;
    }

    public static void beginFrame() {
        frameId++;
        drainRetiredVbos(false);
        checkWorldChange();
    }

    public static void onWorldUnloadOrChange() {
        lastWorld = null;
        clearStaticArenaKeepBuffers(false);
        originInitialized = false;
    }

    public static void invalidateFontCaches() {
        fontAtlasVersion++;
        Arrays.fill(LABEL_CACHE, null);
        clearStaticArenaKeepBuffers(true);
    }

    public static boolean isAvailable() {
        if (glState != 0) {
            return glState == 1;
        }
        return ensureShaderAndCapsReady();
    }

    private static boolean ensureShaderAndCapsReady() {
        if (glState != 0) {
            return glState == 1;
        }
        int prog = 0;
        boolean bound = false;
        try {
            if (!OpenGlHelper.vboSupported || !QuadIndexBuffer.isSupported()) {
                glState = -1;
                return false;
            }
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20) {
                glState = -1;
                return false;
            }
            prog = GlStateCache.linkProgram(VS_SRC, FS_SRC, "NametagBillboard");
            if (prog <= 0) {
                glState = -1;
                return false;
            }
            int viewRelLoc = GL20.glGetUniformLocation(prog, "uViewRel");
            int rightLoc = GL20.glGetUniformLocation(prog, "uCamRight");
            int downLoc = GL20.glGetUniformLocation(prog, "uCamDown");
            int normalLoc = GL20.glGetUniformLocation(prog, "uCamNormal");
            int zOffLoc = GL20.glGetUniformLocation(prog, "uZOffset");
            int texLoc = GL20.glGetUniformLocation(prog, "uTextured");
            int fontTexLoc = GL20.glGetUniformLocation(prog, "uFontTex");
            if (viewRelLoc < 0 || rightLoc < 0 || downLoc < 0 || normalLoc < 0 || zOffLoc < 0 || texLoc < 0) {
                GlStateCache.deleteProgramSafe(prog);
                glState = -1;
                return false;
            }

            GL20.glUseProgram(prog);
            bound = true;
            if (fontTexLoc >= 0) {
                GL20.glUniform1i(fontTexLoc, 0);
            }
            GL20.glUseProgram(0);
            bound = false;

            programId = prog;
            uViewRelLoc = viewRelLoc;
            uCamRightLoc = rightLoc;
            uCamDownLoc = downLoc;
            uCamNormalLoc = normalLoc;
            uZOffsetLoc = zOffLoc;
            uTexturedLoc = texLoc;

            hasVaoBaseVertex = caps.OpenGL30 && caps.OpenGL32;
            hasGL31Copy = caps.OpenGL31;
            hasGL43Indirect = hasVaoBaseVertex && caps.OpenGL43;
            hasArbIndirect = hasVaoBaseVertex && !hasGL43Indirect && caps.GL_ARB_multi_draw_indirect;
            indirectRingFailed = false;
            dynamicRingFailed = false;
            glState = 1;
            return true;
        } catch (Exception | LinkageError ignored) {
            if (bound) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored2) {
                }
            }
            GlStateCache.deleteProgramSafe(prog);
            glState = -1;
            return false;
        }
    }

    private static void checkWorldChange() {
        Minecraft mc = Minecraft.getMinecraft();
        World curWorld = mc != null ? mc.theWorld : null;
        if (curWorld != lastWorld) {
            lastWorld = curWorld;
            clearStaticArenaKeepBuffers(false);
            originInitialized = false;
        }
    }

    private static void syncContextCaches(
            FontRenderer fr, boolean drawShadow, boolean transparentBg,
            double viewerX, double viewerY, double viewerZ
    ) {
        checkWorldChange();

        boolean fontChanged = (fr != lastFontRenderer)
                || (cachedFontAtlasVersion != fontAtlasVersion)
                || (fr.getUnicodeFlag() != lastUnicodeFlag)
                || (fr.getBidiFlag() != lastBidiFlag);

        boolean nickOn = PureFPSConfig.enabled && MashFlags.nickHiderEnabled;
        String nickRep = nickOn ? MashFlags.nickReplacement : null;
        String nickUser = null;
        if (nickOn) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.getSession() != null) {
                nickUser = mc.getSession().getUsername();
            }
        }
        boolean nickChanged = (nickOn != lastNickEnabled)
                || !equalsStr(nickRep, lastNickReplacement)
                || !equalsStr(nickUser, lastNickUsername);

        if (fontChanged || nickChanged) {
            lastFontRenderer = fr;
            cachedFontAtlasVersion = fontAtlasVersion;
            lastUnicodeFlag = fr.getUnicodeFlag();
            lastBidiFlag = fr.getBidiFlag();
            lastNickEnabled = nickOn;
            lastNickReplacement = nickRep;
            lastNickUsername = nickUser;
            Arrays.fill(LABEL_CACHE, null);
            clearStaticArenaKeepBuffers(fontChanged);
        }

        if (drawShadow != lastStaticShadow || transparentBg != lastStaticTransparentBg) {
            lastStaticShadow = drawShadow;
            lastStaticTransparentBg = transparentBg;
            clearStaticArenaKeepBuffers(false);
        }

        if (!originInitialized
                || Math.abs(viewerX - originX) > ORIGIN_RECENTER_DIST
                || Math.abs(viewerY - originY) > ORIGIN_RECENTER_DIST
                || Math.abs(viewerZ - originZ) > ORIGIN_RECENTER_DIST) {
            if (originInitialized) {
                clearStaticArenaKeepBuffers(false);
            }
            originX = Math.floor(viewerX);
            originY = Math.floor(viewerY);
            originZ = Math.floor(viewerZ);
            originInitialized = true;
        }
    }

    private static boolean equalsStr(String a, String b) {
        return a == b || (a != null && a.equals(b));
    }

    /**
     * Traite et dessine un lot de nametags partageant le même (font, viewY, viewX).
     * Retourne false si le moteur GPU billboard ne peut pas prendre ce lot en charge (repli transparent).
     */
    static boolean flushEntries(
            FastNametagRenderer.LabelEntry[] queue,
            int start,
            int end,
            float viewY,
            float viewX,
            FontRenderer fr,
            double viewerX,
            double viewerY,
            double viewerZ
    ) {
        if (start >= end || fr == null || !PureFPSConfig.enabled || !PureFPSConfig.fastFontRenderer) {
            return false;
        }
        // Sécurité mods tiers / Bidi : repli transparent si sous-classe FontRenderer custom ou texte RTL/Bidi
        if (fr.getClass() != FontRenderer.class || fr.getBidiFlag()) {
            return false;
        }
        if (!isAvailable()) {
            return false;
        }

        boolean drawBg = !PureFPSConfig.transparentNametags;
        boolean drawShadow = MashFlags.nametagTextShadow;

        syncContextCaches(fr, drawShadow, !drawBg, viewerX, viewerY, viewerZ);
        if (frameId - lastSweepFrame >= STATIC_SWEEP_INTERVAL_FRAMES) {
            lastSweepFrame = frameId;
            sweepStaleStaticSlots();
        }

        resetFrameBatches();
        fallbackCount = 0;

        // Barrière Invariant 2 : vider tout texte 2D/3D résiduel avant d'éventuelles captures/uploads
        FastFontBatcher.flushIfPending();

        // =====================================================================
        // Phase A : Résolution StaticHologramArena + ParsedLabelCache + Uploads
        //           (glUseProgram(0), boundVao == 0 — 100 % sûr pour upload textures Unicode!)
        // =====================================================================
        for (int i = start; i < end; i++) {
            FastNametagRenderer.LabelEntry e = queue[i];
            String text = e.text;
            if (text == null || text.isEmpty()) {
                continue;
            }
            if (hasObfuscatedCode(text)) {
                pushFallbackIndex(i);
                continue;
            }

            if (e.staticCandidate && text.length() <= MAX_STATIC_TEXT_LEN
                    && e.entityId != EMPTY_KEY && e.entityId != TOMBSTONE_KEY) {
                if (submitStaticEntry(e, fr, drawBg, drawShadow)) {
                    continue;
                }
            } else if (e.entityId != EMPTY_KEY && e.entityId != TOMBSTONE_KEY) {
                // Si une entité anciennement statique vient de bouger, libérer son slot statique
                removeStaticSlotIfPresent(e.entityId);
            }

            if (!submitDynamicEntry(e, fr, drawBg, drawShadow)) {
                pushFallbackIndex(i);
            }
        }

        // =====================================================================
        // Phase B : Rendu GPU Shader Billboard (#version 120) en 1–6 draw calls
        // =====================================================================
        boolean anyStatic = hasAnyStaticDraw();
        boolean anyDynamic = hasAnyDynamicDraw();
        if (anyStatic || anyDynamic) {
            renderGpuPasses(viewY, viewX, drawBg, drawShadow, viewerX, viewerY, viewerZ);
        }

        // =====================================================================
        // Phase C : Repli transparent pour les éventuels labels §k / non-capturables
        // =====================================================================
        if (fallbackCount > 0) {
            FastNametagRenderer.flushFallbackIndices(queue, fallbackIndices, fallbackCount, viewY, viewX, fr);
            fallbackCount = 0;
        }
        return true;
    }

    private static void pushFallbackIndex(int queueIdx) {
        if (fallbackCount >= fallbackIndices.length) {
            fallbackIndices = Arrays.copyOf(fallbackIndices, fallbackIndices.length << 1);
        }
        fallbackIndices[fallbackCount++] = queueIdx;
    }

    private static void resetFrameBatches() {
        if (staticBgBucket != null) {
            staticBgBucket.batchSize = 0;
        }
        if (staticShadowDecorBucket != null) {
            staticShadowDecorBucket.batchSize = 0;
        }
        if (staticFgDecorBucket != null) {
            staticFgDecorBucket.batchSize = 0;
        }
        for (int i = 0; i < staticShadowTexCount; i++) {
            staticShadowTexBuckets[i].batchSize = 0;
        }
        for (int i = 0; i < staticFgTexCount; i++) {
            staticFgTexBuckets[i].batchSize = 0;
        }

        dynBgBucket.reset();
        dynShadowDecorBucket.reset();
        dynFgDecorBucket.reset();
        for (int i = 0; i < dynShadowTexCount; i++) {
            dynShadowTexBuckets[i].reset();
        }
        for (int i = 0; i < dynFgTexCount; i++) {
            dynFgTexBuckets[i].reset();
        }
        dynShadowTexCount = 0;
        dynFgTexCount = 0;
        Arrays.fill(resolvedRunBuckets, null);
    }

    private static boolean hasAnyStaticDraw() {
        if (staticBgBucket != null && staticBgBucket.batchSize > 0) return true;
        if (staticShadowDecorBucket != null && staticShadowDecorBucket.batchSize > 0) return true;
        if (staticFgDecorBucket != null && staticFgDecorBucket.batchSize > 0) return true;
        for (int i = 0; i < staticShadowTexCount; i++) {
            if (staticShadowTexBuckets[i].batchSize > 0) return true;
        }
        for (int i = 0; i < staticFgTexCount; i++) {
            if (staticFgTexBuckets[i].batchSize > 0) return true;
        }
        return false;
    }

    private static boolean hasAnyDynamicDraw() {
        if (dynBgBucket.verts > 0 || dynShadowDecorBucket.verts > 0 || dynFgDecorBucket.verts > 0) return true;
        return dynShadowTexCount > 0 || dynFgTexCount > 0;
    }

    // =========================================================================
    // Soumission Tier A (StaticHologramArena)
    // =========================================================================
    private static boolean submitStaticEntry(
            FastNametagRenderer.LabelEntry e, FontRenderer fr, boolean drawBg, boolean drawShadow
    ) {
        StaticSlot slot = findStaticSlot(e.entityId);
        if (slot != null) {
            // Un même entityId soumis deux fois dans la même frame (multi-lignes custom) -> 2e ligne en dynamique
            if (slot.lastSeenFrame == frameId) {
                return false;
            }
            if (slot.demotedToDynamic) {
                slot.lastSeenFrame = frameId;
                return false;
            }
            boolean samePos = (slot.wx == e.worldAnchorX && slot.wy == e.worldAnchorY && slot.wz == e.worldAnchorZ);
            boolean sameStyle = (slot.lastSneaking == e.sneaking && slot.lastYOffset == e.yOffset);
            boolean sameText = (slot.lastText == e.text)
                    || (slot.lastText != null && slot.lastText.length() == e.text.length() && slot.lastText.equals(e.text));
            if (samePos && sameStyle && sameText && slot.entityRef == e.entity) {
                // CHEMIN ULTRA-CHAUD : 0 alloc, 0 upload, 0 FontRenderer (~15 ns !)
                slot.lastSeenFrame = frameId;
                enqueueStaticSlotDraw(slot, drawBg);
                return true;
            }

            // Changement détecté : suivre la fréquence pour déclasser en dynamique les hologrammes animés
            if (slot.entityRef == e.entity) {
                if (slot.mutationCount == 0 || (frameId - slot.firstMutationFrame) > STATIC_DEMOTE_WINDOW_FRAMES) {
                    slot.firstMutationFrame = frameId;
                    slot.mutationCount = 1;
                } else {
                    slot.mutationCount++;
                    if (slot.mutationCount >= STATIC_DEMOTE_MUTATION_LIMIT) {
                        slot.releaseSlices();
                        slot.demotedToDynamic = true;
                        slot.lastSeenFrame = frameId;
                        return false;
                    }
                }
            } else {
                slot.mutationCount = 0;
                slot.firstMutationFrame = 0;
            }
            slot.releaseSlices();
        }

        // Compilation / cache ParsedLabel (1 fois par texte unique)
        ParsedLabel label = getOrCompileParsedLabel(e.text, drawShadow, e.sneaking, e.yOffset, e.halfWidth, fr);
        if (label == null) {
            return false;
        }

        if (slot == null) {
            slot = insertStaticSlot(e.entityId);
        }
        slot.entityId = e.entityId;
        slot.entityRef = e.entity;
        slot.wx = e.worldAnchorX;
        slot.wy = e.worldAnchorY;
        slot.wz = e.worldAnchorZ;
        slot.lastText = e.text;
        slot.lastSneaking = e.sneaking;
        slot.lastYOffset = e.yOffset;
        slot.lastSeenFrame = frameId;
        slot.demotedToDynamic = false;

        float ax = (float) (e.worldAnchorX - originX);
        float ay = (float) (e.worldAnchorY - originY);
        float az = (float) (e.worldAnchorZ - originZ);

        // Allocation + upload BG statique (1 quad = 4 sommets)
        if (drawBg) {
            StaticArenaBucket bgB = ensureStaticBgBucket();
            int aligned = FreeRangeAllocator.alignVertices(VERTS_PER_QUAD);
            int prevHwm = bgB.allocator.getHighWaterMark();
            int first = bgB.allocator.allocate(aligned);
            if (first < 0 || !bgB.ensureCapacity(first + aligned, prevHwm)) {
                if (first >= 0) bgB.allocator.free(first, aligned);
                slot.releaseSlices();
                return false;
            }
            ByteBuffer scratch = ensureUploadScratch(VERTS_PER_QUAD);
            float sneakY = e.sneaking ? SNEAK_Y_OFFSET : 0.0F;
            float lx0 = -label.halfWidth - 1.0F;
            float lx1 = label.halfWidth + 1.0F;
            float ly0 = -1.0F + e.yOffset + sneakY;
            float ly1 = 8.0F + e.yOffset + sneakY;
            writeBillboardQuad(scratch, 0, ax, ay, az, lx0, lx0, lx1, lx1, ly0, ly1, 0.0F, 0.0F, 0.0F, 0.0F, BG_RGBA_PACKED);
            if (!bgB.uploadSlice(first, scratch, VERTS_PER_QUAD)) {
                bgB.allocator.free(first, aligned);
                slot.releaseSlices();
                return false;
            }
            slot.bgFirstVert = first;
            slot.bgVertCount = VERTS_PER_QUAD;
            slot.bgAllocVerts = aligned;
        }

        // Allocation + upload de chaque QuadRun texte/décor
        QuadRun[] runs = label.runs;
        for (int r = 0; r < runs.length; r++) {
            QuadRun run = runs[r];
            int verts = run.quadCount * VERTS_PER_QUAD;
            if (verts <= 0 || verts > QuadIndexBuffer.MAX_USHORT_VERTICES) {
                slot.releaseSlices();
                return false;
            }
            StaticArenaBucket bucket = acquireStaticBucket(run.passKind, run.texId);
            if (bucket == null) {
                slot.releaseSlices();
                return false;
            }
            int aligned = FreeRangeAllocator.alignVertices(verts);
            int prevHwm = bucket.allocator.getHighWaterMark();
            int first = bucket.allocator.allocate(aligned);
            if (first < 0 || !bucket.ensureCapacity(first + aligned, prevHwm)) {
                if (first >= 0) bucket.allocator.free(first, aligned);
                slot.releaseSlices();
                return false;
            }
            ByteBuffer scratch = ensureUploadScratch(verts);
            writeQuadRunToBuffer(scratch, 0, ax, ay, az, run);
            if (!bucket.uploadSlice(first, scratch, verts)) {
                bucket.allocator.free(first, aligned);
                slot.releaseSlices();
                return false;
            }
            slot.appendSlice(bucket, first, verts, aligned);
        }

        enqueueStaticSlotDraw(slot, drawBg);
        return true;
    }

    private static void enqueueStaticSlotDraw(StaticSlot slot, boolean drawBg) {
        if (drawBg && slot.bgFirstVert >= 0 && slot.bgVertCount > 0 && staticBgBucket != null) {
            staticBgBucket.addDrawRange(slot.bgFirstVert, slot.bgVertCount);
        }
        for (int i = 0; i < slot.sliceCount; i++) {
            StaticArenaBucket b = slot.sliceBuckets[i];
            if (b != null) {
                b.addDrawRange(slot.sliceFirst[i], slot.sliceCountVerts[i]);
            }
        }
    }

    // =========================================================================
    // Soumission Tier B (ParsedLabelCache + DynamicBucket)
    // =========================================================================
    private static boolean submitDynamicEntry(
            FastNametagRenderer.LabelEntry e, FontRenderer fr, boolean drawBg, boolean drawShadow
    ) {
        ParsedLabel label = getOrCompileParsedLabel(e.text, drawShadow, e.sneaking, e.yOffset, e.halfWidth, fr);
        if (label == null) {
            return false;
        }
        QuadRun[] runs = label.runs;
        if (runs.length > resolvedRunBuckets.length) {
            resolvedRunBuckets = new DynamicBucket[runs.length];
        }
        // Pré-résolution de tous les buckets AVANT toute écriture (évite tout demi-rendu en cas de repli)
        int savedShadowCount = dynShadowTexCount;
        int savedFgCount = dynFgTexCount;
        for (int r = 0; r < runs.length; r++) {
            QuadRun run = runs[r];
            if (run.quadCount <= 0) {
                resolvedRunBuckets[r] = null;
                continue;
            }
            DynamicBucket bucket = acquireDynamicBucket(run.passKind, run.texId);
            if (bucket == null) {
                // Restaure les compteurs de buckets créés pour cette entrée avant de basculer en fallback
                for (int k = savedShadowCount; k < dynShadowTexCount; k++) {
                    dynShadowTexBuckets[k].reset();
                }
                for (int k = savedFgCount; k < dynFgTexCount; k++) {
                    dynFgTexBuckets[k].reset();
                }
                dynShadowTexCount = savedShadowCount;
                dynFgTexCount = savedFgCount;
                return false;
            }
            resolvedRunBuckets[r] = bucket;
        }

        float ax = e.ox;
        float ay = e.oy;
        float az = e.oz;

        if (drawBg) {
            ByteBuffer buf = dynBgBucket.ensureSpace(VERTS_PER_QUAD);
            int off = dynBgBucket.verts * VERTEX_STRIDE_BYTES;
            float sneakY = e.sneaking ? SNEAK_Y_OFFSET : 0.0F;
            float lx0 = -label.halfWidth - 1.0F;
            float lx1 = label.halfWidth + 1.0F;
            float ly0 = -1.0F + e.yOffset + sneakY;
            float ly1 = 8.0F + e.yOffset + sneakY;
            writeBillboardQuad(buf, off, ax, ay, az, lx0, lx0, lx1, lx1, ly0, ly1, 0.0F, 0.0F, 0.0F, 0.0F, BG_RGBA_PACKED);
            dynBgBucket.verts += VERTS_PER_QUAD;
        }

        for (int r = 0; r < runs.length; r++) {
            DynamicBucket bucket = resolvedRunBuckets[r];
            if (bucket == null) {
                continue;
            }
            QuadRun run = runs[r];
            int verts = run.quadCount * VERTS_PER_QUAD;
            ByteBuffer buf = bucket.ensureSpace(verts);
            int off = bucket.verts * VERTEX_STRIDE_BYTES;
            writeQuadRunToBuffer(buf, off, ax, ay, az, run);
            bucket.verts += verts;
        }
        return true;
    }

    private static void writeQuadRunToBuffer(ByteBuffer buf, int baseByteOff, float ax, float ay, float az, QuadRun run) {
        float[] g = run.geom;
        int[] c = run.rgba;
        int qCount = run.quadCount;
        int off = baseByteOff;
        for (int q = 0; q < qCount; q++) {
            int gOff = q * 10;
            writeBillboardQuad(
                    buf, off, ax, ay, az,
                    g[gOff], g[gOff + 1], g[gOff + 2], g[gOff + 3],
                    g[gOff + 4], g[gOff + 5],
                    g[gOff + 6], g[gOff + 7], g[gOff + 8], g[gOff + 9],
                    c[q]
            );
            off += VERTS_PER_QUAD * VERTEX_STRIDE_BYTES;
        }
    }

    private static void writeBillboardQuad(
            ByteBuffer buf, int off,
            float ax, float ay, float az,
            float x0Top, float x0Bot, float x1Top, float x1Bot,
            float y0, float y1,
            float u0, float v0, float u1, float v1,
            int rgba
    ) {
        // Ordre QuadIndexBuffer {0,1,2, 2,3,0} : v0=TL, v1=BL, v2=BR, v3=TR
        putVertex(buf, off, ax, ay, az, u0, v0, x0Top, y0, rgba);
        putVertex(buf, off + 32, ax, ay, az, u0, v1, x0Bot, y1, rgba);
        putVertex(buf, off + 64, ax, ay, az, u1, v1, x1Bot, y1, rgba);
        putVertex(buf, off + 96, ax, ay, az, u1, v0, x1Top, y0, rgba);
    }

    private static void putVertex(
            ByteBuffer buf, int off,
            float ax, float ay, float az,
            float u, float v, float lx, float ly,
            int rgba
    ) {
        buf.putFloat(off, ax);
        buf.putFloat(off + 4, ay);
        buf.putFloat(off + 8, az);
        buf.putFloat(off + 12, u);
        buf.putFloat(off + 16, v);
        buf.putFloat(off + 20, lx);
        buf.putFloat(off + 24, ly);
        buf.putInt(off + 28, rgba);
    }

    // =========================================================================
    // ParsedLabelCache : lookup O(1) zéro-alloc + compilation 1x via Capture Mode
    // =========================================================================
    private static ParsedLabel getOrCompileParsedLabel(
            String text, boolean drawShadow, boolean sneaking, int yOffset, int halfWidthHint, FontRenderer fr
    ) {
        int len = text.length();
        int h = text.hashCode()
                ^ (drawShadow ? 0x9E3779B9 : 0)
                ^ (sneaking ? 0x517CC1B7 : 0)
                ^ (yOffset * 31);
        int base = ((h ^ (h >>> 9)) & LABEL_CACHE_MASK) & ~1;

        ParsedLabel e0 = LABEL_CACHE[base];
        if (matchesLabel(e0, text, len, drawShadow, sneaking, yOffset)) {
            return e0;
        }
        int slot1 = base | 1;
        ParsedLabel e1 = LABEL_CACHE[slot1];
        if (matchesLabel(e1, text, len, drawShadow, sneaking, yOffset)) {
            return e1;
        }

        // Compilation unique via FastFontBatcher Capture Mode (getStringWidth appelé 1 seule fois sur miss!)
        int halfWidth = (halfWidthHint >= 0) ? halfWidthHint : (fr.getStringWidth(text) >> 1);
        float sneakShift = sneaking ? SNEAK_Y_OFFSET : 0.0F;
        int textColor = sneaking ? 0x20FFFFFF : -1;
        CAPTURE_COLLECTOR.reset(sneakShift);
        FastFontBatcher.beginCapture(CAPTURE_COLLECTOR);
        try {
            if (drawShadow) {
                fr.drawStringWithShadow(text, (float) (-halfWidth), (float) yOffset, textColor);
            } else {
                fr.drawString(text, -halfWidth, yOffset, textColor);
            }
        } catch (RuntimeException ex) {
            return null;
        } finally {
            FastFontBatcher.endCapture();
        }

        QuadRun[] runs = CAPTURE_COLLECTOR.buildRuns();
        if (runs == null) {
            return null;
        }
        ParsedLabel compiled = new ParsedLabel(text, drawShadow, sneaking, yOffset, halfWidth, runs);
        if (len <= MAX_STATIC_TEXT_LEN) {
            if (e0 != null) {
                LABEL_CACHE[slot1] = e0;
            }
            LABEL_CACHE[base] = compiled;
        }
        return compiled;
    }

    private static boolean matchesLabel(
            ParsedLabel e, String text, int len, boolean drawShadow, boolean sneaking, int yOffset
    ) {
        if (e == null || e.shadow != drawShadow || e.sneaking != sneaking || e.yOffset != yOffset) {
            return false;
        }
        String k = e.text;
        return k == text || (k.length() == len && k.equals(text));
    }

    // =========================================================================
    // Phase B : Rendu GPU Shader Billboard
    // =========================================================================
    private static void renderGpuPasses(
            float viewY, float viewX,
            boolean drawBg, boolean drawShadow,
            double viewerX, double viewerY, double viewerZ
    ) {
        SHADER_BASIS.update(viewY, viewX, FastNametagRenderer.NAMETAG_SCALE);
        float s = SHADER_BASIS.scale;
        float viewRelX = (float) (viewerX - originX);
        float viewRelY = (float) (viewerY - originY);
        float viewRelZ = (float) (viewerZ - originZ);

        boolean indirectBound = false;
        boolean shaderBound = false;
        int boundTexId = -1;

        GlStateManager.disableLighting();
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
        GlStateManager.enableDepth();
        GlStateManager.enableTexture2D();
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);

        try {
            GL20.glUseProgram(programId);
            shaderBound = true;
            cachedViewRelX = Float.NaN;
            cachedViewRelY = Float.NaN;
            cachedViewRelZ = Float.NaN;
            cachedZOffset = Float.NaN;
            cachedTextured = Integer.MIN_VALUE;

            GL20.glUniform3f(uCamRightLoc, SHADER_BASIS.rUnitX * s, SHADER_BASIS.rUnitY * s, SHADER_BASIS.rUnitZ * s);
            GL20.glUniform3f(uCamDownLoc, SHADER_BASIS.dUnitX * s, SHADER_BASIS.dUnitY * s, SHADER_BASIS.dUnitZ * s);
            GL20.glUniform3f(uCamNormalLoc, SHADER_BASIS.nUnitX * s, SHADER_BASIS.nUnitY * s, SHADER_BASIS.nUnitZ * s);

            // 1. Passe fonds semi-transparents (uZOffset = 0.0F, uTextured = 0, depthMask = false)
            if (drawBg) {
                boolean hasStatBg = staticBgBucket != null && staticBgBucket.batchSize > 0;
                boolean hasDynBg = dynBgBucket.verts > 0;
                if (hasStatBg || hasDynBg) {
                    GlStateManager.depthMask(false);
                    setUniformZOffset(0.0F);
                    setUniformTextured(0);
                    if (hasStatBg) {
                        setUniformViewRel(viewRelX, viewRelY, viewRelZ);
                        indirectBound |= drawStaticBucket(staticBgBucket);
                    }
                    if (hasDynBg) {
                        setUniformViewRel(0.0F, 0.0F, 0.0F);
                        drawDynamicBucket(dynBgBucket);
                    }
                }
            }

            // 2. Passe ombres texte + décorations ombre (uZOffset = -0.04F, depthMask = false)
            if (drawShadow) {
                boolean hasStatShTex = hasBatchInArray(staticShadowTexBuckets, staticShadowTexCount);
                boolean hasDynShTex = dynShadowTexCount > 0;
                boolean hasStatShDec = staticShadowDecorBucket != null && staticShadowDecorBucket.batchSize > 0;
                boolean hasDynShDec = dynShadowDecorBucket.verts > 0;
                if (hasStatShTex || hasDynShTex || hasStatShDec || hasDynShDec) {
                    GlStateManager.depthMask(false);
                    setUniformZOffset(FastNametagRenderer.TEXT_Z_OFFSET);
                    if (hasStatShTex || hasDynShTex) {
                        setUniformTextured(1);
                        if (hasStatShTex) {
                            setUniformViewRel(viewRelX, viewRelY, viewRelZ);
                            for (int i = 0; i < staticShadowTexCount; i++) {
                                StaticArenaBucket b = staticShadowTexBuckets[i];
                                if (b.batchSize > 0 && b.texId > 0) {
                                    if (b.texId != boundTexId) {
                                        GlStateManager.bindTexture(b.texId);
                                        boundTexId = b.texId;
                                    }
                                    indirectBound |= drawStaticBucket(b);
                                }
                            }
                        }
                        if (hasDynShTex) {
                            setUniformViewRel(0.0F, 0.0F, 0.0F);
                            for (int i = 0; i < dynShadowTexCount; i++) {
                                DynamicBucket b = dynShadowTexBuckets[i];
                                if (b.verts > 0 && b.texId > 0) {
                                    if (b.texId != boundTexId) {
                                        GlStateManager.bindTexture(b.texId);
                                        boundTexId = b.texId;
                                    }
                                    drawDynamicBucket(b);
                                }
                            }
                        }
                    }
                    if (hasStatShDec || hasDynShDec) {
                        setUniformTextured(0);
                        if (hasStatShDec) {
                            setUniformViewRel(viewRelX, viewRelY, viewRelZ);
                            indirectBound |= drawStaticBucket(staticShadowDecorBucket);
                        }
                        if (hasDynShDec) {
                            setUniformViewRel(0.0F, 0.0F, 0.0F);
                            drawDynamicBucket(dynShadowDecorBucket);
                        }
                    }
                }
            }

            // 3. Passe avant-plan texte + décorations avant-plan (uZOffset = -0.04F, depthMask = !drawShadow)
            boolean hasStatFgTex = hasBatchInArray(staticFgTexBuckets, staticFgTexCount);
            boolean hasDynFgTex = dynFgTexCount > 0;
            boolean hasStatFgDec = staticFgDecorBucket != null && staticFgDecorBucket.batchSize > 0;
            boolean hasDynFgDec = dynFgDecorBucket.verts > 0;
            if (hasStatFgTex || hasDynFgTex || hasStatFgDec || hasDynFgDec) {
                GlStateManager.depthMask(!drawShadow);
                setUniformZOffset(FastNametagRenderer.TEXT_Z_OFFSET);
                if (hasStatFgTex || hasDynFgTex) {
                    setUniformTextured(1);
                    if (hasStatFgTex) {
                        setUniformViewRel(viewRelX, viewRelY, viewRelZ);
                        for (int i = 0; i < staticFgTexCount; i++) {
                            StaticArenaBucket b = staticFgTexBuckets[i];
                            if (b.batchSize > 0 && b.texId > 0) {
                                if (b.texId != boundTexId) {
                                    GlStateManager.bindTexture(b.texId);
                                    boundTexId = b.texId;
                                }
                                indirectBound |= drawStaticBucket(b);
                            }
                        }
                    }
                    if (hasDynFgTex) {
                        setUniformViewRel(0.0F, 0.0F, 0.0F);
                        for (int i = 0; i < dynFgTexCount; i++) {
                            DynamicBucket b = dynFgTexBuckets[i];
                            if (b.verts > 0 && b.texId > 0) {
                                if (b.texId != boundTexId) {
                                    GlStateManager.bindTexture(b.texId);
                                    boundTexId = b.texId;
                                }
                                drawDynamicBucket(b);
                            }
                        }
                    }
                }
                if (hasStatFgDec || hasDynFgDec) {
                    setUniformTextured(0);
                    if (hasStatFgDec) {
                        setUniformViewRel(viewRelX, viewRelY, viewRelZ);
                        indirectBound |= drawStaticBucket(staticFgDecorBucket);
                    }
                    if (hasDynFgDec) {
                        setUniformViewRel(0.0F, 0.0F, 0.0F);
                        drawDynamicBucket(dynFgDecorBucket);
                    }
                }
            }
        } finally {
            if (shaderBound) {
                try {
                    GL20.glUseProgram(0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (indirectBound) {
                try {
                    GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            GlStateCache.unbindVertexArray();
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.enableTexture2D();
            GlStateManager.enableLighting();
            GlStateManager.disableBlend();
            GlStateManager.resetColor();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    private static boolean hasBatchInArray(StaticArenaBucket[] arr, int count) {
        for (int i = 0; i < count; i++) {
            if (arr[i].batchSize > 0) {
                return true;
            }
        }
        return false;
    }

    private static void setUniformViewRel(float x, float y, float z) {
        if (x != cachedViewRelX || y != cachedViewRelY || z != cachedViewRelZ) {
            GL20.glUniform3f(uViewRelLoc, x, y, z);
            cachedViewRelX = x;
            cachedViewRelY = y;
            cachedViewRelZ = z;
        }
    }

    private static void setUniformZOffset(float zOff) {
        if (zOff != cachedZOffset) {
            GL20.glUniform1f(uZOffsetLoc, zOff);
            cachedZOffset = zOff;
        }
    }

    private static void setUniformTextured(int textured) {
        if (textured != cachedTextured) {
            GL20.glUniform1i(uTexturedLoc, textured);
            cachedTextured = textured;
        }
    }

    private static boolean drawStaticBucket(StaticArenaBucket bucket) {
        int n = bucket.batchSize;
        if (n <= 0 || bucket.vboId <= 0) {
            return false;
        }
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
        if (eboId <= 0) {
            return false;
        }

        if (hasVaoBaseVertex && bucket.ensureVao(eboId)) {
            GlStateCache.bindVertexArray(bucket.vaoId);
            // 1 seul bloc contigu -> 1 seul glDrawElementsBaseVertex sans toucher au ring indirect
            if (n == 1) {
                int vc = bucket.batchCount[0];
                GL32.glDrawElementsBaseVertex(
                        GL11.GL_TRIANGLES, (vc >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, bucket.batchFirst[0]
                );
                return false;
            }
            // Multi-plages -> glMultiDrawElementsIndirect (avec cache de commandes si la vue statique n'a pas changé)
            if ((hasGL43Indirect || hasArbIndirect) && !indirectRingFailed) {
                if (bucket.matchesCachedIndirect(INDIRECT_RING)) {
                    GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, INDIRECT_RING.getBufferId());
                    issueMultiDrawIndirect(bucket.cachedIndirectOffset, n);
                    return true;
                }
                int cmdBytes = n * INDIRECT_CMD_BYTES;
                ByteBuffer cmdBuf = ensureIndirectScratch(cmdBytes);
                for (int i = 0; i < n; i++) {
                    int off = i * INDIRECT_CMD_BYTES;
                    cmdBuf.putInt(off, (bucket.batchCount[i] >> 2) * 6);
                    cmdBuf.putInt(off + 4, 1);
                    cmdBuf.putInt(off + 8, 0);
                    cmdBuf.putInt(off + 12, bucket.batchFirst[i]);
                    cmdBuf.putInt(off + 16, 0);
                }
                cmdBuf.position(0);
                cmdBuf.limit(cmdBytes);
                long byteOffset = INDIRECT_RING.upload(cmdBuf, cmdBytes, true);
                cmdBuf.clear();
                if (byteOffset >= 0L) {
                    bucket.storeCachedIndirect(n, byteOffset, INDIRECT_RING);
                    issueMultiDrawIndirect(byteOffset, n);
                    return true;
                }
                if (INDIRECT_RING.isFailed()) {
                    indirectRingFailed = true;
                }
            }
            // Repli OpenGL 3.2–4.2 (ou si MDI indisponible) : 1 VAO lié + N BaseVertex fusionnés
            for (int i = 0; i < n; i++) {
                GL32.glDrawElementsBaseVertex(
                        GL11.GL_TRIANGLES, (bucket.batchCount[i] >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, bucket.batchFirst[i]
                );
            }
            return false;
        }

        // Repli OpenGL 2.1–3.1 (shader #version 120 + VBO + EBO sans VAO)
        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, bucket.vboId);
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        setBillboardClientStates(true);
        try {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            try {
                for (int i = 0; i < n; i++) {
                    long byteOff = (long) bucket.batchFirst[i] * VERTEX_STRIDE_BYTES;
                    GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff);
                    GL11.glTexCoordPointer(4, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff + 12L);
                    GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, byteOff + 28L);
                    GL11.glDrawElements(GL11.GL_TRIANGLES, (bucket.batchCount[i] >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L);
                }
            } finally {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
        } finally {
            setBillboardClientStates(false);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        return false;
    }

    private static void issueMultiDrawIndirect(long byteOffset, int cmdCount) {
        if (hasGL43Indirect) {
            GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, cmdCount, 0);
        } else {
            ARBMultiDrawIndirect.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, byteOffset, cmdCount, 0);
        }
    }

    private static void drawDynamicBucket(DynamicBucket bucket) {
        int totalVerts = bucket.verts & ~3;
        if (totalVerts <= 0 || bucket.buf == null) {
            return;
        }
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
        if (eboId <= 0) {
            return;
        }

        ByteBuffer buf = bucket.buf;
        int drawn = 0;
        while (drawn < totalVerts) {
            int chunkVerts = Math.min(totalVerts - drawn, MAX_QUADS_PER_DRAW * VERTS_PER_QUAD);
            int byteStart = drawn * VERTEX_STRIDE_BYTES;
            int byteLen = chunkVerts * VERTEX_STRIDE_BYTES;
            buf.position(byteStart);
            buf.limit(byteStart + byteLen);

            if (!dynamicRingFailed) {
                long ringByteOff = DYNAMIC_RING.upload(buf, byteLen, !hasVaoBaseVertex);
                if (ringByteOff >= 0L) {
                    int baseVert = (int) (ringByteOff / VERTEX_STRIDE_BYTES);
                    if (hasVaoBaseVertex && ensureDynamicVao(DYNAMIC_RING.getBufferId(), DYNAMIC_RING.getGeneration(), eboId)) {
                        GlStateCache.bindVertexArray(dynamicVaoId);
                        GL32.glDrawElementsBaseVertex(
                                GL11.GL_TRIANGLES, (chunkVerts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, baseVert
                        );
                        drawn += chunkVerts;
                        continue;
                    }
                    // OpenGL 2.1–3.1 avec VBO dynamique
                    GlStateCache.unbindVertexArray();
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    setBillboardClientStates(true);
                    try {
                        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, ringByteOff);
                        GL11.glTexCoordPointer(4, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, ringByteOff + 12L);
                        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, ringByteOff + 28L);
                        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                        try {
                            GL11.glDrawElements(GL11.GL_TRIANGLES, (chunkVerts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L);
                        } finally {
                            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                        }
                    } finally {
                        setBillboardClientStates(false);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    }
                    drawn += chunkVerts;
                    continue;
                }
                if (DYNAMIC_RING.isFailed()) {
                    dynamicRingFailed = true;
                }
            }

            // Repli ultime client arrays (si VBO ring échoue)
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            setBillboardClientStates(true);
            try {
                buf.limit(byteStart + byteLen);
                buf.position(byteStart);
                GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, buf);
                buf.position(byteStart + 12);
                GL11.glTexCoordPointer(4, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, buf);
                buf.position(byteStart + 28);
                GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, buf);
                GL11.glDrawArrays(GL11.GL_QUADS, 0, chunkVerts);
            } finally {
                setBillboardClientStates(false);
            }
            drawn += chunkVerts;
        }
        buf.clear();
    }

    private static boolean ensureDynamicVao(int vboId, int generation, int eboId) {
        if (!hasVaoBaseVertex || vboId <= 0 || eboId <= 0) {
            return false;
        }
        if (dynamicVaoId > 0 && dynamicVaoRingGen == generation && dynamicVaoEboId == eboId) {
            return true;
        }
        int configured = configureBillboardVao(dynamicVaoId, vboId, eboId);
        if (configured <= 0) {
            return false;
        }
        dynamicVaoId = configured;
        dynamicVaoRingGen = generation;
        dynamicVaoEboId = eboId;
        return true;
    }

    private static int configureBillboardVao(int existingVao, int vboId, int eboId) {
        GlStateCache.unbindVertexArray();
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        int vao = existingVao;
        boolean ok = false;
        try {
            if (vao <= 0) {
                vao = GL30.glGenVertexArrays();
            }
            if (vao <= 0) {
                return -1;
            }
            GlStateCache.bindVertexArray(vao);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            setBillboardClientStates(true);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 0L);
            GL11.glTexCoordPointer(4, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 12L);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, 28L);
            ok = true;
            return vao;
        } finally {
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            if (!ok && existingVao <= 0 && vao > 0) {
                GlStateCache.deleteVaoSafe(vao);
            }
        }
    }

    private static void setBillboardClientStates(boolean enable) {
        if (enable) {
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        } else {
            GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        }
    }

    // =========================================================================
    // Gestion des buckets & table de slots statiques (zéro-alloc)
    // =========================================================================
    private static StaticArenaBucket ensureStaticBgBucket() {
        if (staticBgBucket == null) {
            staticBgBucket = new StaticArenaBucket(PASS_BG, 0, 8192); // ~256 Ko (128+ hologrammes)
        }
        return staticBgBucket;
    }

    private static StaticArenaBucket acquireStaticBucket(int passKind, int texId) {
        if (passKind == PASS_SHADOW_DECOR) {
            if (staticShadowDecorBucket == null) {
                staticShadowDecorBucket = new StaticArenaBucket(PASS_SHADOW_DECOR, 0, 4096);
            }
            return staticShadowDecorBucket;
        }
        if (passKind == PASS_FG_DECOR) {
            if (staticFgDecorBucket == null) {
                staticFgDecorBucket = new StaticArenaBucket(PASS_FG_DECOR, 0, 4096);
            }
            return staticFgDecorBucket;
        }
        if (texId <= 0) {
            return null;
        }
        StaticArenaBucket[] bank = (passKind == PASS_SHADOW_TEX) ? staticShadowTexBuckets : staticFgTexBuckets;
        int count = (passKind == PASS_SHADOW_TEX) ? staticShadowTexCount : staticFgTexCount;
        for (int i = 0; i < count; i++) {
            if (bank[i].texId == texId) {
                return bank[i];
            }
        }
        if (count >= bank.length) {
            return null;
        }
        int initCap = (count == 0) ? 32768 : 4096; // 1 Mo pour ASCII principal, 128 Ko par page Unicode
        StaticArenaBucket created = new StaticArenaBucket(passKind, texId, initCap);
        bank[count] = created;
        if (passKind == PASS_SHADOW_TEX) {
            staticShadowTexCount = count + 1;
        } else {
            staticFgTexCount = count + 1;
        }
        return created;
    }

    private static DynamicBucket acquireDynamicBucket(int passKind, int texId) {
        if (passKind == PASS_SHADOW_DECOR) {
            return dynShadowDecorBucket;
        }
        if (passKind == PASS_FG_DECOR) {
            return dynFgDecorBucket;
        }
        if (texId <= 0) {
            return null;
        }
        DynamicBucket[] bank = (passKind == PASS_SHADOW_TEX) ? dynShadowTexBuckets : dynFgTexBuckets;
        int count = (passKind == PASS_SHADOW_TEX) ? dynShadowTexCount : dynFgTexCount;
        for (int i = 0; i < count; i++) {
            if (bank[i].texId == texId) {
                return bank[i];
            }
        }
        if (count >= bank.length) {
            return null;
        }
        DynamicBucket b = bank[count];
        b.texId = texId;
        b.verts = 0;
        if (passKind == PASS_SHADOW_TEX) {
            dynShadowTexCount = count + 1;
        } else {
            dynFgTexCount = count + 1;
        }
        return b;
    }

    private static int mixEntityId(int id) {
        int h = id * 0x9E3779B9;
        return h ^ (h >>> 16);
    }

    private static StaticSlot findStaticSlot(int entityId) {
        int mask = staticTableMask;
        int idx = mixEntityId(entityId) & mask;
        while (true) {
            int k = staticKeys[idx];
            if (k == entityId) {
                return staticVals[idx];
            }
            if (k == EMPTY_KEY) {
                return null;
            }
            idx = (idx + 1) & mask;
        }
    }

    private static StaticSlot insertStaticSlot(int entityId) {
        if ((staticSlotCount + 1) * 4 >= staticKeys.length * 3) {
            rehashStaticTable(staticKeys.length << 1);
        }
        int mask = staticTableMask;
        int idx = mixEntityId(entityId) & mask;
        int firstTomb = -1;
        while (true) {
            int k = staticKeys[idx];
            if (k == entityId) {
                return staticVals[idx];
            }
            if (k == TOMBSTONE_KEY && firstTomb < 0) {
                firstTomb = idx;
            } else if (k == EMPTY_KEY) {
                int target = (firstTomb >= 0) ? firstTomb : idx;
                staticKeys[target] = entityId;
                StaticSlot slot = staticVals[target];
                if (slot == null) {
                    slot = new StaticSlot();
                    staticVals[target] = slot;
                }
                staticSlotCount++;
                return slot;
            }
            idx = (idx + 1) & mask;
        }
    }

    private static void removeStaticSlotIfPresent(int entityId) {
        if (staticSlotCount <= 0) {
            return;
        }
        int mask = staticTableMask;
        int idx = mixEntityId(entityId) & mask;
        while (true) {
            int k = staticKeys[idx];
            if (k == entityId) {
                StaticSlot s = staticVals[idx];
                if (s != null) {
                    s.clearAll();
                }
                staticKeys[idx] = TOMBSTONE_KEY;
                staticSlotCount--;
                return;
            }
            if (k == EMPTY_KEY) {
                return;
            }
            idx = (idx + 1) & mask;
        }
    }

    private static void rehashStaticTable(int newCap) {
        int[] oldKeys = staticKeys;
        StaticSlot[] oldVals = staticVals;
        int[] newKeys = createEmptyKeys(newCap);
        StaticSlot[] newVals = new StaticSlot[newCap];
        int newMask = newCap - 1;
        int live = 0;
        for (int i = 0; i < oldKeys.length; i++) {
            int k = oldKeys[i];
            if (k != EMPTY_KEY && k != TOMBSTONE_KEY && oldVals[i] != null) {
                int idx = mixEntityId(k) & newMask;
                while (newKeys[idx] != EMPTY_KEY) {
                    idx = (idx + 1) & newMask;
                }
                newKeys[idx] = k;
                newVals[idx] = oldVals[i];
                live++;
            }
        }
        staticKeys = newKeys;
        staticVals = newVals;
        staticTableMask = newMask;
        staticSlotCount = live;
    }

    private static void sweepStaleStaticSlots() {
        if (staticSlotCount <= 0) {
            return;
        }
        int curFrame = frameId;
        World world = lastWorld;
        int removed = 0;
        for (int i = 0; i < staticKeys.length; i++) {
            int k = staticKeys[i];
            if (k == EMPTY_KEY || k == TOMBSTONE_KEY) {
                continue;
            }
            StaticSlot s = staticVals[i];
            if (s == null) {
                staticKeys[i] = TOMBSTONE_KEY;
                staticSlotCount--;
                removed++;
                continue;
            }
            Entity ref = s.entityRef;
            boolean dead = (ref == null || ref.isDead || (world != null && ref.worldObj != world));
            boolean idle = (curFrame - s.lastSeenFrame) > STATIC_IDLE_EVICT_FRAMES;
            if (dead || idle) {
                s.clearAll();
                staticKeys[i] = TOMBSTONE_KEY;
                staticSlotCount--;
                removed++;
            }
        }
        if (removed > 0 && staticSlotCount == 0) {
            Arrays.fill(staticKeys, EMPTY_KEY);
        }
    }

    private static void clearStaticArenaKeepBuffers(boolean destroyTexBuckets) {
        for (int i = 0; i < staticKeys.length; i++) {
            int k = staticKeys[i];
            if (k != EMPTY_KEY && k != TOMBSTONE_KEY) {
                StaticSlot s = staticVals[i];
                if (s != null) {
                    s.clearAll();
                }
            }
            staticKeys[i] = EMPTY_KEY;
        }
        staticSlotCount = 0;
        if (staticBgBucket != null) staticBgBucket.resetAllocationsKeepBuffer();
        if (staticShadowDecorBucket != null) staticShadowDecorBucket.resetAllocationsKeepBuffer();
        if (staticFgDecorBucket != null) staticFgDecorBucket.resetAllocationsKeepBuffer();
        if (destroyTexBuckets) {
            for (int i = 0; i < staticShadowTexCount; i++) {
                staticShadowTexBuckets[i].destroyGl();
                staticShadowTexBuckets[i] = null;
            }
            staticShadowTexCount = 0;
            for (int i = 0; i < staticFgTexCount; i++) {
                staticFgTexBuckets[i].destroyGl();
                staticFgTexBuckets[i] = null;
            }
            staticFgTexCount = 0;
        } else {
            for (int i = 0; i < staticShadowTexCount; i++) {
                staticShadowTexBuckets[i].resetAllocationsKeepBuffer();
            }
            for (int i = 0; i < staticFgTexCount; i++) {
                staticFgTexBuckets[i].resetAllocationsKeepBuffer();
            }
        }
    }

    private static ByteBuffer ensureUploadScratch(int verts) {
        int needed = verts * VERTEX_STRIDE_BYTES;
        if (uploadScratchBuf == null || uploadScratchBuf.capacity() < needed) {
            int cap = Math.max(needed, 4096 * VERTEX_STRIDE_BYTES);
            uploadScratchBuf = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
        }
        uploadScratchBuf.clear();
        return uploadScratchBuf;
    }

    private static ByteBuffer ensureIndirectScratch(int bytes) {
        if (indirectScratchBuf == null || indirectScratchBuf.capacity() < bytes) {
            int cap = Math.max(bytes, 512 * INDIRECT_CMD_BYTES);
            indirectScratchBuf = ByteBuffer.allocateDirect(cap).order(ByteOrder.nativeOrder());
        }
        indirectScratchBuf.clear();
        return indirectScratchBuf;
    }

    private static void scheduleVboRetire(int vboId) {
        if (vboId <= 0) {
            return;
        }
        if (retiredVboCount >= retiredVboIds.length) {
            int newCap = retiredVboIds.length << 1;
            retiredVboIds = Arrays.copyOf(retiredVboIds, newCap);
            retiredVboFrames = Arrays.copyOf(retiredVboFrames, newCap);
        }
        retiredVboIds[retiredVboCount] = vboId;
        retiredVboFrames[retiredVboCount] = frameId + 3;
        retiredVboCount++;
    }

    private static void drainRetiredVbos(boolean forceAll) {
        if (retiredVboCount <= 0) {
            return;
        }
        int write = 0;
        for (int i = 0; i < retiredVboCount; i++) {
            if (forceAll || frameId >= retiredVboFrames[i]) {
                GlStateCache.deleteBufferSafe(retiredVboIds[i]);
            } else {
                retiredVboIds[write] = retiredVboIds[i];
                retiredVboFrames[write] = retiredVboFrames[i];
                write++;
            }
        }
        retiredVboCount = write;
    }

    public static void cleanup() {
        Arrays.fill(LABEL_CACHE, null);
        for (int i = 0; i < staticKeys.length; i++) {
            if (staticVals[i] != null) {
                staticVals[i].clearAll();
                staticVals[i] = null;
            }
            staticKeys[i] = EMPTY_KEY;
        }
        staticSlotCount = 0;

        if (staticBgBucket != null) {
            staticBgBucket.destroyGl();
            staticBgBucket = null;
        }
        if (staticShadowDecorBucket != null) {
            staticShadowDecorBucket.destroyGl();
            staticShadowDecorBucket = null;
        }
        if (staticFgDecorBucket != null) {
            staticFgDecorBucket.destroyGl();
            staticFgDecorBucket = null;
        }
        for (int i = 0; i < staticShadowTexCount; i++) {
            if (staticShadowTexBuckets[i] != null) {
                staticShadowTexBuckets[i].destroyGl();
                staticShadowTexBuckets[i] = null;
            }
        }
        staticShadowTexCount = 0;
        for (int i = 0; i < staticFgTexCount; i++) {
            if (staticFgTexBuckets[i] != null) {
                staticFgTexBuckets[i].destroyGl();
                staticFgTexBuckets[i] = null;
            }
        }
        staticFgTexCount = 0;

        drainRetiredVbos(true);

        GlStateCache.onVaoDeleted(dynamicVaoId);
        dynamicVaoId = GlStateCache.deleteVaoSafe(dynamicVaoId);
        dynamicVaoRingGen = -1;
        dynamicVaoEboId = -1;
        DYNAMIC_RING.destroy();
        INDIRECT_RING.destroy();

        dynBgBucket.reset();
        dynBgBucket.buf = null;
        dynShadowDecorBucket.reset();
        dynShadowDecorBucket.buf = null;
        dynFgDecorBucket.reset();
        dynFgDecorBucket.buf = null;
        for (int i = 0; i < dynShadowTexBuckets.length; i++) {
            dynShadowTexBuckets[i].reset();
            dynShadowTexBuckets[i].buf = null;
        }
        for (int i = 0; i < dynFgTexBuckets.length; i++) {
            dynFgTexBuckets[i].reset();
            dynFgTexBuckets[i].buf = null;
        }
        dynShadowTexCount = 0;
        dynFgTexCount = 0;
        Arrays.fill(resolvedRunBuckets, null);

        indirectScratchBuf = null;
        uploadScratchBuf = null;

        programId = GlStateCache.deleteProgramSafe(programId);
        uViewRelLoc = -1;
        uCamRightLoc = -1;
        uCamDownLoc = -1;
        uCamNormalLoc = -1;
        uZOffsetLoc = -1;
        uTexturedLoc = -1;
        glState = 0;
        hasVaoBaseVertex = false;
        hasGL31Copy = false;
        hasGL43Indirect = false;
        hasArbIndirect = false;
        indirectRingFailed = false;
        dynamicRingFailed = false;

        lastWorld = null;
        lastFontRenderer = null;
        originInitialized = false;
        fallbackCount = 0;
    }
}
