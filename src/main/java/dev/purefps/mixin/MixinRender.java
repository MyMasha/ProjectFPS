package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityShadowBatcher;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.MixinBridges;
import dev.purefps.module.MashFlags;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import net.minecraft.util.AxisAlignedBB;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * 1. Supprime l'allocation new AxisAlignedBB(posX-2..posX+2) sur les entités marqueurs.
 * 2. Rendu 1-passe ultra-rapide des hologrammes / pseudos (renderLivingLabel) divisant par 2 le coût texte des lobbies Hypixel.
 */
@Mixin(Render.class)
public abstract class MixinRender<T extends Entity> {

    @Shadow
    @Final
    protected RenderManager renderManager;

    @Shadow
    protected float shadowSize;

    @Unique
    private long purefps$profShadowStart = 0L;

    @Unique
    private long purefps$profLabelStart = 0L;

    @Unique
    private boolean purefps$profLabelEntered = false;

    @Shadow
    protected abstract void renderName(T entity, double x, double y, double z);

    @Shadow
    protected abstract void renderLivingLabel(T entityIn, String str, double x, double y, double z, int maxDistance);

    @Shadow
    public abstract FontRenderer getFontRendererFromRenderManager();

    /**
     * @author PureClient
     * @reason Test Frustum direct sans allouer new AxisAlignedBB sur les entités de taille 0
     *         et lève la limite Vanilla 64 blocs pour les nametags quand !nametagDistanceCulling.
     */
    @Overwrite
    public boolean shouldRender(T livingEntity, ICamera camera, double camX, double camY, double camZ) {
        if (livingEntity == null || camera == null) {
            return false;
        }
        if (!livingEntity.isInRangeToRender3d(camX, camY, camZ)
                && !FastNametagRenderer.isWithinExtendedNametagRange(livingEntity, camX, camY, camZ)) {
            return false;
        }
        if (livingEntity.ignoreFrustumCheck) {
            return true;
        }
        AxisAlignedBB bb = livingEntity.getEntityBoundingBox();
        if (bb == null || bb.hasNaN() || bb.getAverageEdgeLength() == 0.0D) {
            if (PureFPSConfig.enabled && camera instanceof MixinBridges.FastFrustumAccess) {
                return ((MixinBridges.FastFrustumAccess) camera).purefps$isSphereOrBoxInFrustum(
                        livingEntity.posX - 2.0D, livingEntity.posY - 2.0D, livingEntity.posZ - 2.0D,
                        livingEntity.posX + 2.0D, livingEntity.posY + 2.0D, livingEntity.posZ + 2.0D
                );
            }
            bb = new AxisAlignedBB(
                    livingEntity.posX - 2.0D, livingEntity.posY - 2.0D, livingEntity.posZ - 2.0D,
                    livingEntity.posX + 2.0D, livingEntity.posY + 2.0D, livingEntity.posZ + 2.0D
            );
        }
        return camera.isBoundingBoxInFrustum(bb);
    }

    /**
     * @author PureClient
     * @reason Culling de distance des pseudos/hologrammes zéro-allocation avant la création des événements Forge
     */
    @Overwrite
    public void doRender(T entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (entity == null) {
            return;
        }
        if (PureFPSConfig.enabled) {
            double distSq = x * x + y * y + z * z;
            if (PureFPSConfig.nametagDistanceCulling) {
                double maxDist = PureFPSConfig.maxNametagDistance;
                if (distSq > maxDist * maxDist) {
                    return;
                }
            }
            if (FastNametagRenderer.isLobbyNpcTagCulled(entity, distSq)) {
                return;
            }
        }
        this.renderName(entity, x, y, z);
    }

    /**
     * @author PureFPS
     * @reason Lève la limite Vanilla 64 blocs quand nametagDistanceCulling est désactivé (100 % visibles en RD=16)
     */
    @Overwrite
    protected void renderOffsetLivingLabel(
            T entityIn, double x, double y, double z, String str, float p_177069_9_, double p_177069_10_
    ) {
        this.renderLivingLabel(entityIn, str, x, y, z, FastNametagRenderer.resolveEffectiveNametagRange(64, false));
    }

