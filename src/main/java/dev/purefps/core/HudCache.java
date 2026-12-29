package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashHudRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiIngame;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.shader.Framebuffer;
import net.minecraft.world.border.WorldBorder;
import org.lwjgl.opengl.GL11;

import java.util.Objects;

/**
 * Dessine l'interface (HUD) dans une texture 125 fois par seconde au lieu de la redessiner à chaque image.
 * Les autres images recopient la texture avec un seul rectangle.
 * <p>
 * Inactif sous environ 250 FPS, dans les menus et quand un effet a besoin de l'image du monde (vignette) :
 * le HUD est alors dessiné normalement. Le viseur vanilla, qui inverse les couleurs du monde, reste dessiné
 * à chaque image.
 */
public final class HudCache {

    static long refreshNs = 8_000_000L;
    /** Au-dessus de cette durée d'image, le cache ferait gagner trop peu pour justifier la copie. */
    private static float maxFrameNs = 4_000_000.0F;

    /** Vrai pendant que le HUD est dessiné dans la texture. Lu par les mixins GlStateManager et GuiIngameForge. */
    public static boolean capturing;

    private static Framebuffer target;
    private static boolean incompatible;
    private static volatile boolean contentValid;
    private static long lastCaptureNs;
    private static long lastFrameNs;
    private static float frameNs = 16_000_000.0F;

    private static int lastSlot;
    private static int lastGuiScale;
    private static int lastPerspective;
    private static boolean lastDebug;
    private static boolean lastTab;
    private static Object lastWorld;
    private static String lastUiTheme;

    private HudCache() {
    }

    /** Invalide immédiatement la texture HUD (changement de thème, module, scoreboard ou langue). */
    public static void markDirty() {
        contentValid = false;
    }

    static boolean isContentValidForTest() {
        return contentValid;
    }

    /** Accès au viseur de GuiIngameForge (protégé), implémenté par mixin. */
    public interface CrosshairAccess {
        void purefps$drawCrosshair(int width, int height);
    }

    public static void render(Minecraft mc, GuiIngame gui, float partialTicks) {
        long now = System.nanoTime();
        long dt = now - lastFrameNs;
        lastFrameNs = now;
        if (dt > 0L && dt < 200_000_000L) {
            frameNs += (dt - frameNs) * 0.05F;
        }
        MashHudRenderer.onFrame(now);

        if (!isUsable(mc, gui)) {
            contentValid = false;
            gui.renderGameOverlay(partialTicks);
            return;
        }

        if (needsRefresh(mc, now)) {
            contentValid = capture(mc, gui, partialTicks);
            lastCaptureNs = now;
            if (!contentValid) {
                gui.renderGameOverlay(partialTicks);
                return;
            }
        }
        present(mc, gui);
    }

    private static boolean isUsable(Minecraft mc, GuiIngame gui) {
        return PureFPSConfig.enabled
                && PureFPSConfig.hudCache
                && PureFPSConfig.fastScoreboard
                && !incompatible
                && frameNs < maxFrameNs
                && mc.currentScreen == null
                && mc.theWorld != null
                && mc.thePlayer != null
                && gui instanceof CrosshairAccess
                && OpenGlHelper.isFramebufferEnabled()
                && !mc.gameSettings.anaglyph
                && !isVignetteVisible(mc);
    }

    /** La vignette assombrit le monde par multiplication : elle ne peut pas passer par une texture. */
    private static boolean isVignetteVisible(Minecraft mc) {
        if (!Minecraft.isFancyGraphicsEnabled()) {
            return false;
        }
        return !PureFPSConfig.disableVignette || isNearWorldBorder(mc);
    }

    public static boolean isNearWorldBorder(Minecraft mc) {
        WorldBorder border = mc.theWorld.getWorldBorder();
        return border != null
                && border.getClosestDistance(mc.thePlayer) < Math.max(border.getWarningDistance(), 5.0D);
    }

