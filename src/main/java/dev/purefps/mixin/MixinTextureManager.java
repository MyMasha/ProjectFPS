package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.SimpleTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Arrays;
import java.util.Map;

/**
 * Optimisation matérielle de TextureManager.bindTexture :
 * - Cache 1 024 entrées en paires 2-way disjointes indexées par {@code ResourceLocation.hashCode()}
 *   (fast-path identité {@code ==} puis repli {@code equals()} pour les instances fraîchement allouées).
 * - Invalidation ciblée uniquement sur les 2 slots {@code [s0, s1]} dans loadTexture/deleteTexture
 *   (Arrays.fill conservé uniquement lors de onResourceManagerReload).
 * - Fallback TextureUtil.missingTexture si loadTexture retourne false.
 */
@Mixin(TextureManager.class)
public abstract class MixinTextureManager {

    @Shadow
    @Final
    private Map<ResourceLocation, ITextureObject> mapTextureObjects;

    @Shadow
    public abstract boolean loadTexture(ResourceLocation textureLocation, ITextureObject textureObj);

    @Unique
    private static final int PUREFPS_TEX_CACHE_SIZE = 1024;
    @Unique
    private static final int PUREFPS_TEX_CACHE_MASK = PUREFPS_TEX_CACHE_SIZE - 1;
    @Unique
    private final ResourceLocation[] purefps$cacheKeys = new ResourceLocation[PUREFPS_TEX_CACHE_SIZE];
    @Unique
    private final ITextureObject[] purefps$cacheVals = new ITextureObject[PUREFPS_TEX_CACHE_SIZE];

    @Unique
    private static int purefps$slot0(ResourceLocation resource) {
        int h = resource.hashCode();
        return ((h ^ (h >>> 10)) & PUREFPS_TEX_CACHE_MASK) & ~1;
    }

    /**
     * @author MashClient
     * @reason Court-circuite le hachage HashMap répétitif de bindTexture via cache 1 024 entrées 2-way O(1)
     */
    @Overwrite
    public void bindTexture(ResourceLocation resource) {
        if (resource == null) {
            return;
        }
        int s0 = purefps$slot0(resource);
        int s1 = s0 | 1;

        if (PureFPSConfig.enabled) {
            ResourceLocation k0 = this.purefps$cacheKeys[s0];
            if (k0 == resource) {
                ITextureObject t0 = this.purefps$cacheVals[s0];
                if (t0 != null) {
                    GlStateManager.bindTexture(t0.getGlTextureId());
                    return;
                }
            }
            ResourceLocation k1 = this.purefps$cacheKeys[s1];
            if (k1 == resource) {
                ITextureObject t1 = this.purefps$cacheVals[s1];
                if (t1 != null) {
                    GlStateManager.bindTexture(t1.getGlTextureId());
                    return;
                }
            }
            if (k0 != null && k0.equals(resource)) {
                ITextureObject t0 = this.purefps$cacheVals[s0];
                if (t0 != null) {
                    GlStateManager.bindTexture(t0.getGlTextureId());
                    return;
                }
            }
            if (k1 != null && k1.equals(resource)) {
                ITextureObject t1 = this.purefps$cacheVals[s1];
                if (t1 != null) {
                    GlStateManager.bindTexture(t1.getGlTextureId());
                    return;
                }
            }
        }

        if (this.mapTextureObjects == null) {
            return;
        }
        ITextureObject tex = this.mapTextureObjects.get(resource);
        if (tex == null) {
            tex = new SimpleTexture(resource);
            if (!this.loadTexture(resource, tex)) {
                ITextureObject fallback = this.mapTextureObjects.get(resource);
                tex = fallback != null ? fallback : TextureUtil.missingTexture;
            }
        }
        if (tex == null) {
            return;
        }
        ResourceLocation cur0 = this.purefps$cacheKeys[s0];
        if (cur0 != null && cur0 != resource && !cur0.equals(resource)) {
            this.purefps$cacheKeys[s1] = cur0;
            this.purefps$cacheVals[s1] = this.purefps$cacheVals[s0];
        }
        this.purefps$cacheKeys[s0] = resource;
        this.purefps$cacheVals[s0] = tex;
        GlStateManager.bindTexture(tex.getGlTextureId());
    }

    @Unique
    private void purefps$invalidatePair(ResourceLocation resource) {
        if (resource == null) {
            return;
        }
        int s0 = purefps$slot0(resource);
        int s1 = s0 | 1;
        this.purefps$cacheKeys[s0] = null;
        this.purefps$cacheVals[s0] = null;
        this.purefps$cacheKeys[s1] = null;
        this.purefps$cacheVals[s1] = null;
    }

    @Unique
    private void purefps$clearIdentityCache() {
        Arrays.fill(this.purefps$cacheKeys, null);
        Arrays.fill(this.purefps$cacheVals, null);
    }

    @Inject(method = "loadTexture", at = @At("HEAD"))
    private void purefps$invalidateMruOnLoad(
            ResourceLocation textureLocation,
            ITextureObject textureObj,
            CallbackInfoReturnable<Boolean> cir
    ) {
        this.purefps$invalidatePair(textureLocation);
    }

    @Inject(method = "deleteTexture", at = @At("HEAD"))
    private void purefps$invalidateMruOnDelete(ResourceLocation textureLocation, CallbackInfo ci) {
        this.purefps$invalidatePair(textureLocation);
    }

    @Inject(method = "onResourceManagerReload", at = @At("HEAD"))
    private void purefps$invalidateMruOnReload(IResourceManager resourceManager, CallbackInfo ci) {
        this.purefps$clearIdentityCache();
    }
}