    @Inject(method = "renderShadow", at = @At("HEAD"), cancellable = true)
    private void purefps$cullDistantShadow(
            Entity entityIn,
            double x,
            double y,
            double z,
            float shadowAlpha,
            float partialTicks,
            CallbackInfo ci
    ) {
        long profT0 = LiveFrameProfiler.ENABLED ? System.nanoTime() : 0L;
        if (!PureFPSConfig.enabled || entityIn == null || this.renderManager == null) {
            if (LiveFrameProfiler.ENABLED) {
                this.purefps$profShadowStart = profT0;
            }
            return;
        }
        double dx = entityIn.posX - this.renderManager.viewerPosX;
        double dy = entityIn.posY - this.renderManager.viewerPosY;
        double dz = entityIn.posZ - this.renderManager.viewerPosZ;
        if ((dx * dx + dy * dy + dz * dz) > 576.0D) {
            if (LiveFrameProfiler.ENABLED) {
                LiveFrameProfiler.addShadowsCpuNs(System.nanoTime() - profT0);
            }
            ci.cancel();
            return;
        }
        if (EntityShadowBatcher.isBatching() && this.shadowSize > 0.0F) {
            if (EntityShadowBatcher.submitShadow(
                    (Render<?>) (Object) this,
                    entityIn,
                    x,
                    y,
                    z,
                    shadowAlpha,
                    partialTicks,
                    this.shadowSize
            )) {
                if (LiveFrameProfiler.ENABLED) {
                    LiveFrameProfiler.addShadowsCpuNs(System.nanoTime() - profT0);
                }
                ci.cancel();
                return;
            }
        }
        if (LiveFrameProfiler.ENABLED) {
            this.purefps$profShadowStart = profT0;
        }
    }

    @Inject(method = "renderShadow", at = @At("RETURN"))
    private void purefps$profRenderShadowReturn(
            Entity entityIn,
            double x,
            double y,
            double z,
            float shadowAlpha,
            float partialTicks,
            CallbackInfo ci
    ) {
        if (LiveFrameProfiler.ENABLED) {
            long start = this.purefps$profShadowStart;
            if (start != 0L) {
                this.purefps$profShadowStart = 0L;
                LiveFrameProfiler.addShadowsCpuNs(System.nanoTime() - start);
            }
        }
    }

    @Inject(method = "renderLivingLabel", at = @At("HEAD"), cancellable = true)
    private void purefps$fastSinglePassLabel(
            T entityIn,
            String str,
            double x,
            double y,
            double z,
            int maxDistance,
            CallbackInfo ci
    ) {
        long profT0 = LiveFrameProfiler.ENABLED ? LiveFrameProfiler.enterNametagCpu() : 0L;
        if (FastNametagRenderer.isLobbyNpcTagCulled(entityIn, x * x + y * y + z * z)) {
            if (LiveFrameProfiler.ENABLED) {
                LiveFrameProfiler.exitNametagCpu(profT0);
            }
            ci.cancel();
            return;
        }
        if (PureFPSConfig.enabled && (PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)) {
            try {
                FastNametagRenderer.renderSinglePassLabel(
                        entityIn,
                        str,
                        x,
                        y,
                        z,
                        maxDistance,
                        this.renderManager,
                        this.getFontRendererFromRenderManager()
                );
            } finally {
                if (LiveFrameProfiler.ENABLED) {
                    LiveFrameProfiler.exitNametagCpu(profT0);
                }
            }
            ci.cancel();
            return;
        }
        if (LiveFrameProfiler.ENABLED) {
            this.purefps$profLabelEntered = true;
            this.purefps$profLabelStart = profT0;
        }
    }

    @Inject(
            method = "renderLivingLabel",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;pushMatrix()V")
    )
    private void purefps$flushBeforeVanillaLabelMatrix(
            T entityIn, String str, double x, double y, double z, int maxDistance, CallbackInfo ci
    ) {
        FastFontBatcher.flushIfPending();
    }

    @Inject(
            method = "renderLivingLabel",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;enableDepth()V")
    )
    private void purefps$flushBetweenVanillaLabelPasses(
            T entityIn, String str, double x, double y, double z, int maxDistance, CallbackInfo ci
    ) {
        FastFontBatcher.flushIfPending();
    }

    @Redirect(
            method = "renderLivingLabel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/FontRenderer;drawString(Ljava/lang/String;III)I",
                    ordinal = 1
            )
    )
    private int purefps$vanillaLabelForegroundText(FontRenderer fr, String text, int x, int y, int color) {
        if (PureFPSConfig.enabled && MashFlags.nametagTextShadow) {
            GlStateManager.depthMask(false);
            try {
                int res = fr.drawStringWithShadow(text, (float) x, (float) y, color);
                FastFontBatcher.flushIfPending();
                return res;
            } finally {
                GlStateManager.depthMask(true);
            }
        }
        return fr.drawString(text, x, y, color);
    }

    @Inject(
            method = "renderLivingLabel",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;enableLighting()V")
    )
    private void purefps$flushBeforeVanillaLabelPopMatrix(
            T entityIn, String str, double x, double y, double z, int maxDistance, CallbackInfo ci
    ) {
        FastFontBatcher.flushIfPending();
        GlStateCache.unbindVertexArray();
    }

    @Inject(method = "renderLivingLabel", at = @At("RETURN"))
    private void purefps$profRenderLivingLabelReturn(
            T entityIn,
            String str,
            double x,
            double y,
            double z,
            int maxDistance,
            CallbackInfo ci
    ) {
        if (LiveFrameProfiler.ENABLED && this.purefps$profLabelEntered) {
            this.purefps$profLabelEntered = false;
            long start = this.purefps$profLabelStart;
            this.purefps$profLabelStart = 0L;
            LiveFrameProfiler.exitNametagCpu(start);
        }
    }
}
