package dev.purefps.mixin;

import dev.purefps.client.ComfortModules;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.GpuUploadBudget;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.OcclusionCuller;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.entity.item.EntityXPOrb;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.ItemMap;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Arrays;
import java.util.Map;

@Mixin(RenderManager.class)
public abstract class MixinRenderManager {

    @Unique
    private static final int PUREFPS$DIST_CACHE_SIZE = 1024;
    @Unique
    private static final int PUREFPS$DIST_CACHE_MASK = PUREFPS$DIST_CACHE_SIZE - 1;
    @Unique
    private static final double PUREFPS$LOD_HYSTERESIS_BLOCKS = 2.0D;

    @Shadow
    public Map<Class<? extends Entity>, Render<? extends Entity>> entityRenderMap;

    @Shadow
    private Map<String, RenderPlayer> skinMap;

    @Shadow
    private RenderPlayer playerRenderer;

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
    public abstract <T extends Entity> Render<T> getEntityClassRenderObject(Class<? extends Entity> entityClass);

    @Unique
    private boolean purefps$skipNextLightmap = false;

    @Unique
    private World purefps$lastDistCacheWorld = null;

    @Unique
    private int purefps$cachedRenderMapSize = -1;

    @Unique
    private int purefps$renderMapGen = 0;

    @Unique
    private int purefps$cachedSkinMapSize = -1;

    @Unique
    private RenderPlayer purefps$defaultSkinRender = null;

    @Unique
    private RenderPlayer purefps$slimSkinRender = null;

    @Unique
    private Entity purefps$lastRenderEntity = null;

    @Unique
    private Render<?> purefps$lastRenderObj = null;

    @Unique
    private int purefps$lastRenderGen = -1;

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

    /**
     * Quantification caméra fine (0.125 bloc en XZ, 0.25 bloc en Y) : invalide instantanément
     * le cache stationnaire étalé dès le moindre décalage caméra >= 0.125 bloc (zéro pop-in au peek).
     */
    @Unique
    private static long purefps$packFineCamPos(double x, double y, double z) {
        int cx = MathHelper.floor_double(x * 8.0D);
        int cy = MathHelper.floor_double(y * 4.0D);
        int cz = MathHelper.floor_double(z * 8.0D);
        return (((long) cx & 0x3FFFFFFL) << 38)
                | (((long) cy & 0xFFFL) << 26)
                | ((long) cz & 0x3FFFFFFL);
    }

