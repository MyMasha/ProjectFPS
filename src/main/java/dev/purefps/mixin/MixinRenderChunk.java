package dev.purefps.mixin;

import com.google.common.collect.Sets;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ChunkRegionManager;
import dev.purefps.core.WorldLookupCaches;
import dev.purefps.core.FastBiomeColors;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.FastVisGraphBFS;
import dev.purefps.core.IslandCoreCuller;
import dev.purefps.core.RegionCachePool;
import dev.purefps.core.SmartAnimations;
import dev.purefps.core.SmartChunkUpdateScheduler;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.RegionRenderCache;
import net.minecraft.client.renderer.RegionRenderCacheBuilder;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.chunk.ChunkCompileTaskGenerator;
import net.minecraft.client.renderer.chunk.CompiledChunk;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.client.renderer.chunk.VisGraph;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.client.renderer.vertex.VertexBuffer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import net.minecraftforge.client.ForgeHooksClient;
import net.minecraftforge.client.MinecraftForgeClient;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.FloatBuffer;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Optimisations critiques de RenderChunk (MashClient 4.5.15) :
 * 1. Court-circuit des sous-chunks d'air AVANT createRegionRenderCache() (évite 64 Ko d'allocation).
 * 2. Pool ThreadLocal RegionCachePool pour les tableaux int[8000] / IBlockState[8000] de RegionRenderCache.
 * 3. Réutilisation directe de IslandCoreCuller.opaqueBits pour SetVisibility (zéro double scan VisGraph).
 * 4. Construction du bitmask 128-bits SmartAnimations par CompiledChunk (compatible AO/BALANCED et FPS).
 * 5. Hissement de WorldRenderer[4] et de lastForgeLayer hors de la boucle 3D.
 */
@Mixin(RenderChunk.class)
public abstract class MixinRenderChunk implements MixinBridges.SealedCavityAccess {

    @Unique
    private volatile boolean purefps$sealedCavity;

    @Override
    public boolean purefps$takeSealedCavity() {
        boolean sealed = this.purefps$sealedCavity;
        if (sealed) {
            this.purefps$sealedCavity = false;
        }
        return sealed;
    }

    @Shadow
    private World world;

    @Shadow
    @Final
    private RenderGlobal renderGlobal;

    @Shadow
    public static int renderChunksUpdated;

    @Shadow
    private BlockPos position;

    @Shadow
    @Final
    private ReentrantLock lockCompileTask;

    @Shadow
    @Final
    private Set<TileEntity> setTileEntities;

    @Shadow
    @Final
    private FloatBuffer modelviewMatrix;

    @Shadow
    @Final
    private VertexBuffer[] vertexBuffers;

    @Shadow
    private void preRenderBlocks(WorldRenderer worldRendererIn, BlockPos pos) {
    }

    @Shadow
    private void postRenderBlocks(
            EnumWorldBlockLayer layer,
            float x,
            float y,
            float z,
            WorldRenderer worldRendererIn,
            CompiledChunk compiledChunkIn
    ) {
    }

    @Shadow(remap = false)
    protected abstract RegionRenderCache createRegionRenderCache(World worldIn, BlockPos from, BlockPos to, int subtract);

    @Unique
    private static final ThreadLocal<BlockPos.MutableBlockPos> PUREFPS$SCRATCH_MPOS =
            new ThreadLocal<BlockPos.MutableBlockPos>();

