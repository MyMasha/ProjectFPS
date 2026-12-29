package dev.purefps.mixin;

import dev.purefps.core.FrameCost;
import dev.purefps.core.HudCache;
import dev.purefps.client.ZoomController;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.particle.EffectRenderer;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.entity.Entity;
import net.minecraft.item.ItemBow;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.MathHelper;
import net.minecraftforge.client.ForgeHooksClient;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Modules Caméra, Champ de Vision PvP, Freelook 360°, Météo & Lumière MashClient 4.0 :
 * - Champ de Vision PvP (FOV de base custom + multiplicateurs Speed I/II, Sprint, Arc, Vol, Anti-Lenteur)
 * - Zoom Optique Pro fluide
 * - Freelook 360° purement local (0 mutation de rotationYaw/Pitch côté physique ou réseau !)
 * - HurtCam personnalisable (0 % .. 100 %)
 * - Fullbright à intensité réglable & Weather Changer client
 */
@Mixin(EntityRenderer.class)
public class MixinEntityRenderer {

    @Shadow
    private Minecraft mc;

    @Shadow
    @Final
    private DynamicTexture lightmapTexture;

    @Shadow
    private boolean lightmapUpdateNeeded;

    @Unique
    private boolean purefps$lightmapParamsDirty = true;

    @Shadow
    private void renderCloudsCheck(RenderGlobal renderGlobalIn, float partialTicks, int pass) {
    }

    @Shadow
    protected void renderRainSnow(float partialTicks) {
    }

    @Unique
    private float purefps$savedGamma = 1.0F;
    @Unique
    private boolean purefps$overrodeGamma = false;
    @Unique
    private boolean purefps$lastFullbrightState = false;
    @Unique
    private float purefps$lastFullbrightStrength = 100.0F;
    @Unique
    private float purefps$smoothedPvpMult = 1.0F;
    @Unique
    private long purefps$lastFovNano = 0L;

    @Unique
    private boolean purefps$swappedFreelookAngles = false;
    @Unique
    private float purefps$realYaw;
    @Unique
    private float purefps$realPrevYaw;
    @Unique
    private float purefps$realPitch;
    @Unique
    private float purefps$realPrevPitch;

    @Unique
    private float purefps$cachedFrameFov = Float.NaN;
    @Unique
    private boolean purefps$cachedFrameFovValid = false;

    @Unique
    private boolean purefps$fullbrightLightmapBaked = false;
    @Unique
    private net.minecraft.world.World purefps$lastLightmapWorld = null;
    @Unique
    private float purefps$lastLightmapStrength = -1.0F;
    @Unique
    private boolean purefps$lastLightmapNightVision = false;
    @Unique
    private float purefps$lastLightmapBossColor = 0.0F;

