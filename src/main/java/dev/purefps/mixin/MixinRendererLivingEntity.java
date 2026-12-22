package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontCaches;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.util.EnumChatFormatting;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.nio.FloatBuffer;

/**
 * Optimisations de RendererLivingEntity (joueurs et entités vivantes) :
 * 1. Élimine le Regex Pattern.matcher(name).replaceAll("") dans rotateCorpse ("Dinnerbone" / "Grumm").
 * 2. Court-circuite les 6 appels redondants à setBrightness() -> entity.getBrightness() (lookup chunk BlockPos !)
 *    dans renderLayers sur chaque joueur indemne (hurtTime <= 0 && deathTime <= 0 && combineTextures == false).
 * 3. Calcule la distance spectateur UNE SEULE FOIS par entité dans doRender pour LayerArmorBase/Arrow/Cape/HeldItem.
 * 4. Applique le module Hit Color (pvp_hit_color) et l'affichage du pseudo en F5 (vis_nametags).
 */
@Mixin(RendererLivingEntity.class)
public abstract class MixinRendererLivingEntity<T extends EntityLivingBase> {

    @Shadow
    protected FloatBuffer brightnessBuffer;

    @Shadow
    protected abstract boolean setBrightness(T entitylivingbaseIn, float partialTicks, boolean combineTextures);

    @Shadow
    protected abstract int getColorMultiplier(T entitylivingbaseIn, float lightBrightness, float partialTickTime);

    @Unique
    private Entity purefps$prevCtxEntity;
    @Unique
    private double purefps$prevCtxDistSq;
    @Unique
    private boolean purefps$prevCtxIsSelf;

