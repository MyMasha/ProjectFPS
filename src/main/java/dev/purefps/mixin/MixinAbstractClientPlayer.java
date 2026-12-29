package dev.purefps.mixin;

import com.mojang.authlib.GameProfile;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Coordination FOV Statique / pvp_fov / pvp_bow_trajectory_fov :
 * - Si pvp_fov est actif : évite tout conflit avec PureFPSConfig.staticFov et verrouille à 1.0F quand dynamic_fov=false.
 * - Si pvp_fov est inactif et PureFPSConfig.staticFov=true : applique le FOV statique en respectant bowFovEnabled.
 */
@Mixin(AbstractClientPlayer.class)
public abstract class MixinAbstractClientPlayer extends EntityPlayer {

    protected MixinAbstractClientPlayer(World worldIn, GameProfile gameProfileIn) {
        super(worldIn, gameProfileIn);
    }

    @Inject(method = "getFovModifier", at = @At("HEAD"), cancellable = true)
    private void purefps$applyStaticFov(CallbackInfoReturnable<Float> cir) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        if (MashFlags.pvpFovEnabled) {
            if (!MashFlags.pvpFovDynamic) {
                cir.setReturnValue(1.0F);
            }
            return;
        }
        if (!PureFPSConfig.staticFov) {
            return;
        }
        float fov = 1.0F;
        if (MashFlags.bowFovEnabled
                && this.isUsingItem()
                && this.getItemInUse() != null
                && this.getItemInUse().getItem() == Items.bow) {
            int ticks = this.getItemInUseDuration();
            float charge = (float) ticks / 20.0F;
            charge = charge > 1.0F ? 1.0F : (charge * charge);
            fov *= 1.0F - charge * 0.15F;
        }
        cir.setReturnValue(fov);
    }
}