    @Inject(method = "getFOVModifier", at = @At("RETURN"), cancellable = true)
    private void purefps$applyPvpFovAndSmoothZoom(float partialTicks, boolean useFOVSetting, CallbackInfoReturnable<Float> cir) {
        if (!useFOVSetting || !PureFPSConfig.enabled) {
            return;
        }
        if (this.purefps$cachedFrameFovValid) {
            if (this.purefps$cachedFrameFov != cir.getReturnValueF()) {
                cir.setReturnValue(this.purefps$cachedFrameFov);
            }
            return;
        }
        float fov = cir.getReturnValueF();

        if (MashFlags.pvpFovEnabled && this.mc != null && this.mc.gameSettings != null) {
            float base = MashFlags.pvpFovOverrideBase ? MashFlags.pvpFovBase : this.mc.gameSettings.fovSetting;
            float targetMult = 1.0F;

            if (MashFlags.pvpFovDynamic && this.mc.thePlayer != null) {
                EntityPlayerSP p = this.mc.thePlayer;
                if (p.capabilities != null && p.capabilities.isFlying) {
                    targetMult *= MashFlags.pvpFovFlyMult;
                }
                if (p.isSprinting()) {
                    targetMult += MashFlags.pvpFovSprintBoost;
                }
                PotionEffect speed = p.getActivePotionEffect(Potion.moveSpeed);
                if (speed != null) {
                    targetMult *= (speed.getAmplifier() >= 1) ? MashFlags.pvpFovSpeed2Mult : MashFlags.pvpFovSpeed1Mult;
                }
                if (!MashFlags.pvpFovIgnoreSlowness && p.isPotionActive(Potion.moveSlowdown)) {
                    targetMult *= 0.88F;
                }
                if (p.isUsingItem() && p.getItemInUse() != null && p.getItemInUse().getItem() instanceof ItemBow) {
                    float pull = Math.min(1.0F, Math.max(0.0F, p.getItemInUseDuration() / 20.0F));
                    pull = pull * pull;
                    targetMult *= (1.0F - pull * (1.0F - MashFlags.pvpFovBowZoom));
                }
            }
            if (Float.isNaN(targetMult) || Float.isInfinite(targetMult) || targetMult <= 0.0F) {
                targetMult = 1.0F;
            }

            long now = System.nanoTime();
            float dt = this.purefps$lastFovNano == 0L ? 0.016F : (now - this.purefps$lastFovNano) * 1.0e-9F;
            this.purefps$lastFovNano = now;
            if (dt < 0.0F || dt > 0.1F) dt = 0.016F;
            if (Float.isNaN(this.purefps$smoothedPvpMult) || Float.isInfinite(this.purefps$smoothedPvpMult)) {
                this.purefps$smoothedPvpMult = 1.0F;
            }
            this.purefps$smoothedPvpMult += (targetMult - this.purefps$smoothedPvpMult) * (1.0F - (float) Math.exp(-16.0F * dt));

            fov = base * (MashFlags.pvpFovDynamic ? this.purefps$smoothedPvpMult : 1.0F);

            Entity view = this.mc.getRenderViewEntity();
            if (view != null && this.mc.theWorld != null) {
                Block block = ActiveRenderInfo.getBlockAtEntityViewpoint(this.mc.theWorld, view, partialTicks);
                if (block != null && block.getMaterial() == Material.water) {
                    fov = fov * 60.0F / 70.0F;
                }
            }
        }

        float finalFov = ZoomController.applyFov(this.mc, fov);
        if (Float.isNaN(finalFov) || Float.isInfinite(finalFov) || finalFov <= 0.0F) {
            finalFov = cir.getReturnValueF();
        }
        this.purefps$cachedFrameFov = finalFov;
        this.purefps$cachedFrameFovValid = true;
        if (finalFov != cir.getReturnValueF()) {
            cir.setReturnValue(finalFov);
        }
    }

    @Inject(method = "hurtCameraEffect", at = @At("HEAD"), cancellable = true)
    private void purefps$disableHurtCamIfConfigured(float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        if (PureFPSConfig.noHurtCam || (MashFlags.hurtCamCustom && MashFlags.hurtCamIntensity <= 0.01F)) {
            ci.cancel();
        }
    }

    @Redirect(
            method = "hurtCameraEffect",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;rotate(FFFF)V")
    )
    private void purefps$scaleHurtCamRoll(float angle, float x, float y, float z) {
        if (PureFPSConfig.enabled && MashFlags.hurtCamCustom && z != 0.0F) {
            GlStateManager.rotate(angle * MashFlags.hurtCamIntensity, x, y, z);
        } else {
            GlStateManager.rotate(angle, x, y, z);
        }
    }

    @Redirect(
            method = "updateCameraAndRender",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/entity/EntityPlayerSP;setAngles(FF)V")
    )
    private void purefps$redirectMouseToFreelookIfActive(EntityPlayerSP player, float yawDelta, float pitchDelta) {
        if (PureFPSConfig.enabled && MashFlags.freelookActive) {
            MashFlags.freelookYaw += yawDelta * 0.15F;
            float sign = MashFlags.freelookInvertY ? 1.0F : -1.0F;
            MashFlags.freelookPitch = MathHelper.clamp_float(MashFlags.freelookPitch + pitchDelta * 0.15F * sign, -90.0F, 90.0F);
        } else if (player != null) {
            player.setAngles(yawDelta, pitchDelta);
        }
    }

