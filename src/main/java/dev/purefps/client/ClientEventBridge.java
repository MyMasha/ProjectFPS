package dev.purefps.client;

import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.SeamlessLaunchTransition;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.gui.GuiPureMainMenu;
import dev.purefps.module.MashFlags;
import dev.purefps.module.MashHudRenderer;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiButton;
import net.minecraft.client.gui.GuiDisconnected;
import net.minecraft.client.gui.GuiMainMenu;
import net.minecraft.client.gui.GuiMultiplayer;
import net.minecraft.client.multiplayer.GuiConnecting;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.client.event.GuiOpenEvent;
import net.minecraftforge.client.event.GuiScreenEvent;
import net.minecraftforge.client.event.MouseEvent;
import net.minecraftforge.client.event.RenderGameOverlayEvent;
import net.minecraftforge.event.entity.player.AttackEntityEvent;
import net.minecraftforge.event.world.WorldEvent;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.InputEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;
import net.minecraftforge.fml.common.network.FMLNetworkEvent;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.Display;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pont d'événements client MashClient :
 * - Right Shift : ouvre le Studio MashClient (modules + HUD translucide magnétique intégré)
 * - Zéro délai clavier : filtre les répétitions parasites, resynchronise ZQSD/Saut/Sprint dès la sortie de GUI
 *   et interroge Freelook / Snaplook à chaque frame de rendu (240+ Hz)
 * - Molette Zoom : capture uniquement la molette si l'option "Zoomer avec la molette" est activée
 * - ToggleSprint & ToggleSneak sécurisés (désactive le sneak dès qu'un inventaire s'ouvre)
 * - Freelook 360° & Snaplook purement locaux (caméra uniquement, 0 paquet serveur altéré). Freelook est
 *   bloqué sur Hypixel, dont le règlement l'interdit)
 * - File d'attente différée AutoGG (respecte le délai configuré et se limite aux serveurs *.hypixel.net)
 * - Reconnexion rapide en 1 clic sur l'écran GuiDisconnected + mémorisation du dernier serveur
 * - Réinitialisation complète des états transitoires à la déconnexion / déchargement de monde
 */
public final class ClientEventBridge {

    /** Touche d'ouverture du menu, modifiable dans Options > Contrôles (Maj droite par défaut). */
    public static final KeyBinding MENU_KEY = new KeyBinding("Menu MashClient", Keyboard.KEY_RSHIFT, "MashClient");

    private static final int RECONNECT_BTN_ID = 9450;

    private static final String HYPIXEL_ROOT_DOMAIN = "hypixel.net";
    private static final String HYPIXEL_SUBDOMAIN_SUFFIX = ".hypixel.net";
    private static final int MAX_DNS_HOST_LENGTH = 253;
    private static final int MAX_DNS_LABEL_LENGTH = 63;

    private static final float MIN_AUTOGG_DELAY_S = 0.5F;
    private static final float DEFAULT_AUTOGG_DELAY_S = 1.2F;
    private static final float MAX_AUTOGG_DELAY_S = 3.0F;
    private static final int MAX_AUTOGG_PHRASE_LEN = 64;

    private static final Object AUTO_GG_LOCK = new Object();
    private static String pendingAutoGgMessage = null;
    private static long pendingAutoGgSendAtMs = 0L;

    private final AtomicBoolean pendingDisconnectReset = new AtomicBoolean(false);
    private final ToggleHold sprintHold = new ToggleHold();
    private final ToggleHold sneakHold = new ToggleHold();
    private int savedThirdPersonBeforeFreelook = 0;
    private int savedThirdPersonBeforeSnaplook = 0;
    private int saveDebounceTicks = 0;
    private boolean freelookBlockNoticeShown = false;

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

        if (mc != null && mc.gameSettings != null) {
            if (MashFlags.freelookActive) {
                mc.gameSettings.thirdPersonView = savedThirdPersonBeforeFreelook;
            } else if (MashFlags.snaplookActive) {
                mc.gameSettings.thirdPersonView = savedThirdPersonBeforeSnaplook;
            }
        }
        MashFlags.freelookActive = false;
        MashFlags.snaplookActive = false;
        MashFlags.freelookYaw = 0.0F;
        MashFlags.freelookPitch = 0.0F;
        savedThirdPersonBeforeFreelook = 0;
        savedThirdPersonBeforeSnaplook = 0;

        MashFlags.sneakerActive = false;
        sprintHold.reset();
        sneakHold.reset();

        CpsTracker.reset();
        LowLatencyAudioConfigurator.resetLimiterState();
        MashAudioEngine.stopAmbient();
        MashHudRenderer.clearWorldRefs();
        saveDebounceTicks = 0;

