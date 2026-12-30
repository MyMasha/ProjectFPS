package dev.purefps.mixin;

import dev.purefps.client.ZoomController;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ChunkRegionManager;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.EntityShadowBatcher;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.FastScoreboardRenderer;
import dev.purefps.core.FastVisGraphBFS;
import dev.purefps.core.FrameCost;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.MenuUnloadManager;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.core.SkyColorCache;
import dev.purefps.core.SmartAnimations;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.core.TerrainShaderProgram;
import dev.purefps.core.TntTimerRenderer;
import dev.purefps.core.TranslucentBatch;
import dev.purefps.core.WorldLookupCaches;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.ChunkRenderContainer;
import net.minecraft.client.renderer.DestroyBlockProgress;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.client.shader.ShaderGroup;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBanner;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.tileentity.TileEntityEnchantmentTable;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityEnderChest;
import net.minecraft.tileentity.TileEntityMobSpawner;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;
import net.minecraft.util.Vector3d;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.lwjgl.util.vector.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sun.misc.Unsafe;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Optimisation haute-fréquence de RenderGlobal :
 * 1. setupTerrain : BFS zéro-allocation avec pool d'instances ContainerLocalRenderInformation,
 *    bitmasks 6 bits, tableau visitedStamp par index plat ViewFrustum, file int[] sans boxing,
 *    double-buffer LinkedHashSet<RenderChunk> et lookup direct sans BlockPos.
 * 2. renderEntities : collecte pass-1 réutilisable (early-out O(1) en pass 1 si vide),
 *    boucles indexées + MixinClassInheritanceMultiMapAccessor, EntityShadowBatcher,
 *    FastNametagRenderer et TntTimerRenderer intégrés, saut de damagedBlocks vide.
 * 3. Cache de getVisibleFacings(BlockPos) (non muté par setupTerrain !) + court-circuit renderBlockLayer
 *    + garde single-quad (vCount > 4) sur updateTransparencyLater.
 */
@Mixin(RenderGlobal.class)
public class MixinRenderGlobal {

    @Unique
    private static final ArrayList<Object> PUREFPS_RENDER_INFOS = new ArrayList<Object>(2048);

    @Unique
    private static final EnumSet<EnumFacing> PUREFPS_ALL_FACINGS = EnumSet.allOf(EnumFacing.class);

    @Unique
    private static final long[] PUREFPS_VIS_OPAQUE_BITS = new long[64];

    // Paramètres du frustum conservateur dilaté en mouvement/rotation rapide (sur-ensemble strict -> zéro pop-in)
    @Unique
    private static final float PUREFPS_BFS_PAD_ANGLE_RAD = (float) Math.toRadians(2.5D);
    @Unique
    private static final float PUREFPS_BFS_PAD_COS = (float) Math.cos(PUREFPS_BFS_PAD_ANGLE_RAD);
    @Unique
    private static final float PUREFPS_BFS_PAD_SIN = (float) Math.sin(PUREFPS_BFS_PAD_ANGLE_RAD);
    @Unique
    private static final float PUREFPS_BFS_PAD_BLOCKS = 1.5F;
    @Unique
    private static final float PUREFPS_BFS_PAD_FAR_BLOCKS = 16.0F;
    @Unique
    private static final float PUREFPS_BFS_SKIP_MAX_ANGLE_DEG = 1.2F;
    @Unique
    private static final double PUREFPS_BFS_SKIP_MAX_MOVE_SQ = 0.25D;
    @Unique
    private static final long PUREFPS_BFS_SKIP_MAX_AGE_NS = 8_000_000L;

    @Unique
    private static final String[] PUREFPS_LAYER_SECTION_NAMES = new String[] {
            "render_SOLID", "render_CUTOUT_MIPPED", "render_CUTOUT", "render_TRANSLUCENT"
    };

    @Unique
    private static final long PUREFPS_ALL_VIS_MASK64 = 0xFFFFFFFFFL; // 36 bits (6x6 directions ouvertes)

    @Unique
    private static final EnumFacing[] PUREFPS_OPPOSITE_FACINGS = buildOppositeFacings();
    @Unique
    private static final int[] PUREFPS_OPPOSITE_ORD = buildOppositeOrds();
    @Unique
    private static final int[] PUREFPS_OPPOSITE_BITS = buildOppositeBits();
    @Unique
    private static final byte[] PUREFPS_OPPOSITE_MASK_LUT = buildOppositeMaskLut();
    @Unique
    private static final int[] PUREFPS_STEP_X = buildSteps(0);
    @Unique
    private static final int[] PUREFPS_STEP_Y = buildSteps(1);
    @Unique
    private static final int[] PUREFPS_STEP_Z = buildSteps(2);
    @Unique
    private static final int[] PUREFPS_OFFSET_X16 = buildOffsets16(0);
    @Unique
    private static final int[] PUREFPS_OFFSET_Y16 = buildOffsets16(1);
    @Unique
    private static final int[] PUREFPS_OFFSET_Z16 = buildOffsets16(2);

    @Unique
    private static boolean purefps$infoReflectInit = false;
    @Unique
    private static Unsafe purefps$unsafe = null;
    @Unique
    private static Constructor<?> purefps$infoCtor = null;
    @Unique
    private static boolean purefps$infoCtorFiveArgs = false;
    @Unique
    private static Field purefps$infoChunkField = null;
    @Unique
    private static Field purefps$infoFacingField = null;
    @Unique
    private static Field purefps$infoCounterField = null;
    @Unique
    private static long purefps$infoChunkOffset = -1L;
    @Unique
    private static long purefps$infoFacingOffset = -1L;
    @Unique
    private static long purefps$infoCounterOffset = -1L;

    // Accès 1-fois aux champs Frustum pour le culling hiérarchique 3-états par colonne (OUTSIDE/INTERSECT/INSIDE)
    @Unique
    private static boolean purefps$frustumReflectInit = false;
    @Unique
    private static Field purefps$frustumHelperField = null;
    @Unique
    private static Field purefps$frustumXField = null;
    @Unique
    private static Field purefps$frustumYField = null;
    @Unique
    private static Field purefps$frustumZField = null;
    @Unique
    private static long purefps$frustumHelperOffset = -1L;
    @Unique
    private static long purefps$frustumXOffset = -1L;
    @Unique
    private static long purefps$frustumYOffset = -1L;
    @Unique
    private static long purefps$frustumZOffset = -1L;

    // Garde 1-par-frame des ListenerList Forge RenderLivingEvent (évite 400-800 lookups/frame sur les ArmorStands)
    @Unique
    private static int purefps$forgeBusId = -2;
    @Unique
    private static ListenerList purefps$forgeLivingPreList = null;
    @Unique
    private static ListenerList purefps$forgeLivingPostList = null;
    @Unique
    private static ListenerList purefps$forgeSpecialsPreList = null;
    @Unique
    private static ListenerList purefps$forgeSpecialsPostList = null;

    @Unique
    private static EnumFacing[] buildOppositeFacings() {
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        EnumFacing[] out = new EnumFacing[6];
        for (int i = 0; i < 6; i++) {
            out[i] = facings[i].getOpposite();
        }
        return out;
    }

