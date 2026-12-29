package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.entity.SharedMonsterAttributes;
import net.minecraft.entity.ai.attributes.IAttributeInstance;
import net.minecraft.entity.boss.BossStatus;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.potion.Potion;
import net.minecraft.util.FoodStats;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.client.GuiIngameForge;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.common.ForgeHooks;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Fusionne les draw calls unitaires de GuiIngameForge (coeurs, nourriture, armure, air)
 * en 1 seul lot Tessellator GL_QUADS par barre (zéro méthode static sur la classe @Mixin),
 * et câble les modules vis_bossbar et vis_titles_scale sur Forge 1.8.9.
 */
@Mixin(GuiIngameForge.class)
public abstract class MixinGuiIngameForge extends GuiIngame {

    public MixinGuiIngameForge(Minecraft mcIn) {
        super(mcIn);
    }

    @Shadow(remap = false)
    private ScaledResolution res;

    @Shadow(remap = false)
    private boolean pre(RenderGameOverlayEvent.ElementType type) {
        throw new AbstractMethodError("Shadow");
    }

    @Shadow(remap = false)
    private void post(RenderGameOverlayEvent.ElementType type) {
        throw new AbstractMethodError("Shadow");
    }

    @Shadow(remap = false)
    private void bind(ResourceLocation res) {
        throw new AbstractMethodError("Shadow");
    }

    @Unique
    private boolean purefps$bossbarScaled = false;

    @Unique
    private boolean purefps$titleScaled = false;

    @Inject(method = "renderBossHealth", at = @At("HEAD"), cancellable = true)
    private void purefps$beginBossbarControl(CallbackInfo ci) {
        this.purefps$bossbarScaled = false;
        if (!PureFPSConfig.enabled) {
            return;
        }
        if (!MashFlags.bossbarEnabled) {
            if (BossStatus.statusBarTime > 0) {
                BossStatus.statusBarTime--;
            }
            ci.cancel();
            return;
        }
        if (BossStatus.bossName == null || BossStatus.statusBarTime <= 0) {
            return;
        }
        float scale = MashFlags.bossbarScale;
        if (Float.isFinite(scale) && scale > 0.05F && Math.abs(scale - 1.0F) > 0.005F) {
            int sw = this.res != null
                    ? this.res.getScaledWidth()
                    : (this.mc != null ? new ScaledResolution(this.mc).getScaledWidth() : 0);
            if (sw > 0) {
                float cx = sw * 0.5F;
                GlStateManager.pushMatrix();
                GlStateManager.translate(cx, 0.0F, 0.0F);
                GlStateManager.scale(scale, scale, 1.0F);
                GlStateManager.translate(-cx, 0.0F, 0.0F);
                this.purefps$bossbarScaled = true;
            }
        }
    }

    @Inject(method = "renderBossHealth", at = @At("RETURN"))
    private void purefps$endBossbarControl(CallbackInfo ci) {
        if (this.purefps$bossbarScaled) {
            this.purefps$bossbarScaled = false;
            GlStateManager.popMatrix();
        }
    }

    @Inject(method = "renderTitle(IIF)V", at = @At("HEAD"), remap = false)
    private void purefps$beginTitleScale(int width, int height, float partialTicks, CallbackInfo ci) {
        this.purefps$titleScaled = false;
        if (!PureFPSConfig.enabled || !MashFlags.titlesScaleEnabled || this.titlesTimer <= 0) {
            return;
        }
        float factor = MashFlags.titlesScaleFactor;
        if (Float.isFinite(factor) && factor > 0.05F && Math.abs(factor - 1.0F) > 0.005F) {
            float cx = width * 0.5F;
            float cy = height * 0.5F;
            GlStateManager.pushMatrix();
            GlStateManager.translate(cx, cy, 0.0F);
            GlStateManager.scale(factor, factor, 1.0F);
            GlStateManager.translate(-cx, -cy, 0.0F);
            this.purefps$titleScaled = true;
        }
    }

    @Inject(method = "renderTitle(IIF)V", at = @At("RETURN"), remap = false)
    private void purefps$endTitleScale(int width, int height, float partialTicks, CallbackInfo ci) {
        if (this.purefps$titleScaled) {
            this.purefps$titleScaled = false;
            GlStateManager.popMatrix();
        }
    }

    @Unique
    private void purefps$emitIconQuad(WorldRenderer wr, int x, int y, int u, int v, double z) {
        final float uv = 0.00390625F;
        double u0 = (double) ((float) u * uv);
        double u1 = (double) ((float) (u + 9) * uv);
        double v0 = (double) ((float) v * uv);
        double v1 = (double) ((float) (v + 9) * uv);
        wr.pos((double) x, (double) (y + 9), z).tex(u0, v1).endVertex();
        wr.pos((double) (x + 9), (double) (y + 9), z).tex(u1, v1).endVertex();
        wr.pos((double) (x + 9), (double) y, z).tex(u1, v0).endVertex();
        wr.pos((double) x, (double) y, z).tex(u0, v0).endVertex();
    }

