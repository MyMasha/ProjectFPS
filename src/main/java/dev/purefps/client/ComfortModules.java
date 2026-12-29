package dev.purefps.client;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashModules;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiGameOver;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderGlobal;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.boss.BossStatus;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraft.util.Vec3;
import net.minecraftforge.client.event.DrawBlockHighlightEvent;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import org.lwjgl.opengl.GL11;

/**
 * Modules de confort autonomes : contour de bloc, bordures de chunks, barre de boss, hitboxes,
 * coordonnées de mort et confirmation de déconnexion. Chacun ne coûte rien quand il est désactivé.
 */
public final class ComfortModules {

    private static final int DISCONNECT_BUTTON_ID = 1;
    private static final long CONFIRM_WINDOW_MS = 4000L;

    private boolean bossMatrixPushed;
    private long disconnectArmedAtMs;
    private GuiButton armedButton;

    private static boolean on(String id) {
        return PureFPSConfig.enabled && MashModules.isOn(id);
    }

    private static int color(String module, String setting, int def) {
        return MashModules.col(module, setting, System.currentTimeMillis(), def);
    }

    private static void beginLines(float width) {
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.depthMask(false);
        GL11.glLineWidth(width);
    }

    private static void endLines() {
        GL11.glLineWidth(1.0F);
        GlStateManager.depthMask(true);
        GlStateManager.enableTexture2D();
        GlStateManager.disableBlend();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
    }

    private static void outline(AxisAlignedBB box, int argb) {
        RenderGlobal.drawOutlinedBoundingBox(box, argb >> 16 & 255, argb >> 8 & 255, argb & 255, argb >>> 24);
    }

    // ---------------------------------------------------------------- Contour de bloc

    @SubscribeEvent
    public void onBlockHighlight(DrawBlockHighlightEvent event) {
        if (!on("vis_block_overlay") || event.target == null || event.player == null
                || event.target.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK) {
            return;
        }
        BlockPos pos = event.target.getBlockPos();
        Block block = event.player.worldObj.getBlockState(pos).getBlock();
        if (block.getMaterial() == Material.air || !event.player.worldObj.getWorldBorder().contains(pos)) {
            return;
        }
        event.setCanceled(true);
        block.setBlockBoundsBasedOnState(event.player.worldObj, pos);
        AxisAlignedBB selected = block.getSelectedBoundingBox(event.player.worldObj, pos);
        if (selected == null) {
            return;
        }
        Entity p = event.player;
        double t = event.partialTicks;
        AxisAlignedBB box = selected
                .expand(0.002D, 0.002D, 0.002D)
                .offset(
                        -(p.lastTickPosX + (p.posX - p.lastTickPosX) * t),
                        -(p.lastTickPosY + (p.posY - p.lastTickPosY) * t),
                        -(p.lastTickPosZ + (p.posZ - p.lastTickPosZ) * t)
                );
        float lw = MashModules.num("vis_block_overlay", "line_width", 2.0F);
        if (!Float.isFinite(lw) || lw < 0.5F) {
            lw = 2.0F;
        } else if (lw > 10.0F) {
            lw = 10.0F;
        }
        beginLines(lw);
        try {
            if (MashModules.bool("vis_block_overlay", "fill_faces", false)) {
                fill(box, color("vis_block_overlay", "fill_col", 0x26F5B85C));
            }
            outline(box, color("vis_block_overlay", "line_col", 0xCCF5B85C));
        } finally {
            endLines();
        }
    }

