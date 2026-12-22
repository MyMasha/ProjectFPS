package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.ItemRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Modules PvP Low Fire (hauteur réglable) & Viewmodel XYZ/Scale MashClient 4.0.
 */
@Mixin(ItemRenderer.class)
public class MixinItemRenderer {

    @Unique
    private boolean purefps$pushedLowFire = false;

    @Inject(method = "renderFireInFirstPerson", at = @At("HEAD"))
    private void purefps$pushLowFireOffset(float partialTicks, CallbackInfo ci) {
        this.purefps$pushedLowFire = false;
        if (PureFPSConfig.enabled && PureFPSConfig.lowFire) {
            float offset = MashFlags.lowFireOffset;
            if (!Float.isNaN(offset) && !Float.isInfinite(offset)) {
                GlStateManager.pushMatrix();
                GlStateManager.translate(0.0F, offset, 0.0F);
                this.purefps$pushedLowFire = true;
            }
        }
    }

    @Inject(method = "renderFireInFirstPerson", at = @At("RETURN"))
    private void purefps$popLowFireOffset(float partialTicks, CallbackInfo ci) {
        if (this.purefps$pushedLowFire) {
            GlStateManager.popMatrix();
            this.purefps$pushedLowFire = false;
        }
    }

    @Inject(method = "transformFirstPersonItem", at = @At("HEAD"))
    private void purefps$applyCustomViewmodel(float equipProgress, float swingProgress, CallbackInfo ci) {
        if (PureFPSConfig.enabled && MashFlags.viewmodelEnabled) {
            float vx = MashFlags.viewmodelX;
            float vy = MashFlags.viewmodelY;
            float vz = MashFlags.viewmodelZ;
            if (!Float.isNaN(vx) && !Float.isNaN(vy) && !Float.isNaN(vz)
                    && !Float.isInfinite(vx) && !Float.isInfinite(vy) && !Float.isInfinite(vz)) {
                GlStateManager.translate(vx, vy, vz);
            }
            float sc = MashFlags.viewmodelScale;
            if (!Float.isNaN(sc) && !Float.isInfinite(sc) && sc > 0.05F && sc <= 10.0F && Math.abs(sc - 1.0F) > 0.01F) {
                GlStateManager.scale(sc, sc, sc);
            }
        }
    }
}
