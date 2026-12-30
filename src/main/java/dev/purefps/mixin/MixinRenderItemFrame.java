package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastItemFrameRenderer;
import dev.purefps.core.RenderContexts;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BlockRendererDispatcher;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.block.model.ItemCameraTransforms;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderItem;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.texture.TextureMap;
import net.minecraft.client.renderer.tileentity.RenderItemFrame;
import net.minecraft.client.resources.model.IBakedModel;
import net.minecraft.client.resources.model.ModelManager;
import net.minecraft.client.resources.model.ModelResourceLocation;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemMap;
import net.minecraft.item.ItemSkull;
import net.minecraft.item.ItemStack;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.storage.MapData;
import net.minecraftforge.client.event.RenderItemInFrameEvent;
import net.minecraftforge.common.MinecraftForge;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Refonte complète haute performance des Item Frames (RenderItemFrame) sans @Overwrite :
 * 1. Compile le cadre en bois (26 draw calls en Vanilla !) en UNE SEULE géométrie VBO GPU.
 * 2. Supprime l'allocation inutile `new EntityItem(world, 0, 0, 0, stack)` (UUID.randomUUID + DataWatcher + Lock)
 *    exécutée par Vanilla à CHAQUE frame pour chaque Item Frame affiché !
 * 3. Supprime le stall sévère `GlStateManager.pushAttrib()` / `popAttrib()` (GL11.glPushAttrib(8256)) par cadre.
 * 4. Culling intelligent de distance (coupe les cadres vides dès 28m et les cadres d'items au-delà de maxItemFrameDistance,
 *    tout en préservant les murs de cartes MapData jusqu'à 64m+).
 * 5. Coupe la mise à jour glTexSubImage2D des boussoles et le reflet enchanté des cadres distants (> 16m).
 */
@Mixin(RenderItemFrame.class)
public abstract class MixinRenderItemFrame extends Render<EntityItemFrame> {

    @Shadow
    @Final
    private static ResourceLocation mapBackgroundTextures;

    @Shadow
    @Final
    private Minecraft mc;

    @Shadow
    @Final
    private ModelResourceLocation itemFrameModel;

    @Shadow
    @Final
    private ModelResourceLocation mapModel;

    @Shadow
    private RenderItem itemRenderer;

    @Unique
    private IBakedModel purefps$cachedNormalModel;

    @Unique
    private IBakedModel purefps$cachedMapModel;

    @Unique
    private int purefps$cachedModelGen = -1;

    protected MixinRenderItemFrame(RenderManager renderManager) {
        super(renderManager);
    }

    @Inject(
            method = "doRender(Lnet/minecraft/entity/item/EntityItemFrame;DDDFF)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void purefps$fastDoRender(
            EntityItemFrame entity,
            double x,
            double y,
            double z,
            float entityYaw,
            float partialTicks,
            CallbackInfo ci
    ) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastItemFrames) {
            return;
        }
        ci.cancel();
        if (entity == null || this.mc == null || this.renderManager == null || this.renderManager.renderEngine == null) {
            return;
        }

        double distSq = x * x + y * y + z * z;
        ItemStack displayed = entity.getDisplayedItem();
        boolean isFilledMap = displayed != null && displayed.getItem() == Items.filled_map;
        boolean isAnyMap = isFilledMap || (displayed != null && displayed.getItem() instanceof ItemMap);

        if (PureFPSConfig.entityDistanceCulling && PureFPSConfig.maxItemFrameDistance > 0) {
            int maxDist = PureFPSConfig.maxItemFrameDistance;
            double maxDistSq;
            if (displayed == null) {
                double emptyCap = (double) Math.min(maxDist, 28);
                maxDistSq = emptyCap * emptyCap;
            } else if (isAnyMap) {
                double mapCap = (double) Math.max(maxDist, 64);
                maxDistSq = mapCap * mapCap;
            } else {
                double cap = (double) maxDist;
                maxDistSq = cap * cap;
            }

            if (distSq > maxDistSq) {
                PureFPSConfig.frameEntitiesAccumulator++;
                return;
            }
        }

        BlockPos blockpos = entity.getHangingPosition();
        if (blockpos == null) {
            return;
        }

        GlStateManager.pushMatrix();
        try {
            double d0 = (double) blockpos.getX() - entity.posX + x;
            double d1 = (double) blockpos.getY() - entity.posY + y;
            double d2 = (double) blockpos.getZ() - entity.posZ + z;
            GlStateManager.translate(d0 + 0.5D, d1 + 0.5D, d2 + 0.5D);
            GlStateManager.rotate(180.0F - entity.rotationYaw, 0.0F, 1.0F, 0.0F);
            this.renderManager.renderEngine.bindTexture(TextureMap.locationBlocksTexture);

            BlockRendererDispatcher brd = this.mc.getBlockRendererDispatcher();
            if (brd != null) {
                int gen = FastItemFrameRenderer.getReloadGeneration();
                if (gen != this.purefps$cachedModelGen || this.purefps$cachedNormalModel == null || this.purefps$cachedMapModel == null) {
                    ModelManager modelManager = brd.getBlockModelShapes().getModelManager();
                    if (modelManager != null) {
                        this.purefps$cachedNormalModel = modelManager.getModel(this.itemFrameModel);
                        this.purefps$cachedMapModel = modelManager.getModel(this.mapModel);
                        this.purefps$cachedModelGen = gen;
                    }
                }
                IBakedModel frameBakedModel = isFilledMap ? this.purefps$cachedMapModel : this.purefps$cachedNormalModel;

                if (frameBakedModel != null) {
                    GlStateManager.pushMatrix();
                    try {
                        GlStateManager.translate(-0.5F, -0.5F, -0.5F);
                        FastItemFrameRenderer.renderFrameBorderCached(brd.getBlockModelRenderer(), frameBakedModel, isFilledMap);
                    } finally {
                        GlStateManager.popMatrix();
                    }
                }
            }

            if (displayed != null) {
                GlStateManager.translate(0.0F, 0.0F, 0.4375F);
                this.purefps$renderDisplayedItemFast(entity, displayed, distSq);
            }
        } finally {
            GlStateManager.popMatrix();
        }

        if (this.renderManager.pointedEntity == entity
                && entity.facingDirection != null
                && displayed != null
                && displayed.hasDisplayName()) {
            this.renderName(
                    entity,
                    x + (double) ((float) entity.facingDirection.getFrontOffsetX() * 0.3F),
                    y - 0.25D,
                    z + (double) ((float) entity.facingDirection.getFrontOffsetZ() * 0.3F)
            );
        }
    }

    @Unique
    private void purefps$renderDisplayedItemFast(EntityItemFrame itemFrame, ItemStack stack, double distSq) {
        Item item = stack.getItem();
        if (item == null) {
            return;
        }

        GlStateManager.pushMatrix();
        GlStateManager.disableLighting();
        try {
            int rot = itemFrame.getRotation();
            boolean isMap = item instanceof ItemMap;
            if (isMap) {
                rot = (rot % 4) * 2;
            }
            if (rot != 0) {
                GlStateManager.rotate((float) rot * 45.0F, 0.0F, 0.0F, 1.0F);
            }

            boolean canceled = false;
            if (itemFrame.ticksExisted < 2) {
                RenderItemInFrameEvent event = new RenderItemInFrameEvent(itemFrame, (RenderItemFrame) (Object) this);
                canceled = MinecraftForge.EVENT_BUS.post(event);
            }
            if (!canceled) {
                if (isMap) {
                    this.renderManager.renderEngine.bindTexture(mapBackgroundTextures);
                    GlStateManager.rotate(180.0F, 0.0F, 0.0F, 1.0F);
                    float f = 0.0078125F;
                    GlStateManager.scale(f, f, f);
                    GlStateManager.translate(-64.0F, -64.0F, -1.0F);
                    MapData mapdata = FastItemFrameRenderer.getCachedMapData(itemFrame.worldObj, stack);
                    if (mapdata != null && this.mc != null && this.mc.entityRenderer != null
                            && this.mc.entityRenderer.getMapItemRenderer() != null) {
                        this.mc.entityRenderer.getMapItemRenderer().renderMap(mapdata, true);
                    }
                } else if ((!PureFPSConfig.entityDistanceCulling || distSq <= 1296.0D) && this.itemRenderer != null) {
                    GlStateManager.scale(0.5F, 0.5F, 0.5F);
                    if (!this.itemRenderer.shouldRenderItemIn3D(stack) || item instanceof ItemSkull) {
                        GlStateManager.rotate(180.0F, 0.0F, 1.0F, 0.0F);
                    }

                    boolean prevSkipGlint = RenderContexts.skipGlintForCurrentItem;
                    if (distSq > 256.0D && PureFPSConfig.limitDistantGlint) {
                        RenderContexts.skipGlintForCurrentItem = true;
                    }
                    RenderHelper.enableStandardItemLighting();
                    try {
                        this.itemRenderer.renderItem(stack, ItemCameraTransforms.TransformType.FIXED);
                    } finally {
                        RenderHelper.disableStandardItemLighting();
                        RenderContexts.skipGlintForCurrentItem = prevSkipGlint;
                    }
                }
            }
        } finally {
            GlStateManager.enableLighting();
            GlStateManager.popMatrix();
        }
    }
}
