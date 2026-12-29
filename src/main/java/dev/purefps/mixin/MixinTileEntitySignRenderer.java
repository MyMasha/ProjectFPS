package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.TileEntityBatcher;
import dev.purefps.module.MashFlags;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.model.ModelSign;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.tileentity.TileEntitySignRenderer;
import net.minecraft.client.renderer.tileentity.TileEntitySpecialRenderer;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntitySign;
import net.minecraft.util.IChatComponent;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Optimisation majeure des Panneaux (TileEntitySignRenderer) sans @Overwrite :
 * 1. Cache les 4 lignes formatées directement sur le TileEntitySign (zéro GuiUtilRenderComponents.splitText par frame).
 * 2. Ignore les lignes vides sans appeler FontRenderer.drawString (dans les shops/lobbies, 50%+ des lignes sont vides !).
 * 3. Au-delà de 24 blocs (FPS) ou 32 blocs (Équilibré), conserve le panneau en bois Vanilla mais coupe le rendu des 4 chaînes
 *    de caractères (qui font alors moins de 0.8 pixel de haut et saturaient le CPU/GPU en draw calls).
 */
@Mixin(TileEntitySignRenderer.class)
public abstract class MixinTileEntitySignRenderer extends TileEntitySpecialRenderer<TileEntitySign> {

    @Redirect(
            method = "renderTileEntityAt(Lnet/minecraft/tileentity/TileEntitySign;DDDFI)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/ModelSign;renderSign()V")
    )
    private void purefps$batchSignModel(ModelSign model) {
        if (model == null) {
            return;
        }
        if (PureFPSConfig.enabled && EntityModelBatcher.isSupported()) {
            EntityModelBatcher.beginBatch();
            try {
                model.renderSign();
            } finally {
                EntityModelBatcher.endBatch();
            }
            return;
        }
        model.renderSign();
    }

    @Inject(
            method = "renderTileEntityAt(Lnet/minecraft/tileentity/TileEntitySign;DDDFI)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/tileentity/TileEntitySignRenderer;getFontRenderer()Lnet/minecraft/client/gui/FontRenderer;"
            ),
            cancellable = true
    )
    private void purefps$renderCachedSignText(
            TileEntitySign te,
            double x,
            double y,
            double z,
            float partialTicks,
            int destroyStage,
            CallbackInfo ci
    ) {
        if (destroyStage >= 0 || !PureFPSConfig.enabled || !(te instanceof MixinBridges.SignTextCacheAccess)) {
            return;
        }

        boolean skipDistantText = false;
        if (MashFlags.signTextLimitEnabled && te.lineBeingEdited < 0) {
            double distSq = x * x + y * y + z * z;
            double textMaxSq = MashFlags.signTextMaxDistSq;
            if (textMaxSq > 0.0D && distSq > textMaxSq) {
                skipDistantText = true;
            }
        }

        try {
            if (!skipDistantText) {
                if (TileEntityBatcher.isActive()
                        && destroyStage < 0
                        && te.lineBeingEdited < 0
                        && PureFPSConfig.fastFontRenderer
                        && te.signText != null
                        && te.signText.length == 4
                        && TileEntityBatcher.canDeferSign()) {
                    boolean standing = (te.getBlockType() == Blocks.standing_sign);
                    int blockMeta = te.getBlockMetadata();
                    TileEntityBatcher.deferSignText(te, x, y, z, blockMeta, standing, TileEntityBatcher.getCurrentLight());
                } else {
                    FontRenderer fontRenderer = this.getFontRenderer();
                    if (fontRenderer != null) {
                        FastFontBatcher.flushIfPending();
                        float signScale = 0.6666667F;
                        float textScale = 0.015625F * signScale;
                        GlStateManager.translate(0.0F, 0.5F * signScale, 0.07F * signScale);
                        GlStateManager.scale(textScale, -textScale, textScale);
                        GL11.glNormal3f(0.0F, 0.0F, -1.0F * textScale);
                        GlStateManager.depthMask(false);

                        boolean batchedSign = PureFPSConfig.fastFontRenderer;
                        boolean outerStarted = false;
                        try {
                            if (batchedSign) {
                                FastFontBatcher.beginOuterBatch();
                                outerStarted = true;
                            }
                            MixinBridges.SignTextCacheAccess cache = (MixinBridges.SignTextCacheAccess) te;
                            if (te.signText != null) {
                                int lineCount = te.signText.length;
                                int baseY = -lineCount * 5;
                                for (int k = 0; k < lineCount; ++k) {
                                    IChatComponent comp = te.signText[k];
                                    if (comp == null) {
                                        continue;
                                    }
                                    String line = cache.purefps$getCachedLine(k, comp, fontRenderer);
                                    if (line == null) {
                                        line = "";
                                    }
                                    if (k == te.lineBeingEdited) {
                                        String edited = "> " + line + " <";
                                        fontRenderer.drawString(edited, -fontRenderer.getStringWidth(edited) / 2, k * 10 + baseY, 0);
                                    } else if (!line.isEmpty()) {
                                        int halfW = (k < 4) ? cache.purefps$getCachedHalfWidth(k) : (fontRenderer.getStringWidth(line) / 2);
                                        fontRenderer.drawString(line, -halfW, k * 10 + baseY, 0);
                                    }
                                }
                            }
                        } finally {
                            if (outerStarted) {
                                FastFontBatcher.endOuterBatch();
                            }
                            FastFontBatcher.flushIfPending();
                            GlStateCache.unbindVertexArray();
                            GlStateManager.depthMask(true);
                        }
                    }
                }
            }
        } finally {
            FastFontBatcher.flushIfPending();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
        ci.cancel();
    }
}
