package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.RenderContexts;
import dev.purefps.module.MashFlags;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.renderer.entity.layers.LayerCape;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * LOD des capes des autres joueurs (LayerCape) :
 * Contrôlé exclusivement par le module {@code vis_cape_physics} ({@link MashFlags#capeCullEnabled}).
 */
@Mixin(LayerCape.class)
public class MixinLayerCape {

    @Inject(
            method = "doRenderLayer(Lnet/minecraft/client/entity/AbstractClientPlayer;FFFFFFF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void purefps$cullDistantPlayerCapes(
            AbstractClientPlayer player,
            float f,
            float g,
            float partialTicks,
            float h,
            float i,
            float j,
            float scale,
            CallbackInfo ci
    ) {
        if (!PureFPSConfig.enabled || !MashFlags.capeCullEnabled || player == null) {
            return;
        }
        double distSq = RenderContexts.getViewerDistSqForLayer(player);
        if (distSq >= 0.0D && distSq > MashFlags.capeMaxDistSq) {
            ci.cancel();
        }
    }
}
