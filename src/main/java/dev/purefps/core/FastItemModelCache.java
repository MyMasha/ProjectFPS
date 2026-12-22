package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.client.resources.model.WeightedBakedModel;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.model.ISmartBlockModel;
import net.minecraftforge.client.model.ISmartItemModel;
import net.minecraftforge.client.model.pipeline.LightUtil;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Arène VBO statique GL_TRIANGLES + VAO GL30 partagée pour les IBakedModel d'items (MashClient 4.5.15) :
 * - Remplace intégralement les Display Lists GL_QUADS (tueuses de FPS sous Mesa/Zink et drivers modernes)
 *   par UN SEUL VBO GL_STATIC_DRAW + UN SEUL VAO GL30 partagé ((firstVertex, vertexCount) par modèle).
 * - N'insère JAMAIS les modèles dynamiques / inéligibles (eligibility == -1) dans CACHE.
 * - Capture et rejoue le bitmask SmartAnimations (animMask0/1) pour que les épées/items animés restent fluides.
 * - Purgé proprement à chaque rechargement de pack de ressources (RenderItem.onResourceManagerReload).
 */
public final class FastItemModelCache {

    public static final int GLINT_COLOR = -8372020;
    private static final int MAX_CACHED_MODELS = 1024;
    private static final int VERTEX_STRIDE = 28; // DefaultVertexFormats.ITEM : XYZ(12) + RGBA(4) + UV(8) + Normal3B+Pad1B(4)
    private static final int INITIAL_ARENA_VERTS = 32768;
    private static final int MAX_ARENA_VERTS = 524288; // ~14 Mo max VRAM

    public static final ModelResourceLocation CAST_ROD_LOC = new ModelResourceLocation("fishing_rod_cast", "inventory");
    public static final ModelResourceLocation BOW_PULL_0_LOC = new ModelResourceLocation("bow_pulling_0", "inventory");
    public static final ModelResourceLocation BOW_PULL_1_LOC = new ModelResourceLocation("bow_pulling_1", "inventory");
    public static final ModelResourceLocation BOW_PULL_2_LOC = new ModelResourceLocation("bow_pulling_2", "inventory");

    private static final IdentityHashMap<IBakedModel, CachedVboSlices> CACHE =
            new IdentityHashMap<IBakedModel, CachedVboSlices>(512);

    private static final long[] TEMP_ANIM_MASKS = new long[2];

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean glFailed = false;

    private static int arenaVboId = -1;
    private static int arenaVaoId = -1;
    private static int arenaCapacityVerts = 0;
    private static int arenaUsedVerts = 0;
    private static ByteBuffer arenaShadow = null;
    private static ByteBuffer uploadScratch = null;

    private static final class CachedVboSlices {
        byte eligibility; // 1 = statique sans tint, 2 = statique avec tint (seul glint est cacheable)
        int baseFirst = -1;
        int baseCount = 0;
        int glintFirst = -1;
        int glintCount = 0;
        long animMask0 = 0L;
        long animMask1 = 0L;
    }

    private FastItemModelCache() {
    }

