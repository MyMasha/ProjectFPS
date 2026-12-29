package dev.purefps.mixin;

import dev.purefps.client.ui.HypixelChatTabsHelper;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.ChatLine;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiNewChat;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.IChatComponent;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.time.LocalTime;
import java.util.List;
import java.util.Locale;

/**
 * Option Chat Épuré (type Lunar / Badlion) + filtrage par onglet ALL / TEAM / PARTY + Timestamps + AutoGG.
 */
@Mixin(GuiNewChat.class)
public abstract class MixinGuiNewChat extends Gui {

    @Shadow
    @Final
    private Minecraft mc;

    @Shadow
    @Final
    private List<ChatLine> chatLines;

    @Shadow
    public abstract void deleteChatLine(int id);

    @Shadow
    public abstract void refreshChat();

    @Unique
    private long purefps$lastAutoGgMs = 0L;
    @Unique
    private long purefps$lastGgClusterMs = 0L;
    @Unique
    private boolean purefps$lastLineWasBlankOrDivider = false;
    @Unique
    private boolean purefps$tabsStateInitialized = false;
    @Unique
    private boolean purefps$lastTabsActive = false;
    @Unique
    private boolean purefps$lastTabsFilter = false;

    @Unique
    private static String purefps$stripLeadingTimestamp(String text) {
        if (text != null && text.length() >= 8
                && text.charAt(0) == '['
                && Character.isDigit(text.charAt(1))
                && Character.isDigit(text.charAt(2))
                && text.charAt(3) == ':'
                && Character.isDigit(text.charAt(4))
                && Character.isDigit(text.charAt(5))
                && text.charAt(6) == ']'
                && text.charAt(7) == ' ') {
            return text.substring(8);
        }
        return text;
    }

    @Unique
    private static boolean purefps$isSystemGameOverBanner(String unformatted) {
        if (unformatted == null) {
            return false;
        }
        String trimmed = purefps$stripLeadingTimestamp(unformatted).trim();
        if (trimmed.isEmpty()) {
            return false;
        }
        String low = trimmed.toLowerCase(Locale.ROOT);
        // Exclut tout message envoyé par un joueur (préfixes <Joueur>, PM, canaux, séparateurs » / >)
        if (low.startsWith("<")
                || low.startsWith("from ")
                || low.startsWith("to ")
                || low.startsWith("party >")
                || low.startsWith("guild >")
                || low.startsWith("officer >")
                || low.startsWith("co-op >")
                || low.startsWith("[shout]")
                || low.startsWith("[team]")
                || low.startsWith("[party]")
                || low.startsWith("[guild]")
                || low.startsWith("[spectator]")
                || low.contains(" \u00bb ")
                || low.contains(" > ")) {
            return false;
        }
        if (low.startsWith("winner:") || low.startsWith("winners:")
                || low.startsWith("winner -") || low.startsWith("winners -")) {
            return true;
        }
        // Tout autre message contenant ": " provient généralement d'un joueur ("Pseudo: texte")
        if (low.contains(": ")) {
            return false;
        }
        return low.startsWith("1st killer -")
                || low.startsWith("1st place -")
                || low.startsWith("winning team -")
                || low.equals("reward summary")
                || low.startsWith("reward summary ");
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/GuiNewChat;drawRect(IIIII)V", ordinal = 0)
    )
    private void purefps$conditionalChatBackground(int left, int top, int right, int bottom, int color) {
        if (PureFPSConfig.enabled && PureFPSConfig.transparentChat) {
            return;
        }
        if (PureFPSConfig.enabled && this.purefps$chatBatchActive) {
            this.purefps$queueChatBgRect(left, top, right, bottom, color);
            return;
        }
        drawRect(left, top, right, bottom, color);
    }

    @Unique
    private boolean purefps$chatBatchActive = false;

    @Unique
    private ChatLine purefps$currentChatLine = null;

    @Unique
    private int purefps$bgRectCount = 0;
    @Unique
    private int[] purefps$bgLeft = new int[32];
    @Unique
    private int[] purefps$bgTop = new int[32];
    @Unique
    private int[] purefps$bgRight = new int[32];
    @Unique
    private int[] purefps$bgBottom = new int[32];
    @Unique
    private int[] purefps$bgColor = new int[32];

