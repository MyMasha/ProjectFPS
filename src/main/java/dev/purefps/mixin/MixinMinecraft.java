package dev.purefps.mixin;

import dev.purefps.core.FrameCost;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BlackHoleEmergenceRenderer;
import dev.purefps.core.BorderlessWindowHelper;
import dev.purefps.core.GpuFramePacer;
import dev.purefps.core.LiveFrameProfiler;
import dev.purefps.core.MenuCursorRenderer;
import dev.purefps.core.MenuUnloadManager;
import dev.purefps.core.SeamlessLaunchTransition;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.multiplayer.WorldClient;
import net.minecraft.client.renderer.EntityRenderer;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.client.settings.KeyBinding;
import net.minecraft.client.stream.IStream;
import net.minecraft.util.Session;
import org.apache.logging.log4j.Logger;
import org.lwjgl.LWJGLException;
import org.lwjgl.opengl.Display;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Optimisations critiques de la boucle principale Minecraft 1.8.9 (MashClient 1.0.0) :
 * 1. Supprime les 2 appels bloquants GL11.glGetError() par frame dans checkGLError.
 * 2. Régule la file GPU sans spin (1-frame-in-flight GLSync) et maintient la composition DWM fenêtrée (+1 px)
 *    pour éliminer tout freeze des streams Discord, captures Win+Shift+S et pointeurs Windows personnalisés.
 * 3. Préserve le curseur matériel natif de Windows par défaut (ou un pointeur personnalisé optionnel).
 */
@Mixin(Minecraft.class)
public abstract class MixinMinecraft {

    @Shadow
    @Final
    private static Logger logger;

    @Shadow
    @Final
    @Mutable
    private Session session;

    @Shadow
    public WorldClient theWorld;

    @Shadow
    public GuiScreen currentScreen;

    @Shadow
    public GameSettings gameSettings;

    @Shadow
    private IStream stream;

    @Shadow
    private boolean fullscreen;

    @Shadow
    public boolean skipRenderWorld;

    @Shadow
    public abstract void toggleFullscreen();

    @Unique
    private boolean purefps$wasDisplayActive = false;

    @Unique
    private boolean purefps$displayCreatedCached = false;

    @Unique
    private long purefps$lastDisplayPollNs = 0L;

    @Unique
    private int purefps$schedTasksRan = 0;

    @Unique
    private long purefps$schedTasksDeadlineNs = 0L;

    @Unique
    private long purefps$profTickStart = 0L;

    @Unique
    private boolean purefps$gpuPacerWasActive = false;

    @Unique
    private long purefps$tickCostStart = 0L;

