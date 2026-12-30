package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import net.minecraft.client.entity.AbstractClientPlayer;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelPlayer;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.entity.RenderPlayer;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.entity.Entity;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.client.event.RenderPlayerEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.Event;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.lang.reflect.Field;

/**
 * Optimisation du rendu des autres joueurs (RenderPlayer) :
 * 1. Garde zéro-allocation ListenerList sur RenderPlayerEvent.Pre et RenderPlayerEvent.Post (évite 2 allocations + EventBus.post par joueur/frame quand 0 listener).
 * 2. LOD des 6 boîtes de seconde couche de skin (veste, manches, jambes, chapeau) au-delà de 24 blocs (FPS) ou 36 blocs (Équilibré).
 */
@Mixin(RenderPlayer.class)
public abstract class MixinRenderPlayer extends RendererLivingEntity<AbstractClientPlayer> {

    @Unique
    private static boolean purefps$eventBusResolved = false;

    @Unique
    private static int purefps$eventBusId = -1;

    @Unique
    private static ListenerList purefps$playerPreList = null;

    @Unique
    private static ListenerList purefps$playerPostList = null;

    @Unique
    private static RenderPlayerEvent.Pre purefps$sentinelPlayerPre = null;

    @Unique
    private static RenderPlayerEvent.Post purefps$sentinelPlayerPost = null;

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
    private static RenderPlayerEvent.Pre purefps$getPlayerPreSentinel() {
        RenderPlayerEvent.Pre s = purefps$sentinelPlayerPre;
        if (s == null) {
            s = purefps$allocateViaUnsafe(RenderPlayerEvent.Pre.class);
            if (s == null) {
                s = new RenderPlayerEvent.Pre(null, null, 0.0F, 0.0D, 0.0D, 0.0D);
            }
            purefps$sentinelPlayerPre = s;
        }
        return s;
    }

    @Unique
    private static RenderPlayerEvent.Post purefps$getPlayerPostSentinel() {
        RenderPlayerEvent.Post s = purefps$sentinelPlayerPost;
        if (s == null) {
            s = purefps$allocateViaUnsafe(RenderPlayerEvent.Post.class);
            if (s == null) {
                s = new RenderPlayerEvent.Post(null, null, 0.0F, 0.0D, 0.0D, 0.0D);
            }
            purefps$sentinelPlayerPost = s;
        }
        return s;
    }

    @Shadow
    public abstract ModelPlayer getMainModel();

    @Unique
    private double purefps$currentRenderDistSq = -1.0D;

    @Unique
    private double purefps$prevRenderDistSq = -1.0D;

