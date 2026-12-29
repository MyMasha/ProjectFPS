package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.particle.EffectRenderer;
import net.minecraft.client.particle.EntityDiggingFX;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.particle.EntityFirework;
import net.minecraft.client.particle.EntityHugeExplodeFX;
import net.minecraft.client.particle.EntityLargeExplodeFX;
import net.minecraft.client.renderer.ActiveRenderInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.crash.CrashReport;
import net.minecraft.entity.Entity;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.ReportedException;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

/**
 * Optimisations de EffectRenderer sans @Overwrite :
 * 1. Sortie immédiate de renderParticles et renderLitParticles quand les couches sont vides :
 *    zéro changement d'état OpenGL (blend/alpha/depthMask) et zéro sin/cos inutiles.
 * 2. Liaison de texture et Tessellator.draw() paresseux : si toutes les particules d'une couche sont
 *    hors du frustum caméra, zéro appel OpenGL n'est émis pour cette couche.
 * 3. Insertion circulaire O(1) sur addEffect, compaction O(N) en place sur updateEffectAlphaLayer,
 *    et grille 2x2x2 sur addBlockDestroyEffects.
 */
@Mixin(EffectRenderer.class)
public abstract class MixinEffectRenderer {

    @Shadow
    @Final
    private static ResourceLocation particleTextures;

    @Shadow
    protected World worldObj;

    @Shadow
    private List<EntityFX>[][] fxLayers;

    @Shadow
    private TextureManager renderer;

    @Shadow
    private void tickParticle(EntityFX p_178923_1_) {
    }

    @Shadow
    public abstract void addEffect(EntityFX effect);

    @Unique
    private static final EntityDiggingFX.Factory PUREFPS_DIGGING_FACTORY = new EntityDiggingFX.Factory();

    @Unique
    private final int[][] purefps$ringCursors = new int[4][2];

    @Unique
    private boolean purefps$compacting = false;

    @Unique
    private final List<EntityFX> purefps$pendingAdds = new ArrayList<EntityFX>();

    @Unique
    private int purefps$fireworkDecimator = 0;

