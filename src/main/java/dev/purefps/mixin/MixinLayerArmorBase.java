package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastArmorCache;
import dev.purefps.core.RenderContexts;
import dev.purefps.module.MashFlags;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Optimisations majeures du rendu d'armures sur les joueurs et entités (LayerArmorBase) :
 * 1. Table O(1) FastArmorCache : élimine les 4 à 8 appels String.format() + HashMap.get() par joueur équipé à chaque frame.
 * 2. Fusion des slots layer_1 (casque 4, plastron 3, bottes 1) partageant la même texture en UN SEUL batch GPU.
 * 3. LOD du reflet d'enchantement d'armure (skipRenderGlint) au-delà de 18m (FPS) / 32m (Équilibré).
 * 4. Batching des passes renderLayer (layer_2 / fallback) et renderGlint (après transform GL_TEXTURE).
 */
@Mixin(LayerArmorBase.class)
public abstract class MixinLayerArmorBase<T extends ModelBase> {

    @Shadow
    @Final
    private RendererLivingEntity<?> renderer;

    @Shadow
    private float alpha;

    @Shadow
    private float colorR;

    @Shadow
    private float colorG;

    @Shadow
    private float colorB;

    @Shadow
    private boolean skipRenderGlint;

    @Shadow
    public abstract ItemStack getCurrentArmor(EntityLivingBase entitylivingbaseIn, int armorSlot);

    @Shadow
    public abstract T getArmorModel(int armorSlot);

    @Shadow
    protected abstract void setModelPartVisible(T model, int armorSlot);

    @Shadow(remap = false)
    protected abstract T getArmorModelHook(EntityLivingBase entity, ItemStack itemStack, int slot, T model);

    @Shadow(remap = false)
    public abstract ResourceLocation getArmorResource(Entity entity, ItemStack stack, int slot, String type);

    @Shadow
    private void renderLayer(
            EntityLivingBase entitylivingbaseIn,
            float p_177182_2_,
            float p_177182_3_,
            float partialTicks,
            float p_177182_5_,
            float p_177182_6_,
            float p_177182_7_,
            float scale,
            int armorSlot
    ) {
    }

    @Shadow
    private void renderGlint(
            EntityLivingBase entitylivingbaseIn,
            T modelbaseIn,
            float p_177183_3_,
            float p_177183_4_,
            float partialTicks,
            float p_177183_6_,
            float p_177183_7_,
            float p_177183_8_,
            float scale
    ) {
    }

    @Unique
    private boolean purefps$prevSkipGlint = false;
    @Unique
    private boolean purefps$overrodeSkipGlint = false;
    @Unique
    private boolean purefps$inMergedLayer = false;

    // Tampons zéro-allocation pour grouper les 3 slots layer_1 (4 = casque, 3 = plastron, 1 = bottes)
    @Unique
    private final int[] purefps$l1Slots = new int[3];
    @Unique
    private final ModelBase[] purefps$l1Models = new ModelBase[3];
    @Unique
    private final ResourceLocation[] purefps$l1Tex = new ResourceLocation[3];
    @Unique
    private final boolean[] purefps$l1Dyed = new boolean[3];
    @Unique
    private final boolean[] purefps$l1Glint = new boolean[3];
    @Unique
    private final boolean[] purefps$l1Done = new boolean[3];