    protected MixinRenderPlayer(RenderManager renderManagerIn, ModelBase modelBaseIn, float shadowSizeIn) {
        super(renderManagerIn, modelBaseIn, shadowSizeIn);
    }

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
    private static boolean purefps$hasPlayerListeners(boolean pre) {
        int busId = purefps$resolveEventBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList list = pre ? purefps$playerPreList : purefps$playerPostList;
            if (list == null) {
                list = pre
                        ? new RenderPlayerEvent.Pre(null, null, 0.0F, 0.0D, 0.0D, 0.0D).getListenerList()
                        : new RenderPlayerEvent.Post(null, null, 0.0F, 0.0D, 0.0D, 0.0D).getListenerList();
                if (pre) {
                    purefps$playerPreList = list;
                } else {
                    purefps$playerPostList = list;
                }
            }
            return list.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/client/renderer/entity/RenderPlayer;FDDD)Lnet/minecraftforge/client/event/RenderPlayerEvent$Pre;",
                    remap = false
            )
    )
    private RenderPlayerEvent.Pre purefps$zeroAllocPlayerPreEvent(
            EntityPlayer player, RenderPlayer renderer, float partialTick, double x, double y, double z
    ) {
        if (PureFPSConfig.enabled && !purefps$hasPlayerListeners(true)) {
            return purefps$getPlayerPreSentinel();
        }
        return new RenderPlayerEvent.Pre(player, renderer, partialTick, x, y, z);
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V",
            at = @At(
                    value = "NEW",
                    target = "(Lnet/minecraft/entity/player/EntityPlayer;Lnet/minecraft/client/renderer/entity/RenderPlayer;FDDD)Lnet/minecraftforge/client/event/RenderPlayerEvent$Post;",
                    remap = false
            )
    )
    private RenderPlayerEvent.Post purefps$zeroAllocPlayerPostEvent(
            EntityPlayer player, RenderPlayer renderer, float partialTick, double x, double y, double z
    ) {
        if (PureFPSConfig.enabled && !purefps$hasPlayerListeners(false)) {
            return purefps$getPlayerPostSentinel();
        }
        return new RenderPlayerEvent.Post(player, renderer, partialTick, x, y, z);
    }

    @Redirect(
            method = "doRender(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraftforge/fml/common/eventhandler/EventBus;post(Lnet/minecraftforge/fml/common/eventhandler/Event;)Z",
                    remap = false
            )
    )
    private boolean purefps$skipNullPlayerEventPost(EventBus bus, Event event) {
        if (event == null || event == purefps$sentinelPlayerPre || event == purefps$sentinelPlayerPost) {
            return false;
        }
        return bus.post(event);
    }

    @Inject(method = "doRender(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V", at = @At("HEAD"))
    private void purefps$beginPlayerRenderDist(
            AbstractClientPlayer entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci
    ) {
        this.purefps$prevRenderDistSq = this.purefps$currentRenderDistSq;
        this.purefps$currentRenderDistSq = x * x + y * y + z * z;
    }

    @Inject(method = "doRender(Lnet/minecraft/client/entity/AbstractClientPlayer;DDDFF)V", at = @At("RETURN"))
    private void purefps$endPlayerRenderDist(
            AbstractClientPlayer entity, double x, double y, double z, float entityYaw, float partialTicks, CallbackInfo ci
    ) {
        this.purefps$currentRenderDistSq = this.purefps$prevRenderDistSq;
        this.purefps$prevRenderDistSq = -1.0D;
    }

    @Inject(method = "setModelVisibilities", at = @At("RETURN"))
    private void purefps$applyDistantPlayerWearLod(AbstractClientPlayer clientPlayer, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastPlayerRendering || clientPlayer == null || clientPlayer.isSpectator()) {
            return;
        }
        Entity viewer = this.renderManager != null ? this.renderManager.livingPlayer : null;
        if (viewer == null || viewer == clientPlayer) {
            return;
        }
        double distSq = this.purefps$currentRenderDistSq;
        if (distSq < 0.0D || !Double.isFinite(distSq)) {
            distSq = viewer.getDistanceSqToEntity(clientPlayer);
        }
        double wearCutoffSq = (PureFPSConfig.activeProfile == PureFPSProfile.FPS)
                ? Math.min(576.0D, dev.purefps.module.MashFlags.playerDetailDistSq)
                : dev.purefps.module.MashFlags.playerDetailDistSq;
        if (distSq > wearCutoffSq) {
            ModelPlayer mp = this.getMainModel();
            if (mp != null) {
                if (mp.bipedBodyWear != null) mp.bipedBodyWear.showModel = false;
                if (mp.bipedLeftLegwear != null) mp.bipedLeftLegwear.showModel = false;
                if (mp.bipedRightLegwear != null) mp.bipedRightLegwear.showModel = false;
                if (mp.bipedLeftArmwear != null) mp.bipedLeftArmwear.showModel = false;
                if (mp.bipedRightArmwear != null) mp.bipedRightArmwear.showModel = false;
                if (distSq > wearCutoffSq * 1.5D && mp.bipedHeadwear != null) {
                    mp.bipedHeadwear.showModel = false;
                }
            }
        }
    }
}