    @Inject(method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V", at = @At("HEAD"))
    private void purefps$beginLivingDistanceContext(T entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci) {
        this.purefps$prevCtxEntity = dev.purefps.core.RenderContexts.currentLivingEntity;
        this.purefps$prevCtxDistSq = dev.purefps.core.RenderContexts.currentLivingDistSq;
        this.purefps$prevCtxIsSelf = dev.purefps.core.RenderContexts.currentLivingIsSelf;

        dev.purefps.core.RenderContexts.currentLivingEntity = entity;
        Minecraft mc = Minecraft.getMinecraft();
        Entity viewer = mc != null ? mc.getRenderViewEntity() : null;
        if (viewer == null || viewer == entity) {
            dev.purefps.core.RenderContexts.currentLivingIsSelf = true;
            dev.purefps.core.RenderContexts.currentLivingDistSq = 0.0D;
        } else {
            dev.purefps.core.RenderContexts.currentLivingIsSelf = false;
            dev.purefps.core.RenderContexts.currentLivingDistSq = x * x + y * y + z * z;
        }
    }

    @Inject(method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V", at = @At("RETURN"))
    private void purefps$endLivingDistanceContext(T entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci) {
        dev.purefps.core.RenderContexts.currentLivingEntity = this.purefps$prevCtxEntity;
        dev.purefps.core.RenderContexts.currentLivingDistSq = this.purefps$prevCtxDistSq;
        dev.purefps.core.RenderContexts.currentLivingIsSelf = this.purefps$prevCtxIsSelf;
        this.purefps$prevCtxEntity = null;
    }

    @Redirect(
            method = "rotateCorpse",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/EnumChatFormatting;getTextWithoutFormattingCodes(Ljava/lang/String;)Ljava/lang/String;"
            )
    )
    private String purefps$fastDinnerboneCheck(String text) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer) {
            return FastFontCaches.resolveDinnerboneToken(text);
        }
        return EnumChatFormatting.getTextWithoutFormattingCodes(text);
    }

    @SuppressWarnings("unchecked")
    @Redirect(
            method = "renderLayers",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/RendererLivingEntity;setBrightness(Lnet/minecraft/entity/EntityLivingBase;FZ)Z"
            )
    )
    private boolean purefps$fastLayerBrightnessCheck(
            RendererLivingEntity<T> self,
            EntityLivingBase entity,
            float partialTicks,
            boolean combineTextures
    ) {
        if (entity == null) {
            return false;
        }
        if (PureFPSConfig.enabled
                && !combineTextures
                && entity.hurtTime <= 0
                && entity.deathTime <= 0
                && this.getColorMultiplier((T) entity, 0.0F, partialTicks) == 0) {
            return false;
        }
        return this.setBrightness((T) entity, partialTicks, combineTextures);
    }

    @Inject(
            method = "setBrightness",
            at = @At(value = "INVOKE", target = "Ljava/nio/FloatBuffer;flip()Ljava/nio/Buffer;", remap = false)
    )
    private void purefps$applyCustomHitColor(T entitylivingbaseIn, float partialTicks, boolean combineTextures, CallbackInfoReturnable<Boolean> cir) {
        if (!PureFPSConfig.enabled || !MashFlags.hitColorEnabled || this.brightnessBuffer == null || entitylivingbaseIn == null) {
            return;
        }
        if (entitylivingbaseIn.hurtTime > 0 || entitylivingbaseIn.deathTime > 0) {
            int argb = MashFlags.hitColorArgb;
            if (MashFlags.hitColorChroma) {
                int alpha = (argb >>> 24) & 0xFF;
                if (alpha <= 0) alpha = 102;
                float hue = (System.currentTimeMillis() % 3200L) / 3200.0F;
                int rgb = java.awt.Color.HSBtoRGB(hue, 0.82F, 1.0F) & 0x00FFFFFF;
                argb = (alpha << 24) | rgb;
            }
            float a = ((argb >>> 24) & 0xFF) / 255.0F;
            float r = ((argb >>> 16) & 0xFF) / 255.0F;
            float g = ((argb >>> 8) & 0xFF) / 255.0F;
            float b = (argb & 0xFF) / 255.0F;
            this.brightnessBuffer.position(0);
            this.brightnessBuffer.put(r);
            this.brightnessBuffer.put(g);
            this.brightnessBuffer.put(b);
            this.brightnessBuffer.put(a);
        }
    }

    @Redirect(
            method = "renderModel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/model/ModelBase;render(Lnet/minecraft/entity/Entity;FFFFFF)V"
            )
    )
    private void purefps$batchLivingModelRender(
            net.minecraft.client.model.ModelBase model,
            net.minecraft.entity.Entity entity,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scale
    ) {
        if (model == null) {
            return;
        }
        if (PureFPSConfig.enabled
                && dev.purefps.core.EntityModelBatcher.isBatchableLivingModel(model)
                && dev.purefps.core.EntityModelBatcher.isSupported()) {
            int prevDepth = dev.purefps.core.EntityModelBatcher.getBatchDepth();
            dev.purefps.core.EntityModelBatcher.beginBatch();
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                while (dev.purefps.core.EntityModelBatcher.getBatchDepth() > prevDepth) {
                    dev.purefps.core.EntityModelBatcher.endBatch();
                }
            }
            return;
        }
        // Sécurité si un modèle non-batchable (moddé ou ModelDragon) est imbriqué dans un batch actif
        if (dev.purefps.core.EntityModelBatcher.isBatching()) {
            dev.purefps.core.EntityModelBatcher.flush();
            boolean prevCapturing = dev.purefps.core.EntityModelBatcher.capturing;
            dev.purefps.core.EntityModelBatcher.capturing = false;
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                dev.purefps.core.EntityModelBatcher.capturing = prevCapturing;
            }
            return;
        }
        model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Inject(method = "renderModel", at = @At("RETURN"))
    private void purefps$flushGuardAfterRenderModel(
            T entitylivingbaseIn,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scaleFactor,
            CallbackInfo ci
    ) {
        if (!dev.purefps.core.EntityModelBatcher.isBatching()
                && dev.purefps.core.EntityModelBatcher.hasPendingVerts()) {
            dev.purefps.core.EntityModelBatcher.flush();
        }
    }

    @Inject(method = "canRenderName(Lnet/minecraft/entity/EntityLivingBase;)Z", at = @At("HEAD"), cancellable = true)
    private void purefps$showOwnNametagInF5(T entity, CallbackInfoReturnable<Boolean> cir) {
        if (PureFPSConfig.enabled && MashFlags.nametagShowOwnInF5 && entity != null) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && entity == mc.thePlayer && mc.gameSettings != null
                    && mc.gameSettings.thirdPersonView > 0 && !mc.gameSettings.hideGUI && !entity.isSneaking()) {
                cir.setReturnValue(Minecraft.isGuiEnabled());
            }
        }
    }
}