    @Inject(method = "orientCamera", at = @At("HEAD"))
    private void purefps$beginFreelookOrient(float partialTicks, CallbackInfo ci) {
        if (PureFPSConfig.enabled && MashFlags.freelookActive && this.mc != null && this.mc.thePlayer != null
                && this.mc.getRenderViewEntity() == this.mc.thePlayer) {
            EntityPlayerSP p = this.mc.thePlayer;
            this.purefps$realYaw = p.rotationYaw;
            this.purefps$realPrevYaw = p.prevRotationYaw;
            this.purefps$realPitch = p.rotationPitch;
            this.purefps$realPrevPitch = p.prevRotationPitch;
            p.rotationYaw = MashFlags.freelookYaw;
            p.prevRotationYaw = MashFlags.freelookYaw;
            p.rotationPitch = MashFlags.freelookPitch;
            p.prevRotationPitch = MashFlags.freelookPitch;
            this.purefps$swappedFreelookAngles = true;
        }
    }

    @Inject(method = "orientCamera", at = @At("RETURN"))
    private void purefps$endFreelookOrient(float partialTicks, CallbackInfo ci) {
        if (this.purefps$swappedFreelookAngles) {
            this.purefps$swappedFreelookAngles = false;
            if (this.mc != null && this.mc.thePlayer != null) {
                EntityPlayerSP p = this.mc.thePlayer;
                p.rotationYaw = this.purefps$realYaw;
                p.prevRotationYaw = this.purefps$realPrevYaw;
                p.rotationPitch = this.purefps$realPitch;
                p.prevRotationPitch = this.purefps$realPrevPitch;
            }
        }
    }

    @Unique
    private boolean purefps$shouldSkipRain(float partialTicks) {
        if (!PureFPSConfig.enabled) {
            return false;
        }
        if (MashFlags.weatherChangerEnabled) {
            return MashFlags.weatherMode == 0;
        }
        return this.mc == null || this.mc.theWorld == null || this.mc.theWorld.getRainStrength(partialTicks) <= 0.0F;
    }

    @Inject(method = "renderRainSnow", at = @At("HEAD"), cancellable = true)
    private void purefps$skipClearWeatherRainRender(float partialTicks, CallbackInfo ci) {
        if (this.purefps$shouldSkipRain(partialTicks)) {
            ci.cancel();
        }
    }

    @Inject(method = "addRainParticles", at = @At("HEAD"), cancellable = true)
    private void purefps$skipClearWeatherRainTicks(CallbackInfo ci) {
        if (this.purefps$shouldSkipRain(1.0F)) {
            ci.cancel();
        }
    }

    @Inject(method = "updateCameraAndRender", at = @At("HEAD"))
    private void purefps$syncFullbrightChange(float partialTicks, long nanoTime, CallbackInfo ci) {
        this.purefps$cachedFrameFovValid = false;
        if (this.purefps$overrodeGamma) {
            this.purefps$overrodeGamma = false;
            if (this.mc != null && this.mc.gameSettings != null) {
                this.mc.gameSettings.gammaSetting = this.purefps$savedGamma;
            }
        }
        if (this.purefps$swappedFreelookAngles) {
            this.purefps$swappedFreelookAngles = false;
            if (this.mc != null && this.mc.thePlayer != null) {
                EntityPlayerSP p = this.mc.thePlayer;
                p.rotationYaw = this.purefps$realYaw;
                p.prevRotationYaw = this.purefps$realPrevYaw;
                p.rotationPitch = this.purefps$realPitch;
                p.prevRotationPitch = this.purefps$realPrevPitch;
            }
        }
        if (this.mc == null || this.mc.theWorld == null) {
            this.purefps$lastLightmapWorld = null;
            this.purefps$fullbrightLightmapBaked = false;
        }
        boolean fb = PureFPSConfig.enabled && PureFPSConfig.fullbright;
        float strength = MashFlags.fullbrightStrength;
        if (fb != this.purefps$lastFullbrightState || Math.abs(strength - this.purefps$lastFullbrightStrength) > 0.5F) {
            this.purefps$lastFullbrightState = fb;
            this.purefps$lastFullbrightStrength = strength;
            this.purefps$fullbrightLightmapBaked = false;
            this.lightmapUpdateNeeded = true;
        }
    }

