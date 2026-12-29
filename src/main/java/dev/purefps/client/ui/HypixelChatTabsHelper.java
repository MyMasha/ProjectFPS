package dev.purefps.client.ui;

import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.GlStateManager;

import java.util.Arrays;
import java.util.Locale;

/**
 * Interactive Hypixel Chat Channel Tabs (ALL / TEAM / PARTY) rendered directly above the GuiChat input bar.
 */
public final class HypixelChatTabsHelper {

    public static final int CHANNEL_ALL = 0;
    public static final int CHANNEL_TEAM = 1;
    public static final int CHANNEL_PARTY = 2;

    private static final String[] CHANNEL_LABELS = {"ALL", "TEAM", "PARTY"};
    private static final int CHANNEL_COUNT = CHANNEL_LABELS.length;
    private static final int MAX_UNREAD_COUNT = 99;
    private static final String SESSION_DISCONNECTED = "__disconnected__";

    private static final int[] CHANNEL_ACCENTS = {
            0xFF38BDF8, // ALL - Sky Blue
            0xFF34D399, // TEAM - Emerald Green
            0xFFA855F7  // PARTY - Royal Purple
    };

    private static final int[] TAB_XS_SCRATCH = new int[CHANNEL_COUNT];
    private static final int[] TAB_WS_SCRATCH = new int[CHANNEL_COUNT];
    private static final int[] TEXT_WS_SCRATCH = new int[CHANNEL_COUNT];
    private static final boolean[] HOVERED_SCRATCH = new boolean[CHANNEL_COUNT];
    private static final String[] TAB_TEXT_SCRATCH = new String[CHANNEL_COUNT];
    private static final int[] UNREAD_COUNTS = new int[CHANNEL_COUNT];

    private static int activeChannel = CHANNEL_ALL;
    private static String lastSessionKey = null;
    private static volatile boolean teamGameDetected = false;

    private HypixelChatTabsHelper() {
    }

    public static int getChannelCount() {
        return CHANNEL_COUNT;
    }

    public static String getChannelLabel(int channel) {
        if (channel < 0 || channel >= CHANNEL_COUNT) {
            return "";
        }
        return CHANNEL_LABELS[channel];
    }

    public static int getActiveChannel() {
        return sanitizeChannel(activeChannel);
    }

    public static void setActiveChannel(int channel) {
        if (channel >= CHANNEL_ALL && channel < CHANNEL_COUNT) {
            activeChannel = channel;
            clearUnreadForSelectedChannel(channel);
        }
    }

    /**
     * Réinitialise complètement l'état des onglets (canal actif = ALL, compteurs non lus = 0, session effacée).
     */
    public static void resetState() {
        activeChannel = CHANNEL_ALL;
        Arrays.fill(UNREAD_COUNTS, 0);
        lastSessionKey = null;
        teamGameDetected = false;
    }

    /**
     * À appeler lors d'une déconnexion afin de remettre le canal sur ALL et purger les compteurs non lus.
     */
    public static void onDisconnect() {
        activeChannel = CHANNEL_ALL;
        Arrays.fill(UNREAD_COUNTS, 0);
        lastSessionKey = SESSION_DISCONNECTED;
        teamGameDetected = false;
    }

    /**
     * À appeler lors d'un changement de serveur (IP/nom normalisé). Réinitialise l'état si le serveur change
     * ou si la clé est {@code null}/vide (déconnexion).
     */
    public static void onServerChange(String serverKey) {
        String normalized = (serverKey == null || serverKey.trim().isEmpty())
                ? SESSION_DISCONNECTED
                : serverKey.trim().toLowerCase(Locale.ROOT);
        if (SESSION_DISCONNECTED.equals(normalized)) {
            onDisconnect();
            return;
        }
        if (lastSessionKey == null || !lastSessionKey.equals(normalized)) {
            activeChannel = CHANNEL_ALL;
            Arrays.fill(UNREAD_COUNTS, 0);
            lastSessionKey = normalized;
            teamGameDetected = false;
        }
    }

    public static int getUnreadCount(int channel) {
        if (channel < 0 || channel >= CHANNEL_COUNT) {
            return 0;
        }
        return UNREAD_COUNTS[channel];
    }

    public static void clearUnreadCount(int channel) {
        if (channel >= 0 && channel < CHANNEL_COUNT) {
            UNREAD_COUNTS[channel] = 0;
        }
    }

    public static void clearAllUnreadCounts() {
        Arrays.fill(UNREAD_COUNTS, 0);
    }

