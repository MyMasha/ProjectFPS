package dev.purefps.mixin;

import dev.purefps.core.FrameCost;
import dev.purefps.core.HudCache;
import dev.purefps.client.ZoomController;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.TerrainShaderProgram;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashModules;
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
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemBow;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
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
 * Modules Caméra, Champ de Vision PvP, Freelook 360°, Météo, Brouillard, Bobbing & Lumière MashClient :
 * - Champ de Vision PvP (FOV de base custom + multiplicateurs Speed I/II, Sprint, Arc, Vol, Anti-Lenteur)
 * - Sensibilité adoucie à l'arc (pvp_bow_trajectory_fov) sans muter options.txt
 * - Zoom Optique Pro fluide
 * - Freelook 360° purement local actif sur setupCameraTransform / ActiveRenderInfo / setupTerrain / cacheActiveRenderInfo
 *   avec interpolation prevFreelookYaw/Pitch (zéro chunk manquant derrière le joueur, billboards face caméra)
 * - HurtCam personnalisable (0 % .. 100 %)
 * - Fullbright à courbe gamma perceptuelle douce + invalidation reload/éclair/fin NightVision
 * - Fog Customizer (vis_fog_customizer), Minimal View Bobbing (pvp_minimal_bobbing) & Rain Splash (vis_rain_splash)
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

    @Shadow
    private float bossColorModifier;

    @Shadow
    private float bossColorModifierPrev;

    @Shadow
    private float farPlaneDistance;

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
    private boolean purefps$freelookSwapOwnedByWorldPass = false;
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
    private World purefps$lastLightmapWorld = null;
    @Unique
    private float purefps$lastLightmapStrength = -1.0F;
    @Unique
    private boolean purefps$lastLightmapNightVision = false;
    @Unique
    private float purefps$lastLightmapBossColor = 0.0F;
    @Unique
    private int purefps$lastLightmapLightning = 0;

    @Unique
    private boolean purefps$inCameraSetup = false;
    @Unique
    private float purefps$rainSplashAccumulator = 0.0F;

    // Frustum réutilisable dans renderWorldPass (élimine new Frustum() + double ClippingHelperImpl.init() par frame)
    @Unique
    private Frustum purefps$reusableFrustum = null;

    // Cache local 20 Hz des paramètres numériques MashModules lus dans EntityRenderer (zéro HashMap lookup par frame)
    @Unique
    private long purefps$lastModCacheNs = 0L;
    @Unique
    private float purefps$cachedBowDamp = 85.0F;
    @Unique
    private float purefps$cachedRainDensity = 35.0F;
    @Unique
    private float purefps$cachedWaterClarity = 70.0F;

    @Unique
    private void purefps$refreshModuleCacheIfNeeded() {
        long now = System.nanoTime();
        long prev = this.purefps$lastModCacheNs;
        if (prev != 0L && (now - prev) < 50_000_000L && now >= prev) {
            return;
        }
        this.purefps$lastModCacheNs = now;
        if (MashFlags.bowFovEnabled) {
            this.purefps$cachedBowDamp = MashModules.num("pvp_bow_trajectory_fov", "damp", 85.0F);
        }
        if (MashFlags.rainSplashDisabled) {
            this.purefps$cachedRainDensity = MashModules.num("vis_rain_splash", "density", 35.0F);
        }
        if (MashFlags.cleanWaterOverlayEnabled) {
            this.purefps$cachedWaterClarity = MashModules.num("pvp_clean_water_overlay", "clarity", 70.0F);
        }
    }

    @Unique
    private boolean purefps$beginFreelookAngleSwap() {
        if (this.purefps$swappedFreelookAngles) {
            return false;
        }
        if (PureFPSConfig.enabled
                && MashFlags.freelookActive
                && this.mc != null
                && this.mc.thePlayer != null
                && this.mc.getRenderViewEntity() == this.mc.thePlayer) {
            EntityPlayerSP p = this.mc.thePlayer;
            this.purefps$realYaw = p.rotationYaw;
            this.purefps$realPrevYaw = p.prevRotationYaw;
            this.purefps$realPitch = p.rotationPitch;
            this.purefps$realPrevPitch = p.prevRotationPitch;
            p.rotationYaw = MashFlags.freelookYaw;
            p.prevRotationYaw = MashFlags.prevFreelookYaw;
            p.rotationPitch = MashFlags.freelookPitch;
            p.prevRotationPitch = MashFlags.prevFreelookPitch;
            this.purefps$swappedFreelookAngles = true;
            return true;
        }
        return false;
    }

    @Unique
    private void purefps$endFreelookAngleSwap() {
        this.purefps$freelookSwapOwnedByWorldPass = false;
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
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/settings/GameSettings;mouseSensitivity:F",
                    opcode = 180
            )
    )
    private float purefps$dampBowAimSensitivity(GameSettings settings) {
        float baseSens = settings != null ? settings.mouseSensitivity : 0.5F;
        if (PureFPSConfig.enabled
                && MashFlags.bowFovEnabled
                && !MashFlags.freelookActive
                && this.mc != null
                && this.mc.thePlayer != null
                && this.mc.thePlayer.isUsingItem()
                && this.mc.thePlayer.getItemInUse() != null
                && this.mc.thePlayer.getItemInUse().getItem() instanceof ItemBow) {
            float pull = MathHelper.clamp_float((float) this.mc.thePlayer.getItemInUseDuration() / 20.0F, 0.0F, 1.0F);
            this.purefps$refreshModuleCacheIfNeeded();
            float dampPct = this.purefps$cachedBowDamp;
            if (Float.isFinite(dampPct)) {
                float dampFactor = MathHelper.clamp_float(dampPct * 0.01F, 0.5F, 1.0F);
                float effective = 1.0F - pull * (1.0F - dampFactor);
                return baseSens * effective;
            }
        }
        return baseSens;
    }

    @Redirect(
            method = "updateCameraAndRender",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/entity/EntityPlayerSP;setAngles(FF)V")
    )
    private void purefps$redirectMouseToFreelookIfActive(EntityPlayerSP player, float yawDelta, float pitchDelta) {
        if (PureFPSConfig.enabled && MashFlags.freelookActive) {
            float oldYaw = MashFlags.freelookYaw;
            float oldPitch = MashFlags.freelookPitch;
            float nextYaw = oldYaw + yawDelta * 0.15F;
            float sign = MashFlags.freelookInvertY ? 1.0F : -1.0F;
            float nextPitch = MathHelper.clamp_float(oldPitch + pitchDelta * 0.15F * sign, -90.0F, 90.0F);
            MashFlags.freelookYaw = nextYaw;
            MashFlags.freelookPitch = nextPitch;
            MashFlags.prevFreelookYaw += (nextYaw - oldYaw);
            MashFlags.prevFreelookPitch += (nextPitch - oldPitch);
        } else if (player != null) {
            player.setAngles(yawDelta, pitchDelta);
        }
    }

    @Inject(method = "renderWorldPass", at = @At("HEAD"))
    private void purefps$beginFreelookWorldPass(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        if (this.purefps$beginFreelookAngleSwap()) {
            this.purefps$freelookSwapOwnedByWorldPass = true;
        }
    }

    @Inject(method = "orientCamera", at = @At("HEAD"))
    private void purefps$beginFreelookOrient(float partialTicks, CallbackInfo ci) {
        if (!this.purefps$swappedFreelookAngles && this.purefps$beginFreelookAngleSwap()) {
            this.purefps$freelookSwapOwnedByWorldPass = false;
        }
    }

    @Inject(method = "orientCamera", at = @At("RETURN"))
    private void purefps$endFreelookOrient(float partialTicks, CallbackInfo ci) {
        if (this.purefps$swappedFreelookAngles && !this.purefps$freelookSwapOwnedByWorldPass) {
            this.purefps$endFreelookAngleSwap();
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
            return;
        }
        if (PureFPSConfig.enabled && MashFlags.rainSplashDisabled) {
            this.purefps$refreshModuleCacheIfNeeded();
            float density = this.purefps$cachedRainDensity;
            if (!Float.isFinite(density) || density <= 0.5F) {
                ci.cancel();
                return;
            }
            if (density < 99.5F) {
                this.purefps$rainSplashAccumulator += density;
                if (this.purefps$rainSplashAccumulator < 100.0F) {
                    ci.cancel();
                    return;
                }
                this.purefps$rainSplashAccumulator -= 100.0F;
            }
        }
    }

    @Inject(method = "onResourceManagerReload", at = @At("RETURN"))
    private void purefps$invalidateLightmapOnResourceReload(IResourceManager resourceManager, CallbackInfo ci) {
        this.purefps$fullbrightLightmapBaked = false;
        this.purefps$lightmapParamsDirty = true;
        this.lightmapUpdateNeeded = true;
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
        this.purefps$endFreelookAngleSwap();
        if (this.mc == null || this.mc.theWorld == null) {
            this.purefps$lastLightmapWorld = null;
            this.purefps$fullbrightLightmapBaked = false;
            this.purefps$lastLightmapLightning = 0;
        }
        boolean fb = PureFPSConfig.enabled && (MashFlags.fullbrightEnabled || PureFPSConfig.fullbright);
        float strength = MashFlags.fullbrightStrength;
        if (fb != this.purefps$lastFullbrightState || Math.abs(strength - this.purefps$lastFullbrightStrength) > 0.5F) {
            this.purefps$lastFullbrightState = fb;
            this.purefps$lastFullbrightStrength = strength;
            this.purefps$fullbrightLightmapBaked = false;
            this.lightmapUpdateNeeded = true;
        }
    }

    @Inject(method = "updateCameraAndRender", at = @At("RETURN"))
    private void purefps$ensureFreelookRestoredAfterFrame(float partialTicks, long nanoTime, CallbackInfo ci) {
        this.purefps$endFreelookAngleSwap();
    }

    @Inject(method = "updateLightmap", at = @At("HEAD"), cancellable = true)
    private void purefps$beginFullbrightLightmap(float partialTicks, CallbackInfo ci) {
        if (!this.lightmapUpdateNeeded) {
            return;
        }
        if (PureFPSConfig.enabled && (MashFlags.fullbrightEnabled || PureFPSConfig.fullbright)
                && this.mc != null && this.mc.gameSettings != null) {
            float strength = MashFlags.fullbrightStrength;
            if (!Float.isFinite(strength)) {
                strength = 100.0F;
            }
            PotionEffect nvEffect = (this.mc.thePlayer != null)
                    ? this.mc.thePlayer.getActivePotionEffect(Potion.nightVision)
                    : null;
            boolean nightVision = nvEffect != null;
            boolean nightVisionFlickering = nvEffect != null && nvEffect.getDuration() <= 200;
            World world = this.mc.theWorld;
            int lightning = (world != null) ? world.getLastLightningBolt() : 0;
            boolean bossTransitioning = Math.abs(this.bossColorModifier - this.bossColorModifierPrev) > 1.0E-4F;

            // En Fullbright maximal (>= 99 %), évite le ré-upload 20 Hz si rien n'a changé
            // (jamais en cache lors d'un éclair, d'un clignotement fin de Night Vision ou d'un reload de pack).
            if (strength >= 99.0F
                    && this.purefps$fullbrightLightmapBaked
                    && !nightVisionFlickering
                    && !bossTransitioning
                    && lightning == 0
                    && this.purefps$lastLightmapLightning == 0
                    && world == this.purefps$lastLightmapWorld
                    && nightVision == this.purefps$lastLightmapNightVision
                    && this.bossColorModifier == this.purefps$lastLightmapBossColor
                    && Math.abs(strength - this.purefps$lastLightmapStrength) <= 0.5F) {
                this.lightmapUpdateNeeded = false;
                ci.cancel();
                return;
            }

            this.purefps$savedGamma = this.mc.gameSettings.gammaSetting;
            // Courbe gamma perceptuelle douce : 20% -> 1.32, 50% -> 3.39, 75% -> 6.84, 100% -> 12.0 (aucune saturation dès 45%)
            float norm = MathHelper.clamp_float(strength * 0.01F, 0.0F, 1.0F);
            float perceptualGamma = 1.0F + 11.0F * (float) Math.pow((double) norm, 2.2D);
            this.mc.gameSettings.gammaSetting = Math.max(this.purefps$savedGamma, perceptualGamma);
            this.purefps$overrodeGamma = true;
            this.purefps$lastLightmapWorld = world;
            this.purefps$lastLightmapStrength = strength;
            this.purefps$lastLightmapNightVision = nightVision;
            this.purefps$lastLightmapBossColor = this.bossColorModifier;
            this.purefps$lastLightmapLightning = lightning;
            this.purefps$fullbrightLightmapBaked = !nightVisionFlickering && !bossTransitioning && lightning == 0;
        } else {
            this.purefps$fullbrightLightmapBaked = false;
            this.purefps$lastLightmapWorld = null;
            this.purefps$lastLightmapLightning = 0;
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
        this.purefps$inCameraSetup = true;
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
        this.purefps$inCameraSetup = false;
        if (dev.purefps.core.FastCameraMatrices.recording) {
            dev.purefps.core.FastCameraMatrices.endCameraSetup();
        }
    }

    @Inject(method = "setupViewBobbing", at = @At("HEAD"), cancellable = true)
    private void purefps$applyMinimalBobbingHead(float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !MashFlags.minimalBobbingEnabled) {
            return;
        }
        if (this.purefps$inCameraSetup || MashFlags.minimalBobbingScale <= 0.001F) {
            ci.cancel();
        }
    }

    @Redirect(
            method = "setupViewBobbing",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;translate(FFF)V")
    )
    private void purefps$scaleViewBobbingTranslate(float x, float y, float z) {
        if (PureFPSConfig.enabled && MashFlags.minimalBobbingEnabled) {
            float sc = MathHelper.clamp_float(MashFlags.minimalBobbingScale, 0.0F, 1.0F);
            GlStateManager.translate(x * sc, y * sc, z * sc);
        } else {
            GlStateManager.translate(x, y, z);
        }
    }

    @Redirect(
            method = "setupViewBobbing",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;rotate(FFFF)V")
    )
    private void purefps$scaleViewBobbingRotate(float angle, float x, float y, float z) {
        if (PureFPSConfig.enabled && MashFlags.minimalBobbingEnabled) {
            float sc = MathHelper.clamp_float(MashFlags.minimalBobbingScale, 0.0F, 1.0F);
            GlStateManager.rotate(angle * sc, x, y, z);
        } else {
            GlStateManager.rotate(angle, x, y, z);
        }
    }

    @Inject(method = "setupFog", at = @At("RETURN"))
    private void purefps$applyFogCustomizer(int startCoords, float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null || this.mc.theWorld == null) {
            return;
        }
        Entity view = this.mc.getRenderViewEntity();
        if (view == null) {
            return;
        }
        if (view instanceof EntityLivingBase && ((EntityLivingBase) view).isPotionActive(Potion.blindness)) {
            return;
        }
        Block viewpointBlock = ActiveRenderInfo.getBlockAtEntityViewpoint(this.mc.theWorld, view, partialTicks);
        Material mat = viewpointBlock != null ? viewpointBlock.getMaterial() : Material.air;
        if (mat == Material.lava) {
            return;
        }
        if (mat == Material.water) {
            if (MashFlags.cleanWaterOverlayEnabled) {
                this.purefps$refreshModuleCacheIfNeeded();
                float clarity = this.purefps$cachedWaterClarity;
                if (Float.isFinite(clarity)) {
                    float keep = 1.0F - MathHelper.clamp_float(clarity, 0.0F, 100.0F) * 0.0085F;
                    GlStateManager.setFogDensity(0.1F * Math.max(0.08F, keep));
                }
            }
            return;
        }
        if (!MashFlags.fogCustomizerEnabled) {
            return;
        }
        if (MashFlags.fogDisable) {
            GlStateManager.disableFog();
            return;
        }
        float scale = MashFlags.fogStartScale;
        if (Float.isFinite(scale) && Math.abs(scale - 1.0F) > 0.01F) {
            float far = this.farPlaneDistance;
            boolean netherFog = this.mc.theWorld.provider != null
                    && this.mc.theWorld.provider.doesXZShowFog((int) view.posX, (int) view.posZ);
            if (netherFog) {
                float baseEnd = Math.min(far, 192.0F) * 0.5F;
                GlStateManager.setFogStart(far * 0.05F * scale);
                GlStateManager.setFogEnd(baseEnd * scale);
            } else if (startCoords == -1) {
                GlStateManager.setFogStart(0.0F);
                GlStateManager.setFogEnd(far * scale);
            } else {
                GlStateManager.setFogStart(far * 0.75F * scale);
                GlStateManager.setFogEnd(far * scale);
            }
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
            effectRenderer.renderLitParticles(entityIn, partialTicks);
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
            effectRenderer.renderParticles(entityIn, partialTicks);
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

    @Redirect(
            method = "renderWorldPass",
            at = @At(value = "NEW", target = "()Lnet/minecraft/client/renderer/culling/Frustum;")
    )
    private Frustum purefps$reuseWorldPassFrustum() {
        if (!PureFPSConfig.enabled) {
            return new Frustum();
        }
        Frustum f = this.purefps$reusableFrustum;
        if (f == null) {
            // ClippingHelperImpl.getInstance() a déjà mis à jour le singleton 3 instructions plus haut ;
            // le Frustum réutilisé pointe sur ce même singleton et setPosition() rafraîchit ses 6 plans.
            f = new Frustum();
            this.purefps$reusableFrustum = f;
        }
        return f;
    }

    @Inject(method = "renderWorldPass", at = @At("RETURN"))
    private void purefps$unbindVaoAfterWorldPass(int pass, float partialTicks, long finishTimeNano, CallbackInfo ci) {
        this.purefps$endFreelookAngleSwap();
        TerrainShaderProgram.endOpaqueTerrainPass();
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

    @Inject(method = "renderWorld(FJ)V", at = @At("HEAD"))
    private void purefps$worldCostHead(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        this.purefps$worldCostStart = FrameCost.start();
    }

    @Inject(method = "renderWorld(FJ)V", at = @At("RETURN"))
    private void purefps$worldCostReturn(float partialTicks, long finishTimeNano, CallbackInfo ci) {
        FrameCost.end(FrameCost.WORLD, this.purefps$worldCostStart);
    }
}
