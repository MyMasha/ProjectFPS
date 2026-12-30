package dev.purefps.core;

import com.mojang.authlib.GameProfile;
import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * VBO + VAO GL30 statique pré-baké + StaticSkullArena espace-monde pour les crânes vanilla :
 * 1. {@code StaticSkullArena} (TileEntitySkull du monde) : compile UNE SEULE FOIS les crânes en coordonnées
 *    monde relatives à un ancrage entier (anchorX, anchorY, anchorZ), groupés par (glTexId, combinedLight)
 *    via table de hachage ouverte O(1) (0 ResourceLocation.equals(), 0 recalcul sommet CPU, 0 upload/frame).
 *    En rotation caméra / Freelook 360°, fusionne les plages contiguës visibles sans reconstruire le VBO.
 * 2. Voie dynamique différée ({@link #deferSkull}) avec table de hachage O(1) conservée pour les crânes
 *    non-statiques / personnalisés et rétro-compatibilité totale.
 * 3. Voie unitaire ({@link #tryDrawStaticSkull}) pour inventaires, joueurs et ArmorStands.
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
    private static final float DEG_TO_RAD = 0.017453292519943295F;

    private static final ResourceLocation VANILLA_SKELETON_TEX =
            new ResourceLocation("textures/entity/skeleton/skeleton.png");
    private static final ResourceLocation VANILLA_WITHER_TEX =
            new ResourceLocation("textures/entity/skeleton/wither_skeleton.png");
    private static final ResourceLocation VANILLA_ZOMBIE_TEX =
            new ResourceLocation("textures/entity/zombie/zombie.png");
    private static final ResourceLocation VANILLA_CREEPER_TEX =
            new ResourceLocation("textures/entity/creeper/creeper.png");

    // ---- StaticSkullArena (arène espace-monde persistante indexée par glTexId O(1)) ----
    private static final int MAX_ARENA_SKULLS = 2048;
    private static final int TE_MAP_SIZE = 4096;
    private static final int TE_MAP_MASK = TE_MAP_SIZE - 1;
    private static final int MAX_ARENA_GROUPS = 1024;
    private static final int GROUP_HASH_SIZE = 2048;
    private static final int GROUP_HASH_MASK = GROUP_HASH_SIZE - 1;
    private static final long EMPTY_GROUP_KEY = Long.MIN_VALUE;
    private static final int ANCHOR_REBASE_DIST = 8192;
    private static final long FULL_REBUILD_COALESCE_NS = 250_000_000L; // 250 ms anti-freeze en vol
    private static final long DIRTY_LAZY_COMPACT_NS = 1_000_000_000L;
    private static final int DIRTY_COMPACT_THRESHOLD = 24;
    private static final int MAX_ARENA_VBO_BYTES = ((MAX_ARENA_SKULLS * HUMANOID_VERTS * VERTEX_STRIDE) + 65535) & ~65535;

    // Cache 2-way identité O(1) ResourceLocation -> ITextureObject (zéro HashMap.get / equals par frame)
    private static final int TEX_CACHE_SIZE = 512;
    private static final int TEX_CACHE_MASK = TEX_CACHE_SIZE - 1;
    private static final ResourceLocation[] TEX_CACHE_KEYS = new ResourceLocation[TEX_CACHE_SIZE];
    private static final ITextureObject[] TEX_CACHE_VALS = new ITextureObject[TEX_CACHE_SIZE];
    private static int lastReloadGen = Integer.MIN_VALUE;

    private static final TileEntitySkull[] ARENA_TE = new TileEntitySkull[MAX_ARENA_SKULLS];
    private static final int[] ARENA_BX = new int[MAX_ARENA_SKULLS];
    private static final int[] ARENA_BY = new int[MAX_ARENA_SKULLS];
    private static final int[] ARENA_BZ = new int[MAX_ARENA_SKULLS];
    private static final byte[] ARENA_FACING_HUM = new byte[MAX_ARENA_SKULLS];
    private static final float[] ARENA_ROT = new float[MAX_ARENA_SKULLS];
    private static final ResourceLocation[] ARENA_TEX_LOC = new ResourceLocation[MAX_ARENA_SKULLS];
    private static final ITextureObject[] ARENA_TEX_OBJ = new ITextureObject[MAX_ARENA_SKULLS];
    private static final int[] ARENA_GL_TEX_ID = new int[MAX_ARENA_SKULLS];
    private static final int[] ARENA_LIGHT = new int[MAX_ARENA_SKULLS];
    private static final int[] ARENA_GROUP = new int[MAX_ARENA_SKULLS];
    private static final int[] ARENA_FIRST_VERT = new int[MAX_ARENA_SKULLS];
    private static final byte[] ARENA_VERT_COUNT = new byte[MAX_ARENA_SKULLS];
    private static final int[] ARENA_SEEN_STAMP = new int[MAX_ARENA_SKULLS];
    private static final boolean[] ARENA_SLOT_DIRTY = new boolean[MAX_ARENA_SKULLS];

    // Table d'identité ouverte TileEntitySkull -> slot arène
    private static final TileEntitySkull[] TE_MAP_KEYS = new TileEntitySkull[TE_MAP_SIZE];
    private static final int[] TE_MAP_SLOTS = new int[TE_MAP_SIZE];

    // Table de hachage ouverte O(1) (glTexId << 32 | light) -> groupIndex
    private static final long[] GROUP_HASH_KEYS = new long[GROUP_HASH_SIZE];
    private static final int[] GROUP_HASH_VALS = new int[GROUP_HASH_SIZE];

    // Groupes contigus de l'arène triés par (glTexId, combinedLight)
    private static final int[] AG_GL_TEX_ID = new int[MAX_ARENA_GROUPS];
    private static final ITextureObject[] AG_TEX_OBJ = new ITextureObject[MAX_ARENA_GROUPS];
    private static final int[] AG_LIGHT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_FIRST_SLOT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_SLOT_COUNT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_FIRST_VERT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_VERT_COUNT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_VISIBLE_COUNT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_DIRTY_COUNT = new int[MAX_ARENA_GROUPS];
    private static final int[] AG_DRAW_ORDER = new int[MAX_ARENA_GROUPS];

    // Tampons scratch pour le compactage / tri spatial Morton / append incrémental
    private static final int[] REBUILD_HEAD = new int[MAX_ARENA_GROUPS];
    private static final int[] REBUILD_TAIL = new int[MAX_ARENA_GROUPS];
    private static final int[] REBUILD_NEXT = new int[MAX_ARENA_SKULLS];
    private static final int[] REBUILD_ORDER = new int[MAX_ARENA_GROUPS];
    private static final int[] MORTON_SLOTS = new int[MAX_ARENA_SKULLS];
    private static final int[] MORTON_KEYS = new int[MAX_ARENA_SKULLS];
    private static final TileEntitySkull[] TMP_TE = new TileEntitySkull[MAX_ARENA_SKULLS];
    private static final int[] TMP_BX = new int[MAX_ARENA_SKULLS];
    private static final int[] TMP_BY = new int[MAX_ARENA_SKULLS];
    private static final int[] TMP_BZ = new int[MAX_ARENA_SKULLS];
    private static final byte[] TMP_FH = new byte[MAX_ARENA_SKULLS];
    private static final float[] TMP_ROT = new float[MAX_ARENA_SKULLS];
    private static final ResourceLocation[] TMP_LOC = new ResourceLocation[MAX_ARENA_SKULLS];
    private static final ITextureObject[] TMP_OBJ = new ITextureObject[MAX_ARENA_SKULLS];
    private static final int[] TMP_GL_ID = new int[MAX_ARENA_SKULLS];
    private static final int[] TMP_LIGHT = new int[MAX_ARENA_SKULLS];
    private static final int[] TMP_STAMP = new int[MAX_ARENA_SKULLS];
    private static final int[] TMP_AG_TEX = new int[MAX_ARENA_GROUPS];
    private static final int[] TMP_AG_LIGHT = new int[MAX_ARENA_GROUPS];
    private static final ITextureObject[] TMP_AG_OBJ = new ITextureObject[MAX_ARENA_GROUPS];

    private static int arenaCount = 0;
    private static int arenaBuiltCount = 0;
    private static int arenaGroupCount = 0;
    private static int arenaTotalVerts = 0;
    private static int arenaFrameStamp = 1;
    private static int arenaVisibleThisFrame = 0;
    private static int arenaDirtySlotCount = 0;
    private static int arenaDirtyVisibleCount = 0;
    private static boolean arenaDirty = false;
    private static boolean arenaFullRebuildForced = false;
    private static boolean arenaNeedsPrune = false;
    private static long lastFullRebuildNs = 0L;
    private static boolean arenaHasAnchor = false;
    private static int arenaAnchorX = 0;
    private static int arenaAnchorY = 0;
    private static int arenaAnchorZ = 0;

    private static ByteBuffer arenaCpuBuf = null;
    private static int arenaVboId = -1;
    private static int arenaVboCapacityBytes = 0;
    private static int arenaVboGen = 0;
    private static int arenaVaoId = -1;
    private static int arenaVaoGen = -1;
    private static int arenaVaoEboId = -1;

    // ---- Voie dynamique différée (crânes non-statiques / overflow / rétro-compatibilité) ----
    private static final int MAX_DEFERRED_SKULLS = 1024;
    private static final int MAX_GROUPS = 256;
    private static final int DYN_HASH_SIZE = 512;
    private static final int DYN_HASH_MASK = DYN_HASH_SIZE - 1;
    private static final int MAX_BATCH_VERTS = 16384; // 512 Ko CPU scratch
    private static final int BATCH_RING_VERTS = 32768; // 1 Mo/région x 3 persistant
    private static final int BATCH_RING_BYTES = BATCH_RING_VERTS * VERTEX_STRIDE;

    private static final float[] BASE_VERTS = buildBaseVertsArray();
    private static final ByteBuffer BATCH_CPU_BUF = ByteBuffer.allocateDirect(MAX_BATCH_VERTS * VERTEX_STRIDE)
            .order(ByteOrder.nativeOrder());
    private static final PersistentRingBuffer BATCH_RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, BATCH_RING_BYTES, VERTEX_STRIDE);

    private static final float[] ENTRY_TX = new float[MAX_DEFERRED_SKULLS];
    private static final float[] ENTRY_TY = new float[MAX_DEFERRED_SKULLS];
    private static final float[] ENTRY_TZ = new float[MAX_DEFERRED_SKULLS];
    private static final float[] ENTRY_ROT = new float[MAX_DEFERRED_SKULLS];
    private static final boolean[] ENTRY_HUMANOID = new boolean[MAX_DEFERRED_SKULLS];
    private static final int[] ENTRY_NEXT = new int[MAX_DEFERRED_SKULLS];

    private static final ResourceLocation[] GROUP_TEX = new ResourceLocation[MAX_GROUPS];
    private static final int[] GROUP_GL_TEX_ID = new int[MAX_GROUPS];
    private static final int[] GROUP_LIGHT = new int[MAX_GROUPS];
    private static final int[] GROUP_HEAD = new int[MAX_GROUPS];
    private static final int[] GROUP_TAIL = new int[MAX_GROUPS];
    private static final int[] DYN_HASH_SLOTS = new int[DYN_HASH_SIZE];

    private static final int[] DRAW_TEX_ID = new int[MAX_GROUPS];
    private static final int[] DRAW_LIGHT = new int[MAX_GROUPS];
    private static final int[] DRAW_FIRST_VERT = new int[MAX_GROUPS];
    private static final int[] DRAW_VERT_COUNT = new int[MAX_GROUPS];

    private static boolean batchActive = false;
    private static int deferredCount = 0;
    private static int groupCount = 0;
    private static int batchVaoId = -1;
    private static int batchVaoGen = -1;
    private static int batchVaoEboId = -1;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean gl32Supported = false;
    private static boolean glFailed = false;

    private static int vboId = -1;
    private static int vaoId = -1;
    private static int boundEboId = -1;

    static {
        Arrays.fill(TE_MAP_SLOTS, -1);
        Arrays.fill(GROUP_HASH_KEYS, EMPTY_GROUP_KEY);
        Arrays.fill(DYN_HASH_SLOTS, -1);
    }

    private StaticSkullVbo() {
    }

    public static ResourceLocation resolveVanillaSkullTexture(int skullType, GameProfile profile) {
        switch (skullType) {
            case 1:
                return VANILLA_WITHER_TEX;
            case 2:
                return VANILLA_ZOMBIE_TEX;
            case 3:
                return (profile != null)
                        ? FastSkullCache.resolveSkullTexture(profile)
                        : DefaultPlayerSkin.getDefaultSkinLegacy();
            case 4:
                return VANILLA_CREEPER_TEX;
            case 0:
            default:
                return VANILLA_SKELETON_TEX;
        }
    }

    private static float[] buildBaseVertsArray() {
        ByteBuffer raw = buildGeometryForTest();
        float[] out = new float[TOTAL_VERTS * 8];
        for (int v = 0; v < TOTAL_VERTS; v++) {
            int bo = v * VERTEX_STRIDE;
            int fo = v * 8;
            out[fo]     = raw.getFloat(bo);
            out[fo + 1] = raw.getFloat(bo + 4);
            out[fo + 2] = raw.getFloat(bo + 8);
            out[fo + 3] = raw.getFloat(bo + 12);
            out[fo + 4] = raw.getFloat(bo + 16);
            out[fo + 5] = raw.getFloat(bo + 20);
            out[fo + 6] = raw.getFloat(bo + 24);
            out[fo + 7] = raw.getFloat(bo + 28);
        }
        return out;
    }

    public static int getVertexCountForTest(boolean humanoidHead) {
        return humanoidHead ? HUMANOID_VERTS : SKELETON_VERTS;
    }

    static float[] getBaseVertsForBatcher() {
        return BASE_VERTS;
    }

    private static int morton2D(int dx, int dz) {
        int x = (dx + 32768) & 0xFFFF;
        int z = (dz + 32768) & 0xFFFF;
        x = (x | (x << 8)) & 0x00FF00FF;
        x = (x | (x << 4)) & 0x0F0F0F0F;
        x = (x | (x << 2)) & 0x33333333;
        x = (x | (x << 1)) & 0x55555555;
        z = (z | (z << 8)) & 0x00FF00FF;
        z = (z | (z << 4)) & 0x0F0F0F0F;
        z = (z | (z << 2)) & 0x33333333;
        z = (z | (z << 1)) & 0x55555555;
        return x | (z << 1);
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

        // Quad 0 (+X)
        off = putQuad(buf, off,
                x2, y1, z2, x2, y1, z1, x2, y2, z1, x2, y2, z2,
                texOffX + dz + dx, texOffY + dz, texOffX + dz + dx + dz, texOffY + dz + dy, texW, texH,
                1.0F, 0.0F, 0.0F);
        // Quad 1 (-X)
        off = putQuad(buf, off,
                x1, y1, z1, x1, y1, z2, x1, y2, z2, x1, y2, z1,
                texOffX, texOffY + dz, texOffX + dz, texOffY + dz + dy, texW, texH,
                -1.0F, 0.0F, 0.0F);
        // Quad 2 (-Y / top)
        off = putQuad(buf, off,
                x2, y1, z2, x1, y1, z2, x1, y1, z1, x2, y1, z1,
                texOffX + dz, texOffY, texOffX + dz + dx, texOffY + dz, texW, texH,
                0.0F, -1.0F, 0.0F);
        // Quad 3 (+Y / bottom)
        off = putQuad(buf, off,
                x2, y2, z1, x1, y2, z1, x1, y2, z2, x2, y2, z2,
                texOffX + dz + dx, texOffY + dz, texOffX + dz + dx + dx, texOffY, texW, texH,
                0.0F, 1.0F, 0.0F);
        // Quad 4 (-Z / front)
        off = putQuad(buf, off,
                x2, y1, z1, x1, y1, z1, x1, y2, z1, x2, y2, z1,
                texOffX + dz, texOffY + dz, texOffX + dz + dx, texOffY + dz + dy, texW, texH,
                0.0F, 0.0F, -1.0F);
        // Quad 5 (+Z / back)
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
                gl32Supported = caps != null && caps.OpenGL32;
            } catch (Exception | LinkageError ignored) {
                vboSupported = false;
                vaoSupported = false;
                gl32Supported = false;
            }
        }
        return vboSupported;
    }

    private static void clearTexIdentityCache() {
        Arrays.fill(TEX_CACHE_KEYS, null);
        Arrays.fill(TEX_CACHE_VALS, null);
    }

    private static ITextureObject resolveTextureObject(TextureManager tm, ResourceLocation loc) {
        if (tm == null || loc == null) {
            return null;
        }
        int h = System.identityHashCode(loc);
        int s0 = ((h ^ (h >>> 9)) & TEX_CACHE_MASK) & ~1;
        if (TEX_CACHE_KEYS[s0] == loc) {
            ITextureObject t0 = TEX_CACHE_VALS[s0];
            if (t0 != null) {
                return t0;
            }
        }
        int s1 = s0 | 1;
        if (TEX_CACHE_KEYS[s1] == loc) {
            ITextureObject t1 = TEX_CACHE_VALS[s1];
            if (t1 != null) {
                return t1;
            }
        }
        ITextureObject tex = tm.getTexture(loc);
        if (tex == null) {
            tm.bindTexture(loc);
            tex = tm.getTexture(loc);
        }
        if (tex != null) {
            if (TEX_CACHE_KEYS[s0] != null && TEX_CACHE_KEYS[s0] != loc) {
                TEX_CACHE_KEYS[s1] = TEX_CACHE_KEYS[s0];
                TEX_CACHE_VALS[s1] = TEX_CACHE_VALS[s0];
            }
            TEX_CACHE_KEYS[s0] = loc;
            TEX_CACHE_VALS[s0] = tex;
        }
        return tex;
    }

    private static int lookupArenaSlot(TileEntitySkull te) {
        int idx = (System.identityHashCode(te) * 0x9E3779B9) & TE_MAP_MASK;
        while (true) {
            TileEntitySkull k = TE_MAP_KEYS[idx];
            if (k == te) {
                return TE_MAP_SLOTS[idx];
            }
            if (k == null) {
                return -1;
            }
            idx = (idx + 1) & TE_MAP_MASK;
        }
    }

    private static void insertArenaSlot(TileEntitySkull te, int slot) {
        int idx = (System.identityHashCode(te) * 0x9E3779B9) & TE_MAP_MASK;
        while (true) {
            TileEntitySkull k = TE_MAP_KEYS[idx];
            if (k == null || k == te) {
                TE_MAP_KEYS[idx] = te;
                TE_MAP_SLOTS[idx] = slot;
                return;
            }
            idx = (idx + 1) & TE_MAP_MASK;
        }
    }

    private static void clearTeMap() {
        Arrays.fill(TE_MAP_KEYS, null);
        Arrays.fill(TE_MAP_SLOTS, -1);
    }

    /**
     * Invalide immédiatement l'arène statique lors d'un changement ou déchargement de monde,
     * tout en conservant le VBO/VAO GPU prêt à être réutilisé sans churn de création/destruction.
     */
    public static void onWorldChange() {
        if (arenaCount > 0) {
            Arrays.fill(ARENA_TE, 0, arenaCount, null);
            Arrays.fill(ARENA_TEX_LOC, 0, arenaCount, null);
            Arrays.fill(ARENA_TEX_OBJ, 0, arenaCount, null);
            Arrays.fill(ARENA_SLOT_DIRTY, 0, arenaCount, false);
        }
        if (arenaGroupCount > 0) {
            Arrays.fill(AG_TEX_OBJ, 0, arenaGroupCount, null);
            Arrays.fill(AG_VISIBLE_COUNT, 0, arenaGroupCount, 0);
            Arrays.fill(AG_DIRTY_COUNT, 0, arenaGroupCount, 0);
        }
        clearTeMap();
        clearTexIdentityCache();
        arenaCount = 0;
        arenaBuiltCount = 0;
        arenaGroupCount = 0;
        arenaTotalVerts = 0;
        arenaVisibleThisFrame = 0;
        arenaDirtySlotCount = 0;
        arenaDirtyVisibleCount = 0;
        arenaDirty = false;
        arenaFullRebuildForced = false;
        arenaNeedsPrune = false;
        lastFullRebuildNs = 0L;
        arenaHasAnchor = false;
        clearDeferredEntries();
    }

    public static void beginBatch() {
        // Barrière inter-passes : vide la passe multi-entités avant les TileEntities (lightmap & V actifs)
        if (EntityModelBatcher.isEntityPassActive()) {
            EntityModelBatcher.endEntityPass();
        }
        clearDeferredEntries();
        batchActive = PureFPSConfig.enabled && PureFPSConfig.fastSkullRendering && checkCaps();
        if (batchActive) {
            int reloadGen = FastItemFrameRenderer.getReloadGeneration();
            if (reloadGen != lastReloadGen) {
                lastReloadGen = reloadGen;
                clearTexIdentityCache();
                if (arenaCount > 0) {
                    Arrays.fill(ARENA_TEX_OBJ, 0, arenaCount, null);
                    arenaFullRebuildForced = true;
                }
            }
            if (arenaFrameStamp == Integer.MAX_VALUE) {
                if (arenaCount > 0) {
                    Arrays.fill(ARENA_SEEN_STAMP, 0, arenaCount, 0);
                }
                arenaFrameStamp = 1;
            } else {
                arenaFrameStamp++;
            }
            arenaVisibleThisFrame = 0;
            arenaDirtyVisibleCount = 0;
            if (arenaGroupCount > 0) {
                Arrays.fill(AG_VISIBLE_COUNT, 0, arenaGroupCount, 0);
            }
        }
    }

    public static boolean isBatchActive() {
        return batchActive;
    }

    public static boolean canDeferSkull() {
        return batchActive && !glFailed && !EntityModelBatcher.isBatching();
    }

    public static void abortBatch() {
        batchActive = false;
        arenaVisibleThisFrame = 0;
        clearDeferredEntries();
    }

    private static void clearDeferredEntries() {
        if (groupCount > 0) {
            Arrays.fill(GROUP_TEX, 0, groupCount, null);
            Arrays.fill(DYN_HASH_SLOTS, -1);
        }
        deferredCount = 0;
        groupCount = 0;
    }

    /**
     * Enregistre ou valide en O(1) un {@link TileEntitySkull} statique du monde dans {@code StaticSkullArena} :
     * - Zéro {@code ResourceLocation.equals()}, zéro calcul trigonométrique et zéro upload par frame en régime établi.
     * - Retourne false si l'arène est pleine (l'appelant bascule alors automatiquement sur la voie dynamique).
     */
    public static boolean deferWorldSkull(
            TileEntitySkull te,
            int bx, int by, int bz,
            EnumFacing facing,
            float rotDeg,
            boolean humanoidHead,
            ResourceLocation texLoc,
            int combinedLight
    ) {
        if (!canDeferSkull() || te == null || facing == null || texLoc == null || !Float.isFinite(rotDeg)) {
            return false;
        }
        float effRot;
        if (facing == EnumFacing.SOUTH) {
            effRot = 180.0F;
        } else if (facing == EnumFacing.WEST) {
            effRot = 270.0F;
        } else if (facing != EnumFacing.UP && facing != EnumFacing.NORTH) {
            effRot = 90.0F;
        } else {
            effRot = rotDeg;
        }
        byte fh = (byte) ((facing.ordinal() & 7) | (humanoidHead ? 8 : 0));

        int slot = lookupArenaSlot(te);
        if (slot >= 0) {
            boolean changed = (ARENA_BX[slot] != bx
                    || ARENA_BY[slot] != by
                    || ARENA_BZ[slot] != bz
                    || ARENA_FACING_HUM[slot] != fh
                    || ARENA_ROT[slot] != effRot
                    || ARENA_TEX_LOC[slot] != texLoc
                    || ARENA_LIGHT[slot] != combinedLight);
            if (changed) {
                ARENA_BX[slot] = bx;
                ARENA_BY[slot] = by;
                ARENA_BZ[slot] = bz;
                ARENA_FACING_HUM[slot] = fh;
                ARENA_ROT[slot] = effRot;
                ARENA_VERT_COUNT[slot] = (byte) (humanoidHead ? HUMANOID_VERTS : SKELETON_VERTS);
                if (ARENA_TEX_LOC[slot] != texLoc) {
                    ARENA_TEX_LOC[slot] = texLoc;
                    ARENA_TEX_OBJ[slot] = null;
                    ARENA_GL_TEX_ID[slot] = -1;
                }
                ARENA_LIGHT[slot] = combinedLight;
                if (slot < arenaBuiltCount && !ARENA_SLOT_DIRTY[slot]) {
                    // Isole uniquement ce slot sur la voie dynamique sans déclencher de rebuild complet bloquant
                    ARENA_SLOT_DIRTY[slot] = true;
                    arenaDirtySlotCount++;
                    int g = ARENA_GROUP[slot];
                    if (g >= 0 && g < arenaGroupCount) {
                        AG_DIRTY_COUNT[g]++;
                        if (ARENA_SEEN_STAMP[slot] == arenaFrameStamp && AG_VISIBLE_COUNT[g] > 0) {
                            AG_VISIBLE_COUNT[g]--;
                            arenaDirtyVisibleCount++;
                        }
                    }
                }
            }
            if (ARENA_SEEN_STAMP[slot] != arenaFrameStamp) {
                ARENA_SEEN_STAMP[slot] = arenaFrameStamp;
                arenaVisibleThisFrame++;
                if (slot < arenaBuiltCount && !ARENA_SLOT_DIRTY[slot]) {
                    int g = ARENA_GROUP[slot];
                    if (g >= 0 && g < arenaGroupCount) {
                        AG_VISIBLE_COUNT[g]++;
                    }
                } else {
                    arenaDirtyVisibleCount++;
                }
            }
            return true;
        }

        if (arenaCount >= MAX_ARENA_SKULLS) {
            arenaNeedsPrune = true;
            return false;
        }

        int newSlot = arenaCount++;
        ARENA_TE[newSlot] = te;
        ARENA_BX[newSlot] = bx;
        ARENA_BY[newSlot] = by;
        ARENA_BZ[newSlot] = bz;
        ARENA_FACING_HUM[newSlot] = fh;
        ARENA_ROT[newSlot] = effRot;
        ARENA_TEX_LOC[newSlot] = texLoc;
        ARENA_TEX_OBJ[newSlot] = null;
        ARENA_GL_TEX_ID[newSlot] = -1;
        ARENA_LIGHT[newSlot] = combinedLight;
        ARENA_GROUP[newSlot] = -1;
        ARENA_FIRST_VERT[newSlot] = -1;
        ARENA_VERT_COUNT[newSlot] = (byte) (humanoidHead ? HUMANOID_VERTS : SKELETON_VERTS);
        ARENA_SLOT_DIRTY[newSlot] = false;
        ARENA_SEEN_STAMP[newSlot] = arenaFrameStamp;
        insertArenaSlot(te, newSlot);
        arenaVisibleThisFrame++;
        arenaDirtyVisibleCount++;
        return true;
    }

    /**
     * Empile un crâne dynamique / caméra-relatif dans un groupe (texture, lumière) via hachage ouvert O(1).
     * Conservé 100 % rétro-compatible pour les appelants externes et le débordement d'arène.
     */
    public static boolean deferSkull(
            float tx, float ty, float tz,
            float rotDeg,
            boolean humanoidHead,
            ResourceLocation texLoc,
            int combinedLight
    ) {
        if (!canDeferSkull() || texLoc == null
                || !Float.isFinite(tx) || !Float.isFinite(ty) || !Float.isFinite(tz) || !Float.isFinite(rotDeg)) {
            return false;
        }
        if (deferredCount >= MAX_DEFERRED_SKULLS) {
            flushQueuedOnly();
            if (!batchActive || glFailed) {
                return false;
            }
        }
        int g = findOrInsertDynamicGroup(texLoc, combinedLight);
        if (g < 0) {
            flushQueuedOnly();
            if (!batchActive || glFailed) {
                return false;
            }
            g = findOrInsertDynamicGroup(texLoc, combinedLight);
            if (g < 0) {
                return false;
            }
        }
        int idx = deferredCount++;
        ENTRY_TX[idx] = tx;
        ENTRY_TY[idx] = ty;
        ENTRY_TZ[idx] = tz;
        ENTRY_ROT[idx] = rotDeg;
        ENTRY_HUMANOID[idx] = humanoidHead;
        ENTRY_NEXT[idx] = -1;
        int tail = GROUP_TAIL[g];
        if (tail < 0) {
            GROUP_HEAD[g] = idx;
        } else {
            ENTRY_NEXT[tail] = idx;
        }
        GROUP_TAIL[g] = idx;
        return true;
    }

    private static int findOrInsertDynamicGroup(ResourceLocation texLoc, int combinedLight) {
        int h = (System.identityHashCode(texLoc) * 0x9E3779B9) ^ (combinedLight * 0x85EBCA6B);
        int slot = (h ^ (h >>> 9)) & DYN_HASH_MASK;
        while (true) {
            int g = DYN_HASH_SLOTS[slot];
            if (g < 0) {
                if (groupCount >= MAX_GROUPS) {
                    return -1;
                }
                int newG = groupCount++;
                GROUP_TEX[newG] = texLoc;
                GROUP_LIGHT[newG] = combinedLight;
                GROUP_HEAD[newG] = -1;
                GROUP_TAIL[newG] = -1;
                DYN_HASH_SLOTS[slot] = newG;
                return newG;
            }
            if (GROUP_LIGHT[g] == combinedLight && GROUP_TEX[g] == texLoc) {
                return g;
            }
            slot = (slot + 1) & DYN_HASH_MASK;
        }
    }

    public static void flushBatch() {
        try {
            if (arenaVisibleThisFrame > 0) {
                flushStaticArena();
            } else if (arenaNeedsPrune) {
                pruneInvalidArenaSlotsIfIdle();
            }
            if (deferredCount > 0) {
                flushQueuedOnly();
            }
        } finally {
            batchActive = false;
            arenaVisibleThisFrame = 0;
            clearDeferredEntries();
        }
    }

    private static void pruneInvalidArenaSlotsIfIdle() {
        arenaNeedsPrune = false;
        int alive = 0;
        for (int i = 0; i < arenaCount; i++) {
            TileEntitySkull te = ARENA_TE[i];
            if (te != null && !te.isInvalid()) {
                alive++;
            }
        }
        if (alive < arenaCount) {
            arenaDirty = true;
        }
    }

    private static void flushStaticArena() {
        Minecraft mc = Minecraft.getMinecraft();
        TextureManager tm = mc != null ? mc.getTextureManager() : null;
        if (tm == null || !checkCaps()) {
            return;
        }

        // Fast-path 1 : append incrémental O(K) dans la queue libre du VBO existant (0 rebuild complet en vol !)
        if (arenaVboId > 0 && arenaBuiltCount > 0 && arenaHasAnchor
                && !arenaFullRebuildForced && arenaCount > arenaBuiltCount) {
            appendPendingSkullsToArena(tm);
        }

        // Garde anti-rebuild : ne reconstruit l'arène complète que si obligatoire ou fenêtre de regroupement écoulée
        boolean mustRebuildNow = (arenaVboId <= 0 || arenaBuiltCount <= 0 || arenaTotalVerts <= 0
                || arenaFullRebuildForced || arenaDirty);
        boolean wantCoalescedRebuild = false;
        if (!mustRebuildNow && (arenaCount > arenaBuiltCount || arenaNeedsPrune || arenaDirtySlotCount > 0)) {
            long nowNs = System.nanoTime();
            long elapsedNs = (lastFullRebuildNs == 0L) ? Long.MAX_VALUE : (nowNs - lastFullRebuildNs);
            if (elapsedNs >= FULL_REBUILD_COALESCE_NS
                    && (arenaCount > arenaBuiltCount
                    || arenaNeedsPrune
                    || arenaDirtySlotCount >= DIRTY_COMPACT_THRESHOLD
                    || elapsedNs >= DIRTY_LAZY_COMPACT_NS)) {
                wantCoalescedRebuild = true;
            }
        }

        if (mustRebuildNow || wantCoalescedRebuild) {
            if (!rebuildStaticArena(tm)) {
                return;
            }
        }

        // Tout crâne nouvellement apparu (si capacité pleine en cours de coalescing) ou modifié est rendu sans latence via BATCH_RING
        if (arenaDirtyVisibleCount > 0 && (arenaCount > arenaBuiltCount || arenaDirtySlotCount > 0)) {
            int stampNow = arenaFrameStamp;
            for (int s = 0; s < arenaCount; s++) {
                if (ARENA_SEEN_STAMP[s] == stampNow && (s >= arenaBuiltCount || ARENA_SLOT_DIRTY[s])) {
                    emitToDynamicOverflow(
                            ARENA_BX[s], ARENA_BY[s], ARENA_BZ[s],
                            ARENA_FACING_HUM[s], ARENA_ROT[s],
                            ARENA_TEX_LOC[s], ARENA_LIGHT[s]
                    );
                }
            }
        }

        if (arenaGroupCount <= 0 || arenaTotalVerts <= 0 || arenaVboId <= 0) {
            return;
        }

        // Rafraîchit les IDs de texture vivants (et déclenche ThreadDownloadImageData.checkTextureUploaded)
        // HORS VAO (1 appel par groupe unique, ~10-40/frame au lieu de 700 crânes)
        for (int g = 0; g < arenaGroupCount; g++) {
            if (AG_VISIBLE_COUNT[g] > 0) {
                ITextureObject texObj = AG_TEX_OBJ[g];
                if (texObj != null) {
                    int liveId = texObj.getGlTextureId();
                    if (liveId > 0) {
                        AG_GL_TEX_ID[g] = liveId;
                    }
                }
            }
        }

        double tx = (double) arenaAnchorX - TileEntityRendererDispatcher.staticPlayerX;
        double ty = (double) arenaAnchorY - TileEntityRendererDispatcher.staticPlayerY;
        double tz = (double) arenaAnchorZ - TileEntityRendererDispatcher.staticPlayerZ;
        if (!Double.isFinite(tx) || !Double.isFinite(ty) || !Double.isFinite(tz)) {
            return;
        }

        int eboCap = Math.min(Math.max(arenaTotalVerts, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
        int eboId = (arenaVaoEboId > 0 && arenaTotalVerts <= QuadIndexBuffer.MAX_USHORT_VERTICES)
                ? arenaVaoEboId
                : QuadIndexBuffer.ensureIndexBufferReady(eboCap);
        if (eboId <= 0) {
            return;
        }

        float prevLightX = OpenGlHelper.lastBrightnessX;
        float prevLightY = OpenGlHelper.lastBrightnessY;
        boolean lightChanged = false;

        GlStateManager.pushMatrix();
        GlStateManager.translate(tx, ty, tz);
        GlStateManager.disableCull();
        GlStateManager.enableRescaleNormal();
        GlStateManager.enableAlpha();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        try {
            if (vaoSupported && gl32Supported && syncArenaVao(arenaVboId, arenaVboGen, eboId)) {
                lightChanged = drawArenaWithVao();
            } else {
                lightChanged = drawArenaNonVao(eboId);
            }
        } finally {
            GlStateCache.unbindVertexArray();
            if (lightChanged) {
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevLightX, prevLightY);
            }
            GlStateManager.disableRescaleNormal();
            GlStateManager.enableCull();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    /**
     * Ajoute incrémentalement les K nouveaux crânes [arenaBuiltCount .. arenaCount) dans la queue inutilisée
     * du VBO existant (glBufferSubData sur la fin uniquement) sans jamais réécrire les anciens crânes ni reconstruire l'arène.
     */
    private static boolean appendPendingSkullsToArena(TextureManager tm) {
        int startSlot = arenaBuiltCount;
        int endSlot = arenaCount;
        int pendingCount = endSlot - startSlot;
        if (pendingCount <= 0 || arenaVboId <= 0 || !arenaHasAnchor) {
            return false;
        }

        int addedVerts = 0;
        for (int i = 0; i < pendingCount; i++) {
            int s = startSlot + i;
            TileEntitySkull te = ARENA_TE[s];
            ResourceLocation loc = ARENA_TEX_LOC[s];
            if (te == null || te.isInvalid() || loc == null) {
                return false; // Laisse la compaction nettoyer proprement TE_MAP
            }
            int bx = ARENA_BX[s];
            int by = ARENA_BY[s];
            int bz = ARENA_BZ[s];
            if (Math.abs(bx - arenaAnchorX) > ANCHOR_REBASE_DIST
                    || Math.abs(by - arenaAnchorY) > ANCHOR_REBASE_DIST
                    || Math.abs(bz - arenaAnchorZ) > ANCHOR_REBASE_DIST) {
                arenaFullRebuildForced = true;
                return false;
            }
            ITextureObject texObj = ARENA_TEX_OBJ[s];
            if (texObj == null) {
                texObj = resolveTextureObject(tm, loc);
                if (texObj == null) {
                    return false;
                }
            }
            int glId = texObj.getGlTextureId();
            if (glId <= 0) {
                return false;
            }
            byte fh = ARENA_FACING_HUM[s];
            int vCount = ((fh & 8) != 0) ? HUMANOID_VERTS : SKELETON_VERTS;
            addedVerts += vCount;

            TMP_TE[i] = te;
            TMP_BX[i] = bx;
            TMP_BY[i] = by;
            TMP_BZ[i] = bz;
            TMP_FH[i] = fh;
            TMP_ROT[i] = ARENA_ROT[s];
            TMP_LOC[i] = loc;
            TMP_OBJ[i] = texObj;
            TMP_GL_ID[i] = glId;
            TMP_LIGHT[i] = ARENA_LIGHT[s];
            TMP_STAMP[i] = ARENA_SEEN_STAMP[s];
        }

        int oldTotalVerts = arenaTotalVerts;
        long oldEndBytes = (long) oldTotalVerts * VERTEX_STRIDE;
        int addedBytes = addedVerts * VERTEX_STRIDE;
        if (addedBytes <= 0 || oldEndBytes + (long) addedBytes > (long) arenaVboCapacityBytes) {
            Arrays.fill(TMP_TE, 0, pendingCount, null);
            Arrays.fill(TMP_LOC, 0, pendingCount, null);
            Arrays.fill(TMP_OBJ, 0, pendingCount, null);
            return false;
        }

        // Regroupe uniquement les K nouveaux crânes par (glTexId, combinedLight)
        Arrays.fill(GROUP_HASH_KEYS, EMPTY_GROUP_KEY);
        int oldGroupCount = arenaGroupCount;
        int maxNewGroups = MAX_ARENA_GROUPS - oldGroupCount;
        int newGCount = 0;
        for (int i = 0; i < pendingCount; i++) {
            int glId = TMP_GL_ID[i];
            int light = TMP_LIGHT[i];
            long key = (((long) glId) << 32) | (light & 0xFFFFFFFFL);
            int localG = findOrInsertAppendGroup(key, glId, light, TMP_OBJ[i], newGCount, maxNewGroups);
            if (localG < 0) {
                Arrays.fill(TMP_TE, 0, pendingCount, null);
                Arrays.fill(TMP_LOC, 0, pendingCount, null);
                Arrays.fill(TMP_OBJ, 0, pendingCount, null);
                Arrays.fill(TMP_AG_OBJ, 0, newGCount, null);
                return false;
            }
            if (localG == newGCount) {
                REBUILD_HEAD[localG] = -1;
                REBUILD_TAIL[localG] = -1;
                REBUILD_ORDER[localG] = localG;
                newGCount++;
            }
            REBUILD_NEXT[i] = -1;
            int tail = REBUILD_TAIL[localG];
            if (tail < 0) {
                REBUILD_HEAD[localG] = i;
            } else {
                REBUILD_NEXT[tail] = i;
            }
            REBUILD_TAIL[localG] = i;
        }

        // Pack les K nouveaux crânes dans [startSlot .. endSlot) triés par Morton (bx, bz) par groupe
        int packedSlot = startSlot;
        int curVert = oldTotalVerts;
        int stampNow = arenaFrameStamp;
        int ax = arenaAnchorX;
        int ay = arenaAnchorY;
        int az = arenaAnchorZ;

        if (arenaCpuBuf == null || arenaCpuBuf.capacity() < addedBytes) {
            int allocBytes = Math.max(addedBytes, 65536);
            arenaCpuBuf = ByteBuffer.allocateDirect(allocBytes).order(ByteOrder.nativeOrder());
        }
        arenaCpuBuf.clear();
        int cpuByteOff = 0;

        for (int lg = 0; lg < newGCount; lg++) {
            int gIdx = oldGroupCount + lg;
            int mCount = 0;
            for (int src = REBUILD_HEAD[lg]; src >= 0; src = REBUILD_NEXT[src]) {
                MORTON_SLOTS[mCount] = src;
                MORTON_KEYS[mCount] = morton2D(TMP_BX[src] - ax, TMP_BZ[src] - az);
                mCount++;
            }
            sortMortonIndices(mCount);

            int gFirstSlot = packedSlot;
            int gFirstVert = curVert;
            int gVis = 0;
            for (int mi = 0; mi < mCount; mi++) {
                int src = MORTON_SLOTS[mi];
                TileEntitySkull te = TMP_TE[src];
                byte fh = TMP_FH[src];
                boolean hum = (fh & 8) != 0;
                int vCount = hum ? HUMANOID_VERTS : SKELETON_VERTS;

                ARENA_TE[packedSlot] = te;
                ARENA_BX[packedSlot] = TMP_BX[src];
                ARENA_BY[packedSlot] = TMP_BY[src];
                ARENA_BZ[packedSlot] = TMP_BZ[src];
                ARENA_FACING_HUM[packedSlot] = fh;
                ARENA_ROT[packedSlot] = TMP_ROT[src];
                ARENA_TEX_LOC[packedSlot] = TMP_LOC[src];
                ARENA_TEX_OBJ[packedSlot] = TMP_OBJ[src];
                ARENA_GL_TEX_ID[packedSlot] = TMP_GL_ID[src];
                ARENA_LIGHT[packedSlot] = TMP_LIGHT[src];
                ARENA_GROUP[packedSlot] = gIdx;
                ARENA_FIRST_VERT[packedSlot] = curVert;
                ARENA_VERT_COUNT[packedSlot] = (byte) vCount;
                ARENA_SLOT_DIRTY[packedSlot] = false;
                int st = TMP_STAMP[src];
                ARENA_SEEN_STAMP[packedSlot] = st;
                if (st == stampNow) {
                    gVis++;
                    if (arenaDirtyVisibleCount > 0) {
                        arenaDirtyVisibleCount--;
                    }
                }
                insertArenaSlot(te, packedSlot);

                emitArenaSkullAt(arenaCpuBuf, cpuByteOff, ARENA_BX[packedSlot] - ax, ARENA_BY[packedSlot] - ay, ARENA_BZ[packedSlot] - az, fh, ARENA_ROT[packedSlot]);
                cpuByteOff += vCount * VERTEX_STRIDE;
                packedSlot++;
                curVert += vCount;
            }

            AG_GL_TEX_ID[gIdx] = TMP_AG_TEX[lg];
            AG_LIGHT[gIdx] = TMP_AG_LIGHT[lg];
            AG_TEX_OBJ[gIdx] = TMP_AG_OBJ[lg];
            TMP_AG_OBJ[lg] = null;
            AG_FIRST_SLOT[gIdx] = gFirstSlot;
            AG_SLOT_COUNT[gIdx] = packedSlot - gFirstSlot;
            AG_FIRST_VERT[gIdx] = gFirstVert;
            AG_VERT_COUNT[gIdx] = curVert - gFirstVert;
            AG_VISIBLE_COUNT[gIdx] = gVis;
            AG_DIRTY_COUNT[gIdx] = 0;

            // Insère gIdx dans AG_DRAW_ORDER trié par (glTexId, light) pour 0 bindTexture supplémentaire
            int insertPos = oldGroupCount + lg;
            int gTex = AG_GL_TEX_ID[gIdx];
            int gLight = AG_LIGHT[gIdx];
            int j = insertPos - 1;
            while (j >= 0) {
                int prev = AG_DRAW_ORDER[j];
                int prevTex = AG_GL_TEX_ID[prev];
                if (prevTex < gTex || (prevTex == gTex && AG_LIGHT[prev] <= gLight)) {
                    break;
                }
                AG_DRAW_ORDER[j + 1] = prev;
                j--;
            }
            AG_DRAW_ORDER[j + 1] = gIdx;
        }

        Arrays.fill(TMP_TE, 0, pendingCount, null);
        Arrays.fill(TMP_LOC, 0, pendingCount, null);
        Arrays.fill(TMP_OBJ, 0, pendingCount, null);

        arenaCpuBuf.position(0);
        arenaCpuBuf.limit(addedBytes);

        // Upload uniquement la tranche de queue [oldEndBytes .. oldEndBytes + addedBytes) — jamais lue par les frames précédentes !
        GlStateCache.unbindVertexArray();
        boolean bound = false;
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
            bound = true;
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, oldEndBytes, arenaCpuBuf);
        } catch (RuntimeException | Error t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            glFailed = true;
            return false;
        } finally {
            if (bound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }

        arenaBuiltCount = packedSlot;
        arenaCount = packedSlot;
        arenaTotalVerts = curVert;
        arenaGroupCount = oldGroupCount + newGCount;
        return true;
    }

    private static int findOrInsertAppendGroup(
            long key, int glId, int light, ITextureObject texObj, int curNewCount, int maxNewGroups
    ) {
        long mix = key ^ (key >>> 33);
        int slot = ((int) (mix ^ (mix >>> 17))) & GROUP_HASH_MASK;
        while (true) {
            long k = GROUP_HASH_KEYS[slot];
            if (k == key) {
                return GROUP_HASH_VALS[slot];
            }
            if (k == EMPTY_GROUP_KEY) {
                if (curNewCount >= maxNewGroups) {
                    return -1;
                }
                GROUP_HASH_KEYS[slot] = key;
                GROUP_HASH_VALS[slot] = curNewCount;
                TMP_AG_TEX[curNewCount] = glId;
                TMP_AG_LIGHT[curNewCount] = light;
                TMP_AG_OBJ[curNewCount] = texObj;
                return curNewCount;
            }
            slot = (slot + 1) & GROUP_HASH_MASK;
        }
    }

    private static void sortMortonIndices(int count) {
        for (int i = 1; i < count; i++) {
            int curSlot = MORTON_SLOTS[i];
            int curKey = MORTON_KEYS[i];
            int j = i - 1;
            while (j >= 0 && MORTON_KEYS[j] > curKey) {
                MORTON_SLOTS[j + 1] = MORTON_SLOTS[j];
                MORTON_KEYS[j + 1] = MORTON_KEYS[j];
                j--;
            }
            MORTON_SLOTS[j + 1] = curSlot;
            MORTON_KEYS[j + 1] = curKey;
        }
    }

    private static void emitArenaSkullAt(
            ByteBuffer buf, int byteOff, int relX, int relY, int relZ, byte fh, float rotDeg
    ) {
        int fOrd = fh & 7;
        boolean hum = (fh & 8) != 0;
        float rx = (float) relX;
        float ry = (float) relY;
        float rz = (float) relZ;
        if (fOrd == 1) { // UP
            rx += 0.5F;
            rz += 0.5F;
        } else if (fOrd == 2) { // NORTH
            rx += 0.5F;
            ry += 0.25F;
            rz += 0.74F;
        } else if (fOrd == 3) { // SOUTH
            rx += 0.5F;
            ry += 0.25F;
            rz += 0.26F;
        } else if (fOrd == 4) { // WEST
            rx += 0.74F;
            ry += 0.25F;
            rz += 0.5F;
        } else { // EAST / DOWN
            rx += 0.26F;
            ry += 0.25F;
            rz += 0.5F;
        }
        emitTransformedSkull(buf, byteOff, hum, rx, ry, rz, rotDeg);
    }

    private static boolean rebuildStaticArena(TextureManager tm) {
        int oldCount = arenaCount;
        boolean pruneStale = (oldCount >= (MAX_ARENA_SKULLS * 3) / 4);
        int stampNow = arenaFrameStamp;

        // 1. Compacte les slots vivants et résout (ITextureObject, glTexId) HORS VAO
        int liveCount = 0;
        boolean needReanchor = !arenaHasAnchor;
        int minBx = Integer.MAX_VALUE;
        int maxBx = Integer.MIN_VALUE;
        int minBy = Integer.MAX_VALUE;
        int maxBy = Integer.MIN_VALUE;
        int minBz = Integer.MAX_VALUE;
        int maxBz = Integer.MIN_VALUE;

        for (int i = 0; i < oldCount; i++) {
            TileEntitySkull te = ARENA_TE[i];
            if (te == null || te.isInvalid()) {
                continue;
            }
            int seen = ARENA_SEEN_STAMP[i];
            if (pruneStale && seen != stampNow && (stampNow - seen) > 300) {
                continue;
            }
            ResourceLocation loc = ARENA_TEX_LOC[i];
            if (loc == null) {
                continue;
            }
            ITextureObject texObj = ARENA_TEX_OBJ[i];
            if (texObj == null) {
                texObj = resolveTextureObject(tm, loc);
                if (texObj == null) {
                    continue;
                }
            }
            int glId = texObj.getGlTextureId();
            if (glId <= 0) {
                continue;
            }

            int bx = ARENA_BX[i];
            int by = ARENA_BY[i];
            int bz = ARENA_BZ[i];
            if (bx < minBx) minBx = bx;
            if (bx > maxBx) maxBx = bx;
            if (by < minBy) minBy = by;
            if (by > maxBy) maxBy = by;
            if (bz < minBz) minBz = bz;
            if (bz > maxBz) maxBz = bz;
            if (!needReanchor
                    && (Math.abs(bx - arenaAnchorX) > ANCHOR_REBASE_DIST
                    || Math.abs(by - arenaAnchorY) > ANCHOR_REBASE_DIST
                    || Math.abs(bz - arenaAnchorZ) > ANCHOR_REBASE_DIST)) {
                needReanchor = true;
            }

            TMP_TE[liveCount] = te;
            TMP_BX[liveCount] = bx;
            TMP_BY[liveCount] = by;
            TMP_BZ[liveCount] = bz;
            TMP_FH[liveCount] = ARENA_FACING_HUM[i];
            TMP_ROT[liveCount] = ARENA_ROT[i];
            TMP_LOC[liveCount] = loc;
            TMP_OBJ[liveCount] = texObj;
            TMP_GL_ID[liveCount] = glId;
            TMP_LIGHT[liveCount] = ARENA_LIGHT[i];
            TMP_STAMP[liveCount] = seen;
            liveCount++;
        }

        if (liveCount == 0) {
            if (oldCount > 0) {
                Arrays.fill(ARENA_TE, 0, oldCount, null);
                Arrays.fill(ARENA_TEX_LOC, 0, oldCount, null);
                Arrays.fill(ARENA_TEX_OBJ, 0, oldCount, null);
                Arrays.fill(ARENA_SLOT_DIRTY, 0, oldCount, false);
            }
            if (arenaGroupCount > 0) {
                Arrays.fill(AG_TEX_OBJ, 0, arenaGroupCount, null);
                Arrays.fill(AG_DIRTY_COUNT, 0, arenaGroupCount, 0);
            }
            clearTeMap();
            arenaCount = 0;
            arenaBuiltCount = 0;
            arenaGroupCount = 0;
            arenaTotalVerts = 0;
            arenaDirtySlotCount = 0;
            arenaDirtyVisibleCount = 0;
            arenaDirty = false;
            arenaFullRebuildForced = false;
            arenaNeedsPrune = false;
            return false;
        }

        if (needReanchor) {
            arenaAnchorX = (minBx + maxBx) >> 1;
            arenaAnchorY = (minBy + maxBy) >> 1;
            arenaAnchorZ = (minBz + maxBz) >> 1;
            arenaHasAnchor = true;
        }

        // 2. Regroupe en O(1) par clé entière (glTexId, combinedLight) — ZÉRO ResourceLocation.equals()
        Arrays.fill(GROUP_HASH_KEYS, EMPTY_GROUP_KEY);
        int gCount = 0;
        for (int i = 0; i < liveCount; i++) {
            int glId = TMP_GL_ID[i];
            int light = TMP_LIGHT[i];
            long key = (((long) glId) << 32) | (light & 0xFFFFFFFFL);
            int g = findOrInsertArenaGroup(key, glId, light, TMP_OBJ[i], gCount);
            if (g == gCount) {
                REBUILD_HEAD[g] = -1;
                REBUILD_TAIL[g] = -1;
                REBUILD_ORDER[g] = g;
                gCount++;
            } else if (g < 0) {
                // Overflow très rare (> 512 paires texture+lumière) : redirige vers voie dynamique
                if (TMP_STAMP[i] == stampNow) {
                    emitToDynamicOverflow(TMP_BX[i], TMP_BY[i], TMP_BZ[i], TMP_FH[i], TMP_ROT[i], TMP_LOC[i], light);
                }
                continue;
            }
            REBUILD_NEXT[i] = -1;
            int tail = REBUILD_TAIL[g];
            if (tail < 0) {
                REBUILD_HEAD[g] = i;
            } else {
                REBUILD_NEXT[tail] = i;
            }
            REBUILD_TAIL[g] = i;
        }

        // 3. Trie les groupes par (glTexId, combinedLight) pour minimiser les binds de texture
        for (int i = 1; i < gCount; i++) {
            int cur = REBUILD_ORDER[i];
            int curTex = AG_GL_TEX_ID[cur];
            int curLight = AG_LIGHT[cur];
            int j = i - 1;
            while (j >= 0) {
                int prev = REBUILD_ORDER[j];
                int prevTex = AG_GL_TEX_ID[prev];
                if (prevTex < curTex || (prevTex == curTex && AG_LIGHT[prev] <= curLight)) {
                    break;
                }
                REBUILD_ORDER[j + 1] = prev;
                j--;
            }
            REBUILD_ORDER[j + 1] = cur;
        }

        // 4. Compacte les slots par groupe contigu triés par code Morton (bx, bz) pour coalescing frustum maximal
        clearTeMap();
        int packedSlot = 0;
        int totalVerts = 0;
        int ax = arenaAnchorX;
        int az = arenaAnchorZ;

        for (int oi = 0; oi < gCount; oi++) {
            int rawG = REBUILD_ORDER[oi];
            TMP_AG_TEX[oi] = AG_GL_TEX_ID[rawG];
            TMP_AG_LIGHT[oi] = AG_LIGHT[rawG];
            TMP_AG_OBJ[oi] = AG_TEX_OBJ[rawG];

            int mCount = 0;
            for (int src = REBUILD_HEAD[rawG]; src >= 0; src = REBUILD_NEXT[src]) {
                MORTON_SLOTS[mCount] = src;
                MORTON_KEYS[mCount] = morton2D(TMP_BX[src] - ax, TMP_BZ[src] - az);
                mCount++;
            }
            sortMortonIndices(mCount);

            int gFirstSlot = packedSlot;
            int gFirstVert = totalVerts;
            int gVis = 0;
            for (int mi = 0; mi < mCount; mi++) {
                int src = MORTON_SLOTS[mi];
                TileEntitySkull te = TMP_TE[src];
                byte fh = TMP_FH[src];
                boolean hum = (fh & 8) != 0;
                int vCount = hum ? HUMANOID_VERTS : SKELETON_VERTS;

                ARENA_TE[packedSlot] = te;
                ARENA_BX[packedSlot] = TMP_BX[src];
                ARENA_BY[packedSlot] = TMP_BY[src];
                ARENA_BZ[packedSlot] = TMP_BZ[src];
                ARENA_FACING_HUM[packedSlot] = fh;
                ARENA_ROT[packedSlot] = TMP_ROT[src];
                ARENA_TEX_LOC[packedSlot] = TMP_LOC[src];
                ARENA_TEX_OBJ[packedSlot] = TMP_OBJ[src];
                ARENA_GL_TEX_ID[packedSlot] = TMP_GL_ID[src];
                ARENA_LIGHT[packedSlot] = TMP_LIGHT[src];
                ARENA_GROUP[packedSlot] = oi;
                ARENA_FIRST_VERT[packedSlot] = totalVerts;
                ARENA_VERT_COUNT[packedSlot] = (byte) vCount;
                ARENA_SLOT_DIRTY[packedSlot] = false;
                int st = TMP_STAMP[src];
                ARENA_SEEN_STAMP[packedSlot] = st;
                if (st == stampNow) {
                    gVis++;
                }
                insertArenaSlot(te, packedSlot);
                packedSlot++;
                totalVerts += vCount;
            }
            AG_FIRST_SLOT[oi] = gFirstSlot;
            AG_SLOT_COUNT[oi] = packedSlot - gFirstSlot;
            AG_FIRST_VERT[oi] = gFirstVert;
            AG_VERT_COUNT[oi] = totalVerts - gFirstVert;
            AG_VISIBLE_COUNT[oi] = gVis;
            AG_DIRTY_COUNT[oi] = 0;
            AG_DRAW_ORDER[oi] = oi;
        }

        for (int oi = 0; oi < gCount; oi++) {
            AG_GL_TEX_ID[oi] = TMP_AG_TEX[oi];
            AG_LIGHT[oi] = TMP_AG_LIGHT[oi];
            AG_TEX_OBJ[oi] = TMP_AG_OBJ[oi];
            TMP_AG_OBJ[oi] = null;
        }
        if (gCount < arenaGroupCount) {
            Arrays.fill(AG_TEX_OBJ, gCount, arenaGroupCount, null);
            Arrays.fill(AG_VISIBLE_COUNT, gCount, arenaGroupCount, 0);
            Arrays.fill(AG_DIRTY_COUNT, gCount, arenaGroupCount, 0);
        }

        // Nettoie les références temporaires et l'excédent pour ne rien retenir en GC
        Arrays.fill(TMP_TE, 0, liveCount, null);
        Arrays.fill(TMP_LOC, 0, liveCount, null);
        Arrays.fill(TMP_OBJ, 0, liveCount, null);
        if (packedSlot < oldCount) {
            Arrays.fill(ARENA_TE, packedSlot, oldCount, null);
            Arrays.fill(ARENA_TEX_LOC, packedSlot, oldCount, null);
            Arrays.fill(ARENA_TEX_OBJ, packedSlot, oldCount, null);
            Arrays.fill(ARENA_SLOT_DIRTY, packedSlot, oldCount, false);
        }

        arenaCount = packedSlot;
        arenaBuiltCount = packedSlot;
        arenaGroupCount = gCount;
        arenaTotalVerts = totalVerts;
        arenaDirtySlotCount = 0;
        arenaDirtyVisibleCount = 0;

        // 5. Émet la géométrie espace-monde (relative à anchorX/Y/Z) et upload UNE SEULE FOIS en VBO statique
        int neededBytes = totalVerts * VERTEX_STRIDE;
        if (arenaCpuBuf == null || arenaCpuBuf.capacity() < neededBytes) {
            int allocBytes = Math.max(neededBytes, 65536);
            arenaCpuBuf = ByteBuffer.allocateDirect(allocBytes).order(ByteOrder.nativeOrder());
        }
        arenaCpuBuf.clear();
        int ay = arenaAnchorY;
        for (int s = 0; s < packedSlot; s++) {
            emitArenaSkullAt(
                    arenaCpuBuf,
                    ARENA_FIRST_VERT[s] * VERTEX_STRIDE,
                    ARENA_BX[s] - ax,
                    ARENA_BY[s] - ay,
                    ARENA_BZ[s] - az,
                    ARENA_FACING_HUM[s],
                    ARENA_ROT[s]
            );
        }
        arenaCpuBuf.position(0);
        arenaCpuBuf.limit(neededBytes);

        if (!uploadStaticArenaVbo(arenaCpuBuf, neededBytes)) {
            return false;
        }
        arenaDirty = false;
        arenaFullRebuildForced = false;
        arenaNeedsPrune = false;
        lastFullRebuildNs = System.nanoTime();
        return true;
    }

    private static int findOrInsertArenaGroup(long key, int glId, int light, ITextureObject texObj, int curGroupCount) {
        long mix = key ^ (key >>> 33);
        int slot = ((int) (mix ^ (mix >>> 17))) & GROUP_HASH_MASK;
        while (true) {
            long k = GROUP_HASH_KEYS[slot];
            if (k == key) {
                return GROUP_HASH_VALS[slot];
            }
            if (k == EMPTY_GROUP_KEY) {
                if (curGroupCount >= MAX_ARENA_GROUPS) {
                    return -1;
                }
                GROUP_HASH_KEYS[slot] = key;
                GROUP_HASH_VALS[slot] = curGroupCount;
                AG_GL_TEX_ID[curGroupCount] = glId;
                AG_LIGHT[curGroupCount] = light;
                AG_TEX_OBJ[curGroupCount] = texObj;
                return curGroupCount;
            }
            slot = (slot + 1) & GROUP_HASH_MASK;
        }
    }

    private static void emitToDynamicOverflow(
            int bx, int by, int bz, byte fh, float effRot, ResourceLocation loc, int light
    ) {
        float x = (float) ((double) bx - TileEntityRendererDispatcher.staticPlayerX);
        float y = (float) ((double) by - TileEntityRendererDispatcher.staticPlayerY);
        float z = (float) ((double) bz - TileEntityRendererDispatcher.staticPlayerZ);
        int fOrd = fh & 7;
        if (fOrd == 1) {
            x += 0.5F; z += 0.5F;
        } else if (fOrd == 2) {
            x += 0.5F; y += 0.25F; z += 0.74F;
        } else if (fOrd == 3) {
            x += 0.5F; y += 0.25F; z += 0.26F;
        } else if (fOrd == 4) {
            x += 0.74F; y += 0.25F; z += 0.5F;
        } else {
            x += 0.26F; y += 0.25F; z += 0.5F;
        }
        deferSkull(x, y, z, effRot, (fh & 8) != 0, loc, light);
    }

    private static boolean uploadStaticArenaVbo(ByteBuffer data, int byteLen) {
        GlStateCache.unbindVertexArray();
        boolean bound = false;
        try {
            if (arenaVboId <= 0) {
                arenaVboId = OpenGlHelper.glGenBuffers();
                if (arenaVboId <= 0) {
                    glFailed = true;
                    return false;
                }
                arenaVboCapacityBytes = 0;
                arenaVboGen++;
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
            bound = true;
            if (byteLen > arenaVboCapacityBytes || arenaVboCapacityBytes > byteLen * 4 && arenaVboCapacityBytes > 524288) {
                // Marge de tête >= +50 % (min +64 Ko) pour que des centaines de crânes en vol s'ajoutent en O(K) sans rebuild !
                int withHeadroom = byteLen + Math.max(65536, byteLen >> 1);
                int cap = Math.max(withHeadroom, 131072);
                cap = (cap + 65535) & ~65535;
                if (cap > MAX_ARENA_VBO_BYTES) {
                    cap = Math.max(MAX_ARENA_VBO_BYTES, (byteLen + 65535) & ~65535);
                }
                if (cap == byteLen) {
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, data, GL15.GL_STATIC_DRAW);
                } else {
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, cap, GL15.GL_STATIC_DRAW);
                    GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, data);
                }
                arenaVboCapacityBytes = cap;
                arenaVboGen++;
            } else {
                // Orphaning propre sur rebuild complet pour éviter tout stall synchrone sur un VBO lu par la frame N-1
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, arenaVboCapacityBytes, GL15.GL_STATIC_DRAW);
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, 0L, data);
            }
            return true;
        } catch (RuntimeException | Error t) {
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            glFailed = true;
            return false;
        } finally {
            if (bound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
    }

    private static boolean syncArenaVao(int vbo, int generation, int eboId) {
        if (!vaoSupported || !gl32Supported || vbo <= 0 || eboId <= 0) {
            return false;
        }
        if (arenaVaoId > 0 && arenaVaoGen == generation && arenaVaoEboId == eboId) {
            return true;
        }
        boolean vaoBound = false;
        boolean arrayBound = false;
        try {
            if (arenaVaoId <= 0) {
                arenaVaoId = GL30.glGenVertexArrays();
                if (arenaVaoId <= 0) {
                    return false;
                }
            }
            GlStateCache.bindVertexArray(arenaVaoId);
            vaoBound = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            arrayBound = true;
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
            GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
            arenaVaoGen = generation;
            arenaVaoEboId = eboId;
            return true;
        } catch (RuntimeException | Error t) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
                vaoBound = false;
            }
            GlStateCache.onVaoDeleted(arenaVaoId);
            arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
            arenaVaoGen = -1;
            arenaVaoEboId = -1;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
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

    private static void drawArenaSliceBaseVertex(int firstVert, int vertCount) {
        int remaining = vertCount;
        int baseVert = firstVert;
        while (remaining > 0) {
            int slice = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                    ? QuadIndexBuffer.MAX_USHORT_VERTICES
                    : remaining;
            int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(slice);
            if (idxCount > 0) {
                GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
            }
            baseVert += slice;
            remaining -= slice;
        }
    }

    private static void drawArenaSliceNonBaseVertex(int firstVert, int vertCount) {
        int remaining = vertCount;
        int curVert = firstVert;
        while (remaining > 0) {
            int slice = remaining > QuadIndexBuffer.MAX_USHORT_VERTICES
                    ? QuadIndexBuffer.MAX_USHORT_VERTICES
                    : remaining;
            long baseByteOff = (long) curVert * VERTEX_STRIDE;
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 12L);
            GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 20L);
            int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(slice);
            if (idxCount > 0) {
                GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
            }
            curVert += slice;
            remaining -= slice;
        }
    }

    private static boolean drawArenaWithVao() {
        int lastTex = -1;
        int lastLight = Integer.MIN_VALUE;
        boolean lightChanged = false;
        int stampNow = arenaFrameStamp;

        GlStateCache.bindVertexArray(arenaVaoId);
        try {
            for (int oi = 0; oi < arenaGroupCount; oi++) {
                int g = AG_DRAW_ORDER[oi];
                int vis = AG_VISIBLE_COUNT[g];
                if (vis <= 0) {
                    continue;
                }
                int texId = AG_GL_TEX_ID[g];
                if (texId <= 0) {
                    continue;
                }
                if (texId != lastTex) {
                    GlStateManager.bindTexture(texId);
                    lastTex = texId;
                }
                int light = AG_LIGHT[g];
                if (light != lastLight) {
                    OpenGlHelper.setLightmapTextureCoords(
                            OpenGlHelper.lightmapTexUnit,
                            (float) (light & 0xFFFF),
                            (float) ((light >>> 16) & 0xFFFF)
                    );
                    lastLight = light;
                    lightChanged = true;
                }
                int totalSlots = AG_SLOT_COUNT[g];
                if (vis >= totalSlots && AG_DIRTY_COUNT[g] == 0) {
                    // 100 % du groupe propre & visible -> 1 seul draw call !
                    drawArenaSliceBaseVertex(AG_FIRST_VERT[g], AG_VERT_COUNT[g]);
                } else {
                    // Visibilité partielle ou slot modifié : coalesce les plages contiguës sans rebuild
                    int endSlot = AG_FIRST_SLOT[g] + totalSlots;
                    int runStart = -1;
                    int runVerts = 0;
                    for (int s = AG_FIRST_SLOT[g]; s < endSlot; s++) {
                        if (ARENA_SEEN_STAMP[s] == stampNow && !ARENA_SLOT_DIRTY[s]) {
                            if (runStart < 0) {
                                runStart = ARENA_FIRST_VERT[s];
                                runVerts = ARENA_VERT_COUNT[s];
                            } else {
                                runVerts += ARENA_VERT_COUNT[s];
                            }
                        } else if (runStart >= 0) {
                            drawArenaSliceBaseVertex(runStart, runVerts);
                            runStart = -1;
                            runVerts = 0;
                        }
                    }
                    if (runStart >= 0) {
                        drawArenaSliceBaseVertex(runStart, runVerts);
                    }
                }
            }
        } finally {
            GlStateCache.unbindVertexArray();
        }
        return lightChanged;
    }

    private static boolean drawArenaNonVao(int eboId) {
        int lastTex = -1;
        int lastLight = Integer.MIN_VALUE;
        boolean lightChanged = false;
        int stampNow = arenaFrameStamp;

        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, arenaVboId);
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
            if (gl32Supported) {
                GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
                GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
            }
            for (int oi = 0; oi < arenaGroupCount; oi++) {
                int g = AG_DRAW_ORDER[oi];
                int vis = AG_VISIBLE_COUNT[g];
                if (vis <= 0) {
                    continue;
                }
                int texId = AG_GL_TEX_ID[g];
                if (texId <= 0) {
                    continue;
                }
                if (texId != lastTex) {
                    GlStateManager.bindTexture(texId);
                    lastTex = texId;
                }
                int light = AG_LIGHT[g];
                if (light != lastLight) {
                    OpenGlHelper.setLightmapTextureCoords(
                            OpenGlHelper.lightmapTexUnit,
                            (float) (light & 0xFFFF),
                            (float) ((light >>> 16) & 0xFFFF)
                    );
                    lastLight = light;
                    lightChanged = true;
                }
                int totalSlots = AG_SLOT_COUNT[g];
                if (vis >= totalSlots && AG_DIRTY_COUNT[g] == 0) {
                    if (gl32Supported) {
                        drawArenaSliceBaseVertex(AG_FIRST_VERT[g], AG_VERT_COUNT[g]);
                    } else {
                        drawArenaSliceNonBaseVertex(AG_FIRST_VERT[g], AG_VERT_COUNT[g]);
                    }
                } else {
                    int endSlot = AG_FIRST_SLOT[g] + totalSlots;
                    int runStart = -1;
                    int runVerts = 0;
                    for (int s = AG_FIRST_SLOT[g]; s < endSlot; s++) {
                        if (ARENA_SEEN_STAMP[s] == stampNow && !ARENA_SLOT_DIRTY[s]) {
                            if (runStart < 0) {
                                runStart = ARENA_FIRST_VERT[s];
                                runVerts = ARENA_VERT_COUNT[s];
                            } else {
                                runVerts += ARENA_VERT_COUNT[s];
                            }
                        } else if (runStart >= 0) {
                            if (gl32Supported) {
                                drawArenaSliceBaseVertex(runStart, runVerts);
                            } else {
                                drawArenaSliceNonBaseVertex(runStart, runVerts);
                            }
                            runStart = -1;
                            runVerts = 0;
                        }
                    }
                    if (runStart >= 0) {
                        if (gl32Supported) {
                            drawArenaSliceBaseVertex(runStart, runVerts);
                        } else {
                            drawArenaSliceNonBaseVertex(runStart, runVerts);
                        }
                    }
                }
            }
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
            GlStateCache.unbindVertexArray();
        }
        return lightChanged;
    }

    private static void flushQueuedOnly() {
        int totalSkulls = deferredCount;
        int groups = groupCount;
        if (totalSkulls <= 0 || groups <= 0) {
            clearDeferredEntries();
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        TextureManager tm = mc != null ? mc.getTextureManager() : null;
        if (tm == null || !checkCaps()) {
            clearDeferredEntries();
            return;
        }

        // Résout tous les GL texId AVANT de lier le VAO (garantit zéro chargement texture sous VAO actif)
        for (int g = 0; g < groups; g++) {
            ResourceLocation loc = GROUP_TEX[g];
            int glId = -1;
            if (loc != null) {
                ITextureObject tex = resolveTextureObject(tm, loc);
                if (tex != null) {
                    glId = tex.getGlTextureId();
                }
            }
            GROUP_GL_TEX_ID[g] = glId;
        }

        float prevLightX = OpenGlHelper.lastBrightnessX;
        float prevLightY = OpenGlHelper.lastBrightnessY;
        boolean lightChanged = false;

        GlStateManager.disableCull();
        GlStateManager.enableRescaleNormal();
        GlStateManager.enableAlpha();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        int curVerts = 0;
        int drawCount = 0;
        BATCH_CPU_BUF.clear();

        try {
            for (int g = 0; g < groups; g++) {
                int glTexId = GROUP_GL_TEX_ID[g];
                if (glTexId <= 0) {
                    continue;
                }
                int gLight = GROUP_LIGHT[g];
                int rangeStartVert = curVerts;
                int rangeVerts = 0;

                for (int idx = GROUP_HEAD[g]; idx >= 0; idx = ENTRY_NEXT[idx]) {
                    boolean humanoid = ENTRY_HUMANOID[idx];
                    int neededVerts = humanoid ? HUMANOID_VERTS : SKELETON_VERTS;
                    if (curVerts + neededVerts > MAX_BATCH_VERTS) {
                        if (rangeVerts > 0) {
                            DRAW_TEX_ID[drawCount] = glTexId;
                            DRAW_LIGHT[drawCount] = gLight;
                            DRAW_FIRST_VERT[drawCount] = rangeStartVert;
                            DRAW_VERT_COUNT[drawCount] = rangeVerts;
                            drawCount++;
                        }
                        if (drawCount > 0 && curVerts > 0) {
                            lightChanged |= uploadAndDrawBatchChunk(curVerts, drawCount);
                        }
                        curVerts = 0;
                        drawCount = 0;
                        rangeStartVert = 0;
                        rangeVerts = 0;
                        BATCH_CPU_BUF.clear();
                    }
                    emitTransformedSkull(
                            BATCH_CPU_BUF,
                            curVerts * VERTEX_STRIDE,
                            humanoid,
                            ENTRY_TX[idx],
                            ENTRY_TY[idx],
                            ENTRY_TZ[idx],
                            ENTRY_ROT[idx]
                    );
                    curVerts += neededVerts;
                    rangeVerts += neededVerts;
                }

                if (rangeVerts > 0) {
                    DRAW_TEX_ID[drawCount] = glTexId;
                    DRAW_LIGHT[drawCount] = gLight;
                    DRAW_FIRST_VERT[drawCount] = rangeStartVert;
                    DRAW_VERT_COUNT[drawCount] = rangeVerts;
                    drawCount++;
                }
            }

            if (drawCount > 0 && curVerts > 0) {
                lightChanged |= uploadAndDrawBatchChunk(curVerts, drawCount);
            }
        } finally {
            BATCH_CPU_BUF.clear();
            if (lightChanged) {
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevLightX, prevLightY);
            }
            GlStateManager.disableRescaleNormal();
            GlStateManager.enableCull();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            clearDeferredEntries();
        }
    }

    /**
     * Transforme les 24 ou 48 sommets d'un crâne via M = T(tx,ty,tz) * S(-1,-1,1) * R_y(rotDeg)
     * (matrice orthogonale pure de déterminant +1 : zéro normalisation de normale requise).
     */
    private static void emitTransformedSkull(
            ByteBuffer dst, int dstOff, boolean humanoid,
            float tx, float ty, float tz, float rotDeg
    ) {
        int startV = humanoid ? SKELETON_VERTS : 0;
        int vertCount = humanoid ? HUMANOID_VERTS : SKELETON_VERTS;
        float cos;
        float sin;
        if (rotDeg == 0.0F) {
            cos = 1.0F;
            sin = 0.0F;
        } else if (rotDeg == 90.0F) {
            cos = 0.0F;
            sin = 1.0F;
        } else if (rotDeg == 180.0F) {
            cos = -1.0F;
            sin = 0.0F;
        } else if (rotDeg == 270.0F) {
            cos = 0.0F;
            sin = -1.0F;
        } else {
            float rad = rotDeg * DEG_TO_RAD;
            cos = (float) Math.cos(rad);
            sin = (float) Math.sin(rad);
        }

        int off = dstOff;
        float[] src = BASE_VERTS;
        for (int i = 0; i < vertCount; i++) {
            int fo = (startV + i) * 8;
            float vx = src[fo];
            float vy = src[fo + 1];
            float vz = src[fo + 2];
            float u  = src[fo + 3];
            float v  = src[fo + 4];
            float nx = src[fo + 5];
            float ny = src[fo + 6];
            float nz = src[fo + 7];

            dst.putFloat(off,      tx - (vx * cos + vz * sin));
            dst.putFloat(off + 4,  ty - vy);
            dst.putFloat(off + 8,  tz + (-vx * sin + vz * cos));
            dst.putFloat(off + 12, u);
            dst.putFloat(off + 16, v);
            dst.putFloat(off + 20, -(nx * cos + nz * sin));
            dst.putFloat(off + 24, -ny);
            dst.putFloat(off + 28, -nx * sin + nz * cos);
            off += VERTEX_STRIDE;
        }
    }

    private static boolean syncBatchVao(int ringVboId, int generation, int eboId) {
        if (!vaoSupported || !gl32Supported || ringVboId <= 0 || eboId <= 0) {
            return false;
        }
        if (batchVaoId > 0 && batchVaoGen == generation && batchVaoEboId == eboId) {
            return true;
        }
        boolean vaoBound = false;
        boolean arrayBound = false;
        try {
            if (batchVaoId <= 0) {
                batchVaoId = GL30.glGenVertexArrays();
                if (batchVaoId <= 0) {
                    return false;
                }
            }
            GlStateCache.bindVertexArray(batchVaoId);
            vaoBound = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, ringVboId);
            arrayBound = true;
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
            GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
            batchVaoGen = generation;
            batchVaoEboId = eboId;
            return true;
        } catch (RuntimeException | Error t) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
                vaoBound = false;
            }
            GlStateCache.onVaoDeleted(batchVaoId);
            batchVaoId = GlStateCache.deleteVaoSafe(batchVaoId);
            batchVaoGen = -1;
            batchVaoEboId = -1;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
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

    private static boolean uploadAndDrawBatchChunk(int totalVerts, int drawCount) {
        int byteLen = totalVerts * VERTEX_STRIDE;
        int eboId = (batchVaoEboId > 0 && totalVerts <= MAX_BATCH_VERTS)
                ? batchVaoEboId
                : QuadIndexBuffer.ensureIndexBufferReady(Math.min(Math.max(totalVerts, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES));
        if (eboId <= 0) {
            return false;
        }
        BATCH_CPU_BUF.position(0);
        BATCH_CPU_BUF.limit(byteLen);

        boolean wantVao = vaoSupported && gl32Supported;
        boolean keepBound = !wantVao;
        long byteOff = BATCH_RING.upload(BATCH_CPU_BUF, byteLen, keepBound);
        if (byteOff < 0L) {
            if (BATCH_RING.isFailed()) {
                glFailed = true;
            }
            return false;
        }
        int chunkBaseVert = (int) (byteOff / VERTEX_STRIDE);

        int lastTex = -1;
        int lastLight = Integer.MIN_VALUE;
        boolean lightChanged = false;

        if (wantVao && syncBatchVao(BATCH_RING.getBufferId(), BATCH_RING.getGeneration(), eboId)) {
            GlStateCache.bindVertexArray(batchVaoId);
            try {
                for (int d = 0; d < drawCount; d++) {
                    int texId = DRAW_TEX_ID[d];
                    if (texId != lastTex) {
                        GlStateManager.bindTexture(texId);
                        lastTex = texId;
                    }
                    int light = DRAW_LIGHT[d];
                    if (light != lastLight) {
                        OpenGlHelper.setLightmapTextureCoords(
                                OpenGlHelper.lightmapTexUnit,
                                (float) (light & 0xFFFF),
                                (float) ((light >>> 16) & 0xFFFF)
                        );
                        lastLight = light;
                        lightChanged = true;
                    }
                    int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(DRAW_VERT_COUNT[d]);
                    if (idxCount > 0) {
                        GL32.glDrawElementsBaseVertex(
                                GL11.GL_TRIANGLES,
                                idxCount,
                                GL11.GL_UNSIGNED_SHORT,
                                0L,
                                chunkBaseVert + DRAW_FIRST_VERT[d]
                        );
                    }
                }
            } finally {
                GlStateCache.unbindVertexArray();
            }
            return lightChanged;
        }

        // Repli propre non-VAO pour OpenGL 2.1–3.1
        GlStateCache.unbindVertexArray();
        if (!keepBound) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, BATCH_RING.getBufferId());
        }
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
            if (gl32Supported) {
                GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, 0L);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, 12L);
                GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, 20L);
            }
            for (int d = 0; d < drawCount; d++) {
                int texId = DRAW_TEX_ID[d];
                if (texId != lastTex) {
                    GlStateManager.bindTexture(texId);
                    lastTex = texId;
                }
                int light = DRAW_LIGHT[d];
                if (light != lastLight) {
                    OpenGlHelper.setLightmapTextureCoords(
                            OpenGlHelper.lightmapTexUnit,
                            (float) (light & 0xFFFF),
                            (float) ((light >>> 16) & 0xFFFF)
                    );
                    lastLight = light;
                    lightChanged = true;
                }
                int vStart = chunkBaseVert + DRAW_FIRST_VERT[d];
                int idxCount = QuadIndexBuffer.quadVertexCountToIndexCount(DRAW_VERT_COUNT[d]);
                if (idxCount > 0) {
                    if (gl32Supported) {
                        GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L, vStart);
                    } else {
                        long baseByteOff = (long) vStart * VERTEX_STRIDE;
                        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff);
                        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 12L);
                        GL11.glNormalPointer(GL11.GL_FLOAT, VERTEX_STRIDE, baseByteOff + 20L);
                        GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
                    }
                }
            }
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
        return lightChanged;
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
        abortBatch();
        onWorldChange();
        arenaCpuBuf = null;
        if (arenaVaoId > 0) {
            GlStateCache.onVaoDeleted(arenaVaoId);
            arenaVaoId = GlStateCache.deleteVaoSafe(arenaVaoId);
        }
        arenaVaoGen = -1;
        arenaVaoEboId = -1;
        arenaVboId = GlStateCache.deleteBufferSafe(arenaVboId);
        arenaVboCapacityBytes = 0;
        arenaVboGen++;
        if (vaoId > 0) {
            GlStateCache.onVaoDeleted(vaoId);
            vaoId = GlStateCache.deleteVaoSafe(vaoId);
        }
        if (batchVaoId > 0) {
            GlStateCache.onVaoDeleted(batchVaoId);
            batchVaoId = GlStateCache.deleteVaoSafe(batchVaoId);
        }
        batchVaoGen = -1;
        batchVaoEboId = -1;
        BATCH_RING.destroy();
        vboId = GlStateCache.deleteBufferSafe(vboId);
        boundEboId = -1;
        lastReloadGen = Integer.MIN_VALUE;
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        gl32Supported = false;
        glFailed = false;
    }
}
