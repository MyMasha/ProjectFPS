package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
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
import org.lwjgl.opengl.GL11;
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
    protected static ResourceLocation ENCHANTED_ITEM_GLINT_RES;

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

    // Tampons zéro-allocation pour grouper les 4 slots d'armure (4 = casque, 3 = plastron, 2 = jambières, 1 = bottes)
    @Unique
    private final int[] purefps$l1Slots = new int[4];
    @Unique
    private final ModelBase[] purefps$l1Models = new ModelBase[4];
    @Unique
    private final ResourceLocation[] purefps$l1Tex = new ResourceLocation[4];
    @Unique
    private final boolean[] purefps$l1Dyed = new boolean[4];
    @Unique
    private final boolean[] purefps$l1Glint = new boolean[4];
    @Unique
    private final boolean[] purefps$l1Batchable = new boolean[4];
    @Unique
    private final boolean[] purefps$l1Done = new boolean[4];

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

    @Inject(method = "shouldCombineTextures", at = @At("HEAD"), cancellable = true)
    private void purefps$tintArmorOnHit(CallbackInfoReturnable<Boolean> cir) {
        if (PureFPSConfig.enabled && MashFlags.hitColorEnabled && MashFlags.hitColorTintArmor) {
            cir.setReturnValue(true);
        }
    }

    @Unique
    private void purefps$applyGlintLod(EntityLivingBase entity) {
        this.purefps$overrodeSkipGlint = false;
        if (!PureFPSConfig.enabled
                || !MashFlags.armorGlintLimitEnabled
                || this.skipRenderGlint
                || entity == null) {
            return;
        }
        double distSq = RenderContexts.getViewerDistSqForLayer(entity);
        if (distSq < 0.0D) {
            return;
        }
        if (distSq > MashFlags.armorGlintMaxDistSq) {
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
            boolean hasBatchableGlint = false;
            for (int idx = 0; idx < 4; idx++) {
                int slot = 4 - idx;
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
                boolean isLeggings = (slot == 2);
                boolean dyed = itemArmor.getColor(stack) != -1;
                boolean batchable = EntityModelBatcher.isBatchableLivingModel(model);
                boolean glint = !this.skipRenderGlint && stack.hasEffect();
                ResourceLocation tex = (!dyed && batchable)
                        ? this.getArmorResource(entity, stack, isLeggings ? 2 : 1, null)
                        : null;
                this.purefps$l1Slots[count] = slot;
                this.purefps$l1Models[count] = model;
                this.purefps$l1Tex[count] = tex;
                this.purefps$l1Dyed[count] = dyed;
                this.purefps$l1Glint[count] = glint;
                this.purefps$l1Batchable[count] = batchable;
                this.purefps$l1Done[count] = false;
                if (glint && batchable) {
                    hasBatchableGlint = true;
                }
                count++;
            }

            // Passe 1 : regroupe les slots non teintés partageant la même texture en un seul batch GPU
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

            // Passe 2 : armures teintées (cuir + overlay) ou modèles moddés non-batchables via le chemin vanilla (sans glint)
            boolean savedSkipGlint = this.skipRenderGlint;
            try {
                this.skipRenderGlint = true;
                for (int i = 0; i < count; i++) {
                    if (!this.purefps$l1Done[i]) {
                        this.purefps$l1Done[i] = true;
                        this.renderLayer(entity, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale, this.purefps$l1Slots[i]);
                    }
                }
            } finally {
                this.skipRenderGlint = savedSkipGlint;
            }

            // Passe 3 : reflets d'enchantement fusionnés (1 upload CPU->GPU, 2 draws au lieu de jusqu'à 8)
            boolean fallbackBatchableGlint = false;
            if (hasBatchableGlint) {
                int glintVerts;
                int prevDepth = EntityModelBatcher.getBatchDepth();
                EntityModelBatcher.beginBatch();
                try {
                    for (int i = 0; i < count; i++) {
                        if (this.purefps$l1Glint[i] && this.purefps$l1Batchable[i]) {
                            T modelI = (T) this.purefps$l1Models[i];
                            this.setModelPartVisible(modelI, this.purefps$l1Slots[i]);
                            modelI.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
                        }
                    }
                    glintVerts = EntityModelBatcher.endBatchAndUploadSlice();
                } catch (RuntimeException | Error t) {
                    while (EntityModelBatcher.getBatchDepth() > prevDepth) {
                        EntityModelBatcher.abortBatch();
                    }
                    throw t;
                } finally {
                    while (EntityModelBatcher.getBatchDepth() > prevDepth) {
                        EntityModelBatcher.abortBatch();
                    }
                }

                if (glintVerts > 0) {
                    float glintTime = (float) entity.ticksExisted + partialTicks;
                    this.renderer.bindTexture(ENCHANTED_ITEM_GLINT_RES);
                    GlStateManager.enableBlend();
                    GlStateManager.depthFunc(GL11.GL_EQUAL);
                    GlStateManager.depthMask(false);
                    GlStateManager.color(0.5F, 0.5F, 0.5F, 1.0F);
                    GlStateManager.disableLighting();
                    GlStateManager.blendFunc(GL11.GL_SRC_COLOR, GL11.GL_ONE);
                    float f7 = 0.76F;
                    GlStateManager.color(0.5F * f7, 0.25F * f7, 0.8F * f7, 1.0F);
                    try {
                        for (int pass = 0; pass < 2; pass++) {
                            GlStateManager.matrixMode(GL11.GL_TEXTURE);
                            GlStateManager.loadIdentity();
                            float texScale = 0.33333334F;
                            GlStateManager.scale(texScale, texScale, texScale);
                            GlStateManager.rotate(30.0F - (float) pass * 60.0F, 0.0F, 0.0F, 1.0F);
                            GlStateManager.translate(0.0F, glintTime * (0.001F + (float) pass * 0.003F) * 20.0F, 0.0F);
                            GlStateManager.matrixMode(GL11.GL_MODELVIEW);
                            EntityModelBatcher.drawLastSlice();
                        }
                    } finally {
                        EntityModelBatcher.clearLastSlice();
                        GlStateManager.matrixMode(GL11.GL_TEXTURE);
                        GlStateManager.loadIdentity();
                        GlStateManager.matrixMode(GL11.GL_MODELVIEW);
                        GlStateManager.enableLighting();
                        GlStateManager.depthMask(true);
                        GlStateManager.depthFunc(GL11.GL_LEQUAL);
                        GlStateManager.disableBlend();
                        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                    }
                } else if (glintVerts < 0) {
                    fallbackBatchableGlint = true;
                }
            }

            // Fallback glint vanilla pour les modèles moddés non-batchables (ou overflow de slice)
            for (int i = 0; i < count; i++) {
                if (this.purefps$l1Glint[i] && (!this.purefps$l1Batchable[i] || fallbackBatchableGlint)) {
                    T modelI = (T) this.purefps$l1Models[i];
                    this.setModelPartVisible(modelI, this.purefps$l1Slots[i]);
                    this.renderGlint(entity, modelI, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch, scale);
                }
            }
        } finally {
            for (int k = 0; k < 4; k++) {
                this.purefps$l1Models[k] = null;
                this.purefps$l1Tex[k] = null;
                this.purefps$l1Done[k] = false;
                this.purefps$l1Glint[k] = false;
                this.purefps$l1Batchable[k] = false;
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
