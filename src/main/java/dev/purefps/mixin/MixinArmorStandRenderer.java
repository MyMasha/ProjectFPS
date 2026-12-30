package dev.purefps.mixin;

import com.mojang.authlib.GameProfile;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastFontCaches;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.FastSkullCache;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.StaticSkullVbo;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelArmorStand;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.tileentity.TileEntitySkullRenderer;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTUtil;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.Rotations;
import net.minecraft.util.StringUtils;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Court-circuite 100 % des ArmorStands marqueurs vides (sans nom ni équipement),
 * 95 % du pipeline Modèle/Layers pour les hologrammes de texte Hypixel,
 * regroupe les crânes sur ArmorStands invisibles ET les ArmorStands visibles nus (avec cache de pose statique)
 * dans la passe multi-entités {@link EntityModelBatcher} (0 VAO bind/flush par ArmorStand),
 * en exploitant {@link EntityModelBatcher.ArmorStandStateCache} O(1) et le cache 1x/frame des listeners Forge.
 */
@Mixin(ArmorStandRenderer.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class MixinArmorStandRenderer extends RendererLivingEntity {

    protected MixinArmorStandRenderer(RenderManager renderManagerIn, ModelBase modelBaseIn, float shadowSizeIn) {
        super(renderManagerIn, modelBaseIn, shadowSizeIn);
    }

    @Unique
    private static boolean purefps$hasSpecialsListeners() {
        return FastNametagRenderer.hasCachedForgeSpecialsListeners();
    }

    @Unique
    private static boolean purefps$hasLivingListeners() {
        return FastNametagRenderer.hasCachedForgeLivingListeners();
    }

    @Unique
    private static GameProfile purefps$resolveHeadSkullProfile(ItemStack headStack) {
        if (headStack == null || !headStack.hasTagCompound()) {
            return null;
        }
        NBTTagCompound tag = headStack.getTagCompound();
        if (tag.hasKey("SkullOwner", 10)) {
            NBTTagCompound ownerTag = tag.getCompoundTag("SkullOwner");
            return PureFPSConfig.fastSkullRendering
                    ? FastSkullCache.readCachedProfile(ownerTag)
                    : NBTUtil.readGameProfileFromNBT(ownerTag);
        }
        if (tag.hasKey("SkullOwner", 8)) {
            String ownerName = tag.getString("SkullOwner");
            if (!StringUtils.isNullOrEmpty(ownerName)) {
                GameProfile gp = TileEntitySkull.updateGameprofile(new GameProfile(null, ownerName));
                tag.setTag("SkullOwner", NBTUtil.writeGameProfile(new NBTTagCompound(), gp));
                return gp;
            }
        }
        return null;
    }

    @Unique
    private void purefps$renderArmorStandNametag(EntityLivingBase entity, double x, double y, double z, float partialTicks) {
        if (!entity.hasCustomName()) {
            return;
        }
        double distSq = x * x + y * y + z * z;
        if (PureFPSConfig.nametagDistanceCulling
                && distSq > (double) PureFPSConfig.maxNametagDistance * (double) PureFPSConfig.maxNametagDistance) {
            return;
        }
        if (FastNametagRenderer.isLobbyNpcTagCulled(entity, distSq)) {
            return;
        }
        if ((PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags) && !purefps$hasSpecialsListeners()) {
            if (entity.getAlwaysRenderNameTag()) {
                String customName = entity.getCustomNameTag();
                if (customName != null && !customName.isEmpty()) {
                    boolean sneaking = entity.isSneaking();
                    int maxRange = (int) (sneaking ? RendererLivingEntity.NAME_TAG_RANGE_SNEAK : RendererLivingEntity.NAME_TAG_RANGE);
                    FastNametagRenderer.renderSinglePassLabel(
                            entity,
                            customName,
                            x,
                            y,
                            z,
                            maxRange,
                            this.renderManager,
                            this.getFontRendererFromRenderManager(),
                            sneaking
                    );
                }
            }
            return;
        }
        if (!PureFPSConfig.fastNametags && !PureFPSConfig.fullbright) {
            int light = entity.getBrightnessForRender(partialTicks);
            OpenGlHelper.setLightmapTextureCoords(
                    OpenGlHelper.lightmapTexUnit,
                    (float) (light % 65536),
                    (float) (light / 65536)
            );
        }
        this.renderName(entity, x, y, z);
    }

    @Unique
    private void purefps$renderHeadOnlyArmorStand(
            EntityArmorStand stand, ItemStack headStack, Minecraft mc,
            double x, double y, double z, float partialTicks
    ) {
        Item item = headStack.getItem();
        if (item == null) {
            return;
        }
        boolean isBlock = item instanceof ItemBlock;
        boolean isSkull = !isBlock && item == Items.skull;
        if (!isBlock && !isSkull) {
            // Vanilla LayerCustomHead ignore tout autre item hors ItemBlock / Items.skull
            return;
        }

        GlStateManager.pushMatrix();
        try {
            GlStateManager.disableCull();
            GlStateManager.translate((float) x, (float) y, (float) z);
            float yaw = this.interpolateRotation(stand.prevRenderYawOffset, stand.renderYawOffset, partialTicks);
            GlStateManager.rotate(180.0F - yaw, 0.0F, 1.0F, 0.0F);
            GlStateManager.enableRescaleNormal();
            GlStateManager.scale(-1.0F, -1.0F, 1.0F);
            GlStateManager.translate(0.0F, -1.5078125F, 0.0F);
            GlStateManager.enableAlpha();

            if (stand.isSneaking()) {
                GlStateManager.translate(0.0F, 0.2F, 0.0F);
            }
            if (stand.isSmall()) {
                // Exact vanilla LayerCustomHead : scale(1.4F / 2.0F) + translate(0, 16 * 0.0625F, 0)
                GlStateManager.scale(0.7F, 0.7F, 0.7F);
                GlStateManager.translate(0.0F, 1.0F, 0.0F);
            }

            // Exact ModelArmorStandArmor.setRotationAngles + ModelRenderer.postRender(0.0625F)
            GlStateManager.translate(0.0F, 0.0625F, 0.0F);
            Rotations headRot = stand.getHeadRotation();
            if (headRot != null) {
                float rotZ = headRot.getZ();
                if (rotZ != 0.0F) {
                    GlStateManager.rotate(rotZ, 0.0F, 0.0F, 1.0F);
                }
                float rotY = headRot.getY();
                if (rotY != 0.0F) {
                    GlStateManager.rotate(rotY, 0.0F, 1.0F, 0.0F);
                }
                float rotX = headRot.getX();
                if (rotX != 0.0F) {
                    GlStateManager.rotate(rotX, 1.0F, 0.0F, 0.0F);
                }
            }

            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

            if (isBlock) {
                if (mc != null && mc.getItemRenderer() != null) {
                    GlStateManager.translate(0.0F, -0.25F, 0.0F);
                    GlStateManager.rotate(180.0F, 0.0F, 1.0F, 0.0F);
                    GlStateManager.scale(0.625F, -0.625F, -0.625F);
                    mc.getItemRenderer().renderItem(stand, headStack, ItemCameraTransforms.TransformType.HEAD);
                }
            } else {
                TileEntitySkullRenderer skullRenderer = TileEntitySkullRenderer.instance;
                if (skullRenderer != null) {
                    GlStateManager.scale(1.1875F, -1.1875F, -1.1875F);
                    GameProfile gameProfile = purefps$resolveHeadSkullProfile(headStack);
                    skullRenderer.renderSkull(-0.5F, 0.0F, -0.5F, EnumFacing.UP, 180.0F, headStack.getMetadata(), gameProfile, -1);
                }
            }
        } finally {
            GlStateManager.disableRescaleNormal();
            GlStateManager.setActiveTexture(OpenGlHelper.lightmapTexUnit);
            GlStateManager.enableTexture2D();
            GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
            GlStateManager.enableCull();
            GlStateManager.popMatrix();
        }
    }

    @Unique
    private boolean purefps$tryDeferHeadSkullArmorStand(
            EntityArmorStand stand, ItemStack headStack,
            double x, double y, double z, float partialTicks
    ) {
        if (!PureFPSConfig.fastSkullRendering || !EntityModelBatcher.isEntityPassActive()
                || !GlStateCache.isLightmapEnabled()) {
            return false;
        }
        int skullMeta = headStack.getMetadata();
        boolean humanoid = (skullMeta == 2 || skullMeta == 3);
        GameProfile profile = (skullMeta == 3) ? purefps$resolveHeadSkullProfile(headStack) : null;
        ResourceLocation texLoc = StaticSkullVbo.resolveVanillaSkullTexture(skullMeta, profile);
        if (texLoc == null) {
            return false;
        }
        float yaw = this.interpolateRotation(stand.prevRenderYawOffset, stand.renderYawOffset, partialTicks);
        Rotations headRot = stand.getHeadRotation();
        float rotX = headRot != null ? headRot.getX() : 0.0F;
        float rotY = headRot != null ? headRot.getY() : 0.0F;
        float rotZ = headRot != null ? headRot.getZ() : 0.0F;
        return EntityModelBatcher.submitDeferredArmorStandSkull(
                (float) x, (float) y, (float) z,
                yaw, stand.isSneaking(), stand.isSmall(),
                rotX, rotY, rotZ,
                humanoid, texLoc, EntityModelBatcher.packCurrentLightmap()
        );
    }

    @Unique
    private boolean purefps$tryDeferVisibleBareArmorStand(
            EntityArmorStand stand, double x, double y, double z, float partialTicks
    ) {
        if (!EntityModelBatcher.isEntityPassActive()
                || EntityModelBatcher.isBatching()
                || !GlStateCache.isLightmapEnabled()
                || stand.hurtTime > 0
                || stand.deathTime > 0
                || stand.isRiding()
                || stand.isBurning()
                || purefps$hasLivingListeners()) {
            return false;
        }
        if (stand.getEquipmentInSlot(0) != null
                || stand.getEquipmentInSlot(1) != null
                || stand.getEquipmentInSlot(2) != null
                || stand.getEquipmentInSlot(3) != null
                || stand.getEquipmentInSlot(4) != null) {
            return false;
        }
        ModelBase model = this.mainModel;
        if (!(model instanceof ModelArmorStand) || !EntityModelBatcher.isBatchableLivingModel(model)) {
            return false;
        }
        int entityId = stand.getEntityId();
        float yaw = this.interpolateRotation(stand.prevRenderYawOffset, stand.renderYawOffset, partialTicks);
        int stateFlags = (stand.isSneaking() ? 1 : 0)
                | (stand.isSmall() ? 4 : 0)
                | (stand.getShowArms() ? 256 : 0)
                | (stand.hasNoBasePlate() ? 512 : 0);
        float[] localVerts = EntityModelBatcher.lookupLivingPoseCache(
                entityId, 0, model, 0,
                0.0F, 0.0F, stand.rotationYaw, 0.0F,
                0.0F, 0.0625F, 0, stateFlags, stand);
        int vertCount;
        if (localVerts != null) {
            vertCount = EntityModelBatcher.getLastPoseCacheVertCount();
        } else {
            if (!EntityModelBatcher.beginPoseCapture()) {
                return false;
            }
            try {
                model.swingProgress = 0.0F;
                model.isRiding = false;
                model.isChild = stand.isChild();
                model.setLivingAnimations(stand, 0.0F, 0.0F, partialTicks);
                model.setRotationAngles(0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0625F, stand);
                model.render(stand, 0.0F, 0.0F, 0.0F, 0.0F, 0.0F, 0.0625F);
                localVerts = EntityModelBatcher.finishPoseCaptureAndStore(
                        entityId, 0, model, 0,
                        0.0F, 0.0F, stand.rotationYaw, 0.0F,
                        0.0F, 0.0625F, 0, stateFlags, stand);
                vertCount = EntityModelBatcher.getLastPoseCacheVertCount();
            } catch (RuntimeException | Error t) {
                EntityModelBatcher.abortPoseCapture();
                throw t;
            } finally {
                EntityModelBatcher.abortPoseCapture();
            }
        }
        if (localVerts == null || vertCount <= 0) {
            return false;
        }
        return EntityModelBatcher.submitDeferredLocalVerts(
                localVerts, vertCount,
                ArmorStandRenderer.TEXTURE_ARMOR_STAND,
                (float) x, (float) y, (float) z,
                yaw, 1.0F, EntityModelBatcher.packCurrentLightmap()
        );
    }

    @Override
    public void doRender(EntityLivingBase entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (entity == null) {
            return;
        }
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && !this.renderOutlines
                && entity instanceof EntityArmorStand) {
            EntityArmorStand stand = (EntityArmorStand) entity;
            int kind;
            if (stand instanceof EntityModelBatcher.ArmorStandStateCache) {
                kind = ((EntityModelBatcher.ArmorStandStateCache) stand).purefps$getArmorStandKind();
            } else if (!stand.isInvisible()) {
                kind = EntityModelBatcher.ArmorStandStateCache.KIND_FULL;
            } else {
                ItemStack[] inv = stand.getInventory();
                boolean bodyEmpty = true;
                ItemStack head = null;
                if (inv != null) {
                    int bodyLimit = Math.min(4, inv.length);
                    for (int i = 0; i < bodyLimit; i++) {
                        if (inv[i] != null) {
                            bodyEmpty = false;
                            break;
                        }
                    }
                    if (bodyEmpty && inv.length > 4) {
                        head = inv[4];
                    }
                }
                if (!bodyEmpty) {
                    kind = EntityModelBatcher.ArmorStandStateCache.KIND_FULL;
                } else if (head != null) {
                    kind = EntityModelBatcher.ArmorStandStateCache.KIND_HEAD_ONLY;
                } else {
                    kind = stand.getAlwaysRenderNameTag()
                            ? EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM
                            : EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER;
                }
            }

            if (kind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER) {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.thePlayer == null
                        || (!mc.thePlayer.isSpectator()
                        && (stand.getClass() == EntityArmorStand.class || stand.isInvisibleToPlayer(mc.thePlayer)))) {
                    return;
                }
            } else if (kind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM) {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.thePlayer == null
                        || (!mc.thePlayer.isSpectator()
                        && (stand.getClass() == EntityArmorStand.class || stand.isInvisibleToPlayer(mc.thePlayer)))) {
                    this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                    return;
                }
            } else if (kind == EntityModelBatcher.ArmorStandStateCache.KIND_HEAD_ONLY) {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.thePlayer == null
                        || (!mc.thePlayer.isSpectator()
                        && (stand.getClass() == EntityArmorStand.class || stand.isInvisibleToPlayer(mc.thePlayer)))) {
                    ItemStack headStack = stand.getEquipmentInSlot(4);
                    if (headStack == null) {
                        this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                        return;
                    }
                    // ArmorStand invisible portant uniquement un bloc ou un crâne en tête
                    // (ne pas intercepter les casques ItemArmor qui nécessitent LayerBipedArmor)
                    Item headItem = headStack.getItem();
                    if ((headItem instanceof ItemBlock || headItem == Items.skull)
                            && stand.hurtTime <= 0
                            && stand.deathTime <= 0
                            && !stand.isRiding()
                            && !stand.isBurning()
                            && !purefps$hasLivingListeners()) {
                        String dinnerboneCheck = stand.hasCustomName()
                                ? FastFontCaches.resolveDinnerboneToken(stand.getCustomNameTag())
                                : null;
                        if (!"Dinnerbone".equals(dinnerboneCheck) && !"Grumm".equals(dinnerboneCheck)) {
                            if (headItem == Items.skull
                                    && this.purefps$tryDeferHeadSkullArmorStand(stand, headStack, x, y, z, partialTicks)) {
                                this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                                return;
                            }
                            this.purefps$renderHeadOnlyArmorStand(stand, headStack, mc, x, y, z, partialTicks);
                            this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                            return;
                        }
                    }
                }
            } else if (!stand.isInvisible()
                    && this.purefps$tryDeferVisibleBareArmorStand(stand, x, y, z, partialTicks)) {
                this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                return;
            }
        }
        super.doRender(entity, x, y, z, entityYaw, partialTicks);
    }
}
