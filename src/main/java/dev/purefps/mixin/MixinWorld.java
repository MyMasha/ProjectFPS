package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ClientLightQueue;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.BlockBed;
import net.minecraft.block.state.IBlockState;
import net.minecraft.entity.Entity;
import net.minecraft.util.BlockPos;
import net.minecraft.util.Vec3;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import net.minecraft.world.storage.WorldInfo;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * 1. Permet de désactiver optionnellement les recalculs lourds de Skylight côté client.
 * 2. Module Time Changer (vis_time_changer) : surcharge l'heure visuelle du ciel uniquement côté client
 *    en préservant le jour réel (realTime / 24000L) * 24000L et la phase lunaire réelle.
 * 3. Module Weather Changer (vis_weather_changer) : surcharge client getRainStrength / getThunderStrength.
 * 4. Module Sky Color (vis_sky_color) : surcharge client getSkyColor.
 * 5. Signale à SmartChunkUpdateScheduler toute modification réelle de bloc côté client (même si
 *    smartChunkUpdates == false afin d'incrémenter la révision terrain des caches visibilité/biomes).
 */
@Mixin(World.class)
public class MixinWorld {

    @Shadow
    @Final
    public boolean isRemote;

    @Shadow
    @Final
    public WorldProvider provider;

    @Shadow
    protected WorldInfo worldInfo;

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

    @Inject(method = "getCelestialAngle", at = @At("HEAD"), cancellable = true)
    private void purefps$overrideCelestialAngle(float partialTicks, CallbackInfoReturnable<Float> cir) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.timeChangerEnabled && this.provider != null) {
            cir.setReturnValue(this.provider.calculateCelestialAngle(this.purefps$getCustomTimePreservingDay(), 0.0F));
        }
    }

    @Inject(method = "getRainStrength", at = @At("HEAD"), cancellable = true)
    private void purefps$overrideRainStrength(float delta, CallbackInfoReturnable<Float> cir) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.weatherChangerEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            cir.setReturnValue(MashFlags.weatherMode >= 1 ? 1.0F : 0.0F);
        }
    }

    @Inject(method = "getThunderStrength", at = @At("HEAD"), cancellable = true)
    private void purefps$overrideThunderStrength(float delta, CallbackInfoReturnable<Float> cir) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.weatherChangerEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            cir.setReturnValue(MashFlags.weatherMode == 2 ? 1.0F : 0.0F);
        }
    }

    @Inject(method = "getSkyColor", at = @At("HEAD"), cancellable = true)
    private void purefps$overrideSkyColor(Entity cameraEntity, float partialTicks, CallbackInfoReturnable<Vec3> cir) {
        if (this.isRemote && PureFPSConfig.enabled && MashFlags.skyColorEnabled
                && (this.provider == null || !this.provider.getHasNoSky())) {
            int rgb = MashFlags.skyColorArgb;
            double r = (double) ((rgb >>> 16) & 0xFF) / 255.0D;
            double g = (double) ((rgb >>> 8) & 0xFF) / 255.0D;
            double b = (double) (rgb & 0xFF) / 255.0D;
            cir.setReturnValue(new Vec3(r, g, b));
        }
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
