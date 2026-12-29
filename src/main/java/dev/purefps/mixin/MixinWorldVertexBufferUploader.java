package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.ImmediateVboUploader;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.WorldVertexBufferUploader;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Redirige WorldVertexBufferUploader.draw(WorldRenderer) vers un ring VBO persistant
 * triple-bufférisé + QuadIndexBuffer afin d'éliminer les client-side vertex arrays (VBO=0)
 * et la triangulation CPU de GL_QUADS sous Mesa3D Zink.
 */
@Mixin(WorldVertexBufferUploader.class)
public class MixinWorldVertexBufferUploader {

    @Inject(method = "draw", at = @At("HEAD"), cancellable = true)
    private void purefps$drawViaImmediateVbo(WorldRenderer worldRendererIn, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || ImmediateVboUploader.isCompilingDisplayList()) {
            GlStateCache.unbindVertexArray();
            return;
        }
        if (worldRendererIn.getVertexCount() <= 0) {
            worldRendererIn.reset();
            ci.cancel();
            return;
        }
        if (ImmediateVboUploader.draw(worldRendererIn)) {
            worldRendererIn.reset();
            ci.cancel();
            return;
        }
        GlStateCache.unbindVertexArray();
    }
}