    /**
     * Enregistre un nouveau message entrant pour incrémenter le compteur non lu si le joueur regarde un autre onglet.
     */
    public static void recordIncomingMessage(String unformattedText) {
        syncSessionState(safeGetMinecraft());
        if (!isModuleActive() || unformattedText == null || unformattedText.trim().isEmpty()) {
            return;
        }
        String low = normalizeChatLine(unformattedText);
        if (!low.isEmpty()) {
            if (isExplicitTeamMessage(low) || low.startsWith("[shout]")) {
                teamGameDetected = true;
            } else if (low.contains("joined the lobby!")
                    || low.contains("a rejoint le lobby !")
                    || low.startsWith("sending you to mini")
                    || low.startsWith("sending you to lobby")
                    || low.startsWith("welcome to hypixel")) {
                teamGameDetected = false;
            }
        }
        int current = sanitizeChannel(activeChannel);
        if (current == CHANNEL_ALL) {
            return;
        }
        int target = classifyMessageChannel(unformattedText);
        if (target >= 0 && target < CHANNEL_COUNT && target != current) {
            int next = UNREAD_COUNTS[target] + 1;
            UNREAD_COUNTS[target] = Math.min(next, MAX_UNREAD_COUNT);
        }
    }

    public static int classifyMessageChannel(String unformattedText) {
        if (unformattedText == null || unformattedText.isEmpty()) {
            return CHANNEL_ALL;
        }
        String low = normalizeChatLine(unformattedText);
        if (low.isEmpty()) {
            return CHANNEL_ALL;
        }
        if (isPartyMessage(low)) {
            return CHANNEL_PARTY;
        }
        if (isExplicitTeamMessage(low)) {
            return CHANNEL_TEAM;
        }
        return CHANNEL_ALL;
    }

    public static void cycleChannel() {
        cycleChannel(1);
    }

    /**
     * Fait tourner le canal actif de {@code delta} crans avec modulo sécurisé (sans débordement entier
     * ni {@link ArrayIndexOutOfBoundsException}, même pour un delta négatif ou {@link Integer#MIN_VALUE}).
     */
    public static int cycleChannel(int delta) {
        Minecraft mc = safeGetMinecraft();
        syncSessionState(mc);
        int current = sanitizeChannel(activeChannel);
        int normalizedDelta = Math.floorMod(delta, CHANNEL_COUNT);
        int next = (current + normalizedDelta) % CHANNEL_COUNT;
        activeChannel = next;
        clearUnreadForSelectedChannel(next);
        playClickSafely();
        refreshChatSafely(mc);
        return next;
    }

    public static boolean isModuleActive() {
        return PureFPSConfig.enabled && MashFlags.hypChatTabs;
    }