    private static boolean needsRefresh(Minecraft mc, long now) {
        int slot = mc.thePlayer.inventory.currentItem;
        int guiScale = mc.gameSettings.guiScale;
        int perspective = mc.gameSettings.thirdPersonView;
        boolean debug = mc.gameSettings.showDebugInfo;
        boolean tab = mc.gameSettings.keyBindPlayerList.isKeyDown();
        String uiTheme = PureFPSConfig.uiTheme;
        boolean changed = slot != lastSlot || guiScale != lastGuiScale || perspective != lastPerspective
                || debug != lastDebug || tab != lastTab || mc.theWorld != lastWorld
                || !Objects.equals(uiTheme, lastUiTheme)
                || target == null
                || target.framebufferWidth != mc.displayWidth
                || target.framebufferHeight != mc.displayHeight;
        lastSlot = slot;
        lastGuiScale = guiScale;
        lastPerspective = perspective;
        lastDebug = debug;
        lastTab = tab;
        lastWorld = mc.theWorld;
        lastUiTheme = uiTheme;
        return changed || !contentValid || isExpired(now, lastCaptureNs);
    }

    static boolean isExpired(long now, long captured) {
        long age = now - captured;
        return age < 0L || age >= refreshNs;
    }

    private static boolean capture(Minecraft mc, GuiIngame gui, float partialTicks) {
        int previous = GlStateCache.boundFramebuffer;
        if (previous < 0) {
            mc.getFramebuffer().bindFramebuffer(false);
            previous = mc.getFramebuffer().framebufferObject;
        }
        boolean intact = false;
        try {
            if (target == null) {
                target = new Framebuffer(mc.displayWidth, mc.displayHeight, true);
                target.setFramebufferColor(0.0F, 0.0F, 0.0F, 0.0F);
            } else if (target.framebufferWidth != mc.displayWidth || target.framebufferHeight != mc.displayHeight) {
                target.createBindFramebuffer(mc.displayWidth, mc.displayHeight);
            }
            GlStateManager.colorMask(true, true, true, true);
            GlStateManager.depthMask(true);
            target.framebufferClear();
            target.bindFramebuffer(true);
            capturing = true;
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
            gui.renderGameOverlay(partialTicks);
            // Un mod tiers qui change de cible pendant le HUD dessinerait hors de la texture.
            intact = GlStateCache.boundFramebuffer == target.framebufferObject;
        } finally {
            capturing = false;
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindFramebuffer(OpenGlHelper.GL_FRAMEBUFFER, previous);
            GlStateManager.viewport(0, 0, mc.displayWidth, mc.displayHeight);
        }
        if (!intact) {
            incompatible = true;
            MashLog.warnOnce("Cache du HUD désactivé : un autre mod change de cible de rendu",
                    new IllegalStateException("framebuffer"));
        }
        return intact;
    }

    private static void present(Minecraft mc, GuiIngame gui) {
        mc.entityRenderer.setupOverlayRendering();
        ScaledResolution res = new ScaledResolution(mc);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.disableLighting();
        GlStateManager.enableTexture2D();
        GlStateManager.enableAlpha();
        ((CrosshairAccess) gui).purefps$drawCrosshair(res.getScaledWidth(), res.getScaledHeight());

        double w = res.getScaledWidth_double();
        double h = res.getScaledHeight_double();
        GlStateManager.disableDepth();
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.enableBlend();
        // Les couleurs de la texture sont déjà multipliées par leur transparence.
        GlStateManager.tryBlendFuncSeparate(1, 771, 0, 1);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        GlStateManager.bindTexture(target.framebufferTexture);
        double u = (double) target.framebufferWidth / target.framebufferTextureWidth;
        double v = (double) target.framebufferHeight / target.framebufferTextureHeight;
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
        wr.pos(0.0D, h, 0.0D).tex(0.0D, 0.0D).endVertex();
        wr.pos(w, h, 0.0D).tex(u, 0.0D).endVertex();
        wr.pos(w, 0.0D, 0.0D).tex(u, v).endVertex();
        wr.pos(0.0D, 0.0D, 0.0D).tex(0.0D, v).endVertex();
        tessellator.draw();

        GlStateManager.bindTexture(0);
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.disableBlend();
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.enableDepth();
    }

    /** Facteur source du canal alpha qui garde une transparence exacte dans la texture. */
    public static int alphaSource(int dst) {
        return dst == 1 ? 0 : 1;
    }

    /** Facteur destination du canal alpha qui garde une transparence exacte dans la texture. */
    public static int alphaDest(int dst) {
        return dst == 1 ? 1 : (dst == 0 ? 0 : 771);
    }
}
