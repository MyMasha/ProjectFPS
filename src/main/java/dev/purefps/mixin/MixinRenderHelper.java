package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.RenderHelperCache;
import net.minecraft.client.renderer.RenderHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Délègue RenderHelper.enableStandardItemLighting() à RenderHelperCache afin d'éviter
 * les uploads JNI GL11 redondants des constantes de lumière invariantes par contexte GL.
 */
@Mixin(RenderHelper.class)
public class MixinRenderHelper {

    @Inject(method = "enableStandardItemLighting", at = @At("HEAD"), cancellable = true)
    private static void purefps$cachedEnableStandardItemLighting(CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        RenderHelperCache.enableStandardItemLighting();
        ci.cancel();
    }
}