    @Unique
    private static void purefps$releaseVbSlot(VertexBuffer vb) {
        if (vb != null) {
            MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
            fvb.purefps$releaseArenaSlot();
            fvb.purefps$setVertexCount(0);
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void purefps$bindVertexBuffersToChunk(
            World worldIn,
            RenderGlobal renderGlobalIn,
            BlockPos blockPosIn,
            int indexIn,
            CallbackInfo ci
    ) {
        if (this.vertexBuffers != null) {
            RenderChunk self = (RenderChunk) (Object) this;
            int limit = Math.min(3, this.vertexBuffers.length);
            for (int i = 0; i < limit; i++) {
                VertexBuffer vb = this.vertexBuffers[i];
                if (vb != null) {
                    ((MixinBridges.FastVertexBuffer) vb).purefps$bindOwnerChunk(self, i);
                }
            }
        }
    }

    @Inject(method = "setPosition", at = @At("HEAD"))
    private void purefps$releaseArenaSlotsOnMove(BlockPos pos, CallbackInfo ci) {
        if (this.vertexBuffers != null && (this.position == null || !this.position.equals(pos))) {
            int limit = Math.min(3, this.vertexBuffers.length);
            for (int i = 0; i < limit; i++) {
                purefps$releaseVbSlot(this.vertexBuffers[i]);
            }
            if (this.lockCompileTask != null && this.setTileEntities != null && !this.setTileEntities.isEmpty()) {
                this.purefps$syncGlobalTileEntities(null);
            }
        }
    }

    @Inject(method = "setCompiledChunk", at = @At("RETURN"))
    private void purefps$freeEmptyLayersOnMainThread(CompiledChunk compiledChunkIn, CallbackInfo ci) {
        if (this.vertexBuffers == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || !mc.isCallingFromMinecraftThread()) {
            ChunkRegionManager.enqueueDeferredEmptyLayerCheck((RenderChunk) (Object) this);
            return;
        }
        boolean allEmpty = (compiledChunkIn == null
                || compiledChunkIn == CompiledChunk.DUMMY
                || compiledChunkIn == SmartChunkUpdateScheduler.EMPTY_OPEN_COMPILED_CHUNK);
        EnumWorldBlockLayer[] layers = WorldLookupCaches.BLOCK_LAYERS;
        int limit = Math.min(3, Math.min(this.vertexBuffers.length, layers.length));
        for (int i = 0; i < limit; i++) {
            if (allEmpty || compiledChunkIn.isLayerEmpty(layers[i])) {
                VertexBuffer vb = this.vertexBuffers[i];
                if (vb != null) {
                    MixinBridges.FastVertexBuffer fvb = (MixinBridges.FastVertexBuffer) vb;
                    if (fvb.purefps$getArena() != null || fvb.purefps$getVertexCount() != 0) {
                        fvb.purefps$releaseArenaSlot();
                        fvb.purefps$setVertexCount(0);
                    }
                }
            }
        }
    }

    /**
     * @author MashClient
     * @reason Remplace les 400-528 appels synchrones bloquants glGetFloat(GL_MODELVIEW_MATRIX) par franchissement de chunk
     *         par une copie directe en RAM de la matrice anti-couture pré-calculée (zéro appel JNI OpenGL, zéro freeze).
     */
    @Overwrite
    private void initModelviewMatrix() {
        ChunkRegionManager.fillStaticAntiSeamMatrix(this.modelviewMatrix);
    }

    /**
     * @author MashClient
     * @reason Court-circuit air avant RegionRenderCache + pool RegionCachePool + IslandCoreCuller/VisGraph fusionnés + SmartAnimations bitmask
     */
    @Overwrite
    public void rebuildChunk(float x, float y, float z, ChunkCompileTaskGenerator generator) {
        BlockPos basePos = this.position;
        if (basePos == null || this.world == null || generator == null) {
            return;
        }

        int bx0 = basePos.getX();
        int by0 = basePos.getY();
        int bz0 = basePos.getZ();

        // Vérification précoce du sous-chunk vide AVANT new CompiledChunk() et createRegionRenderCache()
        boolean earlyEmpty = false;
        if (PureFPSConfig.enabled) {
            int subY = by0 >> 4;
            if (subY < 0 || subY >= 16) {
                earlyEmpty = true;
            } else {
                Chunk centerChunk = this.world.getChunkFromChunkCoords(bx0 >> 4, bz0 >> 4);
                if (centerChunk == null || centerChunk.isEmpty()) {
                    earlyEmpty = true;
                } else {
                    ExtendedBlockStorage[] storages = centerChunk.getBlockStorageArray();
                    if (storages == null || subY >= storages.length || storages[subY] == null || storages[subY].isEmpty()) {
                        earlyEmpty = true;
                    }
                }
            }
        }

        if (earlyEmpty) {
            generator.getLock().lock();
            try {
                if (generator.getStatus() != ChunkCompileTaskGenerator.Status.COMPILING) {
                    return;
                }
                generator.setCompiledChunk(SmartChunkUpdateScheduler.EMPTY_OPEN_COMPILED_CHUNK);
            } finally {
                generator.getLock().unlock();
            }
            this.purefps$syncGlobalTileEntities(null);
            return;
        }

        CompiledChunk compiledchunk = new CompiledChunk();

        boolean biomeGridActive = PureFPSConfig.enabled && PureFPSConfig.fastBiomeColors;
        boolean pooledActive = PureFPSConfig.enabled;
        RegionRenderCache regionCache = null;
        try {
            if (biomeGridActive) {
                FastBiomeColors.onChunkRebuildStart(bx0, bz0);
            }
            if (pooledActive) {
                RegionCachePool.beginPooledBuild();
            }
            generator.getLock().lock();
            try {
                if (generator.getStatus() != ChunkCompileTaskGenerator.Status.COMPILING) {
                    return;
                }
                regionCache = this.createRegionRenderCache(this.world, basePos.add(-1, -1, -1), basePos.add(16, 16, 16), 1);
                MinecraftForgeClient.onRebuildChunk(this.world, this.position, regionCache);
                generator.setCompiledChunk(compiledchunk);
            } finally {
                generator.getLock().unlock();
            }

            HashSet<TileEntity> globalTileEntities = null;
            if (regionCache != null && !regionCache.extendedLevelsInChunkCache()) {
                ++renderChunksUpdated;
                IslandCoreCuller.Context coreCtx = (PureFPSConfig.enabled && PureFPSConfig.islandCoreCulling)
                        ? IslandCoreCuller.analyzeWorldSubchunk(regionCache, bx0, by0, bz0, x, y, z)
                        : null;
                this.purefps$sealedCavity = coreCtx != null && coreCtx.hasSealedCavity;

                if (coreCtx != null && coreCtx.emptySubchunk) {
                    compiledchunk.setVisibility(IslandCoreCuller.allOpenVisibility());
                    IslandCoreCuller.clearCurrentThread();
                } else if (coreCtx != null && coreCtx.fullyBuried) {
                    compiledchunk.setVisibility(IslandCoreCuller.allOpaqueVisibility());
                    IslandCoreCuller.clearCurrentThread();
                } else {
                    RegionRenderCacheBuilder builder = generator.getRegionRenderCacheBuilder();
                    Minecraft mc = Minecraft.getMinecraft();
                    BlockRendererDispatcher blockDispatcher = mc != null ? mc.getBlockRendererDispatcher() : null;
                    if (builder == null || blockDispatcher == null) {
                        compiledchunk.setVisibility(IslandCoreCuller.allOpenVisibility());
                        IslandCoreCuller.clearCurrentThread();
                        this.purefps$syncGlobalTileEntities(null);
                        return;
                    }
                    boolean reuseOpaqueForVis = (coreCtx != null);
                    VisGraph visGraph = reuseOpaqueForVis ? null : new VisGraph();
                    int layerUsedMask = 0;
                    EnumWorldBlockLayer[] layers = WorldLookupCaches.BLOCK_LAYERS;
                    WorldRenderer wr0 = builder.getWorldRendererByLayerId(0);
                    WorldRenderer wr1 = builder.getWorldRendererByLayerId(1);
                    WorldRenderer wr2 = builder.getWorldRendererByLayerId(2);
                    WorldRenderer wr3 = builder.getWorldRendererByLayerId(3);
                    EnumWorldBlockLayer lastForgeLayer = null;

                    BlockPos.MutableBlockPos mpos = PUREFPS$SCRATCH_MPOS.get();
                    if (mpos == null) {
                        mpos = new BlockPos.MutableBlockPos();
                        PUREFPS$SCRATCH_MPOS.set(mpos);
                    }
                    boolean directRegionTeLookup = (regionCache.getClass() == RegionRenderCache.class);
                    TileEntityRendererDispatcher teDispatcher = TileEntityRendererDispatcher.instance;

                    boolean trackAnims = PureFPSConfig.enabled && PureFPSConfig.smartAnimations;
                    if (trackAnims) {
                        SmartAnimations.beginChunkBuild();
                    }

                    try {
                        for (int ly = 0; ly < 16; ly++) {
                            int wy = by0 + ly;
                            int yShift = ly << 8;
                            for (int lz = 0; lz < 16; lz++) {
                                int wz = bz0 + lz;
                                int yzShift = yShift | (lz << 4);
                                for (int lx = 0; lx < 16; lx++) {
                                    IBlockState state;
                                    if (coreCtx != null) {
                                        int idx = yzShift | lx;
                                        if ((coreCtx.nonAirBits[idx >>> 6] & (1L << (idx & 63))) == 0L) {
                                            continue;
                                        }
                                        state = coreCtx.cachedStates[idx];
                                        mpos.set(bx0 + lx, wy, wz);
                                        if (state == null) {
                                            state = regionCache.getBlockState(mpos);
                                        }
                                    } else {
                                        mpos.set(bx0 + lx, wy, wz);
                                        state = regionCache.getBlockState(mpos);
                                    }
                                    if (state == null) {
                                        continue;
                                    }
                                    Block block = state.getBlock();
                                    if (block == null) {
                                        continue;
                                    }

                                    if (visGraph != null && block.isOpaqueCube()) {
                                        visGraph.func_178606_a(mpos);
                                    }

                                    if (block.hasTileEntity(state)) {
                                        // RegionRenderCache.getTileEntity utilise EnumCreateEntityType.QUEUED et appelle
                                        // pos.getImmutable() en interne uniquement si la position est mise en file.
                                        TileEntity te = regionCache.getTileEntity(directRegionTeLookup ? mpos : new BlockPos(mpos));
                                        if (te != null && teDispatcher != null) {
                                            TileEntitySpecialRenderer<TileEntity> tesr =
                                                    teDispatcher.getSpecialRenderer(te);
                                            if (tesr != null) {
                                                compiledchunk.addTileEntity(te);
                                                if (tesr.forceTileEntityRender()) {
                                                    if (globalTileEntities == null) {
                                                        globalTileEntities = Sets.newHashSet();
                                                    }
                                                    globalTileEntities.add(te);
                                                }
                                            }
                                        }
                                    } else if (coreCtx != null && !coreCtx.isBlockVisibleFromExterior(lx, ly, lz)) {
                                        continue;
                                    }

                                    if (block.getRenderType() != -1) {
                                        for (int i = 0; i < 4; i++) {
                                            EnumWorldBlockLayer layer = layers[i];
                                            if (!block.canRenderInLayer(layer)) {
                                                continue;
                                            }
                                            if (layer != lastForgeLayer) {
                                                ForgeHooksClient.setRenderLayer(layer);
                                                lastForgeLayer = layer;
                                            }
                                            WorldRenderer wr = (i == 0) ? wr0 : (i == 1 ? wr1 : (i == 2 ? wr2 : wr3));
                                            if (!compiledchunk.isLayerStarted(layer)) {
                                                compiledchunk.setLayerStarted(layer);
                                                this.preRenderBlocks(wr, basePos);
                                            }
                                            if (blockDispatcher.renderBlock(state, mpos, regionCache, wr)) {
                                                layerUsedMask |= (1 << i);
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        for (int i = 0; i < 4; i++) {
                            EnumWorldBlockLayer layer = layers[i];
                            if ((layerUsedMask & (1 << i)) != 0) {
                                ((MixinCompiledChunkAccessor) compiledchunk).purefps$setLayerUsed(layer);
                            }
                            if (compiledchunk.isLayerStarted(layer)) {
                                WorldRenderer wr = (i == 0) ? wr0 : (i == 1 ? wr1 : (i == 2 ? wr2 : wr3));
                                this.postRenderBlocks(layer, x, y, z, wr, compiledchunk);
                            }
                        }
                        if (trackAnims) {
                            SmartAnimations.finishChunkBuild(compiledchunk);
                            trackAnims = false;
                        }
                        if (reuseOpaqueForVis) {
                            compiledchunk.setVisibility(FastVisGraphBFS.computeVisibilityFromOpaqueBits(coreCtx.opaqueBits, coreCtx.opaqueCount));
                        } else {
                            compiledchunk.setVisibility(visGraph.computeVisibility());
                        }
                    } finally {
                        if (lastForgeLayer != null) {
                            ForgeHooksClient.setRenderLayer(null);
                        }
                        if (trackAnims) {
                            SmartAnimations.abortChunkBuild();
                        }
                        IslandCoreCuller.clearCurrentThread();
                    }
                }
            } else {
                compiledchunk.setVisibility(IslandCoreCuller.allOpenVisibility());
            }

            this.purefps$syncGlobalTileEntities(globalTileEntities);
        } finally {
            if (biomeGridActive) {
                // Nettoie FastBiomeColors.chunkGridActive = false et libère la grille 18x18 hors rebuildChunk
                FastBiomeColors.onChunkRebuildStart();
            }
            if (pooledActive) {
                RegionCachePool.endPooledBuild();
            }
        }
    }

    @Unique
    private void purefps$syncGlobalTileEntities(HashSet<TileEntity> globalTileEntities) {
        this.lockCompileTask.lock();
        try {
            boolean hasIncoming = globalTileEntities != null && !globalTileEntities.isEmpty();
            boolean hasExisting = !this.setTileEntities.isEmpty();
            if (hasIncoming || hasExisting) {
                Set<TileEntity> added = hasIncoming
                        ? Sets.newHashSet(globalTileEntities)
                        : Collections.<TileEntity>emptySet();
                Set<TileEntity> removed = hasExisting
                        ? Sets.newHashSet(this.setTileEntities)
                        : Collections.<TileEntity>emptySet();
                if (hasIncoming && hasExisting) {
                    added.removeAll(this.setTileEntities);
                    removed.removeAll(globalTileEntities);
                }
                this.setTileEntities.clear();
                if (hasIncoming) {
                    this.setTileEntities.addAll(globalTileEntities);
                }
                if (this.renderGlobal != null) {
                    this.renderGlobal.updateTileEntities(removed, added);
                }
            }
        } finally {
            this.lockCompileTask.unlock();
        }
    }

    @Redirect(
            method = {"resortTransparency", "deleteGlResources"},
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/EnumWorldBlockLayer;values()[Lnet/minecraft/util/EnumWorldBlockLayer;")
    )
    private EnumWorldBlockLayer[] purefps$cachedBlockLayers() {
        return (PureFPSConfig.enabled && PureFPSConfig.zeroAllocEnumCache)
                ? WorldLookupCaches.BLOCK_LAYERS
                : EnumWorldBlockLayer.values();
    }

    @Redirect(
            method = "setPosition",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/EnumFacing;values()[Lnet/minecraft/util/EnumFacing;")
    )
    private EnumFacing[] purefps$cachedFacings() {
        return (PureFPSConfig.enabled && PureFPSConfig.zeroAllocEnumCache)
                ? WorldLookupCaches.FACINGS
                : EnumFacing.values();
    }
}