    private static void fill(AxisAlignedBB b, int argb) {
        int r = argb >> 16 & 255;
        int g = argb >> 8 & 255;
        int bl = argb & 255;
        int a = argb >>> 24;
        double[][] v = {
                {b.minX, b.minY, b.minZ}, {b.maxX, b.minY, b.minZ}, {b.maxX, b.minY, b.maxZ}, {b.minX, b.minY, b.maxZ},
                {b.minX, b.maxY, b.minZ}, {b.maxX, b.maxY, b.minZ}, {b.maxX, b.maxY, b.maxZ}, {b.minX, b.maxY, b.maxZ}
        };
        int[] faces = {0, 1, 2, 3, 7, 6, 5, 4, 0, 4, 5, 1, 1, 5, 6, 2, 2, 6, 7, 3, 3, 7, 4, 0};
        Tessellator tess = Tessellator.getInstance();
        WorldRenderer wr = tess.getWorldRenderer();
        GlStateManager.disableCull();
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            for (int i : faces) {
                wr.pos(v[i][0], v[i][1], v[i][2]).color(r, g, bl, a).endVertex();
            }
            tess.draw();
        } finally {
            GlStateManager.enableCull();
        }
    }

    // ---------------------------------------------------------------- Bordures de chunks

    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        if (!on("wld_chunk_borders") || event == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            return;
        }
        Entity view = mc.getRenderViewEntity();
        if (view == null) {
            view = mc.thePlayer;
        }
        if (view == null) {
            return;
        }
        double t = event.partialTicks;
        double x = view.lastTickPosX + (view.posX - view.lastTickPosX) * t;
        double y = view.lastTickPosY + (view.posY - view.lastTickPosY) * t;
        double z = view.lastTickPosZ + (view.posZ - view.lastTickPosZ) * t;
        double x0 = (MathHelper.floor_double(x) >> 4 << 4) - x;
        double z0 = (MathHelper.floor_double(z) >> 4 << 4) - z;
        int argb = color("wld_chunk_borders", "grid_col", 0xAA38BDF8);
        int r = argb >> 16 & 255;
        int g = argb >> 8 & 255;
        int b = argb & 255;
        int a = argb >>> 24;
        if (a < 48) {
            a = 170;
        }
        Tessellator tess = Tessellator.getInstance();
        WorldRenderer wr = tess.getWorldRenderer();
        beginLines(1.5F);
        try {
            wr.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
            for (int i = 0; i <= 16; i += 4) {
                double[][] feet = {{x0 + i, z0}, {x0 + i, z0 + 16}, {x0, z0 + i}, {x0 + 16, z0 + i}};
                for (double[] f : feet) {
                    // Tronçons de 16 blocs : un trait unique passant derrière la caméra disparaît en mode Vulkan.
                    for (int h = 0; h < 256; h += 16) {
                        wr.pos(f[0], h - y, f[1]).color(r, g, b, a).endVertex();
                        wr.pos(f[0], h + 16.0D - y, f[1]).color(r, g, b, a).endVertex();
                    }
                }
            }
            for (int h = 0; h <= 256; h += 16) {
                double[][] ring = {{x0, z0}, {x0 + 16, z0}, {x0 + 16, z0 + 16}, {x0, z0 + 16}, {x0, z0}};
                for (int i = 0; i < 4; i++) {
                    wr.pos(ring[i][0], h - y, ring[i][1]).color(r, g, b, a).endVertex();
                    wr.pos(ring[i + 1][0], h - y, ring[i + 1][1]).color(r, g, b, a).endVertex();
                }
            }
            tess.draw();
        } finally {
            endLines();
        }
    }

    // ---------------------------------------------------------------- Hitboxes (F3+B)

    /**
     * Dessine la hitbox personnalisée. Renvoie {@code false} si le module est coupé : le rendu Vanilla s'applique.
     */
    public static boolean renderHitbox(Entity entity, double x, double y, double z, float partialTicks) {
        if (entity == null || !on("pvp_hitbox")) {
            return false;
        }
        AxisAlignedBB rawBb = entity.getEntityBoundingBox();
        if (rawBb == null) {
            return true;
        }
        beginLines(2.0F);
        GlStateManager.disableCull();
        try {
            AxisAlignedBB box = rawBb.offset(x - entity.posX, y - entity.posY, z - entity.posZ);
            outline(box, color("pvp_hitbox", "box_col", 0xFFFFFFFF));
            double eye = y + entity.getEyeHeight();
            if (entity instanceof EntityLivingBase && MashModules.bool("pvp_hitbox", "eye_line", true)) {
                outline(new AxisAlignedBB(box.minX, eye - 0.01D, box.minZ, box.maxX, eye + 0.01D, box.maxZ), 0xFFFF0000);
            }
            if (MashModules.bool("pvp_hitbox", "look_vec", false)) {
                Vec3 look = entity.getLook(partialTicks);
                if (look != null) {
                    Tessellator tess = Tessellator.getInstance();
                    WorldRenderer wr = tess.getWorldRenderer();
                    wr.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
                    wr.pos(x, eye, z).color(0, 0, 255, 255).endVertex();
                    wr.pos(x + look.xCoord * 2.0D, eye + look.yCoord * 2.0D, z + look.zCoord * 2.0D).color(0, 0, 255, 255).endVertex();
                    tess.draw();
                }
            }
        } finally {
            GlStateManager.enableCull();
            GlStateManager.enableLighting();
            endLines();
        }
        return true;
    }

    // ---------------------------------------------------------------- Barre de boss

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public void onBossBarPre(RenderGameOverlayEvent.Pre event) {
        if (event.type != RenderGameOverlayEvent.ElementType.BOSSHEALTH || !on("vis_bossbar")) {
            return;
        }
        int mode = MashModules.modeIdx("vis_bossbar", "mode", 0);
        float scale = MashModules.num("vis_bossbar", "scale", 1.0F);
        if (!Float.isFinite(scale) || scale <= 0.05F) {
            scale = 1.0F;
        }
        int center = event.resolution.getScaledWidth() / 2;
        if (mode == 0) {
            if (Math.abs(scale - 1.0F) > 0.005F) {
                pushScaledAround(center, scale);
                this.bossMatrixPushed = true;
            }
            return;
        }
        event.setCanceled(true);
        if (BossStatus.bossName != null && BossStatus.statusBarTime > 0) {
            BossStatus.statusBarTime--;
            if (mode == 1) {
                Minecraft mc = Minecraft.getMinecraft();
                FontRenderer font = mc != null ? mc.fontRendererObj : null;
                if (font != null) {
                    pushScaledAround(center, scale);
                    try {
                        font.drawStringWithShadow(BossStatus.bossName, center - font.getStringWidth(BossStatus.bossName) / 2, 2, 0xFFFFFF);
                    } finally {
                        GlStateManager.popMatrix();
                        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                    }
                }
            }
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public void onBossBarPost(RenderGameOverlayEvent.Post event) {
        if (event.type == RenderGameOverlayEvent.ElementType.BOSSHEALTH && this.bossMatrixPushed) {
            this.bossMatrixPushed = false;
            GlStateManager.popMatrix();
        }
    }

    private static void pushScaledAround(int centerX, float scale) {
        GlStateManager.pushMatrix();
        GlStateManager.translate(centerX * (1.0F - scale), 0.0F, 0.0F);
        GlStateManager.scale(scale, scale, 1.0F);
    }

    // ---------------------------------------------------------------- Coordonnées de mort

    @SubscribeEvent
    public void onDeathScreen(GuiOpenEvent event) {
        this.armedButton = null;
        Minecraft mc = Minecraft.getMinecraft();
        // Minecraft rouvre l'écran de mort à chaque tick tant que rien d'autre n'est affiché.
        if (mc == null || !(event.gui instanceof GuiGameOver) || mc.currentScreen instanceof GuiGameOver
                || mc.thePlayer == null || !on("wld_waypoints_local")) {
            return;
        }
        String where = MathHelper.floor_double(mc.thePlayer.posX) + " / "
                + MathHelper.floor_double(mc.thePlayer.posY) + " / "
                + MathHelper.floor_double(mc.thePlayer.posZ);
        mc.thePlayer.addChatMessage(new ChatComponentText("\u00a7b[MashClient]\u00a7r "
                + (PureFPSConfig.isEnglish() ? "You died at X / Y / Z: " : "Vous êtes mort en X / Y / Z : ") + "\u00a7e" + where));
    }

    // ---------------------------------------------------------------- Confirmation de déconnexion

    @SubscribeEvent
    public void onPauseMenuButton(GuiScreenEvent.ActionPerformedEvent.Pre event) {
        if (!(event.gui instanceof GuiIngameMenu) || event.button == null || event.button.id != DISCONNECT_BUTTON_ID
                || !on("wld_disconnect_confirm")) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (MashModules.bool("wld_disconnect_confirm", "pvp_only", true)
                && (mc == null || mc.isIntegratedServerRunning())) {
            return;
        }
        long now = System.currentTimeMillis();
        if (this.armedButton == event.button && now - this.disconnectArmedAtMs <= CONFIRM_WINDOW_MS) {
            this.armedButton = null;
            return;
        }
        this.armedButton = event.button;
        this.disconnectArmedAtMs = now;
        event.button.displayString = PureFPSConfig.isEnglish() ? "\u00a7eClick again to leave" : "\u00a7eCliquez encore pour quitter";
        event.setCanceled(true);
    }
}