    @Unique
    private int purefps$deferredTextCount = 0;
    @Unique
    private String[] purefps$deferredText = new String[32];
    @Unique
    private float[] purefps$deferredX = new float[32];
    @Unique
    private float[] purefps$deferredY = new float[32];
    @Unique
    private int[] purefps$deferredColor = new int[32];

    @Unique
    private void purefps$queueChatBgRect(int left, int top, int right, int bottom, int color) {
        int idx = this.purefps$bgRectCount;
        if (idx >= this.purefps$bgColor.length) {
            int nextCap = this.purefps$bgColor.length << 1;
            this.purefps$bgLeft = java.util.Arrays.copyOf(this.purefps$bgLeft, nextCap);
            this.purefps$bgTop = java.util.Arrays.copyOf(this.purefps$bgTop, nextCap);
            this.purefps$bgRight = java.util.Arrays.copyOf(this.purefps$bgRight, nextCap);
            this.purefps$bgBottom = java.util.Arrays.copyOf(this.purefps$bgBottom, nextCap);
            this.purefps$bgColor = java.util.Arrays.copyOf(this.purefps$bgColor, nextCap);
        }
        this.purefps$bgLeft[idx] = left;
        this.purefps$bgTop[idx] = top;
        this.purefps$bgRight[idx] = right;
        this.purefps$bgBottom[idx] = bottom;
        this.purefps$bgColor[idx] = color;
        this.purefps$bgRectCount = idx + 1;
    }

    @Unique
    private void purefps$queueDeferredChatText(String text, float x, float y, int color) {
        int idx = this.purefps$deferredTextCount;
        if (idx >= this.purefps$deferredColor.length) {
            int nextCap = this.purefps$deferredColor.length << 1;
            this.purefps$deferredText = java.util.Arrays.copyOf(this.purefps$deferredText, nextCap);
            this.purefps$deferredX = java.util.Arrays.copyOf(this.purefps$deferredX, nextCap);
            this.purefps$deferredY = java.util.Arrays.copyOf(this.purefps$deferredY, nextCap);
            this.purefps$deferredColor = java.util.Arrays.copyOf(this.purefps$deferredColor, nextCap);
        }
        this.purefps$deferredText[idx] = text;
        this.purefps$deferredX[idx] = x;
        this.purefps$deferredY[idx] = y;
        this.purefps$deferredColor[idx] = color;
        this.purefps$deferredTextCount = idx + 1;
    }

