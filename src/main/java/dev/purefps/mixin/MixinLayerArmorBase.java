package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.FastArmorCache;
import dev.purefps.core.RenderContexts;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.model.ModelBase;
import net.minecraft.client.model.ModelBiped;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.entity.RendererLivingEntity;
import net.minecraft.client.renderer.entity.layers.LayerArmorBase;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.item.ItemArmor;
import net.minecraft.item.ItemStack;
import net.minecraft.util.MathHelper;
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
    @Unique
    private final float[] purefps$entityTransform = new float[5];
    @Unique
    private final ResourceLocation[] purefps$subTex = new ResourceLocation[8];
    @Unique
    private final int[] purefps$subTexId = new int[8];
    @Unique
    private final int[] purefps$subFirstVert = new int[8];
    @Unique
    private final int[] purefps$subVertCount = new int[8];
    @Unique
    private final boolean[] purefps$subGlint = new boolean[8];

    @Unique
    private static int purefps$packArmorPoseFlags(ModelBase model, EntityLivingBase entity, EntityArmorStand stand) {
        int flags = (entity.isSneaking() ? 1 : 0)
                | (model.isRiding ? 2 : 0)
                | (model.isChild ? 4 : 0);
        if (model instanceof ModelBiped) {
            ModelBiped biped = (ModelBiped) model;
            if (biped.isSneak) flags |= 1;
            if (biped.aimedBow) flags |= 8;
            flags |= ((biped.heldItemLeft & 3) << 4);
            flags |= ((biped.heldItemRight & 3) << 6);
        }
        if (stand != null) {
            if (stand.getShowArms()) flags |= 256;
            if (stand.hasNoBasePlate()) flags |= 512;
        }
        return flags;
    }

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

        // Fast-path O(1) ArmorStandStateCache : évite les 4 lectures d'équipement sur les hologrammes/marqueurs
        int standKind = -1;
        if (PureFPSConfig.fastArmorStands && entity instanceof EntityModelBatcher.ArmorStandStateCache) {
            standKind = ((EntityModelBatcher.ArmorStandStateCache) entity).purefps$getArmorStandKind();
            if (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER
                    || standKind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM) {
                ci.cancel();
                this.purefps$restoreGlintLod();
                return;
            }
        }

        this.purefps$inMergedLayer = true;
        ci.cancel();
        try {
            int count = 0;
            boolean hasBatchableGlint = false;
            boolean hasDyedBatchableGlint = false;
            int slotLoopLimit = (standKind == EntityModelBatcher.ArmorStandStateCache.KIND_HEAD_ONLY) ? 1 : 4;
            for (int idx = 0; idx < slotLoopLimit; idx++) {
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
                    if (dyed || tex == null) {
                        hasDyedBatchableGlint = true;
                    }
                }
                count++;
            }

            if (count == 0) {
                return;
            }

            EntityArmorStand standIfAny = (entity instanceof EntityArmorStand) ? (EntityArmorStand) entity : null;
            int entityId = entity.getEntityId();
            int ageBucket = (standIfAny != null) ? 0 : MathHelper.floor_float(ageInTicks * 2.0F);
            float poseHeadYaw = (standIfAny != null) ? standIfAny.rotationYaw : netHeadYaw;

            // Voie 1 : passe différée multi-entités par (glTexId, lightmap) pour les groupes d'armure non-teintés
            // sans reflet glint (0 upload, 0 bindTexture, 0 VAO bind/unbind par joueur !) + cache de pose statique
            boolean canDeferPass = this.colorR == 1.0F && this.colorG == 1.0F
                    && this.colorB == 1.0F && this.alpha == 1.0F
                    && EntityModelBatcher.tryComputeStandardLivingTransform(
                            entity, this.renderer, partialTicks, this.purefps$entityTransform);
            int packedLight = canDeferPass ? EntityModelBatcher.packCurrentLightmap() : 0;

            int deferredGroupIdx = 0;
            if (canDeferPass) {
                for (int i = 0; i < count; i++) {
                    if (this.purefps$l1Done[i] || this.purefps$l1Dyed[i] || this.purefps$l1Tex[i] == null) {
                        continue;
                    }
                    ResourceLocation groupTex = this.purefps$l1Tex[i];
                    boolean groupGlint = false;
                    boolean singleModel = true;
                    ModelBase firstModel = this.purefps$l1Models[i];
                    int slotMask = 0;
                    for (int j = 0; j < count; j++) {
                        if (this.purefps$l1Done[j] || this.purefps$l1Dyed[j]) {
                            continue;
                        }
                        ResourceLocation texJ = this.purefps$l1Tex[j];
                        if (texJ != null && (texJ == groupTex || texJ.equals(groupTex))) {
                            if (this.purefps$l1Glint[j]) {
                                groupGlint = true;
                            }
                            if (this.purefps$l1Models[j] != firstModel) {
                                singleModel = false;
                            }
                            slotMask |= (1 << this.purefps$l1Slots[j]);
                        }
                    }
                    if (groupGlint) {
                        continue; // Les armures enchantées utilisent la voie 2 (1 upload + réutilisation slice glint)
                    }

                    deferredGroupIdx++;
                    int slotTag = 1 + deferredGroupIdx;
                    float[] localVerts = null;
                    int vertCount = 0;

                    if (singleModel && firstModel != null) {
                        int stateFlags = purefps$packArmorPoseFlags(firstModel, entity, standIfAny);
                        localVerts = EntityModelBatcher.lookupLivingPoseCache(
                                entityId, slotTag, firstModel, slotMask,
                                limbSwing, limbSwingAmount, poseHeadYaw, headPitch,
                                firstModel.swingProgress, scale, ageBucket, stateFlags, standIfAny);
                        if (localVerts != null) {
                            vertCount = EntityModelBatcher.getLastPoseCacheVertCount();
                        } else if (EntityModelBatcher.beginPoseCapture()) {
                            try {
                                for (int j = i; j < count; j++) {
                                    if (this.purefps$l1Done[j] || this.purefps$l1Dyed[j]) {
                                        continue;
                                    }
                                    ResourceLocation texJ = this.purefps$l1Tex[j];
                                    if (texJ != null && (texJ == groupTex || texJ.equals(groupTex))) {
                                        T modelJ = (T) this.purefps$l1Models[j];
                                        this.setModelPartVisible(modelJ, this.purefps$l1Slots[j]);
                                        modelJ.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
                                    }
                                }
                                localVerts = EntityModelBatcher.finishPoseCaptureAndStore(
                                        entityId, slotTag, firstModel, slotMask,
                                        limbSwing, limbSwingAmount, poseHeadYaw, headPitch,
                                        firstModel.swingProgress, scale, ageBucket, stateFlags, standIfAny);
                                vertCount = EntityModelBatcher.getLastPoseCacheVertCount();
                            } catch (RuntimeException | Error t) {
                                EntityModelBatcher.abortPoseCapture();
                                throw t;
                            } finally {
                                EntityModelBatcher.abortPoseCapture();
                            }
                        }
                    }

                    if (localVerts != null && vertCount > 0
                            && EntityModelBatcher.submitDeferredLocalVerts(
                                    localVerts, vertCount, groupTex,
                                    this.purefps$entityTransform[0],
                                    this.purefps$entityTransform[1],
                                    this.purefps$entityTransform[2],
                                    this.purefps$entityTransform[3],
                                    this.purefps$entityTransform[4],
                                    packedLight)) {
                        for (int j = i; j < count; j++) {
                            if (this.purefps$l1Done[j] || this.purefps$l1Dyed[j]) {
                                continue;
                            }
                            ResourceLocation texJ = this.purefps$l1Tex[j];
                            if (texJ != null && (texJ == groupTex || texJ.equals(groupTex))) {
                                this.purefps$l1Done[j] = true;
                            }
                        }
                    }
                }
            }

            // Voie 2 (armures enchantées / GuiInventory / fallback immédiat) :
            // regroupe TOUTES les textures restantes (layer_1 + layer_2) en 1 SEUL upload RING + 1 SEUL bind VAO,
            // et réutilise directement les mêmes tranches GPU pour les 2 passes glint (0 re-render CPU !).
            int subCount = 0;
            boolean hasRemainingNonDyed = false;
            for (int i = 0; i < count; i++) {
                if (!this.purefps$l1Done[i] && !this.purefps$l1Dyed[i] && this.purefps$l1Tex[i] != null) {
                    hasRemainingNonDyed = true;
                    break;
                }
            }

            boolean glintReusedFromPass1 = false;
            int pass1UploadedVerts = 0;
            if (hasRemainingNonDyed) {
                Minecraft mc = Minecraft.getMinecraft();
                TextureManager tm = mc != null ? mc.getTextureManager() : null;
                boolean allTexIdsResolved = true;

                int prevDepth = EntityModelBatcher.getBatchDepth();
                EntityModelBatcher.beginBatch();
                try {
                    for (int i = 0; i < count; i++) {
                        if (this.purefps$l1Done[i] || this.purefps$l1Dyed[i] || this.purefps$l1Tex[i] == null) {
                            continue;
                        }
                        ResourceLocation groupTex = this.purefps$l1Tex[i];
                        int resolvedTexId = (tm != null) ? EntityModelBatcher.resolveTextureId(tm, groupTex) : -1;
                        if (resolvedTexId <= 0) {
                            allTexIdsResolved = false;
                        }
                        // Émet d'abord les slots sans glint puis ceux avec glint pour garder la texture contiguë en Passe 1
                        // tout en isolant exactement les tranches glint pour Passe 3
                        for (int glintPass = 0; glintPass < 2; glintPass++) {
                            boolean wantGlint = (glintPass == 1);
                            int subStart = EntityModelBatcher.getQueuedVerts();
                            boolean anyInSub = false;
                            for (int j = i; j < count; j++) {
                                if (this.purefps$l1Done[j] || this.purefps$l1Dyed[j] || this.purefps$l1Glint[j] != wantGlint) {
                                    continue;
                                }
                                ResourceLocation texJ = this.purefps$l1Tex[j];
                                if (texJ != null && (texJ == groupTex || texJ.equals(groupTex))) {
                                    this.purefps$l1Done[j] = true;
                                    anyInSub = true;
                                    T modelJ = (T) this.purefps$l1Models[j];
                                    this.setModelPartVisible(modelJ, this.purefps$l1Slots[j]);
                                    modelJ.render(entity, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch, scale);
                                }
                            }
                            if (anyInSub) {
                                int subVerts = EntityModelBatcher.getQueuedVerts() - subStart;
                                if (subVerts > 0 && subCount < this.purefps$subTex.length) {
                                    this.purefps$subTex[subCount] = groupTex;
                                    this.purefps$subTexId[subCount] = resolvedTexId;
                                    this.purefps$subFirstVert[subCount] = subStart;
                                    this.purefps$subVertCount[subCount] = subVerts;
                                    this.purefps$subGlint[subCount] = wantGlint;
                                    subCount++;
                                }
                            }
                        }
                    }
                    pass1UploadedVerts = EntityModelBatcher.endBatchAndUploadSlice();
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

                if (pass1UploadedVerts > 0 && subCount > 0) {
                    GlStateManager.color(this.colorR, this.colorG, this.colorB, this.alpha);
                    if (allTexIdsResolved && EntityModelBatcher.beginSliceDrawPass()) {
                        try {
                            int s = 0;
                            while (s < subCount) {
                                int texId = this.purefps$subTexId[s];
                                int first = this.purefps$subFirstVert[s];
                                int verts = this.purefps$subVertCount[s];
                                int next = s + 1;
                                while (next < subCount
                                        && this.purefps$subTexId[next] == texId
                                        && this.purefps$subFirstVert[next] == first + verts) {
                                    verts += this.purefps$subVertCount[next];
                                    next++;
                                }
                                GlStateManager.bindTexture(texId);
                                EntityModelBatcher.drawSliceSubRange(first, verts);
                                s = next;
                            }
                        } finally {
                            EntityModelBatcher.endSliceDrawPass();
                        }
                    } else {
                        // Fallback sûr si une texture n'a pas pu être pré-résolue hors VAO
                        int s = 0;
                        while (s < subCount) {
                            ResourceLocation tex = this.purefps$subTex[s];
                            int first = this.purefps$subFirstVert[s];
                            int verts = this.purefps$subVertCount[s];
                            int next = s + 1;
                            while (next < subCount
                                    && (this.purefps$subTex[next] == tex || this.purefps$subTex[next].equals(tex))
                                    && this.purefps$subFirstVert[next] == first + verts) {
                                verts += this.purefps$subVertCount[next];
                                next++;
                            }
                            this.renderer.bindTexture(tex);
                            if (EntityModelBatcher.beginSliceDrawPass()) {
                                try {
                                    EntityModelBatcher.drawSliceSubRange(first, verts);
                                } finally {
                                    EntityModelBatcher.endSliceDrawPass();
                                }
                            }
                            s = next;
                        }
                    }
                    glintReusedFromPass1 = hasBatchableGlint && !hasDyedBatchableGlint && EntityModelBatcher.isLastSliceValid();
                } else if (pass1UploadedVerts < 0) {
                    // Très rare overflow > 16384 sommets : fallback propre par groupe
                    for (int i = 0; i < count; i++) {
                        if (!this.purefps$l1Dyed[i] && this.purefps$l1Tex[i] != null) {
                            this.purefps$l1Done[i] = false;
                        }
                    }
                    for (int i = 0; i < count; i++) {
                        if (this.purefps$l1Done[i] || this.purefps$l1Dyed[i] || this.purefps$l1Tex[i] == null) {
                            continue;
                        }
                        ResourceLocation groupTex = this.purefps$l1Tex[i];
                        this.renderer.bindTexture(groupTex);
                        GlStateManager.color(this.colorR, this.colorG, this.colorB, this.alpha);
                        int pDepth = EntityModelBatcher.getBatchDepth();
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
                            while (EntityModelBatcher.getBatchDepth() > pDepth) {
                                EntityModelBatcher.endBatch();
                            }
                        }
                    }
                }
            }

            // Passe 2 : armures teintées (cuir + overlay) ou modèles moddés non-batchables via le chemin vanilla (sans glint)
            boolean hasPass2 = false;
            for (int i = 0; i < count; i++) {
                if (!this.purefps$l1Done[i]) {
                    hasPass2 = true;
                    break;
                }
            }
            if (hasPass2) {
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
                // Si Passe 2 a utilisé EntityModelBatcher, la tranche Passe 1 a été écrasée
                if (glintReusedFromPass1 && !EntityModelBatcher.isLastSliceValid()) {
                    glintReusedFromPass1 = false;
                }
            }

            // Passe 3 : reflets d'enchantement fusionnés (0 re-render CPU si réutilisé depuis Passe 1, 1 seul bind VAO pour les 2 passes)
            boolean fallbackBatchableGlint = false;
            if (hasBatchableGlint) {
                int glintVerts = 0;
                if (!glintReusedFromPass1) {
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
                }

                if (glintReusedFromPass1 || glintVerts > 0) {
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
                        if (EntityModelBatcher.beginSliceDrawPass()) {
                            try {
                                for (int pass = 0; pass < 2; pass++) {
                                    GlStateManager.matrixMode(GL11.GL_TEXTURE);
                                    GlStateManager.loadIdentity();
                                    float texScale = 0.33333334F;
                                    GlStateManager.scale(texScale, texScale, texScale);
                                    GlStateManager.rotate(30.0F - (float) pass * 60.0F, 0.0F, 0.0F, 1.0F);
                                    GlStateManager.translate(0.0F, glintTime * (0.001F + (float) pass * 0.003F) * 20.0F, 0.0F);
                                    GlStateManager.matrixMode(GL11.GL_MODELVIEW);
                                    if (glintReusedFromPass1) {
                                        int s = 0;
                                        while (s < subCount) {
                                            if (!this.purefps$subGlint[s]) {
                                                s++;
                                                continue;
                                            }
                                            int first = this.purefps$subFirstVert[s];
                                            int verts = this.purefps$subVertCount[s];
                                            int next = s + 1;
                                            while (next < subCount
                                                    && this.purefps$subGlint[next]
                                                    && this.purefps$subFirstVert[next] == first + verts) {
                                                verts += this.purefps$subVertCount[next];
                                                next++;
                                            }
                                            EntityModelBatcher.drawSliceSubRange(first, verts);
                                            s = next;
                                        }
                                    } else {
                                        EntityModelBatcher.drawSliceSubRange(0, glintVerts);
                                    }
                                }
                            } finally {
                                EntityModelBatcher.endSliceDrawPass();
                            }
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
            } else if (pass1UploadedVerts > 0) {
                EntityModelBatcher.clearLastSlice();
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
            for (int k = 0; k < 8; k++) {
                this.purefps$subTex[k] = null;
            }
            EntityModelBatcher.clearLastSlice();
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
