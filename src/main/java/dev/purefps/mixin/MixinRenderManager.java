package dev.purefps.mixin;

import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.GpuUploadBudget;
import dev.purefps.core.OcclusionCuller;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(RenderManager.class)
public abstract class MixinRenderManager {

    @Shadow
    public World worldObj;

    @Shadow
    public Entity livingPlayer;

    @Shadow
    public abstract <T extends Entity> Render<T> getEntityRenderObject(Entity entityIn);

    @Unique
    private boolean purefps$skipNextLightmap = false;

    @Unique
    private static boolean purefps$isInvisibleHologram(Entity entity) {
        if (!(entity instanceof EntityArmorStand) || !entity.isInvisible()) {
            return false;
        }
        EntityArmorStand stand = (EntityArmorStand) entity;
        return stand.getEquipmentInSlot(0) == null
                && stand.getEquipmentInSlot(1) == null
                && stand.getEquipmentInSlot(2) == null
                && stand.getEquipmentInSlot(3) == null
                && stand.getEquipmentInSlot(4) == null;
    }

    @Redirect(
            method = "renderEntityStatic",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/entity/Entity;getBrightnessForRender(F)I"
            )
    )
    private int purefps$skipHologramBrightness(Entity entity, float partialTicks) {
        this.purefps$skipNextLightmap = false;
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands && purefps$isInvisibleHologram(entity)) {
            this.purefps$skipNextLightmap = !entity.isBurning();
            return 0;
        }
        return entity.getBrightnessForRender(partialTicks);
    }

    @Redirect(
            method = "renderEntityStatic",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/OpenGlHelper;setLightmapTextureCoords(IFF)V"
            )
    )
    private void purefps$skipHologramLightmap(int target, float x, float y) {
        if (this.purefps$skipNextLightmap) {
            this.purefps$skipNextLightmap = false;
            return;
        }
        OpenGlHelper.setLightmapTextureCoords(target, x, y);
    }

    /**
     * @author PureFPS
     * @reason Culling précoce (hologrammes, ItemFrames, XP orbs, distance) + DDA 3D depuis la vraie caméra F5/Freelook
     */
    @Overwrite
    public boolean shouldRender(Entity entity, ICamera camera, double camX, double camY, double camZ) {
        OcclusionCuller.lastRejectStable = false;
        if (entity == null) {
            return false;
        }
        boolean optimizable = PureFPSConfig.enabled && !OcclusionCuller.isCriticalEntity(entity, this.livingPlayer);
        if (optimizable) {
            if (PureFPSConfig.fastArmorStands) {
                if (OcclusionCuller.isInvisibleEmptyArmorStand(entity)
                        || OcclusionCuller.isDistantHologramArmorStand(entity, camX, camY, camZ)) {
                    PureFPSConfig.frameEntitiesAccumulator++;
                    OcclusionCuller.lastRejectStable = true;
                    return false;
                }
            }
            if (OcclusionCuller.isDistantSpecialEntity(entity, camX, camY, camZ)) {
                PureFPSConfig.frameEntitiesAccumulator++;
                OcclusionCuller.lastRejectStable = true;
                return false;
            }
            if (PureFPSConfig.entityDistanceCulling
                    && OcclusionCuller.isBeyondEntityDistance(entity, camX, camY, camZ, PureFPSConfig.maxEntityRenderDistance)) {
                PureFPSConfig.frameEntitiesAccumulator++;
                OcclusionCuller.lastRejectStable = true;
                return false;
            }
        }

        Render<Entity> render = this.getEntityRenderObject(entity);
        if (render == null || camera == null || !render.shouldRender(entity, camera, camX, camY, camZ)) {
            return false;
        }

        if (optimizable && PureFPSConfig.entityOcclusionCulling && this.worldObj != null && this.livingPlayer != null) {
            if (entity instanceof MixinBridges.EntityCullCache) {
                MixinBridges.EntityCullCache cache = (MixinBridges.EntityCullCache) entity;
                int tick = entity.ticksExisted;
                long packedCam = OcclusionCuller.packBlockPos(camX, camY, camZ);
                long packedEnt = OcclusionCuller.packBlockPos(entity.posX, entity.posY + entity.height * 0.5D, entity.posZ);
                int cached = cache.purefps$getCachedOcclusionState(tick, packedCam, packedEnt);
                boolean occluded;
                boolean measured = true;
                if (cached != -1) {
                    occluded = (cached == 1);
                } else if (GpuUploadBudget.tryAcquireRaymarch()) {
                    occluded = OcclusionCuller.isEntityOccluded(this.worldObj, camX, camY, camZ, entity);
                    cache.purefps$setCulledResult(tick, packedCam, packedEnt, occluded);
                } else {
                    occluded = cache.purefps$getLastKnownOccluded();
                    measured = false;
                }
                if (occluded) {
                    PureFPSConfig.frameEntitiesAccumulator++;
                    OcclusionCuller.lastRejectStable = measured;
                    return false;
                }
            }
        }

        return true;
    }

    @Inject(method = "renderDebugBoundingBox", at = @At("HEAD"), cancellable = true)
    private void purefps$customHitbox(
            Entity entity, double x, double y, double z, float yaw, float partialTicks, CallbackInfo ci
    ) {
        if (dev.purefps.client.ComfortModules.renderHitbox(entity, x, y, z, partialTicks)) {
            ci.cancel();
        }
    }
}
