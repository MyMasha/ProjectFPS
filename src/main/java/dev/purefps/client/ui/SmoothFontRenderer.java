package dev.purefps.client.ui;

import dev.purefps.core.FastFontCaches;
import dev.purefps.core.GlStateCache;
import dev.purefps.core.PersistentRingBuffer;
import dev.purefps.core.QuadIndexBuffer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Police TrueType haute définition anti-aliasée (MashClient 4.5.15) :
 * - Supprime le double-baking (conserve pendingAtlasImage entre getStringWidth/getHeight et ensureUploaded).
 * - Accès direct au tampon DataBufferInt (zéro copie pixels[] / getRGB / setRGB).
 * - Tailles d'atlas calibrées au plus juste (512x512 / 1024x512 / 1024x1024 / 2048x1024 -> VRAM divisée par 2 à 4).
 * - Applique applyNickHider une seule fois par appel (jamais 2 fois pour l'ombre).
 * - Rendu sur Ring VBO GL_TRIANGLES + VAO GL30 + QuadIndexBuffer (zéro GL_QUADS / Tessellator).
 */
public final class SmoothFontRenderer {

    private static final float HUD_SCALE_DIVISOR = 3.0F;
    private static final float DESKTOP_SCALE_DIVISOR = 2.0F;

    private static final int GLYPH_SLOTS = 270;
    private static final int SLOT_BULLET = 256;    // •
    private static final int SLOT_EM_DASH = 257;   // —
    private static final int SLOT_EN_DASH = 258;   // –
    private static final int SLOT_ARROW = 259;     // →
    private static final int SLOT_CHECK = 260;     // ✓
    private static final int SLOT_STAR = 261;      // ★
    private static final int SLOT_STAR_OUT = 262;  // ☆
    private static final int SLOT_GEAR = 263;      // ⚙
    private static final int SLOT_PLAY = 264;      // ▶
    private static final int SLOT_HEART = 265;     // ♥
    private static final int SLOT_OE_LOWER = 266;  // œ
    private static final int SLOT_OE_UPPER = 267;  // Œ
    private static final int SLOT_ELLIPSIS = 268;  // …
    private static final int SLOT_RSQUO = 269;     // ’

    // Cache borné (512 entrées, zéro boxing) pour wrapTwoLines (0 allocation String en régime permanent)
    private static final int WRAP_CACHE_SIZE = 512;
    private static final int WRAP_CACHE_MASK = WRAP_CACHE_SIZE - 1;

    // Ring VBO partagé : 24 octets/sommet (XYZ 12B + UV 8B + RGBA 4B), 4 sommets/glyphe + QuadIndexBuffer
    private static final int VERT_STRIDE = 24;
    private static final int MAX_BATCH_QUADS = 2048;
    private static final int MAX_BATCH_VERTS = MAX_BATCH_QUADS * 4;
    private static final int RING_CAPACITY_VERTS = 16384; // 384 Ko par région (triple-bufférisé persistant = 1.125 Mo)
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERT_STRIDE;
    private static final boolean IS_LITTLE_ENDIAN = ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN;

    private static final ByteBuffer CPU_VERTS = ByteBuffer.allocateDirect(MAX_BATCH_VERTS * VERT_STRIDE)
            .order(ByteOrder.nativeOrder());
    private static int queuedQuads = 0;
    private static int cpuWriteOff = 0;

    private static boolean glCapsChecked = false;
    private static boolean vboReady = false;
    private static boolean gl30Ready = false;
    private static boolean gl32Ready = false;
    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERT_STRIDE);
    private static int ringVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;

    private static SmoothFontRenderer activeBatchFont = null;

    // Fontes HUD (ScaledResolution)
    private static SmoothFontRenderer titleFont;
    private static SmoothFontRenderer subtitleFont;
    private static SmoothFontRenderer bodyFont;
    private static SmoothFontRenderer smallFont;

    // Fontes Bureau (Viewport 1280x720 style Launcher Singularity)
    private static SmoothFontRenderer uiHeroFont;
    private static SmoothFontRenderer uiHeaderFont;
    private static SmoothFontRenderer uiCardTitleFont;
    private static SmoothFontRenderer uiBodyFont;
    private static SmoothFontRenderer uiSmallFont;
    private static SmoothFontRenderer uiBoldSmallFont;

    private final int awtStyle;
    private final int awtPixelSize;
    private final float scaleDivisor;
    private final int atlasWidth;
    private final int atlasHeight;
    private final Glyph[] glyphs = new Glyph[GLYPH_SLOTS];
    private final FastFontCaches.WidthCache widthCache = new FastFontCaches.WidthCache();
    private final String[] wrapCacheText = new String[WRAP_CACHE_SIZE];
    private final int[] wrapCacheW1 = new int[WRAP_CACHE_SIZE];
    private final int[] wrapCacheW2 = new int[WRAP_CACHE_SIZE];
    private final String[] wrapCacheL1 = new String[WRAP_CACHE_SIZE];
    private final String[] wrapCacheL2 = new String[WRAP_CACHE_SIZE];
    private float fontHeightGui = 9.0F;
    private float ascentGui = 7.0F;
    private float capCenterOffsetGui = 4.2F;
    private int textureId = -1;
    private boolean metricsBaked = false;
    private BufferedImage pendingAtlasImage = null;
    private int bakeCount = 0;
    private boolean batching = false;
    private boolean batchUsingVbo = false;
    private SmoothFontRenderer suspendedBatchFont = null;

    private static final class Glyph {
        float u0;
        float v0;
        float u1;
        float v1;
        float widthGui;
        float heightGui;
        float advanceGui;
    }

    private SmoothFontRenderer(int awtStyle, int awtPixelSize, float scaleDivisor, int atlasWidth, int atlasHeight) {
        this.awtStyle = awtStyle;
        this.awtPixelSize = awtPixelSize;
        this.scaleDivisor = (Float.isFinite(scaleDivisor) && scaleDivisor > 0.0F) ? scaleDivisor : 1.0F;
        this.atlasWidth = atlasWidth;
        this.atlasHeight = atlasHeight;
    }

    // =========================================================================
    // Fontes HUD (ScaledResolution)
    // =========================================================================
    public static SmoothFontRenderer title() {
        if (titleFont == null) {
            titleFont = new SmoothFontRenderer(Font.BOLD, 48, HUD_SCALE_DIVISOR, 1024, 1024);
        }
        return titleFont;
    }

    public static SmoothFontRenderer subtitle() {
        if (subtitleFont == null) {
            subtitleFont = new SmoothFontRenderer(Font.BOLD, 31, HUD_SCALE_DIVISOR, 1024, 512);
        }
        return subtitleFont;
    }

    public static SmoothFontRenderer body() {
        if (bodyFont == null) {
            bodyFont = new SmoothFontRenderer(Font.BOLD, 26, HUD_SCALE_DIVISOR, 1024, 1024);
        }
        return bodyFont;
    }

    public static SmoothFontRenderer small() {
        if (smallFont == null) {
            smallFont = new SmoothFontRenderer(Font.PLAIN, 22, HUD_SCALE_DIVISOR, 512, 512);
        }
        return smallFont;
    }

    /**
     * Sélectionne dynamiquement l'atlas HUD le plus net ({@code small()} / {@code body()} / {@code subtitle()})
     * selon {@code effectiveScale * guiScaleFactor} pour éviter tout flou au-delà de 1.4x.
     */
    public static SmoothFontRenderer selectHudAtlas(float effectiveScale, float guiScaleFactor) {
        float safeScale = (Float.isFinite(effectiveScale) && effectiveScale > 0.0F) ? effectiveScale : 1.0F;
        float safeGui = (Float.isFinite(guiScaleFactor) && guiScaleFactor > 0.0F) ? guiScaleFactor : 1.0F;
        float combined = safeScale * safeGui;
        if (combined > 3.60F || safeScale > 1.80F) {
            return subtitle();
        }
        if (combined > 2.80F || safeScale > 1.40F) {
            return body();
        }
        return small();
    }

    /**
     * Ratio d'échelle permettant d'afficher cet atlas à la hauteur visuelle exacte de {@code small()},
     * garantissant des métriques HUD cohérentes à toute échelle.
     */
    public float getHudMetricScaleRelativeToSmall() {
        SmoothFontRenderer ref = small();
        if (this == ref) {
            return 1.0F;
        }
        float refH = ref.getHeight();
        float myH = this.getHeight();
        if (!Float.isFinite(refH) || !Float.isFinite(myH) || myH <= 0.01F) {
            return 1.0F;
        }
        return refH / myH;
    }

    // =========================================================================
    // Fontes Bureau (Viewport 1280x720 style Launcher)
    // =========================================================================
    public static SmoothFontRenderer uiHero() {
        if (uiHeroFont == null) {
            uiHeroFont = new SmoothFontRenderer(Font.BOLD, 70, DESKTOP_SCALE_DIVISOR, 2048, 1024);
        }
        return uiHeroFont;
    }

    public static SmoothFontRenderer uiHeader() {
        if (uiHeaderFont == null) {
            uiHeaderFont = new SmoothFontRenderer(Font.BOLD, 42, DESKTOP_SCALE_DIVISOR, 1024, 1024);
        }
        return uiHeaderFont;
    }

    public static SmoothFontRenderer uiCardTitle() {
        if (uiCardTitleFont == null) {
            uiCardTitleFont = new SmoothFontRenderer(Font.BOLD, 30, DESKTOP_SCALE_DIVISOR, 1024, 512);
        }
        return uiCardTitleFont;
    }

    public static SmoothFontRenderer uiBody() {
        if (uiBodyFont == null) {
            uiBodyFont = new SmoothFontRenderer(Font.PLAIN, 26, DESKTOP_SCALE_DIVISOR, 1024, 512);
        }
        return uiBodyFont;
    }

    public static SmoothFontRenderer uiSmall() {
        if (uiSmallFont == null) {
            uiSmallFont = new SmoothFontRenderer(Font.PLAIN, 23, DESKTOP_SCALE_DIVISOR, 512, 512);
        }
        return uiSmallFont;
    }

    public static SmoothFontRenderer uiBoldSmall() {
        if (uiBoldSmallFont == null) {
            uiBoldSmallFont = new SmoothFontRenderer(Font.BOLD, 23, DESKTOP_SCALE_DIVISOR, 512, 512);
        }
        return uiBoldSmallFont;
    }

    public int getBakeCountForTest() {
        return this.bakeCount;
    }

    public boolean hasPendingAtlasImageForTest() {
        return this.pendingAtlasImage != null;
    }

    public BufferedImage bakeAtlasImage() {
        if (this.pendingAtlasImage != null) {
            return this.pendingAtlasImage;
        }
        int width = this.atlasWidth;
        int height = this.atlasHeight;
        Font font = createBestFont(this.awtStyle, this.awtPixelSize);
        Font fallbackFont = new Font(Font.DIALOG, this.awtStyle, this.awtPixelSize);
        BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
            g.setFont(font);
            g.setColor(Color.WHITE);

            FontMetrics primaryFm = g.getFontMetrics(font);
            FontMetrics fallbackFm = g.getFontMetrics(fallbackFont);
            int ascent = primaryFm.getAscent();
            int lineH = primaryFm.getHeight();
            this.fontHeightGui = lineH / this.scaleDivisor;
            this.ascentGui = ascent / this.scaleDivisor;
            java.awt.geom.Rectangle2D capBounds = font.createGlyphVector(g.getFontRenderContext(), "H").getVisualBounds();
            if (capBounds != null && capBounds.getHeight() > 0.5D) {
                float capMidPx = ascent + (float) (capBounds.getMinY() + capBounds.getMaxY()) * 0.5F;
                this.capCenterOffsetGui = (capMidPx - 3.0F) / this.scaleDivisor;
            } else {
                this.capCenterOffsetGui = (ascent * 0.64F - 3.0F) / this.scaleDivisor;
            }

            int pad = 4;
            int penX = pad;
            int penY = pad;
            int rowHeight = lineH + pad * 2;
            float invW = 1.0F / (float) width;
            float invH = 1.0F / (float) height;

            for (int slot = 32; slot < GLYPH_SLOTS; slot++) {
                if (slot >= 127 && slot < 160) {
                    continue;
                }
                char ch = slotToChar(slot);
                boolean usePrimary = font.canDisplay(ch);
                Font activeFont = usePrimary ? font : fallbackFont;
                FontMetrics activeFm = usePrimary ? primaryFm : fallbackFm;
                String s = String.valueOf(ch);
                int charAdvance = Math.max(1, activeFm.charWidth(ch));
                int cellW = charAdvance + pad * 2;
                int cellH = lineH + pad;

                if (penX + cellW + pad >= width) {
                    penX = pad;
                    penY += rowHeight;
                }
                if (penY + cellH >= height) {
                    break;
                }

                g.setFont(activeFont);
                g.drawString(s, penX + (pad >> 1), penY + ascent);

                Glyph glyph = new Glyph();
                glyph.u0 = (float) penX * invW;
                glyph.v0 = (float) penY * invH;
                glyph.u1 = (float) (penX + cellW) * invW;
                glyph.v1 = (float) (penY + cellH) * invH;
                glyph.widthGui = cellW / this.scaleDivisor;
                glyph.heightGui = cellH / this.scaleDivisor;
                glyph.advanceGui = charAdvance / this.scaleDivisor;
                this.glyphs[slot] = glyph;

                penX += cellW + pad;
            }
        } finally {
            g.dispose();
        }

        // Mutation directe du tampon DataBufferInt (0 allocation int[], supprime getRGB + setRGB)
        int[] pixels = ((DataBufferInt) img.getRaster().getDataBuffer()).getData();
        for (int i = 0, n = pixels.length; i < n; i++) {
            pixels[i] = (pixels[i] & 0xFF000000) | 0x00FFFFFF;
        }

        this.metricsBaked = true;
        this.bakeCount++;
        if (this.textureId <= 0) {
            this.pendingAtlasImage = img;
        }
        return img;
    }

    private void ensureUploaded() {
        if (this.textureId > 0) {
            return;
        }
        BufferedImage img = this.pendingAtlasImage;
        if (img == null) {
            img = bakeAtlasImage();
        }
        this.pendingAtlasImage = null;
        int id = TextureUtil.glGenTextures();
        if (id <= 0) {
            return;
        }
        try {
            TextureUtil.uploadTextureImageAllocate(id, img, true, true);
            this.textureId = id;
        } catch (RuntimeException | Error e) {
            try {
                TextureUtil.deleteTexture(id);
            } catch (Exception | LinkageError ignored) {
            }
            throw e;
        }
    }

    /**
     * Libère proprement la texture OpenGL et les caches mémoire de cette police (idempotent).
     */
    public void dispose() {
        if (this.batching) {
            this.batching = false;
            this.suspendedBatchFont = null;
            if (activeBatchFont == this) {
                activeBatchFont = null;
            }
        }
        int id = this.textureId;
        this.textureId = -1;
        if (id > 0) {
            try {
                TextureUtil.deleteTexture(id);
            } catch (Exception | LinkageError ignored) {
            }
        }
        this.pendingAtlasImage = null;
        this.widthCache.clear();
        java.util.Arrays.fill(this.wrapCacheText, null);
        java.util.Arrays.fill(this.wrapCacheL1, null);
        java.util.Arrays.fill(this.wrapCacheL2, null);
    }

    /**
     * Libère toutes les textures d'atlas et les buffers OpenGL partagés (Ring VBO / VAO).
     */
    public static void disposeAll() {
        SmoothFontRenderer[] all = {
                titleFont, subtitleFont, bodyFont, smallFont,
                uiHeroFont, uiHeaderFont, uiCardTitleFont, uiBodyFont, uiSmallFont, uiBoldSmallFont
        };
        for (SmoothFontRenderer f : all) {
            if (f != null) {
                f.dispose();
            }
        }
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        RING.destroy();
        queuedQuads = 0;
        cpuWriteOff = 0;
        CPU_VERTS.clear();
        activeBatchFont = null;
        glCapsChecked = false;
        vboReady = false;
        gl30Ready = false;
        gl32Ready = false;
    }

    public float getHeight() {
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        return this.fontHeightGui;
    }

    public float getAscent() {
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        return this.ascentGui;
    }

    /**
     * Retourne la coordonnée Y optiquement centrée pour dessiner une ligne dans la boîte {@code [boxY, boxY + boxH]}.
     */
    public float getCenteredY(float boxY, float boxH) {
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        return boxY + boxH * 0.5F - this.capCenterOffsetGui;
    }

    /**
     * Dessine une chaîne centrée verticalement (optique sur hauteur de capitale) dans {@code [boxY, boxY + boxH]}.
     */
    public void drawVerticallyCentered(String text, float x, float boxY, float boxH, int argb, boolean centeredX) {
        drawVerticallyCentered(text, x, boxY, boxH, argb, centeredX, false);
    }

    public void drawVerticallyCentered(
            String text,
            float x,
            float boxY,
            float boxH,
            int argb,
            boolean centeredX,
            boolean shadow
    ) {
        if (text == null || text.isEmpty() || !Float.isFinite(x) || !Float.isFinite(boxY) || !Float.isFinite(boxH)) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        float drawY = getCenteredY(boxY, boxH);
        float drawX = centeredX ? (x - getStringWidthRaw(resolved) * 0.5F) : x;
        drawRawScaled(resolved, drawX, drawY, 1.0F, argb, shadow);
    }

    /**
     * Découpe un texte en au plus 2 lignes avec cache borné (512 entrées, 0 allocation en régime permanent).
     * Tronque proprement avec {@code …} uniquement si la ligne 2 dépasse {@code maxLine2W}.
     */
    public void wrapTwoLines(String text, float maxLine1W, float maxLine2W, String[] outLines) {
        if (outLines == null || outLines.length < 2) {
            return;
        }
        outLines[0] = "";
        outLines[1] = "";
        if (text == null || text.isEmpty()
                || !Float.isFinite(maxLine1W) || maxLine1W <= 0.0F
                || !Float.isFinite(maxLine2W) || maxLine2W <= 0.0F) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        int qW1 = Math.max(1, Math.round(maxLine1W * 2.0F));
        int qW2 = Math.max(1, Math.round(maxLine2W * 2.0F));
        int h = resolved.hashCode() * 31 + qW1 * 17 + qW2;
        int slot = (h ^ (h >>> 9)) & WRAP_CACHE_MASK;
        String cachedKey = this.wrapCacheText[slot];
        if (cachedKey != null
                && this.wrapCacheW1[slot] == qW1
                && this.wrapCacheW2[slot] == qW2
                && (cachedKey == resolved || cachedKey.equals(resolved))) {
            outLines[0] = this.wrapCacheL1[slot];
            outLines[1] = this.wrapCacheL2[slot];
            return;
        }

        String line1;
        String line2;
        if (getStringWidthRaw(resolved) <= maxLine1W && resolved.indexOf('\n') < 0) {
            line1 = resolved;
            line2 = "";
        } else {
            int len = resolved.length();
            int start = skipLeadingSpaces(resolved, 0, len);
            long packed = findWrappedLineBreakPacked(resolved, start, len, maxLine1W);
            int l1End = (int) (packed >>> 32);
            int l2Start = skipLeadingSpaces(resolved, (int) packed, len);
            line1 = trimTrailingSpaces(resolved, start, l1End);
            if (l2Start >= len) {
                line2 = "";
            } else {
                String rest = resolved.substring(l2Start).replace('\n', ' ').trim();
                line2 = trimToWidthEllipsisRaw(rest, maxLine2W);
            }
        }

        this.wrapCacheText[slot] = resolved;
        this.wrapCacheW1[slot] = qW1;
        this.wrapCacheW2[slot] = qW2;
        this.wrapCacheL1[slot] = line1;
        this.wrapCacheL2[slot] = line2;
        outLines[0] = line1;
        outLines[1] = line2;
    }

    /**
     * Dessine un texte multi-lignes avec retour à la ligne sur les espaces et troncature {@code …} uniquement
     * en cas de dépassement de {@code maxLines}. Chemin 100 % zéro-allocation par frame.
     *
     * @return le nombre de lignes effectivement dessinées
     */
    public int drawWrappedText(
            String text,
            float x,
            float y,
            float maxWidth,
            int maxLines,
            float lineHeight,
            int color,
            boolean shadow
    ) {
        if (text == null || text.isEmpty() || maxLines <= 0
                || !Float.isFinite(x) || !Float.isFinite(y)
                || !Float.isFinite(maxWidth) || maxWidth <= 0.0F
                || !Float.isFinite(lineHeight)) {
            return 0;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return 0;
        }
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        boolean autoBatch = !this.batching;
        if (autoBatch) {
            beginBatch();
            if (!this.batching) {
                return 0;
            }
        }
        int linesDrawn = 0;
        try {
            int len = resolved.length();
            int cursor = skipLeadingSpaces(resolved, 0, len);
            int curColor = color;
            float curY = y;
            Glyph ellipsisGlyph = this.glyphs[SLOT_ELLIPSIS];
            float ellipsisW = ellipsisGlyph != null ? ellipsisGlyph.advanceGui : getStringWidthRaw("...");

            while (cursor < len && linesDrawn < maxLines) {
                boolean lastLine = (linesDrawn == maxLines - 1);
                int lineStart = cursor;
                int lineEnd;
                int nextCursor;
                boolean appendEllipsis = false;

                if (lastLine) {
                    // Vérifie si tout le reste tient sur la dernière ligne (jusqu'à la fin ou au prochain '\n')
                    float fullW = 0.0F;
                    boolean hasOverflow = false;
                    int nlIdx = -1;
                    for (int i = lineStart; i < len; i++) {
                        char c = resolved.charAt(i);
                        if (c == '\n') {
                            nlIdx = i;
                            if (skipLeadingSpaces(resolved, i + 1, len) < len) {
                                hasOverflow = true;
                            }
                            break;
                        }
                        if (c == '\u00a7') {
                            i += consumeColorCodeStep(resolved, i, len);
                            continue;
                        }
                        int step = charStep(resolved, i, len);
                        if (step == 1 && isIgnorableChar(c)) {
                            continue;
                        }
                        Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
                        if (g != null) {
                            fullW += g.advanceGui;
                        }
                        if (fullW > maxWidth) {
                            hasOverflow = true;
                            break;
                        }
                        i += (step - 1);
                    }
                    if (!hasOverflow) {
                        lineEnd = (nlIdx >= 0) ? nlIdx : len;
                        while (lineEnd > lineStart && resolved.charAt(lineEnd - 1) == ' ') {
                            lineEnd--;
                        }
                        nextCursor = len;
                    } else {
                        float limit = Math.max(0.0F, maxWidth - ellipsisW);
                        float w = 0.0F;
                        int cut = lineStart;
                        for (int i = lineStart; i < len; i++) {
                            char c = resolved.charAt(i);
                            if (c == '\n') {
                                break;
                            }
                            if (c == '\u00a7') {
                                int extra = consumeColorCodeStep(resolved, i, len);
                                if (extra > 0) {
                                    i += extra;
                                    cut = i + 1;
                                }
                                continue;
                            }
                            int step = charStep(resolved, i, len);
                            if (step == 1 && isIgnorableChar(c)) {
                                cut = i + 1;
                                continue;
                            }
                            Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
                            float adv = g != null ? g.advanceGui : 0.0F;
                            if (w + adv > limit) {
                                break;
                            }
                            w += adv;
                            i += (step - 1);
                            cut = i + 1;
                        }
                        while (cut > lineStart && resolved.charAt(cut - 1) == ' ') {
                            cut--;
                        }
                        lineEnd = cut;
                        appendEllipsis = true;
                        nextCursor = len;
                    }
                } else {
                    float w = 0.0F;
                    int lastBreakEnd = -1;
                    int lastBreakNext = -1;
                    int hardCut = lineStart;
                    int newlineIdx = -1;
                    boolean overflowed = false;
                    for (int i = lineStart; i < len; i++) {
                        char c = resolved.charAt(i);
                        if (c == '\n') {
                            newlineIdx = i;
                            break;
                        }
                        if (c == '\u00a7') {
                            int extra = consumeColorCodeStep(resolved, i, len);
                            if (extra > 0) {
                                i += extra;
                                hardCut = i + 1;
                            }
                            continue;
                        }
                        int step = charStep(resolved, i, len);
                        if (step == 1 && isIgnorableChar(c)) {
                            hardCut = i + 1;
                            continue;
                        }
                        Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
                        float adv = g != null ? g.advanceGui : 0.0F;
                        if (c == ' ' || c == '\t') {
                            lastBreakEnd = i;
                            lastBreakNext = i + 1;
                        }
                        if (w + adv > maxWidth && hardCut > lineStart) {
                            overflowed = true;
                            break;
                        }
                        w += adv;
                        i += (step - 1);
                        hardCut = i + 1;
                    }
                    if (newlineIdx >= 0) {
                        lineEnd = newlineIdx;
                        nextCursor = newlineIdx + 1;
                    } else if (overflowed) {
                        if (lastBreakEnd > lineStart) {
                            lineEnd = lastBreakEnd;
                            nextCursor = lastBreakNext;
                        } else {
                            lineEnd = Math.max(lineStart + 1, hardCut);
                            nextCursor = lineEnd;
                        }
                    } else {
                        lineEnd = len;
                        nextCursor = len;
                    }
                    while (lineEnd > lineStart && resolved.charAt(lineEnd - 1) == ' ') {
                        lineEnd--;
                    }
                }

                if (lineEnd > lineStart || appendEllipsis) {
                    drawRawSliceScaled(resolved, lineStart, lineEnd, appendEllipsis, x, curY, 1.0F, curColor, shadow);
                    curColor = trackTrailingColor(resolved, lineStart, lineEnd, curColor, color);
                }
                linesDrawn++;
                curY += lineHeight;
                cursor = skipLeadingSpaces(resolved, nextCursor, len);
            }
        } finally {
            if (autoBatch) {
                endBatch();
            }
        }
        return linesDrawn;
    }

    /**
     * Tronque un texte à {@code maxWidthGui} en utilisant le vrai glyphe typographique {@code …}.
     */
    public String trimToWidthEllipsis(String text, float maxWidthGui) {
        if (text == null || text.isEmpty() || Float.isNaN(maxWidthGui) || maxWidthGui <= 0.0F) {
            return "";
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return "";
        }
        return trimToWidthEllipsisRaw(resolved, maxWidthGui);
    }

    private String trimToWidthEllipsisRaw(String text, float maxWidthGui) {
        if (text == null || text.isEmpty() || maxWidthGui <= 0.0F) {
            return "";
        }
        if (maxWidthGui == Float.POSITIVE_INFINITY || getStringWidthRaw(text) <= maxWidthGui) {
            return text;
        }
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        Glyph ellipsisGlyph = this.glyphs[SLOT_ELLIPSIS];
        float ellipsisW = ellipsisGlyph != null ? ellipsisGlyph.advanceGui : getStringWidthRaw("...");
        float limit = Math.max(0.0F, maxWidthGui - ellipsisW);
        float w = 0.0F;
        int len = text.length();
        int cut = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                int extra = consumeColorCodeStep(text, i, len);
                if (extra > 0) {
                    i += extra;
                    cut = i + 1;
                }
                continue;
            }
            int step = charStep(text, i, len);
            if (step == 1 && isIgnorableChar(c)) {
                cut = i + 1;
                continue;
            }
            Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
            float adv = g != null ? g.advanceGui : 0.0F;
            if (w + adv > limit) {
                break;
            }
            w += adv;
            i += (step - 1);
            cut = i + 1;
        }
        while (cut > 0 && text.charAt(cut - 1) == ' ') {
            cut--;
        }
        return text.substring(0, cut) + "\u2026";
    }

    private long findWrappedLineBreakPacked(String text, int start, int len, float maxWidth) {
        float w = 0.0F;
        int lastBreakEnd = -1;
        int lastBreakNext = -1;
        int hardCut = start;
        for (int i = start; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\n') {
                return (((long) i) << 32) | ((i + 1) & 0xFFFFFFFFL);
            }
            if (c == '\u00a7') {
                int extra = consumeColorCodeStep(text, i, len);
                if (extra > 0) {
                    i += extra;
                    hardCut = i + 1;
                }
                continue;
            }
            int step = charStep(text, i, len);
            if (step == 1 && isIgnorableChar(c)) {
                hardCut = i + 1;
                continue;
            }
            Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
            float adv = g != null ? g.advanceGui : 0.0F;
            if (c == ' ' || c == '\t') {
                lastBreakEnd = i;
                lastBreakNext = i + 1;
            }
            if (w + adv > maxWidth && hardCut > start) {
                if (lastBreakEnd > start) {
                    return (((long) lastBreakEnd) << 32) | (lastBreakNext & 0xFFFFFFFFL);
                }
                int cut = Math.max(start + 1, hardCut);
                return (((long) cut) << 32) | (cut & 0xFFFFFFFFL);
            }
            w += adv;
            i += (step - 1);
            hardCut = i + 1;
        }
        return (((long) len) << 32) | (len & 0xFFFFFFFFL);
    }

    private static int skipLeadingSpaces(String text, int idx, int len) {
        int i = idx;
        while (i < len && (text.charAt(i) == ' ' || text.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    private static String trimTrailingSpaces(String text, int start, int end) {
        int e = end;
        while (e > start && (text.charAt(e - 1) == ' ' || text.charAt(e - 1) == '\t')) {
            e--;
        }
        return text.substring(start, e);
    }

    private static int trackTrailingColor(String text, int start, int end, int curArgb, int defaultArgb) {
        int alpha = curArgb & 0xFF000000;
        int cur = curArgb;
        for (int i = start; i < end; i++) {
            if (text.charAt(i) == '\u00a7') {
                int extra = consumeColorCodeStep(text, i, end);
                if (extra == 1) {
                    char code = Character.toLowerCase(text.charAt(i + 1));
                    int rgb = mcColorCodeToRgb(code, defaultArgb & 0xFFFFFF);
                    if (rgb >= 0) {
                        cur = alpha | (rgb & 0xFFFFFF);
                    }
                }
                i += extra;
            }
        }
        return cur;
    }

    public float getStringWidth(String text) {
        if (text == null || text.isEmpty()) {
            return 0.0F;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return 0.0F;
        }
        return getStringWidthRaw(resolved);
    }

    public String trimToWidth(String text, float maxWidthGui) {
        if (text == null || text.isEmpty() || Float.isNaN(maxWidthGui) || maxWidthGui <= 0.0F) {
            return "";
        }
        text = FastFontCaches.applyNickHider(text);
        if (text == null || text.isEmpty()) {
            return "";
        }
        if (maxWidthGui == Float.POSITIVE_INFINITY || getStringWidthRaw(text) <= maxWidthGui) {
            return text;
        }
        float ellipsisW = getStringWidthRaw("...");
        float limit = Math.max(0.0F, maxWidthGui - ellipsisW);
        float w = 0.0F;
        int len = text.length();
        int cut = 0;
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                int extra = consumeColorCodeStep(text, i, len);
                if (extra > 0) {
                    i += extra;
                    cut = i + 1;
                }
                continue;
            }
            int step = charStep(text, i, len);
            if (step == 1 && isIgnorableChar(c)) {
                cut = i + 1;
                continue;
            }
            Glyph g = (step == 2) ? this.glyphs['?'] : lookupGlyph(c);
            float adv = g != null ? g.advanceGui : 0.0F;
            if (w + adv > limit) {
                break;
            }
            w += adv;
            i += (step - 1);
            cut = i + 1;
        }
        return text.substring(0, cut) + "...";
    }

    private static void enableClientPointers(long baseByteOffset) {
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        GL11.glVertexPointer(3, GL11.GL_FLOAT, VERT_STRIDE, baseByteOffset);
        GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERT_STRIDE, baseByteOffset + 12L);
        GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERT_STRIDE, baseByteOffset + 20L);
    }

    private static void drawIndexedTriangles(boolean useBaseVertex, int idxCount, int baseVert) {
        if (useBaseVertex) {
            GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
        } else {
            GL11.glDrawElements(GL11.GL_TRIANGLES, idxCount, GL11.GL_UNSIGNED_SHORT, 0L);
        }
    }

    private static boolean ensureRingVboReady() {
        if (!glCapsChecked) {
            glCapsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                vboReady = caps != null && caps.OpenGL15 && QuadIndexBuffer.isSupported();
                gl30Ready = caps != null && caps.OpenGL30;
                gl32Ready = caps != null && caps.OpenGL32;
            } catch (Exception | LinkageError ignored) {
                vboReady = false;
            }
        }
        if (!vboReady || RING.isFailed()) {
            return false;
        }
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(MAX_BATCH_VERTS);
        if (eboId <= 0) {
            vboReady = false;
            return false;
        }
        return true;
    }

    private static boolean syncRingVao(int vboId, int generation, int eboId) {
        if (!gl30Ready || !gl32Ready || vboId <= 0 || eboId <= 0) {
            return false;
        }
        if (ringVaoId > 0 && vaoRingGeneration == generation && vaoEboId == eboId) {
            return true;
        }
        boolean vaoBound = false;
        try {
            if (ringVaoId <= 0) {
                ringVaoId = GL30.glGenVertexArrays();
                if (ringVaoId <= 0) {
                    return false;
                }
            }
            GlStateCache.bindVertexArray(ringVaoId);
            vaoBound = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            enableClientPointers(0L);
            GlStateCache.unbindVertexArray();
            vaoBound = false;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            vaoRingGeneration = generation;
            vaoEboId = eboId;
            return true;
        } catch (RuntimeException | Error e) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
            }
            try {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            } catch (Exception | LinkageError ignored) {
            }
            ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
            vaoRingGeneration = -1;
            vaoEboId = -1;
            return false;
        }
    }

    private static void flushVboQuads() {
        int quads = queuedQuads;
        if (quads <= 0) {
            queuedQuads = 0;
            cpuWriteOff = 0;
            CPU_VERTS.clear();
            return;
        }
        int byteLen = cpuWriteOff;
        queuedQuads = 0;
        cpuWriteOff = 0;

        CPU_VERTS.position(0);
        CPU_VERTS.limit(byteLen);

        boolean useBaseVertex = gl32Ready;
        boolean wantVao = gl30Ready && useBaseVertex;
        boolean vboBound = false;
        boolean vaoBound = false;
        boolean eboBound = false;
        boolean clientStatesEnabled = false;
        try {
            long byteOff = RING.upload(CPU_VERTS, byteLen, !wantVao);
            if (byteOff < 0L) {
                if (RING.isFailed()) {
                    vboReady = false;
                }
                return;
            }
            vboBound = !wantVao;
            int baseVert = (int) (byteOff / VERT_STRIDE);
            int eboId = QuadIndexBuffer.ensureIndexBufferReady(MAX_BATCH_VERTS);
            if (eboId <= 0) {
                return;
            }

            int idxCount = quads * 6;
            if (wantVao && syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId)) {
                GlStateCache.bindVertexArray(ringVaoId);
                vaoBound = true;
                drawIndexedTriangles(true, idxCount, baseVert);
            } else {
                GlStateCache.unbindVertexArray();
                if (!vboBound) {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, RING.getBufferId());
                    vboBound = true;
                }
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                eboBound = true;
                enableClientPointers(useBaseVertex ? 0L : byteOff);
                clientStatesEnabled = true;
                drawIndexedTriangles(useBaseVertex, idxCount, baseVert);
            }
        } finally {
            if (clientStatesEnabled) {
                GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
                GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
            if (eboBound) {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
            }
            if (vaoBound) {
                GlStateCache.unbindVertexArray();
            }
            if (vboBound) {
                OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
            }
            CPU_VERTS.clear();
        }
    }

    private static void setupGlAndResetBatch(SmoothFontRenderer font, boolean setBlendFunc) {
        GlStateManager.enableBlend();
        GlStateManager.disableAlpha();
        if (setBlendFunc) {
            GlStateManager.tryBlendFuncSeparate(
                    GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA
            );
        }
        GlStateManager.enableTexture2D();
        GlStateManager.bindTexture(font.textureId);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        if (font.batchUsingVbo) {
            queuedQuads = 0;
            cpuWriteOff = 0;
            CPU_VERTS.clear();
        } else {
            Tessellator.getInstance().getWorldRenderer().begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR);
        }
    }

    public void beginBatch() {
        if (this.batching) {
            return;
        }
        SmoothFontRenderer prev = activeBatchFont;
        if (prev != null && prev != this && prev.batching) {
            if (prev.batchUsingVbo) {
                flushVboQuads();
            } else {
                Tessellator.getInstance().draw();
            }
            this.suspendedBatchFont = prev;
        } else {
            this.suspendedBatchFont = null;
        }
        ensureUploaded();
        if (this.textureId <= 0) {
            SmoothFontRenderer toRestore = this.suspendedBatchFont;
            this.suspendedBatchFont = null;
            if (toRestore != null && toRestore.batching && toRestore.textureId > 0) {
                activeBatchFont = toRestore;
                setupGlAndResetBatch(toRestore, false);
            }
            return;
        }
        this.batchUsingVbo = ensureRingVboReady();
        setupGlAndResetBatch(this, true);
        this.batching = true;
        activeBatchFont = this;
    }

    public void endBatch() {
        if (!this.batching) {
            return;
        }
        this.batching = false;
        SmoothFontRenderer prev = this.suspendedBatchFont;
        this.suspendedBatchFont = null;
        try {
            if (this.batchUsingVbo) {
                flushVboQuads();
            } else {
                Tessellator.getInstance().draw();
            }
        } finally {
            if (prev != null && prev.batching && prev.textureId > 0) {
                activeBatchFont = prev;
                setupGlAndResetBatch(prev, false);
            } else {
                if (activeBatchFont == this) {
                    activeBatchFont = null;
                }
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                GlStateManager.tryBlendFuncSeparate(
                        GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                        GL11.GL_ONE, GL11.GL_ZERO
                );
                GlStateManager.enableAlpha();
            }
        }
    }

    public void drawString(String text, float x, float y, int argb) {
        if (text == null || text.isEmpty() || !Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        drawRawScaled(resolved, x, y, 1.0F, argb, false);
    }

    /**
     * Dessine un texte avec la couleur primaire du thème actif ({@link UiThemePalette#textPrimary}).
     */
    public void drawThemePrimary(String text, float x, float y, float alphaFactor) {
        drawString(text, x, y, NanoUiRenderer.mulAlpha(UiThemePalette.current().textPrimary, alphaFactor));
    }

    /**
     * Dessine un texte avec la couleur d'accent du thème actif ({@link UiThemePalette#accent}).
     */
    public void drawThemeAccent(String text, float x, float y, float alphaFactor) {
        drawString(text, x, y, NanoUiRenderer.mulAlpha(UiThemePalette.current().accent, alphaFactor));
    }

    public void drawStringWithShadow(String text, float x, float y, int argb) {
        if (text == null || text.isEmpty() || !Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        drawRawScaled(resolved, x, y, 1.0F, argb, true);
    }

    /**
     * Dessine une chaîne mise à l'échelle directement dans le lot actif (0 pushMatrix, 0 changement de draw call).
     */
    public void drawBatchedScaled(String text, float x, float y, float scale, int argb, boolean shadow, boolean centered) {
        if (text == null || text.isEmpty()
                || !Float.isFinite(scale) || scale <= 0.0F
                || !Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        float drawX = centered ? (x - getStringWidthRaw(resolved) * 0.5F * scale) : x;
        drawRawScaled(resolved, drawX, y, scale, argb, shadow);
    }

    public void drawCentered(String text, float centerX, float y, int argb, boolean shadow) {
        if (text == null || text.isEmpty() || !Float.isFinite(centerX) || !Float.isFinite(y)) {
            return;
        }
        String resolved = FastFontCaches.applyNickHider(text);
        if (resolved == null || resolved.isEmpty()) {
            return;
        }
        drawRawScaled(resolved, centerX - getStringWidthRaw(resolved) * 0.5F, y, 1.0F, argb, shadow);
    }

    private float getStringWidthRaw(String text) {
        if (text == null || text.isEmpty()) {
            return 0.0F;
        }
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        int cached = this.widthCache.get(text);
        if (cached >= 0) {
            return cached * (1.0F / 64.0F);
        }
        float width = 0.0F;
        int len = text.length();
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                i += consumeColorCodeStep(text, i, len);
                continue;
            }
            int step = charStep(text, i, len);
            if (step == 2) {
                i++;
                Glyph fallback = this.glyphs['?'];
                if (fallback != null) {
                    width += fallback.advanceGui;
                }
                continue;
            }
            if (isIgnorableChar(c)) {
                continue;
            }
            Glyph g = lookupGlyph(c);
            if (g != null) {
                width += g.advanceGui;
            }
        }
        this.widthCache.put(text, Math.max(0, Math.round(width * 64.0F)));
        return width;
    }

    private void drawRawScaled(String text, float x, float y, float scale, int argb, boolean shadow) {
        if (text == null || text.isEmpty()) {
            return;
        }
        drawRawSliceScaled(text, 0, text.length(), false, x, y, scale, argb, shadow);
    }

    private void drawRawSliceScaled(
            String text,
            int startIdx,
            int endIdx,
            boolean appendEllipsis,
            float x,
            float y,
            float scale,
            int argb,
            boolean shadow
    ) {
        if (text == null || (endIdx <= startIdx && !appendEllipsis)
                || !Float.isFinite(scale) || scale <= 0.0F
                || !Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        boolean autoBatch = !this.batching;
        if (autoBatch) {
            beginBatch();
            if (!this.batching) {
                return;
            }
        }
        try {
            if (shadow) {
                int baseAlpha = (argb >>> 24) & 0xFF;
                if (baseAlpha == 0) {
                    baseAlpha = 255;
                    argb |= 0xFF000000;
                }
                int r = (argb >>> 16) & 0xFF;
                int g = (argb >>> 8) & 0xFF;
                int b = argb & 0xFF;
                int luma = (r * 77 + g * 150 + b * 29) >>> 8;
                // En thème clair (texte sombre comme Arctic Light), adoucit fortement l'ombre pour garder une netteté parfaite
                int shadowAlpha = (luma < 110 && UiThemePalette.current().light)
                        ? (baseAlpha * 28) / 255
                        : (baseAlpha * 115) / 255;
                int shadowArgb = NanoUiRenderer.withAlpha(0x05070D, shadowAlpha);
                float shOff = (1.65F / this.scaleDivisor) * scale;
                emitVerticesSlice(text, startIdx, endIdx, appendEllipsis, x + shOff, y + shOff, scale, shadowArgb, true);
            }
            emitVerticesSlice(text, startIdx, endIdx, appendEllipsis, x, y, scale, argb, false);
        } finally {
            if (autoBatch) {
                endBatch();
            }
        }
    }

    private void emitVertices(String text, float x, float y, float scale, int argb, boolean ignoreColorCodes) {
        if (text == null || text.isEmpty()) {
            return;
        }
        emitVerticesSlice(text, 0, text.length(), false, x, y, scale, argb, ignoreColorCodes);
    }

    private void emitVerticesSlice(
            String text,
            int startIdx,
            int endIdx,
            boolean appendEllipsis,
            float x,
            float y,
            float scale,
            int argb,
            boolean ignoreColorCodes
    ) {
        if (text == null || (endIdx <= startIdx && !appendEllipsis)
                || !Float.isFinite(scale) || scale <= 0.0F
                || !Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        int alphaInt = (argb >>> 24) & 0xFF;
        if (alphaInt == 0) {
            alphaInt = 255;
        }
        int curR = (argb >>> 16) & 0xFF;
        int curG = (argb >>> 8) & 0xFF;
        int curB = argb & 0xFF;
        int packedColor = packRgba(curR, curG, curB, alphaInt);

        float padOffset = ((4.0F * 0.5F) / this.scaleDivisor) * scale;
        float cursorX = x;
        float cursorY = y - (3.0F / this.scaleDivisor) * scale;

        boolean useVbo = this.batchUsingVbo;
        WorldRenderer wr = useVbo ? null : Tessellator.getInstance().getWorldRenderer();
        ByteBuffer buf = CPU_VERTS;

        int safeStart = Math.max(0, startIdx);
        int safeEnd = Math.min(text.length(), endIdx);
        for (int i = safeStart; i < safeEnd; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                int extra = consumeColorCodeStep(text, i, safeEnd);
                if (extra == 1) {
                    char code = Character.toLowerCase(text.charAt(i + 1));
                    int colorRgb = mcColorCodeToRgb(code, (argb & 0xFFFFFF));
                    if (!ignoreColorCodes && colorRgb >= 0) {
                        curR = (colorRgb >>> 16) & 0xFF;
                        curG = (colorRgb >>> 8) & 0xFF;
                        curB = colorRgb & 0xFF;
                        packedColor = packRgba(curR, curG, curB, alphaInt);
                    }
                }
                i += extra;
                continue;
            }

            int step = charStep(text, i, safeEnd);
            Glyph g;
            if (step == 2) {
                i++;
                g = this.glyphs['?'];
            } else {
                if (isIgnorableChar(c)) {
                    continue;
                }
                g = lookupGlyph(c);
            }
            if (g == null) {
                continue;
            }
            cursorX = emitSingleGlyph(g, cursorX, cursorY, padOffset, scale, useVbo, wr, buf, curR, curG, curB, alphaInt, packedColor);
        }

        if (appendEllipsis) {
            Glyph eg = this.glyphs[SLOT_ELLIPSIS];
            if (eg != null) {
                emitSingleGlyph(eg, cursorX, cursorY, padOffset, scale, useVbo, wr, buf, curR, curG, curB, alphaInt, packedColor);
            }
        }
    }

    private float emitSingleGlyph(
            Glyph g,
            float cursorX,
            float cursorY,
            float padOffset,
            float scale,
            boolean useVbo,
            WorldRenderer wr,
            ByteBuffer buf,
            int curR,
            int curG,
            int curB,
            int alphaInt,
            int packedColor
    ) {
        float gx0 = cursorX - padOffset;
        float gy0 = cursorY;
        float gx1 = gx0 + g.widthGui * scale;
        float gy1 = gy0 + g.heightGui * scale;

        if (useVbo) {
            if (queuedQuads >= MAX_BATCH_QUADS || cpuWriteOff + 96 > buf.capacity()) {
                flushVboQuads();
            }
            int off = cpuWriteOff;
            if (off + 96 > buf.limit()) {
                buf.clear();
            }
            buf.putFloat(off, gx0);      buf.putFloat(off + 4, gy1);  buf.putFloat(off + 8, 0.0F);  buf.putFloat(off + 12, g.u0); buf.putFloat(off + 16, g.v1); buf.putInt(off + 20, packedColor);
            buf.putFloat(off + 24, gx1); buf.putFloat(off + 28, gy1); buf.putFloat(off + 32, 0.0F); buf.putFloat(off + 36, g.u1); buf.putFloat(off + 40, g.v1); buf.putInt(off + 44, packedColor);
            buf.putFloat(off + 48, gx1); buf.putFloat(off + 52, gy0); buf.putFloat(off + 56, 0.0F); buf.putFloat(off + 60, g.u1); buf.putFloat(off + 64, g.v0); buf.putInt(off + 68, packedColor);
            buf.putFloat(off + 72, gx0); buf.putFloat(off + 76, gy0); buf.putFloat(off + 80, 0.0F); buf.putFloat(off + 84, g.u0); buf.putFloat(off + 88, g.v0); buf.putInt(off + 92, packedColor);
            cpuWriteOff = off + 96;
            queuedQuads++;
        } else {
            wr.pos(gx0, gy1, 0.0D).tex(g.u0, g.v1).color(curR, curG, curB, alphaInt).endVertex();
            wr.pos(gx1, gy1, 0.0D).tex(g.u1, g.v1).color(curR, curG, curB, alphaInt).endVertex();
            wr.pos(gx1, gy0, 0.0D).tex(g.u1, g.v0).color(curR, curG, curB, alphaInt).endVertex();
            wr.pos(gx0, gy0, 0.0D).tex(g.u0, g.v0).color(curR, curG, curB, alphaInt).endVertex();
        }
        return cursorX + g.advanceGui * scale;
    }

    private static int consumeColorCodeStep(String text, int sectionIdx, int len) {
        if (sectionIdx + 1 >= len) {
            return 0;
        }
        char next = text.charAt(sectionIdx + 1);
        if (Character.isHighSurrogate(next) && sectionIdx + 2 < len && Character.isLowSurrogate(text.charAt(sectionIdx + 2))) {
            return 2;
        }
        return 1;
    }

    private static int charStep(String text, int index, int len) {
        char c = text.charAt(index);
        if (Character.isHighSurrogate(c) && index + 1 < len && Character.isLowSurrogate(text.charAt(index + 1))) {
            return 2;
        }
        return 1;
    }

    private static boolean isIgnorableChar(char c) {
        return c < 32 || c == '\uFE0F' || c == '\uFE0E' || c == '\u200D' || c == '\u200B' || c == '\uFEFF';
    }

    /**
     * Utilitaire de test unitaire sans contexte OpenGL : exerce emitVertices sur CPU_VERTS
     * puis simule le découpage limit(byteLen) suivi de la réinitialisation du tampon.
     */
    public int emitVboQuadsAndSimulateFlushForTest(String text, boolean leaveShrunkLimitBeforeEmit) {
        if (!this.metricsBaked) {
            bakeAtlasImage();
        }
        boolean prevUsingVbo = this.batchUsingVbo;
        this.batchUsingVbo = true;
        try {
            queuedQuads = 0;
            cpuWriteOff = 0;
            if (!leaveShrunkLimitBeforeEmit) {
                CPU_VERTS.clear();
            }
            if (text != null && !text.isEmpty()) {
                emitVertices(text, 0.0F, 0.0F, 1.0F, 0xFFFFFFFF, false);
            }
            int quads = queuedQuads;
            int byteLen = cpuWriteOff;
            CPU_VERTS.position(0);
            CPU_VERTS.limit(byteLen);
            queuedQuads = 0;
            cpuWriteOff = 0;
            return quads;
        } finally {
            this.batchUsingVbo = prevUsingVbo;
            if (!leaveShrunkLimitBeforeEmit) {
                CPU_VERTS.clear();
            }
        }
    }

    private static int packRgba(int r, int g, int b, int a) {
        return IS_LITTLE_ENDIAN
                ? ((a << 24) | (b << 16) | (g << 8) | r)
                : ((r << 24) | (g << 16) | (b << 8) | a);
    }

    private Glyph lookupGlyph(char ch) {
        int slot;
        if (ch == '\u2022') {
            slot = SLOT_BULLET;
        } else if (ch == '\u2014') {
            slot = SLOT_EM_DASH;
        } else if (ch == '\u2013') {
            slot = SLOT_EN_DASH;
        } else if (ch == '\u2192') {
            slot = SLOT_ARROW;
        } else if (ch == '\u2713') {
            slot = SLOT_CHECK;
        } else if (ch == '\u2605') {
            slot = SLOT_STAR;
        } else if (ch == '\u2606') {
            slot = SLOT_STAR_OUT;
        } else if (ch == '\u2699') {
            slot = SLOT_GEAR;
        } else if (ch == '\u25B6') {
            slot = SLOT_PLAY;
        } else if (ch == '\u2665') {
            slot = SLOT_HEART;
        } else if (ch == '\u0153') {
            slot = SLOT_OE_LOWER;
        } else if (ch == '\u0152') {
            slot = SLOT_OE_UPPER;
        } else if (ch == '\u2026') {
            slot = SLOT_ELLIPSIS;
        } else if (ch == '\u2019' || ch == '\u2018') {
            slot = SLOT_RSQUO;
        } else if (ch == '\u201C' || ch == '\u201D') {
            slot = '"';
        } else if (ch >= 32 && ch < 256) {
            slot = (int) ch;
        } else {
            slot = (int) '?';
        }
        Glyph g = this.glyphs[slot];
        return g != null ? g : this.glyphs['?'];
    }

    private static char slotToChar(int slot) {
        switch (slot) {
            case SLOT_BULLET: return '\u2022';
            case SLOT_EM_DASH: return '\u2014';
            case SLOT_EN_DASH: return '\u2013';
            case SLOT_ARROW: return '\u2192';
            case SLOT_CHECK: return '\u2713';
            case SLOT_STAR: return '\u2605';
            case SLOT_STAR_OUT: return '\u2606';
            case SLOT_GEAR: return '\u2699';
            case SLOT_PLAY: return '\u25B6';
            case SLOT_HEART: return '\u2665';
            case SLOT_OE_LOWER: return '\u0153';
            case SLOT_OE_UPPER: return '\u0152';
            case SLOT_ELLIPSIS: return '\u2026';
            case SLOT_RSQUO: return '\u2019';
            default: return (char) slot;
        }
    }

    private static Font createBestFont(int style, int size) {
        String[] candidates = {"Segoe UI", "Calibri", "Arial", Font.SANS_SERIF};
        for (String name : candidates) {
            Font f = new Font(name, style, size);
            if (f.canDisplay('É') && f.canDisplay('A')) {
                return f;
            }
        }
        return new Font(Font.SANS_SERIF, style, size);
    }

    private static int mcColorCodeToRgb(char code, int defaultRgb) {
        switch (code) {
            case '0': return 0x11141C;
            case '1': return 0x3B82F6;
            case '2': return 0x10B981;
            case '3': return 0x06B6D4;
            case '4': return 0xEF4444;
            case '5': return 0xA855F7;
            case '6': return 0xF59E0B;
            case '7': return 0x949CB0;
            case '8': return 0x5E667A;
            case '9': return 0x6366F1;
            case 'a': return 0x34D399;
            case 'b': return 0x60A5FA;
            case 'c': return 0xF87171;
            case 'd': return 0xE879F9;
            case 'e': return 0xFBBF24;
            case 'f': return 0xECEFF6;
            case 'r': return defaultRgb;
            default: return -1;
        }
    }
}
