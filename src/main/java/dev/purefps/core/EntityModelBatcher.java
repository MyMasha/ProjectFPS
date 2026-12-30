package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.mixin.MixinModelBoxAccessor;
import dev.purefps.mixin.MixinTexturedQuadAccessor;
import net.minecraft.block.Block;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelBox;
import net.minecraft.client.model.ModelDragon;
import net.minecraft.client.model.PositionTextureVertex;
import net.minecraft.client.model.TexturedQuad;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Rotations;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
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

    /**
     * Cache O(1) du {@link Render} associé à une entité non-joueur (implémenté par MixinEntity).
     */
    public interface EntityRenderCache {
        Render<?> purefps$getCachedRenderer(RenderManager manager, int renderMapGen);

        void purefps$setCachedRenderer(RenderManager manager, int renderMapGen, Render<?> renderer);
    }

    /**
     * Cache O(1) 2-bits d'état visibilité/équipement sur EntityArmorStand (implémenté par MixinEntityArmorStand).
     */
    public interface ArmorStandStateCache {
        int KIND_FULL = 0;
        int KIND_EMPTY_MARKER = 1;
        int KIND_TEXT_HOLOGRAM = 2;
        int KIND_HEAD_ONLY = 3;

        int purefps$getArmorStandKind();

        void purefps$invalidateArmorStandKind();
    }
    private static final int INDEXED_QUAD_BYTES = VERTEX_STRIDE * 4; // 128B (4 sommets/quad)
    private static final int ARRAY_QUAD_BYTES = VERTEX_STRIDE * 6;   // 192B (6 sommets/quad fallback)
    private static final int MAX_BATCH_VERTS = 16384; // 512 Ko CPU scratch (4096 quads indexés)
    private static final int RING_CAPACITY_VERTS = 65536; // 2 Mo par région (triple-bufférisé persistant = 6 Mo)
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE;

    private static final int MAX_STACK_DEPTH = 32;
    private static final float DEG_TO_RAD = 0.017453292519943295F;
    private static final String VANILLA_MODEL_PREFIX = "net.minecraft.client.model.";

    // Cache 2-way 64 entrées (32 paires alignées) pour isBatchableLivingModel (0 Class.getName().startsWith() par entité)
    private static final int MODEL_CLASS_CACHE_SIZE = 64;
    private static final int MODEL_CLASS_CACHE_MASK = MODEL_CLASS_CACHE_SIZE - 1;
    private static final Class<?>[] MODEL_CLASS_KEYS = new Class<?>[MODEL_CLASS_CACHE_SIZE];
    private static final byte[] MODEL_CLASS_VALS = new byte[MODEL_CLASS_CACHE_SIZE]; // 1 = true, -1 = false

    // Cache 2-way 1 024 entrées (512 paires alignées) de géométrie AABB + normales par ModelBox :
    // - Fast-path AABB (×18 moins de maths) : 8 coins en 18 muls + 30 adds, 6 normales depuis les colonnes M.
    // - Fallback général : normales locales pré-normalisées pour les boîtes plates (épaisseur 0) ou non-orthogonales.
    private static final int BOX_CACHE_SIZE = 1024;
    private static final int BOX_CACHE_MASK = BOX_CACHE_SIZE - 1;
    private static final int MAX_CACHED_QUADS_PER_BOX = 32;
    private static final float AABB_EPS = 1.0E-4F;

    private static final class BoxCacheEntry {
        final ModelBox key;
        final TexturedQuad[] quads;
        final boolean isAabb;
        // Fast-path AABB (6 quads, 8 coins alignés sur axes)
        final float x0, y0, z0;
        final float dx, dy, dz;
        final byte[] cornerIdx; // 24 octets (6 quads * 4 sommets -> coin 0..7)
        final float[] uvs;      // 48 floats (24 * [u, v])
        final byte[] faceAxis;  // 6 octets : 0=+X, 1=-X, 2=+Y, 3=-Y, 4=+Z, 5=-Z (signé après invertNormal initial)
        // Fallback général
        final float[] normals;
        int invertMask;

        BoxCacheEntry(
                ModelBox key, TexturedQuad[] quads, boolean isAabb,
                float x0, float y0, float z0, float dx, float dy, float dz,
                byte[] cornerIdx, float[] uvs, byte[] faceAxis,
                float[] normals, int invertMask
        ) {
            this.key = key;
            this.quads = quads;
            this.isAabb = isAabb;
            this.x0 = x0;
            this.y0 = y0;
            this.z0 = z0;
            this.dx = dx;
            this.dy = dy;
            this.dz = dz;
            this.cornerIdx = cornerIdx;
            this.uvs = uvs;
            this.faceAxis = faceAxis;
            this.normals = normals;
            this.invertMask = invertMask;
        }
    }

    private static final BoxCacheEntry[] BOX_CACHE = new BoxCacheEntry[BOX_CACHE_SIZE];
    // Tampons scratch zéro-allocation pour le fast-path AABB (8 coins XYZ + 6 normales axes XYZ)
    private static final float[] CORNER_X = new float[8];
    private static final float[] CORNER_Y = new float[8];
    private static final float[] CORNER_Z = new float[8];
    private static final float[] AXIS_NX = new float[6];
    private static final float[] AXIS_NY = new float[6];
    private static final float[] AXIS_NZ = new float[6];

    /**
     * Vrai uniquement pendant qu'un batch ModelBase/ModelChest capture les transformations GlStateManager.
     */
    public static boolean capturing = false;
    private static int batchDepth = 0;
    private static boolean batchIndexed = false;

    // Pile matricielle 4x4 colonne-majeure (même convention qu'OpenGL) + suivi d'orthogonalité par niveau
    private static final float[] STACK = new float[MAX_STACK_DEPTH * 16];
    private static final boolean[] STACK_IS_ORTHO = new boolean[MAX_STACK_DEPTH];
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
    private static boolean sliceDrawPassActive = false;
    private static boolean sliceDrawPassUsingVao = false;
    private static boolean sliceDrawPassEboBound = false;
    private static boolean sliceDrawPassClientEnabled = false;

    // =========================================================================
    // Passe différée multi-entités par (glTextureId, lightmap) — élimine les 200-450 VAO binds/frame
    // =========================================================================
    private static final int MAX_DEFERRED_VERTS = 32768; // 1 Mo CPU scratch (8 192 quads indexés)
    private static final int MAX_DEFERRED_RUNS = 2048;
    private static final int MAX_DEFERRED_BUCKETS = 512;
    private static final int DEFERRED_HASH_SIZE = 1024;
    private static final int DEFERRED_HASH_MASK = DEFERRED_HASH_SIZE - 1;
    private static final long EMPTY_BUCKET_KEY = Long.MIN_VALUE;

    private static ByteBuffer deferredVertsBuf = null;
    private static final int[] DEF_RUN_FIRST_VERT = new int[MAX_DEFERRED_RUNS];
    private static final int[] DEF_RUN_VERT_COUNT = new int[MAX_DEFERRED_RUNS];
    private static final int[] DEF_RUN_NEXT = new int[MAX_DEFERRED_RUNS];

    private static final long[] DEF_HASH_KEYS = new long[DEFERRED_HASH_SIZE];
    private static final int[] DEF_HASH_VALS = new int[DEFERRED_HASH_SIZE];

    private static final int[] DEF_BUCKET_TEX_ID = new int[MAX_DEFERRED_BUCKETS];
    private static final ITextureObject[] DEF_BUCKET_TEX_OBJ = new ITextureObject[MAX_DEFERRED_BUCKETS];
    private static final int[] DEF_BUCKET_LIGHT = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] DEF_BUCKET_HEAD = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] DEF_BUCKET_TAIL = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] DEF_BUCKET_ORDER = new int[MAX_DEFERRED_BUCKETS];

    private static final int[] CHUNK_DRAW_TEX = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] CHUNK_DRAW_LIGHT = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] CHUNK_DRAW_FIRST = new int[MAX_DEFERRED_BUCKETS];
    private static final int[] CHUNK_DRAW_COUNT = new int[MAX_DEFERRED_BUCKETS];

    private static boolean entityPassActive = false;
    private static boolean poseCapturing = false;
    private static int deferredVertCount = 0;
    private static int deferredRunCount = 0;
    private static int deferredBucketCount = 0;
    private static Minecraft entityPassMc = null;
    private static RenderManager entityPassRenderManager = null;
    private static TextureManager entityPassTextureManager = null;

    // Cache 2-way identité O(1) ResourceLocation -> ITextureObject (zéro HashMap.get / equals)
    private static final int TEX_CACHE_SIZE = 512;
    private static final int TEX_CACHE_MASK = TEX_CACHE_SIZE - 1;
    private static final ResourceLocation[] TEX_CACHE_KEYS = new ResourceLocation[TEX_CACHE_SIZE];
    private static final ITextureObject[] TEX_CACHE_VALS = new ITextureObject[TEX_CACHE_SIZE];
    private static int texCacheReloadGen = Integer.MIN_VALUE;

    // =========================================================================
    // Cache 2-way de poses statiques (256 entrées, invalidation immédiate au bit près)
    // =========================================================================
    private static final int POSE_CACHE_SIZE = 256;
    private static final int POSE_CACHE_MASK = POSE_CACHE_SIZE - 1;
    private static final int MAX_POSE_CACHE_VERTS = 1024;
    private static final int ARMOR_STAND_ROT_COUNT = 18;

    private static final class PoseCacheEntry {
        int entityId;
        int slotTag;
        ModelBase modelRef;
        int partMask;
        int limbSwingBits;
        int limbSwingAmountBits;
        int netHeadYawBits;
        int headPitchBits;
        int swingProgressBits;
        int scaleBits;
        int ageBucket;
        int stateFlags;
        boolean hasArmorStandRots;
        final int[] standRotBits = new int[ARMOR_STAND_ROT_COUNT];
        float[] verts;
        int vertCount;
        boolean valid;
    }

    private static final PoseCacheEntry[] POSE_CACHE = allocatePoseCache();
    private static World lastPoseCacheWorld = null;
    private static int lastPoseCacheVertCount = 0;

    // Matrice scratch 4x4 dédiée aux crânes ArmorStand (0 allocation, sans toucher STACK)
    private static final float[] SKULL_MAT = new float[16];
    // Tampon de sortie 5 floats pour tryComputeStandardLivingTransform (rx, ry, rz, bodyYaw, scale)
    private static final float[] TMP_TRANSFORM = new float[5];

    // Lecture zéro-allocation + zéro-glGet de GlStateManager / RenderManager / Timer (MCP + SRG + Unsafe)
    private static int stateReflectInit = 0; // 0=inconnu, 1=ok, -1=indisponible
    private static Unsafe stateUnsafe = null;
    private static Object gsmStaticBase = null;
    private static long gsmActiveTexUnitOffset = -1L;
    private static Field gsmActiveTexUnitField = null;
    private static Object[] gsmTextureStates = null;
    private static Object gsmTex0BoolObj = null;
    private static long texStateNameOffset = -1L;
    private static Field texStateNameField = null;
    private static Object gsmBlendBoolObj = null;
    private static long boolStateCurrentOffset = -1L;
    private static Field boolStateCurrentField = null;
    private static Object gsmColorObj = null;
    private static long colorROffset = -1L;
    private static long colorGOffset = -1L;
    private static long colorBOffset = -1L;
    private static long colorAOffset = -1L;
    private static Field colorRField = null;
    private static Field colorGField = null;
    private static Field colorBField = null;
    private static Field colorAField = null;
    private static long rmOutlinesOffset = -1L;
    private static Field rmOutlinesField = null;
    private static long mcTimerOffset = -1L;
    private static Field mcTimerField = null;
    private static long timerPartialTicksOffset = -1L;
    private static Field timerPartialTicksField = null;

    static {
        setIdentity(0);
        STACK_IS_ORTHO[0] = true;
        Arrays.fill(DEF_HASH_KEYS, EMPTY_BUCKET_KEY);
    }

    private static PoseCacheEntry[] allocatePoseCache() {
        PoseCacheEntry[] arr = new PoseCacheEntry[POSE_CACHE_SIZE];
        for (int i = 0; i < POSE_CACHE_SIZE; i++) {
            arr[i] = new PoseCacheEntry();
        }
        return arr;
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
        Class<?> cls = model.getClass();
        int h = System.identityHashCode(cls);
        int s0 = ((h ^ (h >>> 7)) & MODEL_CLASS_CACHE_MASK) & ~1;
        if (MODEL_CLASS_KEYS[s0] == cls) {
            return MODEL_CLASS_VALS[s0] > 0;
        }
        int s1 = s0 | 1;
        if (MODEL_CLASS_KEYS[s1] == cls) {
            return MODEL_CLASS_VALS[s1] > 0;
        }
        boolean allowed = cls.getName().startsWith(VANILLA_MODEL_PREFIX);
        Class<?> prev0 = MODEL_CLASS_KEYS[s0];
        if (prev0 != null && prev0 != cls) {
            MODEL_CLASS_KEYS[s1] = prev0;
            MODEL_CLASS_VALS[s1] = MODEL_CLASS_VALS[s0];
        }
        MODEL_CLASS_KEYS[s0] = cls;
        MODEL_CLASS_VALS[s0] = allowed ? (byte) 1 : (byte) -1;
        return allowed;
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

    public static int getQueuedVerts() {
        return queuedVerts;
    }

    public static boolean isLastSliceValid() {
        return lastSliceValid && lastSliceVertCount > 0 && !glFailed
                && RING.getBufferId() == lastSliceVboId
                && RING.getGeneration() == lastSliceGeneration;
    }

    public static boolean hasPendingVerts() {
        return queuedVerts > 0;
    }

    public static boolean isEntityPassActive() {
        return entityPassActive;
    }

    public static boolean hasDeferredEntityPassVerts() {
        return deferredVertCount > 0 && deferredBucketCount > 0;
    }

    public static int packLightmap(float lx, float ly) {
        int ix = Float.isFinite(lx) ? Math.round(lx) : 0;
        int iy = Float.isFinite(ly) ? Math.round(ly) : 0;
        if (ix < 0) ix = 0; else if (ix > 0xFFFF) ix = 0xFFFF;
        if (iy < 0) iy = 0; else if (iy > 0xFFFF) iy = 0xFFFF;
        return (ix & 0xFFFF) | ((iy & 0xFFFF) << 16);
    }

    public static int packCurrentLightmap() {
        return packLightmap(OpenGlHelper.lastBrightnessX, OpenGlHelper.lastBrightnessY);
    }

    private static void resetStack() {
        stackTop = 0;
        stackOverflowDepth = 0;
        setIdentity(0);
        STACK_IS_ORTHO[0] = true;
    }

    public static void beginEntityPass() {
        Minecraft mc = Minecraft.getMinecraft();
        beginEntityPass(mc, mc != null ? mc.getRenderManager() : null);
    }

    public static void beginEntityPass(Minecraft mc, RenderManager rm) {
        clearDeferredPassState();
        if (!PureFPSConfig.enabled || !isSupported() || !ensureIndexedReady()) {
            entityPassActive = false;
            return;
        }
        int reloadGen = FastItemFrameRenderer.getReloadGeneration();
        if (reloadGen != texCacheReloadGen) {
            texCacheReloadGen = reloadGen;
            clearTexIdentityCache();
        }
        World curWorld = (mc != null) ? mc.theWorld : null;
        if (curWorld != lastPoseCacheWorld) {
            lastPoseCacheWorld = curWorld;
            clearPoseCache();
        }
        entityPassMc = mc;
        entityPassRenderManager = rm;
        entityPassTextureManager = (mc != null) ? mc.getTextureManager() : null;
        entityPassActive = true;
    }

    public static void endEntityPass() {
        try {
            if (deferredVertCount > 0 && deferredBucketCount > 0) {
                flushEntityPass();
            }
        } finally {
            entityPassActive = false;
            clearDeferredPassState();
        }
    }

    /**
     * Vide les entités différées si la passe n'a pas déjà été vidée avant les TileEntities
     * (cas d'un monde sans aucune TileEntity dans le frustum), en réactivant temporairement la lightmap.
     */
    public static void endEntityPassWithLightmapGuard() {
        if (!entityPassActive && deferredVertCount <= 0) {
            return;
        }
        if (deferredVertCount <= 0 || deferredBucketCount <= 0) {
            entityPassActive = false;
            clearDeferredPassState();
            return;
        }
        Minecraft mc = entityPassMc != null ? entityPassMc : Minecraft.getMinecraft();
        boolean needTempLightmap = !GlStateCache.isLightmapEnabled()
                && mc != null && mc.entityRenderer != null;
        if (needTempLightmap) {
            mc.entityRenderer.enableLightmap();
            RenderHelper.enableStandardItemLighting();
        }
        try {
            flushEntityPass();
        } finally {
            entityPassActive = false;
            clearDeferredPassState();
            if (needTempLightmap) {
                mc.entityRenderer.disableLightmap();
            }
        }
    }

    public static void abortEntityPass() {
        entityPassActive = false;
        clearDeferredPassState();
    }

    private static void clearDeferredPassState() {
        if (deferredBucketCount > 0) {
            Arrays.fill(DEF_BUCKET_TEX_OBJ, 0, deferredBucketCount, null);
            Arrays.fill(DEF_HASH_KEYS, EMPTY_BUCKET_KEY);
        }
        deferredVertCount = 0;
        deferredRunCount = 0;
        deferredBucketCount = 0;
        entityPassMc = null;
        entityPassRenderManager = null;
        entityPassTextureManager = null;
    }

    private static void clearTexIdentityCache() {
        Arrays.fill(TEX_CACHE_KEYS, null);
        Arrays.fill(TEX_CACHE_VALS, null);
    }

    public static void clearPoseCache() {
        for (int i = 0; i < POSE_CACHE_SIZE; i++) {
            PoseCacheEntry e = POSE_CACHE[i];
            e.valid = false;
            e.modelRef = null;
            e.vertCount = 0;
        }
        lastPoseCacheVertCount = 0;
    }

    /**
     * Lecture non-mutante (sans appeler TextureManager.bindTexture) pour vérifier la texture active
     * sans jamais perturber la liaison GL en cours en cas de repli immédiat.
     */
    private static ITextureObject lookupTextureObjectNoBind(TextureManager tm, ResourceLocation loc) {
        if (tm == null || loc == null) {
            return null;
        }
        int reloadGen = FastItemFrameRenderer.getReloadGeneration();
        if (reloadGen != texCacheReloadGen) {
            texCacheReloadGen = reloadGen;
            clearTexIdentityCache();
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

    public static ITextureObject resolveTextureObject(TextureManager tm, ResourceLocation loc) {
        if (tm == null || loc == null) {
            return null;
        }
        int reloadGen = FastItemFrameRenderer.getReloadGeneration();
        if (reloadGen != texCacheReloadGen) {
            texCacheReloadGen = reloadGen;
            clearTexIdentityCache();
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

    public static int resolveTextureId(TextureManager tm, ResourceLocation loc) {
        ITextureObject tex = resolveTextureObject(tm, loc);
        return tex != null ? tex.getGlTextureId() : -1;
    }

    private static Field findReflectField(Class<?> cls, String mcpName, String srgName) throws NoSuchFieldException {
        try {
            Field f = cls.getDeclaredField(mcpName);
            f.setAccessible(true);
            return f;
        } catch (NoSuchFieldException ignored) {
            Field f = cls.getDeclaredField(srgName);
            f.setAccessible(true);
            return f;
        }
    }

    private static boolean ensureStateReflection() {
        int s = stateReflectInit;
        if (s != 0) {
            return s == 1;
        }
        try {
            Class<?> gsm = GlStateManager.class;
            gsmActiveTexUnitField = findReflectField(gsm, "activeTextureUnit", "field_179162_o");
            Object[] texStates = (Object[]) findReflectField(gsm, "textureState", "field_179174_p").get(null);
            Object blendStateObj = findReflectField(gsm, "blendState", "field_179157_e").get(null);
            gsmColorObj = findReflectField(gsm, "colorState", "field_179170_t").get(null);
            if (texStates == null || texStates.length == 0 || texStates[0] == null
                    || blendStateObj == null || gsmColorObj == null) {
                stateReflectInit = -1;
                return false;
            }
            gsmTextureStates = texStates;
            Class<?> texStateCls = texStates[0].getClass();
            gsmTex0BoolObj = findReflectField(texStateCls, "texture2DState", "field_179060_a").get(texStates[0]);
            texStateNameField = findReflectField(texStateCls, "textureName", "field_179059_b");
            gsmBlendBoolObj = findReflectField(blendStateObj.getClass(), "blend", "field_179213_a").get(blendStateObj);
            if (gsmTex0BoolObj == null || gsmBlendBoolObj == null) {
                stateReflectInit = -1;
                return false;
            }
            boolStateCurrentField = findReflectField(gsmTex0BoolObj.getClass(), "currentState", "field_179201_b");
            Class<?> colorCls = gsmColorObj.getClass();
            colorRField = findReflectField(colorCls, "red", "field_179195_a");
            colorGField = findReflectField(colorCls, "green", "field_179193_b");
            colorBField = findReflectField(colorCls, "blue", "field_179194_c");
            colorAField = findReflectField(colorCls, "alpha", "field_179192_d");
            rmOutlinesField = findReflectField(RenderManager.class, "renderOutlines", "field_178639_r");
            mcTimerField = findReflectField(Minecraft.class, "timer", "field_71428_T");
            timerPartialTicksField = findReflectField(mcTimerField.getType(), "renderPartialTicks", "field_74281_c");

            try {
                Field uf = Unsafe.class.getDeclaredField("theUnsafe");
                uf.setAccessible(true);
                Unsafe u = (Unsafe) uf.get(null);
                if (u != null) {
                    gsmStaticBase = u.staticFieldBase(gsmActiveTexUnitField);
                    gsmActiveTexUnitOffset = u.staticFieldOffset(gsmActiveTexUnitField);
                    texStateNameOffset = u.objectFieldOffset(texStateNameField);
                    boolStateCurrentOffset = u.objectFieldOffset(boolStateCurrentField);
                    colorROffset = u.objectFieldOffset(colorRField);
                    colorGOffset = u.objectFieldOffset(colorGField);
                    colorBOffset = u.objectFieldOffset(colorBField);
                    colorAOffset = u.objectFieldOffset(colorAField);
                    rmOutlinesOffset = u.objectFieldOffset(rmOutlinesField);
                    mcTimerOffset = u.objectFieldOffset(mcTimerField);
                    timerPartialTicksOffset = u.objectFieldOffset(timerPartialTicksField);
                    stateUnsafe = u;
                }
            } catch (Throwable ignored) {
                stateUnsafe = null;
            }
            stateReflectInit = 1;
            return true;
        } catch (Throwable ignored) {
            stateReflectInit = -1;
            return false;
        }
    }

    public static boolean isRenderOutlines(RenderManager rm) {
        if (rm == null || !ensureStateReflection()) {
            return true;
        }
        Unsafe u = stateUnsafe;
        if (u != null && rmOutlinesOffset >= 0L) {
            return u.getBoolean(rm, rmOutlinesOffset);
        }
        try {
            return rmOutlinesField.getBoolean(rm);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static float readCurrentPartialTicks(Minecraft mc) {
        if (mc == null || !ensureStateReflection()) {
            return Float.NaN;
        }
        Unsafe u = stateUnsafe;
        if (u != null && mcTimerOffset >= 0L && timerPartialTicksOffset >= 0L) {
            Object timerObj = u.getObject(mc, mcTimerOffset);
            return timerObj != null ? u.getFloat(timerObj, timerPartialTicksOffset) : Float.NaN;
        }
        try {
            Object timerObj = mcTimerField.get(mc);
            return timerObj != null ? timerPartialTicksField.getFloat(timerObj) : Float.NaN;
        } catch (Throwable ignored) {
            return Float.NaN;
        }
    }

    /**
     * Retourne l'ID GL de texture sur l'unité 0 si et seulement si l'état GL est standard pour le batching
     * opaque (activeTextureUnit==0, texture2D==true, blend==false, color==(1,1,1,1)), sinon -1.
     */
    private static int readStandardOpaqueGlTextureId() {
        if (!ensureStateReflection()) {
            return -1;
        }
        Unsafe u = stateUnsafe;
        if (u != null && gsmStaticBase != null && gsmActiveTexUnitOffset >= 0L
                && boolStateCurrentOffset >= 0L && texStateNameOffset >= 0L && colorROffset >= 0L) {
            if (u.getInt(gsmStaticBase, gsmActiveTexUnitOffset) != 0) {
                return -1;
            }
            if (!u.getBoolean(gsmTex0BoolObj, boolStateCurrentOffset)) {
                return -1;
            }
            if (u.getBoolean(gsmBlendBoolObj, boolStateCurrentOffset)) {
                return -1;
            }
            if (u.getFloat(gsmColorObj, colorROffset) != 1.0F
                    || u.getFloat(gsmColorObj, colorGOffset) != 1.0F
                    || u.getFloat(gsmColorObj, colorBOffset) != 1.0F
                    || u.getFloat(gsmColorObj, colorAOffset) != 1.0F) {
                return -1;
            }
            return u.getInt(gsmTextureStates[0], texStateNameOffset);
        }
        try {
            if (gsmActiveTexUnitField.getInt(null) != 0) {
                return -1;
            }
            if (!boolStateCurrentField.getBoolean(gsmTex0BoolObj)) {
                return -1;
            }
            if (boolStateCurrentField.getBoolean(gsmBlendBoolObj)) {
                return -1;
            }
            if (colorRField.getFloat(gsmColorObj) != 1.0F
                    || colorGField.getFloat(gsmColorObj) != 1.0F
                    || colorBField.getFloat(gsmColorObj) != 1.0F
                    || colorAField.getFloat(gsmColorObj) != 1.0F) {
                return -1;
            }
            return texStateNameField.getInt(gsmTextureStates[0]);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public static float interpolateRotation(float prevYaw, float yaw, float partialTicks) {
        float diff = yaw - prevYaw;
        while (diff < -180.0F) {
            diff += 360.0F;
        }
        while (diff >= 180.0F) {
            diff -= 360.0F;
        }
        return prevYaw + partialTicks * diff;
    }

    /**
     * Calcule la transformation caméra-relative exacte (rx, ry, rz, bodyYaw, scale) pour un joueur debout
     * ou un ArmorStand standard, et la vérifie contre RenderContexts.currentLivingDistSq.
     * Écrit 5 floats dans out5 et retourne true uniquement si 100 % sûr pour la passe multi-entités différée.
     */
    public static boolean tryComputeStandardLivingTransform(
            EntityLivingBase entity,
            Render<?> renderer,
            float partialTicks,
            float[] out5
    ) {
        if (!entityPassActive || entity == null || renderer == null || out5 == null || out5.length < 5
                || !Float.isFinite(partialTicks)) {
            return false;
        }
        if (RenderContexts.currentLivingIsSelf) {
            return false;
        }
        if (entity.isInvisible() || entity.hurtTime > 0 || entity.deathTime > 0
                || entity.isRiding() || entity.isChild()) {
            return false;
        }
        boolean isPlayer;
        if (entity instanceof AbstractClientPlayer && renderer.getClass() == RenderPlayer.class) {
            if (((AbstractClientPlayer) entity).isPlayerSleeping()) {
                return false;
            }
            isPlayer = true;
        } else if (entity instanceof EntityArmorStand && renderer.getClass() == ArmorStandRenderer.class) {
            isPlayer = false;
        } else {
            return false;
        }
        if (entity.hasCustomName()) {
            String token = FastFontCaches.resolveDinnerboneToken(entity.getCustomNameTag());
            if ("Dinnerbone".equals(token) || "Grumm".equals(token)) {
                return false;
            }
        }
        RenderManager rm = entityPassRenderManager;
        if (rm == null || isRenderOutlines(rm) || !GlStateCache.isLightmapEnabled()) {
            return false;
        }
        if (!Double.isFinite(rm.viewerPosX) || !Double.isFinite(rm.viewerPosY) || !Double.isFinite(rm.viewerPosZ)) {
            return false;
        }
        boolean zeroTick = (entity.ticksExisted == 0);
        double wx = zeroTick ? entity.posX : (entity.lastTickPosX + (entity.posX - entity.lastTickPosX) * (double) partialTicks);
        double wy = zeroTick ? entity.posY : (entity.lastTickPosY + (entity.posY - entity.lastTickPosY) * (double) partialTicks);
        double wz = zeroTick ? entity.posZ : (entity.lastTickPosZ + (entity.posZ - entity.lastTickPosZ) * (double) partialTicks);
        double rx = wx - rm.viewerPosX;
        double ry = wy - rm.viewerPosY;
        double rz = wz - rm.viewerPosZ;
        if (isPlayer && entity.isSneaking() && !(entity instanceof EntityPlayerSP)) {
            ry -= 0.125D;
        }
        double expectedDistSq = rx * rx + ry * ry + rz * rz;
        double actualDistSq = RenderContexts.currentLivingDistSq;
        if (!Double.isFinite(expectedDistSq) || !Double.isFinite(actualDistSq)
                || Math.abs(expectedDistSq - actualDistSq) > Math.max(1.0E-3D, actualDistSq * 1.0E-4D)) {
            return false;
        }
        float bodyYaw = interpolateRotation(entity.prevRenderYawOffset, entity.renderYawOffset, partialTicks);
        if (!Float.isFinite(bodyYaw)) {
            return false;
        }
        out5[0] = (float) rx;
        out5[1] = (float) ry;
        out5[2] = (float) rz;
        out5[3] = bodyYaw;
        out5[4] = isPlayer ? 0.9375F : 1.0F;
        return true;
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
                if (entityPassActive && !poseCapturing && batchIndexed
                        && sliceOverflowFlushes == 0 && queuedVerts > 0
                        && tryDeferCurrentLivingBatch(queuedVerts, writeByteOffset)) {
                    queuedVerts = 0;
                    writeByteOffset = 0;
                    sliceOverflowFlushes = 0;
                    clearLastSlice();
                    CPU_BUF.clear();
                    return;
                }
                flush();
            } finally {
                resetStack();
            }
        }
    }

    public static void abortBatch() {
        capturing = false;
        poseCapturing = false;
        batchDepth = 0;
        batchIndexed = false;
        queuedVerts = 0;
        writeByteOffset = 0;
        sliceOverflowFlushes = 0;
        clearLastSlice();
        CPU_BUF.clear();
        resetStack();
        abortEntityPass();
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
                if (vaoEboId > 0 && count <= MAX_BATCH_VERTS) {
                    eboId = vaoEboId;
                } else {
                    int eboCap = Math.min(Math.max(count, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
                    eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
                    if (eboId <= 0) {
                        indexedSupported = false;
                        return -1;
                    }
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

    /**
     * Ouvre une passe de dessin multi-sous-tranches sur la dernière tranche uploadée (1 seul bind VAO
     * pour plusieurs groupes de texture ou pour les 2 passes glint). Toujours fermer par {@link #endSliceDrawPass()} en finally.
     */
    public static boolean beginSliceDrawPass() {
        sliceDrawPassActive = false;
        sliceDrawPassUsingVao = false;
        sliceDrawPassEboBound = false;
        sliceDrawPassClientEnabled = false;
        if (!isLastSliceValid()) {
            return false;
        }
        if (lastSliceUseVao && ringVaoId > 0
                && vaoRingGeneration == lastSliceGeneration
                && vaoIndexed == lastSliceIndexed
                && (!lastSliceIndexed || vaoEboId == lastSliceEboId)) {
            GlStateCache.bindVertexArray(ringVaoId);
            sliceDrawPassUsingVao = true;
            sliceDrawPassActive = true;
            return true;
        }
        GlStateCache.unbindVertexArray();
        OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, lastSliceVboId);
        try {
            if (lastSliceIndexed) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, lastSliceEboId);
                sliceDrawPassEboBound = true;
            }
            if (!lastSliceIndexed || gl32Supported) {
                enableClientPointers(0L);
            } else {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
            }
            sliceDrawPassClientEnabled = true;
            sliceDrawPassActive = true;
            return true;
        } catch (RuntimeException | Error t) {
            endSliceDrawPass();
            throw t;
        }
    }

    public static void drawSliceSubRange(int relFirstVert, int vertCount) {
        if (!sliceDrawPassActive || vertCount <= 0 || relFirstVert < 0
                || relFirstVert + vertCount > lastSliceVertCount) {
            return;
        }
        int absFirst = lastSliceFirstVert + relFirstVert;
        if (sliceDrawPassUsingVao) {
            if (lastSliceIndexed) {
                drawIndexedBaseVertexSlices(absFirst, vertCount);
            } else {
                GL11.glDrawArrays(GL11.GL_TRIANGLES, absFirst, vertCount);
            }
            return;
        }
        if (!lastSliceIndexed) {
            GL11.glDrawArrays(GL11.GL_TRIANGLES, absFirst, vertCount);
        } else if (gl32Supported) {
            drawIndexedBaseVertexSlices(absFirst, vertCount);
        } else {
            int remaining = vertCount;
            int curVert = absFirst;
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
    }

    public static void endSliceDrawPass() {
        boolean wasVao = sliceDrawPassUsingVao;
        boolean wasClient = sliceDrawPassClientEnabled;
        boolean wasEbo = sliceDrawPassEboBound;
        boolean wasActive = sliceDrawPassActive;
        sliceDrawPassActive = false;
        sliceDrawPassUsingVao = false;
        sliceDrawPassClientEnabled = false;
        sliceDrawPassEboBound = false;
        if (wasVao) {
            GlStateCache.unbindVertexArray();
            return;
        }
        if (wasClient) {
            try {
                disableClientPointers();
            } catch (Exception | LinkageError ignored) {
            }
        }
        if (wasEbo) {
            try {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
        }
        if (wasActive || wasClient || wasEbo) {
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
        }
        GlStateCache.unbindVertexArray();
    }

    // =========================================================================
    // Cache de pose statique (PNJ / ArmorStands / Armures immobiles)
    // =========================================================================

    private static int poseSlot0(int entityId, int slotTag) {
        int h = (entityId * 0x9E3779B9) ^ (slotTag * 0x85EBCA6B);
        return ((h ^ (h >>> 8)) & POSE_CACHE_MASK) & ~1;
    }

    private static boolean matchesPoseEntry(
            PoseCacheEntry e,
            int entityId, int slotTag, ModelBase model, int partMask,
            int limbSwingB, int limbSwingAmtB, int headYawB, int headPitchB,
            int swingB, int scaleB, int ageBucket, int stateFlags,
            EntityArmorStand stand
    ) {
        if (!e.valid || e.entityId != entityId || e.slotTag != slotTag
                || e.modelRef != model || e.partMask != partMask
                || e.limbSwingBits != limbSwingB || e.limbSwingAmountBits != limbSwingAmtB
                || e.netHeadYawBits != headYawB || e.headPitchBits != headPitchB
                || e.swingProgressBits != swingB || e.scaleBits != scaleB
                || e.ageBucket != ageBucket || e.stateFlags != stateFlags
                || e.verts == null || e.vertCount <= 0) {
            return false;
        }
        boolean wantStand = (stand != null);
        if (e.hasArmorStandRots != wantStand) {
            return false;
        }
        if (wantStand) {
            int[] sr = e.standRotBits;
            Rotations r = stand.getHeadRotation();
            if (r == null || sr[0] != Float.floatToRawIntBits(r.getX())
                    || sr[1] != Float.floatToRawIntBits(r.getY())
                    || sr[2] != Float.floatToRawIntBits(r.getZ())) return false;
            r = stand.getBodyRotation();
            if (r == null || sr[3] != Float.floatToRawIntBits(r.getX())
                    || sr[4] != Float.floatToRawIntBits(r.getY())
                    || sr[5] != Float.floatToRawIntBits(r.getZ())) return false;
            r = stand.getLeftArmRotation();
            if (r == null || sr[6] != Float.floatToRawIntBits(r.getX())
                    || sr[7] != Float.floatToRawIntBits(r.getY())
                    || sr[8] != Float.floatToRawIntBits(r.getZ())) return false;
            r = stand.getRightArmRotation();
            if (r == null || sr[9] != Float.floatToRawIntBits(r.getX())
                    || sr[10] != Float.floatToRawIntBits(r.getY())
                    || sr[11] != Float.floatToRawIntBits(r.getZ())) return false;
            r = stand.getLeftLegRotation();
            if (r == null || sr[12] != Float.floatToRawIntBits(r.getX())
                    || sr[13] != Float.floatToRawIntBits(r.getY())
                    || sr[14] != Float.floatToRawIntBits(r.getZ())) return false;
            r = stand.getRightLegRotation();
            if (r == null || sr[15] != Float.floatToRawIntBits(r.getX())
                    || sr[16] != Float.floatToRawIntBits(r.getY())
                    || sr[17] != Float.floatToRawIntBits(r.getZ())) return false;
        }
        return true;
    }

    public static float[] lookupLivingPoseCache(
            int entityId, int slotTag, ModelBase model, int partMask,
            float limbSwing, float limbSwingAmount, float netHeadYaw, float headPitch,
            float swingProgress, float scale, int ageBucket, int stateFlags,
            EntityArmorStand stand
    ) {
        if (model == null) {
            return null;
        }
        int lsb = Float.floatToRawIntBits(limbSwing);
        int lsab = Float.floatToRawIntBits(limbSwingAmount);
        int hyb = Float.floatToRawIntBits(netHeadYaw);
        int hpb = Float.floatToRawIntBits(headPitch);
        int spb = Float.floatToRawIntBits(swingProgress);
        int scb = Float.floatToRawIntBits(scale);
        int s0 = poseSlot0(entityId, slotTag);
        PoseCacheEntry e0 = POSE_CACHE[s0];
        if (matchesPoseEntry(e0, entityId, slotTag, model, partMask, lsb, lsab, hyb, hpb, spb, scb, ageBucket, stateFlags, stand)) {
            lastPoseCacheVertCount = e0.vertCount;
            return e0.verts;
        }
        PoseCacheEntry e1 = POSE_CACHE[s0 | 1];
        if (matchesPoseEntry(e1, entityId, slotTag, model, partMask, lsb, lsab, hyb, hpb, spb, scb, ageBucket, stateFlags, stand)) {
            lastPoseCacheVertCount = e1.vertCount;
            return e1.verts;
        }
        return null;
    }

    public static int getLastPoseCacheVertCount() {
        return lastPoseCacheVertCount;
    }

    public static boolean beginPoseCapture() {
        if (!isSupported() || batchDepth != 0 || !ensureIndexedReady()) {
            return false;
        }
        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
        resetStack();
        queuedVerts = 0;
        writeByteOffset = 0;
        sliceOverflowFlushes = 0;
        CPU_BUF.clear();
        batchIndexed = true;
        poseCapturing = true;
        capturing = true;
        batchDepth = 1;
        return true;
    }

    public static void abortPoseCapture() {
        if (poseCapturing) {
            poseCapturing = false;
            capturing = false;
            batchDepth = 0;
            queuedVerts = 0;
            writeByteOffset = 0;
            sliceOverflowFlushes = 0;
            CPU_BUF.clear();
            resetStack();
        }
    }

    /**
     * Termine la capture locale et enregistre les sommets dans le cache de pose statique.
     * Retourne le tableau de sommets locaux (8 floats/sommet, longueur via {@link #getLastPoseCacheVertCount()}),
     * ou null si vide/overflow.
     */
    public static float[] finishPoseCaptureAndStore(
            int entityId, int slotTag, ModelBase model, int partMask,
            float limbSwing, float limbSwingAmount, float netHeadYaw, float headPitch,
            float swingProgress, float scale, int ageBucket, int stateFlags,
            EntityArmorStand stand
    ) {
        if (!poseCapturing) {
            return null;
        }
        poseCapturing = false;
        capturing = false;
        batchDepth = 0;
        int count = queuedVerts & ~3;
        boolean overflowed = sliceOverflowFlushes > 0;
        queuedVerts = 0;
        writeByteOffset = 0;
        sliceOverflowFlushes = 0;
        try {
            if (overflowed || count <= 0 || count > MAX_POSE_CACHE_VERTS || model == null) {
                lastPoseCacheVertCount = 0;
                return null;
            }
            int s0 = poseSlot0(entityId, slotTag);
            PoseCacheEntry target = POSE_CACHE[s0];
            if (target.valid && (target.entityId != entityId || target.slotTag != slotTag)) {
                PoseCacheEntry other = POSE_CACHE[s0 | 1];
                if (other.valid && other.entityId == entityId && other.slotTag == slotTag) {
                    target = other;
                } else {
                    POSE_CACHE[s0 | 1] = target;
                    target = other;
                    POSE_CACHE[s0] = target;
                }
            }
            int floatLen = count * 8;
            if (target.verts == null || target.verts.length < floatLen) {
                target.verts = new float[Math.max(floatLen, 192 * 8)];
            }
            float[] dst = target.verts;
            ByteBuffer src = CPU_BUF;
            for (int v = 0; v < count; v++) {
                int bo = v * VERTEX_STRIDE;
                int fo = v * 8;
                dst[fo]     = src.getFloat(bo);
                dst[fo + 1] = src.getFloat(bo + 4);
                dst[fo + 2] = src.getFloat(bo + 8);
                dst[fo + 3] = src.getFloat(bo + 12);
                dst[fo + 4] = src.getFloat(bo + 16);
                dst[fo + 5] = src.getFloat(bo + 20);
                dst[fo + 6] = src.getFloat(bo + 24);
                dst[fo + 7] = src.getFloat(bo + 28);
            }
            target.entityId = entityId;
            target.slotTag = slotTag;
            target.modelRef = model;
            target.partMask = partMask;
            target.limbSwingBits = Float.floatToRawIntBits(limbSwing);
            target.limbSwingAmountBits = Float.floatToRawIntBits(limbSwingAmount);
            target.netHeadYawBits = Float.floatToRawIntBits(netHeadYaw);
            target.headPitchBits = Float.floatToRawIntBits(headPitch);
            target.swingProgressBits = Float.floatToRawIntBits(swingProgress);
            target.scaleBits = Float.floatToRawIntBits(scale);
            target.ageBucket = ageBucket;
            target.stateFlags = stateFlags;
            if (stand != null) {
                Rotations r0 = stand.getHeadRotation();
                Rotations r1 = stand.getBodyRotation();
                Rotations r2 = stand.getLeftArmRotation();
                Rotations r3 = stand.getRightArmRotation();
                Rotations r4 = stand.getLeftLegRotation();
                Rotations r5 = stand.getRightLegRotation();
                if (r0 != null && r1 != null && r2 != null && r3 != null && r4 != null && r5 != null) {
                    int[] sr = target.standRotBits;
                    sr[0] = Float.floatToRawIntBits(r0.getX()); sr[1] = Float.floatToRawIntBits(r0.getY()); sr[2] = Float.floatToRawIntBits(r0.getZ());
                    sr[3] = Float.floatToRawIntBits(r1.getX()); sr[4] = Float.floatToRawIntBits(r1.getY()); sr[5] = Float.floatToRawIntBits(r1.getZ());
                    sr[6] = Float.floatToRawIntBits(r2.getX()); sr[7] = Float.floatToRawIntBits(r2.getY()); sr[8] = Float.floatToRawIntBits(r2.getZ());
                    sr[9] = Float.floatToRawIntBits(r3.getX()); sr[10] = Float.floatToRawIntBits(r3.getY()); sr[11] = Float.floatToRawIntBits(r3.getZ());
                    sr[12] = Float.floatToRawIntBits(r4.getX()); sr[13] = Float.floatToRawIntBits(r4.getY()); sr[14] = Float.floatToRawIntBits(r4.getZ());
                    sr[15] = Float.floatToRawIntBits(r5.getX()); sr[16] = Float.floatToRawIntBits(r5.getY()); sr[17] = Float.floatToRawIntBits(r5.getZ());
                    target.hasArmorStandRots = true;
                } else {
                    target.valid = false;
                    lastPoseCacheVertCount = count;
                    return dst;
                }
            } else {
                target.hasArmorStandRots = false;
            }
            target.vertCount = count;
            target.valid = true;
            lastPoseCacheVertCount = count;
            return dst;
        } finally {
            CPU_BUF.clear();
            resetStack();
        }
    }

    /**
     * Copie des sommets locaux pré-cuits (4 sommets/quad) dans le batch courant actif (mode immédiat).
     */
    public static void emitLocalVertsIntoCurrentBatch(float[] verts, int vertCount) {
        if (verts == null || vertCount <= 0 || (vertCount & 3) != 0) {
            return;
        }
        int neededVerts = batchIndexed ? vertCount : ((vertCount >> 2) * 6);
        if (queuedVerts + neededVerts > MAX_BATCH_VERTS) {
            flush();
        }
        int off = writeByteOffset;
        ByteBuffer b = CPU_BUF;
        int neededBytes = neededVerts * VERTEX_STRIDE;
        if (off < 0 || off + neededBytes > b.capacity()) {
            return;
        }
        if (off + neededBytes > b.limit()) {
            b.clear();
        }
        if (batchIndexed) {
            for (int v = 0; v < vertCount; v++) {
                int fo = v * 8;
                putVert(b, off,
                        verts[fo], verts[fo + 1], verts[fo + 2],
                        verts[fo + 3], verts[fo + 4],
                        verts[fo + 5], verts[fo + 6], verts[fo + 7]);
                off += VERTEX_STRIDE;
            }
            writeByteOffset = off;
            queuedVerts += vertCount;
        } else {
            int quads = vertCount >> 2;
            for (int q = 0; q < quads; q++) {
                int f0 = (q << 2) * 8;
                int f1 = f0 + 8;
                int f2 = f0 + 16;
                int f3 = f0 + 24;
                putVert(b, off,       verts[f0], verts[f0 + 1], verts[f0 + 2], verts[f0 + 3], verts[f0 + 4], verts[f0 + 5], verts[f0 + 6], verts[f0 + 7]);
                putVert(b, off + 32,  verts[f1], verts[f1 + 1], verts[f1 + 2], verts[f1 + 3], verts[f1 + 4], verts[f1 + 5], verts[f1 + 6], verts[f1 + 7]);
                putVert(b, off + 64,  verts[f2], verts[f2 + 1], verts[f2 + 2], verts[f2 + 3], verts[f2 + 4], verts[f2 + 5], verts[f2 + 6], verts[f2 + 7]);
                putVert(b, off + 96,  verts[f2], verts[f2 + 1], verts[f2 + 2], verts[f2 + 3], verts[f2 + 4], verts[f2 + 5], verts[f2 + 6], verts[f2 + 7]);
                putVert(b, off + 128, verts[f3], verts[f3 + 1], verts[f3 + 2], verts[f3 + 3], verts[f3 + 4], verts[f3 + 5], verts[f3 + 6], verts[f3 + 7]);
                putVert(b, off + 160, verts[f0], verts[f0 + 1], verts[f0 + 2], verts[f0 + 3], verts[f0 + 4], verts[f0 + 5], verts[f0 + 6], verts[f0 + 7]);
                off += ARRAY_QUAD_BYTES;
            }
            writeByteOffset = off;
            queuedVerts += quads * 6;
        }
    }

    // =========================================================================
    // Soumission & flush de la passe différée multi-entités par (glTexId, lightmap)
    // =========================================================================

    private static ByteBuffer ensureDeferredVertsBuf() {
        if (deferredVertsBuf == null) {
            deferredVertsBuf = ByteBuffer.allocateDirect(MAX_DEFERRED_VERTS * VERTEX_STRIDE)
                    .order(ByteOrder.nativeOrder());
        }
        return deferredVertsBuf;
    }

    private static int findOrInsertDeferredBucket(int glTexId, ITextureObject texObj, int packedLight) {
        long key = (((long) glTexId) << 32) | (packedLight & 0xFFFFFFFFL);
        long mix = key ^ (key >>> 33);
        int slot = ((int) (mix ^ (mix >>> 17))) & DEFERRED_HASH_MASK;
        while (true) {
            long k = DEF_HASH_KEYS[slot];
            if (k == key) {
                int b = DEF_HASH_VALS[slot];
                if (DEF_BUCKET_TEX_OBJ[b] == null && texObj != null) {
                    DEF_BUCKET_TEX_OBJ[b] = texObj;
                }
                return b;
            }
            if (k == EMPTY_BUCKET_KEY) {
                if (deferredBucketCount >= MAX_DEFERRED_BUCKETS) {
                    return -1;
                }
                int b = deferredBucketCount++;
                DEF_HASH_KEYS[slot] = key;
                DEF_HASH_VALS[slot] = b;
                DEF_BUCKET_TEX_ID[b] = glTexId;
                DEF_BUCKET_TEX_OBJ[b] = texObj;
                DEF_BUCKET_LIGHT[b] = packedLight;
                DEF_BUCKET_HEAD[b] = -1;
                DEF_BUCKET_TAIL[b] = -1;
                DEF_BUCKET_ORDER[b] = b;
                return b;
            }
            slot = (slot + 1) & DEFERRED_HASH_MASK;
        }
    }

    private static boolean linkDeferredRun(int bucket, int firstVert, int vertCount) {
        if (deferredRunCount >= MAX_DEFERRED_RUNS) {
            return false;
        }
        int tail = DEF_BUCKET_TAIL[bucket];
        if (tail >= 0 && DEF_RUN_FIRST_VERT[tail] + DEF_RUN_VERT_COUNT[tail] == firstVert) {
            // Coalesce immédiat si la soumission précédente était dans le même bucket !
            DEF_RUN_VERT_COUNT[tail] += vertCount;
            return true;
        }
        int r = deferredRunCount++;
        DEF_RUN_FIRST_VERT[r] = firstVert;
        DEF_RUN_VERT_COUNT[r] = vertCount;
        DEF_RUN_NEXT[r] = -1;
        if (tail < 0) {
            DEF_BUCKET_HEAD[bucket] = r;
        } else {
            DEF_RUN_NEXT[tail] = r;
        }
        DEF_BUCKET_TAIL[bucket] = r;
        return true;
    }

    /**
     * Intercepte en fin de endBatch() les entités standard debout (AbstractClientPlayer / EntityArmorStand)
     * afin de les accumuler dans la passe multi-entités (glTexId, lightmap) au lieu d'un flush/VAO par entité.
     */
    private static boolean tryDeferCurrentLivingBatch(int rawCount, int byteLen) {
        int count = rawCount & ~3;
        if (count <= 0 || byteLen < count * VERTEX_STRIDE
                || deferredVertCount + count > MAX_DEFERRED_VERTS
                || deferredRunCount >= MAX_DEFERRED_RUNS) {
            return false;
        }
        Entity living = RenderContexts.currentLivingEntity;
        if (!(living instanceof EntityLivingBase) || RenderContexts.currentLivingIsSelf) {
            return false;
        }
        boolean isPlayer = (living instanceof AbstractClientPlayer);
        boolean isStand = (!isPlayer && living instanceof EntityArmorStand);
        if (!isPlayer && !isStand) {
            return false;
        }
        // Exclut les crânes/items tenus en main (24-48 sommets) partageant éventuellement une texture
        if (isPlayer ? (count < 144) : (count < 96)) {
            return false;
        }
        EntityLivingBase el = (EntityLivingBase) living;
        // Garde casque bloc translucide (ex. verre teinté sur tête : la tête doit être dessinée avant LayerCustomHead)
        ItemStack headStack = el.getCurrentArmor(3);
        if (headStack != null && headStack.getItem() instanceof ItemBlock) {
            Block blk = ((ItemBlock) headStack.getItem()).getBlock();
            if (blk != null && blk.getBlockLayer() == EnumWorldBlockLayer.TRANSLUCENT) {
                return false;
            }
        }
        RenderManager rm = entityPassRenderManager;
        TextureManager tm = entityPassTextureManager;
        Minecraft mc = entityPassMc;
        if (rm == null || tm == null || mc == null) {
            return false;
        }
        Render<?> ren = rm.getEntityRenderObject(el);
        float partialTicks = readCurrentPartialTicks(mc);
        if (!tryComputeStandardLivingTransform(el, ren, partialTicks, TMP_TRANSFORM)) {
            return false;
        }
        int glTexId = readStandardOpaqueGlTextureId();
        if (glTexId <= 0) {
            return false;
        }
        // Vérifie que la texture active est bien la skin du joueur ou la texture ArmorStand (évite tout LayerHeldItem/Chest/Banner)
        ResourceLocation expectedLoc = isPlayer
                ? ((AbstractClientPlayer) el).getLocationSkin()
                : ArmorStandRenderer.TEXTURE_ARMOR_STAND;
        ITextureObject expectedTex = lookupTextureObjectNoBind(tm, expectedLoc);
        if (expectedTex == null || expectedTex.getGlTextureId() != glTexId) {
            return false;
        }
        int packedLight = packCurrentLightmap();
        int bucket = findOrInsertDeferredBucket(glTexId, expectedTex, packedLight);
        if (bucket < 0) {
            return false;
        }
        int firstVert = deferredVertCount;
        if (!linkDeferredRun(bucket, firstVert, count)) {
            return false;
        }

        float rx = TMP_TRANSFORM[0];
        float ry = TMP_TRANSFORM[1];
        float rz = TMP_TRANSFORM[2];
        float bodyYaw = TMP_TRANSFORM[3];
        float entityScale = TMP_TRANSFORM[4];

        float rad = (180.0F - bodyYaw) * DEG_TO_RAD;
        float c = (float) Math.cos(rad);
        float sn = (float) Math.sin(rad);
        float a00 = -entityScale * c;
        float a02 = entityScale * sn;
        float a11 = -entityScale;
        float a20 = entityScale * sn;
        float a22 = entityScale * c;
        float ty = ry + 1.5078125F * entityScale;
        float n00 = -c;
        float n02 = sn;
        float n20 = sn;
        float n22 = c;

        ByteBuffer src = CPU_BUF;
        ByteBuffer dst = ensureDeferredVertsBuf();
        dst.clear();
        int dstOff = firstVert * VERTEX_STRIDE;
        int srcOff = 0;
        for (int v = 0; v < count; v++) {
            float vx = src.getFloat(srcOff);
            float vy = src.getFloat(srcOff + 4);
            float vz = src.getFloat(srcOff + 8);
            float u  = src.getFloat(srcOff + 12);
            float tv = src.getFloat(srcOff + 16);
            float nx = src.getFloat(srcOff + 20);
            float ny = src.getFloat(srcOff + 24);
            float nz = src.getFloat(srcOff + 28);
            putVert(dst, dstOff,
                    a00 * vx + a02 * vz + rx,
                    a11 * vy + ty,
                    a20 * vx + a22 * vz + rz,
                    u, tv,
                    n00 * nx + n02 * nz,
                    -ny,
                    n20 * nx + n22 * nz);
            srcOff += VERTEX_STRIDE;
            dstOff += VERTEX_STRIDE;
        }
        deferredVertCount = firstVert + count;
        return true;
    }

    /**
     * Soumet des sommets locaux pré-cuits (pose cache / armure / ArmorStand) transformés par M_entity
     * directement dans la passe multi-entités par (glTextureId, packedLight).
     */
    public static boolean submitDeferredLocalVerts(
            float[] localVerts, int vertCount,
            ResourceLocation texLoc,
            float rx, float ry, float rz, float bodyYawDeg, float entityScale,
            int packedLight
    ) {
        if (!entityPassActive || localVerts == null || texLoc == null
                || vertCount <= 0 || (vertCount & 3) != 0
                || deferredVertCount + vertCount > MAX_DEFERRED_VERTS
                || deferredRunCount >= MAX_DEFERRED_RUNS) {
            return false;
        }
        TextureManager tm = entityPassTextureManager;
        if (tm == null) {
            Minecraft mc = Minecraft.getMinecraft();
            tm = mc != null ? mc.getTextureManager() : null;
            entityPassTextureManager = tm;
            if (tm == null) {
                return false;
            }
        }
        ITextureObject texObj = resolveTextureObject(tm, texLoc);
        if (texObj == null) {
            return false;
        }
        int glTexId = texObj.getGlTextureId();
        if (glTexId <= 0) {
            return false;
        }
        int bucket = findOrInsertDeferredBucket(glTexId, texObj, packedLight);
        if (bucket < 0) {
            return false;
        }
        int firstVert = deferredVertCount;
        if (!linkDeferredRun(bucket, firstVert, vertCount)) {
            return false;
        }

        float rad = (180.0F - bodyYawDeg) * DEG_TO_RAD;
        float c = (float) Math.cos(rad);
        float sn = (float) Math.sin(rad);
        float a00 = -entityScale * c;
        float a02 = entityScale * sn;
        float a11 = -entityScale;
        float a20 = entityScale * sn;
        float a22 = entityScale * c;
        float ty = ry + 1.5078125F * entityScale;
        float n00 = -c;
        float n02 = sn;
        float n20 = sn;
        float n22 = c;

        ByteBuffer dst = ensureDeferredVertsBuf();
        dst.clear();
        int dstOff = firstVert * VERTEX_STRIDE;
        for (int v = 0; v < vertCount; v++) {
            int fo = v * 8;
            float vx = localVerts[fo];
            float vy = localVerts[fo + 1];
            float vz = localVerts[fo + 2];
            float u  = localVerts[fo + 3];
            float tv = localVerts[fo + 4];
            float nx = localVerts[fo + 5];
            float ny = localVerts[fo + 6];
            float nz = localVerts[fo + 7];
            putVert(dst, dstOff,
                    a00 * vx + a02 * vz + rx,
                    a11 * vy + ty,
                    a20 * vx + a22 * vz + rz,
                    u, tv,
                    n00 * nx + n02 * nz,
                    -ny,
                    n20 * nx + n22 * nz);
            dstOff += VERTEX_STRIDE;
        }
        deferredVertCount = firstVert + vertCount;
        return true;
    }

    /**
     * Soumet un crâne porté par un ArmorStand invisible directement dans la passe multi-entités par
     * (glTextureId, packedLight) sans aucun pushMatrix/translate/rotate/scale/VAO bind par ArmorStand.
     */
    public static boolean submitDeferredArmorStandSkull(
            float x, float y, float z,
            float yawDeg,
            boolean sneaking,
            boolean small,
            float headRotX, float headRotY, float headRotZ,
            boolean humanoidHead,
            ResourceLocation texLoc,
            int packedLight
    ) {
        int vertCount = humanoidHead ? StaticSkullVbo.HUMANOID_VERTS : StaticSkullVbo.SKELETON_VERTS;
        if (!entityPassActive || texLoc == null
                || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z) || !Float.isFinite(yawDeg)
                || !Float.isFinite(headRotX) || !Float.isFinite(headRotY) || !Float.isFinite(headRotZ)
                || deferredVertCount + vertCount > MAX_DEFERRED_VERTS
                || deferredRunCount >= MAX_DEFERRED_RUNS) {
            return false;
        }
        TextureManager tm = entityPassTextureManager;
        if (tm == null) {
            Minecraft mc = Minecraft.getMinecraft();
            tm = mc != null ? mc.getTextureManager() : null;
            entityPassTextureManager = tm;
            if (tm == null) {
                return false;
            }
        }
        ITextureObject texObj = resolveTextureObject(tm, texLoc);
        if (texObj == null) {
            return false;
        }
        int glTexId = texObj.getGlTextureId();
        if (glTexId <= 0) {
            return false;
        }
        int bucket = findOrInsertDeferredBucket(glTexId, texObj, packedLight);
        if (bucket < 0) {
            return false;
        }
        int firstVert = deferredVertCount;
        if (!linkDeferredRun(bucket, firstVert, vertCount)) {
            return false;
        }

        float[] m = SKULL_MAT;
        matSetIdentity(m);
        matTranslate(m, x, y, z);
        matRotateY(m, (180.0F - yawDeg) * DEG_TO_RAD);
        matScale(m, -1.0F, -1.0F, 1.0F);
        matTranslate(m, 0.0F, -1.5078125F, 0.0F);
        if (sneaking) {
            matTranslate(m, 0.0F, 0.2F, 0.0F);
        }
        if (small) {
            matScale(m, 0.7F, 0.7F, 0.7F);
            matTranslate(m, 0.0F, 1.0F, 0.0F);
        }
        matTranslate(m, 0.0F, 0.0625F, 0.0F);
        if (headRotZ != 0.0F) {
            matRotateZ(m, headRotZ * DEG_TO_RAD);
        }
        if (headRotY != 0.0F) {
            matRotateY(m, headRotY * DEG_TO_RAD);
        }
        if (headRotX != 0.0F) {
            matRotateX(m, headRotX * DEG_TO_RAD);
        }
        // scale(1.1875, -1.1875, -1.1875) * scale(-1, -1, 1) * R_y(180) = scale(+1.1875, +1.1875, +1.1875)
        matScale(m, 1.1875F, 1.1875F, 1.1875F);

        float invScale = 1.0F / ((small ? 0.7F : 1.0F) * 1.1875F);
        float m00 = m[0],  m10 = m[1],  m20 = m[2];
        float m01 = m[4],  m11 = m[5],  m21 = m[6];
        float m02 = m[8],  m12 = m[9],  m22 = m[10];
        float m03 = m[12], m13 = m[13], m23 = m[14];
        float n00 = m00 * invScale, n10 = m10 * invScale, n20 = m20 * invScale;
        float n01 = m01 * invScale, n11 = m11 * invScale, n21 = m21 * invScale;
        float n02 = m02 * invScale, n12 = m12 * invScale, n22 = m22 * invScale;

        float[] baseVerts = StaticSkullVbo.getBaseVertsForBatcher();
        int startV = humanoidHead ? StaticSkullVbo.SKELETON_VERTS : 0;
        ByteBuffer dst = ensureDeferredVertsBuf();
        dst.clear();
        int dstOff = firstVert * VERTEX_STRIDE;
        for (int i = 0; i < vertCount; i++) {
            int fo = (startV + i) * 8;
            float vx = baseVerts[fo];
            float vy = baseVerts[fo + 1];
            float vz = baseVerts[fo + 2];
            float u  = baseVerts[fo + 3];
            float tv = baseVerts[fo + 4];
            float nx = baseVerts[fo + 5];
            float ny = baseVerts[fo + 6];
            float nz = baseVerts[fo + 7];
            putVert(dst, dstOff,
                    m00 * vx + m01 * vy + m02 * vz + m03,
                    m10 * vx + m11 * vy + m12 * vz + m13,
                    m20 * vx + m21 * vy + m22 * vz + m23,
                    u, tv,
                    n00 * nx + n01 * ny + n02 * nz,
                    n10 * nx + n11 * ny + n12 * nz,
                    n20 * nx + n21 * ny + n22 * nz);
            dstOff += VERTEX_STRIDE;
        }
        deferredVertCount = firstVert + vertCount;
        return true;
    }

    private static void matSetIdentity(float[] m) {
        m[0] = 1.0F; m[1] = 0.0F; m[2] = 0.0F; m[3] = 0.0F;
        m[4] = 0.0F; m[5] = 1.0F; m[6] = 0.0F; m[7] = 0.0F;
        m[8] = 0.0F; m[9] = 0.0F; m[10] = 1.0F; m[11] = 0.0F;
        m[12] = 0.0F; m[13] = 0.0F; m[14] = 0.0F; m[15] = 1.0F;
    }

    private static void matTranslate(float[] m, float x, float y, float z) {
        m[12] += m[0] * x + m[4] * y + m[8] * z;
        m[13] += m[1] * x + m[5] * y + m[9] * z;
        m[14] += m[2] * x + m[6] * y + m[10] * z;
    }

    private static void matScale(float[] m, float x, float y, float z) {
        m[0] *= x; m[1] *= x; m[2] *= x;
        m[4] *= y; m[5] *= y; m[6] *= y;
        m[8] *= z; m[9] *= z; m[10] *= z;
    }

    private static void matRotateX(float[] m, float rad) {
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        float a1 = m[4], a2 = m[8];  m[4] = a1 * c + a2 * s; m[8] = a2 * c - a1 * s;
        float b1 = m[5], b2 = m[9];  m[5] = b1 * c + b2 * s; m[9] = b2 * c - b1 * s;
        float c1 = m[6], c2 = m[10]; m[6] = c1 * c + c2 * s; m[10] = c2 * c - c1 * s;
    }

    private static void matRotateY(float[] m, float rad) {
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        float a0 = m[0], a2 = m[8];  m[0] = a0 * c - a2 * s; m[8] = a0 * s + a2 * c;
        float b0 = m[1], b2 = m[9];  m[1] = b0 * c - b2 * s; m[9] = b0 * s + b2 * c;
        float c0 = m[2], c2 = m[10]; m[2] = c0 * c - c2 * s; m[10] = c0 * s + c2 * c;
    }

    private static void matRotateZ(float[] m, float rad) {
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        float a0 = m[0], a1 = m[4]; m[0] = a0 * c + a1 * s; m[4] = a1 * c - a0 * s;
        float b0 = m[1], b1 = m[5]; m[1] = b0 * c + b1 * s; m[5] = b1 * c - b0 * s;
        float c0 = m[2], c1 = m[6]; m[2] = c0 * c + c1 * s; m[6] = c1 * c - c0 * s;
    }

    public static void flushEntityPass() {
        int totalVerts = deferredVertCount;
        int bCount = deferredBucketCount;
        if (totalVerts <= 0 || bCount <= 0 || !isSupported()) {
            clearDeferredPassState();
            return;
        }
        if (queuedVerts > 0) {
            flush();
        }
        clearLastSlice();

        // 1. Rafraîchit les IDs de texture HORS VAO (permet l'upload async des skins ThreadDownloadImageData)
        for (int b = 0; b < bCount; b++) {
            ITextureObject texObj = DEF_BUCKET_TEX_OBJ[b];
            if (texObj != null) {
                int liveId = texObj.getGlTextureId();
                if (liveId > 0) {
                    DEF_BUCKET_TEX_ID[b] = liveId;
                }
            }
        }

        // 2. Trie les buckets par (glTexId, packedLight) pour minimiser binds texture & lightmap
        for (int i = 1; i < bCount; i++) {
            int cur = DEF_BUCKET_ORDER[i];
            int curTex = DEF_BUCKET_TEX_ID[cur];
            int curLight = DEF_BUCKET_LIGHT[cur];
            int j = i - 1;
            while (j >= 0) {
                int prev = DEF_BUCKET_ORDER[j];
                int prevTex = DEF_BUCKET_TEX_ID[prev];
                if (prevTex < curTex || (prevTex == curTex && DEF_BUCKET_LIGHT[prev] <= curLight)) {
                    break;
                }
                DEF_BUCKET_ORDER[j + 1] = prev;
                j--;
            }
            DEF_BUCKET_ORDER[j + 1] = cur;
        }

        float prevLightX = OpenGlHelper.lastBrightnessX;
        float prevLightY = OpenGlHelper.lastBrightnessY;
        boolean lightChanged = false;

        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        GlStateManager.enableTexture2D();
        GlStateManager.enableLighting();
        GlStateManager.disableBlend();
        GlStateManager.enableDepth();
        GlStateManager.depthMask(true);
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
        GlStateManager.disableCull();
        GlStateManager.enableRescaleNormal();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        ByteBuffer src = ensureDeferredVertsBuf();
        ByteBuffer dst = CPU_BUF;
        dst.clear();
        int chunkVerts = 0;
        int chunkDraws = 0;

        try {
            for (int oi = 0; oi < bCount; oi++) {
                int b = DEF_BUCKET_ORDER[oi];
                int texId = DEF_BUCKET_TEX_ID[b];
                if (texId <= 0) {
                    continue;
                }
                int light = DEF_BUCKET_LIGHT[b];
                int rangeStart = chunkVerts;
                int rangeVerts = 0;

                for (int r = DEF_BUCKET_HEAD[b]; r >= 0; r = DEF_RUN_NEXT[r]) {
                    int rFirst = DEF_RUN_FIRST_VERT[r];
                    int rCount = DEF_RUN_VERT_COUNT[r];
                    while (rCount > 0) {
                        int avail = MAX_BATCH_VERTS - chunkVerts;
                        if (avail < 4 || chunkDraws >= MAX_DEFERRED_BUCKETS - 1) {
                            if (rangeVerts > 0) {
                                CHUNK_DRAW_TEX[chunkDraws] = texId;
                                CHUNK_DRAW_LIGHT[chunkDraws] = light;
                                CHUNK_DRAW_FIRST[chunkDraws] = rangeStart;
                                CHUNK_DRAW_COUNT[chunkDraws] = rangeVerts;
                                chunkDraws++;
                            }
                            if (chunkDraws > 0 && chunkVerts > 0) {
                                lightChanged |= uploadAndDrawDeferredChunk(chunkVerts, chunkDraws);
                            }
                            dst.clear();
                            chunkVerts = 0;
                            chunkDraws = 0;
                            rangeStart = 0;
                            rangeVerts = 0;
                            avail = MAX_BATCH_VERTS;
                        }
                        int take = Math.min(rCount, avail & ~3);
                        if (take <= 0) {
                            break;
                        }
                        int srcByteStart = rFirst * VERTEX_STRIDE;
                        int takeBytes = take * VERTEX_STRIDE;
                        src.limit(srcByteStart + takeBytes);
                        src.position(srcByteStart);
                        dst.position(chunkVerts * VERTEX_STRIDE);
                        dst.put(src);
                        chunkVerts += take;
                        rangeVerts += take;
                        rFirst += take;
                        rCount -= take;
                    }
                }

                if (rangeVerts > 0) {
                    if (chunkDraws > 0
                            && CHUNK_DRAW_TEX[chunkDraws - 1] == texId
                            && CHUNK_DRAW_LIGHT[chunkDraws - 1] == light
                            && CHUNK_DRAW_FIRST[chunkDraws - 1] + CHUNK_DRAW_COUNT[chunkDraws - 1] == rangeStart) {
                        CHUNK_DRAW_COUNT[chunkDraws - 1] += rangeVerts;
                    } else {
                        CHUNK_DRAW_TEX[chunkDraws] = texId;
                        CHUNK_DRAW_LIGHT[chunkDraws] = light;
                        CHUNK_DRAW_FIRST[chunkDraws] = rangeStart;
                        CHUNK_DRAW_COUNT[chunkDraws] = rangeVerts;
                        chunkDraws++;
                    }
                }
            }

            if (chunkDraws > 0 && chunkVerts > 0) {
                lightChanged |= uploadAndDrawDeferredChunk(chunkVerts, chunkDraws);
            }
        } finally {
            GlStateCache.unbindVertexArray();
            dst.clear();
            src.clear();
            if (lightChanged) {
                OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, prevLightX, prevLightY);
            }
            GlStateManager.disableRescaleNormal();
            GlStateManager.enableCull();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            clearDeferredPassState();
        }
    }

    private static boolean uploadAndDrawDeferredChunk(int totalVerts, int drawCount) {
        int byteLen = totalVerts * VERTEX_STRIDE;
        int eboId;
        if (vaoEboId > 0 && totalVerts <= MAX_BATCH_VERTS) {
            eboId = vaoEboId;
        } else {
            int eboCap = Math.min(Math.max(totalVerts, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
            eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
            if (eboId <= 0) {
                return false;
            }
        }

        CPU_BUF.position(0);
        CPU_BUF.limit(byteLen);
        boolean wantVao = vaoSupported && gl32Supported;
        boolean keepBound = !wantVao;
        long byteOff = RING.upload(CPU_BUF, byteLen, keepBound);
        if (byteOff < 0L) {
            if (keepBound) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            if (RING.isFailed()) {
                glFailed = true;
            }
            return false;
        }
        int baseVert = (int) (byteOff / VERTEX_STRIDE);

        int lastTex = -1;
        int lastLight = Integer.MIN_VALUE;
        boolean lightChanged = false;

        if (wantVao && syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId, true)) {
            GlStateCache.bindVertexArray(ringVaoId);
            try {
                for (int d = 0; d < drawCount; d++) {
                    int texId = CHUNK_DRAW_TEX[d];
                    if (texId != lastTex) {
                        GlStateManager.bindTexture(texId);
                        lastTex = texId;
                    }
                    int light = CHUNK_DRAW_LIGHT[d];
                    if (light != lastLight) {
                        OpenGlHelper.setLightmapTextureCoords(
                                OpenGlHelper.lightmapTexUnit,
                                (float) (light & 0xFFFF),
                                (float) ((light >>> 16) & 0xFFFF)
                        );
                        lastLight = light;
                        lightChanged = true;
                    }
                    drawIndexedBaseVertexSlices(baseVert + CHUNK_DRAW_FIRST[d], CHUNK_DRAW_COUNT[d]);
                }
            } finally {
                GlStateCache.unbindVertexArray();
            }
            return lightChanged;
        }

        // Repli propre OpenGL 2.1–3.1 (non-VAO)
        GlStateCache.unbindVertexArray();
        if (!keepBound) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, RING.getBufferId());
        }
        boolean eboBound = false;
        boolean clientEnabled = false;
        try {
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            eboBound = true;
            if (gl32Supported) {
                enableClientPointers(0L);
            } else {
                OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
                GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glEnableClientState(GL11.GL_NORMAL_ARRAY);
            }
            clientEnabled = true;
            for (int d = 0; d < drawCount; d++) {
                int texId = CHUNK_DRAW_TEX[d];
                if (texId != lastTex) {
                    GlStateManager.bindTexture(texId);
                    lastTex = texId;
                }
                int light = CHUNK_DRAW_LIGHT[d];
                if (light != lastLight) {
                    OpenGlHelper.setLightmapTextureCoords(
                            OpenGlHelper.lightmapTexUnit,
                            (float) (light & 0xFFFF),
                            (float) ((light >>> 16) & 0xFFFF)
                    );
                    lastLight = light;
                    lightChanged = true;
                }
                int first = baseVert + CHUNK_DRAW_FIRST[d];
                int cnt = CHUNK_DRAW_COUNT[d];
                if (gl32Supported) {
                    drawIndexedBaseVertexSlices(first, cnt);
                } else {
                    int remaining = cnt;
                    int curVert = first;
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
            }
        } finally {
            if (clientEnabled) {
                disableClientPointers();
            }
            if (eboBound) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            GlStateCache.unbindVertexArray();
        }
        return lightChanged;
    }

    // ---- Pile matricielle CPU (compatible OpenGL column-major) ----

    public static void onPushMatrix() {
        if (stackTop + 1 >= MAX_STACK_DEPTH) {
            stackOverflowDepth++;
            return;
        }
        int src = stackTop * 16;
        boolean prevOrtho = STACK_IS_ORTHO[stackTop];
        stackTop++;
        System.arraycopy(STACK, src, STACK, stackTop * 16, 16);
        STACK_IS_ORTHO[stackTop] = prevOrtho;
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
        STACK_IS_ORTHO[stackTop] = true;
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
        STACK_IS_ORTHO[stackTop] = false;
    }

    public static void onTranslate(float x, float y, float z) {
        if ((x == 0.0F && y == 0.0F && z == 0.0F)
                || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            return;
        }
        int o = stackTop * 16;
        float[] st = STACK;
        st[o + 12] += st[o] * x + st[o + 4] * y + st[o + 8] * z;
        st[o + 13] += st[o + 1] * x + st[o + 5] * y + st[o + 9] * z;
        st[o + 14] += st[o + 2] * x + st[o + 6] * y + st[o + 10] * z;
        float r30 = st[o + 3];
        float r31 = st[o + 7];
        float r32 = st[o + 11];
        if (r30 != 0.0F || r31 != 0.0F || r32 != 0.0F) {
            st[o + 15] += r30 * x + r31 * y + r32 * z;
        }
    }

    public static void onScale(float x, float y, float z) {
        if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
            return;
        }
        int o = stackTop * 16;
        STACK[o] *= x;     STACK[o + 1] *= x;  STACK[o + 2] *= x;  STACK[o + 3] *= x;
        STACK[o + 4] *= y; STACK[o + 5] *= y;  STACK[o + 6] *= y;  STACK[o + 7] *= y;
        STACK[o + 8] *= z; STACK[o + 9] *= z;  STACK[o + 10] *= z; STACK[o + 11] *= z;
        if (Math.abs(x) != 1.0F || Math.abs(y) != 1.0F || Math.abs(z) != 1.0F) {
            STACK_IS_ORTHO[stackTop] = false;
        }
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
        float[] st = STACK;
        float a1 = st[o + 4], a2 = st[o + 8];
        st[o + 4] = a1 * c + a2 * s;
        st[o + 8] = a2 * c - a1 * s;
        float b1 = st[o + 5], b2 = st[o + 9];
        st[o + 5] = b1 * c + b2 * s;
        st[o + 9] = b2 * c - b1 * s;
        float c1 = st[o + 6], c2 = st[o + 10];
        st[o + 6] = c1 * c + c2 * s;
        st[o + 10] = c2 * c - c1 * s;
        float d1 = st[o + 7], d2 = st[o + 11];
        if (d1 != 0.0F || d2 != 0.0F) {
            st[o + 7] = d1 * c + d2 * s;
            st[o + 11] = d2 * c - d1 * s;
        }
    }

    public static void rotateRadiansY(float rad) {
        if (rad == 0.0F || !Float.isFinite(rad)) {
            return;
        }
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        int o = stackTop * 16;
        float[] st = STACK;
        float a0 = st[o], a2 = st[o + 8];
        st[o] = a0 * c - a2 * s;
        st[o + 8] = a0 * s + a2 * c;
        float b0 = st[o + 1], b2 = st[o + 9];
        st[o + 1] = b0 * c - b2 * s;
        st[o + 9] = b0 * s + b2 * c;
        float c0 = st[o + 2], c2 = st[o + 10];
        st[o + 2] = c0 * c - c2 * s;
        st[o + 10] = c0 * s + c2 * c;
        float d0 = st[o + 3], d2 = st[o + 11];
        if (d0 != 0.0F || d2 != 0.0F) {
            st[o + 3] = d0 * c - d2 * s;
            st[o + 11] = d0 * s + d2 * c;
        }
    }

    public static void rotateRadiansZ(float rad) {
        if (rad == 0.0F || !Float.isFinite(rad)) {
            return;
        }
        float c = (float) Math.cos(rad);
        float s = (float) Math.sin(rad);
        int o = stackTop * 16;
        float[] st = STACK;
        float a0 = st[o], a1 = st[o + 4];
        st[o] = a0 * c + a1 * s;
        st[o + 4] = a1 * c - a0 * s;
        float b0 = st[o + 1], b1 = st[o + 5];
        st[o + 1] = b0 * c + b1 * s;
        st[o + 5] = b1 * c - b0 * s;
        float c0 = st[o + 2], c1 = st[o + 6];
        st[o + 2] = c0 * c + c1 * s;
        st[o + 6] = c1 * c - c0 * s;
        float d0 = st[o + 3], d1 = st[o + 7];
        if (d0 != 0.0F || d1 != 0.0F) {
            st[o + 3] = d0 * c + d1 * s;
            st[o + 7] = d1 * c - d0 * s;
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

    private static void setIdentity(int o) {
        float[] st = STACK;
        st[o]      = 1.0F; st[o + 1]  = 0.0F; st[o + 2]  = 0.0F; st[o + 3]  = 0.0F;
        st[o + 4]  = 0.0F; st[o + 5]  = 1.0F; st[o + 6]  = 0.0F; st[o + 7]  = 0.0F;
        st[o + 8]  = 0.0F; st[o + 9]  = 0.0F; st[o + 10] = 1.0F; st[o + 11] = 0.0F;
        st[o + 12] = 0.0F; st[o + 13] = 0.0F; st[o + 14] = 0.0F; st[o + 15] = 1.0F;
    }

    // ---- Cache 2-way AABB & normales par ModelBox ----

    private static void clearBoxCache() {
        Arrays.fill(BOX_CACHE, null);
    }

    private static BoxCacheEntry getOrBuildBoxCache(ModelBox box, TexturedQuad[] quads) {
        int qLen = quads.length;
        if (qLen <= 0 || qLen > MAX_CACHED_QUADS_PER_BOX) {
            return null;
        }
        int h = System.identityHashCode(box);
        int s0 = ((h ^ (h >>> 9)) & BOX_CACHE_MASK) & ~1;
        BoxCacheEntry e0 = BOX_CACHE[s0];
        if (e0 != null && e0.key == box && e0.quads == quads) {
            return e0;
        }
        int s1 = s0 | 1;
        BoxCacheEntry e1 = BOX_CACHE[s1];
        if (e1 != null && e1.key == box && e1.quads == quads) {
            return e1;
        }
        BoxCacheEntry built = buildBoxCacheEntry(box, quads);
        if (e0 != null && e0.key != box) {
            BOX_CACHE[s1] = e0;
        }
        BOX_CACHE[s0] = built;
        return built;
    }

    private static BoxCacheEntry buildBoxCacheEntry(ModelBox box, TexturedQuad[] quads) {
        int qLen = quads.length;
        float[] normals = new float[qLen * 3];
        int invertMask = 0;

        boolean canBeAabb = (qLen == 6);
        float minX = Float.POSITIVE_INFINITY, minY = Float.POSITIVE_INFINITY, minZ = Float.POSITIVE_INFINITY;
        float maxX = Float.NEGATIVE_INFINITY, maxY = Float.NEGATIVE_INFINITY, maxZ = Float.NEGATIVE_INFINITY;

        for (int q = 0; q < qLen; q++) {
            TexturedQuad quad = quads[q];
            if (quad == null || quad.vertexPositions == null || quad.vertexPositions.length < 4) {
                canBeAabb = false;
                continue;
            }
            PositionTextureVertex pv0 = quad.vertexPositions[0];
            PositionTextureVertex pv1 = quad.vertexPositions[1];
            PositionTextureVertex pv2 = quad.vertexPositions[2];
            PositionTextureVertex pv3 = quad.vertexPositions[3];
            if (pv0 == null || pv1 == null || pv2 == null || pv3 == null) {
                canBeAabb = false;
                continue;
            }
            Vec3 v0 = pv0.vector3D;
            Vec3 v1 = pv1.vector3D;
            Vec3 v2 = pv2.vector3D;
            Vec3 v3 = pv3.vector3D;
            if (v0 == null || v1 == null || v2 == null || v3 == null) {
                canBeAabb = false;
                continue;
            }
            boolean inv = ((MixinTexturedQuadAccessor) quad).purefps$isInvertNormal();
            if (inv) {
                invertMask |= (1 << q);
            }
            computeNormalizedQuadNormal(v0, v1, v2, inv, normals, q * 3);
            if (canBeAabb) {
                for (int vi = 0; vi < 4; vi++) {
                    Vec3 vv = quad.vertexPositions[vi].vector3D;
                    float vx = (float) vv.xCoord;
                    float vy = (float) vv.yCoord;
                    float vz = (float) vv.zCoord;
                    if (!Float.isFinite(vx) || !Float.isFinite(vy) || !Float.isFinite(vz)) {
                        canBeAabb = false;
                        break;
                    }
                    if (vx < minX) minX = vx;
                    if (vx > maxX) maxX = vx;
                    if (vy < minY) minY = vy;
                    if (vy > maxY) maxY = vy;
                    if (vz < minZ) minZ = vz;
                    if (vz > maxZ) maxZ = vz;
                }
            }
        }

        if (canBeAabb) {
            float dx = maxX - minX;
            float dy = maxY - minY;
            float dz = maxZ - minZ;
            if (dx > AABB_EPS && dy > AABB_EPS && dz > AABB_EPS) {
                byte[] cornerIdx = new byte[24];
                float[] uvs = new float[48];
                byte[] faceAxis = new byte[6];
                boolean validAabb = true;
                for (int q = 0; q < 6 && validAabb; q++) {
                    float nx = normals[q * 3];
                    float ny = normals[q * 3 + 1];
                    float nz = normals[q * 3 + 2];
                    byte axis;
                    if (nx > 0.999F && Math.abs(ny) < AABB_EPS && Math.abs(nz) < AABB_EPS) {
                        axis = 0;
                    } else if (nx < -0.999F && Math.abs(ny) < AABB_EPS && Math.abs(nz) < AABB_EPS) {
                        axis = 1;
                    } else if (ny > 0.999F && Math.abs(nx) < AABB_EPS && Math.abs(nz) < AABB_EPS) {
                        axis = 2;
                    } else if (ny < -0.999F && Math.abs(nx) < AABB_EPS && Math.abs(nz) < AABB_EPS) {
                        axis = 3;
                    } else if (nz > 0.999F && Math.abs(nx) < AABB_EPS && Math.abs(ny) < AABB_EPS) {
                        axis = 4;
                    } else if (nz < -0.999F && Math.abs(nx) < AABB_EPS && Math.abs(ny) < AABB_EPS) {
                        axis = 5;
                    } else {
                        validAabb = false;
                        break;
                    }
                    faceAxis[q] = axis;
                    TexturedQuad quad = quads[q];
                    for (int vi = 0; vi < 4; vi++) {
                        PositionTextureVertex pv = quad.vertexPositions[vi];
                        Vec3 vv = pv.vector3D;
                        float vx = (float) vv.xCoord;
                        float vy = (float) vv.yCoord;
                        float vz = (float) vv.zCoord;
                        int cx;
                        if (Math.abs(vx - minX) <= AABB_EPS) {
                            cx = 0;
                        } else if (Math.abs(vx - maxX) <= AABB_EPS) {
                            cx = 1;
                        } else {
                            validAabb = false;
                            break;
                        }
                        int cy;
                        if (Math.abs(vy - minY) <= AABB_EPS) {
                            cy = 0;
                        } else if (Math.abs(vy - maxY) <= AABB_EPS) {
                            cy = 2;
                        } else {
                            validAabb = false;
                            break;
                        }
                        int cz;
                        if (Math.abs(vz - minZ) <= AABB_EPS) {
                            cz = 0;
                        } else if (Math.abs(vz - maxZ) <= AABB_EPS) {
                            cz = 4;
                        } else {
                            validAabb = false;
                            break;
                        }
                        int k = q * 4 + vi;
                        cornerIdx[k] = (byte) (cx | cy | cz);
                        uvs[k * 2] = pv.texturePositionX;
                        uvs[k * 2 + 1] = pv.texturePositionY;
                    }
                }
                if (validAabb) {
                    return new BoxCacheEntry(
                            box, quads, true,
                            minX, minY, minZ, dx, dy, dz,
                            cornerIdx, uvs, faceAxis,
                            normals, invertMask
                    );
                }
            }
        }
        return new BoxCacheEntry(
                box, quads, false,
                0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F,
                null, null, null,
                normals, invertMask
        );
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
        if (cubes == null) {
            return true;
        }
        int sz = cubes.size();
        if (sz == 0) {
            return true;
        }
        if (sz == 1) {
            ModelBox box = cubes.get(0);
            return box != null && box.getClass() == ModelBox.class;
        }
        for (int i = 0; i < sz; i++) {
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
        float s00 = scale, s10 = 0.0F, s20 = 0.0F;
        float s01 = 0.0F, s11 = scale, s21 = 0.0F;
        float s02 = 0.0F, s12 = 0.0F, s22 = scale;
        boolean orthoMatrix = false;
        boolean hasUniformScale = false;
        float uniformInvScale = 1.0F;
        if (applyMatrix) {
            int o = stackTop * 16;
            m00 = STACK[o];      m10 = STACK[o + 1];  m20 = STACK[o + 2];
            m01 = STACK[o + 4];  m11 = STACK[o + 5];  m21 = STACK[o + 6];
            m02 = STACK[o + 8];  m12 = STACK[o + 9];  m22 = STACK[o + 10];
            m03 = STACK[o + 12]; m13 = STACK[o + 13]; m23 = STACK[o + 14];

            s00 = m00 * scale; s10 = m10 * scale; s20 = m20 * scale;
            s01 = m01 * scale; s11 = m11 * scale; s21 = m21 * scale;
            s02 = m02 * scale; s12 = m12 * scale; s22 = m22 * scale;

            if (STACK_IS_ORTHO[stackTop]) {
                orthoMatrix = true;
            } else {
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
        }

        boolean axisNormalsReady = false;

        for (int c = 0, cCount = cubes.size(); c < cCount; c++) {
            ModelBox box = cubes.get(c);
            if (box == null) {
                continue;
            }
            TexturedQuad[] quads = ((MixinModelBoxAccessor) box).purefps$getQuadList();
            if (quads == null || quads.length == 0) {
                continue;
            }
            BoxCacheEntry entry = getOrBuildBoxCache(box, quads);

            // Fast-path AABB (×18 moins de maths : 8 coins en 18 muls + 30 adds, 6 normales axes depuis colonnes M)
            if (entry != null && entry.isAabb) {
                int invNowMask = 0;
                if (((MixinTexturedQuadAccessor) quads[0]).purefps$isInvertNormal()) invNowMask |= 1;
                if (((MixinTexturedQuadAccessor) quads[1]).purefps$isInvertNormal()) invNowMask |= 2;
                if (((MixinTexturedQuadAccessor) quads[2]).purefps$isInvertNormal()) invNowMask |= 4;
                if (((MixinTexturedQuadAccessor) quads[3]).purefps$isInvertNormal()) invNowMask |= 8;
                if (((MixinTexturedQuadAccessor) quads[4]).purefps$isInvertNormal()) invNowMask |= 16;
                if (((MixinTexturedQuadAccessor) quads[5]).purefps$isInvertNormal()) invNowMask |= 32;
                int flipBits = invNowMask ^ entry.invertMask;

                if (!axisNormalsReady) {
                    computeAxisNormalsForMatrix(
                            applyMatrix, orthoMatrix, hasUniformScale, uniformInvScale,
                            m00, m10, m20, m01, m11, m21, m02, m12, m22
                    );
                    axisNormalsReady = true;
                }

                int boxVerts = 6 * vertsPerQuad;
                if (queuedVerts + boxVerts > MAX_BATCH_VERTS) {
                    flush();
                }

                emitAabbBoxFast(
                        entry, flipBits, useIndexed, applyMatrix, scale,
                        s00, s10, s20, s01, s11, s21, s02, s12, s22, m03, m13, m23
                );
                continue;
            }

            float[] boxNormals = entry != null ? entry.normals : null;
            int invertMask = entry != null ? entry.invertMask : 0;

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
                        entry.invertMask = invertMask;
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
                    if (orthoMatrix && boxNormals != null) {
                        // Rotation/translation orthogonale pure + normale pré-normalisée -> longueur 1 exacte, 0 sqrt
                        nx = tnx;
                        ny = tny;
                        nz = tnz;
                    } else if (hasUniformScale && boxNormals != null) {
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

                if (applyMatrix) {
                    float vx0 = (float) v0.xCoord, vy0 = (float) v0.yCoord, vz0 = (float) v0.zCoord;
                    float vx1 = (float) v1.xCoord, vy1 = (float) v1.yCoord, vz1 = (float) v1.zCoord;
                    float vx2 = (float) v2.xCoord, vy2 = (float) v2.yCoord, vz2 = (float) v2.zCoord;
                    float vx3 = (float) v3.xCoord, vy3 = (float) v3.yCoord, vz3 = (float) v3.zCoord;
                    float wx0 = s00 * vx0 + s01 * vy0 + s02 * vz0 + m03;
                    float wy0 = s10 * vx0 + s11 * vy0 + s12 * vz0 + m13;
                    float wz0 = s20 * vx0 + s21 * vy0 + s22 * vz0 + m23;
                    float wx1 = s00 * vx1 + s01 * vy1 + s02 * vz1 + m03;
                    float wy1 = s10 * vx1 + s11 * vy1 + s12 * vz1 + m13;
                    float wz1 = s20 * vx1 + s21 * vy1 + s22 * vz1 + m23;
                    float wx2 = s00 * vx2 + s01 * vy2 + s02 * vz2 + m03;
                    float wy2 = s10 * vx2 + s11 * vy2 + s12 * vz2 + m13;
                    float wz2 = s20 * vx2 + s21 * vy2 + s22 * vz2 + m23;
                    float wx3 = s00 * vx3 + s01 * vy3 + s02 * vz3 + m03;
                    float wy3 = s10 * vx3 + s11 * vy3 + s12 * vz3 + m13;
                    float wz3 = s20 * vx3 + s21 * vy3 + s22 * vz3 + m23;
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
                    float lx0 = (float) v0.xCoord * scale, ly0 = (float) v0.yCoord * scale, lz0 = (float) v0.zCoord * scale;
                    float lx1 = (float) v1.xCoord * scale, ly1 = (float) v1.yCoord * scale, lz1 = (float) v1.zCoord * scale;
                    float lx2 = (float) v2.xCoord * scale, ly2 = (float) v2.yCoord * scale, lz2 = (float) v2.zCoord * scale;
                    float lx3 = (float) v3.xCoord * scale, ly3 = (float) v3.yCoord * scale, lz3 = (float) v3.zCoord * scale;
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

    private static void computeAxisNormalsForMatrix(
            boolean applyMatrix, boolean orthoMatrix, boolean hasUniformScale, float uniformInvScale,
            float m00, float m10, float m20,
            float m01, float m11, float m21,
            float m02, float m12, float m22
    ) {
        if (!applyMatrix) {
            AXIS_NX[0] = 1.0F;  AXIS_NY[0] = 0.0F;  AXIS_NZ[0] = 0.0F;
            AXIS_NX[1] = -1.0F; AXIS_NY[1] = 0.0F;  AXIS_NZ[1] = 0.0F;
            AXIS_NX[2] = 0.0F;  AXIS_NY[2] = 1.0F;  AXIS_NZ[2] = 0.0F;
            AXIS_NX[3] = 0.0F;  AXIS_NY[3] = -1.0F; AXIS_NZ[3] = 0.0F;
            AXIS_NX[4] = 0.0F;  AXIS_NY[4] = 0.0F;  AXIS_NZ[4] = 1.0F;
            AXIS_NX[5] = 0.0F;  AXIS_NY[5] = 0.0F;  AXIS_NZ[5] = -1.0F;
            return;
        }
        float x0, y0, z0, x1, y1, z1, x2, y2, z2;
        if (orthoMatrix) {
            x0 = m00; y0 = m10; z0 = m20;
            x1 = m01; y1 = m11; z1 = m21;
            x2 = m02; y2 = m12; z2 = m22;
        } else if (hasUniformScale) {
            x0 = m00 * uniformInvScale; y0 = m10 * uniformInvScale; z0 = m20 * uniformInvScale;
            x1 = m01 * uniformInvScale; y1 = m11 * uniformInvScale; z1 = m21 * uniformInvScale;
            x2 = m02 * uniformInvScale; y2 = m12 * uniformInvScale; z2 = m22 * uniformInvScale;
        } else {
            double l0 = (double) m00 * m00 + (double) m10 * m10 + (double) m20 * m20;
            if (Double.isFinite(l0) && l0 > 1e-12D) {
                float inv = (float) (1.0D / Math.sqrt(l0));
                x0 = m00 * inv; y0 = m10 * inv; z0 = m20 * inv;
            } else {
                x0 = 0.0F; y0 = Double.isFinite(l0) ? 0.0F : 1.0F; z0 = 0.0F;
            }
            double l1 = (double) m01 * m01 + (double) m11 * m11 + (double) m21 * m21;
            if (Double.isFinite(l1) && l1 > 1e-12D) {
                float inv = (float) (1.0D / Math.sqrt(l1));
                x1 = m01 * inv; y1 = m11 * inv; z1 = m21 * inv;
            } else {
                x1 = 0.0F; y1 = Double.isFinite(l1) ? 0.0F : 1.0F; z1 = 0.0F;
            }
            double l2 = (double) m02 * m02 + (double) m12 * m12 + (double) m22 * m22;
            if (Double.isFinite(l2) && l2 > 1e-12D) {
                float inv = (float) (1.0D / Math.sqrt(l2));
                x2 = m02 * inv; y2 = m12 * inv; z2 = m22 * inv;
            } else {
                x2 = 0.0F; y2 = Double.isFinite(l2) ? 0.0F : 1.0F; z2 = 0.0F;
            }
        }
        AXIS_NX[0] = x0;  AXIS_NY[0] = y0;  AXIS_NZ[0] = z0;
        AXIS_NX[1] = -x0; AXIS_NY[1] = -y0; AXIS_NZ[1] = -z0;
        AXIS_NX[2] = x1;  AXIS_NY[2] = y1;  AXIS_NZ[2] = z1;
        AXIS_NX[3] = -x1; AXIS_NY[3] = -y1; AXIS_NZ[3] = -z1;
        AXIS_NX[4] = x2;  AXIS_NY[4] = y2;  AXIS_NZ[4] = z2;
        AXIS_NX[5] = -x2; AXIS_NY[5] = -y2; AXIS_NZ[5] = -z2;
    }

    private static void emitAabbBoxFast(
            BoxCacheEntry entry, int flipBits, boolean useIndexed, boolean applyMatrix, float scale,
            float s00, float s10, float s20,
            float s01, float s11, float s21,
            float s02, float s12, float s22,
            float m03, float m13, float m23
    ) {
        float[] cx = CORNER_X;
        float[] cy = CORNER_Y;
        float[] cz = CORNER_Z;
        if (applyMatrix) {
            float x0 = entry.x0;
            float y0 = entry.y0;
            float z0 = entry.z0;
            float dx = entry.dx;
            float dy = entry.dy;
            float dz = entry.dz;
            float c0x = s00 * x0 + s01 * y0 + s02 * z0 + m03;
            float c0y = s10 * x0 + s11 * y0 + s12 * z0 + m13;
            float c0z = s20 * x0 + s21 * y0 + s22 * z0 + m23;
            float exx = s00 * dx, exy = s10 * dx, exz = s20 * dx;
            float eyx = s01 * dy, eyy = s11 * dy, eyz = s21 * dy;
            float ezx = s02 * dz, ezy = s12 * dz, ezz = s22 * dz;

            cx[0] = c0x;             cy[0] = c0y;             cz[0] = c0z;
            cx[1] = c0x + exx;       cy[1] = c0y + exy;       cz[1] = c0z + exz;
            float c2x = c0x + eyx,   c2y = c0y + eyy,         c2z = c0z + eyz;
            cx[2] = c2x;             cy[2] = c2y;             cz[2] = c2z;
            cx[3] = c2x + exx;       cy[3] = c2y + exy;       cz[3] = c2z + exz;
            float c4x = c0x + ezx,   c4y = c0y + ezy,         c4z = c0z + ezz;
            cx[4] = c4x;             cy[4] = c4y;             cz[4] = c4z;
            cx[5] = c4x + exx;       cy[5] = c4y + exy;       cz[5] = c4z + exz;
            float c6x = c4x + eyx,   c6y = c4y + eyy,         c6z = c4z + eyz;
            cx[6] = c6x;             cy[6] = c6y;             cz[6] = c6z;
            cx[7] = c6x + exx;       cy[7] = c6y + exy;       cz[7] = c6z + exz;
        } else {
            float x0 = entry.x0 * scale;
            float y0 = entry.y0 * scale;
            float z0 = entry.z0 * scale;
            float x1 = x0 + entry.dx * scale;
            float y1 = y0 + entry.dy * scale;
            float z1 = z0 + entry.dz * scale;
            cx[0] = x0; cy[0] = y0; cz[0] = z0;
            cx[1] = x1; cy[1] = y0; cz[1] = z0;
            cx[2] = x0; cy[2] = y1; cz[2] = z0;
            cx[3] = x1; cy[3] = y1; cz[3] = z0;
            cx[4] = x0; cy[4] = y0; cz[4] = z1;
            cx[5] = x1; cy[5] = y0; cz[5] = z1;
            cx[6] = x0; cy[6] = y1; cz[6] = z1;
            cx[7] = x1; cy[7] = y1; cz[7] = z1;
        }

        int off = writeByteOffset;
        ByteBuffer b = CPU_BUF;
        int totalBytes = useIndexed ? (6 * INDEXED_QUAD_BYTES) : (6 * ARRAY_QUAD_BYTES);
        if (off < 0 || off + totalBytes > b.capacity()) {
            return;
        }
        if (off + totalBytes > b.limit()) {
            b.clear();
        }

        byte[] cIdx = entry.cornerIdx;
        float[] uvs = entry.uvs;
        byte[] fAxis = entry.faceAxis;
        float[] anx = AXIS_NX;
        float[] any = AXIS_NY;
        float[] anz = AXIS_NZ;

        if (useIndexed) {
            for (int q = 0; q < 6; q++) {
                int ax = fAxis[q];
                if (((flipBits >>> q) & 1) != 0) {
                    ax ^= 1;
                }
                float nx = anx[ax];
                float ny = any[ax];
                float nz = anz[ax];
                int k = q << 2;
                int uvOff = k << 1;
                int i0 = cIdx[k];
                int i1 = cIdx[k + 1];
                int i2 = cIdx[k + 2];
                int i3 = cIdx[k + 3];
                putVert(b, off,      cx[i0], cy[i0], cz[i0], uvs[uvOff],     uvs[uvOff + 1], nx, ny, nz);
                putVert(b, off + 32, cx[i1], cy[i1], cz[i1], uvs[uvOff + 2], uvs[uvOff + 3], nx, ny, nz);
                putVert(b, off + 64, cx[i2], cy[i2], cz[i2], uvs[uvOff + 4], uvs[uvOff + 5], nx, ny, nz);
                putVert(b, off + 96, cx[i3], cy[i3], cz[i3], uvs[uvOff + 6], uvs[uvOff + 7], nx, ny, nz);
                off += INDEXED_QUAD_BYTES;
            }
            writeByteOffset = off;
            queuedVerts += 24;
        } else {
            for (int q = 0; q < 6; q++) {
                int ax = fAxis[q];
                if (((flipBits >>> q) & 1) != 0) {
                    ax ^= 1;
                }
                float nx = anx[ax];
                float ny = any[ax];
                float nz = anz[ax];
                int k = q << 2;
                int uvOff = k << 1;
                int i0 = cIdx[k];
                int i1 = cIdx[k + 1];
                int i2 = cIdx[k + 2];
                int i3 = cIdx[k + 3];
                float u0 = uvs[uvOff],     v0 = uvs[uvOff + 1];
                float u1 = uvs[uvOff + 2], v1 = uvs[uvOff + 3];
                float u2 = uvs[uvOff + 4], v2 = uvs[uvOff + 5];
                float u3 = uvs[uvOff + 6], v3 = uvs[uvOff + 7];
                putVert(b, off,       cx[i0], cy[i0], cz[i0], u0, v0, nx, ny, nz);
                putVert(b, off + 32,  cx[i1], cy[i1], cz[i1], u1, v1, nx, ny, nz);
                putVert(b, off + 64,  cx[i2], cy[i2], cz[i2], u2, v2, nx, ny, nz);
                putVert(b, off + 96,  cx[i2], cy[i2], cz[i2], u2, v2, nx, ny, nz);
                putVert(b, off + 128, cx[i3], cy[i3], cz[i3], u3, v3, nx, ny, nz);
                putVert(b, off + 160, cx[i0], cy[i0], cz[i0], u0, v0, nx, ny, nz);
                off += ARRAY_QUAD_BYTES;
            }
            writeByteOffset = off;
            queuedVerts += 36;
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
                if (vaoEboId > 0 && count <= MAX_BATCH_VERTS) {
                    eboId = vaoEboId;
                } else {
                    // Prépare l'EBO hors VAO pour éviter toute pollution d'un VAO actif
                    int eboCap = Math.min(Math.max(count, MAX_BATCH_VERTS), QuadIndexBuffer.MAX_USHORT_VERTICES);
                    eboId = QuadIndexBuffer.ensureIndexBufferReady(eboCap);
                    if (eboId <= 0) {
                        indexedSupported = false;
                        return;
                    }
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
        endSliceDrawPass();
        clearPoseCache();
        clearTexIdentityCache();
        deferredVertsBuf = null;
        lastPoseCacheWorld = null;
        texCacheReloadGen = Integer.MIN_VALUE;
        GlStateCache.onVaoDeleted(ringVaoId);
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        vaoIndexed = false;
        RING.destroy();
        clearBoxCache();
        Arrays.fill(MODEL_CLASS_KEYS, null);
        Arrays.fill(MODEL_CLASS_VALS, (byte) 0);
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        gl32Supported = false;
        indexedSupported = false;
        glFailed = false;
        try {
            ParticleBatcher.cleanup();
        } catch (Throwable ignored) {
        }
    }
}