        if (isDisconnect) {
            freelookBlockNoticeShown = false;
            MashModules.saveAsyncIfDirty();
            PureFPSConfig.saveIfDirty();
        }
    }

    @SubscribeEvent
    public void onClientDisconnect(FMLNetworkEvent.ClientDisconnectionFromServerEvent event) {
        // Exécuté sur le thread Netty IO : nettoyer immédiatement les états thread-safe,
        // puis exécuter la restauration complète (Zoom/KeyBindings/OpenAL) sur le thread client.
        clearPendingAutoGg();
        CpsTracker.reset();
        LowLatencyAudioConfigurator.resetLimiterState();
        MashFlags.sneakerActive = false;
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
            MashModules.saveAsyncIfDirty();
            PureFPSConfig.saveIfDirty();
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
    public void onAttackEntity(AttackEntityEvent event) {
        if (event != null && event.entityPlayer != null && event.target != null) {
            MashHudRenderer.onAttackEntity(event.entityPlayer, event.target);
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
        if (key == MENU_KEY.getKeyCode() && mc.currentScreen == null) {
            MashAudioEngine.playMenuOpen();
            mc.displayGuiScreen(new GuiMashClientMenu(null));
            return;
        }
        if (mc.currentScreen == null && PureFPSConfig.enabled && mc.gameSettings != null) {
            handleIngameBindPress(mc, key);
        }
    }

    private static void handleIngameBindPress(Minecraft mc, int code) {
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

        int sprintCode = gs.keyBindSprint.getKeyCode();
        if (sprintCode != 0) {
            boolean holdSprint = (PureFPSConfig.enabled && MashFlags.toggleSprintEnabled && PureFPSConfig.sprintToggledActive)
                    || isKeybindPhysicallyDown(sprintCode);
            KeyBinding.setKeyBindState(sprintCode, holdSprint);
        }

        int sneakCode = gs.keyBindSneak.getKeyCode();
        if (sneakCode != 0) {
            boolean holdSneak = (PureFPSConfig.enabled && MashFlags.toggleSneakEnabled && MashFlags.sneakerActive)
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

    private static boolean isOnHypixel(Minecraft mc) {
        ServerData server = mc.getCurrentServerData();
        return server != null && isHypixelServerAddress(server.serverIP);
    }

    private void updateCameraPerspectiveKeys(Minecraft mc) {
        boolean inGame = PureFPSConfig.enabled
                && mc.thePlayer != null
                && mc.currentScreen == null
                && Display.isCreated()
                && Display.isActive();

        // 1. Freelook 360° (caméra locale uniquement, réactivité 0 ms sur la frame de rendu)
        boolean wantFreelook = inGame
                && MashFlags.freelookEnabled
                && isKeybindPhysicallyDown(MashFlags.freelookKeyCode);
        if (wantFreelook && !MashFlags.freelookActive && isOnHypixel(mc)) {
            wantFreelook = false;
            if (!freelookBlockNoticeShown) {
                freelookBlockNoticeShown = true;
                mc.thePlayer.addChatMessage(new ChatComponentText("\u00a7b[MashClient]\u00a7r "
                        + (PureFPSConfig.isEnglish()
                        ? "Freelook is disabled on Hypixel: the server bans for it."
                        : "Freelook est désactivé sur Hypixel : le serveur le sanctionne.")));
            }
        }

        if (wantFreelook && !MashFlags.freelookActive) {
            if (MashFlags.snaplookActive) {
                mc.gameSettings.thirdPersonView = savedThirdPersonBeforeSnaplook;
                MashFlags.snaplookActive = false;
            }
            savedThirdPersonBeforeFreelook = mc.gameSettings.thirdPersonView;
            mc.gameSettings.thirdPersonView = 1;
            MashFlags.freelookYaw = mc.thePlayer.rotationYaw;
            MashFlags.freelookPitch = mc.thePlayer.rotationPitch;
            MashFlags.freelookActive = true;
        } else if (!wantFreelook && MashFlags.freelookActive) {
            mc.gameSettings.thirdPersonView = savedThirdPersonBeforeFreelook;
            MashFlags.freelookActive = false;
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
            mc.gameSettings.thirdPersonView = savedThirdPersonBeforeSnaplook;
            MashFlags.snaplookActive = false;
        }
    }

    @SubscribeEvent
    public void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase != TickEvent.Phase.START) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.gameSettings == null) {
            return;
        }

        if (pendingDisconnectReset.compareAndSet(true, false)) {
            resetTransientSessionState(mc, true);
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
                PureFPSConfig.recordJoinedServer(sd.serverName, sd.serverIP);
            }
        }

        if (++saveDebounceTicks >= 100) {
            saveDebounceTicks = 0;
            MashModules.saveAsyncIfDirty();
            PureFPSConfig.saveIfDirty();
            MashModules.reloadIfChangedOnDisk();
        }

        // 1. Freelook & Snaplook
        updateCameraPerspectiveKeys(mc);

        // 2. Toggle Sprint & Toggle Sneak (100% safe : se coupe dès qu'un écran s'ouvre)
        boolean activeInWorld = PureFPSConfig.enabled && mc.thePlayer != null && mc.currentScreen == null;
        int sprintKey = mc.gameSettings.keyBindSprint.getKeyCode();
        sprintHold.update(sprintKey, activeInWorld && MashFlags.toggleSprintEnabled && PureFPSConfig.sprintToggledActive && sprintKey != 0);

        int sneakKey = mc.gameSettings.keyBindSneak.getKeyCode();
        boolean notFlying = mc.thePlayer != null && (mc.thePlayer.capabilities == null || !mc.thePlayer.capabilities.isFlying);
        sneakHold.update(sneakKey, activeInWorld && MashFlags.toggleSneakEnabled && MashFlags.sneakerActive && sneakKey != 0 && notFlying);
    }
}