    @Inject(method = "renderHealth(II)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$batchedRenderHealth(int width, int height, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null || this.mc.theWorld == null) {
            return;
        }
        Entity viewEntity = this.mc.getRenderViewEntity();
        if (!(viewEntity instanceof EntityPlayer)) {
            return;
        }

        if (this.pre(RenderGameOverlayEvent.ElementType.HEALTH)) {
            ci.cancel();
            return;
        }
        this.bind(Gui.icons);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        this.mc.mcProfiler.startSection("health");
        GlStateManager.enableBlend();

        EntityPlayer player = (EntityPlayer) viewEntity;
        int health = MathHelper.ceiling_float_int(player.getHealth());
        boolean highlight = this.healthUpdateCounter > (long) this.updateCounter
                && (this.healthUpdateCounter - (long) this.updateCounter) / 3L % 2L == 1L;

        if (health < this.playerHealth && player.hurtResistantTime > 0) {
            this.lastSystemTime = Minecraft.getSystemTime();
            this.healthUpdateCounter = (long) (this.updateCounter + 20);
        } else if (health > this.playerHealth && player.hurtResistantTime > 0) {
            this.lastSystemTime = Minecraft.getSystemTime();
            this.healthUpdateCounter = (long) (this.updateCounter + 10);
        }

        if (Minecraft.getSystemTime() - this.lastSystemTime > 1000L) {
            this.playerHealth = health;
            this.lastPlayerHealth = health;
            this.lastSystemTime = Minecraft.getSystemTime();
        }

        this.playerHealth = health;
        int healthLast = this.lastPlayerHealth;

        IAttributeInstance attrMaxHealth = player.getEntityAttribute(SharedMonsterAttributes.maxHealth);
        float healthMax = (float) attrMaxHealth.getAttributeValue();
        float absorb = player.getAbsorptionAmount();

        int healthRows = MathHelper.ceiling_float_int((healthMax + absorb) / 2.0F / 10.0F);
        int rowHeight = Math.max(10 - (healthRows - 2), 3);

        this.rand.setSeed((long) (this.updateCounter * 312871));

        int left = width / 2 - 91;
        int top = height - GuiIngameForge.left_height;
        GuiIngameForge.left_height += healthRows * rowHeight;
        if (rowHeight != 10) {
            GuiIngameForge.left_height += 10 - rowHeight;
        }

        int regen = -1;
        if (player.isPotionActive(Potion.regeneration)) {
            regen = this.updateCounter % 25;
        }

        int topV = 9 * (this.mc.theWorld.getWorldInfo().isHardcoreModeEnabled() ? 5 : 0);
        int backgroundU = highlight ? 25 : 16;
        int margin = 16;
        if (player.isPotionActive(Potion.poison)) {
            margin += 36;
        } else if (player.isPotionActive(Potion.wither)) {
            margin += 72;
        }

        float absorbRemaining = absorb;
        int heartCount = MathHelper.ceiling_float_int((healthMax + absorb) / 2.0F);
        if (heartCount > 0) {
            Tessellator tessellator = Tessellator.getInstance();
            WorldRenderer wr = tessellator.getWorldRenderer();
            double z = (double) this.zLevel;
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);

            for (int i = heartCount - 1; i >= 0; --i) {
                int row = MathHelper.ceiling_float_int((float) (i + 1) / 10.0F) - 1;
                int x = left + (i % 10) * 8;
                int y = top - row * rowHeight;

                if (health <= 4) {
                    y += this.rand.nextInt(2);
                }
                if (i == regen) {
                    y -= 2;
                }

                this.purefps$emitIconQuad(wr, x, y, backgroundU, topV, z);

                if (highlight) {
                    if (i * 2 + 1 < healthLast) {
                        this.purefps$emitIconQuad(wr, x, y, margin + 54, topV, z);
                    } else if (i * 2 + 1 == healthLast) {
                        this.purefps$emitIconQuad(wr, x, y, margin + 63, topV, z);
                    }
                }

                if (absorbRemaining > 0.0F) {
                    if (absorbRemaining == absorb && absorb % 2.0F == 1.0F) {
                        this.purefps$emitIconQuad(wr, x, y, margin + 153, topV, z);
                    } else {
                        this.purefps$emitIconQuad(wr, x, y, margin + 144, topV, z);
                    }
                    absorbRemaining -= 2.0F;
                } else {
                    if (i * 2 + 1 < health) {
                        this.purefps$emitIconQuad(wr, x, y, margin + 36, topV, z);
                    } else if (i * 2 + 1 == health) {
                        this.purefps$emitIconQuad(wr, x, y, margin + 45, topV, z);
                    }
                }
            }

