package dev.purefps.mixin;

import com.google.common.collect.ImmutableSetMultimap;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ClientLightQueue;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.core.WorldLookupCaches;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.BlockBed;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;
import net.minecraft.world.ChunkCoordIntPair;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.storage.WorldInfo;
import net.minecraftforge.common.ForgeChunkManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Random;
import java.util.Set;

/**
 * 1. Permet de désactiver optionnellement les recalculs lourds de Skylight côté client.
 * 2. Côté client uniquement (isRemote), remplace setActivePlayerChunksAndCheckLight pour ne suivre
 *    que mc.thePlayer (au lieu des 30-200 joueurs/PNJ de lobby) avec cache (chunkX, chunkZ, renderDist)
 *    éliminant ~8 000-11 500 allocations ChunkCoordIntPair (~220 Ko/tick) et le thrashing L2/L3.
 * 3. @Overwrite zéro-allocation sur getWorldTime, getCelestialAngle, getRainStrength, getThunderStrength
 *    et getSkyColor (avec Vec3 mis en cache lorsque vis_sky_color est actif).
 * 4. Signale à SmartChunkUpdateScheduler toute modification réelle de bloc côté client.
 */
@Mixin(World.class)
public abstract class MixinWorld {

    @Shadow
    @Final
    public boolean isRemote;

    @Shadow
    @Final
    public WorldProvider provider;

    @Shadow
    protected WorldInfo worldInfo;

    @Shadow
    protected Set<ChunkCoordIntPair> activeChunkSet;

    @Shadow
    private int ambientTickCountdown;

    @Shadow
    @Final
    public Random rand;

    @Shadow
    public float prevRainingStrength;

    @Shadow
    public float rainingStrength;

    @Shadow
    public float prevThunderingStrength;

    @Shadow
    public float thunderingStrength;

    @Shadow
    protected abstract int getRenderDistanceChunks();

    @Shadow
    public abstract boolean checkLight(BlockPos pos);

    @Shadow(remap = false)
    public abstract ImmutableSetMultimap<ChunkCoordIntPair, ForgeChunkManager.Ticket> getPersistentChunks();

    @Unique
    private static final int PUREFPS_CHUNK_PAIR_CACHE_BITS = 6;

    @Unique
    private static final int PUREFPS_CHUNK_PAIR_CACHE_DIM = 1 << PUREFPS_CHUNK_PAIR_CACHE_BITS;

    @Unique
    private static final int PUREFPS_CHUNK_PAIR_CACHE_MASK = PUREFPS_CHUNK_PAIR_CACHE_DIM - 1;

    @Unique
    private ChunkCoordIntPair[] purefps$chunkPairCache = null;

    @Unique
    private boolean purefps$activeChunkCacheValid = false;

    @Unique
    private int purefps$lastActiveChunkX = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastActiveChunkZ = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastActiveRenderDist = Integer.MIN_VALUE;

    @Unique
    private int purefps$lastPersistentCount = -1;

    @Unique
    private int purefps$cachedSkyRgb = Integer.MIN_VALUE;

    @Unique
    private Vec3 purefps$cachedSkyVec = null;

    @Unique
    private long purefps$getRealWorldTime() {
        if (this.provider != null) {
            return this.provider.getWorldTime();
        }
        return this.worldInfo != null ? this.worldInfo.getWorldTime() : 0L;
    }

    @Unique
    private long purefps$getCustomTimePreservingDay() {
        long realTime = this.purefps$getRealWorldTime();
        long dayBase = (realTime >= 0L ? (realTime / 24000L) : Math.floorDiv(realTime, 24000L)) * 24000L;
        long timeOfDay = Math.floorMod(MashFlags.customWorldTime, 24000L);
        return dayBase + timeOfDay;
    }

    @Unique
    private ChunkCoordIntPair purefps$acquireChunkPair(int chunkX, int chunkZ) {
        ChunkCoordIntPair[] cache = this.purefps$chunkPairCache;
        if (cache == null) {
            cache = new ChunkCoordIntPair[PUREFPS_CHUNK_PAIR_CACHE_DIM * PUREFPS_CHUNK_PAIR_CACHE_DIM];
            this.purefps$chunkPairCache = cache;
        }
        int idx = ((chunkX & PUREFPS_CHUNK_PAIR_CACHE_MASK) << PUREFPS_CHUNK_PAIR_CACHE_BITS)
                | (chunkZ & PUREFPS_CHUNK_PAIR_CACHE_MASK);
        ChunkCoordIntPair cached = cache[idx];
        if (cached != null && cached.chunkXPos == chunkX && cached.chunkZPos == chunkZ) {
            return cached;
        }
        ChunkCoordIntPair fresh = new ChunkCoordIntPair(chunkX, chunkZ);
        cache[idx] = fresh;
        return fresh;
    }

