package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.FastFontCaches;
import dev.purefps.core.FastNametagRenderer;
import dev.purefps.core.FastScoreboardRenderer;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.RenderContexts;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArrow;
import net.minecraft.client.renderer.entity.layers.LayerBipedArmor;
import net.minecraft.client.renderer.entity.layers.LayerCape;
import net.minecraft.client.renderer.entity.layers.LayerCustomHead;
import net.minecraft.client.renderer.entity.layers.LayerDeadmau5Head;
import net.minecraft.client.renderer.entity.layers.LayerHeldItem;
import net.minecraft.client.renderer.entity.layers.LayerRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.player.EnumPlayerModelParts;
import net.minecraft.item.ItemStack;
import net.minecraft.util.EnumChatFormatting;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.lang.reflect.Field;
import java.nio.FloatBuffer;
import java.util.List;
import java.util.RandomAccess;

/**
 * Optimisations de RendererLivingEntity (joueurs et entités vivantes) :
 * 1. Élimine le Regex Pattern.matcher(name).replaceAll("") dans rotateCorpse ("Dinnerbone" / "Grumm").
 * 2. Court-circuite les 6 appels redondants à setBrightness() -> entity.getBrightness() (lookup chunk BlockPos !)
 *    dans renderLayers sur chaque joueur/entité indemne (hurtTime <= 0 && deathTime <= 0 && colorMultiplier == 0).
 * 3. Calcule la distance spectateur UNE SEULE FOIS par entité dans doRender pour LayerArmorBase/Arrow/Cape/HeldItem.
 * 4. Applique le module Hit Color (pvp_hit_color) et l'affichage du pseudo en F5 (vis_nametags).
 * 5. @Overwrite renderName : garde zéro-alloc Forge Specials.Pre/Post, cache DisplayNameCache, et batching sneaking.
 */
@Mixin(RendererLivingEntity.class)
public abstract class MixinRendererLivingEntity<T extends EntityLivingBase> extends Render<T> {

    @Unique
    private static boolean purefps$eventBusResolved = false;

    @Unique
    private static int purefps$eventBusId = -1;

    @Unique
    private static ListenerList purefps$specialsPreList = null;

    @Unique
    private static ListenerList purefps$specialsPostList = null;

    @Unique
    private static ListenerList purefps$livingPreList = null;

    @Unique
    private static ListenerList purefps$livingPostList = null;

    @Unique
    private static RenderLivingEvent.Pre<EntityLivingBase> purefps$sentinelLivingPre = null;

    @Unique
    private static RenderLivingEvent.Post<EntityLivingBase> purefps$sentinelLivingPost = null;

    @Unique
    @SuppressWarnings("unchecked")
    private static <E> E purefps$allocateViaUnsafe(Class<E> cls) {
        try {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field f = unsafeCls.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            Object unsafe = f.get(null);
            java.lang.reflect.Method alloc = unsafeCls.getMethod("allocateInstance", Class.class);
            return (E) alloc.invoke(unsafe, cls);
        } catch (Throwable ignored) {
            return null;
        }
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static RenderLivingEvent.Pre<EntityLivingBase> purefps$getLivingPreSentinel() {
        RenderLivingEvent.Pre<EntityLivingBase> s = purefps$sentinelLivingPre;
        if (s == null) {
            s = (RenderLivingEvent.Pre<EntityLivingBase>) purefps$allocateViaUnsafe(RenderLivingEvent.Pre.class);
            if (s == null) {
                s = new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D);
            }
            purefps$sentinelLivingPre = s;
        }
        return s;
    }

