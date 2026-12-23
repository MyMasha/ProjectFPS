package dev.purefps.mixin;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastSkullCache;
import dev.purefps.core.StaticSkullVbo;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelHumanoidHead;
import net.minecraft.client.model.ModelSkeletonHead;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.tileentity.TileEntitySkullRenderer;
import net.minecraft.client.resources.SkinManager;
import net.minecraft.entity.Entity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/**
 * Élimine le goulot massif de SkinManager.loadSkinFromCache + SkinManager.loadSkin (Guava LoadingCache +
 * FilenameUtils.getBaseName + StringBuilder + new ResourceLocation + TextureManager.getTexture) exécuté
 * à chaque frame sur chaque crâne custom sur Hypixel (lobbies, SkyBlock, BedWars, menus).
 * Utilise des @Redirect chirurgicaux zéro-allocation (aucun @Overwrite) + restauration propre de GlStateManager.enableCull().
 */
@Mixin(TileEntitySkullRenderer.class)
public abstract class MixinTileEntitySkullRenderer {

    @Unique
    private int purefps$currentDestroyStage = -1;

    @Inject(method = "renderSkull", at = @At("HEAD"))
    private void purefps$captureDestroyStage(
            float x,
            float y,
            float z,
            EnumFacing facing,
            float rotationIn,
            int skullType,
            GameProfile profile,
            int destroyStage,
            CallbackInfo ci
    ) {
        this.purefps$currentDestroyStage = destroyStage;
    }

    @Inject(method = "renderSkull", at = @At("RETURN"))
    private void purefps$resetDestroyStage(
            float x,
            float y,
            float z,
            EnumFacing facing,
            float rotationIn,
            int skullType,
            GameProfile profile,
            int destroyStage,
            CallbackInfo ci
    ) {
        this.purefps$currentDestroyStage = -1;
    }

    @Redirect(
            method = "renderSkull",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/resources/SkinManager;loadSkinFromCache(Lcom/mojang/authlib/GameProfile;)Ljava/util/Map;"
            )
    )
    private Map<MinecraftProfileTexture.Type, MinecraftProfileTexture> purefps$redirectSkullCacheLookup(
            SkinManager skinManager, GameProfile profile) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastSkullRendering) {
            return FastSkullCache.beginFastSkullLookup(profile);
        }
        return skinManager != null ? skinManager.loadSkinFromCache(profile) : java.util.Collections.<MinecraftProfileTexture.Type, MinecraftProfileTexture>emptyMap();
    }

    @Redirect(
            method = "renderSkull",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/resources/SkinManager;loadSkin(Lcom/mojang/authlib/minecraft/MinecraftProfileTexture;Lcom/mojang/authlib/minecraft/MinecraftProfileTexture$Type;)Lnet/minecraft/util/ResourceLocation;"
            )
    )
    private ResourceLocation purefps$redirectSkullLoadSkin(
            SkinManager skinManager, MinecraftProfileTexture texture, MinecraftProfileTexture.Type type) {
        if (texture == FastSkullCache.SENTINEL_TEXTURE) {
            return FastSkullCache.consumeFastSkullTexture();
        }
        return skinManager != null ? skinManager.loadSkin(texture, type) : null;
    }

    @Redirect(
            method = "renderSkull",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/model/ModelBase;render(Lnet/minecraft/entity/Entity;FFFFFF)V"
            )
    )
    private void purefps$batchSkullModel(
            ModelBase model,
            Entity entity,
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
        Class<?> modelClass = model.getClass();
        boolean isVanillaSkullModel = modelClass == ModelSkeletonHead.class || modelClass == ModelHumanoidHead.class;
        if (PureFPSConfig.enabled
                && PureFPSConfig.fastSkullRendering
                && this.purefps$currentDestroyStage < 0
                && isVanillaSkullModel
                && entity == null
                && headPitch == 0.0F
                && scale == 0.0625F
                && StaticSkullVbo.tryDrawStaticSkull(modelClass == ModelHumanoidHead.class, netHeadYaw)) {
            return;
        }
        if (PureFPSConfig.enabled
                && isVanillaSkullModel
                && EntityModelBatcher.isSupported()
                && EntityModelBatcher.isBatchableLivingModel(model)) {
            EntityModelBatcher.beginBatch();
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                EntityModelBatcher.endBatch();
            }
            return;
        }
        model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Inject(
            method = "renderSkull",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GlStateManager;popMatrix()V",
                    ordinal = 0
            )
    )
    private void purefps$restoreCullAfterSkull(
            float x,
            float y,
            float z,
            EnumFacing facing,
            float rotationIn,
            int skullType,
            GameProfile profile,
            int destroyStage,
            CallbackInfo ci
    ) {
        GlStateManager.enableCull();
    }
}
