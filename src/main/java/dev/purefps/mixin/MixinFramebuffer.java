package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FboBlitHelper;
import dev.purefps.core.VulkanBackendHelper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Présentation FBO Haute-Fréquence (OpenGL DMA & Vulkan Zink Opaque) :
 * - Force framebufferColor[3] = 1.0F sur le Framebuffer principal (Minecraft.startGame l'initialisait à 0.0F !).
 * - Sur OpenGL natif (non-Vulkan/Zink) : transfert matériel DMA direct GL30.glBlitFramebuffer en 1 passe
 *   (zéro shader fragment, zéro 2e passe RMW alpha — sous Win32 natif sans WS_EX_LAYERED / DWM blur,
 *   DWM traite toujours la fenêtre comme 100 % opaque même avec GL_ALPHA_BITS == 8).
 * - Sur Vulkan (Mesa3D Zink / Kopper DirectComposition) ou si GL30.glBlitFramebuffer est indisponible / échoue :
 *   triangle plein écran 1-passe GLSL forçant Alpha = 1.0 (opacité parfaite sous Zink/Mesa).
 */
@Mixin(Framebuffer.class)
public class MixinFramebuffer {

    @Shadow
    public int framebufferTextureWidth;

    @Shadow
    public int framebufferTextureHeight;

    @Shadow
    public int framebufferWidth;

    @Shadow
    public int framebufferHeight;

    @Shadow
    public int framebufferObject;

    @Shadow
    public int framebufferTexture;

    @Shadow
    public float[] framebufferColor;

    @Inject(method = "framebufferClear", at = @At("HEAD"))
    private void purefps$forceOpaqueMainFramebufferClear(CallbackInfo ci) {
        if ((PureFPSConfig.enabled || VulkanBackendHelper.isVulkanActive())
                && this.framebufferColor != null
                && this.framebufferColor.length >= 4) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && (Object) this == mc.getFramebuffer()) {
                this.framebufferColor[3] = 1.0F;
            }
        }
    }

    @Inject(method = "framebufferRenderExt", at = @At("HEAD"), cancellable = true)
    private void purefps$hardwareBlitFramebuffer(int width, int height, boolean disableBlend, CallbackInfo ci) {
        Minecraft mc = Minecraft.getMinecraft();
        boolean vulkan = VulkanBackendHelper.isVulkanActive();
        if (!disableBlend
                || mc == null
                || (Object) this != mc.getFramebuffer()
                || (!(PureFPSConfig.enabled && PureFPSConfig.fastFboBlit) && !vulkan)
                || this.framebufferObject < 0
                || this.framebufferTexture <= 0
                || width <= 0
                || height <= 0
                || this.framebufferWidth <= 0
                || this.framebufferHeight <= 0
                || this.framebufferTextureWidth <= 0
                || this.framebufferTextureHeight <= 0
                || !OpenGlHelper.isFramebufferEnabled()) {
            return;
        }
        // 1. OpenGL natif (non-Vulkan/Zink) : DMA matériel direct GL30.glBlitFramebuffer (0 shader, 0 RMW).
        if (FboBlitHelper.shouldPreferHardwareBlit(vulkan)
                && FboBlitHelper.blitToBackbuffer(
                        this.framebufferObject,
                        this.framebufferWidth,
                        this.framebufferHeight,
                        width,
                        height
                )) {
            ci.cancel();
            return;
        }
        // 2. Vulkan (Zink) ou repli si GL30.glBlitFramebuffer indisponible / rejeté : triangle plein écran Alpha = 1.0.
        if (FboBlitHelper.blitOpaqueFullscreen(
                this.framebufferTexture,
                this.framebufferWidth,
                this.framebufferHeight,
                this.framebufferTextureWidth,
                this.framebufferTextureHeight,
                width,
                height
        )) {
            ci.cancel();
        }
    }
}