    @Inject(
            method = "getArmorResource(Lnet/minecraft/entity/Entity;Lnet/minecraft/item/ItemStack;ILjava/lang/String;)Lnet/minecraft/util/ResourceLocation;",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private void purefps$fastVanillaArmorResource(
            Entity entity,
            ItemStack stack,
            int slot,
            String type,
            CallbackInfoReturnable<ResourceLocation> cir
    ) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastItemRender) {
            ResourceLocation cached = FastArmorCache.lookupVanillaArmor(stack, slot, type);
            if (cached != null) {
                cir.setReturnValue(cached);
            }
        }
    }

    @Unique
    private void purefps$applyGlintLod(EntityLivingBase entity) {
        this.purefps$overrodeSkipGlint = false;
        if (!PureFPSConfig.enabled
                || (!PureFPSConfig.limitDistantGlint && !MashFlags.armorGlintLimitEnabled)
                || this.skipRenderGlint
                || entity == null) {
            return;
        }
        double distSq = RenderContexts.getViewerDistSqForLayer(entity);
        if (distSq < 0.0D) {
            return;
        }
        double maxDistSq = MashFlags.armorGlintLimitEnabled
                ? MashFlags.armorGlintMaxDistSq
                : ((PureFPSConfig.activeProfile == PureFPSProfile.FPS) ? 324.0D : 1024.0D);
        if (distSq > maxDistSq) {
            this.purefps$prevSkipGlint = this.skipRenderGlint;
            this.skipRenderGlint = true;
            this.purefps$overrodeSkipGlint = true;
        }
    }

    @Unique
    private void purefps$restoreGlintLod() {
        if (this.purefps$overrodeSkipGlint) {
            this.skipRenderGlint = this.purefps$prevSkipGlint;
            this.purefps$overrodeSkipGlint = false;
        }
    }

    @SuppressWarnings("unchecked")
    @Inject(method = "doRenderLayer", at = @At("HEAD"), cancellable = true)
    private void purefps$beginDistantArmorGlintLodAndMerge(
            EntityLivingBase entity,
            float limbSwing,
            float limbSwingAmount,
            float partialTicks,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scale,
            CallbackInfo ci
    ) {
        this.purefps$applyGlintLod(entity);

        if (!PureFPSConfig.enabled
                || entity == null
                || this.renderer == null
                || this.purefps$inMergedLayer
                || EntityModelBatcher.isBatching()
                || !EntityModelBatcher.isSupported()) {
            return;
        }

        this.purefps$inMergedLayer = true;
        ci.cancel();
        try {
            int count = 0;
            for (int idx = 0; idx < 3; idx++) {
                int slot = (idx == 0) ? 4 : ((idx == 1) ? 3 : 1);
                ItemStack stack = this.getCurrentArmor(entity, slot);
                if (stack == null || !(stack.getItem() instanceof ItemArmor)) {
                    continue;
                }
                ItemArmor itemArmor = (ItemArmor) stack.getItem();
                T model = this.getArmorModel(slot);
                if (model == null) {
                    continue;
                }
                model.setModelAttributes(this.renderer.getMainModel());
                model.setLivingAnimations(entity, limbSwing, limbSwingAmount, partialTicks);
                model = this.getArmorModelHook(entity, stack, slot, model);
                if (model == null) {
                    continue;
                }
                boolean dyed = itemArmor.getColor(stack) != -1;
                boolean batchable = EntityModelBatcher.isBatchableLivingModel(model);
                ResourceLocation tex = (!dyed && batchable)
                        ? this.getArmorResource(entity, stack, 1, null)
                        : null;
                this.purefps$l1Slots[count] = slot;
                this.purefps$l1Models[count] = model;
                this.purefps$l1Tex[count] = tex;
                this.purefps$l1Dyed[count] = dyed;
                this.purefps$l1Glint[count] = !this.skipRenderGlint && stack.hasEffect();
                this.purefps$l1Done[count] = false;
                count++;
            }

            // Passe 1 : regroupe les slots layer_1 non teintés partageant la même texture en un seul batch GPU
            for (int i = 0; i < count; i++) {
                if (this.purefps$l1Done[i] || this.purefps$l1Dyed[i] || this.purefps$l1Tex[i] == null) {
                    continue;
                }
                ResourceLocation groupTex = this.purefps$l1Tex[i];
                this.renderer.bindTexture(groupTex);
                GlStateManager.color(this.colorR, this.colorG, this.colorB, this.alpha);
                int prevDepth = EntityModelBatcher.getBatchDepth();
                EntityModelBatcher.beginBatch();
                try {
                    for (int j = i; j < count; j++) {
                        if (this.purefps$l1Done[j] || this.purefps$l1Dyed[j]) {
                            continue;
                        }
                        ResourceLocation texJ = this.purefps$l1Tex[j];
                        if (texJ != null && (texJ == groupTex || texJ.equals(groupTex))) {
                            this.purefps$l1Done[j] = true;
                            T modelJ = (T) this.purefps$l1Models[j];
                            this.setModelPartVisible(modelJ, this.purefps$l1Slots[j]);
                            modelJ.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
                        }
                    }
                } finally {
                    while (EntityModelBatcher.getBatchDepth() > prevDepth) {
                        EntityModelBatcher.endBatch();
                    }
                }
            }

            // Passe 2 : armures teintées (cuir + overlay) ou modèles moddés non-batchables via le chemin vanilla
            for (int i = 0; i < count; i++) {
                if (!this.purefps$l1Done[i]) {
                    this.purefps$l1Done[i] = true;
                    this.purefps$l1Glint[i] = false;
                    this.renderLayer(entity, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale, this.purefps$l1Slots[i]);
                }
            }

            // Passe 3 : reflets d'enchantement APRÈS endBatch() pour préserver les transforms GL_TEXTURE
            for (int i = 0; i < count; i++) {
                if (this.purefps$l1Glint[i]) {
                    T modelI = (T) this.purefps$l1Models[i];
                    this.setModelPartVisible(modelI, this.purefps$l1Slots[i]);
                    this.renderGlint(entity, modelI, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale);
                }
            }

            // Passe 4 : jambières (layer_2)
            this.renderLayer(entity, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale, 2);
        } finally {
            for (int k = 0; k < 3; k++) {
                this.purefps$l1Models[k] = null;
                this.purefps$l1Tex[k] = null;
                this.purefps$l1Done[k] = false;
                this.purefps$l1Glint[k] = false;
            }
            this.purefps$inMergedLayer = false;
            this.purefps$restoreGlintLod();
        }
    }

    @Redirect(
            method = "renderLayer",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/model/ModelBase;render(Lnet/minecraft/entity/Entity;FFFFFF)V"
            )
    )
    private void purefps$batchArmorModelRender(
            ModelBase model,
            Entity entity,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scale
    ) {
        this.purefps$invokeModelRenderBatched(model, entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Redirect(
            method = "renderGlint",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/model/ModelBase;render(Lnet/minecraft/entity/Entity;FFFFFF)V"
            )
    )
    private void purefps$batchArmorGlintRender(
            ModelBase model,
            Entity entity,
            float limbSwing,
            float limbSwingAmount,
            float ageInTicks,
            float netHeadYaw,
            float headPitch,
            float scale
    ) {
        this.purefps$invokeModelRenderBatched(model, entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Unique
    private void purefps$invokeModelRenderBatched(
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
        if (PureFPSConfig.enabled
                && EntityModelBatcher.isBatchableLivingModel(model)
                && EntityModelBatcher.isSupported()) {
            int prevDepth = EntityModelBatcher.getBatchDepth();
            EntityModelBatcher.beginBatch();
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                while (EntityModelBatcher.getBatchDepth() > prevDepth) {
                    EntityModelBatcher.endBatch();
                }
            }
            return;
        }
        if (EntityModelBatcher.isBatching()) {
            EntityModelBatcher.flush();
            boolean prevCapturing = EntityModelBatcher.capturing;
            EntityModelBatcher.capturing = false;
            try {
                model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
            } finally {
                EntityModelBatcher.capturing = prevCapturing;
            }
            return;
        }
        model.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
    }

    @Inject(method = "doRenderLayer", at = @At("RETURN"))
    private void purefps$endDistantArmorGlintLod(
            EntityLivingBase entity,
            float p_177141_2_,
            float p_177141_3_,
            float partialTicks,
            float p_177141_5_,
            float p_177141_6_,
            float p_177141_7_,
            float scale,
            CallbackInfo ci
    ) {
        this.purefps$restoreGlintLod();
    }
}