            tessellator.draw();
        }

        GlStateManager.disableBlend();
        this.mc.mcProfiler.endSection();
        this.post(RenderGameOverlayEvent.ElementType.HEALTH);
        ci.cancel();
    }

    @Inject(method = "renderFood(II)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$batchedRenderFood(int width, int height, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null || this.mc.thePlayer == null) {
            return;
        }
        Entity viewEntity = this.mc.getRenderViewEntity();
        if (!(viewEntity instanceof EntityPlayer)) {
            return;
        }

        if (this.pre(RenderGameOverlayEvent.ElementType.FOOD)) {
            ci.cancel();
            return;
        }
        this.bind(Gui.icons);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        this.mc.mcProfiler.startSection("food");
        EntityPlayer player = (EntityPlayer) viewEntity;
        GlStateManager.enableBlend();

        int left = width / 2 + 91;
        int top = height - GuiIngameForge.right_height;
        GuiIngameForge.right_height += 10;

        FoodStats stats = this.mc.thePlayer.getFoodStats();
        int level = stats.getFoodLevel();
        boolean hunger = this.mc.thePlayer.isPotionActive(Potion.hunger);
        int iconU = hunger ? 52 : 16;
        int bgU = 16 + (hunger ? 13 : 0) * 9;
        boolean bounceAllowed = player.getFoodStats().getSaturationLevel() <= 0.0F
                && this.updateCounter % (level * 3 + 1) == 0;

        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        double z = (double) this.zLevel;
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);

        for (int i = 0; i < 10; ++i) {
            int idx = i * 2 + 1;
            int x = left - i * 8 - 9;
            int y = top;
            if (bounceAllowed) {
                y = top + (this.rand.nextInt(3) - 1);
            }

            this.purefps$emitIconQuad(wr, x, y, bgU, 27, z);

            if (idx < level) {
                this.purefps$emitIconQuad(wr, x, y, iconU + 36, 27, z);
            } else if (idx == level) {
                this.purefps$emitIconQuad(wr, x, y, iconU + 45, 27, z);
            }
        }

        tessellator.draw();

        GlStateManager.disableBlend();
        this.mc.mcProfiler.endSection();
        this.post(RenderGameOverlayEvent.ElementType.FOOD);
        ci.cancel();
    }

    @Inject(method = "renderArmor(II)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$batchedRenderArmor(int width, int height, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null || this.mc.thePlayer == null) {
            return;
        }

        if (this.pre(RenderGameOverlayEvent.ElementType.ARMOR)) {
            ci.cancel();
            return;
        }
        this.bind(Gui.icons);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        this.mc.mcProfiler.startSection("armor");
        GlStateManager.enableBlend();

        int left = width / 2 - 91;
        int top = height - GuiIngameForge.left_height;
        int level = ForgeHooks.getTotalArmorValue(this.mc.thePlayer);

        if (level > 0) {
            Tessellator tessellator = Tessellator.getInstance();
            WorldRenderer wr = tessellator.getWorldRenderer();
            double z = (double) this.zLevel;
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);

            for (int i = 1; i < 20; i += 2) {
                if (i < level) {
                    this.purefps$emitIconQuad(wr, left, top, 34, 9, z);
                } else if (i == level) {
                    this.purefps$emitIconQuad(wr, left, top, 25, 9, z);
                } else {
                    this.purefps$emitIconQuad(wr, left, top, 16, 9, z);
                }
                left += 8;
            }

            tessellator.draw();
        }

        GuiIngameForge.left_height += 10;
        GlStateManager.disableBlend();
        this.mc.mcProfiler.endSection();
        this.post(RenderGameOverlayEvent.ElementType.ARMOR);
        ci.cancel();
    }

    @Inject(method = "renderAir(II)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$batchedRenderAir(int width, int height, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || this.mc == null) {
            return;
        }
        Entity viewEntity = this.mc.getRenderViewEntity();
        if (!(viewEntity instanceof EntityPlayer)) {
            return;
        }

        if (this.pre(RenderGameOverlayEvent.ElementType.AIR)) {
            ci.cancel();
            return;
        }
        this.bind(Gui.icons);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        this.mc.mcProfiler.startSection("air");
        EntityPlayer player = (EntityPlayer) viewEntity;
        GlStateManager.enableBlend();

        int left = width / 2 + 91;
        int top = height - GuiIngameForge.right_height;

        if (player.isInsideOfMaterial(Material.water)) {
            int air = player.getAir();
            int full = MathHelper.ceiling_double_int((double) (air - 2) * 10.0D / 300.0D);
            int partial = MathHelper.ceiling_double_int((double) air * 10.0D / 300.0D) - full;
            int total = full + partial;

            if (total > 0) {
                Tessellator tessellator = Tessellator.getInstance();
                WorldRenderer wr = tessellator.getWorldRenderer();
                double z = (double) this.zLevel;
                wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);

                for (int i = 0; i < total; ++i) {
                    int u = i < full ? 16 : 25;
                    this.purefps$emitIconQuad(wr, left - i * 8 - 9, top, u, 18, z);
                }

                tessellator.draw();
            }

            GuiIngameForge.right_height += 10;
        }

        GlStateManager.disableBlend();
        this.mc.mcProfiler.endSection();
        this.post(RenderGameOverlayEvent.ElementType.AIR);
        ci.cancel();
    }
}
