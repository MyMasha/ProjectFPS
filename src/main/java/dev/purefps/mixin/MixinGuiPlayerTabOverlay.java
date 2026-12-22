package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiPlayerTabOverlay;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.Scoreboard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Module Tab List Pro (vis_tab_list) + Batching complet de la Tablist :
 * 1. Enveloppe renderPlayerlist dans FastFontBatcher.beginOuterBatch()/endOuterBatch() (1 seul draw call texte pour 80 joueurs).
 * 2. LUT statique PING_STR_LUT[0..999] (0 allocation String.valueOf) et transformation CPU dans drawPing
 *    (zéro pushMatrix/translate/scale/popMatrix par joueur, garde le batch ouvert).
 */
@Mixin(GuiPlayerTabOverlay.class)
public class MixinGuiPlayerTabOverlay {

    @Shadow
    @Final
    private Minecraft mc;

    @Unique
    private static final String[] PUREFPS_PING_LUT = purefps$buildPingLut();

    @Unique
    private boolean purefps$tabBatchActive = false;

    @Unique
    private static String[] purefps$buildPingLut() {
        String[] lut = new String[1000];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = Integer.toString(i);
        }
        return lut;
    }

    @Inject(method = "renderPlayerlist", at = @At("HEAD"))
    private void purefps$beginTabTextBatch(int width, Scoreboard scoreboardIn, ScoreObjective scoreObjectiveIn, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && !this.purefps$tabBatchActive) {
            FastFontBatcher.beginOuterBatch();
            this.purefps$tabBatchActive = true;
        }
    }

    @Inject(method = "renderPlayerlist", at = @At("RETURN"))
    private void purefps$endTabTextBatch(int width, Scoreboard scoreboardIn, ScoreObjective scoreObjectiveIn, CallbackInfo ci) {
        if (this.purefps$tabBatchActive) {
            this.purefps$tabBatchActive = false;
            GlStateManager.enableBlend();
            GlStateManager.enableTexture2D();
            FastFontBatcher.endOuterBatch();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    @Inject(method = "drawPing", at = @At("HEAD"), cancellable = true)
    private void purefps$drawNumericTabPing(int width, int x, int y, NetworkPlayerInfo info, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !MashFlags.tabPingNumbers || info == null || this.mc == null || this.mc.fontRendererObj == null) {
            return;
        }
        int ping = info.getResponseTime();
        java.util.UUID playerUuid = this.mc.thePlayer != null ? this.mc.thePlayer.getUniqueID() : null;
        if (ping <= 1 && playerUuid != null
                && info.getGameProfile() != null
                && playerUuid.equals(info.getGameProfile().getId())) {
            ping = dev.purefps.core.RealPingEstimator.resolveEffectivePing(this.mc, ping);
        }
        if (ping <= 0) {
            return;
        }
        int goodMs = Math.max(15, Math.min(5000, MashFlags.tabPingGoodMs));
        int redMs = Math.max(goodMs + 30, Math.min(10000, MashFlags.tabPingRedMs));
        int midMs = goodMs + (redMs - goodMs) / 2;
        int color;
        if (ping < goodMs) {
            color = 0x34D399; // Émeraude
        } else if (ping < midMs) {
            color = 0xF5B85C; // Or
        } else if (ping < redMs) {
            color = 0xFB923C; // Orange
        } else {
            color = 0xF87171; // Corail
        }

        String txt = ping > 999 ? "999" : PUREFPS_PING_LUT[ping];
        float scale = 0.72F;
        int rightEdge = x + width - 1;
        int textW = Math.round(this.mc.fontRendererObj.getStringWidth(txt) * scale);

        if (PureFPSConfig.fastFontRenderer && this.purefps$tabBatchActive) {
            FastFontBatcher.setCpuTransform((float) (rightEdge - textW), y + 1.5F, 100.0F, scale);
            try {
                this.mc.fontRendererObj.drawStringWithShadow(txt, 0.0F, 0.0F, color);
            } finally {
                FastFontBatcher.clearCpuTransform();
            }
        } else {
            GlStateManager.pushMatrix();
            try {
                GlStateManager.translate(rightEdge - textW, y + 1.5F, 100.0F);
                GlStateManager.scale(scale, scale, 1.0F);
                this.mc.fontRendererObj.drawStringWithShadow(txt, 0.0F, 0.0F, color);
            } finally {
                GlStateManager.popMatrix();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            }
        }
        ci.cancel();
    }
}
