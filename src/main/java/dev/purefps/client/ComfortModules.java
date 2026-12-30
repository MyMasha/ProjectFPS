package dev.purefps.client;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashModules;
import net.minecraft.block.Block;
import net.minecraft.block.material.Material;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiGameOver;
import net.minecraft.client.gui.GuiIngameMenu;
import net.minecraft.client.renderer.GlStateManager;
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
 * coordonnées de mort et confirmation de déconnexion.
 * Zéro allocation et zéro lookup HashMap par frame sur tous les chemins chauds (cache 20 Hz + MashFlags O(1)).
 */
public final class ComfortModules {

    private static final int DISCONNECT_BUTTON_ID = 1;
    private static final long CONFIRM_WINDOW_MS = 4000L;
    private static final long SETTINGS_CACHE_INTERVAL_NS = 50_000_000L;

    // Cache local 20 Hz pour éviter les lookups HashMap MashModules sur chaque frame
    private static long lastSettingsSyncNs = 0L;
    private static float cachedBlockLineWidth = 2.0F;
    private static boolean cachedBlockFillFaces = false;
    private static int cachedBlockFillCol = 0x26F5B85C;
    private static boolean cachedBlockFillChroma = false;
    private static int cachedBlockLineCol = 0xCCF5B85C;
    private static boolean cachedBlockLineChroma = false;
    private static int cachedChunkGridCol = 0xAA38BDF8;
    private static boolean cachedChunkGridChroma = false;
    private static int cachedHitboxCol = 0xFFFFFFFF;
    private static boolean cachedHitboxChroma = false;
    private static boolean cachedHitboxEyeLine = true;
    private static boolean cachedHitboxLookVec = false;
    private static boolean cachedBossbarOn = true;
    private static int cachedBossbarMode = 0;
    private static float cachedBossbarScale = 1.0F;

    private boolean bossMatrixPushed;
    private long disconnectArmedAtMs;
    private GuiButton armedButton;

    private static boolean on(String id) {
        return PureFPSConfig.enabled && MashModules.isOn(id);
    }