    @Unique
    private void purefps$flushChatBackgroundRects() {
        int count = this.purefps$bgRectCount;
        if (count <= 0) {
            return;
        }
        this.purefps$bgRectCount = 0;
        Tessellator tessellator = Tessellator.getInstance();
        WorldRenderer wr = tessellator.getWorldRenderer();
        GlStateManager.enableBlend();
        GlStateManager.disableTexture2D();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        try {
            wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
            for (int i = 0; i < count; i++) {
                int left = this.purefps$bgLeft[i];
                int top = this.purefps$bgTop[i];
                int right = this.purefps$bgRight[i];
                int bottom = this.purefps$bgBottom[i];
                if (left < right) {
                    int tmp = left;
                    left = right;
                    right = tmp;
                }
                if (top < bottom) {
                    int tmp = top;
                    top = bottom;
                    bottom = tmp;
                }
                int c = this.purefps$bgColor[i];
                int a = (c >>> 24) & 255;
                int r = (c >>> 16) & 255;
                int g = (c >>> 8) & 255;
                int b = c & 255;
                wr.pos((double) left, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
                wr.pos((double) right, (double) bottom, 0.0D).color(r, g, b, a).endVertex();
                wr.pos((double) right, (double) top, 0.0D).color(r, g, b, a).endVertex();
                wr.pos((double) left, (double) top, 0.0D).color(r, g, b, a).endVertex();
            }
            tessellator.draw();
        } finally {
            GlStateManager.enableTexture2D();
            GlStateManager.disableBlend();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        }
    }

    @Unique
    private static boolean purefps$isMotdDividerLine(String unformatted) {
        if (unformatted == null) {
            return false;
        }
        String trimmed = unformatted.trim();
        int len = trimmed.length();
        if (len < 12) {
            return false;
        }
        int dividerChars = 0;
        for (int i = 0; i < len; i++) {
            char c = trimmed.charAt(i);
            if (c == '-' || c == '=' || c == '_' || c == '*' || c == '~'
                    || c == '\u25ac' || c == '\u2500' || c == '\u2501' || c == '\u2550') {
                dividerChars++;
            } else if (c != ' ') {
                return false;
            }
        }
        return dividerChars >= 12;
    }

    @Unique
    private static boolean purefps$isShortGgPlayerMessage(String low) {
        if (low == null || low.isEmpty()) {
            return false;
        }
        int sep = low.indexOf(": ");
        int sepLen = 2;
        if (sep < 0) {
            sep = low.indexOf(" \u00bb ");
            sepLen = 3;
        }
        if (sep <= 0 || sep + sepLen >= low.length()) {
            return false;
        }
        String payload = low.substring(sep + sepLen).trim();
        return "gg".equals(payload)
                || "gg!".equals(payload)
                || "gg.".equals(payload)
                || "gf".equals(payload)
                || "gf!".equals(payload)
                || "good game".equals(payload)
                || "good game!".equals(payload)
                || "gg wp".equals(payload)
                || "ggwp".equals(payload)
                || "glhf".equals(payload)
                || "gl hf".equals(payload)
                || "wp".equals(payload);
    }

    @Inject(method = "drawChat", at = @At("HEAD"))
    private void purefps$refreshChatOnTabConfigToggle(int updateCounter, CallbackInfo ci) {
        boolean tabsActive = HypixelChatTabsHelper.isModuleActive();
        boolean tabsFilter = tabsActive && MashFlags.hypChatTabsFilter;
        if (!this.purefps$tabsStateInitialized) {
            this.purefps$tabsStateInitialized = true;
            this.purefps$lastTabsActive = tabsActive;
            this.purefps$lastTabsFilter = tabsFilter;
        } else if (tabsActive != this.purefps$lastTabsActive || tabsFilter != this.purefps$lastTabsFilter) {
            this.purefps$lastTabsActive = tabsActive;
            this.purefps$lastTabsFilter = tabsFilter;
            this.refreshChat();
        }
    }

    @Unique
    private void purefps$flushDeferredChatText() {
        int count = this.purefps$deferredTextCount;
        if (count <= 0) {
            return;
        }
        this.purefps$deferredTextCount = 0;
        FontRenderer font = this.mc != null ? this.mc.fontRendererObj : null;
        if (font == null) {
            java.util.Arrays.fill(this.purefps$deferredText, 0, count, null);
            return;
        }
        boolean useShadow = !PureFPSConfig.enabled || MashFlags.chatTextShadow;
        GlStateManager.enableAlpha();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.enableTexture2D();
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
        try {
            for (int i = 0; i < count; i++) {
                String text = this.purefps$deferredText[i];
                this.purefps$deferredText[i] = null;
                if (text != null) {
                    font.drawString(text, this.purefps$deferredX[i], this.purefps$deferredY[i], this.purefps$deferredColor[i], useShadow);
                }
            }
        } finally {
            java.util.Arrays.fill(this.purefps$deferredText, 0, count, null);
        }
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/ChatLine;getChatComponent()Lnet/minecraft/util/IChatComponent;")
    )
    private IChatComponent purefps$trackChatLineForCache(ChatLine chatLine) {
        this.purefps$currentChatLine = chatLine;
        return chatLine.getChatComponent();
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/util/IChatComponent;getFormattedText()Ljava/lang/String;")
    )
    private String purefps$getCachedChatLineText(IChatComponent component) {
        ChatLine line = this.purefps$currentChatLine;
        this.purefps$currentChatLine = null;
        if (PureFPSConfig.enabled && line instanceof dev.purefps.core.MixinBridges.ChatLineCache) {
            return ((dev.purefps.core.MixinBridges.ChatLineCache) line).purefps$getCachedFormattedText();
        }
        return component.getFormattedText();
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/gui/FontRenderer;drawStringWithShadow(Ljava/lang/String;FFI)I")
    )
    private int purefps$deferChatTextBehindBatchedRects(FontRenderer fontRenderer, String text, float x, float y, int color) {
        if (this.purefps$chatBatchActive && this.purefps$bgRectCount > 0) {
            this.purefps$queueDeferredChatText(text, x, y, color);
            return 0;
        }
        boolean useShadow = !PureFPSConfig.enabled || MashFlags.chatTextShadow;
        return fontRenderer.drawString(text, x, y, color, useShadow);
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;scale(FFF)V", ordinal = 0)
    )
    private void purefps$beginChatTextBatch(float x, float y, float z) {
        this.purefps$bgRectCount = 0;
        this.purefps$deferredTextCount = 0;
        this.purefps$currentChatLine = null;
        GlStateManager.scale(x, y, z);
        if (PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer && !this.purefps$chatBatchActive) {
            dev.purefps.core.FastFontBatcher.beginOuterBatch();
            this.purefps$chatBatchActive = true;
        }
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;translate(FFF)V", ordinal = 1)
    )
    private void purefps$flushChatTextBeforeScrollbar(float x, float y, float z) {
        if (this.purefps$chatBatchActive) {
            try {
                this.purefps$flushChatBackgroundRects();
                this.purefps$flushDeferredChatText();
                GlStateManager.enableAlpha();
                GlStateManager.enableBlend();
                GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
                GlStateManager.enableTexture2D();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                dev.purefps.core.FastFontBatcher.flushIfPending();
            } finally {
                GlStateManager.disableAlpha();
                GlStateManager.disableBlend();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            }
        }
        GlStateManager.translate(x, y, z);
    }

    @Unique
    private void purefps$finishChatTextBatch() {
        this.purefps$currentChatLine = null;
        if (this.purefps$chatBatchActive) {
            this.purefps$chatBatchActive = false;
            try {
                this.purefps$flushChatBackgroundRects();
                this.purefps$flushDeferredChatText();
                GlStateManager.enableAlpha();
                GlStateManager.enableBlend();
                GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
                GlStateManager.enableTexture2D();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            } finally {
                try {
                    dev.purefps.core.FastFontBatcher.endOuterBatch();
                } finally {
                    GlStateManager.disableAlpha();
                    GlStateManager.disableBlend();
                    GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                }
            }
        }
    }

    @Redirect(
            method = "drawChat",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;popMatrix()V", ordinal = 0)
    )
    private void purefps$endChatTextBatch() {
        this.purefps$finishChatTextBatch();
        GlStateManager.popMatrix();
    }

    @Inject(method = "drawChat", at = @At("RETURN"))
    private void purefps$endChatTextBatchFallback(int updateCounter, CallbackInfo ci) {
        this.purefps$finishChatTextBatch();
    }

    @ModifyVariable(method = "printChatMessageWithOptionalDeletion", at = @At("HEAD"), argsOnly = true)
    private IChatComponent purefps$prependChatTimestamp(IChatComponent chatComponent) {
        if (!PureFPSConfig.enabled || !MashFlags.chatTimestamps || chatComponent == null) {
            return chatComponent;
        }
        String unformatted = chatComponent.getUnformattedText();
        if (unformatted == null || !purefps$stripLeadingTimestamp(unformatted).equals(unformatted)) {
            return chatComponent;
        }
        LocalTime t = LocalTime.now();
        String prefix = String.format(Locale.ROOT, "\u00a78[%02d:%02d] \u00a7r", t.getHour(), t.getMinute());
        return new ChatComponentText(prefix).appendSibling(chatComponent);
    }

    @Inject(method = "printChatMessageWithOptionalDeletion", at = @At("HEAD"), cancellable = true)
    private void purefps$handleIncomingChatModules(IChatComponent chatComponent, int chatLineId, CallbackInfo ci) {
        if (!PureFPSConfig.enabled || chatComponent == null) {
            return;
        }
        String rawUnformatted = chatComponent.getUnformattedText();
        if (rawUnformatted == null) {
            return;
        }
        String unformatted = purefps$stripLeadingTimestamp(rawUnformatted);
        String low = unformatted.toLowerCase(Locale.ROOT);

        // Messages d'accueil compacts (hyp_guild_motd_clean) : fusionne les lignes vides / séparateurs consécutifs
        if (MashFlags.hypGuildMotdCleanEnabled) {
            boolean isBlank = unformatted.trim().isEmpty();
            boolean isDivider = !isBlank && purefps$isMotdDividerLine(unformatted);
            if (isBlank || isDivider) {
                if (this.purefps$lastLineWasBlankOrDivider
                        && (!isBlank || MashModules.bool("hyp_guild_motd_clean", "trim_blank", true))) {
                    ci.cancel();
                    return;
                }
                this.purefps$lastLineWasBlankOrDivider = true;
            } else {
                this.purefps$lastLineWasBlankOrDivider = false;
            }
        } else {
            this.purefps$lastLineWasBlankOrDivider = false;
        }

        // Filtre connexions lobby (hyp_compact_join_leave) avec conservation amis/groupe/guilde (keep_friends)
        if (MashModules.isOn("hyp_compact_join_leave")) {
            boolean keepSocial = MashFlags.compactJoinKeepFriends && (
                    low.startsWith("friend >")
                    || low.startsWith("friends >")
                    || low.startsWith("ami >")
                    || low.startsWith("party >")
                    || low.startsWith("groupe >")
                    || low.startsWith("guild >")
                    || low.startsWith("[friend]")
                    || low.startsWith("[party]")
                    || low.startsWith("[guild]")
            );
            if (!keepSocial && (low.contains(" joined the lobby!") || low.contains(" a rejoint le lobby !")
                    || (low.startsWith(">>> ") && low.endsWith("!"))
                    || (low.startsWith("[+] ") && low.length() < 36))) {
                ci.cancel();
                return;
            }
        }

        // Anti-flood GG en fin de manche (hyp_gg_filter)
        if (MashFlags.hypGgFilterEnabled && purefps$isShortGgPlayerMessage(low)) {
            long now = System.currentTimeMillis();
            long windowMs = Math.max(1000L, Math.round(MashModules.num("hyp_gg_filter", "window_s", 4.0F) * 1000.0F));
            if (this.purefps$lastGgClusterMs > 0L && now >= this.purefps$lastGgClusterMs
                    && (now - this.purefps$lastGgClusterMs) <= windowMs) {
                ci.cancel();
                return;
            }
            this.purefps$lastGgClusterMs = now;
        }

        // AutoGG (hyp_autogg) — uniquement sur Hypixel (*.hypixel.net) et sur bannière système authentique, avec délai respecté
        if (MashModules.isOn("hyp_autogg") && purefps$isSystemGameOverBanner(unformatted)) {
            Minecraft mc = Minecraft.getMinecraft();
            net.minecraft.client.multiplayer.ServerData serverData = mc != null ? mc.getCurrentServerData() : null;
            if (mc != null && mc.thePlayer != null && serverData != null
                    && dev.purefps.client.ClientEventBridge.isHypixelServerAddress(serverData.serverIP)) {
                long now = System.currentTimeMillis();
                if (now - this.purefps$lastAutoGgMs > 8000L || now < this.purefps$lastAutoGgMs) {
                    this.purefps$lastAutoGgMs = now;
                    int phraseIdx = MashModules.modeIdx("hyp_autogg", "phrase", 0);
                    String gg = phraseIdx == 1 ? "gf" : (phraseIdx == 2 ? "Good Game" : "gg");
                    float delaySec = MashModules.num("hyp_autogg", "delay_s", 1.2F);
                    dev.purefps.client.ClientEventBridge.scheduleAutoGg(gg, delaySec, now);
                }
            }
        }
    }

    @Inject(method = "setChatLine", at = @At("HEAD"), cancellable = true)
    private void purefps$filterSetChatLineByChannelTab(
            IChatComponent chatComponent,
            int chatLineId,
            int updateCounter,
            boolean displayOnly,
            CallbackInfo ci
    ) {
        if (chatComponent == null) {
            ci.cancel();
            return;
        }
        String unformatted = chatComponent.getUnformattedText();
        if (!displayOnly) {
            HypixelChatTabsHelper.recordIncomingMessage(unformatted);
        }
        if (!HypixelChatTabsHelper.shouldDisplayChatLine(unformatted)) {
            if (!displayOnly && this.chatLines != null) {
                if (chatLineId != 0) {
                    this.deleteChatLine(chatLineId);
                }
                this.chatLines.add(0, new ChatLine(updateCounter, chatComponent, chatLineId));
                while (this.chatLines.size() > 100) {
                    this.chatLines.remove(this.chatLines.size() - 1);
                }
            }
            ci.cancel();
        }
    }
}
