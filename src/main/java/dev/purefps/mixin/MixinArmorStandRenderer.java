package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.OcclusionCuller;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.renderer.entity.ArmorStandRenderer;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

import java.lang.reflect.Field;

/**
 * Court-circuite 100 % des ArmorStands marqueurs vides (sans nom ni équipement)
 * et 95 % du pipeline Modèle/Layers pour les hologrammes de texte Hypixel,
 * tout en évitant toute allocation NBT/HoverEvent/UUID/Event si aucun listener Forge Specials n'est enregistré.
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

    @Override
    public void doRender(EntityLivingBase entity, double x, double y, double z, float entityYaw, float partialTicks) {
        if (entity == null) {
            return;
        }
        if (PureFPSConfig.enabled && PureFPSConfig.fastArmorStands
                && entity.isInvisible() && !this.renderOutlines
                && entity instanceof EntityArmorStand
                && OcclusionCuller.hasNoEquipment((EntityArmorStand) entity)) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.thePlayer == null || entity.isInvisibleToPlayer(mc.thePlayer)) {
                // Marqueur invisible sans nom personnalisé : 0 pixel à dessiner -> retour O(1) immédiat !
                if (!entity.hasCustomName()) {
                    return;
                }
                if (!PureFPSConfig.nametagDistanceCulling
                        || (x * x + y * y + z * z) <= (double) PureFPSConfig.maxNametagDistance * (double) PureFPSConfig.maxNametagDistance) {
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
                    this.renderName(entity, x, y, z);
                }
                return;
            }
        }
        super.doRender(entity, x, y, z, entityYaw, partialTicks);
    }
}
