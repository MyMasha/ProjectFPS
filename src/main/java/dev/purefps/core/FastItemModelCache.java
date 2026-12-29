package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.client.resources.model.SimpleBakedModel;
import net.minecraft.client.resources.model.WeightedBakedModel;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumFacing;
import net.minecraftforge.client.model.ISmartBlockModel;
import net.minecraftforge.client.model.ISmartItemModel;
import net.minecraftforge.client.model.pipeline.LightUtil;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Arène VBO statique indexée (4 sommets/quad + QuadIndexBuffer GL_TRIANGLES) + VAO GL30 partagée
 * pour les IBakedModel d'items (MashClient 4.5.15) :
 * - Remplace les Display Lists GL_QUADS par UN SEUL VBO GL_STATIC_DRAW indexé (-33 % VRAM & bande passante)
 *   + UN SEUL VAO GL30 partagé ((firstVertex, vertexCount) par modèle) avec découpage <= MAX_USHORT_VERTICES.
 * - Redimensionnement 100 % GPU (GL31.glCopyBufferSubData + destruction différée de l'ancien VBO) :
 *   zéro copie shadow RAM dupliquée (économise jusqu'à 14 Mo RAM).
 * - N'insère JAMAIS les modèles dynamiques / inéligibles (eligibility == -1) dans CACHE.
 * - Capture et rejoue le bitmask SmartAnimations (animMask0/1) pour que les épées/items animés restent fluides.
 * - Purgé proprement à chaque rechargement de pack de ressources (RenderItem.onResourceManagerReload).
 */
public final class FastItemModelCache {

    public static final int GLINT_COLOR = -8372020;
    private static final int MAX_CACHED_MODELS = 1024;
    private static final int MAX_TINTED_ENTRIES = 256;
    private static final int TINTED_TABLE_MASK = 511; // 512 slots pour <= 256 entrées (charge <= 0.5)
    private static final int VERTEX_STRIDE = 28; // DefaultVertexFormats.ITEM : XYZ(12) + RGBA(4) + UV(8) + Normal3B+Pad1B(4)
    private static final int INITIAL_ARENA_VERTS = 32768;
    private static final int MAX_ARENA_VERTS = 524288; // ~14 Mo max VRAM (131 072 quads à 4 sommets/quad)
    private static final int RESIZE_FALLBACK_CHUNK_BYTES = 1024 * 1024; // 1 Mo temp uniquement sans GL 3.1

    public static final ModelResourceLocation CAST_ROD_LOC = new ModelResourceLocation("fishing_rod_cast", "inventory");
    public static final ModelResourceLocation BOW_PULL_0_LOC = new ModelResourceLocation("bow_pulling_0", "inventory");
    public static final ModelResourceLocation BOW_PULL_1_LOC = new ModelResourceLocation("bow_pulling_1", "inventory");
    public static final ModelResourceLocation BOW_PULL_2_LOC = new ModelResourceLocation("bow_pulling_2", "inventory");

    private static final IdentityHashMap<IBakedModel, CachedVboSlices> CACHE =
            new IdentityHashMap<IBakedModel, CachedVboSlices>(512);

    // Table ouverte bornée à 256 entrées (éviction FIFO + suppression backward-shift, zéro allocation au lookup)
    private static final TintedSlice[] TINTED_TABLE = new TintedSlice[TINTED_TABLE_MASK + 1];
    private static final TintedSlice[] TINTED_FIFO = new TintedSlice[MAX_TINTED_ENTRIES];
    private static int tintedCount = 0;
    private static int tintedFifoCursor = 0;

    private static final long[] TEMP_ANIM_MASKS = new long[2];
    private static int tempSingleTintIndex = -2;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean gl31CopySupported = false;
    private static boolean gl32BaseVertexSupported = false;
    private static boolean vaoFailed = false;
    private static boolean glFailed = false;

    private static int arenaVboId = -1;
    private static int arenaVaoId = -1;
    private static int arenaVaoEboId = -1;
    private static int arenaCapacityVerts = 0;
    private static int arenaUsedVerts = 0;

    private static final class CachedVboSlices {
        byte eligibility; // 1 = statique sans tint, 2 = statique avec tint (mono-tint index ou couleur uniforme)
        int singleTintIndex = -2; // -2 = aucun tint, >= 0 = tintIndex unique, -3 = multi-tint (fallback)
        int baseFirst = -1;
        int baseCount = 0;
        int glintFirst = -1;
        int glintCount = 0;
        long animMask0 = 0L;
        long animMask1 = 0L;
    }

    private static final class TintedSlice {
        IBakedModel model;
        int tintColor;
        boolean perQuad; // true = teinte uniquement les quads hasTintIndex(), false = teinte uniforme
        int first;
        int count;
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
                vboSupported = caps != null && caps.OpenGL15 && QuadIndexBuffer.isSupported();
                vaoSupported = caps != null && caps.OpenGL30;
                gl31CopySupported = caps != null && caps.OpenGL31;
                gl32BaseVertexSupported = caps != null && caps.OpenGL32;
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
                gl31CopySupported = false;
                gl32BaseVertexSupported = false;
            }
        }
        return vboSupported;
    }

    public static boolean tryRenderCached(IBakedModel model, int color) {
        return tryRenderCached(model, color, null);
    }

    public static boolean tryRenderCached(IBakedModel model, int color, ItemStack stack) {
        if (model == null || !isGlReady()) {
            return false;
        }

        // Rejet rapide hors cache des modèles dynamiques / moddés (ne pollue JAMAIS CACHE)
        if (model.isBuiltInRenderer()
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

        if (PureFPSConfig.smartAnimations && (entry.animMask0 | entry.animMask1) != 0L) {
            SmartAnimations.recordVisibleMasks(entry.animMask0, entry.animMask1);
        }

        if (color == -1 && entry.eligibility == 2) {
            if (stack == null || entry.singleTintIndex < 0) {
                return false;
            }
            Item item = stack.getItem();
            if (item == null) {
                return false;
            }
            int tintColor = item.getColorFromItemStack(stack, entry.singleTintIndex);
            if (EntityRenderer.anaglyphEnable) {
                tintColor = TextureUtil.anaglyphColor(tintColor);
            }
            tintColor |= 0xFF000000;
            return tryRenderTintedCached(model, tintColor, true);
        }

        if (color != -1 && color != GLINT_COLOR) {
            return tryRenderTintedCached(model, color, false);
        }

        int first = (color == -1) ? entry.baseFirst : entry.glintFirst;
        int count = (color == -1) ? entry.baseCount : entry.glintCount;
        if (first >= 0) {
            if (count > 0 && !drawArenaSlice(first, count)) {
                return false;
            }
            GlStateManager.resetColor();
            return true;
        }

        if (!compileModelIntoArena(model, color, entry)) {
            return false;
        }
        first = (color == -1) ? entry.baseFirst : entry.glintFirst;
        count = (color == -1) ? entry.baseCount : entry.glintCount;
        if (count > 0 && !drawArenaSlice(first, count)) {
            return false;
        }
        GlStateManager.resetColor();
        return true;
    }

    private static int tintedHash(IBakedModel model, int tintColor, boolean perQuad) {
        int h = System.identityHashCode(model) * 31 + tintColor;
        if (perQuad) {
            h ^= 0x5A5A5A5A;
        }
        h ^= (h >>> 16);
        return h & TINTED_TABLE_MASK;
    }

    private static TintedSlice findTintedEntry(IBakedModel model, int tintColor, boolean perQuad) {
        int mask = TINTED_TABLE_MASK;
        int idx = tintedHash(model, tintColor, perQuad);
        for (int probe = 0; probe <= mask; probe++) {
            TintedSlice cur = TINTED_TABLE[idx];
            if (cur == null) {
                return null;
            }
            if (cur.model == model && cur.tintColor == tintColor && cur.perQuad == perQuad) {
                return cur;
            }
            idx = (idx + 1) & mask;
        }
        return null;
    }

    private static void removeTintedEntry(TintedSlice victim) {
        int mask = TINTED_TABLE_MASK;
        int idx = tintedHash(victim.model, victim.tintColor, victim.perQuad);
        int found = -1;
        for (int probe = 0; probe <= mask; probe++) {
            TintedSlice cur = TINTED_TABLE[idx];
            if (cur == null) {
                return;
            }
            if (cur == victim) {
                found = idx;
                break;
            }
            idx = (idx + 1) & mask;
        }
        if (found < 0) {
            return;
        }
        int empty = found;
        int curIdx = (empty + 1) & mask;
        while (true) {
            TintedSlice cur = TINTED_TABLE[curIdx];
            if (cur == null) {
                TINTED_TABLE[empty] = null;
                return;
            }
            int home = tintedHash(cur.model, cur.tintColor, cur.perQuad);
            if (((curIdx - home) & mask) >= ((curIdx - empty) & mask)) {
                TINTED_TABLE[empty] = cur;
                empty = curIdx;
            }
            curIdx = (curIdx + 1) & mask;
        }
    }

    private static void putTintedEntry(IBakedModel model, int tintColor, boolean perQuad, int first, int count) {
        TintedSlice slot;
        if (tintedCount >= MAX_TINTED_ENTRIES) {
            slot = TINTED_FIFO[tintedFifoCursor];
            if (slot != null) {
                removeTintedEntry(slot);
            } else {
                slot = new TintedSlice();
            }
        } else {
            slot = new TintedSlice();
            tintedCount++;
        }
        slot.model = model;
        slot.tintColor = tintColor;
        slot.perQuad = perQuad;
        slot.first = first;
        slot.count = count;

        int mask = TINTED_TABLE_MASK;
        int idx = tintedHash(model, tintColor, perQuad);
        while (TINTED_TABLE[idx] != null) {
            idx = (idx + 1) & mask;
        }
        TINTED_TABLE[idx] = slot;
        TINTED_FIFO[tintedFifoCursor] = slot;
        tintedFifoCursor++;
        if (tintedFifoCursor >= MAX_TINTED_ENTRIES) {
            tintedFifoCursor = 0;
        }
    }

    private static boolean tryRenderTintedCached(IBakedModel model, int tintColor, boolean perQuad) {
        TintedSlice slice = findTintedEntry(model, tintColor, perQuad);
        if (slice != null) {
            if (slice.count > 0 && !drawArenaSlice(slice.first, slice.count)) {
                return false;
            }
            GlStateManager.resetColor();
            return true;
        }

        WorldRenderer wr = Tessellator.getInstance().getWorldRenderer();
        int firstVert;
        int quadVerts;
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.ITEM);
        try {
            EnumFacing[] facings = WorldLookupCaches.FACINGS;
            if (perQuad) {
                for (int i = 0; i < facings.length; i++) {
                    renderQuadListPerQuadTint(wr, model.getFaceQuads(facings[i]), tintColor);
                }
                renderQuadListPerQuadTint(wr, model.getGeneralQuads(), tintColor);
            } else {
                for (int i = 0; i < facings.length; i++) {
                    renderQuadList(wr, model.getFaceQuads(facings[i]), tintColor);
                }
                renderQuadList(wr, model.getGeneralQuads(), tintColor);
            }
            wr.finishDrawing();

            quadVerts = wr.getVertexCount() & ~3;
            if (quadVerts <= 0) {
                firstVert = 0;
                quadVerts = 0;
            } else {
                if ((long) arenaUsedVerts + (long) quadVerts > (long) MAX_ARENA_VERTS) {
                    return false;
                }
                firstVert = appendQuadsIndexed(wr.getByteBuffer(), quadVerts);
                if (firstVert < 0) {
                    return false;
                }
            }
        } finally {
            wr.reset();
        }

        putTintedEntry(model, tintColor, perQuad, firstVert, quadVerts);
        if (quadVerts > 0 && !drawArenaSlice(firstVert, quadVerts)) {
            return false;
        }
        GlStateManager.resetColor();
        return true;
    }

    private static void clearTintedCache() {
        Arrays.fill(TINTED_TABLE, null);
        Arrays.fill(TINTED_FIFO, null);
        tintedCount = 0;
        tintedFifoCursor = 0;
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
                int tintIdx = quad.getTintIndex();
                if (tintIdx < 0) {
                    tempSingleTintIndex = -3;
                } else if (tempSingleTintIndex == -2) {
                    tempSingleTintIndex = tintIdx;
                } else if (tempSingleTintIndex != tintIdx) {
                    tempSingleTintIndex = -3;
                }
            }
        }
        SmartAnimations.collectQuadsMask(quads, TEMP_ANIM_MASKS);
        return hasTint ? 1 : 0;
    }

    private static CachedVboSlices inspectStaticModel(IBakedModel model) {
        if (!(model instanceof SimpleBakedModel)
                && model.getClass() != WeightedBakedModel.class
                && !model.getClass().getName().startsWith("net.minecraftforge.client.model.")) {
            return null;
        }

        boolean hasTint = false;
        TEMP_ANIM_MASKS[0] = 0L;
        TEMP_ANIM_MASKS[1] = 0L;
        tempSingleTintIndex = -2;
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
        entry.singleTintIndex = hasTint ? tempSingleTintIndex : -2;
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

    private static void renderQuadListPerQuadTint(WorldRenderer wr, List<BakedQuad> quads, int tintColor) {
        if (quads != null) {
            for (int q = 0, sz = quads.size(); q < sz; q++) {
                BakedQuad quad = quads.get(q);
                if (quad != null) {
                    LightUtil.renderQuadColor(wr, quad, quad.hasTintIndex() ? tintColor : -1);
                }
            }
        }
    }

    private static boolean compileModelIntoArena(IBakedModel model, int color, CachedVboSlices entry) {
        WorldRenderer wr = Tessellator.getInstance().getWorldRenderer();
        int firstVert;
        int quadVerts;
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.ITEM);
        try {
            EnumFacing[] facings = WorldLookupCaches.FACINGS;
            for (int i = 0; i < facings.length; i++) {
                renderQuadList(wr, model.getFaceQuads(facings[i]), color);
            }
            renderQuadList(wr, model.getGeneralQuads(), color);
            wr.finishDrawing();

            quadVerts = wr.getVertexCount() & ~3;
            if (quadVerts <= 0) {
                firstVert = 0;
                quadVerts = 0;
            } else {
                if ((long) arenaUsedVerts + (long) quadVerts > (long) MAX_ARENA_VERTS) {
                    return false;
                }
                firstVert = appendQuadsIndexed(wr.getByteBuffer(), quadVerts);
                if (firstVert < 0) {
                    return false;
                }
            }
        } finally {
            wr.reset();
        }
        if (color == -1) {
            entry.baseFirst = firstVert;
            entry.baseCount = quadVerts;
        } else {
            entry.glintFirst = firstVert;
            entry.glintCount = quadVerts;
        }
        return true;
    }

    private static int appendQuadsIndexed(ByteBuffer srcQuadBytes, int quadVerts) {
        if (srcQuadBytes == null || quadVerts <= 0 || (quadVerts & 3) != 0) {
            return -1;
        }
        long quadBytesLong = (long) quadVerts * VERTEX_STRIDE;
        if (quadBytesLong <= 0L || quadBytesLong > Integer.MAX_VALUE || quadBytesLong > srcQuadBytes.capacity()) {
            return -1;
        }
        int quadBytes = (int) quadBytesLong;

        int firstVert = arenaUsedVerts;
        int neededVerts = firstVert + quadVerts;
        if (neededVerts < firstVert || !ensureArenaCapacity(neededVerts)) {
            return -1;
        }

        long byteOffset = (long) firstVert * VERTEX_STRIDE;
        int prevPos = srcQuadBytes.position();
        int prevLimit = srcQuadBytes.limit();
        boolean bound = false;
        try {
            srcQuadBytes.position(0);
            srcQuadBytes.limit(quadBytes);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
            bound = true;
            GL15.glBufferSubData(OpenGlHelper.GL_ARRAY_BUFFER, byteOffset, srcQuadBytes);
            arenaUsedVerts = neededVerts;
            return firstVert;
        } catch (RuntimeException | Error t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return -1;
        } finally {
            if (bound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
            srcQuadBytes.position(0);
            srcQuadBytes.limit(prevLimit);
            if (prevPos <= prevLimit) {
                srcQuadBytes.position(prevPos);
            }
        }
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
        enableItemClientStates();
        bindItemPointers(0L);
    }

    private static void enableItemClientStates() {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
    }

    private static void bindItemPointers(long baseByteOffset) {
        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOffset);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE, baseByteOffset + 12L);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOffset + 16L);
        GL11.glNormalPointer(GL11.GL_BYTE, VERTEX_STRIDE, baseByteOffset + 24L);
    }

    private static void disableItemClientStates() {
        GL11.glDisableClientState(GL11.GL_NORMAL_ARRAY);
        GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
    }

    static int nextArenaCapacity(int currentCap, int neededVerts) {
        int newCap = Math.max(INITIAL_ARENA_VERTS, currentCap <= 0 ? INITIAL_ARENA_VERTS : (currentCap << 1));
        while (newCap < neededVerts && newCap < MAX_ARENA_VERTS) {
            int doubled = newCap << 1;
            if (doubled <= newCap) {
                return MAX_ARENA_VERTS;
            }
            newCap = doubled;
        }
        return Math.min(newCap, MAX_ARENA_VERTS);
    }

    private static boolean ensureArenaCapacity(int neededVerts) {
        if (neededVerts <= 0 || neededVerts > MAX_ARENA_VERTS) {
            return false;
        }
        if (arenaVboId > 0 && neededVerts <= arenaCapacityVerts) {
            return true;
        }
        int newCap = nextArenaCapacity(arenaCapacityVerts, neededVerts);

        if (arenaVboId <= 0) {
            int genVbo = OpenGlHelper.glGenBuffers();
            if (genVbo <= 0) {
                glFailed = true;
                return false;
            }
            boolean bound = false;
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, genVbo);
                bound = true;
                GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE, GL15.GL_STATIC_DRAW);
                arenaVboId = genVbo;
                arenaCapacityVerts = newCap;
            } catch (RuntimeException | Error t) {
                GlStateCache.deleteBufferSafe(genVbo);
                if (t instanceof VirtualMachineError) {
                    throw (VirtualMachineError) t;
                }
                return false;
            } finally {
                if (bound) {
                    try {
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
            if (vaoSupported && gl32BaseVertexSupported && !vaoFailed) {
                rebuildArenaVao();
            }
            return true;
        }

        // Redimensionnement 100 % GPU (zéro copie RAM shadow dupliquée)
        int newVbo = OpenGlHelper.glGenBuffers();
        if (newVbo <= 0) {
            return false;
        }

        boolean arrayBound = false;
        boolean copyBound = false;
        boolean succeeded = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, newVbo);
            arrayBound = true;
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) newCap * VERTEX_STRIDE, GL15.GL_STATIC_DRAW);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            arrayBound = false;

            long copyBytes = (long) Math.max(0, Math.min(arenaUsedVerts, arenaCapacityVerts)) * VERTEX_STRIDE;
            if (copyBytes > 0L) {
                if (gl31CopySupported) {
                    GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, arenaVboId);
                    GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
                    copyBound = true;
                    GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0L, 0L, copyBytes);
                } else {
                    int chunkCap = (int) Math.min(copyBytes, RESIZE_FALLBACK_CHUNK_BYTES);
                    ByteBuffer tmp = ByteBuffer.allocateDirect(chunkCap).order(ByteOrder.nativeOrder());
                    long offset = 0L;
                    while (offset < copyBytes) {
                        int step = (int) Math.min((long) chunkCap, copyBytes - offset);
                        tmp.position(0);
                        tmp.limit(step);
                        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
                        arrayBound = true;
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

        if (!succeeded) {
            GlStateCache.deleteBufferSafe(newVbo);
            return false;
        }

        int oldVbo = arenaVboId;
        arenaVboId = newVbo;
        arenaCapacityVerts = newCap;
        // Destruction différée : zéro stall synchrone si le GPU lit encore l'ancien VBO
        ChunkRegionManager.scheduleBufferDelete(oldVbo);
        if (vaoSupported && gl32BaseVertexSupported && !vaoFailed) {
            rebuildArenaVao();
        }
        return true;
    }

    private static void rebuildArenaVao() {
        if (arenaVboId <= 0) {
            return;
        }
        boolean boundVao = false;
        try {
            // Prépare l'EBO partagé avant de lier le VAO afin de ne pas polluer le VAO courant
            GlStateCache.unbindVertexArray();
            int eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
            if (eboId <= 0) {
                GlStateCache.onVaoDeleted(arenaVaoId);
                arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
                arenaVaoEboId = -1;
                vaoFailed = true;
                return;
            }
            if (arenaVaoId <= 0) {
                arenaVaoId = GL30.glGenVertexArrays();
            }
            if (arenaVaoId <= 0) {
                vaoFailed = true;
                return;
            }
            GlStateCache.bindVertexArray(arenaVaoId);
            boundVao = true;
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                enableAndBindItemPointers();
                arenaVaoEboId = eboId;
            } finally {
                GlStateCache.unbindVertexArray();
                boundVao = false;
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
        } catch (RuntimeException | Error t) {
            try {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            } catch (Exception | LinkageError ignored2) {
            }
            if (boundVao) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored2) {
                }
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored2) {
            }
            GlStateCache.invalidateArrayBuffer();
            GlStateCache.onVaoDeleted(arenaVaoId);
            arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
            arenaVaoEboId = -1;
            vaoFailed = true;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
        }
    }

    private static boolean drawArenaSlice(int firstVert, int vertCount) {
        if (arenaVboId <= 0 || firstVert < 0 || vertCount <= 0) {
            return false;
        }
        if (gl32BaseVertexSupported && arenaVaoId > 0 && !vaoFailed) {
            int readyEbo = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
            if (readyEbo > 0 && arenaVaoEboId != readyEbo) {
                rebuildArenaVao();
            }
            if (readyEbo > 0 && arenaVaoId > 0 && !vaoFailed) {
                GlStateCache.bindVertexArray(arenaVaoId);
                try {
                    int remaining = vertCount;
                    int base = firstVert;
                    while (remaining > 0) {
                        int sliceVerts = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                                ? QuadIndexBuffer.MAX_USHORT_VERTICES
                                : remaining;
                        int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(sliceVerts);
                        GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L, base);
                        base += sliceVerts;
                        remaining -= sliceVerts;
                    }
                } finally {
                    GlStateCache.unbindVertexArray();
                }
                return true;
            }
        }

        GlStateCache.unbindVertexArray();
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(QuadIndexBuffer.MAX_USHORT_VERTICES);
        if (eboId <= 0) {
            return false;
        }
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
        try {
            enableItemClientStates();
            try {
                int remaining = vertCount;
                int base = firstVert;
                while (remaining > 0) {
                    int sliceVerts = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                            ? QuadIndexBuffer.MAX_USHORT_VERTICES
                            : remaining;
                    long byteOffset = (long) base * VERTEX_STRIDE;
                    bindItemPointers(byteOffset);
                    int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(sliceVerts);
                    GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
                    base += sliceVerts;
                    remaining -= sliceVerts;
                }
                return true;
            } finally {
                disableItemClientStates();
            }
        } finally {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    static void drawItemTrianglesVboOrVao(int vboId, int vaoId, int firstVert, int vertCount) {
        if (vaoId > 0) {
            GlStateCache.bindVertexArray(vaoId);
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, vertCount);
            } finally {
                GlStateCache.unbindVertexArray();
            }
            return;
        }
        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
        try {
            enableAndBindItemPointers();
            try {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstVert, vertCount);
            } finally {
                disableItemClientStates();
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    public static void cleanup() {
        clear();
    }

    public static void clear() {
        CACHE.clear();
        clearTintedCache();
        arenaUsedVerts = 0;
        arenaCapacityVerts = 0;
        vaoFailed = false;
        TEMP_ANIM_MASKS[0] = 0L;
        TEMP_ANIM_MASKS[1] = 0L;
        tempSingleTintIndex = -2;
        GlStateCache.onVaoDeleted(arenaVaoId);
        arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
        arenaVaoEboId = -1;
        arenaVboId = GlStateCache.deleteBufferSafe(arenaVboId);
    }
}
