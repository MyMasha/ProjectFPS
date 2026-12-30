package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.core.ParticleBatcher;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.particle.EffectRenderer;
import net.minecraft.client.particle.EntityDiggingFX;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.particle.EntityFirework;
import net.minecraft.client.particle.EntityHugeExplodeFX;
import net.minecraft.client.particle.EntityLargeExplodeFX;
import net.minecraft.client.particle.EntityParticleEmitter;
import net.minecraft.client.particle.MobAppearance;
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
import net.minecraft.util.MathHelper;
import net.minecraft.util.ReportedException;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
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
    private List<EntityParticleEmitter> particleEmitters;

    @Shadow
    private TextureManager renderer;

    @Shadow
    private void updateEffectLayer(int layer) {
    }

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
        ParticleBatcher.abort();
        for (int l = 0; l < this.purefps$ringCursors.length; l++) {
            this.purefps$ringCursors[l][0] = 0;
            this.purefps$ringCursors[l][1] = 0;
        }
        this.purefps$pendingAdds.clear();
        this.purefps$compacting = false;
    }

    /**
     * @author PureFPS
     * @reason Élimine Lists.newArrayList(), Iterator et removeAll() à chaque tick quand particleEmitters est vide
     *         (et utilise une compaction O(N) en place quand des émetteurs sont actifs).
     */
    @Overwrite
    public void updateEffects() {
        for (int i = 0; i < 4; ++i) {
            this.updateEffectLayer(i);
        }
        List<EntityParticleEmitter> emitters = this.particleEmitters;
        if (emitters == null || emitters.isEmpty()) {
            return;
        }
        int write = 0;
        int initialSize = emitters.size();
        for (int i = 0; i < initialSize; ++i) {
            EntityParticleEmitter emitter = emitters.get(i);
            if (emitter != null) {
                emitter.onUpdate();
                if (!emitter.isDead) {
                    if (write != i) {
                        emitters.set(write, emitter);
                    }
                    write++;
                }
            }
        }
        int finalSize = emitters.size();
        if (finalSize > initialSize) {
            for (int i = initialSize; i < finalSize; ++i) {
                EntityParticleEmitter spawned = emitters.get(i);
                if (spawned != null && !spawned.isDead) {
                    if (write != i) {
                        emitters.set(write, spawned);
                    }
                    write++;
                }
            }
        }
        for (int i = emitters.size() - 1; i >= write; --i) {
            emitters.remove(i);
        }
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
        // Budget global cohérent sur les 8 sous-couches (plus de 8 * cap = 2400 particules alors que le plafond est cap)
        int total = 0;
        int largestL = -1;
        int largestA = -1;
        int largestSize = 0;
        int maxL = Math.min(4, this.fxLayers.length);
        for (int l = 0; l < maxL; l++) {
            List<EntityFX>[] sub = this.fxLayers[l];
            if (sub == null) {
                continue;
            }
            int maxA = Math.min(2, sub.length);
            for (int a = 0; a < maxA; a++) {
                List<EntityFX> sl = sub[a];
                if (sl != null) {
                    int s = sl.size();
                    total += s;
                    if (s > largestSize) {
                        largestSize = s;
                        largestL = l;
                        largestA = a;
                    }
                }
            }
        }
        int size = list.size();
        if (size >= cap || total >= cap) {
            if (size > 0) {
                int cursor = this.purefps$ringCursors[layer][alphaIdx];
                if (cursor < 0 || cursor >= size) {
                    cursor = 0;
                }
                list.set(cursor, effect);
                this.purefps$ringCursors[layer][alphaIdx] = (cursor + 1 >= size) ? 0 : (cursor + 1);
                return;
            }
            // La sous-couche cible est vide (ex: particules PvP/cassage bloc) : évince O(1) 1 ancienne particule
            // de la sous-couche la plus chargée afin de ne jamais affamer les effets de gameplay.
            if (largestL >= 0 && largestSize > 0) {
                List<EntityFX> donor = this.fxLayers[largestL][largestA];
                int donorCursor = this.purefps$ringCursors[largestL][largestA];
                int lastIdx = donor.size() - 1;
                if (donorCursor < 0 || donorCursor > lastIdx) {
                    donorCursor = 0;
                }
                if (donorCursor != lastIdx) {
                    donor.set(donorCursor, donor.get(lastIdx));
                }
                donor.remove(lastIdx);
                if (donorCursor >= lastIdx) {
                    donorCursor = 0;
                }
                this.purefps$ringCursors[largestL][largestA] = donorCursor;
            }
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

    @Unique
    private static boolean purefps$isLargeOrHeroParticle(EntityFX fx) {
        return fx instanceof EntityLargeExplodeFX
                || fx instanceof EntityHugeExplodeFX
                || fx instanceof EntityFirework.SparkFX
                || fx instanceof EntityFirework.OverlayFX;
    }

    @Unique
    private static double purefps$resolveNormalDistSq() {
        PureFPSProfile profile = PureFPSConfig.activeProfile;
        if (profile == PureFPSProfile.QUALITY) {
            return Double.POSITIVE_INFINITY;
        }
        if (profile == PureFPSProfile.FPS) {
            return 44.0D * 44.0D; // 1936 : particules < 0.3 px à 44+ blocs
        }
        return 64.0D * 64.0D; // 4096 en BALANCED / CUSTOM
    }

    @Unique
    private static double purefps$resolveHeroDistSq() {
        PureFPSProfile profile = PureFPSConfig.activeProfile;
        if (profile == PureFPSProfile.QUALITY) {
            return Double.POSITIVE_INFINITY;
        }
        if (profile == PureFPSProfile.FPS) {
            return 96.0D * 96.0D;
        }
        return 112.0D * 112.0D;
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
        double camX = entityIn.lastTickPosX + (entityIn.posX - entityIn.lastTickPosX) * (double) partialTicks;
        double camY = entityIn.lastTickPosY + (entityIn.posY - entityIn.lastTickPosY) * (double) partialTicks;
        double camZ = entityIn.lastTickPosZ + (entityIn.posZ - entityIn.lastTickPosZ) * (double) partialTicks;
        EntityFX.interpPosX = camX;
        EntityFX.interpPosY = camY;
        EntityFX.interpPosZ = camZ;

        boolean cullFrustum = PureFPSConfig.particleFrustumCulling;
        double normalMaxDistSq = cullFrustum ? purefps$resolveNormalDistSq() : Double.POSITIVE_INFINITY;
        double heroMaxDistSq = cullFrustum ? purefps$resolveHeroDistSq() : Double.POSITIVE_INFINITY;
        boolean checkDist = Double.isFinite(normalMaxDistSq);
        boolean useBatcher = ParticleBatcher.isSupported();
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
                    boolean texBound = false;
                    boolean fallbackStarted = false;

                    for (int k = 0; k < size; ++k) {
                        EntityFX entityfx = list.get(k);
                        if (entityfx == null) {
                            continue;
                        }
                        boolean hero = purefps$isLargeOrHeroParticle(entityfx);
                        if (checkDist) {
                            double dx = entityfx.posX - camX;
                            double dy = entityfx.posY - camY;
                            double dz = entityfx.posZ - camZ;
                            double maxSq = hero ? heroMaxDistSq : normalMaxDistSq;
                            if (dx * dx + dy * dy + dz * dz > maxSq) {
                                PureFPSConfig.frameParticlesAccumulator++;
                                continue;
                            }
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
                        if (!texBound) {
                            GlStateManager.depthMask(alphaIdx == 1);
                            if (layer == 1) {
                                this.renderer.bindTexture(TextureMap.locationBlocksTexture);
                            } else {
                                this.renderer.bindTexture(particleTextures);
                            }
                            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                            texBound = true;
                        }

                        boolean direct = useBatcher && ParticleBatcher.canCaptureDirect(entityfx);
                        try {
                            if (direct) {
                                if (fallbackStarted) {
                                    tessellator.draw();
                                    fallbackStarted = false;
                                }
                                ParticleBatcher.setCapturing(true);
                                try {
                                    entityfx.renderParticle(null, entityIn, partialTicks, rotX, rotXZ, rotZ, rotYZ, rotXY);
                                } finally {
                                    ParticleBatcher.setCapturing(false);
                                }
                            } else {
                                if (ParticleBatcher.hasPending()) {
                                    ParticleBatcher.flush();
                                }
                                if (!fallbackStarted) {
                                    tessellator = Tessellator.getInstance();
                                    worldrenderer = tessellator.getWorldRenderer();
                                    worldrenderer.begin(7, DefaultVertexFormats.PARTICLE_POSITION_TEX_COLOR_LMAP);
                                    fallbackStarted = true;
                                }
                                entityfx.renderParticle(worldrenderer, entityIn, partialTicks, rotX, rotXZ, rotZ, rotYZ, rotXY);
                            }
                        } catch (Exception | LinkageError throwable) {
                            ParticleBatcher.abort();
                            if (fallbackStarted && worldrenderer != null) {
                                try {
                                    worldrenderer.finishDrawing();
                                    worldrenderer.reset();
                                } catch (Exception ignored) {
                                }
                                fallbackStarted = false;
                            }
                            CrashReport report = CrashReport.makeCrashReport(throwable, "Rendering Particle");
                            report.makeCategory("Particle being rendered");
                            throw new ReportedException(report);
                        }
                    }

                    if (ParticleBatcher.hasPending()) {
                        ParticleBatcher.flush();
                    }
                    if (fallbackStarted) {
                        tessellator.draw();
                    }
                }
            }
        } finally {
            ParticleBatcher.setCapturing(false);
            if (ParticleBatcher.hasPending()) {
                ParticleBatcher.flush();
            }
            if (glStateOpened) {
                GlStateManager.depthMask(true);
                GlStateManager.disableBlend();
                GlStateManager.alphaFunc(516, 0.1F);
            }
        }
    }

    @Inject(method = "renderLitParticles", at = @At("HEAD"), cancellable = true)
    private void purefps$cullAndRenderLitParticles(Entity entityIn, float partialTick, CallbackInfo ci) {
        if (this.fxLayers == null || this.fxLayers.length <= 3 || this.fxLayers[3] == null || this.fxLayers[3].length < 2) {
            return;
        }
        List<EntityFX> layer3a = this.fxLayers[3][0];
        List<EntityFX> layer3b = this.fxLayers[3][1];
        boolean emptyA = (layer3a == null || layer3a.isEmpty());
        boolean emptyB = (layer3b == null || layer3b.isEmpty());
        if (emptyA && emptyB) {
            ci.cancel();
            return;
        }
        if (!PureFPSConfig.enabled || !PureFPSConfig.particleFrustumCulling || entityIn == null) {
            return;
        }
        ci.cancel();

        float deg2rad = 0.017453292F;
        float yawRad = entityIn.rotationYaw * deg2rad;
        float pitchRad = entityIn.rotationPitch * deg2rad;
        float f1 = MathHelper.cos(yawRad);
        float f2 = MathHelper.sin(yawRad);
        float sinPitch = MathHelper.sin(pitchRad);
        float f3 = -f2 * sinPitch;
        float f4 = f1 * sinPitch;
        float f5 = MathHelper.cos(pitchRad);

        double camX = entityIn.lastTickPosX + (entityIn.posX - entityIn.lastTickPosX) * (double) partialTick;
        double camY = entityIn.lastTickPosY + (entityIn.posY - entityIn.lastTickPosY) * (double) partialTick;
        double camZ = entityIn.lastTickPosZ + (entityIn.posZ - entityIn.lastTickPosZ) * (double) partialTick;
        double normalMaxDistSq = purefps$resolveNormalDistSq();
        double heroMaxDistSq = purefps$resolveHeroDistSq();
        boolean checkDist = Double.isFinite(normalMaxDistSq);

        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer worldrenderer = tessellator.getWorldRenderer();

        for (int alphaIdx = 0; alphaIdx < 2; ++alphaIdx) {
            List<EntityFX> list = this.fxLayers[3][alphaIdx];
            if (list == null || list.isEmpty()) {
                continue;
            }
            for (int i = 0, sz = list.size(); i < sz; ++i) {
                EntityFX fx = list.get(i);
                if (fx == null) {
                    continue;
                }
                if (!(fx instanceof MobAppearance)) {
                    boolean hero = purefps$isLargeOrHeroParticle(fx);
                    if (checkDist) {
                        double dx = fx.posX - camX;
                        double dy = fx.posY - camY;
                        double dz = fx.posZ - camZ;
                        double maxSq = hero ? heroMaxDistSq : normalMaxDistSq;
                        if (dx * dx + dy * dy + dz * dz > maxSq) {
                            PureFPSConfig.frameParticlesAccumulator++;
                            continue;
                        }
                    }
                    float cullRadius = (fx instanceof EntityLargeExplodeFX || fx instanceof EntityHugeExplodeFX)
                            ? 4.0F
                            : 1.5F;
                    if (!OcclusionCuller.isParticleInFrustum(fx.posX, fx.posY, fx.posZ, cullRadius)) {
                        PureFPSConfig.frameParticlesAccumulator++;
                        continue;
                    }
                }
                fx.renderParticle(worldrenderer, entityIn, partialTick, f1, f5, f2, f3, f4);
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
