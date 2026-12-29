package dev.purefps.client;

import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BorderlessWindowHelper;
import dev.purefps.core.FastItemFrameRenderer;
import dev.purefps.core.FastSkullCache;
import dev.purefps.core.SeamlessLaunchTransition;
import dev.purefps.core.SkyColorCache;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.gui.GuiPureMainMenu;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashHudRenderer;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.entity.EntityPlayerSP;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.EnumParticleTypes;
import net.minecraft.util.MathHelper;
import net.minecraft.util.MovingObjectPosition;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.MouseEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.event.entity.player.AttackEntityEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pont d'événements client MashClient :
 * - Right Shift : ouvre le Studio MashClient (modules + HUD translucide magnétique intégré)
 * - Zéro délai clavier : filtre les répétitions parasites, resynchronise ZQSD/Saut/Sprint dès la sortie de GUI
 *   et interroge Freelook (Hold/Toggle + AltGr AZERTY + tolérance focus Win32) / Snaplook à chaque frame (240+ Hz)
 * - Molette Zoom : capture uniquement la molette si l'option "Zoomer avec la molette" est activée
 * - ToggleSprint (respecte fly_keep) & ToggleSneak sécurisés (désactive le sneak dès qu'un inventaire s'ouvre)
 * - Freelook 360° & Snaplook purement locaux (caméra uniquement, 0 paquet serveur altéré)
 * - Particules de coup multipliées (pvp_particles_mult), bordures de chunks F3+G (wld_chunk_borders),
 *   trim mémoire prudent (wld_memory_cleaner, cooldown >= 30s) et mesure réelle de cadence client (TPS)
 * - File d'attente différée AutoGG (respecte le délai configuré et se limite aux serveurs *.hypixel.net)
 * - Reconnexion rapide en 1 clic sur l'écran GuiDisconnected + mémorisation du dernier serveur
 * - Réinitialisation complète des états transitoires à la déconnexion / changement de monde
 */
public final class ClientEventBridge {

    private static final int RECONNECT_BTN_ID = 9450;

    private static final String HYPIXEL_ROOT_DOMAIN = "hypixel.net";
    private static final String HYPIXEL_SUBDOMAIN_SUFFIX = ".hypixel.net";
    private static final int MAX_DNS_HOST_LENGTH = 253;
    private static final int MAX_DNS_LABEL_LENGTH = 63;

    private static final float MIN_AUTOGG_DELAY_S = 0.5F;
    private static final float DEFAULT_AUTOGG_DELAY_S = 1.2F;
    private static final float MAX_AUTOGG_DELAY_S = 3.0F;
    private static final int MAX_AUTOGG_PHRASE_LEN = 64;

    // Tolérance focus 250 ms contre les micro-pertes Win32 WM_SYSKEYDOWN/SC_KEYMENU sur Alt gauche
    private static final long FREELOOK_FOCUS_DEBOUNCE_NS = 250_000_000L;
    private static final long MEMORY_CLEANER_COOLDOWN_NS = 30_000_000_000L;
    private static final long ONE_SECOND_NS = 1_000_000_000L;
    private static final int CLIENT_TICK_RING_SIZE = 64;
    private static final int CLIENT_TICK_RING_MASK = CLIENT_TICK_RING_SIZE - 1;

    private static final Object AUTO_GG_LOCK = new Object();
    private static String pendingAutoGgMessage = null;
    private static long pendingAutoGgSendAtMs = 0L;

    // État partagé de caméra transitoire (Freelook Hold/Toggle & Snaplook)
    private static volatile boolean freelookToggledOn = false;
    private static volatile int savedThirdPersonBeforeSnaplook = -1;

    // Mesure monotone réelle de cadence client (fenêtre glissante 1s pour hud_packet_rate)
    private static final long[] CLIENT_TICK_RING_NS = new long[CLIENT_TICK_RING_SIZE];
    private static int clientTickRingHead = 0;
    private static int clientTickRingCount = 0;
    private static volatile float measuredClientTps = 20.0F;
    private static volatile int clientTicksLastSecond = 20;

    private final AtomicBoolean pendingDisconnectReset = new AtomicBoolean(false);
    private final ToggleHold sprintHold = new ToggleHold();
    private final ToggleHold sneakHold = new ToggleHold();
    private int saveDebounceTicks = 0;
    private int memoryCheckTicks = 0;
    private long lastMemoryCleanNs = 0L;

    private static final class ToggleHold {
        private boolean heldByToggle = false;
        private int lastHeldKey = 0;

        void update(int keyCode, boolean shouldHold) {
            if (heldByToggle && lastHeldKey != 0 && lastHeldKey != keyCode) {
                KeyBinding.setKeyBindState(lastHeldKey, isKeybindPhysicallyDown(lastHeldKey));
                lastHeldKey = 0;
                heldByToggle = false;
            }
            if (shouldHold) {
                KeyBinding.setKeyBindState(keyCode, true);
                heldByToggle = true;
                lastHeldKey = keyCode;
            } else if (heldByToggle) {
                if (lastHeldKey != 0) {
                    KeyBinding.setKeyBindState(lastHeldKey, isKeybindPhysicallyDown(lastHeldKey));
                }
                heldByToggle = false;
                lastHeldKey = 0;
            }
        }

        void reset() {
            if (heldByToggle && lastHeldKey != 0) {
                try {
                    KeyBinding.setKeyBindState(lastHeldKey, false);
                } catch (Exception | LinkageError ignored) {
                }
            }
            heldByToggle = false;
            lastHeldKey = 0;
        }
    }

