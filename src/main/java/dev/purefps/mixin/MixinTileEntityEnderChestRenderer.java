package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import net.minecraft.client.model.ModelChest;
import net.minecraft.client.renderer.tileentity.TileEntityEnderChestRenderer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Fusionne les 3 sous-parties d'un coffre de l'Ender (chestLid, chestKnob, chestBelow)
 * en 1 seul draw call VBO GL_TRIANGLES via {@link EntityModelBatcher}.
 */
@Mixin(TileEntityEnderChestRenderer.class)
public class MixinTileEntityEnderChestRenderer {

    @Redirect(
            method = "renderTileEntityAt(Lnet/minecraft/tileentity/TileEntityEnderChest;DDDFI)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/ModelChest;renderAll()V")
    )
    private void purefps$batchEnderChestRenderAll(ModelChest model) {
        if (model == null) {
            return;
        }
        if (PureFPSConfig.enabled && EntityModelBatcher.isSupported()) {
            EntityModelBatcher.beginBatch();
            try {
                model.renderAll();
            } finally {
                EntityModelBatcher.endBatch();
            }
            return;
        }
        model.renderAll();
    }
}