    /**
     * Élimine le point de synchronisation bloquant glGetError() appelé 2 fois par frame ("Pre render" / "Post render")
     * lorsque {@code disableGlErrorChecks} est actif.
     */
    @Inject(method = "checkGLError", at = @At("HEAD"), cancellable = true)
    private void purefps$skipGlErrorCheck(String message, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.disableGlErrorChecks) {
            ci.cancel();
        }
    }

    /**
     * @author MashClient
     * @reason Émergence 240 FPS -> menu 120 FPS + limiteur hors focus (60 FPS visible sur 2e écran / 30 FPS réduit)
     *         pour ne jamais saturer le GPU pendant l'utilisation de Discord ou d'autres applications
     */
    @Overwrite
    public int getLimitFramerate() {
        if (LiveFrameProfiler.UNCAPPED && this.theWorld != null && this.currentScreen == null) {
            return 260;
        }
        if (PureFPSConfig.enabled && PureFPSConfig.unfocusedFpsLimiter) {
            if (BorderlessWindowHelper.isCachedDisplayCreated() && !BorderlessWindowHelper.isCachedDisplayActive()) {
                int baseUnfocused = Math.max(1, PureFPSConfig.unfocusedFpsLimit);
                if (!Display.isVisible()) {
                    return baseUnfocused;
                }
                if (BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS)) {
                    if (this.theWorld == null || this.currentScreen != null) {
                        return Math.max(30, baseUnfocused);
                    }
                    return Math.max(60, baseUnfocused);
                }
            }
        }
        if (this.theWorld == null && this.currentScreen != null) {
            if (!PureFPSConfig.enabled) {
                return 30;
            }
            return BlackHoleEmergenceRenderer.isBootEmergenceComplete() ? 120 : 240;
        }
        return this.gameSettings != null ? this.gameSettings.limitFramerate : 60;
    }

    /**
     * @author MashClient
     * @reason Garantit zéro appel Display.sync() lorsque le plafond FPS est réglé sur Illimité (>= 255)
     */
    @Overwrite
    public boolean isFramerateLimitBelowMax() {
        return this.getLimitFramerate() < 255;
    }

    @Inject(method = "startGame", at = @At("HEAD"))
    private void purefps$onStartGameHead(CallbackInfo ci) {
        Minecraft mc = (Minecraft) (Object) this;
        dev.purefps.core.ClientHangWatchdog.start(mc.mcDataDir);
        dev.purefps.core.ClientHangWatchdog.markPhase("startGame:head", false);
        PureFPSConfig.init(mc.mcDataDir);
        this.session = dev.purefps.core.EphemeralSessionBridge.resolveSession(this.session);
        dev.purefps.core.VulkanBackendHelper.preloadZinkIfConfigured();
        SeamlessLaunchTransition.onStartGameHead(mc);
    }

    @Inject(method = "setInitialDisplayMode", at = @At("HEAD"), cancellable = true)
    private void purefps$prepareSeamlessDisplay(CallbackInfo ci) {
        dev.purefps.core.ClientHangWatchdog.markPhase("createDisplay:setInitialDisplayMode", false);
        Minecraft mc = (Minecraft) (Object) this;
        if (PureFPSConfig.isBorderlessMode()) {
            if (SeamlessLaunchTransition.applyBorderlessDisplayMode(mc)) {
                this.fullscreen = false;
                if (this.gameSettings != null) {
                    this.gameSettings.fullScreen = false;
                }
                ci.cancel();
            }
        } else if (PureFPSConfig.isExclusiveFullscreenMode()) {
            this.fullscreen = true;
            if (this.gameSettings != null) {
                this.gameSettings.fullScreen = true;
            }
        } else {
            this.fullscreen = false;
            if (this.gameSettings != null) {
                this.gameSettings.fullScreen = false;
            }
        }
    }

    @Redirect(
            method = "createDisplay",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/Display;setResizable(Z)V", remap = false)
    )
    private void purefps$configureSeamlessBorderless(boolean resizable) throws LWJGLException {
        if (PureFPSConfig.isBorderlessMode()) {
            BorderlessWindowHelper.applyPreCreateBorderlessLocation();
        } else if (PureFPSConfig.isExclusiveFullscreenMode()) {
            System.setProperty("org.lwjgl.opengl.Window.undecorated", "false");
            Display.setResizable(false);
        } else {
            System.setProperty("org.lwjgl.opengl.Window.undecorated", "false");
            Display.setResizable(true);
        }
    }

    @Inject(method = "createDisplay", at = @At("RETURN"))
    private void purefps$onDisplayCreated(CallbackInfo ci) {
        boolean created = Display.isCreated();
        boolean active = created && Display.isActive();
        this.purefps$displayCreatedCached = created;
        this.purefps$wasDisplayActive = active;
        this.purefps$lastDisplayPollNs = System.nanoTime();
        BorderlessWindowHelper.updateCachedDisplayState(created, active);
        dev.purefps.core.RenderHelperCache.reset();
        dev.purefps.core.AdaptivePerformanceTuner.onDisplayCreated();
        dev.purefps.core.ChunkRegionManager.initCapabilitiesEarly();
        SeamlessLaunchTransition.onDisplayCreated((Minecraft) (Object) this);
        dev.purefps.core.ClientHangWatchdog.markPhase("createDisplay:done", true);
    }

    @Inject(method = "drawSplashScreen", at = @At("HEAD"), cancellable = true)
    private void purefps$renderBlackHoleEmergenceFallback(TextureManager textureManagerInstance, CallbackInfo ci) {
        dev.purefps.core.ClientHangWatchdog.markPhase("startGame:splashScreen", true);
        if (PureFPSConfig.enabled || SeamlessLaunchTransition.isActive()) {
            BlackHoleEmergenceRenderer.renderPureBlackBootFrame((Minecraft) (Object) this);
            ci.cancel();
        }
    }

    @Redirect(
            method = "startGame",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;toggleFullscreen()V")
    )
    private void purefps$skipExclusiveModeSwitchOnSeamlessStart(Minecraft mc) {
        if (PureFPSConfig.isExclusiveFullscreenMode()) {
            this.toggleFullscreen();
        }
    }

    @Inject(method = "toggleFullscreen", at = @At("HEAD"), cancellable = true)
    private void purefps$toggleBorderlessFullscreenOnF11(CallbackInfo ci) {
        SeamlessLaunchTransition.onUserToggleFullscreen();
        if (PureFPSConfig.isExclusiveFullscreenMode()) {
            return;
        }
        String nextMode = PureFPSConfig.isBorderlessMode() ? "windowed" : "borderless";
        BorderlessWindowHelper.applyDisplayModeLive((Minecraft) (Object) this, nextMode);
        this.fullscreen = false;
        if (this.gameSettings != null) {
            this.gameSettings.fullScreen = false;
        }
        PureFPSConfig.save();
        dev.purefps.module.MashModules.syncFromPureConfig();
        dev.purefps.module.MashModules.saveNow();
        ci.cancel();
    }

    @Inject(method = "startGame", at = @At("RETURN"))
    private void purefps$syncStartupSettings(CallbackInfo ci) {
        dev.purefps.core.ClientHangWatchdog.markPhase("startGame:return", true);
        if (SeamlessLaunchTransition.isActive()) {
            BlackHoleEmergenceRenderer.renderPureBlackBootFrame((Minecraft) (Object) this);
        }
        PureFPSConfig.syncStartupGameSettingsIfNeeded();
        if (Display.isCreated()) {
            Display.setTitle(dev.purefps.core.VulkanBackendHelper.getWindowTitle(dev.purefps.PureFPSMod.VERSION));
        }
        dev.purefps.core.VulkanBackendHelper.logGraphicsSetup();
        BorderlessWindowHelper.ensureMenuCursorVisible();
        dev.purefps.core.ClientHangWatchdog.markStartupComplete();
    }

    @Inject(method = "updateDisplay", at = @At("HEAD"))
    private void purefps$renderHardwareIndependentMenuCursor(CallbackInfo ci) {
        MenuCursorRenderer.onBeforeSwapBuffers((Minecraft) (Object) this);
    }

    @Redirect(
            method = "updateDisplay",
            at = @At(value = "INVOKE", target = "Lorg/lwjgl/opengl/Display;update()V", remap = false)
    )
    private void purefps$profSwapBuffers() {
        if (!LiveFrameProfiler.ENABLED) {
            FrameCost.beforeSwap();
            long costStart = FrameCost.start();
            Display.update();
            FrameCost.end(FrameCost.SWAP, costStart);
            FrameCost.afterSwap((Minecraft) (Object) this);
            return;
        }
        long t0 = System.nanoTime();
        try {
            Display.update();
        } finally {
            LiveFrameProfiler.addSwapBuffersNs(System.nanoTime() - t0);
        }
    }

    @Inject(method = "runTick", at = @At("HEAD"))
    private void purefps$profRunTickHead(CallbackInfo ci) {
        this.purefps$tickCostStart = FrameCost.start();
        if (LiveFrameProfiler.ENABLED) {
            this.purefps$profTickStart = System.nanoTime();
        }
    }

    @Inject(method = "runTick", at = @At("RETURN"))
    private void purefps$profRunTickReturn(CallbackInfo ci) {
        FrameCost.end(FrameCost.TICK, this.purefps$tickCostStart);
        if (LiveFrameProfiler.ENABLED) {
            long start = this.purefps$profTickStart;
            if (start != 0L) {
                this.purefps$profTickStart = 0L;
                LiveFrameProfiler.addRunTickNs(System.nanoTime() - start);
            }
        }
    }

    @Redirect(
            method = "runTick",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/settings/KeyBinding;isPressed()Z")
    )
    private boolean purefps$blockPerspectiveToggleDuringFreelook(KeyBinding keyBinding) {
        boolean pressed = keyBinding.isPressed();
        if (pressed
                && this.gameSettings != null
                && keyBinding == this.gameSettings.keyBindTogglePerspective
                && PureFPSConfig.enabled
                && (dev.purefps.module.MashFlags.freelookActive || dev.purefps.module.MashFlags.snaplookActive)) {
            return false;
        }
        return pressed;
    }

    @Inject(method = "displayGuiScreen", at = @At("RETURN"))
    private void purefps$ensureCursorOnGuiOpen(GuiScreen guiScreenIn, CallbackInfo ci) {
        this.purefps$lastDisplayPollNs = 0L;
        if (this.currentScreen != null) {
            BorderlessWindowHelper.ensureMenuCursorVisible();
        }
    }

    @Inject(method = "setIngameFocus", at = @At("RETURN"))
    private void purefps$resyncKeysAndMouseOnIngameFocus(CallbackInfo ci) {
        this.purefps$lastDisplayPollNs = 0L;
        org.lwjgl.input.Keyboard.enableRepeatEvents(false);
        if (PureFPSConfig.enabled) {
            if (dev.purefps.module.MashFlags.cursorLockFix && org.lwjgl.input.Mouse.isCreated()) {
                org.lwjgl.input.Mouse.getDX();
                org.lwjgl.input.Mouse.getDY();
            }
            if (dev.purefps.module.MashFlags.autoSprintResume) {
                dev.purefps.client.ClientEventBridge.resyncMovementKeys(this.gameSettings);
            }
        }
    }

    @Inject(method = "setIngameNotInFocus", at = @At("RETURN"))
    private void purefps$ensureCursorOnUngrab(CallbackInfo ci) {
        this.purefps$lastDisplayPollNs = 0L;
        BorderlessWindowHelper.ensureMenuCursorVisible();
    }

    @Inject(method = "runGameLoop", at = @At("HEAD"))
    private void purefps$restoreCursorOnFocusRegain(CallbackInfo ci) {
        if (LiveFrameProfiler.ENABLED) {
            LiveFrameProfiler.onFrameStart();
        }
        this.purefps$schedTasksRan = 0;
        this.purefps$schedTasksDeadlineNs = 0L;
        dev.purefps.core.ClientHangWatchdog.heartbeat();
        dev.purefps.core.ChunkRegionManager.onFrameStart();

        // Réduit les acquisitions synchronized (GlobalLock.lock) de LWJGL Display.isCreated()/isActive()
        // de ~3 000/s à <= 125/s (8 ms max sur Alt-Tab, 0 ms sur ouverture/fermeture GUI ou focus).
        boolean created = this.purefps$displayCreatedCached;
        if (!created) {
            created = Display.isCreated();
            this.purefps$displayCreatedCached = created;
        }
        if (created) {
            long nowNs = System.nanoTime();
            long lastPoll = this.purefps$lastDisplayPollNs;
            if (lastPoll == 0L || (nowNs - lastPoll) >= 8_000_000L || nowNs < lastPoll) {
                this.purefps$lastDisplayPollNs = nowNs;
                boolean activeNow = Display.isActive();
                BorderlessWindowHelper.updateCachedDisplayState(true, activeNow);
                if (activeNow && !this.purefps$wasDisplayActive && this.currentScreen != null) {
                    BorderlessWindowHelper.ensureMenuCursorVisible();
                }
                this.purefps$wasDisplayActive = activeNow;
            }
        } else {
            BorderlessWindowHelper.updateCachedDisplayState(false, false);
            this.purefps$wasDisplayActive = false;
        }
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(value = "INVOKE", target = "Ljava/util/Queue;isEmpty()Z")
    )
    private boolean purefps$budgetedScheduledTasksIsEmpty(java.util.Queue<?> queue) {
        if (queue == null || queue.isEmpty()) {
            return true;
        }
        if (PureFPSConfig.enabled && this.theWorld != null) {
            if (this.purefps$schedTasksRan == 0) {
                this.purefps$schedTasksDeadlineNs = System.nanoTime() + 4_000_000L;
            } else if (System.nanoTime() >= this.purefps$schedTasksDeadlineNs) {
                return true;
            }
            this.purefps$schedTasksRan++;
        }
        return false;
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/GlStateManager;clear(I)V", ordinal = 0)
    )
    private void purefps$skipRedundantPreWorldClear(int mask) {
        if (!PureFPSConfig.enabled || this.theWorld == null || this.skipRenderWorld) {
            net.minecraft.client.renderer.GlStateManager.clear(mask);
        }
    }

    @Inject(method = "shutdownMinecraftApplet", at = @At("HEAD"))
    private void purefps$flushDirtyConfigOnShutdown(CallbackInfo ci) {
        if (LiveFrameProfiler.ENABLED) {
            LiveFrameProfiler.flushOnce();
        }
        dev.purefps.core.ClientHangWatchdog.shutdown();
        this.purefps$displayCreatedCached = false;
        if (Display.isCreated()) {
            try { GpuFramePacer.release(); } catch (Throwable ignored) {}
            try { dev.purefps.core.HudCache.cleanup(); } catch (Throwable ignored) {}
            try { BlackHoleEmergenceRenderer.cleanup(); } catch (Throwable ignored) {}
            try { MenuCursorRenderer.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.FboBlitHelper.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.client.ui.NanoUiRenderer.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.FastNametagRenderer.deleteBgResources(); } catch (Throwable ignored) {}
            try { dev.purefps.core.FastFontBatcher.deleteGlResources(); } catch (Throwable ignored) {}
            try { dev.purefps.client.ui.SmoothFontRenderer.disposeAll(); } catch (Throwable ignored) {}
            try { dev.purefps.core.EntityModelBatcher.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.EntityShadowBatcher.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.TileEntityBatcher.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.FastItemModelCache.clear(); } catch (Throwable ignored) {}
            try { dev.purefps.core.ImmediateVboUploader.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.ChunkRegionManager.clearAll(); } catch (Throwable ignored) {}
            try { dev.purefps.core.TerrainShaderProgram.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.QuadIndexBuffer.cleanup(); } catch (Throwable ignored) {}
            try { dev.purefps.core.StaticSkullVbo.cleanup(); } catch (Throwable ignored) {}
        }
        try { dev.purefps.core.SkyColorCache.invalidate(); } catch (Throwable ignored) {}
        try { dev.purefps.core.RenderHelperCache.reset(); } catch (Throwable ignored) {}
        try { dev.purefps.client.audio.MashAudioEngine.shutdown(); } catch (Throwable ignored) {}
        try { dev.purefps.client.MusicHudBridge.shutdown(); } catch (Throwable ignored) {}
        try { dev.purefps.client.ClientEventBridge.restoreTransientCameraPerspectives((Minecraft) (Object) this); } catch (Throwable ignored) {}
        try { dev.purefps.client.ZoomController.reset((Minecraft) (Object) this); } catch (Throwable ignored) {}
        PureFPSConfig.save();
        dev.purefps.module.MashModules.saveNow();
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(value = "INVOKE", target = "Ljava/lang/Thread;yield()V")
    )
    private void purefps$skipRenderThreadYield() {
        // Supprime 100 % des appels noyau SwitchToThread() lorsque PureFPS est actif (évite les pertes 0.1-1 ms sous Windows)
        if (!PureFPSConfig.enabled) {
            Thread.yield();
        }
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/client/renderer/EntityRenderer;renderStreamIndicator(F)V"
            )
    )
    private void purefps$skipDeadTwitchIndicator(EntityRenderer entityRenderer, float partialTicks) {
        if (entityRenderer != null && (!PureFPSConfig.enabled || (this.stream != null && this.stream.isBroadcasting()))) {
            entityRenderer.renderStreamIndicator(partialTicks);
        }
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/stream/IStream;func_152935_j()V")
    )
    private void purefps$skipTwitchUpdate(IStream twitchStream) {
        if (twitchStream != null && (!PureFPSConfig.enabled || twitchStream.isBroadcasting())) {
            twitchStream.func_152935_j();
        }
    }

    @Redirect(
            method = "runGameLoop",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/client/stream/IStream;func_152922_k()V")
    )
    private void purefps$skipTwitchSubmit(IStream twitchStream) {
        if (twitchStream != null && (!PureFPSConfig.enabled || twitchStream.isBroadcasting())) {
            twitchStream.func_152922_k();
        }
    }

    @Redirect(
            method = "loadWorld(Lnet/minecraft/client/multiplayer/WorldClient;Ljava/lang/String;)V",
            at = @At(value = "INVOKE", target = "Ljava/lang/System;gc()V")
    )
    private void purefps$preventLoadWorldGC() {
        if (!PureFPSConfig.enabled || !PureFPSConfig.disableWorldLoadGC) {
            System.gc();
        }
    }

    @Redirect(
            method = "launchIntegratedServer",
            at = @At(value = "INVOKE", target = "Ljava/lang/System;gc()V")
    )
    private void purefps$preventIntegratedServerGC() {
        if (!PureFPSConfig.enabled || !PureFPSConfig.disableWorldLoadGC) {
            System.gc();
        }
    }

    @Inject(
            method = "loadWorld(Lnet/minecraft/client/multiplayer/WorldClient;Ljava/lang/String;)V",
            at = @At("HEAD")
    )
    private void purefps$clearCachesOnWorldChange(WorldClient worldClientIn, String loadingMessage, CallbackInfo ci) {
        dev.purefps.client.ClientEventBridge.restoreTransientCameraPerspectives((Minecraft) (Object) this);
        dev.purefps.client.ZoomController.reset((Minecraft) (Object) this);
        if (worldClientIn != null) {
            dev.purefps.client.audio.MashAudioEngine.updateMenuAmbientLoop(false);
        }
        dev.purefps.core.GlStateCache.invalidateAll();
        MenuUnloadManager.onWorldChangeOrUnload();
        dev.purefps.module.MashModules.saveAsyncIfDirty();
    }

    @Inject(method = "runGameLoop", at = @At("RETURN"))
    private void purefps$endFrameTelemetry(CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.gpuFramePacer) {
            this.purefps$gpuPacerWasActive = true;
            GpuFramePacer.onFramePresented();
        } else if (this.purefps$gpuPacerWasActive) {
            this.purefps$gpuPacerWasActive = false;
            GpuFramePacer.release();
        }
        PureFPSConfig.endFrameStats();
        if (LiveFrameProfiler.ENABLED) {
            LiveFrameProfiler.onFrameEnd((Minecraft) (Object) this);
        }
    }
}