    @Unique
    @SuppressWarnings("unchecked")
    private static RenderLivingEvent.Post<EntityLivingBase> purefps$getLivingPostSentinel() {
        RenderLivingEvent.Post<EntityLivingBase> s = purefps$sentinelLivingPost;
        if (s == null) {
            s = (RenderLivingEvent.Post<EntityLivingBase>) purefps$allocateViaUnsafe(RenderLivingEvent.Post.class);
            if (s == null) {
                s = new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D);
            }
            purefps$sentinelLivingPost = s;
        }
        return s;
    }

    protected MixinRendererLivingEntity(RenderManager renderManagerIn) {
        super(renderManagerIn);
    }

    @Shadow
    protected FloatBuffer brightnessBuffer;

    @Shadow
    protected List<LayerRenderer<T>> layerRenderers;

    @Shadow
    protected abstract boolean setDoRenderBrightness(T entityLivingBaseIn, float partialTicks);

    @Shadow
    protected abstract boolean setBrightness(T entitylivingbaseIn, float partialTicks, boolean combineTextures);

    @Shadow
    protected abstract void unsetBrightness();

    @Shadow
    protected abstract int getColorMultiplier(T entitylivingbaseIn, float lightBrightness, float partialTickTime);

    @Shadow
    protected abstract boolean canRenderName(T entity);

    @Unique
    private static int purefps$resolveEventBusId() {
        if (purefps$eventBusResolved) {
            return purefps$eventBusId;
        }
        int id;
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Throwable ignored) {
            id = -1;
        }
        purefps$eventBusId = id;
        purefps$eventBusResolved = true;
        return id;
    }

    @Unique
    private static boolean purefps$hasSpecialsListeners(boolean pre) {
        int busId = purefps$resolveEventBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList list = pre ? purefps$specialsPreList : purefps$specialsPostList;
            if (list == null) {
                list = pre
                        ? new RenderLivingEvent.Specials.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList()
                        : new RenderLivingEvent.Specials.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                if (pre) {
                    purefps$specialsPreList = list;
                } else {
                    purefps$specialsPostList = list;
                }
            }
            return list.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Unique
    private static boolean purefps$hasLivingListeners(boolean pre) {
        int busId = purefps$resolveEventBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList list = pre ? purefps$livingPreList : purefps$livingPostList;
            if (list == null) {
                list = pre
                        ? new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList()
                        : new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                if (pre) {
                    purefps$livingPreList = list;
                } else {
                    purefps$livingPostList = list;
                }
            }
            return list.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/entity/EntityLivingBase;Lnet/minecraft/client/renderer/entity/RendererLivingEntity;DDD)Lnet/minecraftforge/client/event/RenderLivingEvent$Pre;",
                    remap = false
            )
    )
    @SuppressWarnings("unchecked")
    private RenderLivingEvent.Pre<T> purefps$zeroAllocLivingPreEvent(
            EntityLivingBase entity, RendererLivingEntity<T> renderer, double x, double y, double z
    ) {
        if (PureFPSConfig.enabled && !purefps$hasLivingListeners(true)) {
            return (RenderLivingEvent.Pre<T>) purefps$getLivingPreSentinel();
        }
        return new RenderLivingEvent.Pre<T>((T) entity, renderer, x, y, z);
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/entity/EntityLivingBase;Lnet/minecraft/client/renderer/entity/RendererLivingEntity;DDD)Lnet/minecraftforge/client/event/RenderLivingEvent$Post;",
                    remap = false
            )
    )
    @SuppressWarnings("unchecked")
    private RenderLivingEvent.Post<T> purefps$zeroAllocLivingPostEvent(
            EntityLivingBase entity, RendererLivingEntity<T> renderer, double x, double y, double z
    ) {
        if (PureFPSConfig.enabled && !purefps$hasLivingListeners(false)) {
            return (RenderLivingEvent.Post<T>) purefps$getLivingPostSentinel();
        }
        return new RenderLivingEvent.Post<T>((T) entity, renderer, x, y, z);
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/fml/common/eventhandler/EventBus;post(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z",
                    remap = false
            )
    )
    private boolean purefps$skipNullLivingEventPost(EventBus bus, Event event) {
        if (event == null || event == purefps$sentinelLivingPre || event == purefps$sentinelLivingPost) {
            return false;
        }
        return bus.post(event);
    }

    @SuppressWarnings("unchecked")
    @Redirect(
            method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/entity/RendererLivingEntity;setDoRenderBrightness(Lnet/minecraft/entity/EntityLivingBase;F)Z"
            )
    )
    private boolean purefps$fastDoRenderBrightness(RendererLivingEntity<T> self, EntityLivingBase entity, float partialTicks) {
        if (entity == null) {
            return false;
        }
        if (PureFPSConfig.enabled
                && entity.hurtTime <= 0
                && entity.deathTime <= 0
                && this.getColorMultiplier((T) entity, 0.0F, partialTicks) == 0) {
            return false;
        }
        return this.setDoRenderBrightness((T) entity, partialTicks);
    }

    @Unique
    private Entity purefps$prevCtxEntity;
    @Unique
    private double purefps$prevCtxDistSq;
    @Unique
    private boolean purefps$prevCtxIsSelf;

    @Inject(method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V", at = @At("HEAD"))
    private void purefps$beginLivingDistanceContext(T entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci) {
        this.purefps$prevCtxEntity = dev.purefps.core.RenderContexts.currentLivingEntity;
        this.purefps$prevCtxDistSq = dev.purefps.core.RenderContexts.currentLivingDistSq;
        this.purefps$prevCtxIsSelf = dev.purefps.core.RenderContexts.currentLivingIsSelf;

        dev.purefps.core.RenderContexts.currentLivingEntity = entity;
        Minecraft mc = Minecraft.getMinecraft();
        Entity viewer = mc != null ? mc.getRenderViewEntity() : null;
        if (viewer == null || viewer == entity) {
            dev.purefps.core.RenderContexts.currentLivingIsSelf = true;
            dev.purefps.core.RenderContexts.currentLivingDistSq = 0.0D;
        } else {
            dev.purefps.core.RenderContexts.currentLivingIsSelf = false;
            dev.purefps.core.RenderContexts.currentLivingDistSq = x * x + y * y + z * z;
        }
    }

    @Inject(method = "doRender(Lnet/minecraft/entity/EntityLivingBase;DDDFF)V", at = @At("RETURN"))
    private void purefps$endLivingDistanceContext(T entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci) {
        dev.purefps.core.RenderContexts.currentLivingEntity = this.purefps$prevCtxEntity;
        dev.purefps.core.RenderContexts.currentLivingDistSq = this.purefps$prevCtxDistSq;
        dev.purefps.core.RenderContexts.currentLivingIsSelf = this.purefps$prevCtxIsSelf;
        this.purefps$prevCtxEntity = null;
    }

    @Redirect(
            method = "rotateCorpse",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/util/EnumChatFormatting;getTextWithoutFormattingCodes(Ljava/lang/String;)Ljava/lang/String;"
            )
    )
    private String purefps$fastDinnerboneCheck(String text) {
        if (PureFPSConfig.enabled) {
            return FastFontCaches.resolveDinnerboneToken(text);
        }
        return EnumChatFormatting.getTextWithoutFormattingCodes(text);
    }

    @Unique
    private static boolean purefps$shouldSkipEmptyLayer(LayerRenderer<?> layer, EntityLivingBase entity) {
        Class<?> cls = layer.getClass();
        if (cls == LayerBipedArmor.class) {
            return entity.getCurrentArmor(0) == null
                    && entity.getCurrentArmor(1) == null
                    && entity.getCurrentArmor(2) == null
                    && entity.getCurrentArmor(3) == null;
        }
        if (cls == LayerHeldItem.class) {
            return entity.getHeldItem() == null;
        }
        if (cls == LayerArrow.class) {
            return entity.getArrowCountInEntity() <= 0;
        }
        if (cls == LayerCustomHead.class) {
            ItemStack head = entity.getCurrentArmor(3);
            return head == null || head.getItem() == null;
        }
        if (cls == LayerDeadmau5Head.class) {
            return !(entity instanceof AbstractClientPlayer)
                    || entity.isInvisible()
                    || !"deadmau5".equals(entity.getName());
        }
        if (cls == LayerCape.class) {
            if (!(entity instanceof AbstractClientPlayer)) {
                return true;
            }
            AbstractClientPlayer player = (AbstractClientPlayer) entity;
            if (player.isInvisible()
                    || !player.hasPlayerInfo()
                    || !player.isWearing(EnumPlayerModelParts.CAPE)
                    || player.getLocationCape() == null) {
                return true;
            }
            if (MashFlags.capeCullEnabled) {
                double distSq = RenderContexts.getViewerDistSqForLayer(player);
                if (distSq >= 0.0D && distSq > MashFlags.capeMaxDistSq) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    /**
     * @author PureFPS
     * @reason Boucle indexée zéro-Iterator, calcul unique du fast-path hurtTime/deathTime/colorMultiplier
     *         et skip O(1) des couches vanilla vides (armure/item/flèches/tête/cape/deadmau5).
     */
    @Overwrite
    protected void renderLayers(
            T entitylivingbaseIn,
            float p_177093_2_,
            float p_177093_3_,
            float partialTicks,
            float p_177093_5_,
            float p_177093_6_,
            float p_177093_7_,
            float p_177093_8_
    ) {
        List<LayerRenderer<T>> layers = this.layerRenderers;
        if (layers == null || layers.isEmpty()) {
            return;
        }
        boolean optEnabled = PureFPSConfig.enabled && entitylivingbaseIn != null;
        boolean skipBrightness = optEnabled
                && entitylivingbaseIn.hurtTime <= 0
                && entitylivingbaseIn.deathTime <= 0
                && this.getColorMultiplier(entitylivingbaseIn, 0.0F, partialTicks) == 0;

        if (layers instanceof RandomAccess) {
            for (int i = 0, size = layers.size(); i < size; ++i) {
                LayerRenderer<T> layer = layers.get(i);
                if (layer == null) {
                    continue;
                }
                if (optEnabled && purefps$shouldSkipEmptyLayer(layer, entitylivingbaseIn)) {
                    continue;
                }
                boolean flag = !skipBrightness && this.setBrightness(entitylivingbaseIn, partialTicks, layer.shouldCombineTextures());
                layer.doRenderLayer(entitylivingbaseIn, p_177093_2_, p_177093_3_, partialTicks, p_177093_5_, p_177093_6_, p_177093_7_, p_177093_8_);
                if (flag) {
                    this.unsetBrightness();
                }
            }
        } else {
            for (LayerRenderer<T> layer : layers) {
                if (layer == null) {
                    continue;
                }
                if (optEnabled && purefps$shouldSkipEmptyLayer(layer, entitylivingbaseIn)) {
                    continue;
                }
                boolean flag = !skipBrightness && this.setBrightness(entitylivingbaseIn, partialTicks, layer.shouldCombineTextures());
                layer.doRenderLayer(entitylivingbaseIn, p_177093_2_, p_177093_3_, partialTicks, p_177093_5_, p_177093_6_, p_177093_7_, p_177093_8_);
                if (flag) {
                    this.unsetBrightness();
                }
            }
        }
    }

    @Inject(
            method = "setBrightness",
            at = @At(value = "INVOKE", target = "Ljava/nio/FloatBuffer;flip()Ljava/nio/Buffer;", remap = false)
    )
    private void purefps$applyCustomHitColor(T entitylivingbaseIn, float partialTicks, boolean combineTextures, CallbackInfoReturnable<Boolean> cir) {
        if (!PureFPSConfig.enabled || !MashFlags.hitColorEnabled || this.brightnessBuffer == null || entitylivingbaseIn == null) {
            return;
        }
        if (entitylivingbaseIn.hurtTime > 0 || entitylivingbaseIn.deathTime > 0) {
            int argb = MashFlags.hitColorArgb;
            if (MashFlags.hitColorChroma) {
                int alpha = (argb >>> 24) & 0xFF;
                if (alpha <= 0) alpha = 102;
                float hue = (System.currentTimeMillis() % 3200L) / 3200.0F;
                int rgb = java.awt.Color.HSBtoRGB(hue, 0.82F, 1.0F) & 0x00FFFFFF;
                argb = (alpha << 24) | rgb;
            }
            float a = ((argb >>> 24) & 0xFF) / 255.0F;
            float r = ((argb >>> 16) & 0xFF) / 255.0F;
            float g = ((argb >>> 8) & 0xFF) / 255.0F;
            float b = (argb & 0xFF) / 255.0F;
            this.brightnessBuffer.position(0);
            this.brightnessBuffer.put(r);
            this.brightnessBuffer.put(g);
            this.brightnessBuffer.put(b);
            this.brightnessBuffer.put(a);
        }
    }

    @Redirect(
            method = "renderModel",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/model/ModelBase;render(Lnet/minecraft/entity/Entity;FFFFFF)V"
            )
    )
    private void purefps$batchLivingModelRender(
            net.minecraft.client.model.ModelBase model,
            net.minecraft.entity.Entity entity,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scale
    ) {
        if (model == null) {
            return;
        }
        if (PureFPSConfig.enabled
                && dev.purefps.core.EntityModelBatcher.isBatchableLivingModel(model)
                && dev.purefps.core.EntityModelBatcher.isSupported()) {
            int prevDepth = dev.purefps.core.EntityModelBatcher.getBatchDepth();
            dev.purefps.core.EntityModelBatcher.beginBatch();
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                while (dev.purefps.core.EntityModelBatcher.getBatchDepth() > prevDepth) {
                    dev.purefps.core.EntityModelBatcher.endBatch();
                }
            }
            return;
        }
        // Sécurité si un modèle non-batchable (moddé ou ModelDragon) est imbriqué dans un batch actif
        if (dev.purefps.core.EntityModelBatcher.isBatching()) {
            dev.purefps.core.EntityModelBatcher.flush();
            boolean prevCapturing = dev.purefps.core.EntityModelBatcher.capturing;
            dev.purefps.core.EntityModelBatcher.capturing = false;
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                dev.purefps.core.EntityModelBatcher.capturing = prevCapturing;
            }
            return;
        }
        model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Inject(method = "renderModel", at = @At("RETURN"))
    private void purefps$flushGuardAfterRenderModel(
            T entitylivingbaseIn,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scaleFactor,
            CallbackInfo ci
    ) {
        if (!dev.purefps.core.EntityModelBatcher.isBatching()
                && dev.purefps.core.EntityModelBatcher.hasPendingVerts()) {
            dev.purefps.core.EntityModelBatcher.flush();
        }
    }

    /**
     * @author PureFPS
     * @reason Garde zéro-alloc Forge Specials.Pre/Post, cache DisplayNameCache, et routage sneaking vers FastNametagRenderer
     */
    @Overwrite
    @SuppressWarnings("unchecked")
    public void renderName(T entity, double x, double y, double z) {
        if (entity == null) {
            return;
        }
        long purefps$profStart = LiveFrameProfiler.ENABLED ? LiveFrameProfiler.enterNametagCpu() : 0L;
        try {
        if (purefps$hasSpecialsListeners(true)
                && MinecraftForge.EVENT_BUS.post(
                        new RenderLivingEvent.Specials.Pre<T>(entity, (RendererLivingEntity<T>) (Object) this, x, y, z))) {
            return;
        }
        if (this.canRenderName(entity) && this.renderManager != null && this.renderManager.livingPlayer != null) {
            double distSq = entity.getDistanceSqToEntity(this.renderManager.livingPlayer);
            boolean sneaking = entity.isSneaking();
            float maxRange = sneaking
                    ? RendererLivingEntity.NAME_TAG_RANGE_SNEAK
                    : (float) FastNametagRenderer.resolveEffectiveNametagRange((int) RendererLivingEntity.NAME_TAG_RANGE, false);
            if (distSq < (double) (maxRange * maxRange)
                    && !FastNametagRenderer.isLobbyNpcTagCulled(entity, distSq)) {
                String str = (PureFPSConfig.enabled && entity instanceof MixinBridges.DisplayNameCache)
                        ? ((MixinBridges.DisplayNameCache) entity).purefps$getCachedFormattedDisplayName(
                                FastScoreboardRenderer.getRevisionForTest(),
                                entity.ticksExisted
                        )
                        : entity.getDisplayName().getFormattedText();
                if (str == null) {
                    str = "";
                }
                double adjY = y - (entity.isChild() ? (double) (entity.height / 2.0F) : 0.0D);
                if (sneaking) {
                    if (PureFPSConfig.enabled && (PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)) {
                        FastNametagRenderer.renderSinglePassLabel(
                                entity,
                                str,
                                x,
                                adjY,
                                z,
                                (int) RendererLivingEntity.NAME_TAG_RANGE_SNEAK,
                                this.renderManager,
                                this.getFontRendererFromRenderManager(),
                                true
                        );
                    } else {
                        FontRenderer fr = this.getFontRendererFromRenderManager();
                        if (fr != null) {
                            FastFontBatcher.flushIfPending();
                            GlStateManager.enableAlpha();
                            GlStateManager.alphaFunc(516, 0.1F);
                            GlStateManager.pushMatrix();
                            try {
                                GlStateManager.translate((float) x, (float) adjY + entity.height + 0.5F, (float) z);
                                GL11.glNormal3f(0.0F, 1.0F, 0.0F);
                                GlStateManager.rotate(-this.renderManager.playerViewY, 0.0F, 1.0F, 0.0F);
                                GlStateManager.rotate(this.renderManager.playerViewX, 1.0F, 0.0F, 0.0F);
                                GlStateManager.scale(-0.02666667F, -0.02666667F, 0.02666667F);
                                GlStateManager.translate(0.0F, 9.374999F, 0.0F);
                                GlStateManager.disableLighting();
                                GlStateManager.depthMask(false);
                                GlStateManager.enableBlend();
                                GlStateManager.disableTexture2D();
                                GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
                                int hw = fr.getStringWidth(str) / 2;
                                Tessellator tess = Tessellator.getInstance();
                                WorldRenderer wr = tess.getWorldRenderer();
                                wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
                                wr.pos((double) (-hw - 1), -1.0D, 0.0D).color(0.0F, 0.0F, 0.0F, 0.25F).endVertex();
                                wr.pos((double) (-hw - 1), 8.0D, 0.0D).color(0.0F, 0.0F, 0.0F, 0.25F).endVertex();
                                wr.pos((double) (hw + 1), 8.0D, 0.0D).color(0.0F, 0.0F, 0.0F, 0.25F).endVertex();
                                wr.pos((double) (hw + 1), -1.0D, 0.0D).color(0.0F, 0.0F, 0.0F, 0.25F).endVertex();
                                tess.draw();
                                GlStateManager.enableTexture2D();
                                if (PureFPSConfig.enabled && MashFlags.nametagTextShadow) {
                                    GlStateManager.depthMask(false);
                                    fr.drawStringWithShadow(str, (float) (-hw), 0.0F, 553648127);
                                } else {
                                    GlStateManager.depthMask(true);
                                    fr.drawString(str, -hw, 0, 553648127);
                                }
                            } finally {
                                FastFontBatcher.flushIfPending();
                                GlStateCache.unbindVertexArray();
                                GlStateManager.depthMask(true);
                                GlStateManager.enableTexture2D();
                                GlStateManager.enableLighting();
                                GlStateManager.disableBlend();
                                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                                GlStateManager.popMatrix();
                            }
                        }
                    }
                } else {
                    if (!FastNametagRenderer.isBatchActive()) {
                        GlStateManager.enableAlpha();
                        GlStateManager.alphaFunc(516, 0.1F);
                    }
                    this.renderOffsetLivingLabel(entity, x, adjY, z, str, 0.02666667F, distSq);
                }
            }
        }
        if (purefps$hasSpecialsListeners(false)) {
            MinecraftForge.EVENT_BUS.post(
                    new RenderLivingEvent.Specials.Post<T>(entity, (RendererLivingEntity<T>) (Object) this, x, y, z));
        }
        } finally {
            if (LiveFrameProfiler.ENABLED) {
                LiveFrameProfiler.exitNametagCpu(purefps$profStart);
            }
        }
    }

    @Inject(method = "canRenderName(Lnet/minecraft/entity/EntityLivingBase;)Z", at = @At("HEAD"), cancellable = true)
    private void purefps$showOwnNametagInF5(T entity, CallbackInfoReturnable<Boolean> cir) {
        if (PureFPSConfig.enabled && MashFlags.nametagShowOwnInF5 && entity != null) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && entity == mc.thePlayer && mc.gameSettings != null
                    && mc.gameSettings.thirdPersonView > 0 && !mc.gameSettings.hideGUI && !entity.isSneaking()) {
                cir.setReturnValue(Minecraft.isGuiEnabled());
            }
        }
    }
}
