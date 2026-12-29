package dev.purefps.core;

import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.VertexFormat;
import net.minecraft.client.renderer.vertex.VertexFormatElement;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.GLSync;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Remplace les client-side vertex arrays (VBO=0) et la triangulation CPU de GL_QUADS
 * émis par WorldVertexBufferUploader.draw(WorldRenderer) sous Mesa3D Zink & pilotes OpenGL :
 * - Ring VBO persistant cohérent triple-bufférisé (GL44 / ARB_buffer_storage + GLsync),
 *   avec repli GL15.glBufferSubData + orphaning (zéro glMapBufferRange/glUnmapBuffer par draw).
 * - Conversion des GL_QUADS en GL_TRIANGLES via QuadIndexBuffer (EBO uint16 partagé + découpage <= 65536).
 * - VAOs cachés par VertexFormat (avec GL32.glDrawElementsBaseVertex), ou repli pointeurs non-VAO.
 * - Préserve exactement les états client, les unités texture UV, GlStateManager.resetColor() et VBO=0.
 */
public final class ImmediateVboUploader {

    private static final int REGION_BYTES = 2 * 1024 * 1024;
    private static final int NUM_REGIONS = 3;
    private static final int TOTAL_BYTES = REGION_BYTES * NUM_REGIONS;
    private static final int MAX_CACHED_VAOS = 64;
    private static final long FENCE_TIMEOUT_NS = 500_000_000L;

    private static final int PERSISTENT_STORAGE_FLAGS =
            GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT | GL30.GL_MAP_WRITE_BIT;
    private static final int PERSISTENT_MAP_FLAGS =
            GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT | GL30.GL_MAP_UNSYNCHRONIZED_BIT;

    private static int capsState = 0; // 0=inconnu, 1=prêt, -1=indisponible
    private static boolean hasGL15 = false;
    private static boolean hasGL20 = false;
    private static boolean hasGL30 = false;
    private static boolean hasGL32 = false;
    private static boolean hasGL44 = false;
    private static boolean hasArbBufferStorage = false;

    private static int ringVboId = -1;
    private static boolean persistentMapped = false;
    private static ByteBuffer mappedRing = null;
    private static int writeOffset = 0;
    private static int currentRegion = 0;
    private static final GLSync[] regionFences = new GLSync[NUM_REGIONS];

    private static final Map<VertexFormat, Integer> VAO_CACHE = new IdentityHashMap<VertexFormat, Integer>(16);
    private static int cachedQuadEboId = -1;
    private static int compilingDisplayListDepth = 0;

    private ImmediateVboUploader() {
    }

    public static void beginCompileDisplayList() {
        compilingDisplayListDepth++;
    }

    public static void endCompileDisplayList() {
        if (compilingDisplayListDepth > 0) {
            compilingDisplayListDepth--;
        }
    }

    public static boolean isCompilingDisplayList() {
        return compilingDisplayListDepth > 0;
    }

