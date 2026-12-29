package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.GpuUploadBudget;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.entity.item.EntityXPOrb;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.ItemMap;
import net.minecraft.item.ItemStack;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.MathHelper;
import net.minecraft.util.Vec3;
import net.minecraft.world.World;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;

@Mixin(RenderManager.class)
public abstract class MixinRenderManager {

    @Unique
    private static final int PUREFPS$DIST_CACHE_SIZE = 1024;
    @Unique
    private static final int PUREFPS$DIST_CACHE_MASK = PUREFPS$DIST_CACHE_SIZE - 1;
    @Unique
    private static final double PUREFPS$LOD_HYSTERESIS_BLOCKS = 2.0D;

    @Shadow
    public World worldObj;

    @Shadow
    public Entity livingPlayer;

    @Shadow
    public GameSettings options;

    @Shadow
    private boolean debugBoundingBox;

    @Shadow
    private boolean renderOutlines;

    @Shadow
    public abstract <T extends Entity> Render<T> getEntityRenderObject(Entity entityIn);

    @Unique
    private boolean purefps$skipNextLightmap = false;

    @Unique
    private World purefps$lastDistCacheWorld = null;

    @Unique
    private final int[] purefps$distCullIds = new int[PUREFPS$DIST_CACHE_SIZE];

    @Unique
    private final boolean[] purefps$distCullHidden = new boolean[PUREFPS$DIST_CACHE_SIZE];

    @Unique
    private static long purefps$packQuarterPos(double x, double y, double z) {
        int qx = MathHelper.floor_double(x * 4.0D);
        int qy = MathHelper.floor_double(y * 4.0D);
        int qz = MathHelper.floor_double(z * 4.0D);
        return (((long) qx & 0x3FFFFFFL) << 38)
                | (((long) qy & 0xFFFL) << 26)
                | ((long) qz & 0x3FFFFFFL);
    }

    @Unique
    private boolean purefps$isBeyondWithHysteresis(Entity entity, double camX, double camY, double camZ, int maxDist) {
        if (entity == null || maxDist <= 0) {
            return false;
        }
        if (this.worldObj != this.purefps$lastDistCacheWorld) {
            this.purefps$lastDistCacheWorld = this.worldObj;
            Arrays.fill(this.purefps$distCullIds, Integer.MIN_VALUE);
            Arrays.fill(this.purefps$distCullHidden, false);
        }
        int id = entity.getEntityId();
        int slot = id & PUREFPS$DIST_CACHE_MASK;
        boolean wasHidden = (this.purefps$distCullIds[slot] == id) && this.purefps$distCullHidden[slot];
        double threshold = wasHidden
                ? Math.max(4.0D, (double) maxDist - PUREFPS$LOD_HYSTERESIS_BLOCKS)
                : (double) maxDist;
        double dx = entity.posX - camX;
        double dy = entity.posY - camY;
        double dz = entity.posZ - camZ;
        boolean hidden = (dx * dx + dy * dy + dz * dz) > (threshold * threshold);
        this.purefps$distCullIds[slot] = id;
        this.purefps$distCullHidden[slot] = hidden;
        return hidden;
    }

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

    @Unique
    private boolean purefps$shouldBypassOcclusion() {
        if (MashFlags.freelookActive || MashFlags.snaplookActive) {
            return true;
        }
        GameSettings gs = this.options;
        if (gs == null) {
            Minecraft mc = Minecraft.getMinecraft();
            gs = (mc != null) ? mc.gameSettings : null;
        }
        return gs != null && gs.thirdPersonView != 0;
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
        // Ne sauter le lightmap des hologrammes que si fastNametags ou fullbright est actif
        if (PureFPSConfig.enabled
                && PureFPSConfig.fastArmorStands
                && (PureFPSConfig.fastNametags || PureFPSConfig.fullbright)
                && purefps$isInvisibleHologram(entity)) {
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
            if (PureFPSConfig.fastNametags || PureFPSConfig.fullbright) {
                return;
            }
        }
        OpenGlHelper.setLightmapTextureCoords(target, x, y);
    }

