package dev.purefps.client.ui;

import dev.purefps.core.GlStateCache;
import dev.purefps.core.PersistentRingBuffer;
import dev.purefps.core.QuadIndexBuffer;
import dev.purefps.module.MashCategory;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.BufferUtils;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;

/**
 * Moteur UI vectoriel SDF (Signed Distance Field) haute-fréquence MashClient 4.5.15 :
 * - Ring VBO GPU persistant cohérent triple-bufférisé (4 sommets/quad + VAO GL30 + QuadIndexBuffer GL_TRIANGLES) :
 *   -33 % bande passante CPU/GPU, 0 glMapBufferRange/glUnmapBuffer et 0 réallocation glBufferData par flush.
 * - Lignes diagonales tracées en 1 seul quad orienté (4 sommets au lieu de 25 cercles = 150 sommets).
 * - Fournit un viewport Bureau indépendant du GuiScale Minecraft (~1280x720 logiques).
 */
public final class NanoUiRenderer {

    public static final float DESKTOP_BASE_W = 1280.0F;
    public static final float DESKTOP_BASE_H = 720.0F;

    // 48 octets par sommet (4 sommets/quad indexés via QuadIndexBuffer GL_TRIANGLES) :
    // [0..8)   screenX, screenY (2 floats -> aPos, location 0)
    // [8..24)  localX, localY, halfW, halfH (4 floats -> aLocalHalf)
    // [24..36) radiusPx, borderPx, softnessPx (3 floats -> aParams)
    // [36..40) fillTop RGBA (4 ubytes norm -> aFillTop)
    // [40..44) fillBot RGBA (4 ubytes norm -> aFillBot)
    // [44..48) border  RGBA (4 ubytes norm -> aBorderCol)
    private static final int VERTEX_STRIDE_BYTES = 48;
    private static final int MAX_QUADS_PER_FLUSH = 2048;
    private static final int MAX_VERTS_PER_FLUSH = MAX_QUADS_PER_FLUSH * 4;
    private static final int BUFFER_CAPACITY_BYTES = MAX_VERTS_PER_FLUSH * VERTEX_STRIDE_BYTES;
    private static final int RING_CAPACITY_VERTS = 16384; // 768 Ko par région (triple-bufférisé persistant = 2.25 Mo)
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE_BYTES;

    private static final String VERTEX_SHADER_SRC =
            "#version 120\n"
            + "attribute vec2 aPos;\n"
            + "attribute vec4 aLocalHalf;\n"
            + "attribute vec3 aParams;\n"
            + "attribute vec4 aFillTop;\n"
            + "attribute vec4 aFillBot;\n"
            + "attribute vec4 aBorderCol;\n"
            + "varying vec4 vLocalHalf;\n"
            + "varying vec3 vParams;\n"
            + "varying vec4 vFillTop;\n"
            + "varying vec4 vFillBot;\n"
            + "varying vec4 vBorderCol;\n"
            + "void main() {\n"
            + "    vLocalHalf = aLocalHalf;\n"
            + "    vParams = aParams;\n"
            + "    vFillTop = aFillTop;\n"
            + "    vFillBot = aFillBot;\n"
            + "    vBorderCol = aBorderCol;\n"
            + "    gl_Position = gl_ModelViewProjectionMatrix * vec4(aPos, 0.0, 1.0);\n"
            + "}\n";

    private static final String FRAGMENT_SHADER_SRC =
            "#version 120\n"
            + "varying vec4 vLocalHalf;\n"
            + "varying vec3 vParams;\n"
            + "varying vec4 vFillTop;\n"
            + "varying vec4 vFillBot;\n"
            + "varying vec4 vBorderCol;\n"
            + "\n"
            + "float sdRoundBox(vec2 p, vec2 b, float r) {\n"
            + "    vec2 q = abs(p) - b + vec2(r);\n"
            + "    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;\n"
            + "}\n"
            + "\n"
            + "void main() {\n"
            + "    vec2 p = vLocalHalf.xy;\n"
            + "    vec2 halfSize = vLocalHalf.zw;\n"
            + "    float r = min(vParams.x, min(halfSize.x, halfSize.y));\n"
            + "    float borderPx = vParams.y;\n"
            + "    float softness = vParams.z;\n"
            + "    float d = sdRoundBox(p, halfSize, r);\n"
            + "    float gradT = clamp((p.y + halfSize.y) / max(halfSize.y * 2.0, 1.0), 0.0, 1.0);\n"
            + "    vec4 fillCol = mix(vFillTop, vFillBot, gradT);\n"
            + "\n"
            + "    if (softness > 1.5) {\n"
            + "        float s = 1.0 - smoothstep(-2.0, softness, d);\n"
            + "        gl_FragColor = vec4(fillCol.rgb, fillCol.a * s * s);\n"
            + "        return;\n"
            + "    }\n"
            + "\n"
            + "    float outerMask = 1.0 - smoothstep(-0.52, 0.52, d);\n"
            + "    vec4 col = fillCol;\n"
            + "    if (borderPx > 0.05 && vBorderCol.a > 0.002) {\n"
            + "        float innerMask = 1.0 - smoothstep(-0.52, 0.52, d + borderPx);\n"
            + "        float bf = clamp(outerMask - innerMask, 0.0, 1.0);\n"
            + "        vec3 mixedRgb = mix(fillCol.rgb, vBorderCol.rgb, bf);\n"
            + "        float mixedA = mix(fillCol.a, max(fillCol.a, vBorderCol.a), bf);\n"
            + "        col = vec4(mixedRgb, mixedA);\n"
            + "    }\n"
            + "    gl_FragColor = vec4(col.rgb, col.a * outerMask);\n"
            + "}\n";

    private static int shaderState = 0; // 0 = non initialisé, 1 = prêt, -1 = fallback
    private static int programId = 0;
    private static int attrPos = 0;
    private static int attrLocalHalf = -1;
    private static int attrParams = -1;
    private static int attrFillTop = -1;
    private static int attrFillBot = -1;
    private static int attrBorderCol = -1;