    @Unique
    private static int[] buildOppositeOrds() {
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) {
            out[i] = facings[i].getOpposite().ordinal();
        }
        return out;
    }

    @Unique
    private static int[] buildOppositeBits() {
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) {
            out[i] = 1 << facings[i].getOpposite().ordinal();
        }
        return out;
    }

    @Unique
    private static byte[] buildOppositeMaskLut() {
        int[] oppBits = buildOppositeBits();
        byte[] lut = new byte[64];
        for (int mask = 0; mask < 64; mask++) {
            int blocked = 0;
            for (int f = 0; f < 6; f++) {
                if ((mask & oppBits[f]) != 0) {
                    blocked |= (1 << f);
                }
            }
            lut[mask] = (byte) blocked;
        }
        return lut;
    }

    @Unique
    private static int[] buildSteps(int axis) {
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) {
            EnumFacing f = facings[i];
            out[i] = axis == 0 ? f.getFrontOffsetX() : (axis == 1 ? f.getFrontOffsetY() : f.getFrontOffsetZ());
        }
        return out;
    }

    @Unique
    private static int[] buildOffsets16(int axis) {
        int[] steps = buildSteps(axis);
        for (int i = 0; i < 6; i++) {
            steps[i] <<= 4;
        }
        return steps;
    }

    @Unique
    private static void purefps$initRenderInfoReflection() {
        if (purefps$infoReflectInit) {
            return;
        }
        purefps$infoReflectInit = true;
        Unsafe unsafe = null;
        try {
            Field uf = Unsafe.class.getDeclaredField("theUnsafe");
            uf.setAccessible(true);
            unsafe = (Unsafe) uf.get(null);
        } catch (Throwable ignored) {
            unsafe = null;
        }
        purefps$unsafe = unsafe;

        try {
            Class<?> infoClass = Class.forName("net.minecraft.client.renderer.RenderGlobal$ContainerLocalRenderInformation");
            for (Constructor<?> c : infoClass.getDeclaredConstructors()) {
                Class<?>[] params = c.getParameterTypes();
                if (params.length == 4
                        && params[0] == RenderGlobal.class
                        && params[1] == RenderChunk.class
                        && params[2] == EnumFacing.class
                        && params[3] == int.class) {
                    c.setAccessible(true);
                    purefps$infoCtor = c;
                    purefps$infoCtorFiveArgs = false;
                    break;
                }
                if (params.length == 5
                        && params[0] == RenderGlobal.class
                        && params[1] == RenderChunk.class
                        && params[2] == EnumFacing.class
                        && params[3] == int.class) {
                    c.setAccessible(true);
                    purefps$infoCtor = c;
                    purefps$infoCtorFiveArgs = true;
                }
            }
            for (Field f : infoClass.getDeclaredFields()) {
                Class<?> type = f.getType();
                if (type == RenderChunk.class && purefps$infoChunkField == null) {
                    f.setAccessible(true);
                    purefps$infoChunkField = f;
                } else if (type == EnumFacing.class && purefps$infoFacingField == null) {
                    f.setAccessible(true);
                    purefps$infoFacingField = f;
                } else if (type == int.class && purefps$infoCounterField == null) {
                    f.setAccessible(true);
                    purefps$infoCounterField = f;
                }
            }
            if (unsafe != null && purefps$infoChunkField != null && purefps$infoFacingField != null && purefps$infoCounterField != null) {
                purefps$infoChunkOffset = unsafe.objectFieldOffset(purefps$infoChunkField);
                purefps$infoFacingOffset = unsafe.objectFieldOffset(purefps$infoFacingField);
                purefps$infoCounterOffset = unsafe.objectFieldOffset(purefps$infoCounterField);
            }
        } catch (Throwable ignored) {
            // Repli sûr si la classe interne change
        }
    }

    @Unique
    private static void purefps$initFrustumReflection() {
        if (purefps$frustumReflectInit) {
            return;
        }
        purefps$frustumReflectInit = true;
        if (!purefps$infoReflectInit) {
            purefps$initRenderInfoReflection();
        }
        try {
            Field[] fields = Frustum.class.getDeclaredFields();
            Field[] doubleFields = new Field[4];
            int doubleCount = 0;
            for (Field f : fields) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) {
                    continue;
                }
                Class<?> type = f.getType();
                if (type == ClippingHelper.class && purefps$frustumHelperField == null) {
                    f.setAccessible(true);
                    purefps$frustumHelperField = f;
                } else if (type == double.class) {
                    String name = f.getName();
                    if ("xPosition".equals(name) || "field_78550_b".equals(name) || "b".equals(name)) {
                        f.setAccessible(true);
                        purefps$frustumXField = f;
                    } else if ("yPosition".equals(name) || "field_78551_c".equals(name) || "c".equals(name)) {
                        f.setAccessible(true);
                        purefps$frustumYField = f;
                    } else if ("zPosition".equals(name) || "field_78549_d".equals(name) || "d".equals(name)) {
                        f.setAccessible(true);
                        purefps$frustumZField = f;
                    }
                    if (doubleCount < doubleFields.length) {
                        doubleFields[doubleCount] = f;
                    }
                    doubleCount++;
                }
            }
            if ((purefps$frustumXField == null || purefps$frustumYField == null || purefps$frustumZField == null)
                    && doubleCount == 3) {
                doubleFields[0].setAccessible(true);
                doubleFields[1].setAccessible(true);
                doubleFields[2].setAccessible(true);
                purefps$frustumXField = doubleFields[0];
                purefps$frustumYField = doubleFields[1];
                purefps$frustumZField = doubleFields[2];
            }
            Unsafe unsafe = purefps$unsafe;
            if (unsafe != null
                    && purefps$frustumHelperField != null
                    && purefps$frustumXField != null
                    && purefps$frustumYField != null
                    && purefps$frustumZField != null) {
                purefps$frustumHelperOffset = unsafe.objectFieldOffset(purefps$frustumHelperField);
                purefps$frustumXOffset = unsafe.objectFieldOffset(purefps$frustumXField);
                purefps$frustumYOffset = unsafe.objectFieldOffset(purefps$frustumYField);
                purefps$frustumZOffset = unsafe.objectFieldOffset(purefps$frustumZField);
            }
        } catch (Throwable ignored) {
            purefps$frustumHelperField = null;
            purefps$frustumHelperOffset = -1L;
        }
    }

    @Unique
    private static void purefps$storePlaneWithOptionalDilation(
            float[] out, int off, float[] src,
            float fwdX, float fwdY, float fwdZ,
            boolean dilate
    ) {
        float nx = src[0];
        float ny = src[1];
        float nz = src[2];
        float nw = src[3];
        if (dilate) {
            float lenSq = nx * nx + ny * ny + nz * nz;
            if (lenSq > 1.0E-8F) {
                if (Math.abs(lenSq - 1.0F) > 1.0E-3F) {
                    float invLen = 1.0F / (float) Math.sqrt(lenSq);
                    nx *= invLen;
                    ny *= invLen;
                    nz *= invLen;
                    nw *= invLen;
                }
                float dotF = nx * fwdX + ny * fwdY + nz * fwdZ;
                // Dilate uniquement les 4 plans latéraux (L/R/T/B : 0.15 < F·N < 0.995) ;
                // le plan Far (dotF <= -0.9) reçoit +16 blocs pour couvrir le balayage des coins à RD=16.
                if (dotF > 0.15F && dotF < 0.995F) {
                    float tx = fwdX - dotF * nx;
                    float ty = fwdY - dotF * ny;
                    float tz = fwdZ - dotF * nz;
                    float tLenSq = tx * tx + ty * ty + tz * tz;
                    if (tLenSq > 1.0E-6F) {
                        float invT = 1.0F / (float) Math.sqrt(tLenSq);
                        nx = nx * PUREFPS_BFS_PAD_COS + tx * invT * PUREFPS_BFS_PAD_SIN;
                        ny = ny * PUREFPS_BFS_PAD_COS + ty * invT * PUREFPS_BFS_PAD_SIN;
                        nz = nz * PUREFPS_BFS_PAD_COS + tz * invT * PUREFPS_BFS_PAD_SIN;
                    }
                    nw += PUREFPS_BFS_PAD_BLOCKS;
                } else if (dotF <= -0.9F) {
                    nw += PUREFPS_BFS_PAD_FAR_BLOCKS;
                } else {
                    nw += PUREFPS_BFS_PAD_BLOCKS;
                }
            }
        }
        out[off] = nx;
        out[off + 1] = ny;
        out[off + 2] = nz;
        out[off + 3] = nw;
    }

    /**
     * Classifie un AABB relatif à l'origine du frustum en 3 états exacts :
     * 0 = OUTSIDE (rejet complet), 1 = INTERSECT (à tester par sous-chunk), 2 = INSIDE (acceptation totale).
     */
    @Unique
    private static int purefps$classifyBox3State(
            float[] p,
            float x1, float y1, float z1,
            float x2, float y2, float z2
    ) {
        boolean allInside = true;
        for (int off = 0; off < 24; off += 4) {
            float nx = p[off];
            float ny = p[off + 1];
            float nz = p[off + 2];
            float nw = p[off + 3];
            float px = nx >= 0.0F ? x2 : x1;
            float py = ny >= 0.0F ? y2 : y1;
            float pz = nz >= 0.0F ? z2 : z1;
            if (nx * px + ny * py + nz * pz + nw <= 0.0F) {
                return 0;
            }
            if (allInside) {
                float qx = nx >= 0.0F ? x1 : x2;
                float qy = ny >= 0.0F ? y1 : y2;
                float qz = nz >= 0.0F ? z1 : z2;
                if (nx * qx + ny * qy + nz * qz + nw <= 0.0F) {
                    allInside = false;
                }
            }
        }
        return allInside ? 2 : 1;
    }

    @Unique
    private static boolean purefps$isBoxInPlanes(
            float[] p,
            float x1, float y1, float z1,
            float x2, float y2, float z2
    ) {
        for (int off = 0; off < 24; off += 4) {
            float nx = p[off];
            float ny = p[off + 1];
            float nz = p[off + 2];
            if (nx * (nx >= 0.0F ? x2 : x1) + ny * (ny >= 0.0F ? y2 : y1) + nz * (nz >= 0.0F ? z2 : z1) + p[off + 3] <= 0.0F) {
                return false;
            }
        }
        return true;
    }

    @Unique
    private static int purefps$resolveForgeBusId() {
        int id = purefps$forgeBusId;
        if (id != -2) {
            return id;
        }
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Throwable ignored) {
            id = -1;
        }
        purefps$forgeBusId = id;
        return id;
    }

    @Unique
    private static boolean purefps$hasForgeRenderLivingOrSpecialsListeners() {
        int busId = purefps$resolveForgeBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList lPre = purefps$forgeLivingPreList;
            if (lPre == null) {
                lPre = new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$forgeLivingPreList = lPre;
            }
            if (lPre.getListeners(busId).length > 0) return true;

            ListenerList lPost = purefps$forgeLivingPostList;
            if (lPost == null) {
                lPost = new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$forgeLivingPostList = lPost;
            }
            if (lPost.getListeners(busId).length > 0) return true;

            ListenerList sPre = purefps$forgeSpecialsPreList;
            if (sPre == null) {
                sPre = new RenderLivingEvent.Specials.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$forgeSpecialsPreList = sPre;
            }
            if (sPre.getListeners(busId).length > 0) return true;

            ListenerList sPost = purefps$forgeSpecialsPostList;
            if (sPost == null) {
                sPost = new RenderLivingEvent.Specials.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$forgeSpecialsPostList = sPost;
            }
            return sPost.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Shadow
    @Final
    private Minecraft mc;

    @Shadow
    @Final
    private RenderManager renderManager;

    @Shadow
    private WorldClient theWorld;

    @Shadow
    private ViewFrustum viewFrustum;

    @Shadow
    private Set<RenderChunk> chunksToUpdate;

    @Shadow
    private List<?> renderInfos;

    @Shadow
    @Final
    private Set<TileEntity> setTileEntities;

    @Shadow
    @Final
    private Map<Integer, DestroyBlockProgress> damagedBlocks;

    @Shadow
    private Framebuffer entityOutlineFramebuffer;

    @Shadow
    private ShaderGroup entityOutlineShader;

    @Shadow
    private ChunkRenderContainer renderContainer;

    @Shadow
    private ChunkRenderDispatcher renderDispatcher;

    @Shadow
    private double frustumUpdatePosX;

    @Shadow
    private double frustumUpdatePosY;

    @Shadow
    private double frustumUpdatePosZ;

    @Shadow
    private int frustumUpdatePosChunkX;

    @Shadow
    private int frustumUpdatePosChunkY;

    @Shadow
    private int frustumUpdatePosChunkZ;

    @Shadow
    private double lastViewEntityX;

    @Shadow
    private double lastViewEntityY;

    @Shadow
    private double lastViewEntityZ;

    @Shadow
    private double lastViewEntityPitch;

    @Shadow
    private double lastViewEntityYaw;

    @Shadow
    private int renderDistanceChunks;

    @Shadow
    private int renderEntitiesStartupCounter;

    @Shadow
    private int countEntitiesTotal;

    @Shadow
    private int countEntitiesRendered;

    @Shadow
    private int countEntitiesHidden;

    @Shadow
    private boolean debugFixTerrainFrustum;

    @Shadow
    private ClippingHelper debugFixedClippingHelper;

    @Shadow
    @Final
    private Vector3d debugTerrainFrustumPosition;

    @Shadow
    private double prevRenderSortX;

    @Shadow
    private double prevRenderSortY;

    @Shadow
    private double prevRenderSortZ;

    @Shadow
    private boolean displayListEntitiesDirty;

    @Shadow
    protected boolean isRenderEntityOutlines() {
        return false;
    }

    @Shadow
    private void fixTerrainFrustum(double x, double y, double z) {
    }

    @Shadow
    protected Vector3f getViewVector(Entity entityIn, double partialTicks) {
        return null;
    }

    @Shadow
    private void preRenderDamagedBlocks() {
    }

    @Shadow
    private void postRenderDamagedBlocks() {
    }

    @Shadow
    public void loadRenderers() {
    }

    @Unique
    private float purefps$settledYaw = Float.NaN;

    @Unique
    private float purefps$settledPitch = 0.0F;

    @Unique
    private int purefps$lastEyeX = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastEyeY = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastEyeZ = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastEyeSectionY = Integer.MIN_VALUE;

    @Unique
    private boolean purefps$lastFreelookActive = false;

    @Unique
    private float purefps$lastFreelookYaw = Float.NaN;

    @Unique
    private float purefps$lastFreelookPitch = Float.NaN;

    @Unique
    private boolean purefps$lastSnaplookActive = false;

    @Unique
    private int purefps$lastThirdPersonView = -1;

    @Unique
    private float purefps$lastFovSetting = Float.NaN;

    @Unique
    private float purefps$lastZoomMult = 1.0F;

    @Unique
    private boolean purefps$lastUsingItem = false;

    @Unique
    private int purefps$visCacheX = Integer.MIN_VALUE;

    @Unique
    private int purefps$visCacheY = Integer.MIN_VALUE;

    @Unique
    private int purefps$visCacheZ = Integer.MIN_VALUE;

    @Unique
    private int purefps$visCacheRev = Integer.MIN_VALUE;

    @Unique
    private Set<EnumFacing> purefps$visCacheResult = null;

    // Pool BFS zéro-allocation
    @Unique
    private Object[] purefps$infoPool = new Object[0];
    @Unique
    private RenderChunk[] purefps$poolChunks = new RenderChunk[0];
    @Unique
    private byte[] purefps$poolFacingOrd = new byte[0];
    @Unique
    private byte[] purefps$poolFacingMask = new byte[0];
    @Unique
    private int[] purefps$poolCounter = new int[0];
    @Unique
    private int[] purefps$poolCx = new int[0];
    @Unique
    private int[] purefps$poolCy = new int[0];
    @Unique
    private int[] purefps$poolCz = new int[0];
    @Unique
    private int[] purefps$poolX = new int[0];
    @Unique
    private int[] purefps$poolY = new int[0];
    @Unique
    private int[] purefps$poolZ = new int[0];
    @Unique
    private int[] purefps$poolFlat = new int[0];
    @Unique
    private int[] purefps$bfsQueue = new int[0];
    @Unique
    private int[] purefps$visitedStamp = new int[0];
    @Unique
    private int purefps$currentStamp = 0;
    @Unique
    private int purefps$poolHighWater = 0;

    // Cache par slot ViewFrustum : visMask64 (36 bits 6x6 faces) + layerMask (4 couches + bit TE)
    @Unique
    private CompiledChunk[] purefps$slotCompiledRef = new CompiledChunk[0];
    @Unique
    private long[] purefps$slotVisMask64 = new long[0];
    @Unique
    private byte[] purefps$slotLayerMask = new byte[0];

    // Double-buffer pour chunksToUpdate (supprime Sets.newLinkedHashSet() par frame)
    @Unique
    private final LinkedHashSet<RenderChunk> purefps$chunksToUpdateA = new LinkedHashSet<RenderChunk>(256);
    @Unique
    private final LinkedHashSet<RenderChunk> purefps$chunksToUpdateB = new LinkedHashSet<RenderChunk>(256);

    // Stamp plat O(1) des RenderChunks effectivement présents dans renderInfos (pour renderEntities pass 0)
    @Unique
    private int[] purefps$renderedStamp = new int[0];
    @Unique
    private int purefps$renderedCurrentStamp = 0;
    @Unique
    private int purefps$renderedCxCount = 0;
    @Unique
    private int purefps$renderedCyCount = 16;
    @Unique
    private int purefps$renderedCzCount = 0;
    @Unique
    private int purefps$renderedInfoSize = -1;
    @Unique
    private List<?> purefps$renderedSourceRef = null;

    // Pré-partitionnement réutilisable des 4 EnumWorldBlockLayer + sections portant des TE rempli en 1 passage
    @Unique
    private final ArrayList<RenderChunk> purefps$layerSolid = new ArrayList<RenderChunk>(2048);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerCutoutMipped = new ArrayList<RenderChunk>(512);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerCutout = new ArrayList<RenderChunk>(512);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerTranslucent = new ArrayList<RenderChunk>(512);
    @Unique
    private final ArrayList<RenderChunk> purefps$chunksWithTileEntities = new ArrayList<RenderChunk>(128);
    @Unique
    private volatile boolean purefps$hasGlobalTileEntities = true;
    @Unique
    private boolean purefps$layerListsDirty = true;
    @Unique
    private int purefps$layerListsInfoSize = -1;
    @Unique
    private List<?> purefps$layerListsSourceRef = null;

    // Listes pass-1 réutilisables pour renderEntities
    @Unique
    private final ArrayList<Entity> purefps$pass1Entities = new ArrayList<Entity>(32);
    @Unique
    private final ArrayList<TileEntity> purefps$pass1TileEntities = new ArrayList<TileEntity>(16);
    @Unique
    private boolean purefps$hasPass1Weather = false;

    // Court-circuit setupTerrain() lorsque la caméra est immobile et qu'aucun chunk visible n'est dirty
    @Unique
    private boolean purefps$anyChunkDirtySinceLastScan = true;
    @Unique
    private int purefps$lastScanTerrainRev = Integer.MIN_VALUE;
    @Unique
    private int purefps$cleanScanSkipCounter = 0;

    // Ancrage parallaxe lointain pour le re-tri TRANSLUCENT (> 48 blocs, seuil 6.0 blocs, curseur round-robin)
    @Unique
    private double purefps$farRenderSortX = Double.NaN;
    @Unique
    private double purefps$farRenderSortY = Double.NaN;
    @Unique
    private double purefps$farRenderSortZ = Double.NaN;
    @Unique
    private int purefps$farSortCursor = 0;

    // Révision monotone des listes de couches opaques pour le cache O(12 arènes) de ChunkRegionManager
    @Unique
    private int purefps$layerListsRevision = 0;

    // Culling frustum hiérarchique 3-états par colonne 16x256x16 + état du frustum conservateur en mouvement
    @Unique
    private final float[] purefps$bfsPlanes = new float[24];
    @Unique
    private int[] purefps$colFrustumStamp = new int[0];
    @Unique
    private byte[] purefps$colFrustumState = new byte[0];
    @Unique
    private int[] purefps$colFrustumX = new int[0];
    @Unique
    private int[] purefps$colFrustumZ = new int[0];
    @Unique
    private int purefps$colCurrentStamp = 0;
    @Unique
    private boolean purefps$lastBfsPadded = false;
    @Unique
    private double purefps$bfsAnchorX = Double.NaN;
    @Unique
    private double purefps$bfsAnchorY = Double.NaN;
    @Unique
    private double purefps$bfsAnchorZ = Double.NaN;
    @Unique
    private float purefps$bfsAnchorYaw = Float.NaN;
    @Unique
    private float purefps$bfsAnchorPitch = 0.0F;
    @Unique
    private long purefps$bfsLastNs = 0L;

    @Unique
    private void purefps$ensureColumnFrustumCapacity(int colCount) {
        if (this.purefps$colFrustumStamp.length < colCount) {
            this.purefps$colFrustumStamp = new int[colCount];
            this.purefps$colFrustumState = new byte[colCount];
            this.purefps$colFrustumX = new int[colCount];
            this.purefps$colFrustumZ = new int[colCount];
            this.purefps$colCurrentStamp = 0;
        }
    }

    @Unique
    private boolean purefps$extractBfsFrustumPlanes(
            ICamera camera, boolean dilate, double[] outOrigin
    ) {
        if (!(camera instanceof Frustum) || !PureFPSConfig.enabled || !PureFPSConfig.fastFrustumPVertex) {
            return false;
        }
        if (!purefps$frustumReflectInit) {
            purefps$initFrustumReflection();
        }
        ClippingHelper helper = null;
        double fx;
        double fy;
        double fz;
        Unsafe unsafe = purefps$unsafe;
        if (unsafe != null && purefps$frustumHelperOffset >= 0L) {
            helper = (ClippingHelper) unsafe.getObject(camera, purefps$frustumHelperOffset);
            fx = unsafe.getDouble(camera, purefps$frustumXOffset);
            fy = unsafe.getDouble(camera, purefps$frustumYOffset);
            fz = unsafe.getDouble(camera, purefps$frustumZOffset);
        } else if (purefps$frustumHelperField != null
                && purefps$frustumXField != null
                && purefps$frustumYField != null
                && purefps$frustumZField != null) {
            try {
                helper = (ClippingHelper) purefps$frustumHelperField.get(camera);
                fx = purefps$frustumXField.getDouble(camera);
                fy = purefps$frustumYField.getDouble(camera);
                fz = purefps$frustumZField.getDouble(camera);
            } catch (Throwable ignored) {
                return false;
            }
        } else {
            return false;
        }
        if (helper == null || !Double.isFinite(fx) || !Double.isFinite(fy) || !Double.isFinite(fz)) {
            return false;
        }
        float[][] f = helper.frustum;
        if (f == null || f.length < 6) {
            return false;
        }
        for (int i = 0; i < 6; i++) {
            if (f[i] == null || f[i].length < 4) {
                return false;
            }
        }
        // Plan 5 = plan Near normalisé : sa normale entrante est exactement le vecteur avant unitaire de la caméra
        float fwdX = f[5][0];
        float fwdY = f[5][1];
        float fwdZ = f[5][2];
        float fwdLenSq = fwdX * fwdX + fwdY * fwdY + fwdZ * fwdZ;
        boolean canDilate = dilate && fwdLenSq > 1.0E-6F;
        if (canDilate && Math.abs(fwdLenSq - 1.0F) > 1.0E-3F) {
            float invF = 1.0F / (float) Math.sqrt(fwdLenSq);
            fwdX *= invF;
            fwdY *= invF;
            fwdZ *= invF;
        }
        float[] dst = this.purefps$bfsPlanes;
        for (int i = 0; i < 6; i++) {
            purefps$storePlaneWithOptionalDilation(dst, i << 2, f[i], fwdX, fwdY, fwdZ, canDilate);
        }
        outOrigin[0] = fx;
        outOrigin[1] = fy;
        outOrigin[2] = fz;
        return true;
    }

    @Unique
    private final double[] purefps$bfsFrustumOrigin = new double[3];

    @Unique
    private void purefps$ensureBfsCapacity(int totalChunks) {
        if (this.purefps$visitedStamp.length < totalChunks) {
            this.purefps$visitedStamp = new int[totalChunks];
            this.purefps$currentStamp = 0;
        }
        if (this.purefps$renderedStamp.length < totalChunks) {
            this.purefps$renderedStamp = new int[totalChunks];
            this.purefps$renderedCurrentStamp = 0;
        }
        if (this.purefps$slotCompiledRef.length < totalChunks) {
            this.purefps$slotCompiledRef = new CompiledChunk[totalChunks];
            this.purefps$slotVisMask64 = new long[totalChunks];
            this.purefps$slotLayerMask = new byte[totalChunks];
        }
        if (this.purefps$bfsQueue.length < totalChunks) {
            this.purefps$bfsQueue = new int[totalChunks];
        }
        if (this.purefps$poolChunks.length < totalChunks) {
            int newCap = Math.max(totalChunks, Math.max(256, this.purefps$poolChunks.length << 1));
            this.purefps$infoPool = Arrays.copyOf(this.purefps$infoPool, newCap);
            this.purefps$poolChunks = Arrays.copyOf(this.purefps$poolChunks, newCap);
            this.purefps$poolFacingOrd = Arrays.copyOf(this.purefps$poolFacingOrd, newCap);
            this.purefps$poolFacingMask = Arrays.copyOf(this.purefps$poolFacingMask, newCap);
            this.purefps$poolCounter = Arrays.copyOf(this.purefps$poolCounter, newCap);
            this.purefps$poolCx = Arrays.copyOf(this.purefps$poolCx, newCap);
            this.purefps$poolCy = Arrays.copyOf(this.purefps$poolCy, newCap);
            this.purefps$poolCz = Arrays.copyOf(this.purefps$poolCz, newCap);
            this.purefps$poolX = Arrays.copyOf(this.purefps$poolX, newCap);
            this.purefps$poolY = Arrays.copyOf(this.purefps$poolY, newCap);
            this.purefps$poolZ = Arrays.copyOf(this.purefps$poolZ, newCap);
            this.purefps$poolFlat = Arrays.copyOf(this.purefps$poolFlat, newCap);
        }
    }

    @Unique
    private Object purefps$acquireRenderInfo(int slot, RenderChunk rc, int facingOrd, int counter) {
        if (!purefps$infoReflectInit) {
            purefps$initRenderInfoReflection();
        }
        EnumFacing facing = (facingOrd >= 0 && facingOrd < 6) ? WorldLookupCaches.FACINGS[facingOrd] : null;
        Object info = this.purefps$infoPool[slot];
        if (info != null) {
            if (purefps$unsafe != null && purefps$infoChunkOffset >= 0L) {
                purefps$unsafe.putObject(info, purefps$infoChunkOffset, rc);
                purefps$unsafe.putObject(info, purefps$infoFacingOffset, facing);
                purefps$unsafe.putInt(info, purefps$infoCounterOffset, counter);
                return info;
            }
            if (purefps$infoChunkField != null && purefps$infoFacingField != null && purefps$infoCounterField != null) {
                try {
                    purefps$infoChunkField.set(info, rc);
                    purefps$infoFacingField.set(info, facing);
                    purefps$infoCounterField.setInt(info, counter);
                    return info;
                } catch (Throwable ignored) {
                    // Repli ci-dessous
                }
            }
        }
        if (purefps$infoCtor != null) {
            try {
                info = purefps$infoCtorFiveArgs
                        ? purefps$infoCtor.newInstance(this, rc, facing, Integer.valueOf(counter), null)
                        : purefps$infoCtor.newInstance(this, rc, facing, Integer.valueOf(counter));
                if (purefps$infoChunkOffset >= 0L || purefps$infoChunkField != null) {
                    this.purefps$infoPool[slot] = info;
                }
                return info;
            } catch (Throwable t) {
                throw new IllegalStateException("Failed to instantiate ContainerLocalRenderInformation", t);
            }
        }
        throw new IllegalStateException("ContainerLocalRenderInformation constructor not found");
    }

    @Unique
    private void purefps$resetRenderCaches() {
        this.purefps$settledYaw = Float.NaN;
        this.purefps$lastEyeX = Integer.MIN_VALUE;
        this.purefps$lastEyeY = Integer.MIN_VALUE;
        this.purefps$lastEyeZ = Integer.MIN_VALUE;
        this.purefps$lastEyeSectionY = Integer.MIN_VALUE;
        this.purefps$lastFreelookActive = false;
        this.purefps$lastFreelookYaw = Float.NaN;
        this.purefps$lastFreelookPitch = Float.NaN;
        this.purefps$lastSnaplookActive = false;
        this.purefps$lastThirdPersonView = -1;
        this.purefps$lastFovSetting = Float.NaN;
        this.purefps$lastZoomMult = 1.0F;
        this.purefps$lastUsingItem = false;
        this.purefps$visCacheResult = null;
        PUREFPS_RENDER_INFOS.clear();
        Arrays.fill(PUREFPS_VIS_OPAQUE_BITS, 0L);
        if (this.purefps$poolHighWater > 0) {
            int clearEnd = Math.min(this.purefps$poolHighWater, this.purefps$poolChunks.length);
            Arrays.fill(this.purefps$poolChunks, 0, clearEnd, null);
            Arrays.fill(this.purefps$infoPool, 0, Math.min(clearEnd, this.purefps$infoPool.length), null);
            this.purefps$poolHighWater = 0;
        }
        if (this.purefps$visitedStamp.length > 0) {
            Arrays.fill(this.purefps$visitedStamp, 0);
        }
        this.purefps$currentStamp = 0;
        if (this.purefps$colFrustumStamp.length > 0) {
            Arrays.fill(this.purefps$colFrustumStamp, 0);
        }
        this.purefps$colCurrentStamp = 0;
        this.purefps$lastBfsPadded = false;
        this.purefps$bfsAnchorX = Double.NaN;
        this.purefps$bfsAnchorYaw = Float.NaN;
        this.purefps$bfsLastNs = 0L;
        this.purefps$farRenderSortX = Double.NaN;
        this.purefps$farRenderSortY = Double.NaN;
        this.purefps$farRenderSortZ = Double.NaN;
        this.purefps$farSortCursor = 0;
        if (this.purefps$renderedStamp.length > 0) {
            Arrays.fill(this.purefps$renderedStamp, 0);
        }
        if (this.purefps$slotCompiledRef.length > 0) {
            Arrays.fill(this.purefps$slotCompiledRef, null);
        }
        this.purefps$renderedCurrentStamp = 0;
        this.purefps$renderedCxCount = 0;
        this.purefps$renderedCyCount = 16;
        this.purefps$renderedCzCount = 0;
        this.purefps$renderedInfoSize = -1;
        this.purefps$renderedSourceRef = null;
        this.purefps$clearLayerLists();
        this.purefps$hasGlobalTileEntities = true;
        this.purefps$chunksToUpdateA.clear();
        this.purefps$chunksToUpdateB.clear();
        this.purefps$pass1Entities.clear();
        this.purefps$pass1TileEntities.clear();
        this.purefps$hasPass1Weather = false;
        this.purefps$anyChunkDirtySinceLastScan = true;
        this.purefps$lastScanTerrainRev = Integer.MIN_VALUE;
        this.purefps$cleanScanSkipCounter = 0;
        MenuUnloadManager.onWorldChangeOrUnload();
    }

    @Unique
    private void purefps$clearLayerLists() {
        this.purefps$layerSolid.clear();
        this.purefps$layerCutoutMipped.clear();
        this.purefps$layerCutout.clear();
        this.purefps$layerTranslucent.clear();
        this.purefps$chunksWithTileEntities.clear();
        this.purefps$layerListsDirty = true;
        this.purefps$layerListsInfoSize = -1;
        this.purefps$layerListsSourceRef = null;
        this.purefps$layerListsRevision++;
    }

    @Unique
    private void purefps$refreshSlotCompiledCache(int flat, CompiledChunk cc) {
        if (cc == null || cc == CompiledChunk.DUMMY) {
            this.purefps$slotCompiledRef[flat] = cc;
            this.purefps$slotVisMask64[flat] = 0L;
            this.purefps$slotLayerMask[flat] = 0;
            return;
        }
        if (cc == SmartChunkUpdateScheduler.EMPTY_OPEN_COMPILED_CHUNK) {
            this.purefps$slotCompiledRef[flat] = cc;
            this.purefps$slotVisMask64[flat] = PUREFPS_ALL_VIS_MASK64;
            this.purefps$slotLayerMask[flat] = 0;
            return;
        }
        long vm = 0L;
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        for (int from = 0; from < 6; from++) {
            EnumFacing fFrom = facings[from];
            int baseBit = from * 6;
            for (int to = 0; to < 6; to++) {
                if (cc.isVisible(fFrom, facings[to])) {
                    vm |= (1L << (baseBit + to));
                }
            }
        }
        int lm = 0;
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.SOLID)) {
            lm |= 1;
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.CUTOUT_MIPPED)) {
            lm |= 2;
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.CUTOUT)) {
            lm |= 4;
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.TRANSLUCENT)) {
            lm |= 8;
        }
        List<TileEntity> tes = cc.getTileEntities();
        if (tes != null && !tes.isEmpty()) {
            lm |= 16;
        }
        this.purefps$slotCompiledRef[flat] = cc;
        this.purefps$slotVisMask64[flat] = vm;
        this.purefps$slotLayerMask[flat] = (byte) lm;
    }

    @Unique
    private void purefps$partitionChunkByMask(RenderChunk rc, int lm) {
        if (lm == 0) {
            return;
        }
        if ((lm & 1) != 0) {
            this.purefps$layerSolid.add(rc);
        }
        if ((lm & 2) != 0) {
            this.purefps$layerCutoutMipped.add(rc);
        }
        if ((lm & 4) != 0) {
            this.purefps$layerCutout.add(rc);
        }
        if ((lm & 8) != 0) {
            this.purefps$layerTranslucent.add(rc);
        }
        if ((lm & 16) != 0) {
            this.purefps$chunksWithTileEntities.add(rc);
        }
    }

    @Unique
    private void purefps$partitionChunkIntoLayers(RenderChunk rc) {
        if (rc == null) {
            return;
        }
        CompiledChunk cc = rc.getCompiledChunk();
        if (cc == null || cc == CompiledChunk.DUMMY || cc == SmartChunkUpdateScheduler.EMPTY_OPEN_COMPILED_CHUNK) {
            return;
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.SOLID)) {
            this.purefps$layerSolid.add(rc);
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.CUTOUT_MIPPED)) {
            this.purefps$layerCutoutMipped.add(rc);
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.CUTOUT)) {
            this.purefps$layerCutout.add(rc);
        }
        if (!cc.isLayerEmpty(EnumWorldBlockLayer.TRANSLUCENT)) {
            this.purefps$layerTranslucent.add(rc);
        }
        List<TileEntity> tes = cc.getTileEntities();
        if (tes != null && !tes.isEmpty()) {
            this.purefps$chunksWithTileEntities.add(rc);
        }
    }

    @Unique
    private ArrayList<RenderChunk> purefps$getLayerList(EnumWorldBlockLayer layer) {
        switch (layer.ordinal()) {
            case 0:
                return this.purefps$layerSolid;
            case 1:
                return this.purefps$layerCutoutMipped;
            case 2:
                return this.purefps$layerCutout;
            case 3:
                return this.purefps$layerTranslucent;
            default:
                return null;
        }
    }

    @Unique
    private void purefps$rebuildLayerListsFromRenderInfos(List<?> infos, int infoCount) {
        this.purefps$layerSolid.clear();
        this.purefps$layerCutoutMipped.clear();
        this.purefps$layerCutout.clear();
        this.purefps$layerTranslucent.clear();
        this.purefps$chunksWithTileEntities.clear();
        for (int i = 0; i < infoCount; i++) {
            Object infoObj = infos.get(i);
            if (infoObj == null) {
                continue;
            }
            RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
            this.purefps$partitionChunkIntoLayers(rc);
        }
        this.purefps$layerListsSourceRef = infos;
        this.purefps$layerListsInfoSize = infoCount;
        this.purefps$layerListsDirty = false;
        this.purefps$layerListsRevision++;
    }

    @Unique
    private boolean purefps$rebuildVisibleChunkMarks(List<?> infos, int infoCount) {
        if (this.viewFrustum == null || this.viewFrustum.renderChunks == null) {
            return false;
        }
        RenderChunk[] chunks = this.viewFrustum.renderChunks;
        int totalChunks = chunks.length;
        if (totalChunks == 0) {
            return false;
        }
        int rd = this.renderDistanceChunks;
        int cxCount = (rd << 1) + 1;
        int cyCount = 16;
        int czCount = cxCount;
        if (cxCount * cyCount * czCount != totalChunks) {
            int horiz = (int) Math.round(Math.sqrt((double) totalChunks / (double) cyCount));
            if (horiz <= 0 || horiz * horiz * cyCount != totalChunks) {
                return false;
            }
            cxCount = horiz;
            czCount = horiz;
        }
        this.purefps$ensureBfsCapacity(totalChunks);
        int visStamp = ++this.purefps$renderedCurrentStamp;
        if (visStamp == 0 || visStamp == Integer.MIN_VALUE) {
            Arrays.fill(this.purefps$renderedStamp, 0);
            this.purefps$renderedCurrentStamp = 1;
            visStamp = 1;
        }
        int[] renderedStamp = this.purefps$renderedStamp;
        for (int i = 0; i < infoCount; i++) {
            Object infoObj = infos.get(i);
            if (infoObj == null) {
                continue;
            }
            RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
            if (rc == null) {
                continue;
            }
            BlockPos p = rc.getPosition();
            if (p == null) {
                continue;
            }
            int cy = p.getY() >> 4;
            if (cy < 0 || cy >= cyCount) {
                continue;
            }
            int cx = (p.getX() >> 4) % cxCount;
            if (cx < 0) {
                cx += cxCount;
            }
            int cz = (p.getZ() >> 4) % czCount;
            if (cz < 0) {
                cz += czCount;
            }
            int flat = (cz * cyCount + cy) * cxCount + cx;
            if (flat >= 0 && flat < totalChunks) {
                renderedStamp[flat] = visStamp;
            }
        }
        this.purefps$renderedCxCount = cxCount;
        this.purefps$renderedCyCount = cyCount;
        this.purefps$renderedCzCount = czCount;
        this.purefps$renderedSourceRef = infos;
        this.purefps$renderedInfoSize = infoCount;
        return true;
    }

    @Inject(method = "setWorldAndLoadRenderers", at = @At("HEAD"))
    private void purefps$invalidateSkyCacheOnWorldChange(WorldClient worldClientIn, CallbackInfo ci) {
        SkyColorCache.invalidate();
    }

    @Inject(method = "loadRenderers", at = @At("HEAD"))
    private void purefps$clearRegionArenasOnReload(CallbackInfo ci) {
        WorldLookupCaches.clearOpaqueLut();
        this.purefps$resetRenderCaches();
    }

    @Inject(method = "deleteAllDisplayLists", at = @At("HEAD"))
    private void purefps$clearRegionArenasOnDeleteAll(CallbackInfo ci) {
        this.purefps$resetRenderCaches();
    }

    @Inject(method = "markBlocksForUpdate", at = @At("HEAD"))
    private void purefps$flagChunkDirtyOnBlockUpdate(int x1, int y1, int z1, int x2, int y2, int z2, CallbackInfo ci) {
        this.purefps$anyChunkDirtySinceLastScan = true;
    }

    @Inject(method = "updateTileEntities", at = @At("RETURN"))
    private void purefps$trackGlobalTileEntities(
            Collection<TileEntity> tileEntitiesToRemove,
            Collection<TileEntity> tileEntitiesToAdd,
            CallbackInfo ci
    ) {
        synchronized (this.setTileEntities) {
            this.purefps$hasGlobalTileEntities = !this.setTileEntities.isEmpty();
        }
    }

    @Inject(method = "notifyLightSet", at = @At("HEAD"), cancellable = true)
    private void purefps$throttleStaticIslandLightUpdates(BlockPos pos, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.smartChunkUpdates && pos != null) {
            if (!SmartChunkUpdateScheduler.shouldAllowLightRebuild(
                    pos.getX(),
                    pos.getY(),
                    pos.getZ(),
                    System.currentTimeMillis()
            )) {
                ci.cancel();
            }
        }
    }

    /**
     * @author MashClient
     * @reason Cache la visibilité des faces du sous-chunk caméra + scan direct ExtendedBlockStorage/OpaqueBlockLut
     *         (supprime 4 096 Chunk.getBlock + allocation VisGraph/BitSet à chaque rotation de caméra)
     */
    @Overwrite
    private Set<EnumFacing> getVisibleFacings(BlockPos pos) {
        if (pos == null) {
            return PUREFPS_ALL_FACINGS;
        }
        int px = pos.getX();
        int py = pos.getY();
        int pz = pos.getZ();
        int rev = SmartChunkUpdateScheduler.getTerrainMutationRevision();

        if (PureFPSConfig.enabled
                && PureFPSConfig.smartChunkUpdates
                && this.purefps$visCacheResult != null
                && px == this.purefps$visCacheX
                && py == this.purefps$visCacheY
                && pz == this.purefps$visCacheZ
                && rev == this.purefps$visCacheRev) {
            return this.purefps$visCacheResult;
        }

        Set<EnumFacing> result;
        if (this.theWorld == null || py < 0 || py >= 256) {
            result = PUREFPS_ALL_FACINGS;
        } else {
            Chunk chunk = this.theWorld.getChunkFromChunkCoords(px >> 4, pz >> 4);
            ExtendedBlockStorage[] storages = (chunk != null && !chunk.isEmpty()) ? chunk.getBlockStorageArray() : null;
            int sectionY = py >> 4;
            ExtendedBlockStorage storage = (storages != null && sectionY >= 0 && sectionY < storages.length) ? storages[sectionY] : null;
            char[] data = (storage != null && !storage.isEmpty()) ? storage.getData() : null;
            if (data == null || data.length < 4096) {
                result = PUREFPS_ALL_FACINGS;
            } else {
                long[] opaqueBits = PUREFPS_VIS_OPAQUE_BITS;
                Arrays.fill(opaqueBits, 0L);
                int opaqueCount = 0;
                for (int i = 0; i < 4096; i++) {
                    char raw = data[i];
                    if (raw != 0 && WorldLookupCaches.isOpaqueCube(raw)) {
                        opaqueBits[i >>> 6] |= (1L << (i & 63));
                        opaqueCount++;
                    }
                }
                // Mathématiquement impossible d'obturer 5+ faces ou d'enfermer la caméra avec < 5 blocs opaques
                if (opaqueCount < 5) {
                    result = PUREFPS_ALL_FACINGS;
                } else {
                    int startIdx = (px & 15) | ((pz & 15) << 4) | ((py & 15) << 8);
                    result = FastVisGraphBFS.floodFillVisibleFaces(opaqueBits, startIdx);
                }
            }
        }

        this.purefps$visCacheX = px;
        this.purefps$visCacheY = py;
        this.purefps$visCacheZ = pz;
        this.purefps$visCacheRev = rev;
        this.purefps$visCacheResult = result;
        return result;
    }

    /**
     * @author MashClient
     * @reason Court-circuite immédiatement les couches vides, garde single-quad (vCount > 4) pour
     *         updateTransparencyLater et élimine l'allocation Iterator sur renderInfos
     */
    @Overwrite
    public int renderBlockLayer(EnumWorldBlockLayer blockLayerIn, double partialTicks, int pass, Entity entityIn) {
        RenderHelper.disableStandardItemLighting();
        if (blockLayerIn == null) {
            return 0;
        }

        long purefps$costStart = FrameCost.start();
        long purefps$profStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
        if (blockLayerIn == EnumWorldBlockLayer.SOLID && PureFPSConfig.enabled && PureFPSConfig.regionMultiDraw) {
            TerrainShaderProgram.beginOpaqueTerrainPass();
        } else if (blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT) {
            TerrainShaderProgram.endOpaqueTerrainPass();
        }
        try {
        List<?> infos = this.renderInfos;
        int infoCount = infos != null ? infos.size() : 0;

        ArrayList<RenderChunk> layerList = null;
        if (infoCount > 0) {
            if (this.purefps$layerListsDirty
                    || infos != this.purefps$layerListsSourceRef
                    || infoCount != this.purefps$layerListsInfoSize) {
                this.purefps$rebuildLayerListsFromRenderInfos(infos, infoCount);
            }
            layerList = this.purefps$getLayerList(blockLayerIn);
        }

        if (blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT && entityIn != null && this.renderDispatcher != null) {
            boolean useParallax = PureFPSConfig.enabled && PureFPSConfig.regionMultiDraw;
            double d0 = entityIn.posX - this.prevRenderSortX;
            double d1 = entityIn.posY - this.prevRenderSortY;
            double d2 = entityIn.posZ - this.prevRenderSortZ;
            double nearMoveSq = d0 * d0 + d1 * d1 + d2 * d2;
            boolean nearMoved = !Double.isFinite(nearMoveSq)
                    || nearMoveSq > (useParallax ? TranslucentBatch.PARALLAX_NEAR_MOVE_SQ : 1.0D);

            boolean farMoved = false;
            if (useParallax) {
                if (Double.isNaN(this.purefps$farRenderSortX)) {
                    this.purefps$farRenderSortX = entityIn.posX;
                    this.purefps$farRenderSortY = entityIn.posY;
                    this.purefps$farRenderSortZ = entityIn.posZ;
                } else {
                    double fd0 = entityIn.posX - this.purefps$farRenderSortX;
                    double fd1 = entityIn.posY - this.purefps$farRenderSortY;
                    double fd2 = entityIn.posZ - this.purefps$farRenderSortZ;
                    double farMoveSq = fd0 * fd0 + fd1 * fd1 + fd2 * fd2;
                    farMoved = !Double.isFinite(farMoveSq) || farMoveSq > TranslucentBatch.PARALLAX_FAR_MOVE_SQ;
                }
            } else {
                farMoved = nearMoved;
            }

            if (nearMoved || farMoved) {
                if (nearMoved) {
                    this.prevRenderSortX = entityIn.posX;
                    this.prevRenderSortY = entityIn.posY;
                    this.prevRenderSortZ = entityIn.posZ;
                }
                if (useParallax && farMoved) {
                    this.purefps$farRenderSortX = entityIn.posX;
                    this.purefps$farRenderSortY = entityIn.posY;
                    this.purefps$farRenderSortZ = entityIn.posZ;
                }
                boolean useVbo = OpenGlHelper.useVbo();
                int layerOrd = blockLayerIn.ordinal();
                int maxResorts = useParallax ? TranslucentBatch.PARALLAX_MAX_RESORTS : 15;
                int resorted = 0;
                if (layerList != null) {
                    int layerCount = layerList.size();
                    int startIdx = (useParallax && farMoved && !nearMoved && layerCount > 0)
                            ? (this.purefps$farSortCursor % layerCount)
                            : 0;
                    for (int k = 0; k < layerCount && resorted < maxResorts; k++) {
                        int idx = startIdx + k;
                        if (idx >= layerCount) {
                            idx -= layerCount;
                        }
                        RenderChunk rc = layerList.get(idx);
                        CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                        if (cc != null && cc.isLayerStarted(blockLayerIn)) {
                            if (useParallax) {
                                BlockPos bp = rc.getPosition();
                                if (bp != null && !TranslucentBatch.shouldResortChunk(
                                        entityIn.posX, entityIn.posY, entityIn.posZ,
                                        bp.getX(), bp.getY(), bp.getZ(), nearMoved, farMoved)) {
                                    continue;
                                }
                            }
                            if (useVbo) {
                                VertexBuffer vb = rc.getVertexBufferByLayer(layerOrd);
                                if (vb instanceof MixinBridges.FastVertexBuffer) {
                                    int vCount = ((MixinBridges.FastVertexBuffer) vb).purefps$getVertexCount();
                                    if (vCount <= 4) {
                                        continue;
                                    }
                                }
                            }
                            resorted++;
                            this.renderDispatcher.updateTransparencyLater(rc);
                        }
                    }
                    if (useParallax && farMoved && layerCount > 0) {
                        this.purefps$farSortCursor = (startIdx + Math.max(1, resorted)) % layerCount;
                    }
                } else {
                    for (int i = 0; i < infoCount && resorted < maxResorts; i++) {
                        Object infoObj = infos.get(i);
                        if (infoObj == null) {
                            continue;
                        }
                        RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
                        CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                        if (cc != null && cc.isLayerStarted(blockLayerIn)) {
                            if (useParallax) {
                                BlockPos bp = rc.getPosition();
                                if (bp != null && !TranslucentBatch.shouldResortChunk(
                                        entityIn.posX, entityIn.posY, entityIn.posZ,
                                        bp.getX(), bp.getY(), bp.getZ(), nearMoved, farMoved)) {
                                    continue;
                                }
                            }
                            if (useVbo) {
                                VertexBuffer vb = rc.getVertexBufferByLayer(layerOrd);
                                if (vb instanceof MixinBridges.FastVertexBuffer) {
                                    int vCount = ((MixinBridges.FastVertexBuffer) vb).purefps$getVertexCount();
                                    if (vCount <= 4) {
                                        continue;
                                    }
                                }
                            }
                            resorted++;
                            this.renderDispatcher.updateTransparencyLater(rc);
                        }
                    }
                }
            }
        }

        ChunkRenderContainer container = this.renderContainer;
        if (infoCount == 0 || container == null) {
            return 0;
        }

        boolean trackAnims = PureFPSConfig.enabled && PureFPSConfig.smartAnimations;
        int visibleCount = 0;
        boolean reverse = (blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT);
        if (layerList != null) {
            // layerList est déjà pré-filtré sur !cc.isLayerEmpty(blockLayerIn) et réactualisé sur tout upload :
            // évite un double appel cc.isLayerEmpty() et un double marquage SmartAnimations.
            int layerCount = layerList.size();
            if (reverse) {
                for (int i = layerCount - 1; i >= 0; i--) {
                    RenderChunk rc = layerList.get(i);
                    CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                    if (cc != null && cc != CompiledChunk.DUMMY) {
                        if (trackAnims) {
                            SmartAnimations.markCompiledChunkVisible(cc);
                        }
                        visibleCount++;
                        container.addRenderChunk(rc, blockLayerIn);
                    }
                }
            } else {
                for (int i = 0; i < layerCount; i++) {
                    RenderChunk rc = layerList.get(i);
                    CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                    if (cc != null && cc != CompiledChunk.DUMMY) {
                        if (trackAnims) {
                            SmartAnimations.markCompiledChunkVisible(cc);
                        }
                        visibleCount++;
                        container.addRenderChunk(rc, blockLayerIn);
                    }
                }
            }
        } else if (reverse) {
            for (int i = infoCount - 1; i >= 0; i--) {
                Object infoObj = infos.get(i);
                if (infoObj == null) {
                    continue;
                }
                RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
                CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                if (cc != null && !cc.isLayerEmpty(blockLayerIn)) {
                    if (trackAnims) {
                        SmartAnimations.markCompiledChunkVisible(cc);
                    }
                    visibleCount++;
                    container.addRenderChunk(rc, blockLayerIn);
                }
            }
        } else {
            for (int i = 0; i < infoCount; i++) {
                Object infoObj = infos.get(i);
                if (infoObj == null) {
                    continue;
                }
                RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
                CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                if (cc != null && !cc.isLayerEmpty(blockLayerIn)) {
                    if (trackAnims) {
                        SmartAnimations.markCompiledChunkVisible(cc);
                    }
                    visibleCount++;
                    container.addRenderChunk(rc, blockLayerIn);
                }
            }
        }

        if (visibleCount == 0 && PureFPSConfig.enabled) {
            return 0;
        }

        int ord = blockLayerIn.ordinal();
        boolean suppliedLayerRev = (ord >= 0 && ord < 3 && layerList != null && !this.purefps$layerListsDirty);
        if (suppliedLayerRev) {
            ChunkRegionManager.setCurrentLayerListRevision(ord, this.purefps$layerListsRevision, visibleCount);
        }
        try {
            String sectionName = (ord >= 0 && ord < PUREFPS_LAYER_SECTION_NAMES.length)
                    ? PUREFPS_LAYER_SECTION_NAMES[ord]
                    : blockLayerIn.name();
            if (this.mc != null && this.mc.mcProfiler != null) {
                this.mc.mcProfiler.startSection(sectionName);
                try {
                    this.renderBlockLayer(blockLayerIn);
                } finally {
                    this.mc.mcProfiler.endSection();
                }
            } else {
                this.renderBlockLayer(blockLayerIn);
            }
        } finally {
            if (suppliedLayerRev) {
                ChunkRegionManager.clearCurrentLayerListRevision();
            }
        }
        return visibleCount;
        } finally {
            if (blockLayerIn == EnumWorldBlockLayer.CUTOUT || blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT) {
                TerrainShaderProgram.endOpaqueTerrainPass();
            }
            FrameCost.end(blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT ? FrameCost.GLASS : FrameCost.TERRAIN, purefps$costStart);
            if (LiveFrameProfiler.ENABLED) {
                long elapsed = System.nanoTime() - purefps$profStart;
                if (blockLayerIn == EnumWorldBlockLayer.SOLID) {
                    LiveFrameProfiler.addTerrainSolidNs(elapsed);
                } else if (blockLayerIn == EnumWorldBlockLayer.CUTOUT_MIPPED || blockLayerIn == EnumWorldBlockLayer.CUTOUT) {
                    LiveFrameProfiler.addTerrainCutoutNs(elapsed);
                } else if (blockLayerIn == EnumWorldBlockLayer.TRANSLUCENT) {
                    LiveFrameProfiler.addTerrainTranslucentNs(elapsed);
                }
            }
        }
    }

    /**
     * @author MashClient
     * @reason Supprime les 8 appels glEnableClientState/glDisableClientState + Iterator DefaultVertexFormats.BLOCK
     *         lorsque les VAOs matériels des arènes régionales sont actifs
     */
    @Overwrite
    private void renderBlockLayer(EnumWorldBlockLayer blockLayerIn) {
        if (blockLayerIn == null || this.mc == null || this.mc.entityRenderer == null || this.renderContainer == null) {
            return;
        }
        this.mc.entityRenderer.enableLightmap();
        boolean useVbo = OpenGlHelper.useVbo();
        boolean skipVao0States = useVbo && ChunkRegionManager.canSkipVao0ClientStates(blockLayerIn);
        boolean enabledClientStates = false;

        try {
            if (useVbo && !skipVao0States) {
                ChunkRegionManager.enableBlockClientStates();
                enabledClientStates = true;
            }

            this.renderContainer.renderChunkLayer(blockLayerIn);
        } finally {
            if (enabledClientStates) {
                ChunkRegionManager.disableBlockClientStates();
            }
            this.mc.entityRenderer.disableLightmap();
        }
    }

    /**
     * @author MashClient
     * @reason Compilation initiale 360° de toute la carte à la connexion, puis gel intégral des chunks
     *         hors rayon joueur ±1 chunk (sauf explosions Fireball/TNT et modifications réelles).
     */
    @Overwrite
    public void updateChunks(long finishTimeNano) {
        if (this.renderDispatcher == null || this.chunksToUpdate == null) {
            return;
        }
        long purefps$profStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
        try {
        ChunkRegionManager.beginChunkUploadBatch();
        if (this.renderDispatcher.runChunkUploads(finishTimeNano)) {
            if (!ChunkRegionManager.wasLastUploadBatchIndexOnlyTranslucent()) {
                this.displayListEntitiesDirty = true;
                this.purefps$layerListsDirty = true;
                this.purefps$layerListsRevision++;
            }
        }

        if (PureFPSConfig.enabled && PureFPSConfig.smartChunkUpdates) {
            if (this.chunksToUpdate.isEmpty() && !SmartChunkUpdateScheduler.hasPendingInitialBake()) {
                return;
            }
            Entity viewer = this.mc != null ? this.mc.getRenderViewEntity() : null;
            boolean menuDimmed = MenuUnloadManager.isWorldDimmedByMenu(this.mc);
            SmartChunkUpdateScheduler.dispatchPrioritizedUpdates(
                    this.chunksToUpdate,
                    this.viewFrustum,
                    this.theWorld,
                    this.renderDispatcher,
                    finishTimeNano,
                    viewer,
                    menuDimmed
            );
            if (SmartChunkUpdateScheduler.consumeAirPromotedToOpen()) {
                this.displayListEntitiesDirty = true;
            }
            return;
        }

        if (this.chunksToUpdate.isEmpty()) {
            return;
        }

        Iterator<RenderChunk> iterator = this.chunksToUpdate.iterator();
        while (iterator.hasNext()) {
            RenderChunk renderchunk = iterator.next();
            if (!this.renderDispatcher.updateChunkLater(renderchunk)) {
                break;
            }
            renderchunk.setNeedsUpdate(false);
            iterator.remove();
            long remaining = finishTimeNano - System.nanoTime();
            if (finishTimeNano != 0L && remaining < 0L && renderchunk.getCompiledChunk() != CompiledChunk.DUMMY) {
                break;
            }
        }
        } finally {
            if (LiveFrameProfiler.ENABLED) {
                LiveFrameProfiler.addUpdateChunksNs(System.nanoTime() - purefps$profStart);
            }
        }
    }

    /**
     * @author MashClient
     * @reason BFS zéro-allocation (pool ContainerLocalRenderInformation, bitmask 6 bits, visitedStamp int[],
     *         file int[] sans boxing, double-buffer chunksToUpdate, lookup ViewFrustum sans BlockPos)
     *         + filtrage micro-jitter lazyTerrainSetup + mutation-safe getVisibleFacings.
     */
    @Overwrite
    public void setupTerrain(
            Entity viewEntity,
            double partialTicks,
            ICamera camera,
            int frameCount,
            boolean playerSpectator
    ) {
        long purefps$costStart = FrameCost.start();
        long purefps$profStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
        try {
        OcclusionCuller.setActiveCamera(camera);

        if (this.mc.gameSettings.renderDistanceChunks != this.renderDistanceChunks) {
            this.loadRenderers();
        }
        if (this.theWorld == null || this.viewFrustum == null || viewEntity == null) {
            return;
        }

        double interpX = viewEntity.lastTickPosX + (viewEntity.posX - viewEntity.lastTickPosX) * partialTicks;
        double interpY = viewEntity.lastTickPosY + (viewEntity.posY - viewEntity.lastTickPosY) * partialTicks;
        double interpZ = viewEntity.lastTickPosZ + (viewEntity.posZ - viewEntity.lastTickPosZ) * partialTicks;

        ChunkRegionManager.updateRetentionCenter(interpX, interpZ, this.renderDistanceChunks);

        int eyeX = MathHelper.floor_double(interpX);
        int eyeY = MathHelper.floor_double(interpY + (double) viewEntity.getEyeHeight());
        int eyeZ = MathHelper.floor_double(interpZ);
        int eyeSectionY = eyeY >> 4;

        boolean freelookActive = MashFlags.freelookActive;
        float freelookYaw = MashFlags.freelookYaw;
        float freelookPitch = MashFlags.freelookPitch;
        boolean snaplookActive = MashFlags.snaplookActive;
        int thirdPersonView = this.mc.gameSettings.thirdPersonView;
        float fovSetting = (MashFlags.pvpFovEnabled && MashFlags.pvpFovOverrideBase)
                ? MashFlags.pvpFovBase
                : this.mc.gameSettings.fovSetting;
        float zoomMult = ZoomController.getCurrentMultiplier();
        boolean usingItem = (viewEntity instanceof EntityPlayer) && ((EntityPlayer) viewEntity).isUsingItem();

        boolean eyeChanged = (eyeX != this.purefps$lastEyeX)
                || (eyeY != this.purefps$lastEyeY)
                || (eyeZ != this.purefps$lastEyeZ)
                || (eyeSectionY != this.purefps$lastEyeSectionY);
        boolean cameraStateChanged = (freelookActive != this.purefps$lastFreelookActive)
                || (freelookActive && (freelookYaw != this.purefps$lastFreelookYaw || freelookPitch != this.purefps$lastFreelookPitch))
                || (snaplookActive != this.purefps$lastSnaplookActive)
                || (thirdPersonView != this.purefps$lastThirdPersonView)
                || (fovSetting != this.purefps$lastFovSetting)
                || (Math.abs(zoomMult - this.purefps$lastZoomMult) > 1.0E-4F)
                || (usingItem != this.purefps$lastUsingItem);

        boolean rawMovedOrRotated = (viewEntity.posX != this.lastViewEntityX)
                || (viewEntity.posY != this.lastViewEntityY)
                || (viewEntity.posZ != this.lastViewEntityZ)
                || ((double) viewEntity.rotationPitch != this.lastViewEntityPitch)
                || ((double) viewEntity.rotationYaw != this.lastViewEntityYaw);
        boolean forcePaddedRefresh = false;

        if (PureFPSConfig.enabled && PureFPSConfig.lazyTerrainSetup
                && !eyeChanged && !cameraStateChanged && !freelookActive && !snaplookActive) {
            if (this.displayListEntitiesDirty
                    || this.chunksToUpdate == null
                    || !this.chunksToUpdate.isEmpty()
                    || this.renderInfos == null
                    || this.renderInfos.isEmpty()
                    || Float.isNaN(this.purefps$settledYaw)) {
                this.purefps$settledYaw = viewEntity.rotationYaw;
                this.purefps$settledPitch = viewEntity.rotationPitch;
            } else {
                boolean suppressedByPadded = false;
                if (this.purefps$lastBfsPadded && !Double.isNaN(this.purefps$bfsAnchorX)) {
                    long ageNs = System.nanoTime() - this.purefps$bfsLastNs;
                    double bdx = interpX - this.purefps$bfsAnchorX;
                    double bdy = interpY - this.purefps$bfsAnchorY;
                    double bdz = interpZ - this.purefps$bfsAnchorZ;
                    double moveSq = bdx * bdx + bdy * bdy + bdz * bdz;
                    float bYaw = Math.abs(MathHelper.wrapAngleTo180_float(viewEntity.rotationYaw - this.purefps$bfsAnchorYaw));
                    float bPitch = Math.abs(viewEntity.rotationPitch - this.purefps$bfsAnchorPitch);
                    if (ageNs >= 0L && ageNs < PUREFPS_BFS_SKIP_MAX_AGE_NS
                            && moveSq < PUREFPS_BFS_SKIP_MAX_MOVE_SQ
                            && bYaw < PUREFPS_BFS_SKIP_MAX_ANGLE_DEG
                            && bPitch < PUREFPS_BFS_SKIP_MAX_ANGLE_DEG) {
                        this.lastViewEntityX = viewEntity.posX;
                        this.lastViewEntityY = viewEntity.posY;
                        this.lastViewEntityZ = viewEntity.posZ;
                        this.lastViewEntityYaw = (double) viewEntity.rotationYaw;
                        this.lastViewEntityPitch = (double) viewEntity.rotationPitch;
                        this.purefps$settledYaw = viewEntity.rotationYaw;
                        this.purefps$settledPitch = viewEntity.rotationPitch;
                        suppressedByPadded = true;
                    } else if (moveSq >= PUREFPS_BFS_SKIP_MAX_MOVE_SQ
                            || bYaw >= PUREFPS_BFS_SKIP_MAX_ANGLE_DEG
                            || bPitch >= PUREFPS_BFS_SKIP_MAX_ANGLE_DEG) {
                        forcePaddedRefresh = true;
                    }
                }
                if (!suppressedByPadded && !forcePaddedRefresh) {
                    double mdx = viewEntity.posX - this.lastViewEntityX;
                    double mdy = viewEntity.posY - this.lastViewEntityY;
                    double mdz = viewEntity.posZ - this.lastViewEntityZ;
                    if (mdx * mdx + mdy * mdy + mdz * mdz <= 16.0D) {
                        float dYaw = Math.abs(viewEntity.rotationYaw - this.purefps$settledYaw);
                        float dPitch = Math.abs(viewEntity.rotationPitch - this.purefps$settledPitch);
                        if (dYaw < 0.22F && dPitch < 0.22F) {
                            this.lastViewEntityYaw = (double) viewEntity.rotationYaw;
                            this.lastViewEntityPitch = (double) viewEntity.rotationPitch;
                        } else {
                            this.purefps$settledYaw = viewEntity.rotationYaw;
                            this.purefps$settledPitch = viewEntity.rotationPitch;
                        }
                    } else {
                        this.purefps$settledYaw = viewEntity.rotationYaw;
                        this.purefps$settledPitch = viewEntity.rotationPitch;
                    }
                }
            }
        } else {
            this.purefps$settledYaw = Float.NaN;
        }

        this.theWorld.theProfiler.startSection("camera");
        double d0 = viewEntity.posX - this.frustumUpdatePosX;
        double d2 = viewEntity.posZ - this.frustumUpdatePosZ;
        // ViewFrustum.updateChunkPositions(posX, posZ) ne dépend pas de Y : éviter les scans sur vol vertical !
        if (this.frustumUpdatePosChunkX != viewEntity.chunkCoordX
                || this.frustumUpdatePosChunkZ != viewEntity.chunkCoordZ
                || d0 * d0 + d2 * d2 > 16.0D) {
            this.frustumUpdatePosX = viewEntity.posX;
            this.frustumUpdatePosY = viewEntity.posY;
            this.frustumUpdatePosZ = viewEntity.posZ;
            this.frustumUpdatePosChunkX = viewEntity.chunkCoordX;
            this.frustumUpdatePosChunkY = viewEntity.chunkCoordY;
            this.frustumUpdatePosChunkZ = viewEntity.chunkCoordZ;
            this.viewFrustum.updateChunkPositions(viewEntity.posX, viewEntity.posZ);
            this.purefps$anyChunkDirtySinceLastScan = true;
        } else if (this.frustumUpdatePosChunkY != viewEntity.chunkCoordY) {
            this.frustumUpdatePosY = viewEntity.posY;
            this.frustumUpdatePosChunkY = viewEntity.chunkCoordY;
        }

        this.theWorld.theProfiler.endStartSection("renderlistcamera");
        this.renderContainer.initialize(interpX, interpY, interpZ);

        this.theWorld.theProfiler.endStartSection("cull");
        if (this.debugFixedClippingHelper != null) {
            Frustum frustum = new Frustum(this.debugFixedClippingHelper);
            frustum.setPosition(
                    this.debugTerrainFrustumPosition.x,
                    this.debugTerrainFrustumPosition.y,
                    this.debugTerrainFrustumPosition.z
            );
            camera = frustum;
        }

        this.mc.mcProfiler.endStartSection("culling");
        BlockPos eyePos = WorldLookupCaches.acquirePos(eyeX, eyeY, eyeZ);

        MixinBridges.FastViewFrustumAccess fastFrustum = (MixinBridges.FastViewFrustumAccess) this.viewFrustum;
        RenderChunk startChunk = fastFrustum.purefps$getRenderChunk(eyeX, eyeY, eyeZ);
        if (startChunk != null && ((MixinBridges.SealedCavityAccess) startChunk).purefps$takeSealedCavity()) {
            // La caméra vient d'entrer dans une cavité qui n'avait pas été dessinée.
            startChunk.setNeedsUpdate(true);
            this.displayListEntitiesDirty = true;
            this.purefps$anyChunkDirtySinceLastScan = true;
        }

        int camChunkX = MathHelper.floor_double(interpX / 16.0D) << 4;
        int camChunkY = MathHelper.floor_double(interpY / 16.0D) << 4;
        int camChunkZ = MathHelper.floor_double(interpZ / 16.0D) << 4;

        this.displayListEntitiesDirty = this.displayListEntitiesDirty
                || forcePaddedRefresh
                || eyeChanged
                || cameraStateChanged
                || !this.chunksToUpdate.isEmpty()
                || viewEntity.posX != this.lastViewEntityX
                || viewEntity.posY != this.lastViewEntityY
                || viewEntity.posZ != this.lastViewEntityZ
                || (double) viewEntity.rotationPitch != this.lastViewEntityPitch
                || (double) viewEntity.rotationYaw != this.lastViewEntityYaw;
        this.lastViewEntityX = viewEntity.posX;
        this.lastViewEntityY = viewEntity.posY;
        this.lastViewEntityZ = viewEntity.posZ;
        this.lastViewEntityPitch = (double) viewEntity.rotationPitch;
        this.lastViewEntityYaw = (double) viewEntity.rotationYaw;
        this.purefps$lastEyeX = eyeX;
        this.purefps$lastEyeY = eyeY;
        this.purefps$lastEyeZ = eyeZ;
        this.purefps$lastEyeSectionY = eyeSectionY;
        this.purefps$lastFreelookActive = freelookActive;
        this.purefps$lastFreelookYaw = freelookYaw;
        this.purefps$lastFreelookPitch = freelookPitch;
        this.purefps$lastSnaplookActive = snaplookActive;
        this.purefps$lastThirdPersonView = thirdPersonView;
        this.purefps$lastFovSetting = fovSetting;
        this.purefps$lastZoomMult = zoomMult;
        this.purefps$lastUsingItem = usingItem;

        boolean hasFixedFrustum = this.debugFixedClippingHelper != null;
        boolean bfsRan = false;
        boolean bfsFoldedDirtyScan = false;
        boolean bfsFoundDirty = false;
        Set<RenderChunk> prevUpdates = this.chunksToUpdate;
        boolean prevEmpty = (prevUpdates == null || prevUpdates.isEmpty());
        boolean asyncOnly = PureFPSConfig.enabled && PureFPSConfig.multiThreadedChunkBuild;
        LinkedHashSet<RenderChunk> bfsNextUpdates = null;

        if (!hasFixedFrustum && this.displayListEntitiesDirty) {
            bfsRan = true;
            this.purefps$anyChunkDirtySinceLastScan = true;
            this.displayListEntitiesDirty = false;
            ArrayList<Object> infos = PUREFPS_RENDER_INFOS;
            infos.clear();
            this.renderInfos = infos;
            this.purefps$layerSolid.clear();
            this.purefps$layerCutoutMipped.clear();
            this.purefps$layerCutout.clear();
            this.purefps$layerTranslucent.clear();
            this.purefps$chunksWithTileEntities.clear();
            this.purefps$layerListsSourceRef = infos;
            this.purefps$layerListsInfoSize = 0;
            this.purefps$layerListsDirty = false;
            this.purefps$layerListsRevision++;
            this.purefps$renderedSourceRef = infos;
            this.purefps$renderedInfoSize = 0;
            this.purefps$lastBfsPadded = false;

            RenderChunk[] chunks = this.viewFrustum.renderChunks;
            if (chunks != null && chunks.length > 0) {
                int totalChunks = chunks.length;
                int rd = this.renderDistanceChunks;
                int cxCount = (rd << 1) + 1;
                int cyCount = 16;
                int czCount = cxCount;
                if (cxCount * cyCount * czCount != totalChunks && cyCount > 0) {
                    int horiz = (int) Math.round(Math.sqrt((double) totalChunks / (double) cyCount));
                    if (horiz > 0 && horiz * horiz * cyCount == totalChunks) {
                        cxCount = horiz;
                        czCount = horiz;
                    }
                }
                if (cxCount > 0 && cyCount > 0 && czCount > 0) {
                    this.purefps$ensureBfsCapacity(totalChunks);
                    int colCount = cxCount * czCount;
                    this.purefps$ensureColumnFrustumCapacity(colCount);

                    boolean wantPaddedFrustum = PureFPSConfig.enabled
                            && PureFPSConfig.lazyTerrainSetup
                            && !freelookActive
                            && !snaplookActive
                            && (rawMovedOrRotated || eyeChanged || forcePaddedRefresh);
                    boolean hasHierFrustum = this.purefps$extractBfsFrustumPlanes(
                            camera, wantPaddedFrustum, this.purefps$bfsFrustumOrigin
                    );
                    float[] bfsPlanes = this.purefps$bfsPlanes;
                    double fOriginX = hasHierFrustum ? this.purefps$bfsFrustumOrigin[0] : 0.0D;
                    double fOriginY = hasHierFrustum ? this.purefps$bfsFrustumOrigin[1] : 0.0D;
                    double fOriginZ = hasHierFrustum ? this.purefps$bfsFrustumOrigin[2] : 0.0D;
                    int[] colFrustumStamp = this.purefps$colFrustumStamp;
                    byte[] colFrustumState = this.purefps$colFrustumState;
                    int[] colFrustumX = this.purefps$colFrustumX;
                    int[] colFrustumZ = this.purefps$colFrustumZ;
                    int colStamp = 0;
                    if (hasHierFrustum) {
                        colStamp = ++this.purefps$colCurrentStamp;
                        if (colStamp == 0 || colStamp == Integer.MIN_VALUE) {
                            Arrays.fill(colFrustumStamp, 0);
                            this.purefps$colCurrentStamp = 1;
                            colStamp = 1;
                        }
                    }

                    bfsNextUpdates = (prevUpdates == this.purefps$chunksToUpdateA)
                            ? this.purefps$chunksToUpdateB
                            : this.purefps$chunksToUpdateA;
                    bfsNextUpdates.clear();
                    bfsFoldedDirtyScan = true;

                    int[] visited = this.purefps$visitedStamp;
                    int stamp = ++this.purefps$currentStamp;
                    if (stamp == 0 || stamp == Integer.MIN_VALUE) {
                        Arrays.fill(visited, 0);
                        this.purefps$currentStamp = 1;
                        stamp = 1;
                    }
                    int[] renderedStamp = this.purefps$renderedStamp;
                    int visStamp = ++this.purefps$renderedCurrentStamp;
                    if (visStamp == 0 || visStamp == Integer.MIN_VALUE) {
                        Arrays.fill(renderedStamp, 0);
                        this.purefps$renderedCurrentStamp = 1;
                        visStamp = 1;
                    }
                    this.purefps$renderedCxCount = cxCount;
                    this.purefps$renderedCyCount = cyCount;
                    this.purefps$renderedCzCount = czCount;

                    CompiledChunk[] slotCompiledRef = this.purefps$slotCompiledRef;
                    long[] slotVisMask64 = this.purefps$slotVisMask64;
                    byte[] slotLayerMask = this.purefps$slotLayerMask;

                    RenderChunk[] poolChunks = this.purefps$poolChunks;
                    byte[] poolFacingOrd = this.purefps$poolFacingOrd;
                    byte[] poolFacingMask = this.purefps$poolFacingMask;
                    int[] poolCounter = this.purefps$poolCounter;
                    int[] poolCx = this.purefps$poolCx;
                    int[] poolCy = this.purefps$poolCy;
                    int[] poolCz = this.purefps$poolCz;
                    int[] poolX = this.purefps$poolX;
                    int[] poolY = this.purefps$poolY;
                    int[] poolZ = this.purefps$poolZ;
                    int[] poolFlat = this.purefps$poolFlat;
                    int[] queue = this.purefps$bfsQueue;

                    int head = 0;
                    int tail = 0;
                    int poolUsed = 0;
                    boolean renderChunksMany = this.mc.renderChunksMany;

                    if (startChunk != null) {
                        boolean cameraEnclosed = false;
                        // Ne JAMAIS muter le Set retourné par getVisibleFacings (cache purefps$visCacheResult)
                        Set<EnumFacing> visSet = this.getVisibleFacings(eyePos);
                        int visSize = visSet.size();
                        if (visSize == 1) {
                            Vector3f viewVec = this.getViewVector(viewEntity, partialTicks);
                            EnumFacing oppViewFacing = EnumFacing.getFacingFromVector(viewVec.x, viewVec.y, viewVec.z).getOpposite();
                            if (visSet.contains(oppViewFacing)) {
                                visSize = 0;
                            }
                        }
                        if (visSize == 0) {
                            cameraEnclosed = true;
                        }

                        if (cameraEnclosed && !playerSpectator) {
                            startChunk.setFrameIndex(frameCount);
                            BlockPos sp = startChunk.getPosition();
                            if (sp != null) {
                                int scy = sp.getY() >> 4;
                                if (scy >= 0 && scy < cyCount) {
                                    int scx = (sp.getX() >> 4) % cxCount;
                                    if (scx < 0) {
                                        scx += cxCount;
                                    }
                                    int scz = (sp.getZ() >> 4) % czCount;
                                    if (scz < 0) {
                                        scz += czCount;
                                    }
                                    int sFlat = (scz * cyCount + scy) * cxCount + scx;
                                    if (sFlat >= 0 && sFlat < totalChunks) {
                                        renderedStamp[sFlat] = visStamp;
                                    }
                                }
                            }
                            infos.add(this.purefps$acquireRenderInfo(0, startChunk, -1, 0));
                            this.purefps$partitionChunkIntoLayers(startChunk);
                            if (startChunk.isNeedsUpdate() || (!prevEmpty && prevUpdates.contains(startChunk))) {
                                bfsFoundDirty = true;
                                this.displayListEntitiesDirty = true;
                                if (!asyncOnly) {
                                    this.mc.mcProfiler.startSection("build near");
                                    this.renderDispatcher.updateChunkNow(startChunk);
                                    startChunk.setNeedsUpdate(false);
                                    this.purefps$layerListsDirty = true;
                                    this.purefps$layerListsRevision++;
                                    this.mc.mcProfiler.endSection();
                                } else {
                                    bfsNextUpdates.add(startChunk);
                                }
                            }
                            poolChunks[0] = startChunk;
                            poolUsed = 1;
                            wantPaddedFrustum = false;
                        } else {
                            if (playerSpectator && this.theWorld.getBlockState(eyePos).getBlock().isOpaqueCube()) {
                                renderChunksMany = false;
                            }
                            BlockPos sp = startChunk.getPosition();
                            int sx = sp.getX();
                            int sy = sp.getY();
                            int sz = sp.getZ();
                            int scx = (sx >> 4) % cxCount;
                            if (scx < 0) {
                                scx += cxCount;
                            }
                            int scy = sy >> 4;
                            int scz = (sz >> 4) % czCount;
                            if (scz < 0) {
                                scz += czCount;
                            }
                            int sFlat = -1;
                            if (scy >= 0 && scy < cyCount) {
                                int cand = (scz * cyCount + scy) * cxCount + scx;
                                if (cand >= 0 && cand < totalChunks) {
                                    visited[cand] = stamp;
                                    sFlat = cand;
                                }
                            }
                            startChunk.setFrameIndex(frameCount);
                            int slot = poolUsed++;
                            poolChunks[slot] = startChunk;
                            poolFacingOrd[slot] = -1;
                            poolFacingMask[slot] = 0;
                            poolCounter[slot] = 0;
                            poolCx[slot] = scx;
                            poolCy[slot] = scy;
                            poolCz[slot] = scz;
                            poolX[slot] = sx;
                            poolY[slot] = sy;
                            poolZ[slot] = sz;
                            poolFlat[slot] = sFlat;
                            queue[tail++] = slot;
                        }
                    } else {
                        int startY = eyeY > 0 ? 248 : 8;
                        for (int k = -rd; k <= rd; k++) {
                            int wx = (k << 4) + 8;
                            for (int l = -rd; l <= rd; l++) {
                                int wz = (l << 4) + 8;
                                RenderChunk rc = fastFrustum.purefps$getRenderChunk(wx, startY, wz);
                                if (rc == null || !camera.isBoundingBoxInFrustum(rc.boundingBox)) {
                                    continue;
                                }
                                BlockPos p = rc.getPosition();
                                int px = p.getX();
                                int py = p.getY();
                                int pz = p.getZ();
                                int cx = (px >> 4) % cxCount;
                                if (cx < 0) {
                                    cx += cxCount;
                                }
                                int cy = py >> 4;
                                int cz = (pz >> 4) % czCount;
                                if (cz < 0) {
                                    cz += czCount;
                                }
                                if (cy < 0 || cy >= cyCount) {
                                    continue;
                                }
                                int fIdx = (cz * cyCount + cy) * cxCount + cx;
                                if (fIdx < 0 || fIdx >= totalChunks || visited[fIdx] == stamp) {
                                    continue;
                                }
                                visited[fIdx] = stamp;
                                rc.setFrameIndex(frameCount);
                                int slot = poolUsed++;
                                poolChunks[slot] = rc;
                                poolFacingOrd[slot] = -1;
                                poolFacingMask[slot] = 0;
                                poolCounter[slot] = 0;
                                poolCx[slot] = cx;
                                poolCy[slot] = cy;
                                poolCz[slot] = cz;
                                poolX[slot] = px;
                                poolY[slot] = py;
                                poolZ[slot] = pz;
                                poolFlat[slot] = fIdx;
                                queue[tail++] = slot;
                            }
                        }
                    }

                    int maxDist = rd << 4;
                    MixinBridges.FastFrustumAccess fastFrustumCam =
                            (camera instanceof MixinBridges.FastFrustumAccess) ? (MixinBridges.FastFrustumAccess) camera : null;
                    byte[] oppMaskLut = PUREFPS_OPPOSITE_MASK_LUT;
                    int[] oppOrd = PUREFPS_OPPOSITE_ORD;
                    int[] stepX = PUREFPS_STEP_X;
                    int[] stepY = PUREFPS_STEP_Y;
                    int[] stepZ = PUREFPS_STEP_Z;
                    int[] offX16 = PUREFPS_OFFSET_X16;
                    int[] offY16 = PUREFPS_OFFSET_Y16;
                    int[] offZ16 = PUREFPS_OFFSET_Z16;
                    CompiledChunk emptyOpenCc = SmartChunkUpdateScheduler.EMPTY_OPEN_COMPILED_CHUNK;

                    while (head < tail) {
                        int slot = queue[head++];
                        RenderChunk rc = poolChunks[slot];
                        int fOrd = poolFacingOrd[slot];
                        int parentMask = poolFacingMask[slot] & 0x3F;
                        int parentCounter = poolCounter[slot];
                        int cx = poolCx[slot];
                        int cy = poolCy[slot];
                        int cz = poolCz[slot];
                        int rcx = poolX[slot];
                        int rcy = poolY[slot];
                        int rcz = poolZ[slot];
                        int flat = poolFlat[slot];

                        infos.add(this.purefps$acquireRenderInfo(slot, rc, fOrd, parentCounter));
                        if (flat >= 0 && flat < totalChunks) {
                            renderedStamp[flat] = visStamp;
                        }

                        // Lookup visMask64 + layerMask en O(1) (0 BitSet.get(), 0 quadruple isLayerEmpty())
                        CompiledChunk compiled = rc.getCompiledChunk();
                        long visMask;
                        int lm;
                        if (compiled == emptyOpenCc) {
                            visMask = PUREFPS_ALL_VIS_MASK64;
                            lm = 0;
                        } else if (compiled == null || compiled == CompiledChunk.DUMMY) {
                            visMask = 0L;
                            lm = 0;
                        } else if (flat >= 0 && flat < totalChunks) {
                            if (slotCompiledRef[flat] != compiled) {
                                this.purefps$refreshSlotCompiledCache(flat, compiled);
                            }
                            visMask = slotVisMask64[flat];
                            lm = slotLayerMask[flat] & 0xFF;
                        } else {
                            this.purefps$partitionChunkIntoLayers(rc);
                            visMask = -1L;
                            lm = 0;
                        }
                        if (lm != 0) {
                            this.purefps$partitionChunkByMask(rc, lm);
                        }

                        // Scan dirty replié dans la passe BFS unique (supprime la 2e boucle sur 4500-6000 renderInfos)
                        if (rc.isNeedsUpdate() || (!prevEmpty && prevUpdates.contains(rc))) {
                            bfsFoundDirty = true;
                            this.displayListEntitiesDirty = true;
                            boolean buildNear = false;
                            if (!asyncOnly
                                    && Math.abs(camChunkX - rcx) <= 16
                                    && Math.abs(camChunkY - rcy) <= 16
                                    && Math.abs(camChunkZ - rcz) <= 16) {
                                buildNear = true;
                            }
                            if (buildNear) {
                                this.mc.mcProfiler.startSection("build near");
                                this.renderDispatcher.updateChunkNow(rc);
                                rc.setNeedsUpdate(false);
                                this.purefps$layerListsDirty = true;
                                this.purefps$layerListsRevision++;
                                this.mc.mcProfiler.endSection();
                            } else {
                                bfsNextUpdates.add(rc);
                            }
                        }

                        int allowedDirs = 0x3F;
                        if (renderChunksMany) {
                            allowedDirs &= ~(oppMaskLut[parentMask] & 0x3F);
                            if (fOrd >= 0) {
                                if (visMask == -1L) {
                                    // Fallback rare si flat hors bornes
                                    EnumFacing parentOpp = PUREFPS_OPPOSITE_FACINGS[fOrd];
                                    int fallbackDirs = 0;
                                    EnumFacing[] facings = WorldLookupCaches.FACINGS;
                                    for (int f = 0; f < 6; f++) {
                                        if ((allowedDirs & (1 << f)) != 0 && compiled.isVisible(parentOpp, facings[f])) {
                                            fallbackDirs |= (1 << f);
                                        }
                                    }
                                    allowedDirs = fallbackDirs;
                                } else {
                                    allowedDirs &= (int) ((visMask >>> (oppOrd[fOrd] * 6)) & 0x3FL);
                                }
                            }
                        }

                        for (int rem = allowedDirs; rem != 0; rem &= (rem - 1)) {
                            int f = Integer.numberOfTrailingZeros(rem);
                            int ny = rcy + offY16[f];
                            if (ny < 0 || ny >= 256) {
                                continue;
                            }
                            int nx = rcx + offX16[f];
                            if (Math.abs(camChunkX - nx) > maxDist) {
                                continue;
                            }
                            int nz = rcz + offZ16[f];
                            if (Math.abs(camChunkZ - nz) > maxDist) {
                                continue;
                            }
                            int ncy = cy + stepY[f];
                            if (ncy < 0 || ncy >= cyCount) {
                                continue;
                            }
                            int ncx = cx + stepX[f];
                            if (ncx < 0) {
                                ncx += cxCount;
                            } else if (ncx >= cxCount) {
                                ncx -= cxCount;
                            }
                            int ncz = cz + stepZ[f];
                            if (ncz < 0) {
                                ncz += czCount;
                            } else if (ncz >= czCount) {
                                ncz -= czCount;
                            }
                            int nFlat = (ncz * cyCount + ncy) * cxCount + ncx;
                            if (nFlat < 0 || nFlat >= totalChunks || visited[nFlat] == stamp) {
                                continue;
                            }
                            if (hasHierFrustum) {
                                // Culling hiérarchique 3-états par colonne 16x256x16 (0=OUTSIDE, 1=INTERSECT, 2=INSIDE) :
                                // rejette ou accepte les 16 sous-chunks Y en 1 accès L1 sans toucher RenderChunk/boundingBox.
                                int colIdx = ncz * cxCount + ncx;
                                int colState;
                                if (colFrustumStamp[colIdx] == colStamp
                                        && colFrustumX[colIdx] == nx
                                        && colFrustumZ[colIdx] == nz) {
                                    colState = colFrustumState[colIdx];
                                } else {
                                    float cx1 = (float) ((double) nx - fOriginX);
                                    float cy1 = (float) (-fOriginY);
                                    float cz1 = (float) ((double) nz - fOriginZ);
                                    colState = purefps$classifyBox3State(
                                            bfsPlanes,
                                            cx1, cy1, cz1,
                                            cx1 + 16.0F, cy1 + 256.0F, cz1 + 16.0F
                                    );
                                    colFrustumStamp[colIdx] = colStamp;
                                    colFrustumX[colIdx] = nx;
                                    colFrustumZ[colIdx] = nz;
                                    colFrustumState[colIdx] = (byte) colState;
                                }
                                if (colState == 0) {
                                    visited[nFlat] = stamp;
                                    continue;
                                }
                                if (colState == 1) {
                                    float sx1 = (float) ((double) nx - fOriginX);
                                    float sy1 = (float) ((double) ny - fOriginY);
                                    float sz1 = (float) ((double) nz - fOriginZ);
                                    if (!purefps$isBoxInPlanes(
                                            bfsPlanes,
                                            sx1, sy1, sz1,
                                            sx1 + 16.0F, sy1 + 16.0F, sz1 + 16.0F)) {
                                        visited[nFlat] = stamp;
                                        continue;
                                    }
                                }
                                RenderChunk neighbor = chunks[nFlat];
                                if (neighbor == null) {
                                    continue;
                                }
                                BlockPos np = neighbor.getPosition();
                                if (np == null || np.getX() != nx || np.getY() != ny || np.getZ() != nz) {
                                    continue;
                                }
                                visited[nFlat] = stamp;
                                if (!neighbor.setFrameIndex(frameCount)) {
                                    continue;
                                }
                                int nSlot = poolUsed++;
                                poolChunks[nSlot] = neighbor;
                                poolFacingOrd[nSlot] = (byte) f;
                                poolFacingMask[nSlot] = (byte) (parentMask | (1 << f));
                                poolCounter[nSlot] = parentCounter + 1;
                                poolCx[nSlot] = ncx;
                                poolCy[nSlot] = ncy;
                                poolCz[nSlot] = ncz;
                                poolX[nSlot] = nx;
                                poolY[nSlot] = ny;
                                poolZ[nSlot] = nz;
                                poolFlat[nSlot] = nFlat;
                                queue[tail++] = nSlot;
                                continue;
                            }
                            RenderChunk neighbor = chunks[nFlat];
                            if (neighbor == null) {
                                continue;
                            }
                            BlockPos np = neighbor.getPosition();
                            if (np == null || np.getX() != nx || np.getY() != ny || np.getZ() != nz) {
                                continue;
                            }
                            visited[nFlat] = stamp;
                            if (!neighbor.setFrameIndex(frameCount)) {
                                continue;
                            }
                            boolean inFrustum;
                            AxisAlignedBB bb = neighbor.boundingBox;
                            if (fastFrustumCam != null && bb != null) {
                                inFrustum = fastFrustumCam.purefps$isSphereOrBoxInFrustum(bb.minX, bb.minY, bb.minZ, bb.maxX, bb.maxY, bb.maxZ);
                            } else {
                                inFrustum = camera.isBoundingBoxInFrustum(bb);
                            }
                            if (!inFrustum) {
                                continue;
                            }
                            int nSlot = poolUsed++;
                            poolChunks[nSlot] = neighbor;
                            poolFacingOrd[nSlot] = (byte) f;
                            poolFacingMask[nSlot] = (byte) (parentMask | (1 << f));
                            poolCounter[nSlot] = parentCounter + 1;
                            poolCx[nSlot] = ncx;
                            poolCy[nSlot] = ncy;
                            poolCz[nSlot] = ncz;
                            poolX[nSlot] = nx;
                            poolY[nSlot] = ny;
                            poolZ[nSlot] = nz;
                            poolFlat[nSlot] = nFlat;
                            queue[tail++] = nSlot;
                        }
                    }

                    if (hasHierFrustum && wantPaddedFrustum) {
                        this.purefps$lastBfsPadded = true;
                        this.purefps$bfsAnchorX = interpX;
                        this.purefps$bfsAnchorY = interpY;
                        this.purefps$bfsAnchorZ = interpZ;
                        this.purefps$bfsAnchorYaw = viewEntity.rotationYaw;
                        this.purefps$bfsAnchorPitch = viewEntity.rotationPitch;
                        this.purefps$bfsLastNs = System.nanoTime();
                    } else {
                        this.purefps$lastBfsPadded = false;
                    }

                    if (poolUsed > this.purefps$poolHighWater) {
                        this.purefps$poolHighWater = poolUsed;
                    }
                    int finalInfoCount = infos.size();
                    this.purefps$renderedSourceRef = infos;
                    this.purefps$renderedInfoSize = finalInfoCount;
                    this.purefps$layerListsSourceRef = infos;
                    this.purefps$layerListsInfoSize = finalInfoCount;
                    this.purefps$layerListsDirty = false;
                }
            }
        }

        if (this.debugFixTerrainFrustum) {
            this.fixTerrainFrustum(interpX, interpY, interpZ);
            this.debugFixTerrainFrustum = false;
        }

        int terrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
        if (terrainRev != this.purefps$lastScanTerrainRev) {
            this.purefps$anyChunkDirtySinceLastScan = true;
            this.purefps$lastScanTerrainRev = terrainRev;
        }

        if (bfsFoldedDirtyScan) {
            if (!asyncOnly) {
                this.renderDispatcher.clearChunkUpdates();
            }
            if (!prevEmpty) {
                bfsNextUpdates.addAll(prevUpdates);
            }
            this.chunksToUpdate = bfsNextUpdates;
            this.purefps$anyChunkDirtySinceLastScan = bfsFoundDirty || !bfsNextUpdates.isEmpty();
            this.purefps$lastScanTerrainRev = terrainRev;
        } else {
            boolean canSkipDirtyScan = PureFPSConfig.enabled
                    && !this.purefps$anyChunkDirtySinceLastScan
                    && prevEmpty
                    && !bfsRan
                    && !this.displayListEntitiesDirty
                    && ((++this.purefps$cleanScanSkipCounter & 63) != 0);

            if (!canSkipDirtyScan) {
                // Ne JAMAIS purger queueChunkUpdates en mode multi-thread 360° (détruirait les tâches pré-bake 360° en file)
                if (!asyncOnly) {
                    this.renderDispatcher.clearChunkUpdates();
                }
                LinkedHashSet<RenderChunk> nextUpdates = (prevUpdates == this.purefps$chunksToUpdateA)
                        ? this.purefps$chunksToUpdateB
                        : this.purefps$chunksToUpdateA;
                nextUpdates.clear();
                this.chunksToUpdate = nextUpdates;

                List<?> activeInfos = this.renderInfos;
                int activeCount = activeInfos != null ? activeInfos.size() : 0;
                boolean foundDirty = false;

                for (int i = 0; i < activeCount; i++) {
                    Object infoObj = activeInfos.get(i);
                    if (infoObj == null) {
                        continue;
                    }
                    RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
                    if (rc == null) {
                        continue;
                    }
                    if (rc.isNeedsUpdate() || (!prevEmpty && prevUpdates.contains(rc))) {
                        foundDirty = true;
                        this.displayListEntitiesDirty = true;
                        boolean buildNear = false;
                        if (!asyncOnly) {
                            BlockPos rcPos = rc.getPosition();
                            if (rcPos != null
                                    && Math.abs(camChunkX - rcPos.getX()) <= 16
                                    && Math.abs(camChunkY - rcPos.getY()) <= 16
                                    && Math.abs(camChunkZ - rcPos.getZ()) <= 16) {
                                buildNear = true;
                            }
                        }
                        if (buildNear) {
                            this.mc.mcProfiler.startSection("build near");
                            this.renderDispatcher.updateChunkNow(rc);
                            rc.setNeedsUpdate(false);
                            this.purefps$layerListsDirty = true;
                            this.purefps$layerListsRevision++;
                            this.mc.mcProfiler.endSection();
                        } else {
                            nextUpdates.add(rc);
                        }
                    }
                }

                if (!prevEmpty) {
                    nextUpdates.addAll(prevUpdates);
                }
                this.purefps$anyChunkDirtySinceLastScan = foundDirty || !nextUpdates.isEmpty();
                this.purefps$lastScanTerrainRev = terrainRev;
            }
        }
        this.mc.mcProfiler.endSection();
        } finally {
            FrameCost.end(FrameCost.VISIBILITY, purefps$costStart);
            if (LiveFrameProfiler.ENABLED) {
                LiveFrameProfiler.addSetupTerrainNs(System.nanoTime() - purefps$profStart);
                LiveFrameProfiler.setChunksRendered(this.renderInfos != null ? this.renderInfos.size() : 0);
            }
        }
    }

    /**
     * @author MashClient
     * @reason Collecte pass-1 réutilisable (early-out O(1) en pass 1), boucles indexées zéro-Iterator
     *         via MixinClassInheritanceMultiMapAccessor, batching ombres/nametags/TNT/polices intégré,
     *         WorldLookupCaches.acquirePos et saut de pre/postRenderDamagedBlocks quand vide.
     */
    @Overwrite
    public void renderEntities(Entity renderViewEntity, ICamera camera, float partialTicks) {
        int pass = MinecraftForgeClient.getRenderPass();
        if (this.renderEntitiesStartupCounter > 0) {
            if (pass > 0) {
                return;
            }
            this.renderEntitiesStartupCounter--;
            return;
        }

        if (pass == 1
                && this.purefps$pass1Entities.isEmpty()
                && this.purefps$pass1TileEntities.isEmpty()
                && !this.purefps$hasPass1Weather
                && this.damagedBlocks.isEmpty()
                && !this.isRenderEntityOutlines()) {
            return;
        }

        // Barrière de sécurité : garantit glUseProgram(0) avant toute passe entités/ombres/nametags
        TerrainShaderProgram.endOpaqueTerrainPass();

        long purefps$costStart = FrameCost.start();
        OcclusionCuller.setActiveCamera(camera);
        WorldClient worldCheck = this.theWorld;
        boolean hasAnyEntities = (pass == 0)
                ? (worldCheck != null && !worldCheck.getLoadedEntityList().isEmpty())
                : !this.purefps$pass1Entities.isEmpty();
        if (hasAnyEntities && PureFPSConfig.enabled && (PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)) {
            FastNametagRenderer.beginBatch();
        } else if (FastNametagRenderer.isBatchActive()) {
            FastNametagRenderer.clearBatch();
        }
        if (hasAnyEntities && PureFPSConfig.enabled && MashFlags.tntTimerEnabled) {
            TntTimerRenderer.beginBatch();
        } else if (TntTimerRenderer.isBatchActive()) {
            TntTimerRenderer.clearBatch();
        }
        if (pass == 0) {
            this.purefps$pass1Entities.clear();
            this.purefps$pass1TileEntities.clear();
            this.purefps$hasPass1Weather = false;
            if (hasAnyEntities) {
                EntityShadowBatcher.beginFrame();
            }
        }
        long purefps$profEntStart = 0L;
        boolean purefps$profEntRecorded = false;

        try {
            WorldClient world = this.theWorld;
            Minecraft minecraft = this.mc;
            RenderManager rm = this.renderManager;
            double viewX = renderViewEntity.prevPosX + (renderViewEntity.posX - renderViewEntity.prevPosX) * (double) partialTicks;
            double viewY = renderViewEntity.prevPosY + (renderViewEntity.posY - renderViewEntity.prevPosY) * (double) partialTicks;
            double viewZ = renderViewEntity.prevPosZ + (renderViewEntity.posZ - renderViewEntity.prevPosZ) * (double) partialTicks;

            world.theProfiler.startSection("prepare");
            TileEntityRendererDispatcher teDispatcher = TileEntityRendererDispatcher.instance;
            Entity activeViewEntity = minecraft.getRenderViewEntity();
            teDispatcher.cacheActiveRenderInfo(world, minecraft.getTextureManager(), minecraft.fontRendererObj, activeViewEntity, partialTicks);
            rm.cacheActiveRenderInfo(world, minecraft.fontRendererObj, activeViewEntity, minecraft.pointedEntity, minecraft.gameSettings, partialTicks);

            if (pass == 0) {
                this.countEntitiesTotal = 0;
                this.countEntitiesRendered = 0;
                this.countEntitiesHidden = 0;
            }

            double playerX = activeViewEntity.lastTickPosX + (activeViewEntity.posX - activeViewEntity.lastTickPosX) * (double) partialTicks;
            double playerY = activeViewEntity.lastTickPosY + (activeViewEntity.posY - activeViewEntity.lastTickPosY) * (double) partialTicks;
            double playerZ = activeViewEntity.lastTickPosZ + (activeViewEntity.posZ - activeViewEntity.lastTickPosZ) * (double) partialTicks;
            TileEntityRendererDispatcher.staticPlayerX = playerX;
            TileEntityRendererDispatcher.staticPlayerY = playerY;
            TileEntityRendererDispatcher.staticPlayerZ = playerZ;
            rm.setRenderPosition(playerX, playerY, playerZ);
            minecraft.entityRenderer.enableLightmap();

            world.theProfiler.endStartSection("global");
            List<Entity> loadedEntities = world.getLoadedEntityList();
            if (pass == 0) {
                this.countEntitiesTotal = loadedEntities.size();
            }

            if (pass == 0 || this.purefps$hasPass1Weather) {
                List<Entity> weatherEffects = world.weatherEffects;
                int weatherCount = weatherEffects.size();
                for (int i = 0; i < weatherCount; i++) {
                    Entity weather = weatherEffects.get(i);
                    if (pass == 0 && weather.shouldRenderInPass(1)) {
                        this.purefps$hasPass1Weather = true;
                    }
                    if (!weather.shouldRenderInPass(pass)) {
                        continue;
                    }
                    this.countEntitiesRendered++;
                    if (weather.isInRangeToRender3d(viewX, viewY, viewZ)) {
                        rm.renderEntitySimple(weather, partialTicks);
                    }
                }
            }

            boolean isSleeping = activeViewEntity instanceof EntityLivingBase && ((EntityLivingBase) activeViewEntity).isPlayerSleeping();
            boolean isFirstPerson = minecraft.gameSettings.thirdPersonView == 0;
            Entity player = minecraft.thePlayer;

            // Vraie position caméra (yeux en 1re personne ; position caméra réelle ActiveRenderInfo en F5/Freelook)
            double camX = viewX;
            double camY = viewY + (double) renderViewEntity.getEyeHeight();
            double camZ = viewZ;
            if (!isFirstPerson || MashFlags.freelookActive || MashFlags.snaplookActive) {
                Vec3 camOff = ActiveRenderInfo.getPosition();
                if (camOff != null
                        && Double.isFinite(camOff.xCoord)
                        && Double.isFinite(camOff.yCoord)
                        && Double.isFinite(camOff.zCoord)) {
                    camX = viewX + camOff.xCoord;
                    camY = viewY + camOff.yCoord;
                    camZ = viewZ + camOff.zCoord;
                }
            }

            if (this.isRenderEntityOutlines()) {
                GlStateManager.depthFunc(519);
                GlStateManager.disableFog();
                this.entityOutlineFramebuffer.framebufferClear();
                this.entityOutlineFramebuffer.bindFramebuffer(false);
                world.theProfiler.endStartSection("entityOutlines");
                RenderHelper.disableStandardItemLighting();
                rm.setRenderOutlines(true);

                int loadedCount = loadedEntities.size();
                for (int i = 0; i < loadedCount; i++) {
                    Entity entity = loadedEntities.get(i);
                    if (!entity.shouldRenderInPass(pass)) {
                        continue;
                    }
                    boolean inRangeAndVisible = entity.isInRangeToRender3d(viewX, viewY, viewZ)
                            && (entity.ignoreFrustumCheck || camera.isBoundingBoxInFrustum(entity.getEntityBoundingBox()) || entity.riddenByEntity == player)
                            && entity instanceof EntityPlayer;
                    if ((entity != activeViewEntity || !isFirstPerson || isSleeping) && inRangeAndVisible) {
                        rm.renderEntitySimple(entity, partialTicks);
                    }
                }

                rm.setRenderOutlines(false);
                RenderHelper.enableStandardItemLighting();
                GlStateManager.depthMask(false);
                this.entityOutlineShader.loadShaderGroup(partialTicks);
                GlStateManager.enableLighting();
                GlStateManager.depthMask(true);
                minecraft.getFramebuffer().bindFramebuffer(false);
                GlStateManager.enableFog();
                GlStateManager.enableBlend();
                GlStateManager.enableColorMaterial();
                GlStateManager.depthFunc(515);
                GlStateManager.enableDepth();
                GlStateManager.enableAlpha();
            }

            world.theProfiler.endStartSection("entities");
            purefps$profEntStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
            MixinBridges.FastFrustumAccess fastFrustumCam =
                    (camera instanceof MixinBridges.FastFrustumAccess) ? (MixinBridges.FastFrustumAccess) camera : null;
            boolean isSpectator = (player instanceof EntityPlayer) && ((EntityPlayer) player).isSpectator();
            // Garde 1-par-frame sur les 4 ListenerList Forge RenderLivingEvent (évite ~600 lookups/frame sur les ArmorStands)
            boolean hasForgeLivingListeners = purefps$hasForgeRenderLivingOrSpecialsListeners();
            boolean allowFastInvisibleStand = PureFPSConfig.enabled
                    && PureFPSConfig.fastArmorStands
                    && !isSpectator
                    && !hasForgeLivingListeners
                    && !MashFlags.hitboxEnabled
                    && !rm.isDebugBoundingBox();
            boolean directFastStandPass0 = allowFastInvisibleStand
                    && !PureFPSConfig.entityOcclusionCulling
                    && !PureFPSConfig.entityDistanceCulling;
            boolean fastStandNametagsAllowed = PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags;
            FontRenderer standFont = rm.getFontRenderer();
            if (standFont == null) {
                standFont = minecraft.fontRendererObj;
            }
            int standScoreboardRev = FastScoreboardRenderer.getRevisionForTest();

            if (pass == 0) {
                List<?> infos = this.renderInfos;
                int infoCount = infos != null ? infos.size() : 0;
                ViewFrustum vf = this.viewFrustum;
                RenderChunk[] chunks = vf != null ? vf.renderChunks : null;
                boolean hasStampGrid = false;
                if (infoCount > 0 && chunks != null && chunks.length > 0) {
                    if (infos != this.purefps$renderedSourceRef
                            || infoCount != this.purefps$renderedInfoSize
                            || this.purefps$renderedCxCount <= 0
                            || this.purefps$renderedCyCount <= 0
                            || this.purefps$renderedCzCount <= 0
                            || this.purefps$renderedCxCount * this.purefps$renderedCyCount * this.purefps$renderedCzCount != chunks.length) {
                        hasStampGrid = this.purefps$rebuildVisibleChunkMarks(infos, infoCount);
                    } else {
                        hasStampGrid = true;
                    }
                }
                int[] renderedStamp = this.purefps$renderedStamp;
                int visStamp = this.purefps$renderedCurrentStamp;
                int cxCount = this.purefps$renderedCxCount;
                int cyCount = this.purefps$renderedCyCount;
                int czCount = this.purefps$renderedCzCount;
                boolean optEnabled = PureFPSConfig.enabled;
                boolean preDistCull = optEnabled && PureFPSConfig.entityDistanceCulling && PureFPSConfig.maxEntityRenderDistance > 0;
                int cfgMaxEntDist = PureFPSConfig.maxEntityRenderDistance;
                // Marge +4 blocs au-dessus de maxEntityRenderDistance pour préserver l'hystérésis LOD de MixinRenderManager
                double nonPlayerPreDist = (double) (cfgMaxEntDist + 4);
                double nonPlayerPreDistSq = nonPlayerPreDist * nonPlayerPreDist;
                double playerPreDist = (double) (Math.max(cfgMaxEntDist, 48) + 4);
                double playerPreDistSq = playerPreDist * playerPreDist;
                boolean fastStands = optEnabled && PureFPSConfig.fastArmorStands;
                int loadedCount = loadedEntities.size();
                for (int i = 0; i < loadedCount; i++) {
                    Entity entity = loadedEntities.get(i);
                    if (entity == null) {
                        continue;
                    }
                    boolean forceCheck = entity.ignoreFrustumCheck
                            || entity == activeViewEntity
                            || entity.riddenByEntity == player;
                    boolean inLoaded = entity.addedToChunk
                            || entity == activeViewEntity
                            || entity.riddenByEntity == player
                            || entity.posY < 0.0D
                            || entity.posY >= 256.0D;
                    if (!inLoaded) {
                        continue;
                    }
                    int standKind = -1;
                    if (fastStands && entity instanceof EntityArmorStand) {
                        if (entity instanceof EntityModelBatcher.ArmorStandStateCache) {
                            standKind = ((EntityModelBatcher.ArmorStandStateCache) entity).purefps$getArmorStandKind();
                        }
                    }
                    if (!forceCheck) {
                        // Pré-filtrage O(1) ArmorStand 100 % vide via ArmorStandStateCache 2-bits (0 boucle inventaire)
                        if (fastStands && entity instanceof EntityArmorStand) {
                            if (standKind >= 0) {
                                if (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER
                                        && !isSpectator
                                        && !entity.isBurning()
                                        && entity.riddenByEntity == null
                                        && entity.ridingEntity == null) {
                                    PureFPSConfig.frameEntitiesAccumulator++;
                                    continue;
                                }
                            } else if (OcclusionCuller.isInvisibleEmptyArmorStand(entity)) {
                                PureFPSConfig.frameEntitiesAccumulator++;
                                continue;
                            }
                        }
                        if (preDistCull && !(entity instanceof EntityWitherSkull) && !OcclusionCuller.isCriticalEntity(entity, activeViewEntity)) {
                            double edx = entity.posX - camX;
                            double edy = entity.posY - camY;
                            double edz = entity.posZ - camZ;
                            double limitSq = (entity instanceof EntityPlayer) ? playerPreDistSq : nonPlayerPreDistSq;
                            if (edx * edx + edy * edy + edz * edz > limitSq) {
                                PureFPSConfig.frameEntitiesAccumulator++;
                                continue;
                            }
                        }
                        if (!hasStampGrid) {
                            continue;
                        }
                        AxisAlignedBB bb = entity.getEntityBoundingBox();
                        int minCx;
                        int maxCx;
                        int minCy;
                        int maxCy;
                        int minCz;
                        int maxCz;
                        if (bb != null) {
                            minCx = MathHelper.floor_double(bb.minX) >> 4;
                            maxCx = MathHelper.floor_double(bb.maxX) >> 4;
                            minCy = MathHelper.floor_double(bb.minY) >> 4;
                            maxCy = MathHelper.floor_double(bb.maxY) >> 4;
                            minCz = MathHelper.floor_double(bb.minZ) >> 4;
                            maxCz = MathHelper.floor_double(bb.maxZ) >> 4;
                        } else {
                            minCx = MathHelper.floor_double(entity.posX) >> 4;
                            maxCx = minCx;
                            minCy = MathHelper.floor_double(entity.posY) >> 4;
                            maxCy = MathHelper.floor_double(entity.posY + (double) entity.height) >> 4;
                            minCz = MathHelper.floor_double(entity.posZ) >> 4;
                            maxCz = minCz;
                        }
                        if (minCy < 0) {
                            minCy = 0;
                        } else if (minCy >= cyCount) {
                            minCy = cyCount - 1;
                        }
                        if (maxCy < 0) {
                            maxCy = 0;
                        } else if (maxCy >= cyCount) {
                            maxCy = cyCount - 1;
                        }
                        if (maxCy < minCy) {
                            maxCy = minCy;
                        }
                        boolean inVisibleSubchunk = false;
                        if (minCx == maxCx && minCy == maxCy && minCz == maxCz) {
                            // Fast-path mono-subchunk (~95 % des entités) : 1 seul lookup direct au lieu de 3 boucles
                            int cx = minCx % cxCount;
                            if (cx < 0) {
                                cx += cxCount;
                            }
                            int cz = minCz % czCount;
                            if (cz < 0) {
                                cz += czCount;
                            }
                            int flat = (cz * cyCount + minCy) * cxCount + cx;
                            if (flat >= 0 && flat < renderedStamp.length && renderedStamp[flat] == visStamp) {
                                RenderChunk rc = chunks[flat];
                                if (rc != null) {
                                    BlockPos rcPos = rc.getPosition();
                                    if (rcPos != null
                                            && rcPos.getX() == (minCx << 4)
                                            && rcPos.getY() == (minCy << 4)
                                            && rcPos.getZ() == (minCz << 4)) {
                                        inVisibleSubchunk = true;
                                    }
                                }
                            }
                        } else if ((maxCx - minCx) > 2 || (maxCz - minCz) > 2 || (maxCy - minCy) > 3) {
                            inVisibleSubchunk = true;
                        } else {
                            outerSubchunk:
                            for (int ecz = minCz; ecz <= maxCz; ecz++) {
                                int cz = ecz % czCount;
                                if (cz < 0) {
                                    cz += czCount;
                                }
                                int czBase = cz * cyCount;
                                int expectedZ = ecz << 4;
                                for (int ecx = minCx; ecx <= maxCx; ecx++) {
                                    int cx = ecx % cxCount;
                                    if (cx < 0) {
                                        cx += cxCount;
                                    }
                                    int expectedX = ecx << 4;
                                    for (int ecy = minCy; ecy <= maxCy; ecy++) {
                                        int flat = (czBase + ecy) * cxCount + cx;
                                        if (flat < 0 || flat >= renderedStamp.length || renderedStamp[flat] != visStamp) {
                                            continue;
                                        }
                                        RenderChunk rc = chunks[flat];
                                        if (rc == null) {
                                            continue;
                                        }
                                        BlockPos rcPos = rc.getPosition();
                                        if (rcPos != null
                                                && rcPos.getX() == expectedX
                                                && rcPos.getY() == (ecy << 4)
                                                && rcPos.getZ() == expectedZ) {
                                            inVisibleSubchunk = true;
                                            break outerSubchunk;
                                        }
                                    }
                                }
                            }
                        }
                        if (!inVisibleSubchunk) {
                            continue;
                        }
                    }
                    if (entity.shouldRenderInPass(1)) {
                        this.purefps$pass1Entities.add(entity);
                    }
                    if (!entity.shouldRenderInPass(0)) {
                        continue;
                    }
                    boolean skipFastStand = false;
                    // Fast-path direct O(1) pour ArmorStand hologramme invisible (état ArmorStandStateCache +
                    // garde ListenerList Forge 1/frame hissée : 0 Minecraft.getMinecraft(), 0 scan équipement, 0 lookup Forge)
                    if (directFastStandPass0 && entity instanceof EntityArmorStand) {
                        if (standKind >= 0) {
                            if (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM) {
                                if (fastStandNametagsAllowed
                                        && standFont != null
                                        && rm.livingPlayer != null
                                        && !entity.isBurning()
                                        && entity.riddenByEntity == null
                                        && entity.ridingEntity == null
                                        && this.purefps$tryRenderFastHologramStand(
                                                (EntityArmorStand) entity, rm, standFont, fastFrustumCam,
                                                camX, camY, camZ, partialTicks, standScoreboardRev)) {
                                    this.countEntitiesRendered++;
                                    continue;
                                }
                                skipFastStand = true;
                            } else if (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER) {
                                if (!entity.isBurning() && entity.riddenByEntity == null && entity.ridingEntity == null) {
                                    this.countEntitiesRendered++;
                                    continue;
                                }
                                skipFastStand = true;
                            } else {
                                skipFastStand = true;
                            }
                        } else if (entity.isInvisible()) {
                            if (FastNametagRenderer.tryFastRenderInvisibleArmorStand(
                                    (EntityArmorStand) entity, camX, camY, camZ, partialTicks)) {
                                this.countEntitiesRendered++;
                                continue;
                            }
                            skipFastStand = true;
                        }
                    } else if (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_HEAD_ONLY
                            || standKind == EntityModelBatcher.ArmorStandStateCache.KIND_FULL) {
                        skipFastStand = true;
                    }
                    this.purefps$renderSingleEntity(entity, rm, world, camera, player, activeViewEntity,
                            camX, camY, camZ, partialTicks,
                            isFirstPerson, isSleeping, false, allowFastInvisibleStand && !skipFastStand);
                }
            } else {
                int p1Count = this.purefps$pass1Entities.size();
                for (int i = 0; i < p1Count; i++) {
                    Entity entity = this.purefps$pass1Entities.get(i);
                    if (entity == null || !entity.shouldRenderInPass(pass)) {
                        continue;
                    }
                    this.purefps$renderSingleEntity(entity, rm, world, camera, player, activeViewEntity,
                            camX, camY, camZ, partialTicks,
                            isFirstPerson, isSleeping, true, allowFastInvisibleStand);
                }
            }
            if (LiveFrameProfiler.ENABLED && !purefps$profEntRecorded) {
                long purefps$profEntElapsed = System.nanoTime() - purefps$profEntStart;
                purefps$profEntRecorded = true;
                if (pass == 0) {
                    LiveFrameProfiler.setRenderedEntities(this.countEntitiesRendered);
                    LiveFrameProfiler.addEntitiesPass0Ns(purefps$profEntElapsed);
                } else if (pass == 1) {
                    LiveFrameProfiler.addEntitiesPass1Ns(purefps$profEntElapsed);
                }
            }

            world.theProfiler.endStartSection("blockentities");
            long purefps$profTeStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
            boolean teBatchStarted = false;
            try {
            boolean teDistCull = PureFPSConfig.enabled
                    && PureFPSConfig.tileEntityDistanceCulling
                    && PureFPSConfig.maxTileEntityRenderDistance > 0;
            double teMaxDistSq = teDistCull
                    ? ((double) PureFPSConfig.maxTileEntityRenderDistance * (double) PureFPSConfig.maxTileEntityRenderDistance)
                    : Double.MAX_VALUE;
            double teEyeX = teDispatcher.entityX;
            double teEyeY = teDispatcher.entityY;
            double teEyeZ = teDispatcher.entityZ;

            if (pass == 0) {
                List<?> infos = this.renderInfos;
                int infoCount = infos != null ? infos.size() : 0;
                if (infoCount > 0) {
                    if (this.purefps$layerListsDirty
                            || infos != this.purefps$layerListsSourceRef
                            || infoCount != this.purefps$layerListsInfoSize) {
                        this.purefps$rebuildLayerListsFromRenderInfos(infos, infoCount);
                    }
                    ArrayList<RenderChunk> teChunks = this.purefps$chunksWithTileEntities;
                    int teChunkCount = teChunks.size();
                    for (int i = 0; i < teChunkCount; i++) {
                        RenderChunk rc = teChunks.get(i);
                        CompiledChunk compiled = rc != null ? rc.getCompiledChunk() : null;
                        if (compiled == null) {
                            continue;
                        }
                        List<TileEntity> tes = compiled.getTileEntities();
                        int teCount = tes != null ? tes.size() : 0;
                        for (int j = 0; j < teCount; j++) {
                            TileEntity te = tes.get(j);
                            if (te == null) {
                                continue;
                            }
                            BlockPos tePos = te.getPos();
                            if (tePos != null) {
                                double tdx = (double) tePos.getX() + 0.5D - teEyeX;
                                double tdy = (double) tePos.getY() + 0.5D - teEyeY;
                                double tdz = (double) tePos.getZ() + 0.5D - teEyeZ;
                                double distSq = tdx * tdx + tdy * tdy + tdz * tdz;
                                if (teDistCull
                                        && !(te instanceof TileEntityBeacon)
                                        && !(te instanceof TileEntityEndPortal)
                                        && !(te instanceof TileEntityPiston)
                                        && distSq > teMaxDistSq) {
                                    PureFPSConfig.frameTileEntitiesAccumulator++;
                                    continue;
                                }
                                if (distSq >= te.getMaxRenderDistanceSquared()) {
                                    continue;
                                }
                            }
                            // Culling frustum strict hors-écran (zéro allocation AABB, 100 % des TE visibles rendues)
                            if (!purefps$isTileEntityInFrustumZeroAlloc(te, camera, fastFrustumCam)) {
                                PureFPSConfig.frameTileEntitiesAccumulator++;
                                continue;
                            }
                            if (te.shouldRenderInPass(1)) {
                                this.purefps$pass1TileEntities.add(te);
                            }
                            if (te.shouldRenderInPass(0)) {
                                if (!teBatchStarted) {
                                    RenderHelper.enableStandardItemLighting();
                                    teDispatcher.preDrawBatch();
                                    teBatchStarted = true;
                                }
                                teDispatcher.renderTileEntity(te, partialTicks, -1);
                            }
                        }
                    }
                }

                if (this.purefps$hasGlobalTileEntities) {
                    synchronized (this.setTileEntities) {
                        if (!this.setTileEntities.isEmpty()) {
                            for (TileEntity te : this.setTileEntities) {
                                if (te == null) {
                                    continue;
                                }
                                BlockPos tePos = te.getPos();
                                if (tePos != null) {
                                    double tdx = (double) tePos.getX() + 0.5D - teEyeX;
                                    double tdy = (double) tePos.getY() + 0.5D - teEyeY;
                                    double tdz = (double) tePos.getZ() + 0.5D - teEyeZ;
                                    double distSq = tdx * tdx + tdy * tdy + tdz * tdz;
                                    if (teDistCull
                                            && !(te instanceof TileEntityBeacon)
                                            && !(te instanceof TileEntityEndPortal)
                                            && !(te instanceof TileEntityPiston)
                                            && distSq > teMaxDistSq) {
                                        PureFPSConfig.frameTileEntitiesAccumulator++;
                                        continue;
                                    }
                                    if (distSq >= te.getMaxRenderDistanceSquared()) {
                                        continue;
                                    }
                                }
                                if (!purefps$isTileEntityInFrustumZeroAlloc(te, camera, fastFrustumCam)) {
                                    PureFPSConfig.frameTileEntitiesAccumulator++;
                                    continue;
                                }
                                if (te.shouldRenderInPass(1)) {
                                    this.purefps$pass1TileEntities.add(te);
                                }
                                if (te.shouldRenderInPass(0)) {
                                    if (!teBatchStarted) {
                                        RenderHelper.enableStandardItemLighting();
                                        teDispatcher.preDrawBatch();
                                        teBatchStarted = true;
                                    }
                                    teDispatcher.renderTileEntity(te, partialTicks, -1);
                                }
                            }
                        } else {
                            this.purefps$hasGlobalTileEntities = false;
                        }
                    }
                }
            } else {
                int p1TeCount = this.purefps$pass1TileEntities.size();
                for (int i = 0; i < p1TeCount; i++) {
                    TileEntity te = this.purefps$pass1TileEntities.get(i);
                    if (te == null || !te.shouldRenderInPass(pass)) {
                        continue;
                    }
                    BlockPos tePos = te.getPos();
                    if (tePos != null) {
                        double tdx = (double) tePos.getX() + 0.5D - teEyeX;
                        double tdy = (double) tePos.getY() + 0.5D - teEyeY;
                        double tdz = (double) tePos.getZ() + 0.5D - teEyeZ;
                        double distSq = tdx * tdx + tdy * tdy + tdz * tdz;
                        if (teDistCull
                                && !(te instanceof TileEntityBeacon)
                                && !(te instanceof TileEntityEndPortal)
                                && !(te instanceof TileEntityPiston)
                                && distSq > teMaxDistSq) {
                            PureFPSConfig.frameTileEntitiesAccumulator++;
                            continue;
                        }
                        if (distSq >= te.getMaxRenderDistanceSquared()) {
                            continue;
                        }
                    }
                    if (purefps$isTileEntityInFrustumZeroAlloc(te, camera, fastFrustumCam)) {
                        if (!teBatchStarted) {
                            RenderHelper.enableStandardItemLighting();
                            teDispatcher.preDrawBatch();
                            teBatchStarted = true;
                        }
                        teDispatcher.renderTileEntity(te, partialTicks, -1);
                    } else {
                        PureFPSConfig.frameTileEntitiesAccumulator++;
                    }
                }
            }

            if (teBatchStarted) {
                teDispatcher.drawBatch(pass);
            }

            if (!this.damagedBlocks.isEmpty()) {
                if (!teBatchStarted) {
                    RenderHelper.enableStandardItemLighting();
                }
                this.preRenderDamagedBlocks();
                for (DestroyBlockProgress progress : this.damagedBlocks.values()) {
                    BlockPos blockpos = progress.getPosition();
                    TileEntity te = world.getTileEntity(blockpos);
                    if (te instanceof TileEntityChest) {
                        TileEntityChest chest = (TileEntityChest) te;
                        if (chest.adjacentChestXNeg != null) {
                            blockpos = WorldLookupCaches.offset(blockpos, EnumFacing.WEST);
                            te = world.getTileEntity(blockpos);
                        } else if (chest.adjacentChestZNeg != null) {
                            blockpos = WorldLookupCaches.offset(blockpos, EnumFacing.NORTH);
                            te = world.getTileEntity(blockpos);
                        }
                    }
                    world.getBlockState(blockpos).getBlock();
                    if (te != null
                            && te.shouldRenderInPass(pass)
                            && te.canRenderBreaking()
                            && purefps$isTileEntityInFrustumZeroAlloc(te, camera, fastFrustumCam)) {
                        teDispatcher.renderTileEntity(te, partialTicks, progress.getPartialBlockDamage());
                    }
                }
                this.postRenderDamagedBlocks();
            }
            } finally {
                if (LiveFrameProfiler.ENABLED) {
                    LiveFrameProfiler.addTileEntitiesNs(System.nanoTime() - purefps$profTeStart);
                }
            }

            minecraft.entityRenderer.disableLightmap();
            minecraft.mcProfiler.endSection();

            if (pass == 0) {
                if (LiveFrameProfiler.ENABLED) {
                    long purefps$profShGpu = System.nanoTime();
                    try {
                        EntityShadowBatcher.flush();
                    } finally {
                        LiveFrameProfiler.addShadowsGpuNs(System.nanoTime() - purefps$profShGpu);
                    }
                } else {
                    EntityShadowBatcher.flush();
                }
            }

            if (LiveFrameProfiler.ENABLED) {
                long purefps$profTxtGpu = System.nanoTime();
                try {
                    this.purefps$flushTextBatches();
                } finally {
                    LiveFrameProfiler.addNametagsGpuNs(System.nanoTime() - purefps$profTxtGpu);
                }
            } else {
                this.purefps$flushTextBatches();
            }
        } finally {
            if (LiveFrameProfiler.ENABLED && !purefps$profEntRecorded && purefps$profEntStart != 0L) {
                long purefps$profEntElapsed = System.nanoTime() - purefps$profEntStart;
                if (pass == 0) {
                    LiveFrameProfiler.setRenderedEntities(this.countEntitiesRendered);
                    LiveFrameProfiler.addEntitiesPass0Ns(purefps$profEntElapsed);
                } else if (pass == 1) {
                    LiveFrameProfiler.addEntitiesPass1Ns(purefps$profEntElapsed);
                }
            }
            if (pass == 0) {
                EntityShadowBatcher.reset();
            } else {
                this.purefps$pass1Entities.clear();
                this.purefps$pass1TileEntities.clear();
                this.purefps$hasPass1Weather = false;
            }
            if (FastNametagRenderer.isBatchActive()) {
                FastNametagRenderer.clearBatch();
            }
            if (TntTimerRenderer.isBatchActive()) {
                TntTimerRenderer.clearBatch();
            }
            FrameCost.end(FrameCost.ENTITIES, purefps$costStart);
        }
    }

    @Unique
    private static boolean purefps$isTileEntityInFrustumZeroAlloc(
            TileEntity te, ICamera camera, MixinBridges.FastFrustumAccess fastFrustum
    ) {
        if (camera == null) {
            return true;
        }
        if (fastFrustum != null && PureFPSConfig.enabled) {
            BlockPos p = te.getPos();
            if (p != null) {
                if (te instanceof TileEntitySkull
                        || te instanceof TileEntitySign
                        || te instanceof TileEntityEnderChest
                        || te instanceof TileEntityEnchantmentTable
                        || te instanceof TileEntityMobSpawner) {
                    double x = (double) p.getX();
                    double y = (double) p.getY();
                    double z = (double) p.getZ();
                    return fastFrustum.purefps$isSphereOrBoxInFrustum(x, y, z, x + 1.0D, y + 1.0D, z + 1.0D);
                }
                if (te instanceof TileEntityChest) {
                    double x = (double) p.getX();
                    double y = (double) p.getY();
                    double z = (double) p.getZ();
                    return fastFrustum.purefps$isSphereOrBoxInFrustum(x - 1.0D, y, z - 1.0D, x + 2.0D, y + 2.0D, z + 2.0D);
                }
                if (te instanceof TileEntityBanner) {
                    double x = (double) p.getX();
                    double y = (double) p.getY();
                    double z = (double) p.getZ();
                    return fastFrustum.purefps$isSphereOrBoxInFrustum(x, y - 1.0D, z, x + 1.0D, y + 2.0D, z + 1.0D);
                }
                if (te instanceof TileEntityBeacon) {
                    return true;
                }
            }
        }
        return camera.isBoundingBoxInFrustum(te.getRenderBoundingBox());
    }

    @Unique
    private boolean purefps$tryRenderFastHologramStand(
            EntityArmorStand stand,
            RenderManager rm,
            FontRenderer fr,
            MixinBridges.FastFrustumAccess fastFrustumCam,
            double camX,
            double camY,
            double camZ,
            float partialTicks,
            int scoreboardRev
    ) {
        if (!stand.hasCustomName()) {
            return true;
        }
        String customName;
        if (stand.getTeam() == null) {
            customName = stand.getCustomNameTag();
        } else if (stand instanceof MixinBridges.DisplayNameCache) {
            customName = ((MixinBridges.DisplayNameCache) stand).purefps$getCachedFormattedDisplayName(
                    scoreboardRev, stand.ticksExisted
            );
        } else {
            customName = stand.getDisplayName().getFormattedText();
        }
        if (customName == null || customName.isEmpty()) {
            return true;
        }

        boolean zeroTick = (stand.ticksExisted == 0);
        double wx = zeroTick
                ? stand.posX
                : stand.lastTickPosX + (stand.posX - stand.lastTickPosX) * (double) partialTicks;
        double wy = zeroTick
                ? stand.posY
                : stand.lastTickPosY + (stand.posY - stand.lastTickPosY) * (double) partialTicks;
        double wz = zeroTick
                ? stand.posZ
                : stand.lastTickPosZ + (stand.posZ - stand.lastTickPosZ) * (double) partialTicks;
        if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz)
                || !Double.isFinite(rm.viewerPosX) || !Double.isFinite(rm.viewerPosY) || !Double.isFinite(rm.viewerPosZ)) {
            return true;
        }

        double cdx = wx - camX;
        double cdy = wy - camY;
        double cdz = wz - camZ;
        double camDistSq = cdx * cdx + cdy * cdy + cdz * cdz;
        if (PureFPSConfig.nametagDistanceCulling && PureFPSConfig.maxNametagDistance > 0) {
            double maxD = (double) PureFPSConfig.maxNametagDistance;
            if (camDistSq > maxD * maxD) {
                return true;
            }
        }
        if (MashFlags.hideLobbyNpcTagsEnabled && FastNametagRenderer.isLobbyNpcTagCulled(stand, camDistSq)) {
            return true;
        }

        double childAdj = stand.isChild() ? ((double) stand.height * 0.5D) : 0.0D;
        double anchorWorldY = wy - childAdj + (double) stand.height + 0.5D;
        if (!stand.ignoreFrustumCheck) {
            boolean inFrustum = (fastFrustumCam != null)
                    ? fastFrustumCam.purefps$isSphereOrBoxInFrustum(
                            wx - 6.0D, anchorWorldY - 6.0D, wz - 6.0D,
                            wx + 6.0D, anchorWorldY + 6.0D, wz + 6.0D)
                    : OcclusionCuller.isParticleInFrustum(wx, anchorWorldY, wz, 6.0F);
            if (!inFrustum) {
                return true;
            }
        }

        boolean sneaking = stand.isSneaking();
        FastNametagRenderer.renderSinglePassLabel(
                stand,
                customName,
                wx - rm.viewerPosX,
                (wy - childAdj) - rm.viewerPosY,
                wz - rm.viewerPosZ,
                sneaking ? 32 : 64,
                rm,
                fr,
                sneaking
        );
        return true;
    }

    @Unique
    private void purefps$renderSingleEntity(
            Entity entity,
            RenderManager rm,
            WorldClient world,
            ICamera camera,
            Entity player,
            Entity activeViewEntity,
            double camX,
            double camY,
            double camZ,
            float partialTicks,
            boolean isFirstPerson,
            boolean isSleeping,
            boolean checkBlockLoaded,
            boolean allowFastStand
    ) {
        boolean shouldRender = rm.shouldRender(entity, camera, camX, camY, camZ) || entity.riddenByEntity == player;
        if (shouldRender) {
            if (entity == activeViewEntity && isFirstPerson && !isSleeping) {
                return;
            }
            if (!checkBlockLoaded
                    || entity.posY < 0.0D
                    || entity.posY >= 256.0D
                    || world.isBlockLoaded(WorldLookupCaches.acquirePos(
                        MathHelper.floor_double(entity.posX),
                        MathHelper.floor_double(entity.posY),
                        MathHelper.floor_double(entity.posZ)))) {
                this.countEntitiesRendered++;
                if (allowFastStand
                        && entity instanceof EntityArmorStand
                        && FastNametagRenderer.tryFastRenderInvisibleArmorStand(
                                (EntityArmorStand) entity, camX, camY, camZ, partialTicks)) {
                    return;
                }
                rm.renderEntitySimple(entity, partialTicks);
                return;
            }
            return;
        }
        if (entity instanceof EntityWitherSkull) {
            rm.renderWitherSkull(entity, partialTicks);
        }
    }

    @Unique
    private void purefps$flushTextBatches() {
        try {
            if (FastNametagRenderer.isBatchActive()) {
                try {
                    FastNametagRenderer.flushBatch();
                } catch (Throwable t) {
                    FastNametagRenderer.clearBatch();
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                }
            }
        } finally {
            if (FastNametagRenderer.isBatchActive()) {
                FastNametagRenderer.clearBatch();
            }
        }
        try {
            if (TntTimerRenderer.isBatchActive()) {
                try {
                    TntTimerRenderer.flushBatch();
                } catch (Throwable t) {
                    TntTimerRenderer.clearBatch();
                    if (t instanceof VirtualMachineError) {
                        throw (VirtualMachineError) t;
                    }
                }
            }
        } finally {
            if (TntTimerRenderer.isBatchActive()) {
                TntTimerRenderer.clearBatch();
            }
        }
    }
}