    private static void syncHotSettingsIfNeeded() {
        long nowNs = System.nanoTime();
        long prev = lastSettingsSyncNs;
        if (prev != 0L && (nowNs - prev) < SETTINGS_CACHE_INTERVAL_NS && nowNs >= prev) {
            return;
        }
        lastSettingsSyncNs = nowNs;
        if (MashFlags.blockOverlayEnabled) {
            float lw = MashModules.num("vis_block_overlay", "line_width", 2.0F);
            if (!Float.isFinite(lw) || lw < 0.5F) {
                lw = 2.0F;
            } else if (lw > 10.0F) {
                lw = 10.0F;
            }
            cachedBlockLineWidth = lw;
            cachedBlockFillFaces = MashModules.bool("vis_block_overlay", "fill_faces", false);
            cachedBlockFillChroma = MashModules.isChroma("vis_block_overlay", "fill_col");
            cachedBlockFillCol = cachedBlockFillChroma
                    ? MashModules.col("vis_block_overlay", "fill_col", System.currentTimeMillis(), 0x26F5B85C)
                    : MashModules.rawCol("vis_block_overlay", "fill_col", 0x26F5B85C);
            cachedBlockLineChroma = MashModules.isChroma("vis_block_overlay", "line_col");
            cachedBlockLineCol = cachedBlockLineChroma
                    ? MashModules.col("vis_block_overlay", "line_col", System.currentTimeMillis(), 0xCCF5B85C)
                    : MashModules.rawCol("vis_block_overlay", "line_col", 0xCCF5B85C);
        }
        if (MashFlags.chunkBordersEnabled) {
            cachedChunkGridChroma = MashModules.isChroma("wld_chunk_borders", "grid_col");
            cachedChunkGridCol = cachedChunkGridChroma
                    ? MashModules.col("wld_chunk_borders", "grid_col", System.currentTimeMillis(), 0xAA38BDF8)
                    : MashModules.rawCol("wld_chunk_borders", "grid_col", 0xAA38BDF8);
        }
        if (MashFlags.hitboxEnabled) {
            cachedHitboxChroma = MashModules.isChroma("pvp_hitbox", "box_col");
            cachedHitboxCol = cachedHitboxChroma
                    ? MashModules.col("pvp_hitbox", "box_col", System.currentTimeMillis(), 0xFFFFFFFF)
                    : MashModules.rawCol("pvp_hitbox", "box_col", 0xFFFFFFFF);
            cachedHitboxEyeLine = MashModules.bool("pvp_hitbox", "eye_line", true);
            cachedHitboxLookVec = MashModules.bool("pvp_hitbox", "look_vec", false);
        }
        cachedBossbarOn = MashModules.isOn("vis_bossbar");
        if (cachedBossbarOn) {
            cachedBossbarMode = MashModules.modeIdx("vis_bossbar", "mode", 0);
            float scale = MashModules.num("vis_bossbar", "scale", 1.0F);
            cachedBossbarScale = (Float.isFinite(scale) && scale > 0.05F) ? scale : 1.0F;
        }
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

    /** Dessine les 12 arêtes d'une boîte sans allouer d'AxisAlignedBB intermédiaire. */
    private static void drawOutlinedBox(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            int argb
    ) {
        int r = argb >> 16 & 255;
        int g = argb >> 8 & 255;
        int b = argb & 255;
        int a = argb >>> 24;
        Tessellator tess = Tessellator.getInstance();
        WorldRenderer wr = tess.getWorldRenderer();
        wr.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
        // Face basse
        wr.pos(minX, minY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, minY, minZ).color(r, g, b, a).endVertex();
        // Face haute
        wr.pos(minX, maxY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, maxY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, maxY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, maxY, minZ).color(r, g, b, a).endVertex();
        // 4 arêtes verticales
        wr.pos(minX, minY, minZ).color(r, g, b, a).endVertex();
        wr.pos(minX, maxY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, minZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(maxX, maxY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, minY, maxZ).color(r, g, b, a).endVertex();
        wr.pos(minX, maxY, maxZ).color(r, g, b, a).endVertex();
        tess.draw();
    }

    // ---------------------------------------------------------------- Contour de bloc

    @SubscribeEvent
    public void onBlockHighlight(DrawBlockHighlightEvent event) {
        if (!PureFPSConfig.enabled || !MashFlags.blockOverlayEnabled
                || event.target == null || event.player == null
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
        syncHotSettingsIfNeeded();
        Entity p = event.player;
        double t = event.partialTicks;
        double ox = -(p.lastTickPosX + (p.posX - p.lastTickPosX) * t);
        double oy = -(p.lastTickPosY + (p.posY - p.lastTickPosY) * t);
        double oz = -(p.lastTickPosZ + (p.posZ - p.lastTickPosZ) * t);
        double minX = selected.minX - 0.002D + ox;
        double minY = selected.minY - 0.002D + oy;
        double minZ = selected.minZ - 0.002D + oz;
        double maxX = selected.maxX + 0.002D + ox;
        double maxY = selected.maxY + 0.002D + oy;
        double maxZ = selected.maxZ + 0.002D + oz;

        beginLines(cachedBlockLineWidth);
        try {
            if (cachedBlockFillFaces) {
                int fillCol = cachedBlockFillChroma
                        ? MashModules.col("vis_block_overlay", "fill_col", System.currentTimeMillis(), 0x26F5B85C)
                        : cachedBlockFillCol;
                fillBox(minX, minY, minZ, maxX, maxY, maxZ, fillCol);
            }
            int lineCol = cachedBlockLineChroma
                    ? MashModules.col("vis_block_overlay", "line_col", System.currentTimeMillis(), 0xCCF5B85C)
                    : cachedBlockLineCol;
            drawOutlinedBox(minX, minY, minZ, maxX, maxY, maxZ, lineCol);
        } finally {
            endLines();
        }
    }

    /** Remplit les 6 faces d'une boîte directement depuis des primitives (zéro allocation double[][]/int[]). */
    private static void fillBox(
            double x0, double y0, double z0,
            double x1, double y1, double z1,
            int argb
    ) {
        int r = argb >> 16 & 255;
        int g = argb >> 8 & 255;
        int b = argb & 255;
        int a = argb >>> 24;
        Tessellator tess = Tessellator.getInstance();
        WorldRenderer wr = tess.getWorldRenderer();
        GlStateManager.disableCull();
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            // Bas (y0)
            wr.pos(x0, y0, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y0, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y0, z1).color(r, g, b, a).endVertex();
            wr.pos(x0, y0, z1).color(r, g, b, a).endVertex();
            // Haut (y1)
            wr.pos(x0, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z0).color(r, g, b, a).endVertex();
            wr.pos(x0, y1, z0).color(r, g, b, a).endVertex();
            // Nord (z0)
            wr.pos(x0, y0, z0).color(r, g, b, a).endVertex();
            wr.pos(x0, y1, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y0, z0).color(r, g, b, a).endVertex();
            // Est (x1)
            wr.pos(x1, y0, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z0).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x1, y0, z1).color(r, g, b, a).endVertex();
            // Sud (z1)
            wr.pos(x1, y0, z1).color(r, g, b, a).endVertex();
            wr.pos(x1, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x0, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x0, y0, z1).color(r, g, b, a).endVertex();
            // Ouest (x0)
            wr.pos(x0, y0, z1).color(r, g, b, a).endVertex();
            wr.pos(x0, y1, z1).color(r, g, b, a).endVertex();
            wr.pos(x0, y1, z0).color(r, g, b, a).endVertex();
            wr.pos(x0, y0, z0).color(r, g, b, a).endVertex();
            tess.draw();
        } finally {
            GlStateManager.enableCull();
        }
    }

    // ---------------------------------------------------------------- Bordures de chunks

    private static void emitVerticalChunkStrip(WorldRenderer wr, double fx, double fz, double camY, int r, int g, int b, int a) {
        // Tronçons de 16 blocs : un trait unique passant derrière la caméra disparaît en mode Vulkan.
        for (int h = 0; h < 256; h += 16) {
            wr.pos(fx, (double) h - camY, fz).color(r, g, b, a).endVertex();
            wr.pos(fx, (double) (h + 16) - camY, fz).color(r, g, b, a).endVertex();
        }
    }

    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        if (!PureFPSConfig.enabled || !MashFlags.chunkBordersEnabled || event == null) {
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
        syncHotSettingsIfNeeded();
        double t = event.partialTicks;
        double x = view.lastTickPosX + (view.posX - view.lastTickPosX) * t;
        double y = view.lastTickPosY + (view.posY - view.lastTickPosY) * t;
        double z = view.lastTickPosZ + (view.posZ - view.lastTickPosZ) * t;
        double x0 = (MathHelper.floor_double(x) >> 4 << 4) - x;
        double z0 = (MathHelper.floor_double(z) >> 4 << 4) - z;
        double x1 = x0 + 16.0D;
        double z1 = z0 + 16.0D;
        int argb = cachedChunkGridChroma
                ? MashModules.col("wld_chunk_borders", "grid_col", System.currentTimeMillis(), 0xAA38BDF8)
                : cachedChunkGridCol;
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
                emitVerticalChunkStrip(wr, x0 + (double) i, z0, y, r, g, b, a);
                emitVerticalChunkStrip(wr, x0 + (double) i, z1, y, r, g, b, a);
                emitVerticalChunkStrip(wr, x0, z0 + (double) i, y, r, g, b, a);
                emitVerticalChunkStrip(wr, x1, z0 + (double) i, y, r, g, b, a);
            }
            for (int h = 0; h <= 256; h += 16) {
                double hy = (double) h - y;
                wr.pos(x0, hy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, hy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, hy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, hy, z1).color(r, g, b, a).endVertex();
                wr.pos(x1, hy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, hy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, hy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, hy, z0).color(r, g, b, a).endVertex();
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
        if (entity == null || !PureFPSConfig.enabled || !MashFlags.hitboxEnabled) {
            return false;
        }
        AxisAlignedBB rawBb = entity.getEntityBoundingBox();
        if (rawBb == null) {
            return true;
        }
        syncHotSettingsIfNeeded();
        beginLines(2.0F);
        GlStateManager.disableCull();
        try {
            double dx = x - entity.posX;
            double dy = y - entity.posY;
            double dz = z - entity.posZ;
            double minX = rawBb.minX + dx;
            double minY = rawBb.minY + dy;
            double minZ = rawBb.minZ + dz;
            double maxX = rawBb.maxX + dx;
            double maxY = rawBb.maxY + dy;
            double maxZ = rawBb.maxZ + dz;

            int boxCol = cachedHitboxChroma
                    ? MashModules.col("pvp_hitbox", "box_col", System.currentTimeMillis(), 0xFFFFFFFF)
                    : cachedHitboxCol;
            drawOutlinedBox(minX, minY, minZ, maxX, maxY, maxZ, boxCol);
            double eye = y + entity.getEyeHeight();
            if (entity instanceof EntityLivingBase && cachedHitboxEyeLine) {
                drawOutlinedBox(minX, eye - 0.01D, minZ, maxX, eye + 0.01D, maxZ, 0xFFFF0000);
            }
            if (cachedHitboxLookVec) {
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
        if (event.type != RenderGameOverlayEvent.ElementType.BOSSHEALTH || !PureFPSConfig.enabled) {
            return;
        }
        syncHotSettingsIfNeeded();
        if (!cachedBossbarOn) {
            return;
        }
        int mode = cachedBossbarMode;
        float scale = cachedBossbarScale;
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
