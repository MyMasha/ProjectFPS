package dev.purefps.mixin;

import dev.purefps.client.ZoomController;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ChunkRegionManager;
import dev.purefps.core.EntityShadowBatcher;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.FastVisGraphBFS;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.MenuUnloadManager;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.core.SkyColorCache;
import dev.purefps.core.SmartAnimations;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.core.TntTimerRenderer;
import dev.purefps.core.WorldLookupCaches;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.ChunkRenderContainer;
import net.minecraft.client.renderer.DestroyBlockProgress;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.chunk.ChunkRenderDispatcher;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.culling.ClippingHelper;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.client.shader.ShaderGroup;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.entity.projectile.EntityWitherSkull;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityChest;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraft.util.Vector3d;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.MinecraftForgeClient;
import org.lwjgl.opengl.GL11;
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
import java.util.BitSet;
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
    private static final BitSet PUREFPS_VIS_BITSET = new BitSet(4096);

    @Unique
    private static final String[] PUREFPS_LAYER_SECTION_NAMES = new String[] {
            "render_SOLID", "render_CUTOUT_MIPPED", "render_CUTOUT", "render_TRANSLUCENT"
    };

    @Unique
    private static final EnumFacing[] PUREFPS_OPPOSITE_FACINGS = buildOppositeFacings();
    @Unique
    private static final int[] PUREFPS_OPPOSITE_BITS = buildOppositeBits();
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
    private static int[] buildOppositeBits() {
        EnumFacing[] facings = WorldLookupCaches.FACINGS;
        int[] out = new int[6];
        for (int i = 0; i < 6; i++) {
            out[i] = 1 << facings[i].getOpposite().ordinal();
        }
        return out;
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
    private int[] purefps$bfsQueue = new int[0];
    @Unique
    private int[] purefps$visitedStamp = new int[0];
    @Unique
    private int purefps$currentStamp = 0;
    @Unique
    private int purefps$poolHighWater = 0;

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

    // Pré-partitionnement réutilisable des 4 EnumWorldBlockLayer rempli en 1 passage dans setupTerrain
    @Unique
    private final ArrayList<RenderChunk> purefps$layerSolid = new ArrayList<RenderChunk>(1024);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerCutoutMipped = new ArrayList<RenderChunk>(512);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerCutout = new ArrayList<RenderChunk>(512);
    @Unique
    private final ArrayList<RenderChunk> purefps$layerTranslucent = new ArrayList<RenderChunk>(512);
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
        PUREFPS_VIS_BITSET.clear();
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
        if (this.purefps$renderedStamp.length > 0) {
            Arrays.fill(this.purefps$renderedStamp, 0);
        }
        this.purefps$renderedCurrentStamp = 0;
        this.purefps$renderedCxCount = 0;
        this.purefps$renderedCyCount = 16;
        this.purefps$renderedCzCount = 0;
        this.purefps$renderedInfoSize = -1;
        this.purefps$renderedSourceRef = null;
        this.purefps$clearLayerLists();
        this.purefps$chunksToUpdateA.clear();
        this.purefps$chunksToUpdateB.clear();
        this.purefps$pass1Entities.clear();
        this.purefps$pass1TileEntities.clear();
        this.purefps$hasPass1Weather = false;
        MenuUnloadManager.onWorldChangeOrUnload();
    }

    @Unique
    private void purefps$clearLayerLists() {
        this.purefps$layerSolid.clear();
        this.purefps$layerCutoutMipped.clear();
        this.purefps$layerCutout.clear();
        this.purefps$layerTranslucent.clear();
        this.purefps$layerListsDirty = true;
        this.purefps$layerListsInfoSize = -1;
        this.purefps$layerListsSourceRef = null;
    }

    @Unique
    private void purefps$partitionChunkIntoLayers(RenderChunk rc) {
        if (rc == null) {
            return;
        }
        CompiledChunk cc = rc.getCompiledChunk();
        if (cc == null || cc == CompiledChunk.DUMMY) {
            this.purefps$layerSolid.add(rc);
            this.purefps$layerCutoutMipped.add(rc);
            this.purefps$layerCutout.add(rc);
            this.purefps$layerTranslucent.add(rc);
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
                BitSet bits = PUREFPS_VIS_BITSET;
                bits.clear();
                int opaqueCount = 0;
                for (int i = 0; i < 4096; i++) {
                    char raw = data[i];
                    if (raw != 0 && WorldLookupCaches.isOpaqueCube(raw)) {
                        bits.set(i);
                        opaqueCount++;
                    }
                }
                if (opaqueCount == 0) {
                    result = PUREFPS_ALL_FACINGS;
                } else {
                    int startIdx = (px & 15) | ((pz & 15) << 4) | ((py & 15) << 8);
                    result = FastVisGraphBFS.floodFill(bits, startIdx);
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

        long purefps$profStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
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
            double d0 = entityIn.posX - this.prevRenderSortX;
            double d1 = entityIn.posY - this.prevRenderSortY;
            double d2 = entityIn.posZ - this.prevRenderSortZ;
            if (d0 * d0 + d1 * d1 + d2 * d2 > 1.0D) {
                this.prevRenderSortX = entityIn.posX;
                this.prevRenderSortY = entityIn.posY;
                this.prevRenderSortZ = entityIn.posZ;
                boolean useVbo = OpenGlHelper.useVbo();
                int layerOrd = blockLayerIn.ordinal();
                int resorted = 0;
                if (layerList != null) {
                    int layerCount = layerList.size();
                    for (int i = 0; i < layerCount && resorted < 15; i++) {
                        RenderChunk rc = layerList.get(i);
                        CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                        if (cc != null && cc.isLayerStarted(blockLayerIn)) {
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
                } else {
                    for (int i = 0; i < infoCount && resorted < 15; i++) {
                        Object infoObj = infos.get(i);
                        if (infoObj == null) {
                            continue;
                        }
                        RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
                        CompiledChunk cc = rc != null ? rc.getCompiledChunk() : null;
                        if (cc != null && cc.isLayerStarted(blockLayerIn)) {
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
            int layerCount = layerList.size();
            if (reverse) {
                for (int i = layerCount - 1; i >= 0; i--) {
                    RenderChunk rc = layerList.get(i);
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
                for (int i = 0; i < layerCount; i++) {
                    RenderChunk rc = layerList.get(i);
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
        return visibleCount;
        } finally {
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
        if (this.renderDispatcher.runChunkUploads(finishTimeNano)) {
            this.displayListEntitiesDirty = true;
            this.purefps$layerListsDirty = true;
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
        } else {
            this.purefps$settledYaw = Float.NaN;
        }

        this.theWorld.theProfiler.startSection("camera");
        double d0 = viewEntity.posX - this.frustumUpdatePosX;
        double d1 = viewEntity.posY - this.frustumUpdatePosY;
        double d2 = viewEntity.posZ - this.frustumUpdatePosZ;
        if (this.frustumUpdatePosChunkX != viewEntity.chunkCoordX
                || this.frustumUpdatePosChunkY != viewEntity.chunkCoordY
                || this.frustumUpdatePosChunkZ != viewEntity.chunkCoordZ
                || d0 * d0 + d1 * d1 + d2 * d2 > 16.0D) {
            this.frustumUpdatePosX = viewEntity.posX;
            this.frustumUpdatePosY = viewEntity.posY;
            this.frustumUpdatePosZ = viewEntity.posZ;
            this.frustumUpdatePosChunkX = viewEntity.chunkCoordX;
            this.frustumUpdatePosChunkY = viewEntity.chunkCoordY;
            this.frustumUpdatePosChunkZ = viewEntity.chunkCoordZ;
            this.viewFrustum.updateChunkPositions(viewEntity.posX, viewEntity.posZ);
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

        int camChunkX = MathHelper.floor_double(interpX / 16.0D) << 4;
        int camChunkY = MathHelper.floor_double(interpY / 16.0D) << 4;
        int camChunkZ = MathHelper.floor_double(interpZ / 16.0D) << 4;

        this.displayListEntitiesDirty = this.displayListEntitiesDirty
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
        if (!hasFixedFrustum && this.displayListEntitiesDirty) {
            this.displayListEntitiesDirty = false;
            ArrayList<Object> infos = PUREFPS_RENDER_INFOS;
            infos.clear();
            this.renderInfos = infos;
            this.purefps$layerSolid.clear();
            this.purefps$layerCutoutMipped.clear();
            this.purefps$layerCutout.clear();
            this.purefps$layerTranslucent.clear();
            this.purefps$layerListsSourceRef = infos;
            this.purefps$layerListsInfoSize = 0;
            this.purefps$layerListsDirty = false;
            this.purefps$renderedSourceRef = infos;
            this.purefps$renderedInfoSize = 0;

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
                        poolChunks[0] = startChunk;
                        poolUsed = 1;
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
                        if (scy >= 0 && scy < cyCount) {
                            int sFlat = (scz * cyCount + scy) * cxCount + scx;
                            if (sFlat >= 0 && sFlat < totalChunks) {
                                visited[sFlat] = stamp;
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
                            queue[tail++] = slot;
                        }
                    }
                }

                int maxDist = rd << 4;
                EnumFacing[] facings = WorldLookupCaches.FACINGS;
                MixinBridges.FastFrustumAccess fastFrustumCam =
                        (camera instanceof MixinBridges.FastFrustumAccess) ? (MixinBridges.FastFrustumAccess) camera : null;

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

                    infos.add(this.purefps$acquireRenderInfo(slot, rc, fOrd, parentCounter));
                    if (cy >= 0 && cy < cyCount) {
                        int flat = (cz * cyCount + cy) * cxCount + cx;
                        if (flat >= 0 && flat < totalChunks) {
                            renderedStamp[flat] = visStamp;
                        }
                    }
                    this.purefps$partitionChunkIntoLayers(rc);

                    EnumFacing parentOpp = (fOrd >= 0) ? PUREFPS_OPPOSITE_FACINGS[fOrd] : null;
                    CompiledChunk compiled = (renderChunksMany && fOrd >= 0) ? rc.getCompiledChunk() : null;

                    for (int f = 0; f < 6; f++) {
                        if (renderChunksMany && (parentMask & PUREFPS_OPPOSITE_BITS[f]) != 0) {
                            continue;
                        }
                        if (renderChunksMany && parentOpp != null && (compiled == null || !compiled.isVisible(parentOpp, facings[f]))) {
                            continue;
                        }
                        int ny = rcy + PUREFPS_OFFSET_Y16[f];
                        if (ny < 0 || ny >= 256) {
                            continue;
                        }
                        int nx = rcx + PUREFPS_OFFSET_X16[f];
                        if (Math.abs(camChunkX - nx) > maxDist) {
                            continue;
                        }
                        int nz = rcz + PUREFPS_OFFSET_Z16[f];
                        if (Math.abs(camChunkZ - nz) > maxDist) {
                            continue;
                        }
                        int ncy = cy + PUREFPS_STEP_Y[f];
                        if (ncy < 0 || ncy >= cyCount) {
                            continue;
                        }
                        int ncx = cx + PUREFPS_STEP_X[f];
                        if (ncx < 0) {
                            ncx += cxCount;
                        } else if (ncx >= cxCount) {
                            ncx -= cxCount;
                        }
                        int ncz = cz + PUREFPS_STEP_Z[f];
                        if (ncz < 0) {
                            ncz += czCount;
                        } else if (ncz >= czCount) {
                            ncz -= czCount;
                        }
                        int nFlat = (ncz * cyCount + ncy) * cxCount + ncx;
                        if (nFlat < 0 || nFlat >= totalChunks || visited[nFlat] == stamp) {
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
                        queue[tail++] = nSlot;
                    }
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

        this.renderDispatcher.clearChunkUpdates();
        Set<RenderChunk> prevUpdates = this.chunksToUpdate;
        LinkedHashSet<RenderChunk> nextUpdates = (prevUpdates == this.purefps$chunksToUpdateA)
                ? this.purefps$chunksToUpdateB
                : this.purefps$chunksToUpdateA;
        nextUpdates.clear();
        this.chunksToUpdate = nextUpdates;

        boolean prevEmpty = (prevUpdates == null || prevUpdates.isEmpty());
        boolean asyncOnly = PureFPSConfig.enabled && PureFPSConfig.multiThreadedChunkBuild;
        List<?> activeInfos = this.renderInfos;
        int activeCount = activeInfos != null ? activeInfos.size() : 0;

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
                    this.mc.mcProfiler.endSection();
                } else {
                    nextUpdates.add(rc);
                }
            }
        }

        if (!prevEmpty) {
            nextUpdates.addAll(prevUpdates);
        }
        this.mc.mcProfiler.endSection();
        } finally {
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

        OcclusionCuller.setActiveCamera(camera);
        if (PureFPSConfig.enabled && (PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)) {
            FastNametagRenderer.beginBatch();
        } else if (FastNametagRenderer.isBatchActive()) {
            FastNametagRenderer.clearBatch();
        }
        if (PureFPSConfig.enabled && MashFlags.tntTimerEnabled) {
            TntTimerRenderer.beginBatch();
        } else if (TntTimerRenderer.isBatchActive()) {
            TntTimerRenderer.clearBatch();
        }
        if (pass == 0) {
            this.purefps$pass1Entities.clear();
            this.purefps$pass1TileEntities.clear();
            this.purefps$hasPass1Weather = false;
            EntityShadowBatcher.beginFrame();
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
                    if (!forceCheck) {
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
                        if ((maxCx - minCx) > 2 || (maxCz - minCz) > 2 || (maxCy - minCy) > 3) {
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
                    this.purefps$renderSingleEntity(entity, rm, world, camera, player, activeViewEntity,
                            camX, camY, camZ, partialTicks, isFirstPerson, isSleeping, false);
                }
            } else {
                int p1Count = this.purefps$pass1Entities.size();
                for (int i = 0; i < p1Count; i++) {
                    Entity entity = this.purefps$pass1Entities.get(i);
                    if (entity == null || !entity.shouldRenderInPass(pass)) {
                        continue;
                    }
                    this.purefps$renderSingleEntity(entity, rm, world, camera, player, activeViewEntity,
                            camX, camY, camZ, partialTicks, isFirstPerson, isSleeping, true);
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
            RenderHelper.enableStandardItemLighting();
            long purefps$profTeStart = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
            try {
            teDispatcher.preDrawBatch();

            if (pass == 0) {
                List<?> infos = this.renderInfos;
                int infoCount = infos != null ? infos.size() : 0;
                for (int i = 0; i < infoCount; i++) {
                    Object infoObj = infos.get(i);
                    if (infoObj == null) {
                        continue;
                    }
                    RenderChunk rc = ((MixinBridges.RenderInfoAccess) infoObj).purefps$getRenderChunk();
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
                        if (te.shouldRenderInPass(1)) {
                            this.purefps$pass1TileEntities.add(te);
                        }
                        if (te.shouldRenderInPass(0) && camera.isBoundingBoxInFrustum(te.getRenderBoundingBox())) {
                            teDispatcher.renderTileEntity(te, partialTicks, -1);
                        }
                    }
                }

                synchronized (this.setTileEntities) {
                    for (TileEntity te : this.setTileEntities) {
                        if (te == null) {
                            continue;
                        }
                        if (te.shouldRenderInPass(1)) {
                            this.purefps$pass1TileEntities.add(te);
                        }
                        if (te.shouldRenderInPass(0) && camera.isBoundingBoxInFrustum(te.getRenderBoundingBox())) {
                            teDispatcher.renderTileEntity(te, partialTicks, -1);
                        }
                    }
                }
            } else {
                int p1TeCount = this.purefps$pass1TileEntities.size();
                for (int i = 0; i < p1TeCount; i++) {
                    TileEntity te = this.purefps$pass1TileEntities.get(i);
                    if (te != null && te.shouldRenderInPass(pass) && camera.isBoundingBoxInFrustum(te.getRenderBoundingBox())) {
                        teDispatcher.renderTileEntity(te, partialTicks, -1);
                    }
                }
            }

            teDispatcher.drawBatch(pass);

            if (!this.damagedBlocks.isEmpty()) {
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
                            && camera.isBoundingBoxInFrustum(te.getRenderBoundingBox())) {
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
        }
    }

    /**
     * Câble vis_block_overlay : contour de bloc personnalisé (couleur ARGB, épaisseur, remplissage translucide).
     */
    @Inject(method = "drawSelectionBox", at = @At("HEAD"), cancellable = true)
    private void purefps$drawCustomBlockOverlay(
            EntityPlayer player,
            MovingObjectPosition movingObjectPositionIn,
            int execute,
            float partialTicks,
            CallbackInfo ci
    ) {
        if (!PureFPSConfig.enabled || !MashFlags.blockOverlayEnabled) {
            return;
        }
        if (execute != 0
                || movingObjectPositionIn == null
                || movingObjectPositionIn.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK
                || player == null
                || this.theWorld == null) {
            return;
        }
        BlockPos blockpos = movingObjectPositionIn.getBlockPos();
        if (blockpos == null) {
            return;
        }
        IBlockState state = this.theWorld.getBlockState(blockpos);
        Block block = state != null ? state.getBlock() : null;
        if (block == null
                || block.getMaterial() == Material.air
                || !this.theWorld.getWorldBorder().contains(blockpos)) {
            ci.cancel();
            return;
        }

        block.setBlockBoundsBasedOnState(this.theWorld, blockpos);
        AxisAlignedBB selected = block.getSelectedBoundingBox(this.theWorld, blockpos);
        if (selected == null) {
            ci.cancel();
            return;
        }
        double d0 = player.lastTickPosX + (player.posX - player.lastTickPosX) * (double) partialTicks;
        double d1 = player.lastTickPosY + (player.posY - player.lastTickPosY) * (double) partialTicks;
        double d2 = player.lastTickPosZ + (player.posZ - player.lastTickPosZ) * (double) partialTicks;
        AxisAlignedBB box = selected
                .expand(0.0020000000949949026D, 0.0020000000949949026D, 0.0020000000949949026D)
                .offset(-d0, -d1, -d2);

        int argb = MashFlags.blockOverlayColorArgb;
        float a = ((argb >>> 24) & 0xFF) / 255.0F;
        float r = ((argb >>> 16) & 0xFF) / 255.0F;
        float g = ((argb >>> 8) & 0xFF) / 255.0F;
        float b = (argb & 0xFF) / 255.0F;
        float lineWidth = MashFlags.blockOverlayLineWidth;
        if (!Float.isFinite(lineWidth) || lineWidth < 0.5F) {
            lineWidth = 2.0F;
        } else if (lineWidth > 10.0F) {
            lineWidth = 10.0F;
        }

        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.disableTexture2D();
        GlStateManager.depthMask(false);
        try {
            if (MashFlags.blockOverlayFill) {
                float fillAlpha = Math.min(0.45F, Math.max(0.12F, a * 0.30F));
                GlStateManager.color(r, g, b, fillAlpha);
                purefps$drawFilledBoundingBox(box);
            }
            GL11.glLineWidth(lineWidth);
            GlStateManager.color(r, g, b, a > 0.0F ? a : 0.8F);
            RenderGlobal.drawSelectionBoundingBox(box);
        } finally {
            GL11.glLineWidth(2.0F);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.depthMask(true);
            GlStateManager.enableTexture2D();
            GlStateManager.disableBlend();
        }
        ci.cancel();
    }

    @Unique
    private static void purefps$drawFilledBoundingBox(AxisAlignedBB bb) {
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION);
        // Down (-Y)
        wr.pos(bb.minX, bb.minY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.minY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.minY, bb.maxZ).endVertex();
        wr.pos(bb.minX, bb.minY, bb.maxZ).endVertex();
        // Up (+Y)
        wr.pos(bb.minX, bb.maxY, bb.minZ).endVertex();
        wr.pos(bb.minX, bb.maxY, bb.maxZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.maxZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.minZ).endVertex();
        // North (-Z)
        wr.pos(bb.minX, bb.minY, bb.minZ).endVertex();
        wr.pos(bb.minX, bb.maxY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.minY, bb.minZ).endVertex();
        // South (+Z)
        wr.pos(bb.minX, bb.minY, bb.maxZ).endVertex();
        wr.pos(bb.maxX, bb.minY, bb.maxZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.maxZ).endVertex();
        wr.pos(bb.minX, bb.maxY, bb.maxZ).endVertex();
        // West (-X)
        wr.pos(bb.minX, bb.minY, bb.minZ).endVertex();
        wr.pos(bb.minX, bb.minY, bb.maxZ).endVertex();
        wr.pos(bb.minX, bb.maxY, bb.maxZ).endVertex();
        wr.pos(bb.minX, bb.maxY, bb.minZ).endVertex();
        // East (+X)
        wr.pos(bb.maxX, bb.minY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.minZ).endVertex();
        wr.pos(bb.maxX, bb.maxY, bb.maxZ).endVertex();
        wr.pos(bb.maxX, bb.minY, bb.maxZ).endVertex();
        tessellator.draw();
    }

    @Unique
    private void purefps$renderSingleEntity(
            Entity entity,
            RenderManager rm,
            WorldClient world,
            ICamera camera,
            Entity player,
            Entity activeViewEntity,
            double viewX,
            double viewY,
            double viewZ,
            float partialTicks,
            boolean isFirstPerson,
            boolean isSleeping,
            boolean checkBlockLoaded
    ) {
        boolean shouldRender = rm.shouldRender(entity, camera, viewX, viewY, viewZ) || entity.riddenByEntity == player;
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
                rm.renderEntitySimple(entity, partialTicks);
                return;
            }
            return;
        }
        if (entity instanceof EntityWitherSkull) {
            this.mc.getRenderManager().renderWitherSkull(entity, partialTicks);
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
