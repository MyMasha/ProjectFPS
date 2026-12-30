package dev.purefps.core;

import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.scoreboard.Score;
import net.minecraft.scoreboard.ScoreObjective;
import net.minecraft.scoreboard.ScorePlayerTeam;
import net.minecraft.scoreboard.Scoreboard;
import net.minecraft.util.EnumChatFormatting;
import org.lwjgl.opengl.GL11;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Rendu ultra-rapide du Scoreboard Hypixel (MashClient 4.5.15) :
 * - Cache intégral des 15 lignes triées/formatées, de leurs largeurs et de la largeur maximale,
 *   invalidé uniquement sur mutation réelle via le compteur de révision de MixinScoreboard,
 *   ou sur changement de resource pack / drapeau Unicode / métriques de police.
 * - Table statique RED_POINTS_LUT[0..99] (zéro concaténation `"\u00a7c" + pts`).
 * - Fusionne les 17 appels Gui.drawRect en 1 seul draw 2-quads + 1 seul lot FastFontBatcher.
 * - Nettoie toutes les références Score/ScoreObjective via clearCache() au changement de monde.
 */
public final class FastScoreboardRenderer {

    private static final int MAX_LINES = 15;
    private static final long HUD_DIRTY_DEBOUNCE_NS = 50_000_000L;
    private static final long SIGNATURE_CHECK_INTERVAL_NS = 250_000_000L;
    private static final String RED_PREFIX = EnumChatFormatting.RED.toString();
    private static final String[] RED_POINTS_LUT = buildRedPointsLut();
    private static final Score[] FILTERED_BUFFER = new Score[MAX_LINES];
    private static final AtomicInteger SCOREBOARD_REVISION = new AtomicInteger(1);

    private static volatile long lastHudDirtyNs = 0L;
    private static long lastSignatureCheckNs = 0L;

    // Cache des lignes pré-calculées (valide tant que le scoreboard, le pack et la police ne changent pas)
    private static int cachedRevision = -1;
    private static ScoreObjective cachedObjective = null;
    private static FontRenderer cachedFont = null;
    private static boolean cachedHideNumbers = false;
    private static boolean cachedNickHider = false;
    private static String cachedNickReplacement = null;
    private static boolean cachedUnicodeFlag = false;
    private static int cachedFontMetricSig = 0;
    private static int cachedPackSig = 0;

    private static int cachedCount = 0;
    private static String cachedTitle = "";
    private static int cachedTitleWidth = 0;
    private static int cachedMaxWidth = 0;
    private static final String[] CACHED_NAMES = new String[MAX_LINES];
    private static final String[] CACHED_POINTS = new String[MAX_LINES];
    private static final int[] CACHED_POINTS_WIDTH = new int[MAX_LINES];

    private FastScoreboardRenderer() {
    }