    @Inject(method = "setActivePlayerChunksAndCheckLight", at = @At("HEAD"), cancellable = true)
    private void purefps$cachedClientActivePlayerChunks(CallbackInfo ci) {
        if (!this.isRemote || !PureFPSConfig.enabled) {
            return;
        }
        ci.cancel();

        Minecraft mc = Minecraft.getMinecraft();
        EntityPlayer localPlayer = (mc != null) ? mc.thePlayer : null;
        int rd = this.getRenderDistanceChunks();
        if (rd < 0) {
            rd = 0;
        }
        ImmutableSetMultimap<ChunkCoordIntPair, ForgeChunkManager.Ticket> persistent = this.getPersistentChunks();
        int persistentCount = (persistent != null) ? persistent.size() : 0;

        if (localPlayer != null) {
            int cx = MathHelper.floor_double(localPlayer.posX) >> 4;
            int cz = MathHelper.floor_double(localPlayer.posZ) >> 4;
            if (!this.purefps$activeChunkCacheValid
                    || cx != this.purefps$lastActiveChunkX
                    || cz != this.purefps$lastActiveChunkZ
                    || rd != this.purefps$lastActiveRenderDist
                    || persistentCount != this.purefps$lastPersistentCount
                    || this.activeChunkSet.isEmpty()) {
                int stepX = cx - this.purefps$lastActiveChunkX;
                int stepZ = cz - this.purefps$lastActiveChunkZ;
                boolean canDelta = this.purefps$activeChunkCacheValid
                        && rd == this.purefps$lastActiveRenderDist
                        && rd <= 64
                        && persistentCount == 0
                        && this.purefps$lastPersistentCount == 0
                        && this.activeChunkSet.size() == (2 * rd + 1) * (2 * rd + 1)
                        && stepX >= -1 && stepX <= 1
                        && stepZ >= -1 && stepZ <= 1
                        && (stepX != 0 || stepZ != 0);

                if (canDelta) {
                    int prevCx = this.purefps$lastActiveChunkX;
                    int prevCz = this.purefps$lastActiveChunkZ;
                    int oldEdgeX = prevCx - stepX * rd;
                    int newEdgeX = cx + stepX * rd;
                    int oldEdgeZ = prevCz - stepZ * rd;
                    int newEdgeZ = cz + stepZ * rd;

                    if (stepX != 0) {
                        for (int dz = -rd; dz <= rd; ++dz) {
                            this.activeChunkSet.remove(this.purefps$acquireChunkPair(oldEdgeX, prevCz + dz));
                        }
                    }
                    if (stepZ != 0) {
                        for (int dx = -rd; dx <= rd; ++dx) {
                            int rx = prevCx + dx;
                            if (stepX == 0 || rx != oldEdgeX) {
                                this.activeChunkSet.remove(this.purefps$acquireChunkPair(rx, oldEdgeZ));
                            }
                        }
                    }
                    if (stepX != 0) {
                        for (int dz = -rd; dz <= rd; ++dz) {
                            this.activeChunkSet.add(this.purefps$acquireChunkPair(newEdgeX, cz + dz));
                        }
                    }
                    if (stepZ != 0) {
                        for (int dx = -rd; dx <= rd; ++dx) {
                            int ax = cx + dx;
                            if (stepX == 0 || ax != newEdgeX) {
                                this.activeChunkSet.add(this.purefps$acquireChunkPair(ax, newEdgeZ));
                            }
                        }
                    }
                } else {
                    this.activeChunkSet.clear();
                    if (persistentCount > 0) {
                        this.activeChunkSet.addAll(persistent.keySet());
                    }
                    for (int dx = -rd; dx <= rd; ++dx) {
                        int targetX = cx + dx;
                        for (int dz = -rd; dz <= rd; ++dz) {
                            this.activeChunkSet.add(this.purefps$acquireChunkPair(targetX, cz + dz));
                        }
                    }
                }
                this.purefps$lastActiveChunkX = cx;
                this.purefps$lastActiveChunkZ = cz;
                this.purefps$lastActiveRenderDist = rd;
                this.purefps$lastPersistentCount = persistentCount;
                this.purefps$activeChunkCacheValid = true;
            }
        } else if (this.purefps$activeChunkCacheValid || !this.activeChunkSet.isEmpty()) {
            this.activeChunkSet.clear();
            if (persistentCount > 0) {
                this.activeChunkSet.addAll(persistent.keySet());
            }
            this.purefps$activeChunkCacheValid = false;
            this.purefps$lastPersistentCount = persistentCount;
            this.purefps$chunkPairCache = null;
        }

        if (this.ambientTickCountdown > 0) {
            --this.ambientTickCountdown;
        }

        if (localPlayer != null) {
            int lx = MathHelper.floor_double(localPlayer.posX) + this.rand.nextInt(11) - 5;
            int ly = MathHelper.floor_double(localPlayer.posY) + this.rand.nextInt(11) - 5;
            int lz = MathHelper.floor_double(localPlayer.posZ) + this.rand.nextInt(11) - 5;
            this.checkLight(WorldLookupCaches.acquirePos(lx, ly, lz));
        }
    }

