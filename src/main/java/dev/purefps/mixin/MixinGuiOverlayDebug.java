package dev.purefps.mixin;

import dev.purefps.core.FrameCost;
import dev.purefps.PureFPSMod;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.VulkanBackendHelper;
import dev.purefps.module.MashModules;
import net.minecraft.client.gui.GuiOverlayDebug;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Affiche sur l'écran F3 le profil actif, le batching GPU VAO+EBO, le déchargement des coeurs d'îles,
 * les compteurs temps-réel et le backend graphique (Vulkan Mesa3D Zink vs OpenGL) de MashClient 1.0.0.
 * Batching complet de toutes les lignes F3 via FastFontBatcher et mise en cache 100 ms sans String.format.
 */
@Mixin(GuiOverlayDebug.class)
public class MixinGuiOverlayDebug {

    @Unique
    private final StringBuilder purefps$f3Builder = new StringBuilder(160);
    @Unique
    private String purefps$cachedF3Line = "";
    @Unique
    private long purefps$lastF3BuildMs = 0L;
    @Unique
    private boolean purefps$cachedColored = true;
    @Unique
    private boolean purefps$f3BatchActive = false;

    @Unique
    private void purefps$flushAndRestoreF3Batch() {
        if (!this.purefps$f3BatchActive) {
            return;
        }
        this.purefps$f3BatchActive = false;
        try {
            GlStateManager.enableAlpha();
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            FastFontBatcher.endOuterBatch();
        } finally {
            GlStateManager.disableBlend();
            GlStateManager.enableAlpha();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    @Unique
    private static String purefps$stripColorCodes(String input) {
        if (input == null || input.indexOf('\u00a7') < 0) {
            return input != null ? input : "";
        }
        int len = input.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '\u00a7' && i + 1 < len) {
                i++;
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    @Inject(method = "renderDebugInfo", at = @At("HEAD"))
    private void purefps$beginF3Batch(ScaledResolution scaledResolutionIn, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && !this.purefps$f3BatchActive) {
            FastFontBatcher.beginOuterBatch();
            this.purefps$f3BatchActive = true;
        }
    }

    @Inject(
            method = "renderDebugInfo",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;popMatrix()V")
    )
    private void purefps$endF3BatchBeforeLagometer(ScaledResolution scaledResolutionIn, CallbackInfo ci) {
        this.purefps$flushAndRestoreF3Batch();
    }

    @Inject(method = "renderDebugInfo", at = @At("RETURN"))
    private void purefps$endF3BatchFallback(ScaledResolution scaledResolutionIn, CallbackInfo ci) {
        this.purefps$flushAndRestoreF3Batch();
    }

    @Inject(method = "call", at = @At("RETURN"))
    private void purefps$appendF3Stats(CallbackInfoReturnable<List<String>> cir) {
        if (!PureFPSConfig.showF3Stats) {
            return;
        }
        List<String> lines = cir.getReturnValue();
        if (lines == null) {
            return;
        }
        boolean colored = MashModules.bool("wld_f3_enhancer", "colored", true);
        if (!PureFPSConfig.enabled) {
            String disabled = PureFPSConfig.isEnglish()
                    ? "\u00a7b[MashClient " + PureFPSMod.VERSION + "]\u00a7r Disabled (/mashclient)"
                    : "\u00a7b[MashClient " + PureFPSMod.VERSION + "]\u00a7r Désactivé (/mashclient)";
            lines.add(colored ? disabled : purefps$stripColorCodes(disabled));
        } else {
            long now = System.currentTimeMillis();
            if (now - this.purefps$lastF3BuildMs >= 100L
                    || now < this.purefps$lastF3BuildMs
                    || this.purefps$cachedF3Line.isEmpty()
                    || this.purefps$cachedColored != colored) {
                this.purefps$lastF3BuildMs = now;
                this.purefps$cachedColored = colored;
                StringBuilder sb = this.purefps$f3Builder;
                sb.setLength(0);
                String profileName = PureFPSConfig.activeProfile != null
                        ? PureFPSConfig.activeProfile.getColoredName()
                        : "\u00a7fCUSTOM";
                String backendBadge = VulkanBackendHelper.getF3BackendBadge();
                if (colored) {
                    sb.append("\u00a7b[MashClient ")
                            .append(PureFPSMod.VERSION)
                            .append(" | ")
                            .append(profileName)
                            .append("\u00a7b | ")
                            .append(backendBadge)
                            .append("\u00a7b]\u00a7r ");
                } else {
                    sb.append("[MashClient ")
                            .append(PureFPSMod.VERSION)
                            .append(" | ")
                            .append(purefps$stripColorCodes(profileName))
                            .append(" | ")
                            .append(purefps$stripColorCodes(backendBadge))
                            .append("] ");
                }
                sb.append("MultiDraw: ")
                        .append(PureFPSConfig.chunksBatchedLastFrame)
                        .append("c (")
                        .append(PureFPSConfig.multiDrawsLastFrame)
                        .append("d) | CoreUnload:")
                        .append(PureFPSConfig.unloadedIslandCoresTotal)
                        .append(" | StaticSkip:")
                        .append(PureFPSConfig.throttledStaticUpdatesTotal)
                        .append(" | Culled E:")
                        .append(PureFPSConfig.culledEntitiesLastFrame)
                        .append(" TE:")
                        .append(PureFPSConfig.culledTileEntitiesLastFrame)
                        .append(" P:")
                        .append(PureFPSConfig.culledParticlesLastFrame);
                this.purefps$cachedF3Line = sb.toString();
            }
            lines.add(this.purefps$cachedF3Line);
            String costLine = FrameCost.getLine();
            if (!costLine.isEmpty()) {
                lines.add(colored ? costLine : purefps$stripColorCodes(costLine));
                String worldLine = FrameCost.getWorldLine();
                lines.add(colored ? worldLine : purefps$stripColorCodes(worldLine));
            }
        }
    }

    @Inject(method = "getDebugInfoRight", at = @At("RETURN"))
    private void purefps$appendVulkanRightDebugInfo(CallbackInfoReturnable<List<String>> cir) {
        if (!VulkanBackendHelper.isVulkanActive() && !VulkanBackendHelper.isVulkanFlagSet()) {
            return;
        }
        List<String> rightLines = cir.getReturnValue();
        if (rightLines == null) {
            return;
        }
        String label = VulkanBackendHelper.getF3RightBackendLabel();
        if (label == null || label.isEmpty()) {
            return;
        }
        for (int i = 0; i < rightLines.size(); i++) {
            String line = rightLines.get(i);
            if (line != null && line.startsWith("Display: ")) {
                int insertIdx = Math.min(rightLines.size(), i + 3);
                rightLines.add(insertIdx, label);
                return;
            }
        }
        rightLines.add(label);
    }
}