    @Shadow
    private float bossColorModifier;

    @Inject(method = "updateLightmap", at = @At("HEAD"), cancellable = true)
    private void purefps$beginFullbrightLightmap(float partialTicks, CallbackInfo ci) {
        if (!this.lightmapUpdateNeeded) {
            return;
        }
        if (PureFPSConfig.enabled && PureFPSConfig.fullbright && this.mc != null && this.mc.gameSettings != null) {
            float strength = MashFlags.fullbrightStrength;
            boolean nightVision = this.mc.thePlayer != null && this.mc.thePlayer.isPotionActive(Potion.nightVision);
            net.minecraft.world.World world = this.mc.theWorld;
            // En Fullbright maximal (>= 99 %), la table lightmap 16x16 est 100 % saturée à 1.0 -> inutile de ré-uploader
            // glTexSubImage2D 20 fois par seconde tant que le monde, NightVision et bossColorModifier n'ont pas changé !
            if (strength >= 99.0F
                    && this.purefps$fullbrightLightmapBaked
                    && world == this.purefps$lastLightmapWorld
                    && nightVision == this.purefps$lastLightmapNightVision
                    && this.bossColorModifier == this.purefps$lastLightmapBossColor
                    && Math.abs(strength - this.purefps$lastLightmapStrength) <= 0.5F) {
                this.lightmapUpdateNeeded = false;
                ci.cancel();
                return;
            }
            this.purefps$savedGamma = this.mc.gameSettings.gammaSetting;
            this.mc.gameSettings.gammaSetting = Math.max(1.0F, strength * 0.16F);
            this.purefps$overrodeGamma = true;
            this.purefps$lastLightmapWorld = world;
            this.purefps$lastLightmapStrength = strength;
            this.purefps$lastLightmapNightVision = nightVision;
            this.purefps$lastLightmapBossColor = this.bossColorModifier;
            this.purefps$fullbrightLightmapBaked = true;
        } else {
            this.purefps$fullbrightLightmapBaked = false;
            this.purefps$lastLightmapWorld = null;
        }
    }

