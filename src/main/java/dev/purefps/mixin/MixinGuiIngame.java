package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastScoreboardRenderer;
import dev.purefps.core.HudCache;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.border.WorldBorder;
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
 * 1. Masque le réticule inversé Vanilla lorsque le Curseur Personnalisé MashClient est activé (hors F1/F3/HUD OFF).
 * 2. Économise une passe plein-écran alpha-blendée (vignette.png) à chaque frame tout en gardant l'alerte WorldBorder.
 * 3. Fusionne les 17 draw calls OpenGL du Scoreboard Hypixel en un seul lot de 2 quads avec support Masquer/Sans-Chiffres/OffsetY.
 * 4. Met à l'échelle les titres/sous-titres serveur (vis_titles_scale) et contrôle l'opacité du masque citrouille.
 */
@Mixin(GuiIngame.class)
public abstract class MixinGuiIngame {

    @Shadow
    @Final
    protected static ResourceLocation pumpkinBlurTexPath;

    @Shadow
    @Final
    protected Minecraft mc;

    @Shadow
    public abstract FontRenderer getFontRenderer();

    // Cache local 20 Hz des réglages MashModules lus sur les passes HUD (zéro HashMap lookup par frame)
    @Unique
    private long purefps$lastModCacheNs = 0L;
    @Unique
    private boolean purefps$cachedKeepBorderWarn = true;
    @Unique
    private boolean purefps$cachedCleanPumpkinOn = false;
    @Unique
    private float purefps$cachedCleanPumpkinOpacity = 0.0F;

    @Unique
    private void purefps$refreshModuleCacheIfNeeded() {
        long now = System.nanoTime();
        long prev = this.purefps$lastModCacheNs;
        if (prev != 0L && (now - prev) < 50_000_000L && now >= prev) {
            return;
        }
        this.purefps$lastModCacheNs = now;
        this.purefps$cachedKeepBorderWarn = MashModules.bool("vis_vignette_ctrl", "keep_border_warn", true);
        boolean pumpkinOn = MashModules.isOn("pvp_clean_pumpkin");
        this.purefps$cachedCleanPumpkinOn = pumpkinOn;
        if (pumpkinOn) {
            this.purefps$cachedCleanPumpkinOpacity = MashModules.num("pvp_clean_pumpkin", "opacity", 0.0F);
        }
    }

    @Inject(method = "showCrosshair", at = @At("HEAD"), cancellable = true)
    private void purefps$hideVanillaCrosshairWhenCustomActive(CallbackInfoReturnable<Boolean> cir) {
        if (!PureFPSConfig.enabled || !MashFlags.customCrosshair) {
            return;
        }
        if (this.mc != null && this.mc.gameSettings != null) {
            boolean showDebug = this.mc.gameSettings.showDebugInfo;
            boolean hideGui = this.mc.gameSettings.hideGUI;
            if (!hideGui && PureFPSConfig.hudEnabled && (!showDebug || !MashFlags.crosshairF3Axes)) {
                cir.setReturnValue(false);
            }
        }
    }

    @Inject(method = "renderVignette", at = @At("HEAD"), cancellable = true)
    private void purefps$skipVignettePass(float lightLevel, ScaledResolution scaledRes, CallbackInfo ci) {
        if (HudCache.capturing) {
            // La vignette multiplicative s'applique sur le monde dans HudCache.present(), jamais dans le FBO HUD.
            GlStateManager.depthMask(true);
            GlStateManager.enableDepth();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            ci.cancel();
            return;
        }
        if (!PureFPSConfig.enabled || !PureFPSConfig.disableVignette) {
            return;
        }
        this.purefps$refreshModuleCacheIfNeeded();
        if (this.purefps$cachedKeepBorderWarn
                && this.mc != null && this.mc.theWorld != null && this.mc.thePlayer != null) {
            WorldBorder border = this.mc.theWorld.getWorldBorder();
            if (border != null) {
                double dist = border.getClosestDistance(this.mc.thePlayer);
                double warnDist = Math.max(border.getWarningDistance(), 5.0D);
                if (dist < warnDist) {
                    return;
                }
            }
        }
        GlStateManager.depthMask(true);
        GlStateManager.enableDepth();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        ci.cancel();
    }

    @Inject(method = "renderScoreboard", at = @At("HEAD"), cancellable = true)
    private void purefps$fastBatchedScoreboard(ScoreObjective objective, ScaledResolution scaledRes, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        if (MashFlags.scoreboardHidden) {
            ci.cancel();
            return;
        }
        boolean needFastScoreboard = PureFPSConfig.fastScoreboard
                || MashFlags.scoreboardHideNumbers
                || MashFlags.scoreboardOffsetY != 0;
        if (needFastScoreboard && objective != null && scaledRes != null) {
            FontRenderer font = this.getFontRenderer();
            if (font != null) {
                FastScoreboardRenderer.render(objective, scaledRes, font);
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                ci.cancel();
            }
        }
    }

    @Redirect(
            method = "renderGameOverlay",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;scale(FFF)V")
    )
    private void purefps$scaleOverlayTitles(float x, float y, float z) {
        if (PureFPSConfig.enabled && MashFlags.titlesScaleEnabled) {
            float factor = MashFlags.titlesScaleFactor;
            if (Float.isFinite(factor) && factor > 0.05F) {
                GlStateManager.scale(x * factor, y * factor, z * factor);
                return;
            }
        }
        GlStateManager.scale(x, y, z);
    }

    @Inject(method = "renderPumpkinOverlay", at = @At("HEAD"), cancellable = true)
    private void purefps$cleanPumpkinOverlay(ScaledResolution scaledRes, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        this.purefps$refreshModuleCacheIfNeeded();
        if (!this.purefps$cachedCleanPumpkinOn) {
            return;
        }
        float opacityPct = this.purefps$cachedCleanPumpkinOpacity;
        if (opacityPct <= 1.0F) {
            ci.cancel();
            return;
        }
        if (opacityPct < 99.5F && scaledRes != null && this.mc != null && this.mc.getTextureManager() != null) {
            float alpha = Math.max(0.0F, Math.min(1.0F, opacityPct * 0.01F));
            GlStateManager.disableDepth();
            GlStateManager.depthMask(false);
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            GlStateManager.color(1.0F, 1.0F, 1.0F, alpha);
            GlStateManager.disableAlpha();
            this.mc.getTextureManager().bindTexture(pumpkinBlurTexPath);
            Tessellator tessellator = Tessellator.getInstance();
            WorldRenderer wr = tessellator.getWorldRenderer();
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            wr.pos(0.0D, (double) scaledRes.getScaledHeight(), -90.0D).tex(0.0D, 1.0D).endVertex();
            wr.pos((double) scaledRes.getScaledWidth(), (double) scaledRes.getScaledHeight(), -90.0D).tex(1.0D, 1.0D).endVertex();
            wr.pos((double) scaledRes.getScaledWidth(), 0.0D, -90.0D).tex(1.0D, 0.0D).endVertex();
            wr.pos(0.0D, 0.0D, -90.0D).tex(0.0D, 0.0D).endVertex();
            tessellator.draw();
            GlStateManager.depthMask(true);
            GlStateManager.enableDepth();
            GlStateManager.enableAlpha();
            GlStateManager.disableBlend();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            ci.cancel();
        }
    }
}