    @Inject(method = "checkLightFor", at = @At("HEAD"), cancellable = true)
    private void purefps$handleClientLightFor(EnumSkyBlock lightType, BlockPos pos, CallbackInfoReturnable<Boolean> cir) {
        if (!this.isRemote || !PureFPSConfig.enabled || lightType == null || pos == null) {
            return;
        }
        if (PureFPSConfig.skipClientSkylightUpdates && lightType == EnumSkyBlock.SKY) {
            cir.setReturnValue(false);
            return;
        }
        if (!ClientLightQueue.isDraining()) {
            ClientLightQueue.enqueue((World) (Object) this, lightType, pos);
            cir.setReturnValue(true);
        }
    }

    /**
     * @author MashClient
     * @reason Élimine l'allocation CallbackInfoReturnable<Long> sur chaque appel chaud World.getWorldTime()
     *         et préserve le jour réel (realTime / 24000L) * 24000L quand vis_time_changer est actif.
     */
    @Overwrite
    public long getWorldTime() {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.timeChangerEnabled) {
            return this.purefps$getCustomTimePreservingDay();
        }
        return this.purefps$getRealWorldTime();
    }

    /**
     * @author MashClient
     * @reason Élimine l'allocation CallbackInfoReturnable<Float> sur chaque appel chaud World.getCelestialAngle().
     */
    @Overwrite
    public float getCelestialAngle(float partialTicks) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.timeChangerEnabled && this.provider != null) {
            return this.provider.calculateCelestialAngle(this.purefps$getCustomTimePreservingDay(), 0.0F);
        }
        return this.provider.calculateCelestialAngle(this.worldInfo.getWorldTime(), partialTicks);
    }

    /**
     * @author MashClient
     * @reason Élimine l'allocation CallbackInfoReturnable<Float> + boxing sur chaque appel World.getRainStrength().
     */
    @Overwrite
    public float getRainStrength(float delta) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.weatherChangerEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            return MashFlags.weatherMode >= 1 ? 1.0F : 0.0F;
        }
        return this.prevRainingStrength + (this.rainingStrength - this.prevRainingStrength) * delta;
    }

    /**
     * @author MashClient
     * @reason Élimine l'allocation CallbackInfoReturnable<Float> + boxing sur chaque appel World.getThunderStrength().
     */
    @Overwrite
    public float getThunderStrength(float delta) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.weatherChangerEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            return MashFlags.weatherMode == 2 ? 1.0F : 0.0F;
        }
        return (this.prevThunderingStrength + (this.thunderingStrength - this.prevThunderingStrength) * delta)
                * this.getRainStrength(delta);
    }

    /**
     * @author MashClient
     * @reason Élimine CallbackInfoReturnable<Vec3> et réutilise le Vec3 immuable mis en cache quand vis_sky_color est actif.
     */
    @Overwrite
    public Vec3 getSkyColor(Entity cameraEntity, float partialTicks) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.skyColorEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            int rgb = MashFlags.skyColorArgb & 0x00FFFFFF;
            Vec3 cached = this.purefps$cachedSkyVec;
            if (cached == null || this.purefps$cachedSkyRgb != rgb) {
                double r = (double) ((rgb >>> 16) & 0xFF) / 255.0D;
                double g = (double) ((rgb >>> 8) & 0xFF) / 255.0D;
                double b = (double) (rgb & 0xFF) / 255.0D;
                cached = new Vec3(r, g, b);
                this.purefps$cachedSkyRgb = rgb;
                this.purefps$cachedSkyVec = cached;
            }
            return cached;
        }
        return this.provider.getSkyColor(cameraEntity, partialTicks);
    }

    @Inject(
            method = "setBlockState(Lnet/minecraft/util/BlockPos;Lnet/minecraft/block/state/IBlockState;I)Z",
            at = @At("HEAD")
    )
    private void purefps$markClientBlockStateChangeUrgent(
            BlockPos pos,
            IBlockState newState,
            int flags,
            CallbackInfoReturnable<Boolean> cir
    ) {
        if (!this.isRemote || !PureFPSConfig.enabled || pos == null) {
            return;
        }
        World self = (World) (Object) this;
        if (!self.isBlockLoaded(pos)) {
            return;
        }
        IBlockState prevState = self.getBlockState(pos);
        if (prevState != null && prevState.equals(newState)) {
            return;
        }
        Block nextBlock = newState != null ? newState.getBlock() : null;
        Block prevBlock = prevState != null ? prevState.getBlock() : null;
        boolean isBed = (nextBlock instanceof BlockBed) || (prevBlock instanceof BlockBed);
        SmartChunkUpdateScheduler.markDynamicBlockChange(pos.getX(), pos.getY(), pos.getZ(), isBed);
    }
}
