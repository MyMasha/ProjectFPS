package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.FastFontBatcher;
import dev.purefps.core.FastFontCaches;
import dev.purefps.core.FastSkullCache;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.ITextureObject;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IResource;
import net.minecraft.client.resources.IResourceManager;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Optimise massivement FontRenderer sans AUCUNE perte visuelle et avec ZÉRO allocation CallbackInfo sur le chemin chaud :
 * 1. @Overwrite zéro-allocation sur getStringWidth, drawString, setColor, renderDefaultChar, renderUnicodeChar et doDraw.
 * 2. Batching complet des glyphes ASCII, Unicode (changement de page sans casser le batch inutilement) et décorations §m/§n
 *    via FastFontBatcher (Ring VBO 512 Ko + VAO GL30 + EBO 16-bit partagé).
 * 3. Supprime l'allocation String.toLowerCase(Locale.ENGLISH) exécutée à chaque code couleur '§'.
 * 4. Applique le module Nick Hider (hyp_nick_hider) UNE seule fois par drawString (au lieu de 2x avec dropShadow).
 */
@Mixin(FontRenderer.class)
public abstract class MixinFontRenderer {

    @Unique
    private static final float PUREFPS_INV_128 = 1.0F / 128.0F;

    @Unique
    private static final float PUREFPS_INV_256 = 1.0F / 256.0F;

    @Unique
    private static final int[] PUREFPS_PREWARM_UNICODE_PAGES = {
            0x00, 0x26, 0x27, 0x25, 0x20, 0x21, 0x22, 0x23, 0x24, 0x28, 0x29, 0x2A, 0x2B, 0xFE, 0xFF
    };

    @Unique
    private static final ConcurrentHashMap<Integer, BufferedImage> PUREFPS_PREWARMED_PAGES = new ConcurrentHashMap<>();

    @Unique
    private static final AtomicInteger PUREFPS_PREWARM_GEN = new AtomicInteger(0);

    @Shadow
    @Final
    protected ResourceLocation locationFontTexture;

    @Shadow
    @Final
    private TextureManager renderEngine;

    @Shadow
    protected int[] charWidth;

    @Shadow
    protected byte[] glyphWidth;

    @Shadow
    public int FONT_HEIGHT;

    @Shadow
    protected float posX;

    @Shadow
    protected float posY;

    @Shadow
    private boolean strikethroughStyle;

    @Shadow
    private boolean underlineStyle;

    @Shadow(remap = false)
    protected abstract void bindTexture(ResourceLocation location);

    @Shadow(remap = false)
    protected abstract void enableAlpha();

    @Shadow
    protected abstract void resetStyles();

    @Shadow
    protected abstract int renderString(String text, float x, float y, int color, boolean dropShadow);

    @Shadow
    protected abstract ResourceLocation getUnicodePageLocation(int page);

    @Shadow
    public abstract int getCharWidth(char character);

    @Unique
    private final FastFontCaches.WidthCache purefps$widthCache = new FastFontCaches.WidthCache();

    @Unique
    private volatile Thread purefps$mainThread = null;

    @Unique
    private int purefps$asciiGlTextureId = -1;

    @Unique
    private final int[] purefps$unicodePageTexIds = new int[256];

    @Unique
    private final int[] purefps$ownedUnicodeGlTexIds = new int[256];

    @Unique
    private int purefps$stringBatchDepth = 0;

    @Unique
    private float purefps$curR = 1.0F;
    @Unique
    private float purefps$curG = 1.0F;
    @Unique
    private float purefps$curB = 1.0F;
    @Unique
    private float purefps$curA = 1.0F;