    /**
     * Câble pvp_hitbox : active renderDebugBoundingBox même si F3+B est désactivé lorsque MashFlags.hitboxEnabled est actif.
     */
    @Redirect(
            method = "doRenderEntity",
            at = @At(
                    value = "FIELD",
                    target = "Lnet/minecraft/client/renderer/entity/RenderManager;debugBoundingBox:Z",
                    opcode = 180
            )
    )
    private boolean purefps$enableCustomHitbox(RenderManager self) {
        return this.debugBoundingBox || (PureFPSConfig.enabled && MashFlags.hitboxEnabled && !this.renderOutlines);
    }

    /**
     * Rend la hitbox personnalisée (pvp_hitbox : couleur ARGB custom + ligne rouge des yeux optionnelle).
     */
    @Inject(method = "renderDebugBoundingBox", at = @At("HEAD"), cancellable = true)
    private void purefps$renderCustomHitbox(
            Entity entityIn,
            double x,
            double y,
            double z,
            float entityYaw,
            float partialTicks,
            CallbackInfo ci
    ) {
        if (!PureFPSConfig.enabled || !MashFlags.hitboxEnabled || entityIn == null) {
            return;
        }
        AxisAlignedBB bb = entityIn.getEntityBoundingBox();
        if (bb == null) {
            ci.cancel();
            return;
        }

        int argb = MashFlags.hitboxColorArgb;
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        if (a == 0) {
            a = 255;
        }

        GlStateManager.depthMask(false);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        if (a < 255) {
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        } else {
            GlStateManager.disableBlend();
        }
        GL11.glLineWidth(1.0F);
        try {
            AxisAlignedBB rel = new AxisAlignedBB(
                    bb.minX - entityIn.posX + x,
                    bb.minY - entityIn.posY + y,
                    bb.minZ - entityIn.posZ + z,
                    bb.maxX - entityIn.posX + x,
                    bb.maxY - entityIn.posY + y,
                    bb.maxZ - entityIn.posZ + z
            );
            RenderGlobal.drawOutlinedBoundingBox(rel, r, g, b, a);

            if (MashFlags.hitboxEyeLine && entityIn instanceof EntityLivingBase) {
                float halfW = entityIn.width * 0.5F;
                double eyeY = y + (double) entityIn.getEyeHeight();
                AxisAlignedBB eyeBox = new AxisAlignedBB(
                        x - (double) halfW, eyeY - 0.009999999776482582D, z - (double) halfW,
                        x + (double) halfW, eyeY + 0.009999999776482582D, z + (double) halfW
                );
                RenderGlobal.drawOutlinedBoundingBox(eyeBox, 255, 0, 0, a);
            }

            if (this.debugBoundingBox) {
                Vec3 look = entityIn.getLook(partialTicks);
                if (look != null) {
                    Tessellator tessellator = Tessellator.getInstance();
                    WorldRenderer wr = tessellator.getWorldRenderer();
                    double eyeY = y + (double) entityIn.getEyeHeight();
                    wr.begin(GL11.GL_LINE_STRIP, DefaultVertexFormats.POSITION_COLOR);
                    wr.pos(x, eyeY, z).color(0, 0, 255, 255).endVertex();
                    wr.pos(x + look.xCoord * 2.0D, eyeY + look.yCoord * 2.0D, z + look.zCoord * 2.0D).color(0, 0, 255, 255).endVertex();
                    tessellator.draw();
                }
            }
        } finally {
            GlStateManager.enableTexture2D();
            GlStateManager.enableLighting();
            GlStateManager.enableCull();
            GlStateManager.disableBlend();
            GlStateManager.depthMask(true);
        }
        ci.cancel();
    }