    public static void renderChatTabs(int screenWidth, int screenHeight, int mouseX, int mouseY, FontRenderer font) {
        if (!isModuleActive() || font == null || screenWidth <= 0 || screenHeight <= 0) {
            return;
        }
        Minecraft mc = safeGetMinecraft();
        syncSessionState(mc);
        int current = sanitizeChannel(activeChannel);
        UiThemePalette theme = UiThemePalette.current();
        boolean hypixel = isOnHypixelServer(mc);

        GlStateManager.pushMatrix();
        try {
            GlStateManager.enableAlpha();
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

            int barY = Math.max(0, screenHeight - 28);
            int barH = 12;
            int curX = 2;

            // Passe 1 : tous les fonds mats & bordures hairline 1px style Opti Client
            int baseBg = theme.hudBg;
            int hoverBg = theme.cardBgHover;
            int activeBg = theme.cardBgActive;
            int borderCol = theme.hudBorder;
            for (int i = 0; i < CHANNEL_COUNT; i++) {
                String label = formatTabLabel(i, current);
                int textW = font.getStringWidth(label);
                int tabW = textW + 14;
                boolean selected = (current == i);
                boolean hovered = mouseX >= curX && mouseX < curX + tabW && mouseY >= barY && mouseY < barY + barH;

                TAB_TEXT_SCRATCH[i] = label;
                TAB_XS_SCRATCH[i] = curX;
                TAB_WS_SCRATCH[i] = tabW;
                TEXT_WS_SCRATCH[i] = textW;
                HOVERED_SCRATCH[i] = hovered;

                int bg = selected ? activeBg : (hovered ? hoverBg : baseBg);
                Gui.drawRect(curX, barY, curX + tabW, barY + barH, bg);
                // Bordure hairline 1px
                Gui.drawRect(curX, barY, curX + tabW, barY + 1, borderCol);
                Gui.drawRect(curX, barY, curX + 1, barY + barH, borderCol);
                Gui.drawRect(curX + tabW - 1, barY, curX + tabW, barY + barH, borderCol);

                int accent = CHANNEL_ACCENTS[i];
                if (selected) {
                    Gui.drawRect(curX, barY + barH - 2, curX + tabW, barY + barH, accent);
                } else if (hovered) {
                    Gui.drawRect(curX, barY + barH - 1, curX + tabW, barY + barH, NanoUiRenderer.withAlpha(accent, 0x99));
                } else {
                    Gui.drawRect(curX, barY + barH - 1, curX + tabW, barY + barH, borderCol);
                }
                curX += tabW + 3;
            }

            String statusText;
            if (current == CHANNEL_PARTY) {
                statusText = PureFPSConfig.isEnglish() ? "\u00a7dParty Chat (/pc)" : "\u00a7dCanal Groupe (/pc)";
            } else if (current == CHANNEL_TEAM) {
                if (hypixel) {
                    statusText = PureFPSConfig.isEnglish() ? "\u00a7aTeam Chat (/ac)" : "\u00a7aCanal Équipe (/ac)";
                } else {
                    statusText = PureFPSConfig.isEnglish() ? "\u00a7aTeam Chat" : "\u00a7aCanal Équipe";
                }
            } else if (hypixel && teamGameDetected) {
                statusText = PureFPSConfig.isEnglish() ? "\u00a7bAll Chat (/shout)" : "\u00a7bCanal Global (/shout)";
            } else if (hypixel) {
                statusText = PureFPSConfig.isEnglish() ? "\u00a7bAll Chat (/ac)" : "\u00a7bCanal Global (/ac)";
            } else {
                statusText = PureFPSConfig.isEnglish() ? "\u00a7bAll Chat" : "\u00a7bCanal Global";
            }
            int statusW = font.getStringWidth(statusText) + 8;
            Gui.drawRect(curX + 2, barY, curX + 2 + statusW, barY + barH, baseBg);
            Gui.drawRect(curX + 2, barY, curX + 2 + statusW, barY + 1, borderCol);
            Gui.drawRect(curX + 2, barY + barH - 1, curX + 2 + statusW, barY + barH, borderCol);

            // Passe 2 : tout le texte en 1 seul draw call GPU avec état GL proprement rétabli après Gui.drawRect
            GlStateManager.enableAlpha();
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            boolean textShadow = !theme.light;
            dev.purefps.core.FastFontBatcher.beginOuterBatch();
            try {
                for (int i = 0; i < CHANNEL_COUNT; i++) {
                    boolean selected = (current == i);
                    boolean hovered = HOVERED_SCRATCH[i];
                    int textColor = selected ? theme.hudText : (hovered ? theme.textPrimary : theme.hudSubtext);
                    int textX = TAB_XS_SCRATCH[i] + (TAB_WS_SCRATCH[i] - TEXT_WS_SCRATCH[i]) / 2;
                    font.drawString(TAB_TEXT_SCRATCH[i], (float) textX, (float) (barY + 2), textColor, textShadow);
                }
                font.drawString(statusText, (float) (curX + 6), (float) (barY + 2), theme.hudText, textShadow);
            } finally {
                dev.purefps.core.FastFontBatcher.endOuterBatch();
            }
        } finally {
            GlStateManager.disableBlend();
            GlStateManager.enableAlpha();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    public static boolean onMouseClicked(int mouseX, int mouseY, int mouseButton, int screenWidth, int screenHeight) {
        if (!isModuleActive() || mouseButton != 0 || screenWidth <= 0 || screenHeight <= 0) {
            return false;
        }
        Minecraft mc = safeGetMinecraft();
        if (mc == null || mc.fontRendererObj == null) {
            return false;
        }
        syncSessionState(mc);
        int current = sanitizeChannel(activeChannel);
        FontRenderer font = mc.fontRendererObj;
        int barY = Math.max(0, screenHeight - 28);
        int barH = 12;
        if (mouseY < barY || mouseY >= barY + barH) {
            return false;
        }

        int curX = 2;
        for (int i = 0; i < CHANNEL_COUNT; i++) {
            int tabW = font.getStringWidth(formatTabLabel(i, current)) + 14;
            if (mouseX >= curX && mouseX < curX + tabW) {
                if (current != i) {
                    activeChannel = i;
                    clearUnreadForSelectedChannel(i);
                    playClickSafely();
                    refreshChatSafely(mc);
                }
                return true;
            }
            curX += tabW + 3;
        }
        return false;
    }

    public static void sendRoutedChatMessage(GuiScreen chatScreen, String rawMessage) {
        if (chatScreen == null || rawMessage == null) {
            return;
        }
        String trimmedRaw = rawMessage.trim();
        if (trimmedRaw.isEmpty()) {
            return;
        }
        Minecraft mc = safeGetMinecraft();
        syncSessionState(mc);
        if (trimmedRaw.startsWith("/") || !isModuleActive() || !MashFlags.hypChatTabsAutoPrefix) {
            chatScreen.sendChatMessage(rawMessage, true);
            return;
        }
        String transformed = transformOutgoingChatMessage(rawMessage);
        if (transformed == null || transformed.trim().isEmpty()) {
            return;
        }
        if (transformed.equals(rawMessage)) {
            chatScreen.sendChatMessage(rawMessage, true);
            return;
        }
        if (mc != null && mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null) {
            mc.ingameGUI.getChatGUI().addToSentMessages(rawMessage);
        }
        chatScreen.sendChatMessage(transformed, false);
    }

    public static String transformOutgoingChatMessage(String rawMessage) {
        if (rawMessage == null || rawMessage.isEmpty() || !isModuleActive() || !MashFlags.hypChatTabsAutoPrefix) {
            return rawMessage;
        }
        String trimmed = rawMessage.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("/")) {
            return rawMessage;
        }
        Minecraft mc = safeGetMinecraft();
        syncSessionState(mc);
        int current = sanitizeChannel(activeChannel);
        boolean singleplayer = mc != null && mc.isSingleplayer();
        boolean hypixel = isOnHypixelServer(mc);
        if (current == CHANNEL_PARTY) {
            return singleplayer ? ("[Party] " + rawMessage) : ("/pc " + rawMessage);
        }
        if (current == CHANNEL_TEAM) {
            if (singleplayer) {
                return "[Team] " + rawMessage;
            }
            // Sur Hypixel, /tc n'existe pas : le chat de partie/équipe utilise /ac (qui force le canal équipe en jeu d'équipe même après /chat p)
            return hypixel ? ("/ac " + rawMessage) : rawMessage;
        }
        // Canal ALL : en jeu d'équipe Hypixel ([TEAM]/[SHOUT] détecté), parler à tous utilise /shout ; sinon /ac sur Hypixel
        if (hypixel) {
            return teamGameDetected ? ("/shout " + rawMessage) : ("/ac " + rawMessage);
        }
        return rawMessage;
    }

    private static boolean isOnHypixelServer(Minecraft mc) {
        if (mc == null || mc.isSingleplayer()) {
            return false;
        }
        try {
            ServerData sd = mc.getCurrentServerData();
            return sd != null && dev.purefps.client.ClientEventBridge.isHypixelServerAddress(sd.serverIP);
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    public static boolean shouldDisplayChatLine(String unformattedText) {
        syncSessionState(safeGetMinecraft());
        int current = sanitizeChannel(activeChannel);
        if (!isModuleActive() || !MashFlags.hypChatTabsFilter || current == CHANNEL_ALL) {
            return true;
        }
        if (unformattedText == null || unformattedText.isEmpty()) {
            return true;
        }
        String low = normalizeChatLine(unformattedText);
        if (low.isEmpty()) {
            return true;
        }
        if (current == CHANNEL_PARTY) {
            return isPartyMessage(low);
        }
        if (current == CHANNEL_TEAM) {
            return !isPartyMessage(low) && isExplicitTeamMessage(low);
        }
        return true;
    }

    private static int sanitizeChannel(int channel) {
        if (channel < CHANNEL_ALL || channel >= CHANNEL_COUNT) {
            activeChannel = CHANNEL_ALL;
            return CHANNEL_ALL;
        }
        return channel;
    }

    private static void clearUnreadForSelectedChannel(int channel) {
        if (channel == CHANNEL_ALL) {
            Arrays.fill(UNREAD_COUNTS, 0);
        } else if (channel >= 0 && channel < CHANNEL_COUNT) {
            UNREAD_COUNTS[channel] = 0;
        }
    }

    private static String formatTabLabel(int channel, int currentActive) {
        if (channel < 0 || channel >= CHANNEL_COUNT) {
            return "";
        }
        int unread = UNREAD_COUNTS[channel];
        if (channel == currentActive || unread <= 0) {
            return CHANNEL_LABELS[channel];
        }
        return CHANNEL_LABELS[channel] + " (" + unread + ")";
    }

    private static Minecraft safeGetMinecraft() {
        try {
            return Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static void syncSessionState(Minecraft mc) {
        if (mc == null) {
            return;
        }
        String currentKey = resolveCurrentSessionKey(mc);
        if (currentKey == null) {
            return;
        }
        if (lastSessionKey == null) {
            lastSessionKey = currentKey;
            if (SESSION_DISCONNECTED.equals(currentKey)) {
                activeChannel = CHANNEL_ALL;
                Arrays.fill(UNREAD_COUNTS, 0);
            }
            return;
        }
        if (!lastSessionKey.equals(currentKey)) {
            lastSessionKey = currentKey;
            activeChannel = CHANNEL_ALL;
            Arrays.fill(UNREAD_COUNTS, 0);
            teamGameDetected = false;
        }
    }

    private static String resolveCurrentSessionKey(Minecraft mc) {
        try {
            ServerData sd = mc.getCurrentServerData();
            if (mc.theWorld == null) {
                if (sd == null || sd.serverIP == null || sd.serverIP.trim().isEmpty()) {
                    return SESSION_DISCONNECTED;
                }
                return "mp:" + sd.serverIP.trim().toLowerCase(Locale.ROOT);
            }
            if (mc.isSingleplayer()) {
                return "singleplayer";
            }
            if (sd != null && sd.serverIP != null && !sd.serverIP.trim().isEmpty()) {
                return "mp:" + sd.serverIP.trim().toLowerCase(Locale.ROOT);
            }
            return "mp:unknown";
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static void playClickSafely() {
        try {
            MashAudioEngine.playClick();
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void refreshChatSafely(Minecraft mc) {
        if (mc != null && mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null) {
            try {
                mc.ingameGUI.getChatGUI().refreshChat();
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static String normalizeChatLine(String text) {
        String stripped = stripFormattingCodes(text);
        String low = stripped.toLowerCase(Locale.ROOT).trim();
        // Retire un éventuel horodatage [HH:MM] ou [HH:MM:SS]
        if (low.length() >= 8
                && low.charAt(0) == '['
                && Character.isDigit(low.charAt(1))
                && Character.isDigit(low.charAt(2))
                && low.charAt(3) == ':'
                && Character.isDigit(low.charAt(4))
                && Character.isDigit(low.charAt(5))
                && low.charAt(6) == ']'
                && low.charAt(7) == ' ') {
            low = low.substring(8).trim();
        } else if (low.length() >= 11
                && low.charAt(0) == '['
                && Character.isDigit(low.charAt(1))
                && Character.isDigit(low.charAt(2))
                && low.charAt(3) == ':'
                && Character.isDigit(low.charAt(4))
                && Character.isDigit(low.charAt(5))
                && low.charAt(6) == ':'
                && Character.isDigit(low.charAt(7))
                && Character.isDigit(low.charAt(8))
                && low.charAt(9) == ']'
                && low.charAt(10) == ' ') {
            low = low.substring(11).trim();
        }
        return low;
    }

    private static String stripFormattingCodes(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        int first = text.indexOf('\u00a7');
        if (first < 0) {
            return text;
        }
        int len = text.length();
        StringBuilder sb = new StringBuilder(len);
        sb.append(text, 0, first);
        for (int i = first; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7') {
                if (i + 1 < len) {
                    char next = text.charAt(i + 1);
                    i++;
                    if (Character.isHighSurrogate(next) && i + 1 < len && Character.isLowSurrogate(text.charAt(i + 1))) {
                        i++;
                    }
                }
                continue;
            }
            sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isPartyMessage(String low) {
        return low.startsWith("party >")
                || low.startsWith("[party]")
                || low.startsWith("groupe >")
                || low.startsWith("[groupe]")
                || low.startsWith("p >")
                || low.contains("party >")
                || low.contains("[party]")
                || low.contains("groupe >")
                || low.contains("[groupe]")
                || low.contains(" p > ")
                || low.contains("joined the party")
                || low.contains("left the party")
                || low.contains("you are not in a party")
                || low.contains("party chat")
                || low.contains("party leader")
                || low.contains("party members");
    }

    private static boolean isExplicitTeamMessage(String low) {
        return low.startsWith("[team]")
                || low.startsWith("team >")
                || low.startsWith("[équipe]")
                || low.startsWith("[equipe]")
                || low.contains("[team]")
                || low.contains("team >");
    }
}