    @Inject(
            method = "updateLightmap",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/texture/DynamicTexture;updateDynamicTexture()V",
                    shift = At.Shift.AFTER
            )
    )
    private void purefps$markLightmapParamsDirty(float partialTicks, CallbackInfo ci) {
        this.purefps$lightmapParamsDirty = true;
    }

    @Inject(method = "enableLightmap", at = @At("HEAD"), cancellable = true)
    private void purefps$optimizeEnableLightmap(CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.lightmapTexture == null) {
            return;
        }
        if (GlStateCache.isLightmapEnabled() && !this.purefps$lightmapParamsDirty && GlStateCache.isLightmapMatrixReady()) {
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            ci.cancel();
            return;
        }
        GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit);
        if (!GlStateCache.isLightmapMatrixReady()) {
            GlStateManager.matrixMode(GL11.GL_TEXTURE);
            GlStateManager.loadIdentity();
            float f = 0.00390625F;
            GlStateManager.scale(f, f, f);
            GlStateManager.translate(8.0F, 8.0F, 8.0F);
            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
            GlStateCache.setLightmapMatrixReady(true);
        }
        GlStateManager.bindTexture(this.lightmapTexture.getGlTextureId());
        if (this.purefps$lightmapParamsDirty) {
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_CLAMP);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_CLAMP);
            this.purefps$lightmapParamsDirty = false;
        }
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.enableTexture2D();
        GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
        ci.cancel();
    }

    @Inject(method = "disableLightmap", at = @At("HEAD"), cancellable = true)
    private void purefps$optimizeDisableLightmap(CallbackInfo ci) {
        if (PureFPSConfig.enabled && GlStateCache.isLightmapKnownDisabled()) {
            ci.cancel();
        }
    }

    @Inject(method = "updateLightmap", at = @At("RETURN"))
    private void purefps$endFullbrightLightmap(float partialTicks, CallbackInfo ci) {
        if (this.purefps$overrodeGamma) {
            this.purefps$overrodeGamma = false;
            if (this.mc != null && this.mc.gameSettings != null) {
                this.mc.gameSettings.gammaSetting = this.purefps$savedGamma;
            }
        }
    }

    @Inject(method = "setupCameraTransform", at = @At("HEAD"))
    private void purefps$beginCameraMatrixRecord(float partialTicks, int pass, CallbackInfo ci) {
        if (PureFPSConfig.enabled) {
            if (this.mc != null) {
                dev.purefps.core.FastCameraMatrices.setViewport(0, 0, this.mc.displayWidth, this.mc.displayHeight);
            }
            dev.purefps.core.FastCameraMatrices.beginCameraSetup(dev.purefps.core.GlStateCache.matrixMode);
        }
    }

    @Redirect(
            method = "setupCameraTransform",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/glu/Project;gluPerspective(FFFF)V", remap = false)
    )
    private void purefps$recordCameraPerspective(float fovy, float aspect, float zNear, float zFar) {
        if (dev.purefps.core.FastCameraMatrices.recording) {
            dev.purefps.core.FastCameraMatrices.onPerspective(fovy, aspect, zNear, zFar);
        }
        org.lwjgl.util.glu.Project.gluPerspective(fovy, aspect, zNear, zFar);
    }

    @Inject(method = "setupCameraTransform", at = @At("RETURN"))
    private void purefps$endCameraMatrixRecord(float partialTicks, int pass, CallbackInfo ci) {
        if (dev.purefps.core.FastCameraMatrices.recording) {
            dev.purefps.core.FastCameraMatrices.endCameraSetup();
        }
    }

    @Redirect(
            method = "renderWorldPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/particle/EffectRenderer;renderLitParticles(Lnet/minecraft/entity/Entity;F)V"
            )
    )
    private void purefps$profRenderLitParticles(EffectRenderer effectRenderer, Entity entityIn, float partialTicks) {
        if (!LiveFrameProfiler.ENABLED) {
            long costStart = FrameCost.start();
            effectRenderer.renderLitParticles(entityIn, partialTicks);
            FrameCost.end(FrameCost.PARTICLES, costStart);
            return;
        }
        long t0 = System.nanoTime();
        try {
            effectRenderer.renderLitParticles(entityIn, partialTicks);
        } finally {
            LiveFrameProfiler.addParticlesNs(System.nanoTime() - t0);
        }
    }

    @Redirect(
            method = "renderWorldPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/particle/EffectRenderer;renderParticles(Lnet/minecraft/entity/Entity;F)V"
            )
    )
    private void purefps$profRenderParticles(EffectRenderer effectRenderer, Entity entityIn, float partialTicks) {
        if (!LiveFrameProfiler.ENABLED) {
            long costStart = FrameCost.start();
            effectRenderer.renderParticles(entityIn, partialTicks);
            FrameCost.end(FrameCost.PARTICLES, costStart);
            return;
        }
        long t0 = System.nanoTime();
        try {
            effectRenderer.renderParticles(entityIn, partialTicks);
        } finally {
            LiveFrameProfiler.addParticlesNs(System.nanoTime() - t0);
        }
    }

    @Redirect(
            method = "renderWorldPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/RenderGlobal;renderSky(FI)V"
            )
    )
    private void purefps$profRenderSky(RenderGlobal renderGlobal, float partialTicks, int pass) {
        if (!LiveFrameProfiler.ENABLED) {
            long costStart = FrameCost.start();
            renderGlobal.renderSky(partialTicks, pass);
            FrameCost.end(FrameCost.SKY, costStart);
            return;
        }
        long t0 = System.nanoTime();
        try {
            renderGlobal.renderSky(partialTicks, pass);
        } finally {
            LiveFrameProfiler.addSkyWeatherNs(System.nanoTime() - t0);
        }
    }

    @Redirect(
            method = "renderWorldPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/EntityRenderer;renderCloudsCheck(Lnet/minecraft/client/renderer/RenderGlobal;FI)V"
            )
    )
    private void purefps$profRenderCloudsCheck(EntityRenderer self, RenderGlobal renderGlobalIn, float partialTicks, int pass) {
        if (!LiveFrameProfiler.ENABLED) {
            this.renderCloudsCheck(renderGlobalIn, partialTicks, pass);
            return;
        }
        long t0 = System.nanoTime();
        try {
            this.renderCloudsCheck(renderGlobalIn, partialTicks, pass);
        } finally {
            LiveFrameProfiler.addSkyWeatherNs(System.nanoTime() - t0);
        }
    }

    @Redirect(
            method = "renderWorldPass",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/EntityRenderer;renderRainSnow(F)V"
            )
    )
    private void purefps$profRenderRainSnow(EntityRenderer self, float partialTicks) {
        if (!LiveFrameProfiler.ENABLED) {
            this.renderRainSnow(partialTicks);
            return;
        }
        long t0 = System.nanoTime();
        try {
            this.renderRainSnow(partialTicks);
        } finally {
            LiveFrameProfiler.addSkyWeatherNs(System.nanoTime() - t0);
        }
    }

    @Inject(method = "renderWorldPass", at = @At("RETURN"))
    private void purefps$unbindVaoAfterWorldPass(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        GlStateCache.unbindVertexArray();
    }

    @Redirect(
            method = "updateCameraAndRender",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/GuiIngame;renderGameOverlay(F)V"
            )
    )
    private void purefps$profRenderGameOverlay(GuiIngame guiIngame, float partialTicks) {
        if (!LiveFrameProfiler.ENABLED) {
            long costStart = FrameCost.start();
            try {
                HudCache.render(Minecraft.getMinecraft(), guiIngame, partialTicks);
            } finally {
                FrameCost.end(FrameCost.HUD, costStart);
                GlStateCache.unbindVertexArray();
            }
            return;
        }
        long t0 = System.nanoTime();
        try {
            HudCache.render(Minecraft.getMinecraft(), guiIngame, partialTicks);
        } finally {
            LiveFrameProfiler.addHudGuiNs(System.nanoTime() - t0);
            GlStateCache.unbindVertexArray();
        }
    }

    @Redirect(
            method = "updateCameraAndRender",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/client/ForgeHooksClient;drawScreen(Lnet/minecraft/client/gui/GuiScreen;IIF)V",
                    remap = false
            )
    )
    private void purefps$profDrawScreen(GuiScreen screen, int mouseX, int mouseY, float partialTicks) {
        if (!LiveFrameProfiler.ENABLED) {
            try {
                ForgeHooksClient.drawScreen(screen, mouseX, mouseY, partialTicks);
            } finally {
                GlStateCache.unbindVertexArray();
            }
            return;
        }
        long t0 = System.nanoTime();
        try {
            ForgeHooksClient.drawScreen(screen, mouseX, mouseY, partialTicks);
        } finally {
            LiveFrameProfiler.addHudGuiNs(System.nanoTime() - t0);
            GlStateCache.unbindVertexArray();
        }
    }

    @Unique
    private long purefps$worldCostStart;

    @Unique
    private long purefps$handCostStart;

    @Inject(method = "renderHand", at = @At("HEAD"))
    private void purefps$handCostHead(float partialTicks, int xOffset, CallbackInfo ci) {
        this.purefps$handCostStart = FrameCost.start();
    }

    @Inject(method = "renderHand", at = @At("RETURN"))
    private void purefps$handCostReturn(float partialTicks, int xOffset, CallbackInfo ci) {
        FrameCost.end(FrameCost.HAND, this.purefps$handCostStart);
    }

    @Inject(method = "renderWorld(FJ)V", at = @At("HEAD"))
    private void purefps$worldCostHead(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        this.purefps$worldCostStart = FrameCost.start();
    }

    @Inject(method = "renderWorld(FJ)V", at = @At("RETURN"))
    private void purefps$worldCostReturn(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        FrameCost.end(FrameCost.WORLD, this.purefps$worldCostStart);
    }
}