    /**
     * Retourne la cadence réelle mesurée des ticks client (0.0 .. 20.0 TPS) sur la dernière seconde monotone.
     */
    public static float getMeasuredClientTps() {
        long nowNs = System.nanoTime();
        if (clientTickRingCount <= 0) {
            return 0.0F;
        }
        long latestNs = CLIENT_TICK_RING_NS[(clientTickRingHead - 1) & CLIENT_TICK_RING_MASK];
        if (nowNs - latestNs > ONE_SECOND_NS) {
            measuredClientTps = 0.0F;
            clientTicksLastSecond = 0;
            return 0.0F;
        }
        return measuredClientTps;
    }

    /**
     * Retourne le nombre exact de ticks client enregistrés au cours de la dernière seconde monotone.
     */
    public static int getClientTicksLastSecond() {
        getMeasuredClientTps();
        return clientTicksLastSecond;
    }

    private static void recordClientTickSample(long nowNs) {
        CLIENT_TICK_RING_NS[clientTickRingHead] = nowNs;
        clientTickRingHead = (clientTickRingHead + 1) & CLIENT_TICK_RING_MASK;
        if (clientTickRingCount < CLIENT_TICK_RING_SIZE) {
            clientTickRingCount++;
        }

        long cutoffNs = nowNs - ONE_SECOND_NS;
        int countInWindow = 0;
        long oldestInWindow = nowNs;
        for (int i = 0; i < clientTickRingCount; i++) {
            int idx = (clientTickRingHead - 1 - i) & CLIENT_TICK_RING_MASK;
            long ts = CLIENT_TICK_RING_NS[idx];
            if (ts >= cutoffNs && ts <= nowNs) {
                countInWindow++;
                if (ts < oldestInWindow) {
                    oldestInWindow = ts;
                }
            } else {
                break;
            }
        }
        clientTicksLastSecond = countInWindow;
        if (countInWindow >= 2) {
            long spanNs = nowNs - oldestInWindow;
            if (spanNs >= 50_000_000L) {
                float rawTps = (float) (((double) (countInWindow - 1) * 1.0e9D) / (double) spanNs);
                measuredClientTps = MathHelper.clamp_float(rawTps, 0.0F, 20.0F);
                return;
            }
        }
        measuredClientTps = MathHelper.clamp_float((float) countInWindow, 0.0F, 20.0F);
    }

    /**
     * Restaure {@code mc.gameSettings.thirdPersonView} AVANT d'effacer {@code MashFlags.freelookActive},
     * afin de ne jamais bloquer le joueur en F5 à la déconnexion ou au changement de monde/serveur.
     */
    public static void restoreFreelookState(Minecraft mc) {
        freelookToggledOn = false;
        boolean wasActive = MashFlags.freelookActive;
        int saved = MashFlags.freelookSavedThirdPerson;
        if (wasActive && mc != null && mc.gameSettings != null && saved >= 0 && saved <= 2) {
            mc.gameSettings.thirdPersonView = saved;
        }
        MashFlags.freelookActive = false;
        MashFlags.freelookSavedThirdPerson = -1;
        MashFlags.freelookYaw = 0.0F;
        MashFlags.freelookPitch = 0.0F;
        MashFlags.prevFreelookYaw = 0.0F;
        MashFlags.prevFreelookPitch = 0.0F;
    }

    /**
     * Restaure {@code mc.gameSettings.thirdPersonView} AVANT d'effacer {@code MashFlags.snaplookActive}.
     */
    public static void restoreSnaplookState(Minecraft mc) {
        boolean wasActive = MashFlags.snaplookActive;
        int saved = savedThirdPersonBeforeSnaplook;
        if (wasActive && mc != null && mc.gameSettings != null && saved >= 0 && saved <= 2) {
            mc.gameSettings.thirdPersonView = saved;
        }
        MashFlags.snaplookActive = false;
        savedThirdPersonBeforeSnaplook = -1;
    }

    /**
     * Helper partagé appelé par {@code MixinMinecraft.loadWorld}, {@code shutdownMinecraftApplet},
     * {@code onWorldUnload}, {@code onClientDisconnect} et {@code onGuiOpen}.
     */
    public static void restoreTransientCameraPerspectives(Minecraft mc) {
        restoreFreelookState(mc);
        restoreSnaplookState(mc);
    }

