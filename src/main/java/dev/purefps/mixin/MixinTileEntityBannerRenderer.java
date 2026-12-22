package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import net.minecraft.client.model.ModelBanner;
import net.minecraft.client.renderer.tileentity.TileEntityBannerRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Fusionne les 3 sous-parties d'une bannière (bannerSlate, bannerStand, bannerTop)
 * en 1 seul draw call VBO GL_TRIANGLES via {@link EntityModelBatcher}.
 */
@Mixin(TileEntityBannerRenderer.class)
public class MixinTileEntityBannerRenderer {

    @Redirect(
            method = "renderTileEntityAt(Lnet/minecraft/tileentity/TileEntityBanner;DDDFI)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/ModelBanner;renderBanner()V")
    )
    private void purefps$batchBannerRender(ModelBanner model) {
        if (model == null) {
            return;
        }
        if (PureFPSConfig.enabled && EntityModelBatcher.isSupported()) {
            EntityModelBatcher.beginBatch();
            try {
                model.renderBanner();
            } finally {
                EntityModelBatcher.endBatch();
            }
            return;
        }
        model.renderBanner();
    }
}