    /**
     * @author PureFPS
     * @reason Culling précoce avec hystérésis LOD + DDA 3D fail-open quantifié 0.25 bloc (bypass F5/Freelook)
     */
    @Overwrite
    public boolean shouldRender(Entity entity, ICamera camera, double camX, double camY, double camZ) {
        if (entity == null) {
            return false;
        }
        boolean optimizable = PureFPSConfig.enabled && !OcclusionCuller.isCriticalEntity(entity, this.livingPlayer);
        if (optimizable) {
            int effectiveMaxDist = Integer.MAX_VALUE;
            if (PureFPSConfig.fastArmorStands) {
                if (OcclusionCuller.isInvisibleEmptyArmorStand(entity)) {
                    PureFPSConfig.frameEntitiesAccumulator++;
                    return false;
                }
                if (entity instanceof EntityArmorStand && entity.isInvisible()) {
                    EntityArmorStand stand = (EntityArmorStand) entity;
                    int maxHoloDist = PureFPSConfig.maxNametagDistance;
                    if (maxHoloDist > 0
                            && stand.getAlwaysRenderNameTag()
                            && OcclusionCuller.hasNoEquipment(stand)) {
                        effectiveMaxDist = Math.min(effectiveMaxDist, maxHoloDist);
                    }
                }
            }
            if (entity instanceof EntityXPOrb && PureFPSConfig.fastDroppedItems) {
                int xpCap = Math.min(PureFPSConfig.maxEntityRenderDistance, 36);
                if (xpCap > 0) {
                    effectiveMaxDist = Math.min(effectiveMaxDist, xpCap);
                }
            } else if (entity instanceof EntityItemFrame && PureFPSConfig.fastItemFrames) {
                ItemStack displayed = ((EntityItemFrame) entity).getDisplayedItem();
                int maxDist = PureFPSConfig.maxItemFrameDistance;
                int cap = (displayed == null)
                        ? Math.min(maxDist, 28)
                        : ((displayed.getItem() == Items.filled_map || displayed.getItem() instanceof ItemMap)
                                ? Math.max(maxDist, 64)
                                : maxDist);
                if (cap > 0) {
                    effectiveMaxDist = Math.min(effectiveMaxDist, cap);
                }
            }
            if (PureFPSConfig.entityDistanceCulling && PureFPSConfig.maxEntityRenderDistance > 0) {
                int maxDist = PureFPSConfig.maxEntityRenderDistance;
                int generalDist = (entity instanceof EntityPlayer) ? Math.max(maxDist, 48) : maxDist;
                effectiveMaxDist = Math.min(effectiveMaxDist, generalDist);
            }
            if (effectiveMaxDist < Integer.MAX_VALUE
                    && this.purefps$isBeyondWithHysteresis(entity, camX, camY, camZ, effectiveMaxDist)) {
                PureFPSConfig.frameEntitiesAccumulator++;
                return false;
            }
        }

        Render<Entity> render = this.getEntityRenderObject(entity);
        if (render == null || camera == null || !render.shouldRender(entity, camera, camX, camY, camZ)) {
            return false;
        }

        if (optimizable
                && PureFPSConfig.entityOcclusionCulling
                && this.worldObj != null
                && this.livingPlayer != null
                && !this.purefps$shouldBypassOcclusion()) {
            if (entity instanceof MixinBridges.EntityCullCache) {
                MixinBridges.EntityCullCache cache = (MixinBridges.EntityCullCache) entity;
                int tick = entity.ticksExisted;
                double rayCamY = camY;
                if (Double.isFinite(rayCamY) && Math.abs(rayCamY - Math.floor(rayCamY)) < 1.0E-4D) {
                    rayCamY = Math.floor(rayCamY) + 1.0E-3D;
                }
                long packedCam = purefps$packQuarterPos(camX, rayCamY, camZ);
                long packedEnt = purefps$packQuarterPos(entity.posX, entity.posY + entity.height * 0.5D, entity.posZ);
                int cached = cache.purefps$getCachedOcclusionState(tick, packedCam, packedEnt);
                boolean occluded;
                if (cached != -1) {
                    occluded = (cached == 1);
                } else {
                    boolean wasOccluded = cache.purefps$getLastKnownOccluded();
                    boolean acquired = GpuUploadBudget.tryAcquireRaymarch()
                            || (wasOccluded && GpuUploadBudget.tryAcquirePriorityRaymarch());
                    if (acquired) {
                        occluded = OcclusionCuller.isEntityOccluded(this.worldObj, camX, rayCamY, camZ, entity);
                        cache.purefps$setCulledResult(tick, packedCam, packedEnt, occluded);
                    } else {
                        // FAIL-OPEN : ne jamais renvoyer lastKnownOccluded quand le budget raymarch est saturé
                        occluded = false;
                    }
                }
                if (occluded) {
                    PureFPSConfig.frameEntitiesAccumulator++;
                    return false;
                }
            }
        }

        return true;
    }
}