    private static ByteBuffer batchBuffer = null;
    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERTEX_STRIDE_BYTES);
    private static int ringVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;
    private static boolean hasGL30 = false;
    private static boolean hasGL32 = false;
    private static boolean vboFailed = false;
    private static int batchedVertices = 0;
    private static float cachedScaleFactor = 2.0F;
    private static float savedScaleBeforeDesktop = 2.0F;
    private static boolean desktopViewportActive = false;
    private static boolean batchActive = false;

    private NanoUiRenderer() {
    }

    /**
     * Borne {@code v} dans l'intervalle {@code [min, max]}.
     * Gère l'inversion {@code min > max} et retourne la borne inférieure si {@code v} est {@code NaN} ou infini.
     */
    public static float clamp(float v, float min, float max) {
        float lo = min;
        float hi = max;
        if (lo > hi) {
            lo = max;
            hi = min;
        }
        if (!Float.isFinite(v)) {
            return Float.isFinite(lo) ? lo : 0.0F;
        }
        if (v < lo) {
            return lo;
        }
        return v > hi ? hi : v;
    }

    /**
     * Borne l'entier {@code v} dans l'intervalle {@code [min, max]} (gère {@code min > max}).
     */
    public static int clamp(int v, int min, int max) {
        int lo = min;
        int hi = max;
        if (lo > hi) {
            lo = max;
            hi = min;
        }
        if (v < lo) {
            return lo;
        }
        return v > hi ? hi : v;
    }

    /**
     * Borne {@code v} dans {@code [0, 1]}. Retourne {@code 0.0F} si {@code v} est {@code NaN} ou infini.
     */
    public static float clamp01(float v) {
        if (!Float.isFinite(v) || v <= 0.0F) {
            return 0.0F;
        }
        return v >= 1.0F ? 1.0F : v;
    }

    /**
     * Remplace le canal alpha d'une couleur RGB ou ARGB par {@code alpha} (borné dans {@code [0, 255]}).
     */
    public static int withAlpha(int rgbOrArgb, int alpha) {
        int clampedAlpha = clamp(alpha, 0, 255);
        return (clampedAlpha << 24) | (rgbOrArgb & 0x00FFFFFF);
    }

    /**
     * Multiplie le canal alpha d'une couleur ARGB par {@code alphaMul} (borné dans {@code [0, 1]}).
     * Si {@code alphaMul} est {@code NaN} ou infini, le facteur est ramené à {@code 0.0F}.
     */
    public static int mulAlpha(int argb, float alphaMul) {
        float factor = clamp01(alphaMul);
        if (factor >= 0.995F) {
            return argb;
        }
        if (factor <= 0.0F) {
            return argb & 0x00FFFFFF;
        }
        int a = (argb >>> 24) & 0xFF;
        int na = Math.round(a * factor);
        return withAlpha(argb, na);
    }

    /**
     * Interpole linéairement deux couleurs ARGB selon {@code t} dans {@code [0, 1]}.
     */
    public static int lerpColor(int argbA, int argbB, float t) {
        float f = clamp01(t);
        if (f <= 0.001F) {
            return argbA;
        }
        if (f >= 0.999F) {
            return argbB;
        }
        int aA = (argbA >>> 24) & 0xFF;
        int rA = (argbA >>> 16) & 0xFF;
        int gA = (argbA >>> 8) & 0xFF;
        int bA = argbA & 0xFF;
        int aB = (argbB >>> 24) & 0xFF;
        int rB = (argbB >>> 16) & 0xFF;
        int gB = (argbB >>> 8) & 0xFF;
        int bB = argbB & 0xFF;
        int a = Math.round(aA + (aB - aA) * f);
        int r = Math.round(rA + (rB - rA) * f);
        int g = Math.round(gA + (gB - gA) * f);
        int b = Math.round(bA + (bB - bA) * f);
        return (clamp(a, 0, 255) << 24)
                | (clamp(r, 0, 255) << 16)
                | (clamp(g, 0, 255) << 8)
                | clamp(b, 0, 255);
    }

    /**
     * Dessine une micro-grille vectorielle discrète 1px (style Opti Client) sur la zone donnée.
     */
    public static void drawMicroGrid(float x, float y, float w, float h, float cellSize, int lineArgb) {
        if (((lineArgb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(w) || !Float.isFinite(h)
                || !Float.isFinite(cellSize)
                || w <= 0.0F || h <= 0.0F) {
            return;
        }
        float step = Math.max(12.0F, cellSize);
        float thickness = Math.max(0.65F, 1.0F / Math.max(1.0F, cachedScaleFactor));
        int maxLines = 120;

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            int count = 0;
            for (float gx = x + step; gx < x + w - 0.5F && count < maxLines; gx += step, count++) {
                drawRoundedRect(gx, y, thickness, h, 0.0F, lineArgb, 0, 0.0F);
            }
            count = 0;
            for (float gy = y + step; gy < y + h - 0.5F && count < maxLines; gy += step, count++) {
                drawRoundedRect(x, gy, w, thickness, 0.0F, lineArgb, 0, 0.0F);
            }
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Teste si le point {@code (mx, my)} se trouve dans le rectangle {@code [x, x + w] x [y, y + h]}.
     * Retourne {@code false} si la largeur/hauteur est négative ou si un paramètre est non fini.
     */
    public static boolean inside(float mx, float my, float x, float y, float w, float h) {
        if (w < 0.0F || h < 0.0F
                || !Float.isFinite(mx) || !Float.isFinite(my)
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(w) || !Float.isFinite(h)) {
            return false;
        }
        return mx >= x && mx <= x + w && my >= y && my <= y + h;
    }

    public static float desktopScale(Minecraft mc) {
        if (mc == null) {
            return 1.5F;
        }
        float w = Math.max(320, mc.displayWidth);
        float h = Math.max(240, mc.displayHeight);
        float s = Math.min(w / DESKTOP_BASE_W, h / DESKTOP_BASE_H);
        return clamp(s, 0.50F, 4.0F);
    }

    public static float desktopWidth(Minecraft mc) {
        if (mc == null) {
            return DESKTOP_BASE_W;
        }
        return Math.max(320, mc.displayWidth) / desktopScale(mc);
    }

    public static float desktopHeight(Minecraft mc) {
        if (mc == null) {
            return DESKTOP_BASE_H;
        }
        return Math.max(240, mc.displayHeight) / desktopScale(mc);
    }

    public static float desktopMouseX(Minecraft mc) {
        if (mc == null || !Mouse.isCreated()) {
            return 0.0F;
        }
        return Mouse.getX() / desktopScale(mc);
    }

    public static float desktopMouseY(Minecraft mc) {
        if (mc == null || !Mouse.isCreated()) {
            return 0.0F;
        }
        return (mc.displayHeight - Mouse.getY() - 1) / desktopScale(mc);
    }

    public static float desktopEventMouseX(Minecraft mc) {
        if (mc == null || !Mouse.isCreated()) {
            return 0.0F;
        }
        return Mouse.getEventX() / desktopScale(mc);
    }

    public static float desktopEventMouseY(Minecraft mc) {
        if (mc == null || !Mouse.isCreated()) {
            return 0.0F;
        }
        return (mc.displayHeight - Mouse.getEventY() - 1) / desktopScale(mc);
    }

    public static void beginDesktopViewport(Minecraft mc) {
        if (desktopViewportActive || mc == null) {
            return;
        }
        if (batchActive) {
            endBatch();
        }
        savedScaleBeforeDesktop = cachedScaleFactor;
        float ds = desktopScale(mc);
        float dw = Math.max(320, mc.displayWidth) / ds;
        float dh = Math.max(240, mc.displayHeight) / ds;
        cachedScaleFactor = Math.max(1.0F, ds);

        GL11.glMatrixMode(GL11.GL_PROJECTION);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glOrtho(0.0D, dw, dh, 0.0D, 1000.0D, 3000.0D);

        GL11.glMatrixMode(GL11.GL_MODELVIEW);
        GL11.glPushMatrix();
        GL11.glLoadIdentity();
        GL11.glTranslatef(0.0F, 0.0F, -2000.0F);
        desktopViewportActive = true;
    }

    public static void endDesktopViewport() {
        if (!desktopViewportActive) {
            return;
        }
        try {
            if (batchActive) {
                endBatch();
            }
        } finally {
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_PROJECTION);
            GL11.glPopMatrix();
            GL11.glMatrixMode(GL11.GL_MODELVIEW);
            cachedScaleFactor = savedScaleBeforeDesktop;
            desktopViewportActive = false;
        }
    }

    public static void enableDesktopScissor(Minecraft mc, float x, float y, float w, float h) {
        if (mc == null || mc.displayWidth <= 0 || mc.displayHeight <= 0) {
            return;
        }
        if (batchActive && batchedVertices > 0) {
            flushCurrentBatch();
        }
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || !Float.isFinite(h)) {
            GL11.glEnable(GL11.GL_SCISSOR_TEST);
            GL11.glScissor(0, 0, 0, 0);
            return;
        }
        float ds = desktopScale(mc);
        int dispW = mc.displayWidth;
        int dispH = mc.displayHeight;
        int x0 = clamp(Math.round(x * ds), 0, dispW);
        int x1 = clamp(Math.round((x + w) * ds), 0, dispW);
        int yBottom = clamp(dispH - Math.round((y + h) * ds), 0, dispH);
        int yTop = clamp(dispH - Math.round(y * ds), 0, dispH);
        int sw = Math.max(0, x1 - x0);
        int sh = Math.max(0, yTop - yBottom);
        GL11.glEnable(GL11.GL_SCISSOR_TEST);
        GL11.glScissor(x0, yBottom, sw, sh);
    }

    public static void setScaleFactor(int scaleFactor) {
        cachedScaleFactor = Math.max(1.0F, (float) scaleFactor);
    }

    public static float getScaleFactor() {
        return cachedScaleFactor;
    }

    private static ByteBuffer getBuffer() {
        if (batchBuffer == null) {
            batchBuffer = BufferUtils.createByteBuffer(BUFFER_CAPACITY_BYTES);
        }
        return batchBuffer;
    }

    public static void beginBatch() {
        if (batchActive) {
            return;
        }
        if (!ensureShader()) {
            return;
        }
        getBuffer().clear();
        batchedVertices = 0;
        batchActive = true;
    }

    public static void flushCurrentBatch() {
        if (!batchActive || batchedVertices <= 0) {
            batchedVertices = 0;
            if (batchBuffer != null) {
                batchBuffer.clear();
            }
            return;
        }

        ByteBuffer buf = getBuffer();
        int vertCount = batchedVertices;
        batchedVertices = 0;

        int quadCount = vertCount >> 2;
        if (quadCount <= 0) {
            buf.clear();
            return;
        }
        int indexCount = quadCount * 6;

        GlStateManager.enableBlend();
        GlStateManager.disableAlpha();
        GlStateManager.tryBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
        );
        GlStateManager.disableCull();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        int uploadBytes = vertCount * VERTEX_STRIDE_BYTES;
        buf.position(0);
        buf.limit(uploadBytes);

        try {
            boolean drewIndexedVbo = false;
            if (!vboFailed && OpenGlHelper.vboSupported && QuadIndexBuffer.isSupported()) {
                try {
                    int eboId = QuadIndexBuffer.ensureIndexBufferReady(MAX_VERTS_PER_FLUSH);
                    boolean ringMode = hasGL30 && hasGL32;

                    if (eboId > 0) {
                        boolean keepTargetBound = !ringMode;
                        long byteOffset = RING.upload(buf, uploadBytes, keepTargetBound);
                        if (byteOffset < 0L) {
                            if (RING.isFailed()) {
                                vboFailed = true;
                            }
                        } else {
                            int baseVert = (int) (byteOffset / VERTEX_STRIDE_BYTES);
                            boolean useVao = false;
                            if (ringMode) {
                                useVao = syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId);
                            }

                            GL20.glUseProgram(programId);
                            try {
                                if (useVao) {
                                    GlStateCache.bindVertexArray(ringVaoId);
                                    try {
                                        drawIndexedTriangles(true, baseVert, indexCount);
                                    } finally {
                                        GlStateCache.unbindVertexArray();
                                    }
                                } else {
                                    GlStateCache.unbindVertexArray();
                                    if (!keepTargetBound) {
                                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, RING.getBufferId());
                                        keepTargetBound = true;
                                    }
                                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                                    try {
                                        enableAndBindVboAttribs(ringMode ? 0L : byteOffset);
                                        drawIndexedTriangles(ringMode, baseVert, indexCount);
                                    } finally {
                                        disableAttribs();
                                        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                                    }
                                }
                            } finally {
                                GL20.glUseProgram(0);
                                if (keepTargetBound) {
                                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                                }
                            }
                            drewIndexedVbo = true;
                        }
                    }
                } catch (Exception | LinkageError ignored) {
                    vboFailed = true;
                    safeCleanupVboState();
                }
            }

            if (!drewIndexedVbo) {
                // Critique avec VBO supporté : délier GL_ARRAY_BUFFER avant de passer un ByteBuffer client !
                if (OpenGlHelper.vboSupported) {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                }
                GL20.glUseProgram(programId);
                try {
                    enableAttribs();
                    buf.limit(uploadBytes);
                    buf.position(0);
                    GL20.glVertexAttribPointer(attrPos, 2, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, buf);
                    buf.position(8);
                    GL20.glVertexAttribPointer(attrLocalHalf, 4, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, buf);
                    buf.position(24);
                    GL20.glVertexAttribPointer(attrParams, 3, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, buf);
                    buf.position(36);
                    GL20.glVertexAttribPointer(attrFillTop, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, buf);
                    buf.position(40);
                    GL20.glVertexAttribPointer(attrFillBot, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, buf);
                    buf.position(44);
                    GL20.glVertexAttribPointer(attrBorderCol, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, buf);
                    GL11.glDrawArrays(GL11.GL_QUADS, 0, vertCount);
                } finally {
                    disableAttribs();
                    GL20.glUseProgram(0);
                }
            }
        } finally {
            GlStateManager.enableCull();
            GlStateManager.enableAlpha();
            buf.clear();
        }
    }

    private static void drawIndexedTriangles(boolean ringMode, int baseVert, int indexCount) {
        if (ringMode && baseVert > 0) {
            GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
        } else {
            GL11.glDrawElements(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L);
        }
    }

    private static void safeCleanupVboState() {
        try { GlStateCache.unbindVertexArray(); } catch (Exception | LinkageError ignored) {}
        try { disableAttribs(); } catch (Exception | LinkageError ignored) {}
        try { GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0); } catch (Exception | LinkageError ignored) {}
        try { GL20.glUseProgram(0); } catch (Exception | LinkageError ignored) {}
        try { OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0); } catch (Exception | LinkageError ignored) {}
    }

    private static void enableAttribs() {
        GL20.glEnableVertexAttribArray(attrPos);
        GL20.glEnableVertexAttribArray(attrLocalHalf);
        GL20.glEnableVertexAttribArray(attrParams);
        GL20.glEnableVertexAttribArray(attrFillTop);
        GL20.glEnableVertexAttribArray(attrFillBot);
        GL20.glEnableVertexAttribArray(attrBorderCol);
    }

    private static boolean syncRingVao(int vboId, int generation, int eboId) {
        if (!hasGL30 || vboId <= 0 || eboId <= 0) {
            return false;
        }
        if (ringVaoId > 0 && vaoRingGeneration == generation && vaoEboId == eboId) {
            return true;
        }
        if (ringVaoId <= 0) {
            ringVaoId = GL30.glGenVertexArrays();
            if (ringVaoId <= 0) {
                return false;
            }
        }
        GlStateCache.bindVertexArray(ringVaoId);
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            enableAndBindVboAttribs(0L);
        } finally {
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        vaoRingGeneration = generation;
        vaoEboId = eboId;
        return true;
    }

    public static void cleanup() {
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        RING.destroy();
        if (programId > 0) {
            programId = GlStateCache.deleteProgramSafe(programId);
        }
        shaderState = 0;
        vboFailed = false;
        batchActive = false;
        batchedVertices = 0;
    }

    private static void enableAndBindVboAttribs(long baseOffset) {
        enableAttribs();
        GL20.glVertexAttribPointer(attrPos, 2, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, baseOffset);
        GL20.glVertexAttribPointer(attrLocalHalf, 4, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, baseOffset + 8L);
        GL20.glVertexAttribPointer(attrParams, 3, GL11.GL_FLOAT, false, VERTEX_STRIDE_BYTES, baseOffset + 24L);
        GL20.glVertexAttribPointer(attrFillTop, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, baseOffset + 36L);
        GL20.glVertexAttribPointer(attrFillBot, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, baseOffset + 40L);
        GL20.glVertexAttribPointer(attrBorderCol, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_STRIDE_BYTES, baseOffset + 44L);
    }

    private static void disableAttribs() {
        GL20.glDisableVertexAttribArray(attrBorderCol);
        GL20.glDisableVertexAttribArray(attrFillBot);
        GL20.glDisableVertexAttribArray(attrFillTop);
        GL20.glDisableVertexAttribArray(attrParams);
        GL20.glDisableVertexAttribArray(attrLocalHalf);
        GL20.glDisableVertexAttribArray(attrPos);
    }

    public static void endBatch() {
        if (!batchActive) {
            return;
        }
        try {
            flushCurrentBatch();
        } finally {
            batchActive = false;
        }
    }

    private static boolean ensureShader() {
        if (shaderState != 0) {
            return shaderState == 1;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            if (caps == null || !caps.OpenGL20) {
                shaderState = -1;
                return false;
            }
            hasGL30 = caps.OpenGL30;
            hasGL32 = caps.OpenGL32;
            // Seul aPos est fixé sur 0 ; le pilote attribue librement les autres sans collision gl_Color !
            int prog = GlStateCache.linkProgram(VERTEX_SHADER_SRC, FRAGMENT_SHADER_SRC, null, 0, "aPos");
            if (prog == 0) {
                shaderState = -1;
                return false;
            }

            attrPos = GL20.glGetAttribLocation(prog, "aPos");
            attrLocalHalf = GL20.glGetAttribLocation(prog, "aLocalHalf");
            attrParams = GL20.glGetAttribLocation(prog, "aParams");
            attrFillTop = GL20.glGetAttribLocation(prog, "aFillTop");
            attrFillBot = GL20.glGetAttribLocation(prog, "aFillBot");
            attrBorderCol = GL20.glGetAttribLocation(prog, "aBorderCol");

            if (attrPos < 0 || attrLocalHalf < 0 || attrParams < 0
                    || attrFillTop < 0 || attrFillBot < 0 || attrBorderCol < 0) {
                GlStateCache.deleteProgramSafe(prog);
                shaderState = -1;
                return false;
            }

            programId = prog;
            shaderState = 1;
            return true;
        } catch (Exception | LinkageError t) {
            shaderState = -1;
            return false;
        }
    }

    public static void drawShadow(float x, float y, float w, float h, float radiusGui, float spreadGui, int shadowArgb) {
        drawShadow(x, y, w, h, radiusGui, spreadGui, 1.5F, shadowArgb);
    }

    public static void drawShadow(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            float spreadGui,
            float offsetYGui,
            int shadowArgb
    ) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || !Float.isFinite(h)
                || w <= 0.0F || h <= 0.0F
                || ((shadowArgb >>> 24) & 0xFF) == 0
                || !ensureShader()) {
            return;
        }
        float safeRadius = Float.isFinite(radiusGui) ? Math.max(0.0F, radiusGui) : 0.0F;
        float safeSpread = Float.isFinite(spreadGui) ? Math.max(0.0F, spreadGui) : 0.0F;
        float safeOffY = Float.isFinite(offsetYGui) ? offsetYGui : 0.0F;
        float sf = cachedScaleFactor;
        float padGui = safeSpread + 2.0F;
        float qx0 = x - padGui;
        float qy0 = y - padGui + safeOffY;
        float qx1 = x + w + padGui;
        float qy1 = y + h + padGui + safeOffY;

        float halfQuadWpx = (qx1 - qx0) * sf * 0.5F;
        float halfQuadHpx = (qy1 - qy0) * sf * 0.5F;

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            appendQuad(
                    qx0, qy0, qx1, qy1,
                    halfQuadWpx, halfQuadHpx,
                    w * sf * 0.5F, h * sf * 0.5F,
                    safeRadius * sf,
                    0.0F,
                    Math.max(2.0F, safeSpread * sf),
                    shadowArgb,
                    shadowArgb,
                    0
            );
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Ombre d'élévation multi-couches (contact serré + ambiante douce) dans le même lot SDF (0 allocation).
     */
    public static void drawElevationShadow(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            UiThemePalette theme,
            boolean elevated,
            float alphaFactor
    ) {
        float a = clamp01(alphaFactor);
        if (a <= 0.004F || !Float.isFinite(w) || !Float.isFinite(h) || w <= 0.0F || h <= 0.0F) {
            return;
        }
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        float ambSpread = elevated ? 22.0F : 12.0F;
        float ambOffY = elevated ? 6.0F : 3.0F;
        float ambMul = elevated ? (pal.light ? 0.92F : 0.88F) : (pal.light ? 0.65F : 0.62F);
        float contactSpread = elevated ? 5.5F : 3.5F;
        float contactOffY = elevated ? 1.5F : 1.0F;
        float contactMul = elevated ? (pal.light ? 0.72F : 0.78F) : (pal.light ? 0.52F : 0.55F);

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            drawShadow(x, y, w, h, radiusGui, ambSpread, ambOffY, mulAlpha(pal.shadowColor, a * ambMul));
            drawShadow(x, y, w, h, radiusGui, contactSpread, contactOffY, mulAlpha(pal.shadowColor, a * contactMul));
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Filet spéculaire interne supérieur 1px le long de l'arête haute d'une surface arrondie (0 allocation).
     */
    public static void drawTopHighlight(float x, float y, float w, float radiusGui, int colorArgb) {
        if (((colorArgb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w)
                || w <= 4.0F) {
            return;
        }
        float safeRadius = Float.isFinite(radiusGui) ? Math.max(0.0F, radiusGui) : 0.0F;
        float inset = Math.min(w * 0.35F, Math.max(2.0F, safeRadius * 0.60F));
        float lineW = w - inset * 2.0F;
        if (lineW <= 1.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float px = Math.max(0.65F, 1.0F / sf);
        drawRoundedRect(x + inset, y + px, lineW, px, px * 0.5F, colorArgb, 0, 0.0F);
    }

    /**
     * Panneau de surface mat + dégradé subtil + bordure hairline + filet spéculaire haut dans le même lot SDF.
     */
    public static void drawSurfacePanel(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int fillTopArgb,
            int fillBottomArgb,
            int borderArgb,
            int highlightArgb,
            float borderPhysPx
    ) {
        if (!Float.isFinite(w) || !Float.isFinite(h) || w <= 0.0F || h <= 0.0F) {
            return;
        }
        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            drawRoundedGradient(x, y, w, h, radiusGui, fillTopArgb, fillBottomArgb, borderArgb, borderPhysPx);
            if (((highlightArgb >>> 24) & 0xFF) != 0) {
                drawTopHighlight(x, y, w, radiusGui, highlightArgb);
            }
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Carte élevée standard Linear/Opti Client : ombre douce multi-couches + fond arrondi + hairline 1px + filet spéculaire.
     */
    public static void drawElevatedCard(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            UiThemePalette theme,
            boolean elevated,
            boolean active,
            boolean hovered,
            float alphaFactor
    ) {
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        int fill = elevated
                ? pal.surfaceElevated
                : (active ? pal.cardBgActive : (hovered ? pal.cardBgHover : pal.cardBg));
        int border = active
                ? pal.cardBorderActive
                : (hovered ? pal.cardBorderHover : (elevated ? pal.shellBorder : pal.cardBorder));
        int highlight = (elevated || active) ? pal.innerHighlight : mulAlpha(pal.innerHighlight, 0.72F);
        drawElevatedCard(x, y, w, h, radiusGui, fill, border, highlight, pal, elevated, alphaFactor);
    }

    /**
     * Carte élevée avec couleurs explicites : ombre douce multi-couches + fond arrondi + hairline 1px + filet spéculaire.
     */
    public static void drawElevatedCard(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int fillArgb,
            int borderArgb,
            int highlightArgb,
            UiThemePalette theme,
            boolean elevated,
            float alphaFactor
    ) {
        float a = clamp01(alphaFactor);
        if (a <= 0.004F || !Float.isFinite(w) || !Float.isFinite(h) || w <= 0.0F || h <= 0.0F) {
            return;
        }
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            drawElevationShadow(x, y, w, h, radiusGui, pal, elevated, a);
            drawSurfacePanel(
                    x, y, w, h, radiusGui,
                    mulAlpha(fillArgb, a),
                    mulAlpha(fillArgb, a),
                    mulAlpha(borderArgb, a),
                    mulAlpha(highlightArgb, a),
                    1.0F
            );
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Barre de défilement verticale discrète (piste fine + curseur pilule avec états hover/drag, 0 allocation).
     */
    public static void drawScrollbar(
            float trackX,
            float trackY,
            float trackW,
            float trackH,
            float scroll,
            float maxScroll,
            float visibleH,
            boolean hovered,
            boolean dragging,
            UiThemePalette theme,
            float alphaFactor
    ) {
        float a = clamp01(alphaFactor);
        if (a <= 0.004F
                || !Float.isFinite(trackX) || !Float.isFinite(trackY)
                || !Float.isFinite(trackW) || !Float.isFinite(trackH)
                || !Float.isFinite(scroll) || !Float.isFinite(maxScroll)
                || trackW <= 0.5F || trackH <= 6.0F || maxScroll <= 0.5F) {
            return;
        }
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        float safeVis = (Float.isFinite(visibleH) && visibleH > 1.0F) ? visibleH : trackH;
        float totalH = safeVis + maxScroll;
        float ratio = clamp(safeVis / Math.max(1.0F, totalH), 0.10F, 1.0F);
        float minThumb = Math.min(trackH, 20.0F);
        float thumbH = clamp(trackH * ratio, minThumb, trackH);
        float frac = clamp01(scroll / maxScroll);
        float thumbY = trackY + (trackH - thumbH) * frac;

        float effW = (hovered || dragging) ? Math.max(trackW, 3.8F) : trackW;
        float effX = trackX - (effW - trackW) * 0.5F;
        float radius = effW * 0.5F;
        int thumbCol = dragging
                ? pal.accentFg
                : (hovered ? lerpColor(pal.scrollbarThumb, pal.textPrimary, 0.35F) : pal.scrollbarThumb);

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            drawRoundedRect(effX, trackY, effW, trackH, radius, mulAlpha(pal.scrollbarTrack, a), 0, 0.0F);
            drawRoundedRect(effX, thumbY, effW, thumbH, radius, mulAlpha(thumbCol, a), 0, 0.0F);
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Surcharge compacte de barre de défilement verticale pour grilles et tiroirs (piste 3px / 4px au survol).
     */
    public static void drawVerticalScrollbar(
            float trackX,
            float trackY,
            float trackH,
            float scroll,
            float maxScroll,
            float contentH,
            boolean hovered,
            UiThemePalette theme,
            float alphaFactor
    ) {
        if (!Float.isFinite(maxScroll) || maxScroll <= 0.5F) {
            return;
        }
        float totalH = (Float.isFinite(contentH) && contentH > maxScroll + 1.0F) ? contentH : (trackH + maxScroll);
        float visibleH = Math.max(1.0F, totalH - maxScroll);
        drawScrollbar(trackX, trackY, 3.0F, trackH, scroll, maxScroll, visibleH, hovered, false, theme, alphaFactor);
    }

    /**
     * Fondus de bord supérieur/inférieur (14px) signalant visuellement du contenu défilable hors cadre.
     */
    public static void drawScrollEdgeFades(
            float x,
            float y,
            float w,
            float h,
            float scroll,
            float maxScroll,
            int fadeColorArgb
    ) {
        if (((fadeColorArgb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(w) || !Float.isFinite(h)
                || !Float.isFinite(scroll) || !Float.isFinite(maxScroll)
                || w <= 0.0F || h <= 6.0F || maxScroll <= 0.5F) {
            return;
        }
        float fadeH = Math.min(14.0F, h * 0.25F);
        int transparent = withAlpha(fadeColorArgb, 0);
        boolean showTop = scroll > 2.0F;
        boolean showBot = scroll < maxScroll - 2.0F;
        if (!showTop && !showBot) {
            return;
        }
        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            if (showTop) {
                drawRoundedGradient(x, y, w, fadeH, 0.0F, fadeColorArgb, transparent, 0, 0.0F);
            }
            if (showBot) {
                drawRoundedGradient(x, y + h - fadeH, w, fadeH, 0.0F, transparent, fadeColorArgb, 0, 0.0F);
            }
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Anneau de focus clavier/sélection net autour d'un contrôle arrondi (0 allocation).
     */
    public static void drawFocusRing(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            UiThemePalette theme,
            float alphaFactor
    ) {
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawFocusRing(x, y, w, h, radiusGui, mulAlpha(pal.focusRing, alphaFactor), 1.5F * sf);
    }

    /**
     * Anneau de focus clavier/sélection avec couleur et épaisseur explicites.
     */
    public static void drawFocusRing(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int ringArgb,
            float strokePhysPx
    ) {
        if (((ringArgb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(w) || !Float.isFinite(h)
                || w <= 0.0F || h <= 0.0F) {
            return;
        }
        float safeRadius = Float.isFinite(radiusGui) ? Math.max(0.0F, radiusGui) : 0.0F;
        float outset = 1.5F;
        drawRoundedRect(
                x - outset,
                y - outset,
                w + outset * 2.0F,
                h + outset * 2.0F,
                safeRadius + outset,
                0x00000000,
                ringArgb,
                Math.max(1.0F, strokePhysPx)
        );
    }

    /**
     * Séparateur hairline net 1px physique (horizontal ou vertical).
     */
    public static void drawHairlineDivider(float x, float y, float length, boolean vertical, int colorArgb) {
        if (((colorArgb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(length) || length <= 0.0F) {
            return;
        }
        float thickness = Math.max(0.65F, 1.0F / Math.max(1.0F, cachedScaleFactor));
        if (vertical) {
            drawRoundedRect(x, y, thickness, length, 0.0F, colorArgb, 0, 0.0F);
        } else {
            drawRoundedRect(x, y, length, thickness, 0.0F, colorArgb, 0, 0.0F);
        }
    }

    /**
     * Badge pilule arrondi complet avec bordure hairline 1px optionnelle.
     */
    public static void drawPillBadge(
            float x,
            float y,
            float w,
            float h,
            int fillArgb,
            int borderArgb,
            float alphaFactor
    ) {
        float a = clamp01(alphaFactor);
        if (a <= 0.004F || !Float.isFinite(w) || !Float.isFinite(h) || w <= 0.0F || h <= 0.0F) {
            return;
        }
        float radius = h * 0.5F;
        float borderPx = ((borderArgb >>> 24) & 0xFF) != 0 ? 1.0F : 0.0F;
        drawRoundedRect(x, y, w, h, radius, mulAlpha(fillArgb, a), mulAlpha(borderArgb, a), borderPx);
    }

    /**
     * Piste segmentée (tabs / sélecteur multi-choix) avec curseur actif animable ({@code activePos} dans {@code [0, segmentCount-1]}).
     */
    public static void drawSegmentedTrack(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int segmentCount,
            float activePos,
            boolean accentActive,
            UiThemePalette theme,
            float alphaFactor
    ) {
        float a = clamp01(alphaFactor);
        if (a <= 0.004F || segmentCount <= 0
                || !Float.isFinite(w) || !Float.isFinite(h)
                || w <= 4.0F || h <= 4.0F) {
            return;
        }
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        float pad = 2.0F;
        float innerW = Math.max(1.0F, w - pad * 2.0F);
        float innerH = Math.max(1.0F, h - pad * 2.0F);
        float segW = innerW / (float) segmentCount;
        float pos = clamp(activePos, 0.0F, (float) (segmentCount - 1));
        float thumbX = x + pad + segW * pos;
        float thumbY = y + pad;
        float thumbR = Math.max(0.0F, Math.min(radiusGui - 1.5F, innerH * 0.5F));

        int trackFill = pal.light ? pal.pillBg : pal.inputBg;
        int thumbFill = accentActive ? pal.pillBgActive : pal.cardBgActive;
        int thumbBorder = accentActive ? 0 : pal.cardBorderHover;

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            drawRoundedRect(x, y, w, h, radiusGui, mulAlpha(trackFill, a), mulAlpha(pal.cardBorder, a), 1.0F);
            drawRoundedRect(
                    thumbX, thumbY, segW, innerH, thumbR,
                    mulAlpha(thumbFill, a),
                    mulAlpha(thumbBorder, a),
                    accentActive ? 0.0F : 1.0F
            );
            if (!accentActive) {
                drawTopHighlight(thumbX, thumbY, segW, thumbR, mulAlpha(pal.innerHighlight, a));
            }
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    public static void drawRoundedRect(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int fillArgb,
            int borderArgb,
            float borderPhysPx
    ) {
        drawRoundedGradient(x, y, w, h, radiusGui, fillArgb, fillArgb, borderArgb, borderPhysPx);
    }

    public static void drawRoundedGradient(
            float x,
            float y,
            float w,
            float h,
            float radiusGui,
            int fillTopArgb,
            int fillBottomArgb,
            int borderArgb,
            float borderPhysPx
    ) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || !Float.isFinite(h)
                || w <= 0.0F || h <= 0.0F) {
            return;
        }
        float safeRadius = Float.isFinite(radiusGui) ? Math.max(0.0F, radiusGui) : 0.0F;
        float safeBorder = Float.isFinite(borderPhysPx) ? Math.max(0.0F, borderPhysPx) : 0.0F;
        if (((fillTopArgb >>> 24) == 0) && ((fillBottomArgb >>> 24) == 0) && ((borderArgb >>> 24) == 0 || safeBorder <= 0.0F)) {
            return;
        }
        if (!ensureShader()) {
            drawRoundedCardFallback(x, y, w, h, fillTopArgb, fillBottomArgb, borderArgb, safeBorder);
            return;
        }

        float sf = cachedScaleFactor;
        float padGui = 1.0F;
        float qx0 = x - padGui;
        float qy0 = y - padGui;
        float qx1 = x + w + padGui;
        float qy1 = y + h + padGui;

        float halfQuadWpx = (qx1 - qx0) * sf * 0.5F;
        float halfQuadHpx = (qy1 - qy0) * sf * 0.5F;

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            appendQuad(
                    qx0, qy0, qx1, qy1,
                    halfQuadWpx, halfQuadHpx,
                    w * sf * 0.5F, h * sf * 0.5F,
                    safeRadius * sf,
                    safeBorder,
                    1.0F,
                    fillTopArgb,
                    fillBottomArgb,
                    borderArgb
            );
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    public static void drawCircle(float cx, float cy, float radiusGui, int fillArgb) {
        if (!Float.isFinite(radiusGui) || radiusGui <= 0.0F) {
            return;
        }
        float d = radiusGui * 2.0F;
        drawRoundedRect(cx - radiusGui, cy - radiusGui, d, d, radiusGui, fillArgb, 0, 0.0F);
    }

    public static void drawRing(float cx, float cy, float radiusGui, float thicknessPhysPx, int strokeArgb) {
        if (!Float.isFinite(radiusGui) || radiusGui <= 0.0F) {
            return;
        }
        float d = radiusGui * 2.0F;
        drawRoundedRect(cx - radiusGui, cy - radiusGui, d, d, radiusGui, 0x00000000, strokeArgb, thicknessPhysPx);
    }

    public static void drawLine(float x0, float y0, float x1, float y1, float thicknessGui, int argb) {
        if (((argb >>> 24) & 0xFF) == 0
                || !Float.isFinite(x0) || !Float.isFinite(y0)
                || !Float.isFinite(x1) || !Float.isFinite(y1)
                || !Float.isFinite(thicknessGui) || thicknessGui <= 0.0F) {
            return;
        }
        float dx = x1 - x0;
        float dy = y1 - y0;
        if (Math.abs(dy) < 0.01F) {
            float minX = Math.min(x0, x1);
            float len = Math.abs(dx);
            drawRoundedRect(minX, y0 - thicknessGui * 0.5F, Math.max(0.5F, len), thicknessGui, thicknessGui * 0.5F, argb, 0, 0.0F);
            return;
        }
        if (Math.abs(dx) < 0.01F) {
            float minY = Math.min(y0, y1);
            float len = Math.abs(dy);
            drawRoundedRect(x0 - thicknessGui * 0.5F, minY, thicknessGui, Math.max(0.5F, len), thicknessGui * 0.5F, argb, 0, 0.0F);
            return;
        }
        float len = (float) Math.sqrt((double) dx * dx + (double) dy * dy);
        if (len < 0.01F) {
            drawCircle(x0, y0, thicknessGui * 0.5F, argb);
            return;
        }
        if (!ensureShader()) {
            int steps = Math.max(2, Math.min(24, (int) (len / Math.max(0.8F, thicknessGui * 0.7F))));
            float r = thicknessGui * 0.55F;
            for (int i = 0; i <= steps; i++) {
                float t = (float) i / (float) steps;
                drawCircle(x0 + dx * t, y0 + dy * t, r, argb);
            }
            return;
        }
        float invLen = 1.0F / len;
        float ux = dx * invLen;
        float uy = dy * invLen;
        float nx = -uy;
        float ny = ux;
        float mx = (x0 + x1) * 0.5F;
        float my = (y0 + y1) * 0.5F;
        float halfThickness = Math.max(0.35F, thicknessGui * 0.5F);
        float halfBoxW = len * 0.5F + halfThickness;
        float halfBoxH = halfThickness;
        float padGui = 1.0F;
        float halfQuadW = halfBoxW + padGui;
        float halfQuadH = halfBoxH + padGui;

        float sf = cachedScaleFactor;
        float halfQuadWpx = halfQuadW * sf;
        float halfQuadHpx = halfQuadH * sf;
        float halfBoxWpx = halfBoxW * sf;
        float halfBoxHpx = halfBoxH * sf;

        float vx0 = mx - ux * halfQuadW + nx * halfQuadH;
        float vy0 = my - uy * halfQuadW + ny * halfQuadH;
        float vx1 = mx + ux * halfQuadW + nx * halfQuadH;
        float vy1 = my + uy * halfQuadW + ny * halfQuadH;
        float vx2 = mx + ux * halfQuadW - nx * halfQuadH;
        float vy2 = my + uy * halfQuadW - ny * halfQuadH;
        float vx3 = mx - ux * halfQuadW - nx * halfQuadH;
        float vy3 = my - uy * halfQuadW - ny * halfQuadH;

        boolean autoFlush = !batchActive;
        if (autoFlush) {
            beginBatch();
        }
        try {
            appendOrientedQuad(
                    vx0, vy0, vx1, vy1, vx2, vy2, vx3, vy3,
                    halfQuadWpx, halfQuadHpx,
                    halfBoxWpx, halfBoxHpx,
                    halfBoxHpx,
                    0.0F,
                    1.0F,
                    argb,
                    argb,
                    0
            );
        } finally {
            if (autoFlush) {
                endBatch();
            }
        }
    }

    /**
     * Interrupteur pilule compact multi-thèmes (28x15 px en viewport Bureau).
     */
    public static void drawCompactSwitch(float x, float y, boolean active, boolean hovered, float alphaFactor) {
        drawPillSwitch(x, y, 28.0F, 15.0F, active ? 1.0F : 0.0F, hovered, UiThemePalette.current(), alphaFactor);
    }

    /**
     * Interrupteur pilule net style Opti Client avec thème explicite.
     */
    public static void drawPillSwitch(
            float x,
            float y,
            boolean active,
            boolean hovered,
            UiThemePalette theme,
            float alphaFactor
    ) {
        drawPillSwitch(x, y, 28.0F, 15.0F, active ? 1.0F : 0.0F, hovered, theme, alphaFactor);
    }

    /**
     * Interrupteur pilule animé style Opti Client ({@code animProgress} dans {@code [0, 1]}).
     */
    public static void drawPillSwitch(
            float x,
            float y,
            float w,
            float h,
            float animProgress,
            boolean hovered,
            UiThemePalette theme,
            float alphaFactor
    ) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || !Float.isFinite(h)
                || w <= 0.0F || h <= 0.0F) {
            return;
        }
        UiThemePalette pal = theme != null ? theme : UiThemePalette.current();
        float t = clamp01(animProgress);
        int offTrack = hovered ? lerpColor(pal.toggleTrackOff, pal.cardBorderHover, 0.35F) : pal.toggleTrackOff;
        int trackCol = lerpColor(offTrack, pal.toggleTrackOn, t);
        int offBorder = hovered ? pal.cardBorderHover : pal.cardBorder;
        int onBorder = withAlpha(pal.toggleTrackOn, 0xCC);
        int borderCol = lerpColor(offBorder, onBorder, t);
        int knobCol = lerpColor(pal.toggleKnobOff, pal.toggleKnobOn, t);

        float radius = h * 0.5F;
        drawRoundedRect(
                x, y, w, h, radius,
                mulAlpha(trackCol, alphaFactor),
                mulAlpha(borderCol, alphaFactor),
                1.0F
        );
        float knobR = Math.max(2.0F, h * 0.36F);
        float pad = h * 0.5F;
        float knobCx = (x + pad) + (w - pad * 2.0F) * t;
        float knobCy = y + h * 0.5F;
        drawCircle(knobCx, knobCy, knobR, mulAlpha(knobCol, alphaFactor));
        if (pal.light) {
            drawRing(
                    knobCx,
                    knobCy,
                    knobR,
                    0.85F,
                    mulAlpha(pal.cardBorderHover, alphaFactor * (1.0F - t * 0.45F))
            );
        }
    }

    public static void drawSlider(float x, float y, float w, float fraction, int accentArgb, boolean hovered) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(w) || w <= 0.0F) {
            return;
        }
        UiThemePalette pal = UiThemePalette.current();
        float clamped = clamp01(fraction);
        float trackH = 4.0F;
        float trackY = y + 0.5F;
        int alpha = (accentArgb >>> 24) & 0xFF;
        float alphaFactor = alpha / 255.0F;
        drawRoundedRect(
                x, trackY, w, trackH, trackH * 0.5F,
                mulAlpha(pal.toggleTrackOff, alphaFactor),
                mulAlpha(hovered ? pal.cardBorderHover : pal.cardBorder, alphaFactor),
                1.0F
        );
        float fillW = Math.min(w, Math.max(trackH, w * clamped));
        if (clamped > 0.005F) {
            drawRoundedRect(x, trackY, fillW, trackH, trackH * 0.5F, accentArgb, 0, 0.0F);
        }
        float knobX = x + w * clamped;
        float knobY = trackY + trackH * 0.5F;
        float knobR = hovered ? 5.4F : 4.6F;
        drawCircle(knobX, knobY + 0.7F, knobR + 0.6F, mulAlpha(pal.shadowColor, alphaFactor * (pal.light ? 0.55F : 0.42F)));
        int outerKnob = pal.light ? pal.shellBg : pal.textPrimary;
        int ringCol = hovered ? accentArgb : pal.cardBorderHover;
        drawCircle(knobX, knobY, knobR, mulAlpha(outerKnob, alphaFactor));
        drawRing(knobX, knobY, knobR, 1.0F, mulAlpha(ringCol, alphaFactor));
    }

    private static final ResourceLocation MASH_MARK_TEX =
            new ResourceLocation("purefps", "textures/gui/mash_mark.png");

    private static final float[] STAR_COS = new float[10];
    private static final float[] STAR_SIN = new float[10];
    static {
        for (int i = 0; i < 10; i++) {
            double ang = -Math.PI * 0.5 + i * (Math.PI / 5.0);
            STAR_COS[i] = (float) Math.cos(ang);
            STAR_SIN[i] = (float) Math.sin(ang);
        }
    }

    /**
     * Dessine le logo haute définition MashClient (128x128 4x SSAA RGBA filtré GL_LINEAR).
     * Peut être appelé à l'intérieur ou en dehors d'un bloc beginBatch()/endBatch().
     */
    public static void drawBrandLogo(Minecraft mc, float cx, float cy, float size, float alphaFactor) {
        if (!Float.isFinite(cx) || !Float.isFinite(cy) || !Float.isFinite(size) || size <= 0.0F) {
            return;
        }
        float a = clamp01(alphaFactor);
        if (a <= 0.004F) {
            return;
        }
        if (batchActive) {
            flushCurrentBatch();
        }
        Minecraft client = mc != null ? mc : Minecraft.getMinecraft();
        if (client == null || client.getTextureManager() == null) {
            return;
        }
        float half = size * 0.5F;
        double x0 = cx - half;
        double y0 = cy - half;
        double x1 = cx + half;
        double y1 = cy + half;

        GlStateManager.enableTexture2D();
        GlStateManager.enableBlend();
        GlStateManager.disableAlpha();
        GlStateManager.tryBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
        );
        GlStateManager.color(1.0F, 1.0F, 1.0F, a);

        boolean began = false;
        try {
            client.getTextureManager().bindTexture(MASH_MARK_TEX);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);

            Tessellator tess = Tessellator.getInstance();
            WorldRenderer wr = tess.getWorldRenderer();
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            began = true;
            wr.pos(x0, y1, 0.0D).tex(0.0D, 1.0D).endVertex();
            wr.pos(x1, y1, 0.0D).tex(1.0D, 1.0D).endVertex();
            wr.pos(x1, y0, 0.0D).tex(1.0D, 0.0D).endVertex();
            wr.pos(x0, y0, 0.0D).tex(0.0D, 0.0D).endVertex();
            tess.draw();
            began = false;
        } finally {
            if (began) {
                try {
                    Tessellator.getInstance().getWorldRenderer().finishDrawing();
                } catch (Exception ignored) {
                }
            }
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.enableAlpha();
        }
    }

    /**
     * Icône vectorielle Play (triangle net à 3 arêtes SDF + cœur plein, zéro crénelage ni police Unicode).
     */
    public static void drawPlayIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float stroke = Math.max(1.35F, size * 0.16F);
        float xLeft = cx - size * 0.28F;
        float xTip = cx + size * 0.36F;
        float yHalf = size * 0.36F;
        // 3 arêtes SDF propres + cœur rempli (4 quads au total au lieu de 10 tranches)
        drawLine(xLeft, cy - yHalf, xLeft, cy + yHalf, stroke, argb);
        drawLine(xLeft, cy - yHalf, xTip, cy, stroke, argb);
        drawLine(xLeft, cy + yHalf, xTip, cy, stroke, argb);
        drawLine(xLeft + stroke * 0.42F, cy, xTip - stroke * 0.45F, cy, Math.max(1.5F, yHalf * 0.88F), argb);
    }

    /**
     * Icône vectorielle Chevron bas (popover de thème / déroulant).
     */
    public static void drawChevronDownIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float hw = size * 0.34F;
        float hh = size * 0.18F;
        float stroke = Math.max(1.15F, size * 0.14F);
        drawLine(cx - hw, cy - hh, cx, cy + hh, stroke, argb);
        drawLine(cx, cy + hh, cx + hw, cy - hh, stroke, argb);
    }

    /**
     * Icône vectorielle Réinitialiser (flèche circulaire anti-horaire SDF).
     */
    public static void drawResetIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float stroke = Math.max(1.15F, size * 0.12F);
        float r = size * 0.34F;
        drawRing(cx, cy, r, stroke * sf, argb);
        // Pointe de flèche en haut-gauche
        float tipX = cx - r * 0.78F;
        float tipY = cy - r * 0.62F;
        drawLine(tipX, tipY, tipX - size * 0.16F, tipY + size * 0.18F, stroke, argb);
        drawLine(tipX, tipY, tipX + size * 0.20F, tipY + size * 0.08F, stroke, argb);
    }

    /**
     * Icône vectorielle Dossier arrondi SDF (navigateur Resource Packs, parent ou sous-dossier).
     */
    public static void drawFolderIcon(
            float cx,
            float cy,
            float size,
            boolean parent,
            int tabArgb,
            int bodyArgb,
            int accentArgb
    ) {
        if (size <= 0.0F) {
            return;
        }
        float w = size * 0.78F;
        float h = size * 0.56F;
        float left = cx - w * 0.5F;
        float top = cy - h * 0.5F;
        float tabW = w * 0.44F;
        float tabH = Math.max(2.0F, h * 0.24F);
        // Onglet supérieur du dossier
        drawRoundedRect(left, top - tabH * 0.45F, tabW, tabH + 1.5F, 1.5F, tabArgb, 0, 0.0F);
        // Corps principal du dossier
        drawRoundedRect(left, top + tabH * 0.30F, w, h - tabH * 0.30F, 2.0F, bodyArgb, 0, 0.0F);
        // Panneau avant / flèche retour parent
        if (parent) {
            float ay = cy + h * 0.06F;
            float aw = size * 0.14F;
            float stroke = Math.max(1.1F, size * 0.08F);
            drawLine(cx - aw, ay + aw * 0.35F, cx, ay - aw * 0.65F, stroke, accentArgb);
            drawLine(cx, ay - aw * 0.65F, cx + aw, ay + aw * 0.35F, stroke, accentArgb);
            drawLine(cx, ay - aw * 0.55F, cx, ay + aw * 0.95F, stroke, accentArgb);
        } else {
            drawTopHighlight(left, top + tabH * 0.30F, w, 2.0F, accentArgb);
        }
    }

    /**
     * Icône vectorielle Réglages / Sous-paramètres (2 rails horizontaux + curseurs opposés).
     */
    public static void drawSlidersIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float w = size * 0.86F;
        float trackH = Math.max(1.3F, size * 0.115F);
        float yTop = cy - size * 0.22F;
        float yBot = cy + size * 0.22F;
        float knobR = Math.max(1.9F, size * 0.175F);

        drawRoundedRect(cx - w * 0.5F, yTop - trackH * 0.5F, w, trackH, trackH * 0.5F, argb, 0, 0.0F);
        drawCircle(cx + size * 0.16F, yTop, knobR, argb);

        drawRoundedRect(cx - w * 0.5F, yBot - trackH * 0.5F, w, trackH, trackH * 0.5F, argb, 0, 0.0F);
        drawCircle(cx - size * 0.16F, yBot, knobR, argb);
    }

    /**
     * Icône vectorielle Étoile 5 branches (pleine ou contour, anti-aliasée SDF).
     */
    public static void drawStarIcon(float cx, float cy, float size, boolean filled, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float rOut = size * 0.48F;
        float rIn = size * 0.21F;
        float prevX = 0.0F;
        float prevY = 0.0F;
        float firstX = 0.0F;
        float firstY = 0.0F;
        float stroke = filled ? 1.25F : 1.15F;
        float fillSpoke = filled ? Math.max(1.4F, size * 0.145F) : 0.0F;

        for (int i = 0; i < 10; i++) {
            boolean outer = (i & 1) == 0;
            float rad = outer ? rOut : rIn;
            float px = cx + STAR_COS[i] * rad;
            float py = cy + STAR_SIN[i] * rad;
            if (i == 0) {
                firstX = px;
                firstY = py;
            } else {
                drawLine(prevX, prevY, px, py, stroke, argb);
            }
            if (filled && outer) {
                drawLine(cx, cy, px, py, fillSpoke, argb);
            }
            prevX = px;
            prevY = py;
        }
        drawLine(prevX, prevY, firstX, firstY, stroke, argb);
        if (filled) {
            drawCircle(cx, cy, rIn * 1.05F, argb);
        }
    }

    /**
     * Icône vectorielle Haut-parleur (Son activé / coupé).
     */
    public static void drawSoundIcon(float cx, float cy, float size, boolean enabled, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        // Corps du haut-parleur
        drawRoundedRect(cx - size * 0.42F, cy - size * 0.17F, size * 0.20F, size * 0.34F, 1.0F, argb, 0, 0.0F);
        for (int i = 0; i < 5; i++) {
            float t = i / 4.0F;
            float sx = (cx - size * 0.24F) + (size * 0.26F) * t;
            float hh = size * (0.17F + 0.22F * t);
            drawRoundedRect(sx - 0.9F, cy - hh, 1.8F, hh * 2.0F, 0.9F, argb, 0, 0.0F);
        }
        if (enabled) {
            drawRoundedRect(cx + size * 0.15F, cy - size * 0.18F, 1.4F, size * 0.36F, 0.7F, argb, 0, 0.0F);
            drawRoundedRect(cx + size * 0.30F, cy - size * 0.31F, 1.4F, size * 0.62F, 0.7F, argb, 0, 0.0F);
        } else {
            float xA = cx + size * 0.14F;
            float xB = cx + size * 0.39F;
            float yA = cy - size * 0.18F;
            float yB = cy + size * 0.18F;
            drawLine(xA, yA, xB, yB, 1.35F, argb);
            drawLine(xA, yB, xB, yA, 1.35F, argb);
        }
    }

    /**
     * Icône vectorielle Fermer / Quitter (croix géométrique nette).
     */
    public static void drawCloseIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float r = size * 0.27F;
        drawLine(cx - r, cy - r, cx + r, cy + r, 1.45F, argb);
        drawLine(cx - r, cy + r, cx + r, cy - r, 1.45F, argb);
    }

    /**
     * Icône vectorielle Trou Noir / Disque d'accrétion (pour le son ambiant du menu).
     */
    public static void drawVortexIcon(float cx, float cy, float size, boolean enabled, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRing(cx, cy, size * 0.36F, 1.25F * sf, argb);
        drawCircle(cx, cy, size * 0.14F, argb);
        drawLine(cx - size * 0.48F, cy + size * 0.10F, cx + size * 0.48F, cy - size * 0.10F, 1.25F, argb);
        if (!enabled) {
            drawLine(cx - size * 0.40F, cy - size * 0.40F, cx + size * 0.40F, cy + size * 0.40F, 1.35F,
                    withAlpha(UiThemePalette.current().danger, (argb >>> 24) & 0xFF));
        }
    }

    /**
     * Icône vectorielle Grille 2x2 (Modules / HUD).
     */
    public static void drawGridIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float b = size * 0.36F;
        float g = size * 0.08F;
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRoundedRect(cx - b - g, cy - b - g, b, b, 1.2F, 0, argb, 1.2F * sf);
        drawRoundedRect(cx + g, cy - b - g, b, b, 1.2F, 0, argb, 1.2F * sf);
        drawRoundedRect(cx - b - g, cy + g, b, b, 1.2F, 0, argb, 1.2F * sf);
        drawRoundedRect(cx + g, cy + g, b, b, 1.2F, 0, argb, 1.2F * sf);
    }

    /**
     * Icône vectorielle Joueur Solo.
     */
    public static void drawUserIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRing(cx, cy - size * 0.19F, size * 0.18F, 1.25F * sf, argb);
        drawRoundedRect(cx - size * 0.32F, cy + size * 0.08F, size * 0.64F, size * 0.28F, size * 0.14F, 0, argb, 1.25F * sf);
    }

    /**
     * Icône vectorielle Réticule (PvP).
     */
    public static void drawCrosshairIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float r = size * 0.34F;
        drawRing(cx, cy, r, 1.2F * sf, argb);
        drawLine(cx - size * 0.48F, cy, cx - size * 0.20F, cy, 1.2F, argb);
        drawLine(cx + size * 0.20F, cy, cx + size * 0.48F, cy, 1.2F, argb);
        drawLine(cx, cy - size * 0.48F, cx, cy - size * 0.20F, 1.2F, argb);
        drawLine(cx, cy + size * 0.20F, cx, cy + size * 0.48F, 1.2F, argb);
    }

    /**
     * Icône vectorielle Œil (Visuel).
     */
    public static void drawEyeIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRoundedRect(cx - size * 0.44F, cy - size * 0.24F, size * 0.88F, size * 0.48F, size * 0.24F, 0, argb, 1.2F * sf);
        drawCircle(cx, cy, size * 0.13F, argb);
    }

    /**
     * Icône vectorielle Éclair (Hypixel / Réactivité).
     */
    public static void drawBoltIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        drawLine(cx + size * 0.08F, cy - size * 0.44F, cx - size * 0.22F, cy + size * 0.02F, 1.4F, argb);
        drawLine(cx - size * 0.22F, cy + size * 0.02F, cx + size * 0.16F, cy + size * 0.02F, 1.4F, argb);
        drawLine(cx + size * 0.16F, cy + size * 0.02F, cx - size * 0.08F, cy + size * 0.44F, 1.4F, argb);
    }

    /**
     * Icône vectorielle Globe (Monde).
     */
    public static void drawGlobeIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float r = size * 0.40F;
        drawRing(cx, cy, r, 1.2F * sf, argb);
        drawLine(cx - r * 0.92F, cy, cx + r * 0.92F, cy, 1.05F, argb);
        drawLine(cx, cy - r * 0.92F, cx, cy + r * 0.92F, 1.05F, argb);
    }

    /**
     * Icône vectorielle Puce GPU/CPU (Performance).
     */
    public static void drawCpuIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float s = size * 0.62F;
        drawRoundedRect(cx - s * 0.5F, cy - s * 0.5F, s, s, 2.0F, 0, argb, 1.2F * sf);
        float inner = size * 0.24F;
        drawRoundedRect(cx - inner * 0.5F, cy - inner * 0.5F, inner, inner, 1.0F, argb, 0, 0.0F);
        float p = size * 0.46F;
        drawLine(cx - size * 0.15F, cy - p, cx - size * 0.15F, cy - s * 0.5F, 1.1F, argb);
        drawLine(cx + size * 0.15F, cy - p, cx + size * 0.15F, cy - s * 0.5F, 1.1F, argb);
        drawLine(cx - size * 0.15F, cy + s * 0.5F, cx - size * 0.15F, cy + p, 1.1F, argb);
        drawLine(cx + size * 0.15F, cy + s * 0.5F, cx + size * 0.15F, cy + p, 1.1F, argb);
    }

    /**
     * Marque géométrique minimaliste style Opti Client (anneau net + cœur central).
     */
    public static void drawBrandMark(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRing(cx, cy, size * 0.44F, Math.max(1.5F, size * 0.145F) * sf, argb);
        drawCircle(cx, cy, Math.max(1.2F, size * 0.14F), argb);
    }

    /**
     * Icône vectorielle Engrenage (réglages de carte module, 8 dents géométriques nettes).
     */
    public static void drawGearIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float innerR = size * 0.25F;
        float midR = size * 0.34F;
        float outerR = size * 0.47F;
        float toothW = Math.max(1.05F, size * 0.12F);
        drawRing(cx, cy, innerR, Math.max(1.1F, size * 0.115F) * sf, argb);
        final float diag = 0.70710678F;
        // 4 dents cardinales
        drawLine(cx, cy - outerR, cx, cy - midR, toothW, argb);
        drawLine(cx, cy + midR, cx, cy + outerR, toothW, argb);
        drawLine(cx - outerR, cy, cx - midR, cy, toothW, argb);
        drawLine(cx + midR, cy, cx + outerR, cy, toothW, argb);
        // 4 dents diagonales
        drawLine(cx - outerR * diag, cy - outerR * diag, cx - midR * diag, cy - midR * diag, toothW, argb);
        drawLine(cx + midR * diag, cy - midR * diag, cx + outerR * diag, cy - outerR * diag, toothW, argb);
        drawLine(cx - outerR * diag, cy + outerR * diag, cx - midR * diag, cy + midR * diag, toothW, argb);
        drawLine(cx + midR * diag, cy + midR * diag, cx + outerR * diag, cy + outerR * diag, toothW, argb);
    }

    /**
     * Icône vectorielle Loupe (champ de recherche).
     */
    public static void drawSearchIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float r = size * 0.31F;
        float lx = cx - size * 0.10F;
        float ly = cy - size * 0.10F;
        drawRing(lx, ly, r, Math.max(1.15F, size * 0.115F) * sf, argb);
        drawLine(lx + r * 0.72F, ly + r * 0.72F, cx + size * 0.42F, cy + size * 0.42F, Math.max(1.25F, size * 0.12F), argb);
    }

    /**
     * Icône vectorielle Palette / Thème (anneau + 3 pastilles chromatiques).
     */
    public static void drawPaletteIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        drawRing(cx, cy, size * 0.42F, Math.max(1.15F, size * 0.11F) * sf, argb);
        float dotR = Math.max(1.1F, size * 0.095F);
        drawCircle(cx - size * 0.15F, cy - size * 0.10F, dotR, argb);
        drawCircle(cx + size * 0.03F, cy - size * 0.18F, dotR, argb);
        drawCircle(cx + size * 0.16F, cy - size * 0.03F, dotR, argb);
    }

    /**
     * Icône vectorielle Coche (sélection active dans popover de thème).
     */
    public static void drawCheckIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float stroke = Math.max(1.3F, size * 0.145F);
        drawLine(cx - size * 0.34F, cy + size * 0.02F, cx - size * 0.08F, cy + size * 0.28F, stroke, argb);
        drawLine(cx - size * 0.08F, cy + size * 0.28F, cx + size * 0.38F, cy - size * 0.26F, stroke, argb);
    }

    /**
     * Icône vectorielle Bouclier (armure, protection, hurtcam).
     */
    public static void drawShieldIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float stroke = Math.max(1.15F, size * 0.11F);
        float hw = size * 0.34F;
        float topY = cy - size * 0.38F;
        float midY = cy + size * 0.06F;
        float botY = cy + size * 0.42F;
        drawLine(cx - hw, topY, cx + hw, topY, stroke, argb);
        drawLine(cx - hw, topY, cx - hw, midY, stroke, argb);
        drawLine(cx + hw, topY, cx + hw, midY, stroke, argb);
        drawLine(cx - hw, midY, cx, botY, stroke, argb);
        drawLine(cx + hw, midY, cx, botY, stroke, argb);
    }

    /**
     * Icône vectorielle Compteur / Horloge (FPS, Ping, Temps).
     */
    public static void drawClockIcon(float cx, float cy, float size, int argb) {
        if (((argb >>> 24) & 0xFF) == 0 || size <= 0.0F) {
            return;
        }
        float sf = Math.max(1.0F, cachedScaleFactor);
        float stroke = Math.max(1.1F, size * 0.11F);
        drawRing(cx, cy, size * 0.40F, stroke * sf, argb);
        drawLine(cx, cy, cx, cy - size * 0.22F, stroke, argb);
        drawLine(cx, cy, cx + size * 0.18F, cy + size * 0.10F, stroke, argb);
    }

    /**
     * Icône vectorielle adaptée à un module précis (repli sur la catégorie si générique).
     */
    public static void drawModuleIcon(String moduleId, MashCategory cat, float cx, float cy, float size, int argb) {
        if (moduleId != null && !moduleId.isEmpty()) {
            if (moduleId.contains("zoom") || moduleId.contains("search")) {
                drawSearchIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("armor") || moduleId.contains("hurtcam") || moduleId.contains("shield") || moduleId.contains("durability")) {
                drawShieldIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("fps") || moduleId.contains("clock") || moduleId.contains("time") || moduleId.contains("ping") || moduleId.contains("stopwatch") || moduleId.contains("cooldown")) {
                drawClockIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("sprint") || moduleId.contains("combo") || moduleId.contains("speed") || moduleId.contains("fire") || moduleId.contains("autogg")) {
                drawBoltIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("freelook") || moduleId.contains("fullbright") || moduleId.contains("sky") || moduleId.contains("fog") || moduleId.contains("nametag")) {
                drawEyeIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("crosshair") || moduleId.contains("target") || moduleId.contains("hitbox") || moduleId.contains("hit_color") || moduleId.contains("reach")) {
                drawCrosshairIcon(cx, cy, size, argb);
                return;
            }
            if (moduleId.contains("sound") || moduleId.contains("mute") || moduleId.contains("vol")) {
                drawSoundIcon(cx, cy, size, !moduleId.contains("mute"), argb);
                return;
            }
            if (moduleId.contains("keystrokes") || moduleId.contains("wasd") || moduleId.contains("inventory") || moduleId.contains("hotbar")) {
                drawGridIcon(cx, cy, size, argb);
                return;
            }
        }
        drawCategoryIcon(cat, cx, cy, size, argb);
    }

    /**
     * Dessine l'icône vectorielle correspondant à une catégorie MashCategory.
     */
    public static void drawCategoryIcon(MashCategory cat, float cx, float cy, float size, int argb) {
        if (cat == null) {
            drawGridIcon(cx, cy, size, argb);
            return;
        }
        switch (cat) {
            case HUD:
                drawGridIcon(cx, cy, size, argb);
                break;
            case PVP:
                drawCrosshairIcon(cx, cy, size, argb);
                break;
            case VISUAL:
                drawEyeIcon(cx, cy, size, argb);
                break;
            case HYPIXEL:
                drawBoltIcon(cx, cy, size, argb);
                break;
            case WORLD:
                drawGlobeIcon(cx, cy, size, argb);
                break;
            case ENGINE:
                drawCpuIcon(cx, cy, size, argb);
                break;
            default:
                drawGridIcon(cx, cy, size, argb);
                break;
        }
    }

    /**
     * Fallback Tessellator 2D sans shader (chanfrein 2px + bordure hairline 1px) lorsque GLSL 1.20
     * n'est pas disponible. Restaure toujours l'état OpenGL dans un bloc {@code finally}.
     */
    private static void drawRoundedCardFallback(
            float x,
            float y,
            float w,
            float h,
            int fillTopArgb,
            int fillBottomArgb,
            int borderArgb,
            float borderPhysPx
    ) {
        GlStateManager.enableBlend();
        GlStateManager.disableTexture2D();
        GlStateManager.disableAlpha();
        GlStateManager.disableCull();
        GlStateManager.tryBlendFuncSeparate(
                GL11.GL_SRC_ALPHA,
                GL11.GL_ONE_MINUS_SRC_ALPHA,
                GL11.GL_ONE,
                GL11.GL_ONE_MINUS_SRC_ALPHA
        );
        boolean began = false;
        try {
            Tessellator tess = Tessellator.getInstance();
            WorldRenderer wr = tess.getWorldRenderer();
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            began = true;
            addFallbackRoundedCard(
                    wr,
                    x,
                    y,
                    w,
                    h,
                    fillTopArgb,
                    fillBottomArgb,
                    borderPhysPx > 0.0F ? borderArgb : 0
            );
            tess.draw();
            began = false;
        } finally {
            if (began) {
                try {
                    Tessellator.getInstance().getWorldRenderer().finishDrawing();
                } catch (Exception ignored) {
                }
            }
            GlStateManager.enableCull();
            GlStateManager.enableAlpha();
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    private static void addFallbackRoundedCard(
            WorldRenderer wr,
            float x,
            float y,
            float w,
            float h,
            int fillTopArgb,
            int fillBottomArgb,
            int borderArgb
    ) {
        if (wr == null || w <= 0.0F || h <= 0.0F) {
            return;
        }
        boolean hasFill = ((fillTopArgb >>> 24) != 0) || ((fillBottomArgb >>> 24) != 0);
        if (w < 4.0F || h < 4.0F) {
            if (hasFill) {
                addFallbackQuad(wr, x, y, x + w, y + h, fillTopArgb, fillBottomArgb);
            } else if ((borderArgb >>> 24) != 0) {
                addFallbackQuad(wr, x, y, x + w, y + h, borderArgb, borderArgb);
            }
            return;
        }
        if (hasFill) {
            // Corps central + bandes haut/bas (coins adoucis de 2px sans shader)
            addFallbackQuad(wr, x + 2.0F, y + 1.0F, x + w - 2.0F, y + 2.0F, fillTopArgb, fillTopArgb);
            addFallbackQuad(wr, x + 1.0F, y + 2.0F, x + w - 1.0F, y + h - 2.0F, fillTopArgb, fillBottomArgb);
            addFallbackQuad(wr, x + 2.0F, y + h - 2.0F, x + w - 2.0F, y + h - 1.0F, fillBottomArgb, fillBottomArgb);
        }
        if ((borderArgb >>> 24) != 0) {
            // Bordure hairline 1px
            addFallbackQuad(wr, x + 2.0F, y, x + w - 2.0F, y + 1.0F, borderArgb, borderArgb);
            addFallbackQuad(wr, x + 2.0F, y + h - 1.0F, x + w - 2.0F, y + h, borderArgb, borderArgb);
            addFallbackQuad(wr, x, y + 2.0F, x + 1.0F, y + h - 2.0F, borderArgb, borderArgb);
            addFallbackQuad(wr, x + w - 1.0F, y + 2.0F, x + w, y + h - 2.0F, borderArgb, borderArgb);
            // Pixels diagonaux des 4 coins
            addFallbackQuad(wr, x + 1.0F, y + 1.0F, x + 2.0F, y + 2.0F, borderArgb, borderArgb);
            addFallbackQuad(wr, x + w - 2.0F, y + 1.0F, x + w - 1.0F, y + 2.0F, borderArgb, borderArgb);
            addFallbackQuad(wr, x + 1.0F, y + h - 2.0F, x + 2.0F, y + h - 1.0F, borderArgb, borderArgb);
            addFallbackQuad(wr, x + w - 2.0F, y + h - 2.0F, x + w - 1.0F, y + h - 1.0F, borderArgb, borderArgb);
        }
    }

    private static void addFallbackQuad(
            WorldRenderer wr,
            float x1,
            float y1,
            float x2,
            float y2,
            int topArgb,
            int bottomArgb
    ) {
        if (x2 <= x1 || y2 <= y1) {
            return;
        }
        int ta = (topArgb >>> 24) & 0xFF;
        int tr = (topArgb >>> 16) & 0xFF;
        int tg = (topArgb >>> 8) & 0xFF;
        int tb = topArgb & 0xFF;
        int ba = (bottomArgb >>> 24) & 0xFF;
        int br = (bottomArgb >>> 16) & 0xFF;
        int bg = (bottomArgb >>> 8) & 0xFF;
        int bb = bottomArgb & 0xFF;
        wr.pos(x1, y2, 0.0D).color(br, bg, bb, ba).endVertex();
        wr.pos(x2, y2, 0.0D).color(br, bg, bb, ba).endVertex();
        wr.pos(x2, y1, 0.0D).color(tr, tg, tb, ta).endVertex();
        wr.pos(x1, y1, 0.0D).color(tr, tg, tb, ta).endVertex();
    }

    private static void appendQuad(
            float x0, float y0, float x1, float y1,
            float halfQuadWpx, float halfQuadHpx,
            float halfBoxWpx, float halfBoxHpx,
            float radiusPx, float borderPx, float softnessPx,
            int fillTopArgb, int fillBotArgb, int borderArgb
    ) {
        appendOrientedQuad(
                x0, y1,
                x1, y1,
                x1, y0,
                x0, y0,
                halfQuadWpx, halfQuadHpx,
                halfBoxWpx, halfBoxHpx,
                radiusPx, borderPx, softnessPx,
                fillTopArgb, fillBotArgb, borderArgb
        );
    }

    private static void appendOrientedQuad(
            float vx0, float vy0,
            float vx1, float vy1,
            float vx2, float vy2,
            float vx3, float vy3,
            float halfQuadWpx, float halfQuadHpx,
            float halfBoxWpx, float halfBoxHpx,
            float radiusPx, float borderPx, float softnessPx,
            int fillTopArgb, int fillBotArgb, int borderArgb
    ) {
        if (batchedVertices + 4 > MAX_VERTS_PER_FLUSH) {
            flushCurrentBatch();
        }
        ByteBuffer buf = getBuffer();
        int topAbgr = argbToLittleEndianRgba(fillTopArgb);
        int botAbgr = argbToLittleEndianRgba(fillBotArgb);
        int brdAbgr = argbToLittleEndianRgba(borderArgb);

        // Ordre {0, 1, 2, 2, 3, 0} identique à QuadIndexBuffer
        putVertex(buf, vx0, vy0, -halfQuadWpx, halfQuadHpx, halfBoxWpx, halfBoxHpx, radiusPx, borderPx, softnessPx, topAbgr, botAbgr, brdAbgr);
        putVertex(buf, vx1, vy1, halfQuadWpx, halfQuadHpx, halfBoxWpx, halfBoxHpx, radiusPx, borderPx, softnessPx, topAbgr, botAbgr, brdAbgr);
        putVertex(buf, vx2, vy2, halfQuadWpx, -halfQuadHpx, halfBoxWpx, halfBoxHpx, radiusPx, borderPx, softnessPx, topAbgr, botAbgr, brdAbgr);
        putVertex(buf, vx3, vy3, -halfQuadWpx, -halfQuadHpx, halfBoxWpx, halfBoxHpx, radiusPx, borderPx, softnessPx, topAbgr, botAbgr, brdAbgr);
        batchedVertices += 4;
    }

    private static void putVertex(
            ByteBuffer buf,
            float sx, float sy,
            float lx, float ly, float hw, float hh,
            float rad, float brd, float soft,
            int topAbgr, int botAbgr, int brdAbgr
    ) {
        buf.putFloat(sx);
        buf.putFloat(sy);
        buf.putFloat(lx);
        buf.putFloat(ly);
        buf.putFloat(hw);
        buf.putFloat(hh);
        buf.putFloat(rad);
        buf.putFloat(brd);
        buf.putFloat(soft);
        buf.putInt(topAbgr);
        buf.putInt(botAbgr);
        buf.putInt(brdAbgr);
    }

    private static int argbToLittleEndianRgba(int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return (a << 24) | (b << 16) | (g << 8) | r;
    }
}