    private static String[] buildRedPointsLut() {
        String[] lut = new String[100];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = RED_PREFIX + i;
        }
        return lut;
    }

    public static String formatRedPoints(int points) {
        if (points >= 0 && points < RED_POINTS_LUT.length) {
            return RED_POINTS_LUT[points];
        }
        return RED_PREFIX + points;
    }

    public static void notifyScoreboardMutated() {
        SCOREBOARD_REVISION.incrementAndGet();
        // Debounce léger (50 ms) sur l'invalidation HudCache pour amortir les rafales Hypixel 20 Hz :
        // le rafraîchissement périodique de HudCache garantit de toute façon la mise à jour sous <= 33 ms.
        long now = System.nanoTime();
        long prev = lastHudDirtyNs;
        if (prev == 0L || (now - prev) >= HUD_DIRTY_DEBOUNCE_NS || now < prev) {
            lastHudDirtyNs = now;
            HudCache.markDirty();
        }
    }

    public static int getRevision() {
        return SCOREBOARD_REVISION.get();
    }

    public static int getRevisionForTest() {
        return SCOREBOARD_REVISION.get();
    }

    /**
     * Retourne en O(1) (0 allocation) le nombre de lignes visibles et la largeur maximale déjà mis en cache
     * pour {@code objective} dans {@code outCountAndMaxWidth[0..1]}. Ne re-trie/reconstruit le cache
     * que sur mutation réelle du scoreboard ou changement d'objectif / dimension / police / pack.
     */
    public static boolean getCachedBounds(ScoreObjective objective, FontRenderer font, int[] outCountAndMaxWidth) {
        if (MashFlags.scoreboardHidden || objective == null || font == null
                || outCountAndMaxWidth == null || outCountAndMaxWidth.length < 2) {
            return false;
        }
        ensureCacheUpToDate(objective, font);
        int count = cachedCount;
        if (count <= 0) {
            return false;
        }
        outCountAndMaxWidth[0] = count;
        outCountAndMaxWidth[1] = cachedMaxWidth;
        return true;
    }

    private static void resetLineCache() {
        cachedCount = 0;
        cachedTitle = "";
        cachedTitleWidth = 0;
        cachedMaxWidth = 0;
        Arrays.fill(CACHED_NAMES, null);
        Arrays.fill(CACHED_POINTS, null);
        Arrays.fill(CACHED_POINTS_WIDTH, 0);
    }

    public static void clearCache() {
        cachedRevision = -1;
        cachedObjective = null;
        cachedFont = null;
        cachedHideNumbers = false;
        cachedNickHider = false;
        cachedNickReplacement = null;
        cachedUnicodeFlag = false;
        cachedFontMetricSig = 0;
        cachedPackSig = 0;
        lastSignatureCheckNs = 0L;
        lastHudDirtyNs = 0L;
        Arrays.fill(FILTERED_BUFFER, null);
        resetLineCache();
        HudCache.markDirty();
    }

    static boolean hasCachedReferencesForTest() {
        if (cachedObjective != null || cachedFont != null) {
            return true;
        }
        for (int i = 0; i < MAX_LINES; i++) {
            if (FILTERED_BUFFER[i] != null || CACHED_NAMES[i] != null || CACHED_POINTS[i] != null) {
                return true;
            }
        }
        return false;
    }

    private static int computeFontMetricSignature(FontRenderer font) {
        int h = font.FONT_HEIGHT;
        int wW = font.getCharWidth('W');
        int w0 = font.getCharWidth('0');
        int wa = font.getCharWidth('a');
        int wc = font.getCharWidth(':');
        return (h << 24) ^ (wW << 16) ^ (w0 << 8) ^ (wc << 4) ^ wa;
    }

    private static int computeActiveResourcePackSignature() {
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc == null || mc.getResourcePackRepository() == null) {
                return 0;
            }
            List<ResourcePackRepository.Entry> entries = mc.getResourcePackRepository().getRepositoryEntries();
            if (entries == null || entries.isEmpty()) {
                return 1;
            }
            int sig = 31 + entries.size();
            for (int i = 0, n = entries.size(); i < n; i++) {
                sig = sig * 31 + System.identityHashCode(entries.get(i));
            }
            return sig;
        } catch (Exception | LinkageError ignored) {
            return 0;
        }
    }

    private static void ensureCacheUpToDate(ScoreObjective objective, FontRenderer font) {
        boolean hideNumbers = MashFlags.scoreboardHideNumbers;
        boolean nickOn = MashFlags.nickHiderEnabled;
        String nickName = nickOn ? MashFlags.nickReplacement : null;
        int rev = SCOREBOARD_REVISION.get();
        boolean unicodeFlag = font.getUnicodeFlag();

        boolean baseMatch = (rev == cachedRevision)
                && (objective == cachedObjective)
                && (font == cachedFont)
                && (hideNumbers == cachedHideNumbers)
                && (nickOn == cachedNickHider)
                && (unicodeFlag == cachedUnicodeFlag)
                && Objects.equals(nickName, cachedNickReplacement);

        long nowNs = System.nanoTime();
        boolean needSigCheck = !baseMatch
                || lastSignatureCheckNs == 0L
                || (nowNs - lastSignatureCheckNs) >= SIGNATURE_CHECK_INTERVAL_NS
                || nowNs < lastSignatureCheckNs;

        int fontMetricSig = cachedFontMetricSig;
        int packSig = cachedPackSig;
        if (needSigCheck) {
            fontMetricSig = computeFontMetricSignature(font);
            packSig = computeActiveResourcePackSignature();
            lastSignatureCheckNs = nowNs;
        }

        boolean cacheHit = baseMatch
                && (fontMetricSig == cachedFontMetricSig)
                && (packSig == cachedPackSig);

        if (!cacheHit) {
            rebuildCache(objective, font, hideNumbers, nickOn, nickName, rev, unicodeFlag, fontMetricSig, packSig);
        }
    }

    public static void render(ScoreObjective objective, ScaledResolution scaledRes, FontRenderer font) {
        if (MashFlags.scoreboardHidden || objective == null || scaledRes == null || font == null) {
            return;
        }

        ensureCacheUpToDate(objective, font);

        int count = cachedCount;
        if (count == 0) {
            return;
        }

        boolean hideNumbers = cachedHideNumbers;

        int maxWidth = cachedMaxWidth;
        int fontHeight = Math.max(1, font.FONT_HEIGHT);
        int bodyHeight = count * fontHeight;
        int minBottomY = bodyHeight + fontHeight + 2;
        int maxBottomY = Math.max(minBottomY, scaledRes.getScaledHeight() - 2);
        int rawBottomY = scaledRes.getScaledHeight() / 2 + bodyHeight / 3 + MashFlags.scoreboardOffsetY;
        int bottomY = Math.max(minBottomY, Math.min(maxBottomY, rawBottomY));
        int rightMargin = 3;
        int leftX = scaledRes.getScaledWidth() - maxWidth - rightMargin;
        int rightX = scaledRes.getScaledWidth() - rightMargin + 2;
        int bgLeftX = leftX - 2;
        int topRowY = bottomY - bodyHeight;
        int headerTopY = topRowY - fontHeight - 1;
        int headerBottomY = topRowY - 1;

        drawScoreboardBackground(bgLeftX, headerTopY, headerBottomY, rightX, bottomY);

        int titleX = leftX + maxWidth / 2 - cachedTitleWidth / 2;
        GlStateManager.enableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
        GlStateManager.enableTexture2D();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        // Couleur opaque blanche : fonctionne à l'identique en rendu direct (blend actif) et dans HudCache.
        int textColor = 0xFFFFFFFF;
        FastFontBatcher.beginOuterBatch();
        try {
            if (cachedTitle != null) {
                font.drawString(cachedTitle, titleX, topRowY - fontHeight, textColor);
            }

            for (int i = 0; i < count; i++) {
                int rowY = bottomY - (i + 1) * fontHeight;
                String name = CACHED_NAMES[i];
                if (name != null) {
                    font.drawString(name, leftX, rowY, textColor);
                }
                if (!hideNumbers) {
                    String pts = CACHED_POINTS[i];
                    if (pts != null && !pts.isEmpty()) {
                        font.drawString(pts, rightX - CACHED_POINTS_WIDTH[i], rowY, textColor);
                    }
                }
            }
        } finally {
            try {
                FastFontBatcher.endOuterBatch();
            } finally {
                GlStateManager.disableBlend();
                GlStateManager.enableAlpha();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            }
        }
    }

    private static void rebuildCache(
            ScoreObjective objective,
            FontRenderer font,
            boolean hideNumbers,
            boolean nickOn,
            String nickName,
            int rev,
            boolean unicodeFlag,
            int fontMetricSig,
            int packSig
    ) {
        cachedRevision = rev;
        cachedObjective = objective;
        cachedFont = font;
        cachedHideNumbers = hideNumbers;
        cachedNickHider = nickOn;
        cachedNickReplacement = nickName;
        cachedUnicodeFlag = unicodeFlag;
        cachedFontMetricSig = fontMetricSig;
        cachedPackSig = packSig;

        Scoreboard scoreboard = objective.getScoreboard();
        Collection<Score> sorted = (scoreboard != null) ? scoreboard.getSortedScores(objective) : null;
        if (sorted == null || sorted.isEmpty()) {
            resetLineCache();
            return;
        }

        Score[] ring = FILTERED_BUFFER;
        int totalValid = 0;
        for (Score score : sorted) {
            if (score == null) {
                continue;
            }
            String playerName = score.getPlayerName();
            if (playerName == null || playerName.startsWith("#")) {
                continue;
            }
            ring[totalValid % MAX_LINES] = score;
            totalValid++;
        }

        int count = Math.min(totalValid, MAX_LINES);
        if (count == 0) {
            Arrays.fill(ring, null);
            resetLineCache();
            return;
        }
        cachedCount = count;

        int startRingIdx = totalValid > MAX_LINES ? (totalValid % MAX_LINES) : 0;
        String title = objective.getDisplayName();
        if (title == null) {
            title = "";
        }
        int titleW = font.getStringWidth(title);
        int maxWidth = titleW;
        int colonSpaceWidth = hideNumbers ? 0 : font.getStringWidth(": ");

        for (int i = 0; i < count; i++) {
            Score score = ring[(startRingIdx + i) % MAX_LINES];
            String rawName = score.getPlayerName();
            ScorePlayerTeam team = scoreboard.getPlayersTeam(rawName);
            String formattedName = ScorePlayerTeam.formatPlayerName(team, rawName);
            if (formattedName == null) {
                formattedName = "";
            }
            CACHED_NAMES[i] = formattedName;

            int nameWidth = font.getStringWidth(formattedName);
            int lineWidth;
            if (hideNumbers) {
                CACHED_POINTS[i] = "";
                CACHED_POINTS_WIDTH[i] = 0;
                lineWidth = nameWidth + 2;
            } else {
                String pts = formatRedPoints(score.getScorePoints());
                int ptsW = font.getStringWidth(pts);
                CACHED_POINTS[i] = pts;
                CACHED_POINTS_WIDTH[i] = ptsW;
                lineWidth = nameWidth + colonSpaceWidth + ptsW;
            }
            if (lineWidth > maxWidth) {
                maxWidth = lineWidth;
            }
        }
        for (int i = count; i < MAX_LINES; i++) {
            CACHED_NAMES[i] = null;
            CACHED_POINTS[i] = null;
            CACHED_POINTS_WIDTH[i] = 0;
        }
        // Libère immédiatement les références Score du tampon de filtrage
        Arrays.fill(ring, null);

        cachedTitle = title;
        cachedTitleWidth = titleW;
        cachedMaxWidth = maxWidth;
    }

    private static void drawScoreboardBackground(int left, int headerTop, int headerBottom, int right, int bodyBottom) {
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        GlStateManager.enableBlend();
        GlStateManager.disableTexture2D();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            putColoredRect(wr, left, headerTop, right, headerBottom, 0, 0, 0, 96);
            putColoredRect(wr, left, headerBottom, right, bodyBottom, 0, 0, 0, 80);
            tessellator.draw();
        } finally {
            GlStateManager.enableTexture2D();
            GlStateManager.disableBlend();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    private static void putColoredRect(WorldRenderer wr, int left, int top, int right, int bottom, int r, int g, int b, int a) {
        wr.pos((double) left, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) right, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) right, (double) top, 0.0D).color(r, g, b, a).endVertex();
        wr.pos((double) left, (double) top, 0.0D).color(r, g, b, a).endVertex();
    }
}
