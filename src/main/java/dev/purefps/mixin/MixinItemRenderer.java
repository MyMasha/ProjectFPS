package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.ItemRenderer;
import net.minecraft.item.EnumAction;
import net.minecraft.item.ItemStack;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Modules PvP ItemRenderer MashClient :
 * - Low Fire (hauteur réglable sans push/pop supplémentaire + masquage optionnel en Créatif)
 * - Clean Water Overlay (réduction / suppression du filtre sous-marin)
 * - Viewmodel XYZ (HEAD) & Scale sur place (RETURN, sans décaler la main !)
 * - Old Animations 1.7 (block-hit épée, consommation et arc avec swing conservé)
 */
@Mixin(ItemRenderer.class)
public class MixinItemRenderer {

    @Shadow
    @Final
    private Minecraft mc;

    @Shadow
    private ItemStack itemToRender;

    @Shadow
    private void transformFirstPersonItem(float equipProgress, float swingProgress) {
    }

    @Unique
    private float purefps$currentSwingProgress = 0.0F;

    @Unique
    private EnumAction purefps$currentUseAction = null;

    @Inject(method = "renderFireInFirstPerson", at = @At("HEAD"), cancellable = true)
    private void purefps$hideFireInCreativeIfConfigured(float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !(MashFlags.lowFireEnabled || PureFPSConfig.lowFire)) {
            return;
        }
        if (MashFlags.lowFireHideCreative
                && this.mc != null
                && this.mc.thePlayer != null
                && this.mc.thePlayer.capabilities != null
                && this.mc.thePlayer.capabilities.isCreativeMode) {
            ci.cancel();
        }
    }

    @Redirect(
            method = "renderFireInFirstPerson",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;translate(FFF)V")
    )
    private void purefps$applyLowFireOffset(float x, float y, float z) {
        float yOut = y;
        if (PureFPSConfig.enabled && (MashFlags.lowFireEnabled || PureFPSConfig.lowFire)) {
            float offset = MashFlags.lowFireOffset;
            if (Float.isFinite(offset)) {
                yOut += offset;
            }
        }
        GlStateManager.translate(x, yOut, z);
    }

    @Inject(method = "renderWaterOverlayTexture", at = @At("HEAD"), cancellable = true)
    private void purefps$hideClearWaterOverlayIfMax(float partialTicks, CallbackInfo ci) {
        if (PureFPSConfig.enabled && MashFlags.cleanWaterOverlayEnabled) {
            float clarity = MashModules.num("pvp_clean_water_overlay", "clarity", 70.0F);
            if (Float.isFinite(clarity) && clarity >= 99.0F) {
                ci.cancel();
            }
        }
    }

    @Redirect(
            method = "renderWaterOverlayTexture",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GlStateManager;color(FFFF)V",
                    ordinal = 0
            )
    )
    private void purefps$scaleWaterOverlayAlpha(float r, float g, float b, float a) {
        float outA = a;
        if (PureFPSConfig.enabled && MashFlags.cleanWaterOverlayEnabled) {
            float clarity = MashModules.num("pvp_clean_water_overlay", "clarity", 70.0F);
            if (Float.isFinite(clarity)) {
                float clamped = clarity < 0.0F ? 0.0F : (clarity > 100.0F ? 100.0F : clarity);
                outA = a * (1.0F - clamped * 0.01F);
            }
        }
        GlStateManager.color(r, g, b, outA);
    }

    @Inject(method = "renderItemInFirstPerson", at = @At("HEAD"))
    private void purefps$captureFirstPersonSwingState(float partialTicks, CallbackInfo ci) {
        this.purefps$currentSwingProgress = 0.0F;
        this.purefps$currentUseAction = null;
        if (this.mc != null && this.mc.thePlayer != null) {
            this.purefps$currentSwingProgress = this.mc.thePlayer.getSwingProgress(partialTicks);
            if (this.itemToRender != null && this.mc.thePlayer.getItemInUseCount() > 0) {
                this.purefps$currentUseAction = this.itemToRender.getItemUseAction();
            }
        }
    }

    @Redirect(
            method = "renderItemInFirstPerson",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/ItemRenderer;transformFirstPersonItem(FF)V"
            )
    )
    private void purefps$applyOldAnimations17(ItemRenderer self, float equipProgress, float swingProgress) {
        float outEquip = equipProgress;
        float outSwing = swingProgress;
        if (PureFPSConfig.enabled
                && MashFlags.oldAnimationsEnabled
                && swingProgress == 0.0F
                && this.purefps$currentUseAction != null) {
            EnumAction action = this.purefps$currentUseAction;
            if (action == EnumAction.BLOCK && MashModules.bool("pvp_old_animations", "block_hit", true)) {
                outSwing = this.purefps$currentSwingProgress;
                outEquip = equipProgress * 0.2F;
            } else if ((action == EnumAction.EAT || action == EnumAction.DRINK)
                    && MashModules.bool("pvp_old_animations", "eat_17", true)) {
                outSwing = this.purefps$currentSwingProgress;
            } else if (action == EnumAction.BOW && MashModules.bool("pvp_old_animations", "bow_17", true)) {
                outSwing = this.purefps$currentSwingProgress;
            }
        }
        this.transformFirstPersonItem(outEquip, outSwing);
    }

    @Inject(method = "renderItemInFirstPerson", at = @At("RETURN"))
    private void purefps$clearFirstPersonSwingState(float partialTicks, CallbackInfo ci) {
        this.purefps$currentUseAction = null;
    }

    @Inject(method = "transformFirstPersonItem", at = @At("HEAD"))
    private void purefps$applyCustomViewmodelTranslate(float equipProgress, float swingProgress, CallbackInfo ci) {
        if (PureFPSConfig.enabled && MashFlags.viewmodelEnabled) {
            float vx = MashFlags.viewmodelX;
            float vy = MashFlags.viewmodelY;
            float vz = MashFlags.viewmodelZ;
            if (Float.isFinite(vx) && Float.isFinite(vy) && Float.isFinite(vz)) {
                GlStateManager.translate(vx, vy, vz);
            }
        }
    }

    @Inject(method = "transformFirstPersonItem", at = @At("RETURN"))
    private void purefps$applyCustomViewmodelScale(float equipProgress, float swingProgress, CallbackInfo ci) {
        if (PureFPSConfig.enabled && MashFlags.viewmodelEnabled) {
            float sc = MashFlags.viewmodelScale;
            if (Float.isFinite(sc) && sc > 0.05F && sc <= 10.0F && Math.abs(sc - 1.0F) > 0.01F) {
                GlStateManager.scale(sc, sc, sc);
            }
        }
    }
}
