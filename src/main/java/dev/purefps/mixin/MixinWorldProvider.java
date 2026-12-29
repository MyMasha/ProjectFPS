package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.world.World;
import net.minecraft.world.WorldProvider;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Module Hauteur des nuages (vis_cloud_height) :
 * surcharge uniquement côté client WorldProvider.getCloudHeight() pour ajuster l'altitude des nuages.
 */
@Mixin(WorldProvider.class)
public abstract class MixinWorldProvider {

    @Shadow
    protected World worldObj;

    @Shadow
    public abstract boolean getHasNoSky();

    @Inject(method = "getCloudHeight", at = @At("HEAD"), cancellable = true)
    private void purefps$overrideCloudHeight(CallbackInfoReturnable<Float> cir) {
        if (PureFPSConfig.enabled
                && MashFlags.cloudHeightEnabled
                && this.worldObj != null
                && this.worldObj.isRemote
                && !this.getHasNoSky()) {
            float height = MashFlags.cloudHeightValue;
            if (Float.isFinite(height)) {
                if (height < 0.0F) {
                    height = 0.0F;
                } else if (height > 320.0F) {
                    height = 320.0F;
                }
                cir.setReturnValue(height);
            }
        }
    }
}