    @Inject(method = "spawnEffectParticle", at = @At("HEAD"), cancellable = true)
    private void purefps$filterSprintParticles(
            int particleId,
            double xCoord,
            double yCoord,
            double zCoord,
            double xSpeed,
            double ySpeed,
            double zSpeed,
            int[] parameters,
            CallbackInfoReturnable<EntityFX> cir
    ) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        // Entity.createRunningParticles() émet toujours BLOCK_CRACK avec ySpeed == 1.5D
        if (MashFlags.sprintParticlesDisabled
                && particleId == EnumParticleTypes.BLOCK_CRACK.getParticleID()
                && Math.abs(ySpeed - 1.5D) < 1.0e-4D) {
            cir.setReturnValue(null);
        }
    }

    @Inject(method = "clearEffects", at = @At("HEAD"))
    private void purefps$resetRingStateOnClear(World worldIn, CallbackInfo ci) {
        for (int l = 0; l < this.purefps$ringCursors.length; l++) {
            this.purefps$ringCursors[l][0] = 0;
            this.purefps$ringCursors[l][1] = 0;
        }
        this.purefps$pendingAdds.clear();
        this.purefps$compacting = false;
    }

    @Inject(method = "addEffect", at = @At("HEAD"), cancellable = true)
    private void purefps$ringAddEffect(EntityFX effect, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        ci.cancel();
        if (effect == null || this.fxLayers == null) {
            return;
        }
        if (MashFlags.fireworksReduced
                && (effect instanceof EntityFirework.SparkFX || effect instanceof EntityFirework.OverlayFX)) {
            if ((++this.purefps$fireworkDecimator % 3) != 0) {
                return;
            }
        }
        // Diffère tout ajout réentrant depuis tickParticle (ex: EntityFirework.StarterFX) pour ne jamais
        // écraser des particules vivantes ni corrompre la compaction en place.
        if (this.purefps$compacting) {
            int maxPending = Math.max(256, PureFPSConfig.maxParticlesPerLayer * 2);
            if (this.purefps$pendingAdds.size() < maxPending) {
                this.purefps$pendingAdds.add(effect);
            }
            return;
        }
        this.purefps$insertIntoLayer(effect);
    }

    @Unique
    private void purefps$insertIntoLayer(EntityFX effect) {
        int layer = effect.getFXLayer();
        int alphaIdx = effect.getAlpha() != 1.0F ? 0 : 1;
        if (layer < 0 || layer >= this.fxLayers.length || layer >= this.purefps$ringCursors.length
                || this.fxLayers[layer] == null || alphaIdx >= this.fxLayers[layer].length) {
            return;
        }
        List<EntityFX> list = this.fxLayers[layer][alphaIdx];
        int cap = PureFPSConfig.maxParticlesPerLayer;
        if (list == null || cap <= 0) {
            return;
        }
        int size = list.size();
        if (size >= cap) {
            int cursor = this.purefps$ringCursors[layer][alphaIdx];
            if (cursor < 0 || cursor >= size) {
                cursor = 0;
            }
            list.set(cursor, effect);
            this.purefps$ringCursors[layer][alphaIdx] = (cursor + 1 >= size) ? 0 : (cursor + 1);
            return;
        }
        list.add(effect);
    }

    @Inject(method = "updateEffectAlphaLayer", at = @At("HEAD"), cancellable = true)
    private void purefps$inPlaceCompactLayer(List<EntityFX> list, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        ci.cancel();
        if (list == null) {
            return;
        }
        int size = list.size();
        if (size == 0) {
            return;
        }

        // Localise le curseur circulaire associé à cette liste pour le recaler exactement lors du compactage
        int matchedLayer = -1;
        int matchedAlpha = -1;
        int oldCursor = 0;
        if (this.fxLayers != null) {
            int maxL = Math.min(this.fxLayers.length, this.purefps$ringCursors.length);
            for (int l = 0; l < maxL && matchedLayer < 0; l++) {
                List<EntityFX>[] sub = this.fxLayers[l];
                if (sub == null) {
                    continue;
                }
                int maxA = Math.min(sub.length, 2);
                for (int a = 0; a < maxA; a++) {
                    if (sub[a] == list) {
                        matchedLayer = l;
                        matchedAlpha = a;
                        oldCursor = this.purefps$ringCursors[l][a];
                        if (oldCursor < 0 || oldCursor >= size) {
                            oldCursor = 0;
                        }
                        break;
                    }
                }
            }
        }

        int write = 0;
        int nextCursor = oldCursor;
        boolean prevCompacting = this.purefps$compacting;
        this.purefps$compacting = true;
        try {
            for (int i = 0; i < size; i++) {
                EntityFX fx = list.get(i);
                if (fx != null) {
                    this.tickParticle(fx);
                    if (!fx.isDead) {
                        if (write != i) {
                            list.set(write, fx);
                        }
                        write++;
                    } else if (i < oldCursor) {
                        nextCursor--;
                    }
                } else if (i < oldCursor) {
                    nextCursor--;
                }
            }
            int finalSize = list.size();
            if (finalSize > size) {
                for (int i = size; i < finalSize; i++) {
                    EntityFX spawned = list.get(i);
                    if (spawned != null && !spawned.isDead) {
                        if (write != i) {
                            list.set(write, spawned);
                        }
                        write++;
                    }
                }
            }
            // Troncature O(dead) depuis la fin (0 décalage mémoire dans ArrayList)
            for (int i = list.size() - 1; i >= write; i--) {
                list.remove(i);
            }
            if (matchedLayer >= 0) {
                if (write <= 0 || nextCursor < 0 || nextCursor >= write) {
                    nextCursor = 0;
                }
                this.purefps$ringCursors[matchedLayer][matchedAlpha] = nextCursor;
            }
        } finally {
            this.purefps$compacting = prevCompacting;
            if (!prevCompacting && !this.purefps$pendingAdds.isEmpty()) {
                for (int i = 0; i < this.purefps$pendingAdds.size(); i++) {
                    EntityFX pending = this.purefps$pendingAdds.get(i);
                    if (pending != null && !pending.isDead) {
                        this.purefps$insertIntoLayer(pending);
                    }
                }
                this.purefps$pendingAdds.clear();
            }
        }
    }

    @Inject(method = "renderParticles", at = @At("HEAD"), cancellable = true)
    private void purefps$lazyRenderParticles(Entity entityIn, float partialTicks, CallbackInfo ci) {
        if (!PureFPSConfig.enabled) {
            return;
        }
        ci.cancel();
        if (entityIn == null || this.fxLayers == null || this.renderer == null) {
            return;
        }

        int layerLimit = Math.min(3, this.fxLayers.length);
        boolean anyParticles = false;
        for (int i = 0; i < layerLimit && !anyParticles; i++) {
            List<EntityFX>[] sub = this.fxLayers[i];
            if (sub != null && sub.length >= 2) {
                if ((sub[0] != null && !sub[0].isEmpty()) || (sub[1] != null && !sub[1].isEmpty())) {
                    anyParticles = true;
                }
            }
        }
        if (!anyParticles) {
            return;
        }

        float rotX = ActiveRenderInfo.getRotationX();
        float rotZ = ActiveRenderInfo.getRotationZ();
        float rotYZ = ActiveRenderInfo.getRotationYZ();
        float rotXY = ActiveRenderInfo.getRotationXY();
        float rotXZ = ActiveRenderInfo.getRotationXZ();
        EntityFX.interpPosX = entityIn.lastTickPosX + (entityIn.posX - entityIn.lastTickPosX) * (double) partialTicks;
        EntityFX.interpPosY = entityIn.lastTickPosY + (entityIn.posY - entityIn.lastTickPosY) * (double) partialTicks;
        EntityFX.interpPosZ = entityIn.lastTickPosZ + (entityIn.posZ - entityIn.lastTickPosZ) * (double) partialTicks;

        boolean cullFrustum = PureFPSConfig.particleFrustumCulling;
        boolean glStateOpened = false;

        try {
            for (int layer = 0; layer < layerLimit; ++layer) {
                List<EntityFX>[] sub = this.fxLayers[layer];
                if (sub == null || sub.length < 2) {
                    continue;
                }
                for (int alphaIdx = 0; alphaIdx < 2; ++alphaIdx) {
                    List<EntityFX> list = sub[alphaIdx];
                    if (list == null) {
                        continue;
                    }
                    int size = list.size();
                    if (size == 0) {
                        continue;
                    }

                    Tessellator tessellator = null;
                    WorldRenderer worldrenderer = null;
                    boolean layerStarted = false;

                    for (int k = 0; k < size; ++k) {
                        EntityFX entityfx = list.get(k);
                        if (entityfx == null) {
                            continue;
                        }
                        float cullRadius = (entityfx instanceof EntityLargeExplodeFX || entityfx instanceof EntityHugeExplodeFX)
                                ? 4.0F
                                : 1.0F;
                        if (cullFrustum && !OcclusionCuller.isParticleInFrustum(entityfx.posX, entityfx.posY, entityfx.posZ, cullRadius)) {
                            PureFPSConfig.frameParticlesAccumulator++;
                            continue;
                        }

                        if (!glStateOpened) {
                            GlStateManager.enableBlend();
                            GlStateManager.blendFunc(770, 771);
                            GlStateManager.alphaFunc(516, 0.003921569F);
                            glStateOpened = true;
                        }
                        if (!layerStarted) {
                            GlStateManager.depthMask(alphaIdx == 1);
                            if (layer == 1) {
                                this.renderer.bindTexture(TextureMap.locationBlocksTexture);
                            } else {
                                this.renderer.bindTexture(particleTextures);
                            }
                            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                            tessellator = Tessellator.getInstance();
                            worldrenderer = tessellator.getWorldRenderer();
                            worldrenderer.begin(7, DefaultVertexFormats.PARTICLE_POSITION_TEX_COLOR_LMAP);
                            layerStarted = true;
                        }

                        try {
                            entityfx.renderParticle(worldrenderer, entityIn, partialTicks, rotX, rotXZ, rotZ, rotYZ, rotXY);
                        } catch (Exception | LinkageError throwable) {
                            if (layerStarted && worldrenderer != null) {
                                try {
                                    worldrenderer.finishDrawing();
                                    worldrenderer.reset();
                                } catch (Exception ignored) {
                                }
                                layerStarted = false;
                            }
                            CrashReport report = CrashReport.makeCrashReport(throwable, "Rendering Particle");
                            report.makeCategory("Particle being rendered");
                            throw new ReportedException(report);
                        }
                    }

                    if (layerStarted) {
                        tessellator.draw();
                    }
                }
            }
        } finally {
            if (glStateOpened) {
                GlStateManager.depthMask(true);
                GlStateManager.disableBlend();
                GlStateManager.alphaFunc(516, 0.1F);
            }
        }
    }

    @Inject(method = "renderLitParticles", at = @At("HEAD"), cancellable = true)
    private void purefps$skipEmptyLitParticles(Entity entityIn, float partialTick, CallbackInfo ci) {
        if (this.fxLayers != null && this.fxLayers.length > 3 && this.fxLayers[3] != null && this.fxLayers[3].length >= 2) {
            if ((this.fxLayers[3][0] == null || this.fxLayers[3][0].isEmpty())
                    && (this.fxLayers[3][1] == null || this.fxLayers[3][1].isEmpty())) {
                ci.cancel();
            }
        }
    }

    @Inject(method = "addBlockDestroyEffects", at = @At("HEAD"), cancellable = true)
    private void purefps$fastBlockDestroyEffects(BlockPos pos, IBlockState state, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastBlockBreakParticles) {
            return;
        }
        ci.cancel();
        if (this.worldObj == null || pos == null || state == null) {
            return;
        }
        Block block = state.getBlock();
        if (block == null) {
            return;
        }
        if (!block.isAir(this.worldObj, pos) && !block.addDestroyEffects(this.worldObj, pos, (EffectRenderer) (Object) this)) {
            state = block.getActualState(state, this.worldObj, pos);
            int bx = pos.getX();
            int by = pos.getY();
            int bz = pos.getZ();
            int stateId = Block.getStateId(state);

            for (int ix = 0; ix < 2; ++ix) {
                double ox = (ix + 0.5D) * 0.5D;
                double vx = ox - 0.5D;
                for (int iy = 0; iy < 2; ++iy) {
                    double oy = (iy + 0.5D) * 0.5D;
                    double vy = oy - 0.5D;
                    for (int iz = 0; iz < 2; ++iz) {
                        double oz = (iz + 0.5D) * 0.5D;
                        EntityDiggingFX fx = (EntityDiggingFX) PUREFPS_DIGGING_FACTORY.getEntityFX(
                                0, this.worldObj,
                                bx + ox, by + oy, bz + oz,
                                vx, vy, oz - 0.5D,
                                stateId
                        );
                        if (fx != null) {
                            this.addEffect(fx.setBlockPos(pos));
                        }
                    }
                }
            }
        }
    }
}
