package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.StaticSkullVbo;
import dev.purefps.core.TileEntityBatcher;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.tileentity.TileEntitySkullRenderer;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Map;

/**
 * Optimisations de la passe TileEntities :
 * 1. Cache O(1) de {@code getSpecialRendererByClass} (supprime ~944 HashMap.get(Class)/frame).
 * 2. Court-circuit direct des {@link TileEntitySkull} vanilla vers {@code StaticSkullArena}
 *    (0 HashMap, 0 setLightmapTextureCoords/color, 0 try/catch, 0 bridge renderTileEntityAt).
 * 3. Culling de distance strictement conditionné à {@code tileEntityDistanceCulling} (zéro TE masquée quand OFF).
 * 4. Ouverture paresseuse du batchBuffer Forge + invalidation propre de l'arène sur changement de monde.
 */
@Mixin(TileEntityRendererDispatcher.class)
public abstract class MixinTileEntityRendererDispatcher {

    @Unique
    private static final int PUREFPS$TESR_CACHE_SIZE = 32;
    @Unique
    private static final int PUREFPS$TESR_CACHE_MASK = PUREFPS$TESR_CACHE_SIZE - 1;

    @Shadow
    public Map<Class<? extends TileEntity>, TileEntitySpecialRenderer<? extends TileEntity>> mapSpecialRenderers;

    @Shadow
    public World worldObj;

    @Shadow
    public double entityX;

    @Shadow
    public double entityY;

    @Shadow
    public double entityZ;

    @Shadow
    public static double staticPlayerX;

    @Shadow
    public static double staticPlayerY;

    @Shadow
    public static double staticPlayerZ;

    @Shadow(remap = false)
    private Tessellator batchBuffer;

    @Unique
    private boolean purefps$batchBufferOpen = false;

    @Unique
    private boolean purefps$inBatchPass = false;

    @Unique
    private World purefps$lastBatchWorld = null;

    @Unique
    private int purefps$tesrMapSize = -1;

    @Unique
    private boolean purefps$vanillaSkullRenderer = false;

    @Unique
    private final Class<?>[] purefps$tesrKeys = new Class<?>[PUREFPS$TESR_CACHE_SIZE];

    @Unique
    private final TileEntitySpecialRenderer<?>[] purefps$tesrVals = new TileEntitySpecialRenderer<?>[PUREFPS$TESR_CACHE_SIZE];

    @Shadow
    public abstract void renderTileEntityAt(TileEntity tileEntityIn, double x, double y, double z, float partialTicks, int destroyStage);

    @Unique
    private void purefps$syncTesrCache() {
        int sz = this.mapSpecialRenderers != null ? this.mapSpecialRenderers.size() : 0;
        if (sz != this.purefps$tesrMapSize) {
            Arrays.fill(this.purefps$tesrKeys, null);
            Arrays.fill(this.purefps$tesrVals, null);
            this.purefps$tesrMapSize = sz;
            TileEntitySpecialRenderer<?> skullRen = (this.mapSpecialRenderers != null)
                    ? this.mapSpecialRenderers.get(TileEntitySkull.class)
                    : null;
            this.purefps$vanillaSkullRenderer = (skullRen != null && skullRen == TileEntitySkullRenderer.instance);
        }
    }