    @Unique
    private boolean purefps$isBeyondWithHysteresis(Entity entity, double camX, double camY, double camZ, int maxDist) {
        if (entity == null || maxDist <= 0) {
            return false;
        }
        if (this.worldObj != this.purefps$lastDistCacheWorld) {
            this.purefps$lastDistCacheWorld = this.worldObj;
            this.purefps$lastRenderEntity = null;
            this.purefps$lastRenderObj = null;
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
        if (entity instanceof EntityModelBatcher.ArmorStandStateCache) {
            int kind = ((EntityModelBatcher.ArmorStandStateCache) entity).purefps$getArmorStandKind();
            return kind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER
                    || kind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM;
        }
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

    /**
     * @author PureFPS
     * @reason Élimine les doubles HashMap.get(Class/String) sur shouldRender + doRenderEntity
     *         via fast-path default/slim (joueurs) + cache O(1) direct sur Entity + MRU 1-slot
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public <T extends Entity> Render<T> getEntityRenderObject(Entity entityIn) {
        if (entityIn == null) {
            return null;
        }
        if (entityIn instanceof AbstractClientPlayer) {
            String s = ((AbstractClientPlayer) entityIn).getSkinType();
            if (PureFPSConfig.enabled && this.skinMap != null) {
                int sz = this.skinMap.size();
                if (sz != this.purefps$cachedSkinMapSize) {
                    this.purefps$cachedSkinMapSize = sz;
                    this.purefps$defaultSkinRender = this.skinMap.get("default");
                    this.purefps$slimSkinRender = this.skinMap.get("slim");
                }
                if ("default".equals(s)) {
                    RenderPlayer rp = this.purefps$defaultSkinRender;
                    return (Render<T>) (rp != null ? rp : this.playerRenderer);
                }
                if ("slim".equals(s)) {
                    RenderPlayer rp = this.purefps$slimSkinRender;
                    return (Render<T>) (rp != null ? rp : this.playerRenderer);
                }
            }
            RenderPlayer renderplayer = this.skinMap != null ? this.skinMap.get(s) : null;
            return (Render<T>) (renderplayer != null ? renderplayer : this.playerRenderer);
        }

        if (PureFPSConfig.enabled && this.entityRenderMap != null) {
            int mapSz = this.entityRenderMap.size();
            if (mapSz != this.purefps$cachedRenderMapSize) {
                this.purefps$cachedRenderMapSize = mapSz;
                this.purefps$renderMapGen++;
                this.purefps$lastRenderEntity = null;
                this.purefps$lastRenderObj = null;
            }
            int gen = this.purefps$renderMapGen;
            if (entityIn == this.purefps$lastRenderEntity && this.purefps$lastRenderGen == gen && this.purefps$lastRenderObj != null) {
                return (Render<T>) this.purefps$lastRenderObj;
            }
            if (entityIn instanceof EntityModelBatcher.EntityRenderCache) {
                EntityModelBatcher.EntityRenderCache cache = (EntityModelBatcher.EntityRenderCache) entityIn;
                Render<?> cached = cache.purefps$getCachedRenderer((RenderManager) (Object) this, gen);
                if (cached != null) {
                    this.purefps$lastRenderEntity = entityIn;
                    this.purefps$lastRenderObj = cached;
                    this.purefps$lastRenderGen = gen;
                    return (Render<T>) cached;
                }
                Render<T> resolved = this.getEntityClassRenderObject(entityIn.getClass());
                if (resolved != null) {
                    cache.purefps$setCachedRenderer((RenderManager) (Object) this, gen, resolved);
                    this.purefps$lastRenderEntity = entityIn;
                    this.purefps$lastRenderObj = resolved;
                    this.purefps$lastRenderGen = gen;
                }
                return resolved;
            }
        }
        return this.getEntityClassRenderObject(entityIn.getClass());
    }

    @Inject(method = "set", at = @At("HEAD"))
    private void purefps$clearMruOnWorldSet(World worldIn, CallbackInfo ci) {
        if (worldIn != this.worldObj) {
            this.purefps$lastRenderEntity = null;
            this.purefps$lastRenderObj = null;
        }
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
        // Invariant 10 : ne sauter le lightmap des hologrammes que si fastNametags, transparentNametags ou fullbright 100 % est actif
        if (PureFPSConfig.enabled
                && PureFPSConfig.fastArmorStands
                && (PureFPSConfig.fastNametags
                        || PureFPSConfig.transparentNametags
                        || ((MashFlags.fullbrightEnabled || PureFPSConfig.fullbright) && MashFlags.fullbrightStrength >= 99.0F))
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
            return;
        }
        OpenGlHelper.setLightmapTextureCoords(target, x, y);
    }

    @Redirect(
            method = "doRenderEntity",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/Render;doRenderShadowAndFire(Lnet/minecraft/entity/Entity;DDDFF)V"
            )
    )
    private void purefps$skipInvisibleArmorStandShadowAndFire(
            Render<Entity> render, Entity entity, double x, double y, double z, float yaw, float partialTicks
    ) {
        if (PureFPSConfig.enabled
                && PureFPSConfig.fastArmorStands
                && entity instanceof EntityArmorStand
                && entity.isInvisible()
                && !entity.canRenderOnFire()) {
            return;
        }
        render.doRenderShadowAndFire(entity, x, y, z, yaw, partialTicks);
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
     * @author PureFPS
     * @reason Culling précoce avec hystérésis LOD strictement conditionné à entityDistanceCulling /
     *         nametagDistanceCulling + cache 2-bits ArmorStand O(1) + DDA 3D fail-open quantifié 0.25 bloc
     */
    @Overwrite
    public boolean shouldRender(Entity entity, ICamera camera, double camX, double camY, double camZ) {
        if (entity == null) {
            return false;
        }
        boolean optimizable = PureFPSConfig.enabled && !OcclusionCuller.isCriticalEntity(entity, this.livingPlayer);
        if (optimizable) {
            int effectiveMaxDist = Integer.MAX_VALUE;
            if (PureFPSConfig.fastArmorStands && entity instanceof EntityArmorStand) {
                if (entity instanceof EntityModelBatcher.ArmorStandStateCache) {
                    int kind = ((EntityModelBatcher.ArmorStandStateCache) entity).purefps$getArmorStandKind();
                    if (kind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER) {
                        boolean spectator = (this.livingPlayer instanceof EntityPlayer)
                                && ((EntityPlayer) this.livingPlayer).isSpectator();
                        if (!spectator) {
                            PureFPSConfig.frameEntitiesAccumulator++;
                            return false;
                        }
                    } else if (kind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM
                            && PureFPSConfig.nametagDistanceCulling
                            && PureFPSConfig.maxNametagDistance > 0) {
                        effectiveMaxDist = Math.min(effectiveMaxDist, PureFPSConfig.maxNametagDistance);
                    }
                } else {
                    if (OcclusionCuller.isInvisibleEmptyArmorStand(entity)) {
                        PureFPSConfig.frameEntitiesAccumulator++;
                        return false;
                    }
                    if (PureFPSConfig.nametagDistanceCulling
                            && PureFPSConfig.maxNametagDistance > 0
                            && entity.isInvisible()) {
                        EntityArmorStand stand = (EntityArmorStand) entity;
                        if (stand.getAlwaysRenderNameTag() && OcclusionCuller.hasNoEquipment(stand)) {
                            effectiveMaxDist = Math.min(effectiveMaxDist, PureFPSConfig.maxNametagDistance);
                        }
                    }
                }
            }
            // Culling de distance XP orbs / ItemFrames / entités strictement conditionné à entityDistanceCulling
            if (PureFPSConfig.entityDistanceCulling) {
                if (entity instanceof EntityXPOrb && PureFPSConfig.fastDroppedItems && PureFPSConfig.maxEntityRenderDistance > 0) {
                    int xpCap = Math.min(PureFPSConfig.maxEntityRenderDistance, 36);
                    if (xpCap > 0) {
                        effectiveMaxDist = Math.min(effectiveMaxDist, xpCap);
                    }
                } else if (entity instanceof EntityItemFrame && PureFPSConfig.fastItemFrames && PureFPSConfig.maxItemFrameDistance > 0) {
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
                if (PureFPSConfig.maxEntityRenderDistance > 0) {
                    int maxDist = PureFPSConfig.maxEntityRenderDistance;
                    int generalDist = (entity instanceof EntityPlayer) ? Math.max(maxDist, 48) : maxDist;
                    effectiveMaxDist = Math.min(effectiveMaxDist, generalDist);
                }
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
                long packedCam = purefps$packFineCamPos(camX, rayCamY, camZ);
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

    @Inject(method = "renderDebugBoundingBox", at = @At("HEAD"), cancellable = true)
    private void purefps$customHitbox(
            Entity entity, double x, double y, double z, float yaw, float partialTicks, CallbackInfo ci
    ) {
        if (ComfortModules.renderHitbox(entity, x, y, z, partialTicks)) {
            ci.cancel();
        }
    }
}
