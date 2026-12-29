package dev.purefps.mixin;

import com.mojang.authlib.GameProfile;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontCaches;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.FastSkullCache;
import net.minecraft.client.Minecraft;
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
import net.minecraft.util.Rotations;
import net.minecraft.util.StringUtils;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.lang.reflect.Field;

/**
 * Court-circuite 100 % des ArmorStands marqueurs vides (sans nom ni équipement),
 * 95 % du pipeline Modèle/Layers pour les hologrammes de texte Hypixel, et
 * court-circuite ModelArmorStand/setDoRenderBrightness/LayerBipedArmor/LayerHeldItem/LayerArrow
 * pour les ArmorStands invisibles portant uniquement un objet en tête (inv[0..3] == null && inv[4] != null),
 * tout en vérifiant zéro-allocation qu'aucun listener Forge RenderLivingEvent/Specials n'est enregistré.
 */
@Mixin(ArmorStandRenderer.class)
@SuppressWarnings({"rawtypes", "unchecked"})
public abstract class MixinArmorStandRenderer extends RendererLivingEntity {

    @Unique
    private static int purefps$eventBusId = -2;

    @Unique
    private static ListenerList purefps$specialsPreList = null;

    @Unique
    private static ListenerList purefps$specialsPostList = null;

    @Unique
    private static ListenerList purefps$livingPreList = null;

    @Unique
    private static ListenerList purefps$livingPostList = null;

    protected MixinArmorStandRenderer(RenderManager renderManagerIn, ModelBase modelBaseIn, float shadowSizeIn) {
        super(renderManagerIn, modelBaseIn, shadowSizeIn);
    }

    @Unique
    private static int purefps$resolveEventBusId() {
        int id = purefps$eventBusId;
        if (id != -2) {
            return id;
        }
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Throwable ignored) {
            id = -1;
        }
        purefps$eventBusId = id;
        return id;
    }

    @Unique
    private static boolean purefps$hasSpecialsListeners() {
        int busId = purefps$resolveEventBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList pre = purefps$specialsPreList;
            if (pre == null) {
                pre = new RenderLivingEvent.Specials.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$specialsPreList = pre;
            }
            if (pre.getListeners(busId).length > 0) {
                return true;
            }
            ListenerList post = purefps$specialsPostList;
            if (post == null) {
                post = new RenderLivingEvent.Specials.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$specialsPostList = post;
            }
            return post.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Unique
    private static boolean purefps$hasLivingListeners() {
        int busId = purefps$resolveEventBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList pre = purefps$livingPreList;
            if (pre == null) {
                pre = new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$livingPreList = pre;
            }
            if (pre.getListeners(busId).length > 0) {
                return true;
            }
            ListenerList post = purefps$livingPostList;
            if (post == null) {
                post = new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                purefps$livingPostList = post;
            }
            return post.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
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
                    GameProfile gameProfile = null;
                    if (headStack.hasTagCompound()) {
                        NBTTagCompound tag = headStack.getTagCompound();
                        if (tag.hasKey("SkullOwner", 10)) {
                            NBTTagCompound ownerTag = tag.getCompoundTag("SkullOwner");
                            gameProfile = PureFPSConfig.fastSkullRendering
                                    ? FastSkullCache.readCachedProfile(ownerTag)
                                    : NBTUtil.readGameProfileFromNBT(ownerTag);
                        } else if (tag.hasKey("SkullOwner", 8)) {
                            String ownerName = tag.getString("SkullOwner");
                            if (!StringUtils.isNullOrEmpty(ownerName)) {
                                gameProfile = TileEntitySkull.updateGameprofile(new GameProfile(null, ownerName));
                                tag.setTag("SkullOwner", NBTUtil.writeGameProfile(new NBTTagCompound(), gameProfile));
                            }
                        }
                    }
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

    @Override
    public void doRender(EntityLivingBase entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (entity == null) {
            return;
        }
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && entity.isInvisible() && !this.renderOutlines
                && entity instanceof EntityArmorStand) {
            EntityArmorStand stand = (EntityArmorStand) entity;
            ItemStack[] inv = stand.getInventory();
            ItemStack headStack = null;
            boolean otherSlotsEmpty = true;
            if (inv != null) {
                int bodyLimit = Math.min(4, inv.length);
                for (int i = 0; i < bodyLimit; i++) {
                    if (inv[i] != null) {
                        otherSlotsEmpty = false;
                        break;
                    }
                }
                if (otherSlotsEmpty && inv.length > 4) {
                    headStack = inv[4];
                }
            }
            if (otherSlotsEmpty) {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc == null || mc.thePlayer == null || stand.isInvisibleToPlayer(mc.thePlayer)) {
                    if (headStack == null) {
                        // Marqueur invisible vide : 0 pixel à dessiner hors hologramme texte éventuel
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
                            this.purefps$renderHeadOnlyArmorStand(stand, headStack, mc, x, y, z, partialTicks);
                            this.purefps$renderArmorStandNametag(stand, x, y, z, partialTicks);
                            return;
                        }
                    }
                }
            }
        }
        super.doRender(entity, x, y, z, entityYaw, partialTicks);
    }
}