    /**
     * @author PureFPS
     * @reason Cache direct-mapped O(1) de mapSpecialRenderers (0 HashMap.get par TileEntity)
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public <T extends TileEntity> TileEntitySpecialRenderer<T> getSpecialRendererByClass(Class<? extends TileEntity> teClass) {
        if (teClass == null || this.mapSpecialRenderers == null) {
            return null;
        }
        if (PureFPSConfig.enabled) {
            this.purefps$syncTesrCache();
            int slot = (System.identityHashCode(teClass) >>> 4) & PUREFPS$TESR_CACHE_MASK;
            if (this.purefps$tesrKeys[slot] == teClass) {
                return (TileEntitySpecialRenderer<T>) this.purefps$tesrVals[slot];
            }
            TileEntitySpecialRenderer<? extends TileEntity> renderer = this.mapSpecialRenderers.get(teClass);
            if (renderer == null && teClass != TileEntity.class) {
                renderer = this.getSpecialRendererByClass((Class<? extends TileEntity>) teClass.getSuperclass());
                this.mapSpecialRenderers.put(teClass, renderer);
                this.purefps$tesrMapSize = this.mapSpecialRenderers.size();
            }
            this.purefps$tesrKeys[slot] = teClass;
            this.purefps$tesrVals[slot] = renderer;
            return (TileEntitySpecialRenderer<T>) renderer;
        }
        TileEntitySpecialRenderer<? extends TileEntity> renderer = this.mapSpecialRenderers.get(teClass);
        if (renderer == null && teClass != TileEntity.class) {
            renderer = this.getSpecialRendererByClass((Class<? extends TileEntity>) teClass.getSuperclass());
            this.mapSpecialRenderers.put(teClass, renderer);
        }
        return (TileEntitySpecialRenderer<T>) renderer;
    }

    /**
     * @author PureFPS
     * @reason Culling de distance conditionné à tileEntityDistanceCulling + court-circuit direct StaticSkullArena
     */
    @Overwrite
    public void renderTileEntity(TileEntity tileentityIn, float partialTicks, int destroyStage) {
        if (tileentityIn == null) {
            return;
        }
        double distSq = tileentityIn.getDistanceSq(this.entityX, this.entityY, this.entityZ);
        if (PureFPSConfig.enabled && destroyStage < 0
                && PureFPSConfig.tileEntityDistanceCulling
                && PureFPSConfig.maxTileEntityRenderDistance > 0
                && !(tileentityIn instanceof TileEntityBeacon)
                && !(tileentityIn instanceof TileEntityEndPortal)
                && !(tileentityIn instanceof TileEntityPiston)) {
            double maxDist = (double) PureFPSConfig.maxTileEntityRenderDistance;
            if (distSq > maxDist * maxDist) {
                PureFPSConfig.frameTileEntitiesAccumulator++;
                return;
            }
        }

        if (distSq < tileentityIn.getMaxRenderDistanceSquared()) {
            BlockPos blockpos = tileentityIn.getPos();
            if (blockpos == null) {
                return;
            }
            int combined = 0;
            if (!tileentityIn.hasFastRenderer()) {
                combined = (PureFPSConfig.enabled && tileentityIn instanceof MixinBridges.TileEntityLightCache)
                        ? ((MixinBridges.TileEntityLightCache) tileentityIn).purefps$getCachedCombinedLight(this.worldObj, blockpos)
                        : (this.worldObj != null ? this.worldObj.getCombinedLight(blockpos, 0) : 0);

                // Fast-path direct StaticSkullArena pour les TileEntitySkull vanilla (zéro HashMap/try/setLightmap/color)
                if (destroyStage < 0
                        && PureFPSConfig.enabled
                        && PureFPSConfig.fastSkullRendering
                        && tileentityIn.getClass() == TileEntitySkull.class
                        && StaticSkullVbo.canDeferSkull()) {
                    this.purefps$syncTesrCache();
                    if (this.purefps$vanillaSkullRenderer) {
                        TileEntitySkull skull = (TileEntitySkull) tileentityIn;
                        int skullType = skull.getSkullType();
                        boolean humanoid = (skullType == 2 || skullType == 3);
                        ResourceLocation texLoc = StaticSkullVbo.resolveVanillaSkullTexture(skullType, skull.getPlayerProfile());
                        if (texLoc != null) {
                            EnumFacing facing = EnumFacing.getFront(skull.getBlockMetadata() & 7);
                            float rotDeg = (float) (skull.getSkullRotation() * 360) / 16.0F;
                            if (StaticSkullVbo.deferWorldSkull(
                                    skull,
                                    blockpos.getX(),
                                    blockpos.getY(),
                                    blockpos.getZ(),
                                    facing,
                                    rotDeg,
                                    humanoid,
                                    texLoc,
                                    combined)) {
                                return;
                            }
                        }
                    }
                }

                boolean deferredSkull = (destroyStage < 0
                        && PureFPSConfig.enabled
                        && PureFPSConfig.fastSkullRendering
                        && tileentityIn instanceof TileEntitySkull
                        && StaticSkullVbo.canDeferSkull());
                if (!deferredSkull) {
                    int lx = combined & 0xFFFF;
                    int ly = (combined >>> 16) & 0xFFFF;
                    OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, (float) lx, (float) ly);
                    GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                }
            }
            TileEntityBatcher.setCurrentLight(combined);
            this.renderTileEntityAt(
                    tileentityIn,
                    (double) blockpos.getX() - staticPlayerX,
                    (double) blockpos.getY() - staticPlayerY,
                    (double) blockpos.getZ() - staticPlayerZ,
                    partialTicks,
                    destroyStage
            );
        }
    }

    @Inject(
            method = "renderTileEntityAt(Lnet/minecraft/tileentity/TileEntity;DDDFI)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/tileentity/TileEntitySpecialRenderer;renderTileEntityFast(Lnet/minecraft/tileentity/TileEntity;DDDFILnet/minecraft/client/renderer/WorldRenderer;)V",
                    remap = false
            )
    )
    private void purefps$lazyOpenBatchBufferForFastTe(
            TileEntity tileEntityIn, double x, double y, double z, float partialTicks, int destroyStage, CallbackInfo ci
    ) {
        if (this.purefps$inBatchPass && !this.purefps$batchBufferOpen && this.batchBuffer != null) {
            this.batchBuffer.getWorldRenderer().begin(7, DefaultVertexFormats.BLOCK);
            this.purefps$batchBufferOpen = true;
        }
    }

    /**
     * @author PureFPS
     * @reason Évite d'ouvrir Forge batchBuffer.begin() à vide lorsque 0 TE hasFastRenderer() n'est présente
     */
    @Overwrite(remap = false)
    public void preDrawBatch() {
        this.purefps$inBatchPass = true;
        if (this.worldObj != this.purefps$lastBatchWorld) {
            this.purefps$lastBatchWorld = this.worldObj;
            StaticSkullVbo.onWorldChange();
        }
        if (PureFPSConfig.enabled) {
            this.purefps$batchBufferOpen = false;
            TileEntityBatcher.beginBatch();
            StaticSkullVbo.beginBatch();
        } else {
            TileEntityBatcher.cleanup();
            StaticSkullVbo.abortBatch();
            if (this.batchBuffer != null) {
                this.batchBuffer.getWorldRenderer().begin(7, DefaultVertexFormats.BLOCK);
                this.purefps$batchBufferOpen = true;
            }
        }
    }

    @Inject(method = "drawBatch", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$flushTileEntityBatch(int pass, CallbackInfo ci) {
        this.purefps$inBatchPass = false;
        boolean bufferOpen = this.purefps$batchBufferOpen;
        this.purefps$batchBufferOpen = false;
        try {
            if (StaticSkullVbo.isBatchActive()) {
                StaticSkullVbo.flushBatch();
            }
        } finally {
            TileEntityBatcher.flushBatch();
        }
        if (!bufferOpen) {
            ci.cancel();
            return;
        }
        if (this.batchBuffer != null) {
            WorldRenderer wr = this.batchBuffer.getWorldRenderer();
            if (wr != null && wr.getVertexCount() == 0) {
                wr.finishDrawing();
                wr.reset();
                ci.cancel();
            }
        }
    }
}