    @Inject(method = "onResourceManagerReload", at = @At("RETURN"))
    private void purefps$clearCacheOnReload(IResourceManager resourceManager, CallbackInfo ci) {
        this.purefps$widthCache.clear();
        this.purefps$asciiGlTextureId = -1;
        Arrays.fill(this.purefps$unicodePageTexIds, 0);
        for (int i = 0; i < this.purefps$ownedUnicodeGlTexIds.length; i++) {
            int ownedId = this.purefps$ownedUnicodeGlTexIds[i];
            if (ownedId > 0) {
                TextureUtil.deleteTexture(ownedId);
                this.purefps$ownedUnicodeGlTexIds[i] = 0;
            }
        }
        FastFontBatcher.invalidateGlState();
        FastSkullCache.clear();
        if (this.locationFontTexture != null && "textures/font/ascii.png".equals(this.locationFontTexture.getResourcePath())) {
            int gen = PUREFPS_PREWARM_GEN.incrementAndGet();
            PUREFPS_PREWARMED_PAGES.clear();
            if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && resourceManager != null) {
                purefps$startUnicodePrewarm(resourceManager, gen);
            }
        }
    }

    @Unique
    private static void purefps$startUnicodePrewarm(final IResourceManager resourceManager, final int gen) {
        Thread worker = new Thread(() -> {
            for (int page : PUREFPS_PREWARM_UNICODE_PAGES) {
                if (PUREFPS_PREWARM_GEN.get() != gen) {
                    return;
                }
                ResourceLocation loc = new ResourceLocation(String.format(Locale.ROOT, "textures/font/unicode_page_%02x.png", page));
                try {
                    IResource res = resourceManager.getResource(loc);
                    if (res == null) {
                        continue;
                    }
                    try (InputStream in = res.getInputStream()) {
                        if (in == null) {
                            continue;
                        }
                        BufferedImage img = TextureUtil.readBufferedImage(in);
                        if (img != null) {
                            if (PUREFPS_PREWARM_GEN.get() != gen) {
                                return;
                            }
                            PUREFPS_PREWARMED_PAGES.put(page, img);
                            if (PUREFPS_PREWARM_GEN.get() != gen) {
                                PUREFPS_PREWARMED_PAGES.remove(page, img);
                                return;
                            }
                        }
                    }
                } catch (IOException | RuntimeException ignored) {
                }
            }
        }, "PureFPS-UnicodePrewarm");
        worker.setDaemon(true);
        worker.setPriority(Thread.MIN_PRIORITY);
        worker.start();
    }

    @Inject(method = "setUnicodeFlag", at = @At("HEAD"))
    private void purefps$clearCacheOnUnicodeChange(boolean flag, CallbackInfo ci) {
        this.purefps$widthCache.clear();
    }

    /**
     * @author MashClient
     * @reason Suit la couleur courante sans CallbackInfo et évite glColor4f redondant en mode batché
     */
    @Overwrite(remap = false)
    protected void setColor(float r, float g, float b, float a) {
        this.purefps$curR = r;
        this.purefps$curG = g;
        this.purefps$curB = b;
        this.purefps$curA = a;
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastFontRenderer || this.purefps$stringBatchDepth <= 0) {
            GlStateManager.color(r, g, b, a);
        }
    }

    @Unique
    private void purefps$endStringBatch() {
        if (this.purefps$stringBatchDepth > 0) {
            this.purefps$stringBatchDepth--;
        }
        if (this.purefps$stringBatchDepth == 0 && !FastFontBatcher.isOuterBatchActive()) {
            FastFontBatcher.flushIfPending();
        }
    }

    /**
     * @author MashClient
     * @reason Zéro CallbackInfoReturnable, 1 seul applyNickHider par chaîne (shadow+fg partagés), batching continu
     */
    @Overwrite
    public int drawString(String text, float x, float y, int color, boolean dropShadow) {
        this.enableAlpha();
        this.resetStyles();
        text = FastFontCaches.applyNickHider(text);
        this.purefps$stringBatchDepth++;
        boolean prevShadowPass = FastFontBatcher.isShadowPass();
        int i;
        try {
            if (dropShadow) {
                FastFontBatcher.setShadowPass(true);
                i = this.renderString(text, x + 1.0F, y + 1.0F, color, true);
                FastFontBatcher.setShadowPass(false);
                i = Math.max(i, this.renderString(text, x, y, color, false));
            } else {
                FastFontBatcher.setShadowPass(false);
                i = this.renderString(text, x, y, color, false);
            }
        } finally {
            FastFontBatcher.setShadowPass(prevShadowPass);
            this.purefps$endStringBatch();
        }
        return i;
    }

    @Redirect(
            method = "renderStringAligned",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/gui/FontRenderer;renderString(Ljava/lang/String;FFIZ)I"
            )
    )
    private int purefps$batchRenderStringAligned(FontRenderer self, String text, float x, float y, int color, boolean dropShadow) {
        String processed = FastFontCaches.applyNickHider(text);
        this.purefps$stringBatchDepth++;
        boolean prevShadowPass = FastFontBatcher.isShadowPass();
        FastFontBatcher.setShadowPass(dropShadow);
        try {
            return this.renderString(processed, x, y, color, dropShadow);
        } finally {
            FastFontBatcher.setShadowPass(prevShadowPass);
            this.purefps$endStringBatch();
        }
    }

    @Unique
    private void purefps$drawImmediateGlyphQuad(float u0, float v0, float u1, float v1, float drawW, float italicOff) {
        float x = this.posX;
        float y = this.posY;
        float yBot = y + 7.99F;
        GL11.glBegin(GL11.GL_TRIANGLE_STRIP);
        GL11.glTexCoord2f(u0, v0);
        GL11.glVertex3f(x + italicOff, y, 0.0F);
        GL11.glTexCoord2f(u0, v1);
        GL11.glVertex3f(x - italicOff, yBot, 0.0F);
        GL11.glTexCoord2f(u1, v0);
        GL11.glVertex3f(x + drawW + italicOff, y, 0.0F);
        GL11.glTexCoord2f(u1, v1);
        GL11.glVertex3f(x + drawW - italicOff, yBot, 0.0F);
        GL11.glEnd();
    }

    /**
     * @author MashClient
     * @reason Batching zéro-allocation des glyphes ASCII via FastFontBatcher (4 sommets indexés, Ring VBO + VAO)
     */
    @Overwrite
    protected float renderDefaultChar(int ch, boolean italic) {
        if (this.charWidth == null || ch < 0 || ch >= this.charWidth.length) {
            return 0.0F;
        }
        int col = (ch & 15) * 8;
        int row = (ch >>> 4) * 8;
        float italicOff = italic ? 1.0F : 0.0F;
        int w = this.charWidth[ch];
        float widthMinusEps = (float) w - 0.01F;

        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && this.purefps$stringBatchDepth > 0) {
            int texId = this.purefps$resolveAsciiGlTextureId();
            if (texId > 0) {
                FastFontBatcher.appendAsciiGlyph(
                        texId,
                        this.posX,
                        this.posY,
                        col,
                        row,
                        widthMinusEps,
                        italicOff,
                        this.purefps$curR,
                        this.purefps$curG,
                        this.purefps$curB,
                        this.purefps$curA
                );
                return (float) w;
            }
        }

        GlStateManager.color(this.purefps$curR, this.purefps$curG, this.purefps$curB, this.purefps$curA);
        int texId = (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer) ? this.purefps$resolveAsciiGlTextureId() : -1;
        if (texId > 0) {
            GlStateManager.bindTexture(texId);
        } else {
            this.bindTexture(this.locationFontTexture);
        }

        float drawW = widthMinusEps - 1.0F;
        this.purefps$drawImmediateGlyphQuad(
                (float) col * PUREFPS_INV_128,
                (float) row * PUREFPS_INV_128,
                ((float) col + drawW) * PUREFPS_INV_128,
                ((float) row + 7.99F) * PUREFPS_INV_128,
                drawW,
                italicOff
        );
        return (float) w;
    }

    /**
     * @author MashClient
     * @reason Route les glyphes Unicode (✓, ✗, ✪, ❤ Hypixel) dans FastFontBatcher sans casser le batch tant que la page reste identique
     */
    @Overwrite
    protected float renderUnicodeChar(char ch, boolean italic) {
        if (this.glyphWidth == null || ch >= this.glyphWidth.length) {
            return 0.0F;
        }
        byte packedBounds = this.glyphWidth[ch];
        if (packedBounds == 0) {
            return 0.0F;
        }
        int pageIndex = ch >>> 8;
        float glyphStart = (float) ((packedBounds & 0xFF) >>> 4);
        float glyphEnd = (float) ((packedBounds & 0x0F) + 1);
        float texU = (float) ((ch & 15) * 16) + glyphStart;
        float texV = (float) (((ch & 255) >>> 4) * 16);
        float span = glyphEnd - glyphStart - 0.02F;
        float italicSkew = italic ? 1.0F : 0.0F;
        float u0 = texU * PUREFPS_INV_256;
        float v0 = texV * PUREFPS_INV_256;
        float u1 = (texU + span) * PUREFPS_INV_256;
        float v1 = (texV + 15.98F) * PUREFPS_INV_256;
        float drawW = span * 0.5F;
        float advance = (glyphEnd - glyphStart) * 0.5F + 1.0F;

        int resolvedFallbackTex = -1;
        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer) {
            if (this.purefps$stringBatchDepth > 0) {
                int pageTexId = this.purefps$resolveUnicodePageGlTextureId(pageIndex);
                if (pageTexId > 0) {
                    FastFontBatcher.appendUnicodeGlyph(
                            pageTexId,
                            this.posX,
                            this.posY,
                            u0,
                            v0,
                            u1,
                            v1,
                            drawW,
                            italicSkew,
                            this.purefps$curR,
                            this.purefps$curG,
                            this.purefps$curB,
                            this.purefps$curA
                    );
                    return advance;
                }
            } else {
                resolvedFallbackTex = this.purefps$resolveUnicodePageGlTextureId(pageIndex);
            }
        }

        FastFontBatcher.flushIfPending();
        GlStateManager.color(this.purefps$curR, this.purefps$curG, this.purefps$curB, this.purefps$curA);
        if (resolvedFallbackTex > 0) {
            GlStateManager.bindTexture(resolvedFallbackTex);
        } else {
            this.bindTexture(this.getUnicodePageLocation(pageIndex));
        }
        this.purefps$drawImmediateGlyphQuad(u0, v0, u1, v1, drawW, italicSkew);
        return advance;
    }

    /**
     * @author MashClient
     * @reason Supprime le @Inject (1.2-2.4M CallbackInfo/s) et batche les barres §m/§n dans FastFontBatcher sans flush par caractère
     */
    @Overwrite(remap = false)
    protected void doDraw(float advance) {
        if (this.strikethroughStyle || this.underlineStyle) {
            if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && this.purefps$stringBatchDepth > 0) {
                if (this.strikethroughStyle) {
                    float yBot = this.posY + (float) (this.FONT_HEIGHT / 2);
                    FastFontBatcher.appendDecorationQuad(
                            this.posX,
                            yBot - 1.0F,
                            this.posX + advance,
                            yBot,
                            this.purefps$curR,
                            this.purefps$curG,
                            this.purefps$curB,
                            this.purefps$curA
                    );
                }
                if (this.underlineStyle) {
                    float yBot = this.posY + (float) this.FONT_HEIGHT;
                    FastFontBatcher.appendDecorationQuad(
                            this.posX - 1.0F,
                            yBot - 1.0F,
                            this.posX + advance,
                            yBot,
                            this.purefps$curR,
                            this.purefps$curG,
                            this.purefps$curB,
                            this.purefps$curA
                    );
                }
            } else {
                FastFontBatcher.flushIfPending();
                GlStateManager.color(this.purefps$curR, this.purefps$curG, this.purefps$curB, this.purefps$curA);
                if (this.strikethroughStyle) {
                    float midY = this.posY + (float) (this.FONT_HEIGHT / 2);
                    purefps$drawDecorationQuadImmediate(this.posX, midY - 1.0F, this.posX + advance, midY);
                }
                if (this.underlineStyle) {
                    float bottomY = this.posY + (float) this.FONT_HEIGHT;
                    purefps$drawDecorationQuadImmediate(this.posX - 1.0F, bottomY - 1.0F, this.posX + advance, bottomY);
                }
            }
        }
        this.posX += (float) ((int) advance);
    }

    @Unique
    private static void purefps$drawDecorationQuadImmediate(float x0, float y0, float x1, float y1) {
        Tessellator tess = Tessellator.getInstance();
        WorldRenderer wr = tess.getWorldRenderer();
        GlStateManager.disableTexture2D();
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION);
            wr.pos((double) x0, (double) y1, 0.0D).endVertex();
            wr.pos((double) x1, (double) y1, 0.0D).endVertex();
            wr.pos((double) x1, (double) y0, 0.0D).endVertex();
            wr.pos((double) x0, (double) y0, 0.0D).endVertex();
            tess.draw();
        } finally {
            GlStateManager.enableTexture2D();
        }
    }

    /**
     * @author PureFPS
     * @reason Cache O(1) zéro-allocation découplé de fastFontRenderer + check thread client O(1) sans Minecraft.getMinecraft()
     */
    @Overwrite
    public int getStringWidth(String text) {
        if (text == null) {
            return 0;
        }
        text = FastFontCaches.applyNickHider(text);
        if (text == null) {
            return 0;
        }
        boolean useCache = false;
        if (PureFPSConfig.enabled) {
            Thread main = this.purefps$mainThread;
            if (main == null) {
                Minecraft mc = Minecraft.getMinecraft();
                if (mc != null && mc.isCallingFromMinecraftThread()) {
                    main = Thread.currentThread();
                    this.purefps$mainThread = main;
                }
            }
            useCache = (main != null && Thread.currentThread() == main);
        }
        if (useCache) {
            int cached = this.purefps$widthCache.get(text);
            if (cached >= 0) {
                return cached;
            }
        }

        int width = 0;
        boolean bold = false;
        int len = text.length();

        for (int i = 0; i < len; ++i) {
            char ch = text.charAt(i);
            int charWidth = this.getCharWidth(ch);

            if (charWidth < 0 && i < len - 1) {
                ++i;
                ch = text.charAt(i);
                if (ch == 'l' || ch == 'L') {
                    bold = true;
                } else if (ch == 'r' || ch == 'R') {
                    bold = false;
                }
                charWidth = 0;
            }

            width += charWidth;
            if (bold && charWidth > 0) {
                ++width;
            }
        }

        if (useCache) {
            this.purefps$widthCache.put(text, width);
        }
        return width;
    }

    @Unique
    private int purefps$resolveGlTextureId(ResourceLocation loc) {
        if (this.renderEngine == null || loc == null) {
            return -1;
        }
        ITextureObject tex = this.renderEngine.getTexture(loc);
        if (tex == null) {
            this.bindTexture(loc);
            tex = this.renderEngine.getTexture(loc);
        }
        return tex != null ? tex.getGlTextureId() : -1;
    }

    @Unique
    private int purefps$resolveAsciiGlTextureId() {
        int texId = this.purefps$asciiGlTextureId;
        if (texId > 0) {
            return texId;
        }
        texId = this.purefps$resolveGlTextureId(this.locationFontTexture);
        if (texId > 0) {
            this.purefps$asciiGlTextureId = texId;
        }
        return texId;
    }

    @Inject(method = "loadGlyphTexture", at = @At("HEAD"), cancellable = true)
    private void purefps$loadPrewarmedGlyphTexture(int page, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastFontRenderer) {
            return;
        }
        int texId = this.purefps$resolveUnicodePageGlTextureId(page);
        if (texId > 0) {
            GlStateManager.bindTexture(texId);
            ci.cancel();
        }
    }

    @Unique
    private int purefps$tryUploadPrewarmedUnicodePage(int page) {
        BufferedImage img = PUREFPS_PREWARMED_PAGES.remove(page);
        if (img == null) {
            return -1;
        }
        FastFontBatcher.flushIfPending();
        int glTexId = TextureUtil.glGenTextures();
        if (glTexId <= 0) {
            return -1;
        }
        try {
            TextureUtil.uploadTextureImageAllocate(glTexId, img, false, false);
        } catch (RuntimeException e) {
            TextureUtil.deleteTexture(glTexId);
            return -1;
        }
        int prevOwned = this.purefps$ownedUnicodeGlTexIds[page];
        if (prevOwned > 0 && prevOwned != glTexId) {
            TextureUtil.deleteTexture(prevOwned);
        }
        this.purefps$ownedUnicodeGlTexIds[page] = glTexId;
        this.purefps$unicodePageTexIds[page] = glTexId;
        return glTexId;
    }

    @Unique
    private int purefps$resolveUnicodePageGlTextureId(int page) {
        if (page < 0 || page >= 256) {
            return -1;
        }
        int cached = this.purefps$unicodePageTexIds[page];
        if (cached > 0) {
            return cached;
        }
        ResourceLocation loc = this.getUnicodePageLocation(page);
        if (this.renderEngine != null && loc != null) {
            ITextureObject existing = this.renderEngine.getTexture(loc);
            if (existing != null) {
                PUREFPS_PREWARMED_PAGES.remove(page);
                int existingId = existing.getGlTextureId();
                if (existingId > 0) {
                    this.purefps$unicodePageTexIds[page] = existingId;
                    return existingId;
                }
            }
        }
        int prewarmedId = this.purefps$tryUploadPrewarmedUnicodePage(page);
        if (prewarmedId > 0) {
            return prewarmedId;
        }
        int id = this.purefps$resolveGlTextureId(loc);
        if (id > 0) {
            this.purefps$unicodePageTexIds[page] = id;
            return id;
        }
        return -1;
    }

    @Redirect(
            method = "renderStringAtPos",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/String;toLowerCase(Ljava/util/Locale;)Ljava/lang/String;",
                    remap = false
            )
    )
    private String purefps$avoidToLowerCaseAllocation(String text, Locale locale) {
        if (text == null) {
            return "";
        }
        return PureFPSConfig.enabled ? text : text.toLowerCase(locale);
    }

    @Redirect(
            method = "renderStringAtPos",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/lang/String;indexOf(I)I",
                    ordinal = 0,
                    remap = false
            )
    )
    private int purefps$fastFormatCodeIndex(String formatAlphabet, int ch) {
        if (PureFPSConfig.enabled) {
            return FastFontCaches.lookupFormatIndex(ch);
        }
        return formatAlphabet != null ? formatAlphabet.indexOf(ch) : -1;
    }
}
