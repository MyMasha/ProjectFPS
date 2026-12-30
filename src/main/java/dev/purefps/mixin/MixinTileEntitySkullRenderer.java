package dev.purefps.mixin;

import com.mojang.authlib.GameProfile;
import com.mojang.authlib.minecraft.MinecraftProfileTexture;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastSkullCache;
import dev.purefps.core.StaticSkullVbo;
import dev.purefps.core.TileEntityBatcher;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelHumanoidHead;
import net.minecraft.client.model.ModelSkeletonHead;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.client.renderer.tileentity.TileEntitySkullRenderer;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.client.resources.SkinManager;
import net.minecraft.entity.Entity;
import net.minecraft.tileentity.TileEntitySkull;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/**
 * Optimisations complètes de TileEntitySkullRenderer (Hypixel Lobbies, SkyBlock, BedWars) :
 * 1. {@code @Overwrite renderTileEntityAt} zéro-CallbackInfo routant les crânes du monde vers
 *    {@code StaticSkullArena} ({@link StaticSkullVbo#deferWorldSkull}) : 0 equals(), 0 upload/frame.
 * 2. Élimine SkinManager.loadSkinFromCache / loadSkin via {@link FastSkullCache} (paires 2-way alignées).
 * 3. Supprime le CallbackInfo de restauration enableCull() via @Redirect sur popMatrix().
 */
@Mixin(TileEntitySkullRenderer.class)
public abstract class MixinTileEntitySkullRenderer {

    @Shadow
    @Final
    private static ResourceLocation SKELETON_TEXTURES;

    @Shadow
    @Final
    private static ResourceLocation WITHER_SKELETON_TEXTURES;

    @Shadow
    @Final
    private static ResourceLocation ZOMBIE_TEXTURES;

    @Shadow
    @Final
    private static ResourceLocation CREEPER_TEXTURES;

    @Shadow
    public abstract void renderSkull(
            float x,
            float y,
            float z,
            EnumFacing facing,
            float rotationIn,
            int skullType,
            GameProfile profile,
            int destroyStage
    );

    @Unique
    private int purefps$currentDestroyStage = -1;

    /**
     * @author PureFPS
     * @reason Élimine 100 % des allocations CallbackInfo par crâne et soumet vers StaticSkullArena en O(1)
     */
    @Overwrite
    public void renderTileEntityAt(
            TileEntitySkull te,
            double x,
            double y,
            double z,
            float partialTicks,
            int destroyStage
    ) {
        if (te == null) {
            return;
        }
        EnumFacing facing = EnumFacing.getFront(te.getBlockMetadata() & 7);
        float rotDeg = (float) (te.getSkullRotation() * 360) / 16.0F;
        int skullType = te.getSkullType();
        GameProfile profile = te.getPlayerProfile();

        if (destroyStage < 0
                && PureFPSConfig.enabled
                && PureFPSConfig.fastSkullRendering
                && StaticSkullVbo.canDeferSkull()) {
            boolean humanoid = false;
            ResourceLocation texLoc;
            switch (skullType) {
                case 1:
                    texLoc = WITHER_SKELETON_TEXTURES;
                    break;
                case 2:
                    texLoc = ZOMBIE_TEXTURES;
                    humanoid = true;
                    break;
                case 3:
                    humanoid = true;
                    texLoc = (profile != null)
                            ? FastSkullCache.resolveSkullTexture(profile)
                            : DefaultPlayerSkin.getDefaultSkinLegacy();
                    break;
                case 4:
                    texLoc = CREEPER_TEXTURES;
                    break;
                case 0:
                default:
                    texLoc = SKELETON_TEXTURES;
                    break;
            }
            if (texLoc != null) {
                int light = TileEntityBatcher.getCurrentLight();
                BlockPos p = te.getPos();
                if (p != null
                        && Math.abs(((double) p.getX() - TileEntityRendererDispatcher.staticPlayerX) - x) < 1.0E-4D
                        && Math.abs(((double) p.getY() - TileEntityRendererDispatcher.staticPlayerY) - y) < 1.0E-4D
                        && Math.abs(((double) p.getZ() - TileEntityRendererDispatcher.staticPlayerZ) - z) < 1.0E-4D) {
                    if (StaticSkullVbo.deferWorldSkull(te, p.getX(), p.getY(), p.getZ(), facing, rotDeg, humanoid, texLoc, light)) {
                        return;
                    }
                }
                float tx;
                float ty;
                float tz;
                float effRot = rotDeg;
                if (facing == EnumFacing.UP) {
                    tx = (float) x + 0.5F;
                    ty = (float) y;
                    tz = (float) z + 0.5F;
                } else if (facing == EnumFacing.NORTH) {
                    tx = (float) x + 0.5F;
                    ty = (float) y + 0.25F;
                    tz = (float) z + 0.74F;
                } else if (facing == EnumFacing.SOUTH) {
                    tx = (float) x + 0.5F;
                    ty = (float) y + 0.25F;
                    tz = (float) z + 0.26F;
                    effRot = 180.0F;
                } else if (facing == EnumFacing.WEST) {
                    tx = (float) x + 0.74F;
                    ty = (float) y + 0.25F;
                    tz = (float) z + 0.5F;
                    effRot = 270.0F;
                } else {
                    tx = (float) x + 0.26F;
                    ty = (float) y + 0.25F;
                    tz = (float) z + 0.5F;
                    effRot = 90.0F;
                }
                if (StaticSkullVbo.deferSkull(tx, ty, tz, effRot, humanoid, texLoc, light)) {
                    return;
                }
            }
        }

        this.renderSkull((float) x, (float) y, (float) z, facing, rotDeg, skullType, profile, destroyStage);
    }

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

    @Redirect(
            method = "renderSkull",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/GlStateManager;popMatrix()V",
                    ordinal = 0
            )
    )
    private void purefps$restoreCullAndPopMatrix() {
        GlStateManager.enableCull();
        GlStateManager.popMatrix();
    }
}