    /**
     * Vérifie strictement que l'adresse serveur correspond à un hôte Hypixel officiel
     * ({@code hypixel.net} ou {@code <label>(.<label>)*.hypixel.net}), avec port optionnel valide
     * ({@code :1}..{@code :65535}) et point final DNS optionnel unique.
     * Rejette tout caractère de contrôle, userinfo ({@code @}), chemin ({@code /}), doubles points ({@code ..})
     * ou label DNS invalide selon RFC 1123.
     */
    public static boolean isHypixelServerAddress(String rawServerIp) {
        if (rawServerIp == null || rawServerIp.isEmpty()) {
            return false;
        }
        int rawLen = rawServerIp.length();
        for (int i = 0; i < rawLen; i++) {
            char c = rawServerIp.charAt(i);
            if (c < 0x20 || c >= 0x7F) {
                return false;
            }
        }

        int start = 0;
        int end = rawLen;
        while (start < end && rawServerIp.charAt(start) == ' ') {
            start++;
        }
        while (end > start && rawServerIp.charAt(end - 1) == ' ') {
            end--;
        }
        if (start >= end) {
            return false;
        }

        int colon = -1;
        for (int i = start; i < end; i++) {
            char c = rawServerIp.charAt(i);
            if (c == ' ') {
                return false;
            }
            if (c == ':') {
                if (colon >= 0) {
                    return false;
                }
                colon = i;
            }
        }

        int hostEnd = end;
        if (colon >= 0) {
            int portStart = colon + 1;
            int portLen = end - portStart;
            if (portLen <= 0 || portLen > 5 || rawServerIp.charAt(portStart) == '0') {
                return false;
            }
            int port = 0;
            for (int i = portStart; i < end; i++) {
                char c = rawServerIp.charAt(i);
                if (c < '0' || c > '9') {
                    return false;
                }
                port = port * 10 + (c - '0');
            }
            if (port < 1 || port > 65535) {
                return false;
            }
            hostEnd = colon;
        }

        // Point final DNS FQDN optionnel unique (ex: "MC.HYPIXEL.NET.")
        if (hostEnd > start && rawServerIp.charAt(hostEnd - 1) == '.') {
            hostEnd--;
        }

        int hostLen = hostEnd - start;
        if (hostLen < HYPIXEL_ROOT_DOMAIN.length() || hostLen > MAX_DNS_HOST_LENGTH) {
            return false;
        }

        String host = rawServerIp.substring(start, hostEnd).toLowerCase(Locale.ROOT);
        if (host.charAt(0) == '.' || host.charAt(hostLen - 1) == '.') {
            return false;
        }
        if (!HYPIXEL_ROOT_DOMAIN.equals(host) && !host.endsWith(HYPIXEL_SUBDOMAIN_SUFFIX)) {
            return false;
        }

        int labelLen = 0;
        char prevChar = 0;
        for (int i = 0; i < hostLen; i++) {
            char c = host.charAt(i);
            if (c == '.') {
                if (labelLen == 0 || labelLen > MAX_DNS_LABEL_LENGTH || prevChar == '-') {
                    return false;
                }
                labelLen = 0;
            } else if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '-') {
                if (labelLen == 0 && c == '-') {
                    return false;
                }
                labelLen++;
                if (labelLen > MAX_DNS_LABEL_LENGTH) {
                    return false;
                }
            } else {
                return false;
            }
            prevChar = c;
        }
        return labelLen > 0 && labelLen <= MAX_DNS_LABEL_LENGTH && prevChar != '-';
    }

    /**
     * Planifie l'envoi différé d'un message AutoGG après le délai configuré (`delay_s` en secondes),
     * avec garde stricte contre {@code NaN}, {@code ±Infinity}, valeurs négatives/démesurées et overflow.
     */
    public static void scheduleAutoGg(String phrase, float delaySeconds, long nowMs) {
        if (phrase == null) {
            return;
        }
        StringBuilder clean = new StringBuilder(Math.min(phrase.length(), MAX_AUTOGG_PHRASE_LEN));
        for (int i = 0; i < phrase.length() && clean.length() < MAX_AUTOGG_PHRASE_LEN; i++) {
            char c = phrase.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                clean.append(c);
            }
        }
        String trimmed = clean.toString().trim();
        if (trimmed.isEmpty()) {
            return;
        }

        float clampedDelay;
        if (Float.isNaN(delaySeconds)) {
            clampedDelay = DEFAULT_AUTOGG_DELAY_S;
        } else if (delaySeconds == Float.POSITIVE_INFINITY || delaySeconds > MAX_AUTOGG_DELAY_S) {
            clampedDelay = MAX_AUTOGG_DELAY_S;
        } else if (delaySeconds == Float.NEGATIVE_INFINITY || delaySeconds < MIN_AUTOGG_DELAY_S) {
            clampedDelay = MIN_AUTOGG_DELAY_S;
        } else {
            clampedDelay = delaySeconds;
        }

        long delayMs = (long) (clampedDelay * 1000.0F);
        long sendAtMs = (nowMs > Long.MAX_VALUE - delayMs) ? Long.MAX_VALUE : (nowMs + delayMs);
        synchronized (AUTO_GG_LOCK) {
            pendingAutoGgMessage = "/ac " + trimmed;
            pendingAutoGgSendAtMs = sendAtMs;
        }
    }

    public static void clearPendingAutoGg() {
        synchronized (AUTO_GG_LOCK) {
            pendingAutoGgMessage = null;
            pendingAutoGgSendAtMs = 0L;
        }
    }

    private static String pollDueAutoGg(long nowMs) {
        synchronized (AUTO_GG_LOCK) {
            String msg = pendingAutoGgMessage;
            if (msg != null && nowMs >= pendingAutoGgSendAtMs) {
                pendingAutoGgMessage = null;
                pendingAutoGgSendAtMs = 0L;
                return msg;
            }
            return null;
        }
    }

    public static String pollDueAutoGgForTest(long nowMs) {
        return pollDueAutoGg(nowMs);
    }

    private static String resolveLastServerDisplayName() {
        String name = PureFPSConfig.lastServerName;
        if (name != null && !name.isEmpty()) {
            return name;
        }
        String ip = PureFPSConfig.lastServerIp;
        return ip != null ? ip : "";
    }

    private void resetTransientSessionState(Minecraft mc, boolean isDisconnect) {
        pendingDisconnectReset.set(false);
        clearPendingAutoGg();
        ZoomController.reset(mc);
        restoreTransientCameraPerspectives(mc);

        MashFlags.sneakerActive = false;
        sprintHold.reset();
        sneakHold.reset();

        CpsTracker.reset();
        LowLatencyAudioConfigurator.resetLimiterState();
        MashAudioEngine.stopAmbient();
        MashHudRenderer.clearWorldRefs();
        saveDebounceTicks = 0;

        if (isDisconnect) {
            MashModules.saveAsyncIfDirty();
        }
    }

    @SubscribeEvent
    public void onClientDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        // Exécuté sur le thread Netty IO : nettoyer immédiatement les états thread-safe,
        // puis exécuter la restauration complète (Zoom/Freelook/KeyBindings/OpenAL) sur le thread client.
        clearPendingAutoGg();
        CpsTracker.reset();
        LowLatencyAudioConfigurator.resetLimiterState();
        MashFlags.sneakerActive = false;
        freelookToggledOn = false;
        pendingDisconnectReset.set(true);

        try {
            final Minecraft mc = Minecraft.getMinecraft();
            if (mc != null) {
                mc.addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        resetTransientSessionState(mc, true);
                    }
                });
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    @SubscribeEvent
    public void onWorldUnload(WorldEvent.Unload event) {
        if (event == null || (event.world != null && !event.world.isRemote)) {
            return;
        }
        Minecraft mc = null;
        try {
            mc = Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
        }
        resetTransientSessionState(mc, false);
    }

    @SubscribeEvent
    public void onGuiOpen(GuiOpenEvent event) {
        if (event.gui != null) {
            MashFlags.sneakerActive = false;
            try {
                Minecraft mc = Minecraft.getMinecraft();
                restoreTransientCameraPerspectives(mc);
                if (ZoomController.isZooming()) {
                    ZoomController.reset(mc);
                }
            } catch (Exception | LinkageError ignored) {
            }
            MashModules.saveAsyncIfDirty();
        }
        if (event.gui != null && event.gui.getClass() == GuiMainMenu.class
                && PureFPSConfig.enabled && PureFPSConfig.customMainMenu
                && !GuiPureMainMenu.consumeBypassFlag()) {
            event.gui = new GuiPureMainMenu();
        }
    }

    @SubscribeEvent
    public void onGuiInitPost(GuiScreenEvent.InitGuiEvent.Post event) {
        if (!PureFPSConfig.enabled || !(event.gui instanceof GuiDisconnected) || !MashModules.isOn("wld_server_reconnect")) {
            return;
        }
        String lastIp = PureFPSConfig.lastServerIp;
        if (lastIp == null || lastIp.trim().isEmpty() || event.buttonList == null) {
            return;
        }
        int baseY = event.gui.height / 2 + 24;
        for (Object obj : event.buttonList) {
            if (obj instanceof GuiButton && ((GuiButton) obj).id == 0) {
                baseY = Math.min(event.gui.height - 26, ((GuiButton) obj).yPosition + 24);
                break;
            }
        }
        String labelName = resolveLastServerDisplayName();
        if (labelName.length() > 24) {
            labelName = labelName.substring(0, 22) + "..";
        }
        //noinspection unchecked
        event.buttonList.add(new GuiButton(
                RECONNECT_BTN_ID,
                event.gui.width / 2 - 100,
                baseY,
                200,
                20,
                "\u00a7e" + (PureFPSConfig.isEnglish() ? "Reconnect" : "Reconnecter") + " \u00a77(" + labelName + ")"
        ));
    }

    @SubscribeEvent
    public void onGuiActionPre(GuiScreenEvent.ActionPerformedEvent.Pre event) {
        if (!PureFPSConfig.enabled || !(event.gui instanceof GuiDisconnected) || event.button == null) {
            return;
        }
        String lastIp = PureFPSConfig.lastServerIp;
        if (event.button.id == RECONNECT_BTN_ID && lastIp != null && !lastIp.isEmpty()) {
            event.setCanceled(true);
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null) {
                ServerData data = new ServerData(resolveLastServerDisplayName(), lastIp, false);
                mc.displayGuiScreen(new GuiConnecting(new GuiMultiplayer(new GuiMainMenu()), mc, data));
            }
        }
    }

    @SubscribeEvent
    public void onGuiDrawPost(GuiScreenEvent.DrawScreenEvent.Post event) {
        if (event.gui instanceof GuiDisconnected) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.fontRendererObj != null && mc.getSession() != null) {
                String token = mc.getSession().getToken();
                if (token == null || token.trim().isEmpty() || "0".equals(token.trim())) {
                    String hint = PureFPSConfig.isEnglish()
                            ? "\u00a76[MashClient] \u00a77Offline mode active — switch to \u00a7bMicrosoft\u00a77 mode in MashClient Launcher for premium servers."
                            : "\u00a76[MashClient] \u00a77Mode Offline actif — passez en mode \u00a7bMicrosoft\u00a77 dans le Launcher MashClient pour les serveurs premium.";
                    event.gui.drawCenteredString(mc.fontRendererObj, hint, event.gui.width / 2, event.gui.height - 14, 0xFFFFFF);
                }
            }
        }
        SeamlessLaunchTransition.renderEmergenceCurtainIfNeeded(event.gui);
    }

    @SubscribeEvent
    public void onRenderOverlayPost(RenderGameOverlayEvent.Post event) {
        if (event.type == RenderGameOverlayEvent.ElementType.ALL) {
            MashHudRenderer.renderOverlay(Minecraft.getMinecraft(), event.resolution, false, null, false);
        }
    }

    @SubscribeEvent
    public void onRenderWorldLast(RenderWorldLastEvent event) {
        if (!PureFPSConfig.enabled || !MashFlags.chunkBordersEnabled || event == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.thePlayer == null || mc.theWorld == null) {
            return;
        }
        Entity view = mc.getRenderViewEntity();
        if (view == null) {
            view = mc.thePlayer;
        }
        renderChunkBorders(mc.thePlayer, view, event.partialTicks);
    }

    private static void renderChunkBorders(EntityPlayerSP player, Entity view, float partialTicks) {
        double camX = view.lastTickPosX + (view.posX - view.lastTickPosX) * (double) partialTicks;
        double camY = view.lastTickPosY + (view.posY - view.lastTickPosY) * (double) partialTicks;
        double camZ = view.lastTickPosZ + (view.posZ - view.lastTickPosZ) * (double) partialTicks;

        int chunkBaseX = (MathHelper.floor_double(player.posX) >> 4) << 4;
        int chunkBaseZ = (MathHelper.floor_double(player.posZ) >> 4) << 4;
        int playerSecY = Math.max(0, Math.min(240, (MathHelper.floor_double(player.posY) >> 4) << 4));

        int argb = MashModules.col("wld_chunk_borders", "grid_col", System.currentTimeMillis(), 0xAA38BDF8);
        int ga = (argb >>> 24) & 0xFF;
        if (ga < 48) {
            ga = 170;
        }
        int gr = (argb >>> 16) & 0xFF;
        int gg = (argb >>> 8) & 0xFF;
        int gb = argb & 0xFF;

        GlStateManager.pushMatrix();
        GlStateManager.disableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.enableBlend();
        GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
        GlStateManager.depthMask(false);
        try {
            Tessellator tess = Tessellator.getInstance();
            WorldRenderer wr = tess.getWorldRenderer();

            // 1. Piliers verticaux des 4 coins du chunk courant (accentués) + coins voisins 3x3
            GL11.glLineWidth(2.0F);
            wr.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
            for (int dx = -16; dx <= 32; dx += 16) {
                for (int dz = -16; dz <= 32; dz += 16) {
                    boolean isCurrentCorner = (dx == 0 || dx == 16) && (dz == 0 || dz == 16);
                    int r = isCurrentCorner ? 255 : 220;
                    int g = isCurrentCorner ? 84 : 72;
                    int b = isCurrentCorner ? 84 : 72;
                    int a = isCurrentCorner ? 215 : 110;
                    double wx = (double) (chunkBaseX + dx) - camX;
                    double wz = (double) (chunkBaseZ + dz) - camZ;
                    wr.pos(wx, 0.0D - camY, wz).color(r, g, b, a).endVertex();
                    wr.pos(wx, 256.0D - camY, wz).color(r, g, b, a).endVertex();
                }
            }
            tess.draw();

            // 2. Grille fine du périmètre du chunk courant (pas de 2 blocs vertical + tranches Y=16 et locales)
            GL11.glLineWidth(1.0F);
            wr.begin(GL11.GL_LINES, DefaultVertexFormats.POSITION_COLOR);
            double x0 = (double) chunkBaseX - camX;
            double x1 = (double) (chunkBaseX + 16) - camX;
            double z0 = (double) chunkBaseZ - camZ;
            double z1 = (double) (chunkBaseZ + 16) - camZ;

            for (int i = 2; i < 16; i += 2) {
                double vx = (double) (chunkBaseX + i) - camX;
                double vz = (double) (chunkBaseZ + i) - camZ;
                wr.pos(vx, 0.0D - camY, z0).color(gr, gg, gb, ga).endVertex();
                wr.pos(vx, 256.0D - camY, z0).color(gr, gg, gb, ga).endVertex();
                wr.pos(vx, 0.0D - camY, z1).color(gr, gg, gb, ga).endVertex();
                wr.pos(vx, 256.0D - camY, z1).color(gr, gg, gb, ga).endVertex();

                wr.pos(x0, 0.0D - camY, vz).color(gr, gg, gb, ga).endVertex();
                wr.pos(x0, 256.0D - camY, vz).color(gr, gg, gb, ga).endVertex();
                wr.pos(x1, 0.0D - camY, vz).color(gr, gg, gb, ga).endVertex();
                wr.pos(x1, 256.0D - camY, vz).color(gr, gg, gb, ga).endVertex();
            }

            // Anneaux horizontaux tous les 16 blocs (jaune) + anneaux fins tous les 2 blocs dans la section du joueur
            for (int y = 0; y <= 256; y += 2) {
                boolean isSectionBoundary = (y & 15) == 0;
                boolean inPlayerSection = (y >= playerSecY && y <= playerSecY + 16);
                if (!isSectionBoundary && !inPlayerSection) {
                    continue;
                }
                int r = isSectionBoundary ? 250 : gr;
                int g = isSectionBoundary ? 215 : gg;
                int b = isSectionBoundary ? 85 : gb;
                int a = isSectionBoundary ? 195 : ga;
                double wy = (double) y - camY;
                wr.pos(x0, wy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, wy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, wy, z0).color(r, g, b, a).endVertex();
                wr.pos(x1, wy, z1).color(r, g, b, a).endVertex();
                wr.pos(x1, wy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, wy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, wy, z1).color(r, g, b, a).endVertex();
                wr.pos(x0, wy, z0).color(r, g, b, a).endVertex();
            }
            tess.draw();
        } finally {
            GL11.glLineWidth(1.0F);
            GlStateManager.depthMask(true);
            GlStateManager.disableBlend();
            GlStateManager.enableLighting();
            GlStateManager.enableTexture2D();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    @SubscribeEvent
    public void onAttackEntity(AttackEntityEvent event) {
        if (event == null || event.entityPlayer == null || event.target == null) {
            return;
        }
        MashHudRenderer.onAttackEntity(event.entityPlayer, event.target);

        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null
                || event.entityPlayer != mc.thePlayer
                || !PureFPSConfig.enabled
                || !MashFlags.particlesMultEnabled
                || mc.effectRenderer == null
                || event.target instanceof EntityArmorStand) {
            return;
        }
        spawnExtraHitParticles(mc, event.entityPlayer, event.target);
    }

    private static void spawnExtraHitParticles(Minecraft mc, EntityPlayer player, Entity target) {
        if (target instanceof EntityLivingBase && ((EntityLivingBase) target).hurtResistantTime > 10) {
            return;
        }
        if (player.getDistanceSqToEntity(target) > 36.0D) {
            return;
        }
        int mult = Math.max(1, Math.min(4, MashFlags.particlesMultFactor));
        boolean isCrit = player.fallDistance > 0.0F
                && !player.onGround
                && !player.isOnLadder()
                && !player.isInWater()
                && !player.isPotionActive(Potion.blindness)
                && player.ridingEntity == null
                && target instanceof EntityLivingBase;

        float enchantBonus = 0.0F;
        if (target instanceof EntityLivingBase && player.getHeldItem() != null) {
            enchantBonus = EnchantmentHelper.getModifierForCreature(
                    player.getHeldItem(),
                    ((EntityLivingBase) target).getCreatureAttribute()
            );
        }
        boolean hasSharp = enchantBonus > 0.0F;
        boolean alwaysSharp = MashModules.bool("pvp_particles_mult", "always_sharp", false);

        if (isCrit && mult > 1) {
            for (int i = 1; i < mult; i++) {
                mc.effectRenderer.emitParticleAtEntity(target, EnumParticleTypes.CRIT);
            }
        }
        if (hasSharp && mult > 1) {
            for (int i = 1; i < mult; i++) {
                mc.effectRenderer.emitParticleAtEntity(target, EnumParticleTypes.CRIT_MAGIC);
            }
        } else if (!hasSharp && alwaysSharp) {
            for (int i = 0; i < mult; i++) {
                mc.effectRenderer.emitParticleAtEntity(target, EnumParticleTypes.CRIT_MAGIC);
            }
        }
    }

    @SubscribeEvent
    public void onMouseInput(MouseEvent event) {
        if (event.buttonstate && event.button >= 0) {
            if (event.button == 0) {
                CpsTracker.recordLeftClick();
            } else if (event.button == 1) {
                CpsTracker.recordRightClick();
            }
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.currentScreen == null && PureFPSConfig.enabled && mc.gameSettings != null) {
                handleIngameBindPress(mc, -100 + event.button);
            }
        }
        if (event.dwheel != 0 && ZoomController.shouldCaptureMouseWheel()) {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.currentScreen == null) {
                ZoomController.onMouseScroll(event.dwheel);
                event.setCanceled(true);
            }
        }
    }

    @SubscribeEvent
    public void onKeyInput(InputEvent.KeyInputEvent event) {
        if (!Keyboard.getEventKeyState() || Keyboard.isRepeatEvent()) {
            return;
        }
        int key = Keyboard.getEventKey();
        if (key <= 0) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null) {
            return;
        }
        if (key == Keyboard.KEY_RSHIFT && mc.currentScreen == null) {
            MashAudioEngine.playMenuOpen();
            mc.displayGuiScreen(new GuiMashClientMenu(null));
            return;
        }
        if (mc.currentScreen == null && PureFPSConfig.enabled && mc.gameSettings != null) {
            handleIngameBindPress(mc, key);
        }
    }

    private static boolean isFreelookKeyMatch(int eventCode, int bindCode) {
        if (bindCode == 0 || eventCode == 0) {
            return false;
        }
        return eventCode == bindCode || (bindCode == Keyboard.KEY_LMENU && eventCode == Keyboard.KEY_RMENU);
    }

    private static boolean isFreelookKeyPhysicallyDown(int bindCode) {
        if (isKeybindPhysicallyDown(bindCode)) {
            return true;
        }
        // Support clavier AZERTY : AltGr émet LCONTROL + RMENU(184) au lieu de LMENU(56)
        return bindCode == Keyboard.KEY_LMENU && isKeybindPhysicallyDown(Keyboard.KEY_RMENU);
    }

    private static void handleIngameBindPress(Minecraft mc, int code) {
        if (MashFlags.freelookEnabled
                && MashFlags.freelookToggleMode
                && mc.inGameHasFocus
                && isFreelookKeyMatch(code, MashFlags.freelookKeyCode)) {
            freelookToggledOn = !freelookToggledOn;
        }
        int sprintCode = mc.gameSettings.keyBindSprint.getKeyCode();
        if (MashFlags.toggleSprintEnabled && sprintCode != 0 && code == sprintCode) {
            PureFPSConfig.sprintToggledActive = !PureFPSConfig.sprintToggledActive;
            PureFPSConfig.markDirty();
        }
        int sneakCode = mc.gameSettings.keyBindSneak.getKeyCode();
        if (MashFlags.toggleSneakEnabled && sneakCode != 0 && code == sneakCode) {
            MashFlags.sneakerActive = !MashFlags.sneakerActive;
        }
        if (MashModules.isOn("hud_stopwatch")) {
            int startKey = MashModules.key("hud_stopwatch", "toggle_key", Keyboard.KEY_P);
            int resetKey = MashModules.key("hud_stopwatch", "reset_key", Keyboard.KEY_O);
            if (startKey != 0 && code == startKey) {
                MashHudRenderer.toggleStopwatch();
            } else if (resetKey != 0 && code == resetKey) {
                MashHudRenderer.resetStopwatch();
            }
        }
    }

    public static boolean isKeybindPhysicallyDown(int code) {
        if (code == 0) return false;
        try {
            if (code <= -85) {
                int btn = code + 100;
                return btn >= 0 && btn < 16 && Mouse.isCreated() && btn < Mouse.getButtonCount() && Mouse.isButtonDown(btn);
            }
            return code > 0 && code < 256 && Keyboard.isCreated() && Keyboard.isKeyDown(code);
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    /**
     * Resynchronise immédiatement l'état réel des touches physiques (ZQSD, Saut, Sprint, Sneak)
     * après l'appel Vanilla {@code KeyBinding.unPressAllKeys()} lors de la fermeture d'un inventaire,
     * coffre, boutique BedWars, chat ou menu RSHIFT. Élimine 100 % du délai/blocage de touche en sortie de GUI.
     */
    public static void resyncMovementKeys(GameSettings gs) {
        if (gs == null || !Display.isCreated() || !Display.isActive()) {
            return;
        }
        syncSingleBinding(gs.keyBindForward);
        syncSingleBinding(gs.keyBindBack);
        syncSingleBinding(gs.keyBindLeft);
        syncSingleBinding(gs.keyBindRight);
        syncSingleBinding(gs.keyBindJump);

        Minecraft mc = null;
        try {
            mc = Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
        }
        boolean isFlying = mc != null
                && mc.thePlayer != null
                && mc.thePlayer.capabilities != null
                && mc.thePlayer.capabilities.isFlying;

        int sprintCode = gs.keyBindSprint.getKeyCode();
        if (sprintCode != 0) {
            boolean holdSprint = (PureFPSConfig.enabled
                    && MashFlags.toggleSprintEnabled
                    && PureFPSConfig.sprintToggledActive
                    && (!isFlying || MashFlags.toggleSprintFlyKeep))
                    || isKeybindPhysicallyDown(sprintCode);
            KeyBinding.setKeyBindState(sprintCode, holdSprint);
        }

        int sneakCode = gs.keyBindSneak.getKeyCode();
        if (sneakCode != 0) {
            boolean holdSneak = (PureFPSConfig.enabled
                    && MashFlags.toggleSneakEnabled
                    && MashFlags.sneakerActive
                    && !isFlying)
                    || isKeybindPhysicallyDown(sneakCode);
            KeyBinding.setKeyBindState(sneakCode, holdSneak);
        }
    }

    private static void syncSingleBinding(KeyBinding kb) {
        if (kb != null) {
            int code = kb.getKeyCode();
            if (code != 0) {
                KeyBinding.setKeyBindState(code, isKeybindPhysicallyDown(code));
            }
        }
    }

    @SubscribeEvent
    public void onRenderTick(TickEvent.RenderTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.gameSettings != null) {
            updateCameraPerspectiveKeys(mc);
        }
    }

    private void updateCameraPerspectiveKeys(Minecraft mc) {
        boolean windowFocused = BorderlessWindowHelper.isCachedDisplayCreated()
                && (BorderlessWindowHelper.isCachedDisplayActive()
                        || !BorderlessWindowHelper.isUnfocusedGraceElapsed(FREELOOK_FOCUS_DEBOUNCE_NS));
        boolean inGame = PureFPSConfig.enabled
                && mc.thePlayer != null
                && mc.currentScreen == null
                && mc.inGameHasFocus
                && windowFocused;

        if (!inGame || !MashFlags.freelookEnabled || !MashFlags.freelookToggleMode) {
            freelookToggledOn = false;
        }

        // 1. Freelook 360° (Hold ou Toggle, support AltGr AZERTY, réactivité 0 ms sur la frame de rendu)
        boolean wantFreelook = inGame
                && MashFlags.freelookEnabled
                && (MashFlags.freelookToggleMode
                        ? freelookToggledOn
                        : isFreelookKeyPhysicallyDown(MashFlags.freelookKeyCode));

        if (wantFreelook && !MashFlags.freelookActive) {
            if (MashFlags.snaplookActive) {
                restoreSnaplookState(mc);
            }
            MashFlags.freelookSavedThirdPerson = mc.gameSettings.thirdPersonView;
            mc.gameSettings.thirdPersonView = 1;
            MashFlags.freelookYaw = mc.thePlayer.rotationYaw;
            MashFlags.prevFreelookYaw = mc.thePlayer.prevRotationYaw;
            MashFlags.freelookPitch = mc.thePlayer.rotationPitch;
            MashFlags.prevFreelookPitch = mc.thePlayer.prevRotationPitch;
            MashFlags.freelookActive = true;
        } else if (!wantFreelook && MashFlags.freelookActive) {
            restoreFreelookState(mc);
        }

        // 2. Snaplook / Vue arrière instantanée (thirdPersonView = 2 tant que la touche est maintenue)
        boolean wantSnaplook = inGame
                && !MashFlags.freelookActive
                && MashFlags.snaplookEnabled
                && isKeybindPhysicallyDown(MashFlags.snaplookKeyCode);

        if (wantSnaplook && !MashFlags.snaplookActive) {
            savedThirdPersonBeforeSnaplook = mc.gameSettings.thirdPersonView;
            mc.gameSettings.thirdPersonView = 2;
            MashFlags.snaplookActive = true;
        } else if (!wantSnaplook && MashFlags.snaplookActive) {
            restoreSnaplookState(mc);
        }
    }

    private static void triggerClientVisualSwingIfMiningWhileUsing(Minecraft mc) {
        if (!PureFPSConfig.enabled
                || !MashFlags.oldAnimationsEnabled
                || mc.thePlayer == null
                || mc.currentScreen != null
                || !mc.inGameHasFocus
                || !mc.thePlayer.isUsingItem()
                || !mc.gameSettings.keyBindAttack.isKeyDown()) {
            return;
        }
        if (mc.objectMouseOver == null
                || mc.objectMouseOver.typeOfHit != MovingObjectPosition.MovingObjectType.BLOCK) {
            return;
        }
        EntityPlayerSP p = mc.thePlayer;
        int swingEnd = 6;
        PotionEffect haste = p.getActivePotionEffect(Potion.digSpeed);
        if (haste != null) {
            swingEnd = Math.max(1, 6 - (1 + haste.getAmplifier()));
        } else {
            PotionEffect fatigue = p.getActivePotionEffect(Potion.digSlowdown);
            if (fatigue != null) {
                swingEnd = 6 + (1 + fatigue.getAmplifier()) * 2;
            }
        }
        // Animation 100 % visuelle locale (aucun paquet C0APacketAnimation envoyé au serveur)
        if (!p.isSwingInProgress || p.swingProgressInt >= swingEnd / 2 || p.swingProgressInt < 0) {
            p.swingProgressInt = -1;
            p.isSwingInProgress = true;
        }
    }

    private void runMemoryCleanerCheck(Minecraft mc, long nowNs) {
        if (!PureFPSConfig.enabled || !MashFlags.memoryCleanerEnabled) {
            return;
        }
        if (this.lastMemoryCleanNs != 0L && (nowNs - this.lastMemoryCleanNs) < MEMORY_CLEANER_COOLDOWN_NS) {
            return;
        }
        Runtime rt = Runtime.getRuntime();
        long maxMem = rt.maxMemory();
        if (maxMem <= 0L || maxMem == Long.MAX_VALUE) {
            return;
        }
        long usedMem = Math.max(0L, rt.totalMemory() - rt.freeMemory());
        int usedPct = (int) ((usedMem * 100L) / maxMem);
        int threshold = Math.max(60, Math.min(96, MashFlags.memoryCleanerThresholdPct));
        if (usedPct < threshold) {
            return;
        }
        this.lastMemoryCleanNs = nowNs;
        if (MashModules.bool("wld_memory_cleaner", "clear_skulls", true)) {
            FastSkullCache.clear();
        }
        FastItemFrameRenderer.clearMapCache();
        SkyColorCache.invalidate();
        if (usedPct >= Math.min(95, threshold + 4) || mc.currentScreen != null) {
            System.gc();
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        long nowNs = System.nanoTime();
        recordClientTickSample(nowNs);

        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.gameSettings == null) {
            return;
        }

        if (pendingDisconnectReset.compareAndSet(true, false)) {
            resetTransientSessionState(mc, true);
        }

        if (MashFlags.freelookActive) {
            MashFlags.prevFreelookYaw = MashFlags.freelookYaw;
            MashFlags.prevFreelookPitch = MashFlags.freelookPitch;
        }

        MashHudRenderer.onClientTick(mc);

        // Envoi différé AutoGG après le délai configuré (delay_s), uniquement si toujours connecté sur Hypixel
        if (mc.thePlayer == null || mc.theWorld == null) {
            clearPendingAutoGg();
        } else {
            String queuedGg = pollDueAutoGg(System.currentTimeMillis());
            if (queuedGg != null) {
                ServerData curSd = mc.getCurrentServerData();
                if (curSd != null && isHypixelServerAddress(curSd.serverIP)) {
                    mc.thePlayer.sendChatMessage(queuedGg);
                }
            }
        }

        if (mc.theWorld != null && mc.getCurrentServerData() != null) {
            ServerData sd = mc.getCurrentServerData();
            if (sd.serverIP != null && !sd.serverIP.isEmpty()) {
                String prevIp = PureFPSConfig.lastServerIp;
                String prevName = PureFPSConfig.lastServerName;
                PureFPSConfig.recordJoinedServer(sd.serverName, sd.serverIP);
                if (!prevIp.equals(PureFPSConfig.lastServerIp) || !prevName.equals(PureFPSConfig.lastServerName)) {
                    MashModules.markDirty();
                }
            }
        }

        if (++saveDebounceTicks >= 100) {
            saveDebounceTicks = 0;
            MashModules.saveAsyncIfDirty();
        }

        if (++memoryCheckTicks >= 20) {
            memoryCheckTicks = 0;
            runMemoryCleanerCheck(mc, nowNs);
        }

        // 1. Freelook & Snaplook
        updateCameraPerspectiveKeys(mc);

        // 2. Old Animations 1.7 (swing visuel client pendant utilisation d'objet sur bloc)
        triggerClientVisualSwingIfMiningWhileUsing(mc);

        // 3. Toggle Sprint (respecte fly_keep) & Toggle Sneak (se coupe en vol et dès qu'un écran s'ouvre)
        boolean activeInWorld = PureFPSConfig.enabled && mc.thePlayer != null && mc.currentScreen == null;
        boolean isFlying = mc.thePlayer != null && mc.thePlayer.capabilities != null && mc.thePlayer.capabilities.isFlying;

        int sprintKey = mc.gameSettings.keyBindSprint.getKeyCode();
        boolean holdSprint = activeInWorld
                && MashFlags.toggleSprintEnabled
                && PureFPSConfig.sprintToggledActive
                && sprintKey != 0
                && (!isFlying || MashFlags.toggleSprintFlyKeep);
        sprintHold.update(sprintKey, holdSprint);

        int sneakKey = mc.gameSettings.keyBindSneak.getKeyCode();
        sneakHold.update(sneakKey, activeInWorld && MashFlags.toggleSneakEnabled && MashFlags.sneakerActive && sneakKey != 0 && !isFlying);
    }
}