    private static boolean isGlReady() {
        if (glFailed) {
            return false;
        }
        if (!capsChecked) {
            capsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                vboSupported = caps != null && caps.OpenGL15;
                vaoSupported = caps != null && caps.OpenGL30;
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
            }
        }
        return vboSupported;
    }

    public static boolean tryRenderCached(IBakedModel model, int color) {
        if (model == null || (color != -1 && color != GLINT_COLOR) || !isGlReady()) {
            return false;
        }

        // Rejet rapide hors cache des modèles dynamiques / moddés (ne pollue JAMAIS CACHE)
        if (model.isBuiltInRenderer()
                || model instanceof WeightedBakedModel
                || model instanceof ISmartItemModel
                || model instanceof ISmartBlockModel) {
            return false;
        }

        CachedVboSlices entry = CACHE.get(model);
        if (entry == null) {
            if (CACHE.size() >= MAX_CACHED_MODELS) {
                return false;
            }
            entry = inspectStaticModel(model);
            if (entry == null) {
                return false;
            }
            CACHE.put(model, entry);
        }

        if (color == -1 && entry.eligibility != 1) {
            return false;
        }

        if (PureFPSConfig.smartAnimations && (entry.animMask0 | entry.animMask1) != 0L) {
            SmartAnimations.recordVisibleMasks(entry.animMask0, entry.animMask1);
        }

        int first = (color == -1) ? entry.baseFirst : entry.glintFirst;
        int count = (color == -1) ? entry.baseCount : entry.glintCount;
        if (first >= 0) {
            if (count > 0) {
                drawArenaSlice(first, count);
            }
            GlStateManager.resetColor();
            return true;
        }

        if (!compileModelIntoArena(model, color, entry)) {
            return false;
        }
        first = (color == -1) ? entry.baseFirst : entry.glintFirst;
        count = (color == -1) ? entry.baseCount : entry.glintCount;
        if (count > 0) {
            drawArenaSlice(first, count);
        }
        GlStateManager.resetColor();
        return true;
    }

    private static int inspectQuads(List<BakedQuad> quads) {
        if (quads == null || quads.isEmpty()) {
            return 0;
        }
        boolean hasTint = false;
        for (int q = 0, sz = quads.size(); q < sz; q++) {
            BakedQuad quad = quads.get(q);
            if (quad == null) {
                return -1;
            }
            if (quad.hasTintIndex()) {
                hasTint = true;
            }
        }
        SmartAnimations.collectQuadsMask(quads, TEMP_ANIM_MASKS);
        return hasTint ? 1 : 0;
    }

    private static CachedVboSlices inspectStaticModel(IBakedModel model) {
        if (!(model instanceof SimpleBakedModel)
                && !model.getClass().getName().startsWith("net.minecraftforge.client.model.")) {
            return null;
        }

        boolean hasTint = false;
        TEMP_ANIM_MASKS[0] = 0L;
        TEMP_ANIM_MASKS[1] = 0L;
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        for (int i = 0; i < facings.length; i++) {
            int r = inspectQuads(model.getFaceQuads(facings[i]));
            if (r < 0) return null;
            if (r > 0) hasTint = true;
        }
        int gr = inspectQuads(model.getGeneralQuads());
        if (gr < 0) return null;
        if (gr > 0) hasTint = true;

        CachedVboSlices entry = new CachedVboSlices();
        entry.eligibility = (byte) (hasTint ? 2 : 1);
        entry.animMask0 = TEMP_ANIM_MASKS[0];
        entry.animMask1 = TEMP_ANIM_MASKS[1];
        return entry;
    }

    private static void renderQuadList(WorldRenderer wr, List<BakedQuad> quads, int color) {
        if (quads != null) {
            for (int q = 0, sz = quads.size(); q < sz; q++) {
                BakedQuad quad = quads.get(q);
                if (quad != null) {
                    LightUtil.renderQuadColor(wr, quad, color);
                }
            }
        }
    }

    private static boolean compileModelIntoArena(IBakedModel model, int color, CachedVboSlices entry) {
        WorldRenderer wr = Tessellator.getInstance().getWorldRenderer();
        int firstVert;
        int triVerts;
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.ITEM);
        try {
            EnumFacing[] facings = WorldLookupCaches.FACINGS;
            for (int i = 0; i < facings.length; i++) {
                renderQuadList(wr, model.getFaceQuads(facings[i]), color);
            }
            renderQuadList(wr, model.getGeneralQuads(), color);
            wr.finishDrawing();

            int quadVerts = wr.getVertexCount() & ~3;
            if (quadVerts <= 0) {
                firstVert = 0;
                triVerts = 0;
            } else {
                long triVertsLong = (long) (quadVerts >> 2) * 6L;
                if (triVertsLong <= 0L || (long) arenaUsedVerts + triVertsLong > (long) MAX_ARENA_VERTS) {
                    return false;
                }
                triVerts = (int) triVertsLong;
                firstVert = appendQuadsAsTriangles(wr.getByteBuffer(), quadVerts);
                if (firstVert < 0) {
                    return false;
                }
            }
        } finally {
            wr.reset();
        }
        if (color == -1) {
            entry.baseFirst = firstVert;
            entry.baseCount = triVerts;
        } else {
            entry.glintFirst = firstVert;
            entry.glintCount = triVerts;
        }
        return true;
    }

    private static int appendQuadsAsTriangles(ByteBuffer srcQuadBytes, int quadVerts) {
        int quadCount = quadVerts >> 2;
        long triVertsLong = (long) quadCount * 6L;
        long triBytesLong = triVertsLong * VERTEX_STRIDE;
        if (triVertsLong <= 0L || triBytesLong > Integer.MAX_VALUE) {
            return -1;
        }
        int triVerts = (int) triVertsLong;
        int triBytes = (int) triBytesLong;

        if (uploadScratch == null || uploadScratch.capacity() < triBytes) {
            int newCap = Math.max(triBytes, 16384);
            try {
                uploadScratch = ByteBuffer.allocateDirect(newCap).order(ByteOrder.nativeOrder());
            } catch (OutOfMemoryError oom) {
                return -1;
            }
        }
        expandQuads28ToTriangles(srcQuadBytes, quadCount, uploadScratch);
        if (uploadScratch.limit() < triBytes) {
            uploadScratch.clear();
            return -1;
        }

        int firstVert = arenaUsedVerts;
        int neededVerts = firstVert + triVerts;
        if (neededVerts < firstVert || !ensureArenaCapacity(neededVerts) || arenaShadow == null) {
            uploadScratch.clear();
            return -1;
        }

        int byteOffset = firstVert * VERTEX_STRIDE;
        if (byteOffset < 0 || byteOffset + triBytes > arenaShadow.capacity()) {
            uploadScratch.clear();
            return -1;
        }
        arenaShadow.limit(byteOffset + triBytes);
        arenaShadow.position(byteOffset);
        uploadScratch.position(0);
        uploadScratch.limit(triBytes);
        arenaShadow.put(uploadScratch);
        arenaShadow.clear();

        uploadScratch.position(0);
        uploadScratch.limit(triBytes);
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
        try {
            GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, (long) byteOffset, uploadScratch);
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            uploadScratch.clear();
        }

        arenaUsedVerts = neededVerts;
        return firstVert;
    }

    /**
     * Déplie N quads au format 28 octets/sommet (DefaultVertexFormats.ITEM) en 6*N sommets GL_TRIANGLES (0,1,2, 2,3,0).
     */
    static void expandQuads28ToTriangles(ByteBuffer src, int quadCount, ByteBuffer dst) {
        if (src == null || dst == null || quadCount <= 0) {
            if (dst != null) {
                dst.position(0);
                dst.limit(0);
            }
            return;
        }
        long reqSrcLong = (long) quadCount * (VERTEX_STRIDE * 4L);
        long reqDstLong = (long) quadCount * (VERTEX_STRIDE * 6L);
        if (reqSrcLong <= 0L || reqSrcLong > src.capacity() || reqDstLong > dst.capacity()) {
            dst.position(0);
            dst.limit(0);
            return;
        }
        int requiredSrcBytes = (int) reqSrcLong;
        int prevPos = src.position();
        int prevLimit = src.limit();
        dst.clear();
        try {
            if (prevLimit < requiredSrcBytes && src.capacity() >= requiredSrcBytes) {
                src.limit(requiredSrcBytes);
            }
            src.position(0);
            int sOff = 0;
            int dOff = 0;
            for (int q = 0; q < quadCount; q++) {
                copyVertex28(src, sOff,      dst, dOff);       // v0
                copyVertex28(src, sOff + 28, dst, dOff + 28);  // v1
                copyVertex28(src, sOff + 56, dst, dOff + 56);  // v2
                copyVertex28(src, sOff + 56, dst, dOff + 84);  // v2
                copyVertex28(src, sOff + 84, dst, dOff + 112); // v3
                copyVertex28(src, sOff,      dst, dOff + 140); // v0
                sOff += 112;
                dOff += 168;
            }
            dst.position(0);
            dst.limit(dOff);
        } finally {
            src.position(0);
            src.limit(prevLimit);
            src.position(prevPos);
        }
    }

    private static void copyVertex28(ByteBuffer src, int sOff, ByteBuffer dst, int dOff) {
        dst.putLong(dOff, src.getLong(sOff));
        dst.putLong(dOff + 8, src.getLong(sOff + 8));
        dst.putLong(dOff + 16, src.getLong(sOff + 16));
        dst.putInt(dOff + 24, src.getInt(sOff + 24));
    }

    static void enableAndBindItemPointers() {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE, 12L);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 16L);
        GL11.glNormalPointer(GL11.GL_BYTE, VERTEX_STRIDE, 24L);
    }

    private static boolean ensureArenaCapacity(int neededVerts) {
        if (neededVerts <= 0 || neededVerts > MAX_ARENA_VERTS) {
            return false;
        }
        if (arenaVboId > 0 && neededVerts <= arenaCapacityVerts) {
            return true;
        }
        int newCap = Math.max(INITIAL_ARENA_VERTS, arenaCapacityVerts << 1);
        while (newCap < neededVerts && newCap < MAX_ARENA_VERTS) {
            newCap <<= 1;
        }
        if (newCap > MAX_ARENA_VERTS) {
            newCap = MAX_ARENA_VERTS;
        }

        if (arenaVboId <= 0) {
            arenaVboId = OpenGlHelper.glGenBuffers();
            if (arenaVboId <= 0) {
                glFailed = true;
                return false;
            }
        }

        ByteBuffer nextShadow;
        try {
            nextShadow = ByteBuffer.allocateDirect(newCap * VERTEX_STRIDE).order(ByteOrder.nativeOrder());
        } catch (OutOfMemoryError oom) {
            return false;
        }
        if (arenaShadow != null && arenaUsedVerts > 0) {
            int usedBytes = arenaUsedVerts * VERTEX_STRIDE;
            arenaShadow.position(0);
            arenaShadow.limit(usedBytes);
            nextShadow.position(0);
            nextShadow.put(arenaShadow);
        }

        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
        try {
            if (arenaUsedVerts > 0) {
                nextShadow.position(0);
                nextShadow.limit(newCap * VERTEX_STRIDE);
                GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, nextShadow, GL15.GL_STATIC_DRAW);
            } else {
                GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE, GL15.GL_STATIC_DRAW);
            }
            arenaShadow = nextShadow;
            arenaCapacityVerts = newCap;

            if (vaoSupported && arenaVaoId <= 0) {
                arenaVaoId = GL30.glGenVertexArrays();
                if (arenaVaoId > 0) {
                    GL30.glBindVertexArray(arenaVaoId);
                    try {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
                        enableAndBindItemPointers();
                    } finally {
                        GL30.glBindVertexArray(0);
                    }
                }
            }
            return true;
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static void drawArenaSlice(int firstVert, int vertCount) {
        drawItemTrianglesVboOrVao(arenaVboId, arenaVaoId, firstVert, vertCount);
    }

    static void drawItemTrianglesVboOrVao(int vboId, int vaoId, int firstVert, int vertCount) {
        if (vaoId > 0) {
            GL30.glBindVertexArray(vaoId);
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, vertCount);
            } finally {
                GL30.glBindVertexArray(0);
            }
            return;
        }
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        try {
            enableAndBindItemPointers();
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, vertCount);
            } finally {
                GL11.glDisableClientState(GL11.GL_NORMAL_ARRAY);
                GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    public static void clear() {
        CACHE.clear();
        arenaUsedVerts = 0;
        arenaCapacityVerts = 0;
        arenaShadow = null;
        uploadScratch = null;
        TEMP_ANIM_MASKS[0] = 0L;
        TEMP_ANIM_MASKS[1] = 0L;
        arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
        arenaVboId = GlStateCache.deleteBufferSafe(arenaVboId);
    }
}