    /**
     * Dessine le contenu de {@code worldRendererIn} via le ring VBO persistant et QuadIndexBuffer.
     *
     * @return {@code true} si le draw a été traité (l'appelant doit alors reset et annuler vanilla),
     *         {@code false} pour laisser le chemin vanilla s'exécuter sans modification.
     */
    public static boolean draw(WorldRenderer worldRendererIn) {
        if (worldRendererIn == null || isCompilingDisplayList()) {
            return false;
        }
        int vertexCount = worldRendererIn.getVertexCount();
        if (vertexCount <= 0) {
            return true;
        }
        VertexFormat format = worldRendererIn.getVertexFormat();
        if (format == null) {
            return false;
        }
        int stride = format.getNextOffset();
        ByteBuffer src = worldRendererIn.getByteBuffer();
        long byteLenLong = (long) vertexCount * (long) stride;
        if (src == null || !src.isDirect() || stride <= 0 || byteLenLong <= 0L
                || byteLenLong > src.capacity() || byteLenLong > Integer.MAX_VALUE) {
            return false;
        }
        int byteLen = (int) byteLenLong;
        if (byteLen > REGION_BYTES - stride) {
            return false;
        }
        if (!isFormatSupported(format)) {
            return false;
        }
        int drawMode = worldRendererIn.getDrawMode();
        if (drawMode == GL11.GL_QUADS && vertexCount < 4) {
            return true;
        }

        if (!ensureInitialized()) {
            return false;
        }

        boolean useVao = hasGL30 && hasGL32;
        boolean wantQuads = drawMode == GL11.GL_QUADS && (vertexCount & 3) == 0;
        int quadEboId = -1;
        if ((wantQuads || useVao) && QuadIndexBuffer.isSupported()) {
            quadEboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
        }
        boolean useIndexedQuads = wantQuads && quadEboId > 0;
        int vaoId = -1;
        if (useVao) {
            vaoId = getOrCreateVao(format, quadEboId);
            if (vaoId <= 0) {
                useVao = false;
            }
        }

        int alignedOffset = uploadSlice(src, byteLen, stride);
        if (alignedOffset < 0) {
            if (useVao) {
                GlStateCache.unbindVertexArray();
            }
            return false;
        }
        int baseVert = alignedOffset / stride;

        if (useVao) {
            drawWithVao(vaoId, format, drawMode, vertexCount, baseVert, useIndexedQuads);
        } else {
            drawWithoutVao(format, stride, drawMode, vertexCount, alignedOffset, baseVert, useIndexedQuads, quadEboId);
        }
        return true;
    }

    private static boolean ensureInitialized() {
        if (capsState == 0) {
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                if (caps == null || !caps.OpenGL15) {
                    capsState = -1;
                    return false;
                }
                hasGL15 = caps.OpenGL15;
                hasGL20 = caps.OpenGL20;
                hasGL30 = caps.OpenGL30;
                hasGL32 = caps.OpenGL32;
                hasGL44 = caps.OpenGL44;
                hasArbBufferStorage = caps.GL_ARB_buffer_storage;
                capsState = 1;
            } catch (Exception | LinkageError t) {
                capsState = -1;
                return false;
            }
        }
        if (capsState != 1 || !hasGL15) {
            return false;
        }
        if (ringVboId > 0) {
            return true;
        }

        int id = OpenGlHelper.glGenBuffers();
        if (id <= 0) {
            capsState = -1;
            return false;
        }

        // Tente d'abord le mapping persistant cohérent triple-bufférisé (GL44 / ARB_buffer_storage + GL32 GLsync)
        if (hasGL30 && hasGL32 && (hasGL44 || hasArbBufferStorage)) {
            if (initPersistentRing(id)) {
                ringVboId = id;
                persistentMapped = true;
                writeOffset = 0;
                currentRegion = 0;
                return true;
            }
        }

        // Repli propre : ring VBO GL_STREAM_DRAW alimenté par glBufferSubData + orphaning au wrap
        if (initSubDataRing(id)) {
            ringVboId = id;
            persistentMapped = false;
            mappedRing = null;
            writeOffset = 0;
            currentRegion = 0;
            return true;
        }

