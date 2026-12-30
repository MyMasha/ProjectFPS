package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.HudCache;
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
 * expose le viseur au {@link HudCache} et câble le module {@code vis_titles_scale} sur Forge 1.8.9
 * ({@code vis_bossbar} est géré par {@code ComfortModules} pour éviter tout double redimensionnement).
 */
@Mixin(value = GuiIngameForge.class, remap = false)
public abstract class MixinGuiIngameForge extends GuiIngame implements HudCache.CrosshairAccess {

    public MixinGuiIngameForge(Minecraft mcIn) {
        super(mcIn);
    }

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

    @Shadow(remap = false)
    protected abstract void renderCrosshairs(int width, int height);

    @Shadow(remap = false)
    public static boolean renderCrosshairs;

    @Override
    public void purefps$drawCrosshair(int width, int height) {
        if (renderCrosshairs) {
            this.renderCrosshairs(width, height);
        }
    }

    @Override
    public void purefps$drawVignette(float lightLevel, ScaledResolution res) {
        this.renderVignette(lightLevel, res);
    }

    @Unique
    private int[] purefps$statusQuads = new int[512];

    @Unique
    private int purefps$statusQuadCount = 0;

    @Unique
    private double purefps$statusQuadZ = -90.0D;

    @Unique
    private void purefps$queueIconQuad(int x, int y, int u, int v) {
        int needed = (this.purefps$statusQuadCount + 1) << 2;
        if (needed > this.purefps$statusQuads.length) {
            this.purefps$statusQuads = java.util.Arrays.copyOf(this.purefps$statusQuads, Math.max(needed, this.purefps$statusQuads.length << 1));
        }
        int base = this.purefps$statusQuadCount << 2;
        int[] buf = this.purefps$statusQuads;
        buf[base] = x;
        buf[base + 1] = y;
        buf[base + 2] = u;
        buf[base + 3] = v;
        this.purefps$statusQuadCount++;
    }

    @Unique
    private void purefps$flushStatusQuads() {
        int count = this.purefps$statusQuadCount;
        if (count <= 0) {
            return;
        }
        this.purefps$statusQuadCount = 0;
        this.bind(Gui.icons);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.enableBlend();
        try {
            Tessellator tessellator = Tessellator.getInstance();
            WorldRenderer wr = tessellator.getWorldRenderer();
            double z = this.purefps$statusQuadZ;
            int[] buf = this.purefps$statusQuads;
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            for (int i = 0; i < count; i++) {
                int base = i << 2;
                this.purefps$emitIconQuad(wr, buf[base], buf[base + 1], buf[base + 2], buf[base + 3], z);
            }
            tessellator.draw();
        } finally {
            GlStateManager.disableBlend();
        }
    }

    @Inject(method = "renderCrosshairs(II)V", at = @At("HEAD"), cancellable = true, remap = false)
    private void purefps$keepCrosshairOutOfHudCache(int width, int height, CallbackInfo ci) {
        this.purefps$statusQuadCount = 0;
        if (HudCache.capturing) {
            ci.cancel();
        }
    }

    @Inject(method = "renderHealthMount(II)V", at = @At("HEAD"), remap = false)
    private void purefps$flushStatusBarsBeforeMountHealth(int width, int height, CallbackInfo ci) {
        this.purefps$flushStatusQuads();
    }

    @Inject(method = "renderSleepFade(II)V", at = @At("HEAD"), remap = false)
    private void purefps$flushStatusBarsAfterAir(int width, int height, CallbackInfo ci) {
        this.purefps$flushStatusQuads();
    }

    @Unique
    private boolean purefps$titleScaled = false;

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

        this.mc.mcProfiler.startSection("health");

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
            this.purefps$statusQuadZ = (double) this.zLevel;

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

                this.purefps$queueIconQuad(x, y, backgroundU, topV);

                if (highlight) {
                    if (i * 2 + 1 < healthLast) {
                        this.purefps$queueIconQuad(x, y, margin + 54, topV);
                    } else if (i * 2 + 1 == healthLast) {
                        this.purefps$queueIconQuad(x, y, margin + 63, topV);
                    }
                }

                if (absorbRemaining > 0.0F) {
                    if (absorbRemaining == absorb && absorb % 2.0F == 1.0F) {
                        this.purefps$queueIconQuad(x, y, margin + 153, topV);
                    } else {
                        this.purefps$queueIconQuad(x, y, margin + 144, topV);
                    }
                    absorbRemaining -= 2.0F;
                } else {
                    if (i * 2 + 1 < health) {
                        this.purefps$queueIconQuad(x, y, margin + 36, topV);
                    } else if (i * 2 + 1 == health) {
                        this.purefps$queueIconQuad(x, y, margin + 45, topV);
                    }
                }
            }
        }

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

        this.mc.mcProfiler.startSection("food");
        EntityPlayer player = (EntityPlayer) viewEntity;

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

        this.purefps$statusQuadZ = (double) this.zLevel;

        for (int i = 0; i < 10; ++i) {
            int idx = i * 2 + 1;
            int x = left - i * 8 - 9;
            int y = top;
            if (bounceAllowed) {
                y = top + (this.rand.nextInt(3) - 1);
            }

            this.purefps$queueIconQuad(x, y, bgU, 27);

            if (idx < level) {
                this.purefps$queueIconQuad(x, y, iconU + 36, 27);
            } else if (idx == level) {
                this.purefps$queueIconQuad(x, y, iconU + 45, 27);
            }
        }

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

        this.mc.mcProfiler.startSection("armor");

        int left = width / 2 - 91;
        int top = height - GuiIngameForge.left_height;
        int level = ForgeHooks.getTotalArmorValue(this.mc.thePlayer);

        if (level > 0) {
            this.purefps$statusQuadZ = (double) this.zLevel;

            for (int i = 1; i < 20; i += 2) {
                if (i < level) {
                    this.purefps$queueIconQuad(left, top, 34, 9);
                } else if (i == level) {
                    this.purefps$queueIconQuad(left, top, 25, 9);
                } else {
                    this.purefps$queueIconQuad(left, top, 16, 9);
                }
                left += 8;
            }
        }

        GuiIngameForge.left_height += 10;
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

        this.mc.mcProfiler.startSection("air");
        EntityPlayer player = (EntityPlayer) viewEntity;

        int left = width / 2 + 91;
        int top = height - GuiIngameForge.right_height;

        if (player.isInsideOfMaterial(Material.water)) {
            int air = player.getAir();
            int full = MathHelper.ceiling_double_int((double) (air - 2) * 10.0D / 300.0D);
            int partial = MathHelper.ceiling_double_int((double) air * 10.0D / 300.0D) - full;
            int total = full + partial;

            if (total > 0) {
                this.purefps$statusQuadZ = (double) this.zLevel;

                for (int i = 0; i < total; ++i) {
                    int u = i < full ? 16 : 25;
                    this.purefps$queueIconQuad(left - i * 8 - 9, top, u, 18);
                }
            }

            GuiIngameForge.right_height += 10;
        }

        this.mc.mcProfiler.endSection();
        this.post(RenderGameOverlayEvent.ElementType.AIR);
        ci.cancel();
    }
}