        GlStateCache.deleteBufferSafe(id);
        capsState = -1;
        return false;
    }

    private static boolean initPersistentRing(int id) {
        boolean mapped = false;
        boolean needsUnmap = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, id);
            if (hasGL44) {
                GL44.glBufferStorage(GL15.GL_ARRAY_BUFFER, TOTAL_BYTES, PERSISTENT_STORAGE_FLAGS);
            } else {
                ARBBufferStorage.glBufferStorage(GL15.GL_ARRAY_BUFFER, TOTAL_BYTES, PERSISTENT_STORAGE_FLAGS);
            }
            ByteBuffer buf = GL30.glMapBufferRange(
                    GL15.GL_ARRAY_BUFFER, 0L, TOTAL_BYTES, PERSISTENT_MAP_FLAGS, null);
            if (buf != null) {
                needsUnmap = true;
                if (buf.capacity() >= TOTAL_BYTES) {
                    mappedRing = buf.order(ByteOrder.nativeOrder());
                    mapped = true;
                    return true;
                }
            }
            return false;
        } catch (RuntimeException | LinkageError t) {
            return false;
        } finally {
            if (!mapped && needsUnmap) {
                try {
                    GL15.glUnmapBuffer(GL15.GL_ARRAY_BUFFER);
                } catch (Exception | LinkageError ignored) {
                }
                mappedRing = null;
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static boolean initSubDataRing(int id) {
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, id);
            GL15.glBufferData(GL15.GL_ARRAY_BUFFER, TOTAL_BYTES, GL15.GL_STREAM_DRAW);
            return true;
        } catch (RuntimeException | LinkageError t) {
            return false;
        } finally {
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static int alignUp(int offset, int stride) {
        int rem = offset % stride;
        return rem == 0 ? offset : offset + (stride - rem);
    }

    private static int uploadSlice(ByteBuffer src, int byteLen, int stride) {
        int prevPos = src.position();
        int prevLimit = src.limit();
        try {
            if (persistentMapped && mappedRing != null) {
                int aligned = alignUp(writeOffset, stride);
                int regionEnd = (currentRegion + 1) * REGION_BYTES;
                if (aligned + byteLen > regionEnd) {
                    int nextRegion = (currentRegion + 1) % NUM_REGIONS;
                    if (!waitFence(nextRegion)) {
                        return -1;
                    }
                    placeFence(currentRegion);
                    currentRegion = nextRegion;
                    aligned = alignUp(currentRegion * REGION_BYTES, stride);
                    regionEnd = (currentRegion + 1) * REGION_BYTES;
                    if (aligned + byteLen > regionEnd) {
                        return -1;
                    }
                }
                src.limit(byteLen);
                src.position(0);
                mappedRing.limit(aligned + byteLen);
                mappedRing.position(aligned);
                mappedRing.put(src);
                writeOffset = aligned + byteLen;
                return aligned;
            }

            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, ringVboId);
            int aligned = alignUp(writeOffset, stride);
            if (aligned + byteLen > TOTAL_BYTES) {
                // Orphaning complet uniquement au wrap-around
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, TOTAL_BYTES, GL15.GL_STREAM_DRAW);
                aligned = 0;
            }
            src.limit(byteLen);
            src.position(0);
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, aligned, src);
            writeOffset = aligned + byteLen;
            return aligned;
        } catch (RuntimeException | LinkageError t) {
            if (!persistentMapped) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            return -1;
        } finally {
            src.position(0);
            src.limit(prevLimit);
            src.position(prevPos);
        }
    }

    private static void drawWithVao(
            int vaoId, VertexFormat format, int drawMode, int vertexCount, int baseVert, boolean useIndexedQuads
    ) {
        GlStateCache.bindVertexArray(vaoId);
        try {
            if (useIndexedQuads) {
                int remaining = vertexCount;
                int chunkBase = baseVert;
                while (remaining >= 4) {
                    int chunkVerts = Math.min(remaining, QuadIndexBuffer.MAX_USHORT_VERTICES);
                    int indexCount = (chunkVerts >>> 2) * 6;
                    GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L, chunkBase);
                    remaining -= chunkVerts;
                    chunkBase += chunkVerts;
                }
            } else {
                GL11.glDrawArrays(drawMode, baseVert, vertexCount);
            }
        } finally {
            GlStateCache.unbindVertexArray();
            if (format.hasColor()) {
                GlStateManager.resetColor();
            }
            if (!persistentMapped) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
        }
    }

    private static void drawWithoutVao(
            VertexFormat format, int stride, int drawMode, int vertexCount,
            int alignedOffset, int baseVert, boolean useIndexedQuads, int quadEboId
    ) {
        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, ringVboId);
        boolean pointersEnabled = false;
        boolean eboBound = false;
        try {
            if (useIndexedQuads) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, quadEboId);
                eboBound = true;
                int remaining = vertexCount;
                int chunkVertOffset = 0;
                if (hasGL32) {
                    setupPointersAndEnable(format, stride, 0L);
                    pointersEnabled = true;
                    while (remaining >= 4) {
                        int chunkVerts = Math.min(remaining, QuadIndexBuffer.MAX_USHORT_VERTICES);
                        int indexCount = (chunkVerts >>> 2) * 6;
                        GL32.glDrawElementsBaseVertex(
                                GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L, baseVert + chunkVertOffset);
                        remaining -= chunkVerts;
                        chunkVertOffset += chunkVerts;
                    }
                } else {
                    while (remaining >= 4) {
                        int chunkVerts = Math.min(remaining, QuadIndexBuffer.MAX_USHORT_VERTICES);
                        int indexCount = (chunkVerts >>> 2) * 6;
                        long chunkByteOffset = (long) alignedOffset + (long) chunkVertOffset * stride;
                        setupPointersAndEnable(format, stride, chunkByteOffset);
                        pointersEnabled = true;
                        GL11.glDrawElements(GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L);
                        remaining -= chunkVerts;
                        chunkVertOffset += chunkVerts;
                    }
                }
            } else {
                setupPointersAndEnable(format, stride, 0L);
                pointersEnabled = true;
                GL11.glDrawArrays(drawMode, baseVert, vertexCount);
            }
        } finally {
            if (eboBound) {
                try {
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (pointersEnabled) {
                disablePointers(format);
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static boolean isFormatSupported(VertexFormat format) {
        List<VertexFormatElement> elements = format.getElements();
        int count = elements.size();
        if (count == 0) {
            return false;
        }
        for (int i = 0; i < count; i++) {
            VertexFormatElement elem = elements.get(i);
            VertexFormatElement.EnumUsage usage = elem.getUsage();
            switch (usage) {
                case POSITION:
                case COLOR:
                case UV:
                case PADDING:
                    break;
                case NORMAL:
                    if (elem.getElementCount() != 3) {
                        return false;
                    }
                    break;
                case GENERIC:
                    if (!hasGL20) {
                        return false;
                    }
                    break;
                default:
                    return false;
            }
        }
        return true;
    }

    private static int getOrCreateVao(VertexFormat format, int quadEboId) {
        if (quadEboId > 0 && cachedQuadEboId != quadEboId && !VAO_CACHE.isEmpty()) {
            deleteCachedVaos();
        }
        Integer existing = VAO_CACHE.get(format);
        if (existing != null) {
            return existing.intValue();
        }
        if (VAO_CACHE.size() >= MAX_CACHED_VAOS) {
            return -1;
        }
        int vao = GL30.glGenVertexArrays();
        if (vao <= 0) {
            return -1;
        }
        boolean ok = false;
        try {
            GlStateCache.bindVertexArray(vao);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, ringVboId);
            if (quadEboId > 0) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, quadEboId);
            }
            setupPointersAndEnable(format, format.getNextOffset(), 0L);
            ok = true;
        } catch (RuntimeException | LinkageError t) {
            return -1;
        } finally {
            try {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            } catch (Exception | LinkageError ignored) {
            }
            try {
                GlStateCache.unbindVertexArray();
            } catch (Exception | LinkageError ignored) {
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
            if (!ok) {
                GlStateCache.onVaoDeleted(vao);
                GlStateCache.deleteVaoSafe(vao);
            }
        }
        cachedQuadEboId = quadEboId;
        VAO_CACHE.put(format, Integer.valueOf(vao));
        return vao;
    }

    private static void setupPointersAndEnable(VertexFormat format, int stride, long baseByteOffset) {
        List<VertexFormatElement> elements = format.getElements();
        for (int i = 0, n = elements.size(); i < n; i++) {
            VertexFormatElement elem = elements.get(i);
            int elemCount = elem.getElementCount();
            int glType = elem.getType().getGlConstant();
            long offset = baseByteOffset + format.getOffset(i);
            switch (elem.getUsage()) {
                case POSITION:
                    GL11.glVertexPointer(elemCount, glType, stride, offset);
                    GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                    break;
                case NORMAL:
                    GL11.glNormalPointer(glType, stride, offset);
                    GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
                    break;
                case COLOR:
                    GL11.glColorPointer(elemCount, glType, stride, offset);
                    GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
                    break;
                case UV:
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit + elem.getIndex());
                    GL11.glTexCoordPointer(elemCount, glType, stride, offset);
                    GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    break;
                case PADDING:
                    break;
                case GENERIC:
                    int attrIdx = elem.getIndex();
                    GL20.glEnableVertexAttribArray(attrIdx);
                    GL20.glVertexAttribPointer(attrIdx, elemCount, glType, false, stride, offset);
                    break;
                default:
                    break;
            }
        }
    }

    private static void disablePointers(VertexFormat format) {
        List<VertexFormatElement> elements = format.getElements();
        for (int i = 0, n = elements.size(); i < n; i++) {
            VertexFormatElement elem = elements.get(i);
            switch (elem.getUsage()) {
                case POSITION:
                    GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
                    break;
                case NORMAL:
                    GL11.glDisableClientState(GL11.GL_NORMAL_ARRAY);
                    break;
                case COLOR:
                    GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
                    GlStateManager.resetColor();
                    break;
                case UV:
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit + elem.getIndex());
                    GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                    OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                    break;
                case PADDING:
                    break;
                case GENERIC:
                    GL20.glDisableVertexAttribArray(elem.getIndex());
                    break;
                default:
                    break;
            }
        }
    }

    private static void placeFence(int region) {
        deleteFence(region);
        try {
            regionFences[region] = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        } catch (Exception | LinkageError ignored) {
            regionFences[region] = null;
        }
    }

    private static boolean waitFence(int region) {
        GLSync fence = regionFences[region];
        if (fence == null) {
            return true;
        }
        try {
            int res = GL32.glClientWaitSync(fence, 0, 0L);
            if (res == GL32.GL_ALREADY_SIGNALED || res == GL32.GL_CONDITION_SATISFIED) {
                deleteFence(region);
                return true;
            }
            if (res == GL32.GL_WAIT_FAILED) {
                deleteFence(region);
                return false;
            }
            res = GL32.glClientWaitSync(fence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, FENCE_TIMEOUT_NS);
            if (res == GL32.GL_ALREADY_SIGNALED || res == GL32.GL_CONDITION_SATISFIED) {
                deleteFence(region);
                return true;
            }
            return false;
        } catch (Exception | LinkageError ignored) {
            deleteFence(region);
            return false;
        }
    }

    private static void deleteFence(int region) {
        GLSync fence = regionFences[region];
        if (fence != null) {
            regionFences[region] = null;
            try {
                GL32.glDeleteSync(fence);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static void deleteCachedVaos() {
        for (Integer vao : VAO_CACHE.values()) {
            if (vao != null && vao.intValue() > 0) {
                int vaoId = vao.intValue();
                GlStateCache.onVaoDeleted(vaoId);
                GlStateCache.deleteVaoSafe(vaoId);
            }
        }
        VAO_CACHE.clear();
        cachedQuadEboId = -1;
    }

    /**
     * Libère le ring VBO persistant, les fences GLsync et les VAOs cachés (à appeler au shutdown).
     */
    public static void cleanup() {
        for (int i = 0; i < NUM_REGIONS; i++) {
            deleteFence(i);
        }
        deleteCachedVaos();
        if (persistentMapped && ringVboId > 0) {
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, ringVboId);
                GL15.glUnmapBuffer(GL15.GL_ARRAY_BUFFER);
            } catch (Exception | LinkageError ignored) {
            } finally {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
        mappedRing = null;
        persistentMapped = false;
        ringVboId = GlStateCache.deleteBufferSafe(ringVboId);
        writeOffset = 0;
        currentRegion = 0;
        capsState = 0;
        compilingDisplayListDepth = 0;
    }
}
