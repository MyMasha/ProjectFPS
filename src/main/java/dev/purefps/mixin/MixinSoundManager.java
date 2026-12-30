package dev.purefps.mixin;

import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.ISound;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.client.audio.SoundEventAccessorComposite;
import net.minecraft.client.audio.SoundHandler;
import net.minecraft.client.audio.SoundManager;
import net.minecraft.client.audio.SoundPoolEntry;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import paulscode.sound.SoundSystem;
import paulscode.sound.SoundSystemConfig;

import java.lang.reflect.Field;
import java.net.URL;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * Pipeline audio temps réel sécurisé pour Minecraft 1.8.9 :
 * 1. Configure OpenAL Soft (WASAPI mmdevapi stable 4x512, sélection de périphérique avant AL.create()).
 * 2. Sérialise et coalesce les chargements Sound Library Loader (zéro IllegalStateException OpenAL).
 * 3. Monte le plafond Paulscode de 28 à 64 canaux normaux (+ 8 streaming) et pré-décode les OGG critiques.
 * 4. Throttle setListener() au plafond dur 60 Hz (16 ms) en mouvement/rotation continu (bypass
 *    immédiat uniquement sur téléportation > 8.0 blocs, court-circuit immédiat immobile) pour
 *    éliminer les 1 500–3 000 locks/s sur THREAD_SYNC + CommandQueue en vol.
 * 5. Limite les rafales via horloge monotone (fonctionne en pause) et synchronise Master Volume partout.
 */
@Mixin(SoundManager.class)
public abstract class MixinSoundManager {

    @Unique
    private static final String[] PUREFPS_CORE_PREWARM_EVENTS = new String[]{
            "random.successful_hit",
            "random.orb",
            "game.player.hurt",
            "game.neutral.hurt",
            "mob.irongolem.hit",
            "random.bow",
            "random.bowhit",
            "random.explode",
            "fire.ignite",
            "random.pop",
            "random.click",
            "note.pling",
            "step.stone",
            "step.wood",
            "step.cloth",
            "step.grass",
            "dig.stone",
            "dig.wood",
            "dig.cloth"
    };

    @Unique
    private static final long PUREFPS_LISTENER_MIN_INTERVAL_NS = 16_000_000L; // Plafond dur 60 Hz (16 ms)
    @Unique
    private static final float PUREFPS_LISTENER_TELEPORT_POS_SQ = 8.0F * 8.0F; // Bypass immédiat uniquement sur téléportation > 8.0 blocs

    @Unique
    private static volatile Field purefps$sndSystemField;
    @Unique
    private static volatile boolean purefps$sndSystemFieldResolved = false;

    @Shadow
    @Final
    public SoundHandler sndHandler;

    @Shadow
    @Final
    private GameSettings options;

    @Shadow
    private boolean loaded;

    @Shadow
    private int playTime;

    @Shadow
    private static URL getURLForSoundResource(ResourceLocation location) {
        throw new AssertionError();
    }

    @Unique
    private boolean purefps$engineTuned = false;

    @Unique
    private final Deque<ResourceLocation> purefps$prewarmQueue = new ArrayDeque<>();

    @Unique
    private boolean purefps$hasLastListener = false;
    @Unique
    private float purefps$lastListX;
    @Unique
    private float purefps$lastListY;
    @Unique
    private float purefps$lastListZ;
    @Unique
    private float purefps$lastListYaw;
    @Unique
    private float purefps$lastListPitch;
    @Unique
    private long purefps$lastListenerUpdateNs = 0L;
    @Unique
    private float purefps$lastSyncedMasterVol = -1.0F;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void purefps$configureOpenALBeforeInit(SoundHandler handler, GameSettings settings, CallbackInfo ci) {
        Minecraft mc = Minecraft.getMinecraft();
        LowLatencyAudioConfigurator.applyBeforeOpenALInit(mc != null ? mc.mcDataDir : null);
        purefps$applyChannelLimits();
        LowLatencyAudioConfigurator.installDeviceAwareOpenALLibrary();
        purefps$syncMasterVolumeFrom(settings);
    }

    @Inject(method = "reloadSoundSystem", at = @At("HEAD"), cancellable = true)
    private void purefps$serializeReloadSoundSystemHead(CallbackInfo ci) {
        if (LowLatencyAudioConfigurator.tryDeferOverlappingReload((SoundManager) (Object) this)) {
            ci.cancel();
            return;
        }
        dev.purefps.core.FastResourcePackReload.setOpenAlLoaded(false);
        MashAudioEngine.setOpenALReloading(true);
    }

    @Inject(method = "loadSoundSystem", at = @At("HEAD"), cancellable = true)
    private void purefps$onLoadSoundSystemHead(CallbackInfo ci) {
        if (LowLatencyAudioConfigurator.isLoaderThreadRunning()) {
            ci.cancel();
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        LowLatencyAudioConfigurator.applyBeforeOpenALInit(mc != null ? mc.mcDataDir : null);
        purefps$applyChannelLimits();
        LowLatencyAudioConfigurator.installDeviceAwareOpenALLibrary();
        MashAudioEngine.setOpenALReloading(true);
        this.purefps$engineTuned = false;
        this.purefps$hasLastListener = false;
        this.purefps$lastListenerUpdateNs = 0L;
        this.purefps$lastSyncedMasterVol = -1.0F;
        this.purefps$prewarmQueue.clear();
    }

    @Redirect(
            method = "loadSoundSystem",
            at = @At(value = "INVOKE", target = "Ljava/lang/Thread;start()V", remap = false)
    )
    private void purefps$startSerializedLoaderThread(Thread loaderThread) {
        LowLatencyAudioConfigurator.startSerializedSoundLoader(
                (SoundManager) (Object) this,
                loaderThread,
                new Runnable() {
                    @Override
                    public void run() {
                        purefps$onSerializedLoaderFinished();
                    }
                }
        );
    }

    @Inject(method = "loadSoundSystem", at = @At("RETURN"))
    private void purefps$onLoadSoundSystemReturn(CallbackInfo ci) {
        if (!LowLatencyAudioConfigurator.isLoaderThreadRunning()) {
            LowLatencyAudioConfigurator.clearReloadInProgressIfIdle();
            if (this.loaded) {
                purefps$onSerializedLoaderFinished();
            }
        }
    }

    @Inject(method = "unloadSoundSystem", at = @At("HEAD"))
    private void purefps$onUnloadSoundSystemHead(CallbackInfo ci) {
        dev.purefps.core.FastResourcePackReload.setOpenAlLoaded(false);
        MashAudioEngine.setOpenALReloading(true);
        LowLatencyAudioConfigurator.awaitInFlightLoadBeforeUnload(2500L);
        MashAudioEngine.onOpenALUnloading();
        LowLatencyAudioConfigurator.resetLimiterState();
        this.purefps$engineTuned = false;
        this.purefps$hasLastListener = false;
        this.purefps$lastListenerUpdateNs = 0L;
        this.purefps$lastSyncedMasterVol = -1.0F;
        this.purefps$prewarmQueue.clear();
    }

    @Inject(method = "unloadSoundSystem", at = @At("RETURN"))
    private void purefps$onUnloadSoundSystemReturn(CallbackInfo ci) {
        if (!this.loaded && !LowLatencyAudioConfigurator.isLoaderThreadRunning()) {
            LowLatencyAudioConfigurator.destroyDanglingOpenALIfNotLoaded(false);
        }
    }

    @Inject(method = "setSoundCategoryVolume", at = @At("HEAD"))
    private void purefps$syncMasterCategoryVolumeHead(SoundCategory category, float volume, CallbackInfo ci) {
        if (category == SoundCategory.MASTER) {
            purefps$applyMasterVolumeValue(volume);
        }
    }

    @Inject(method = "setSoundCategoryVolume", at = @At("RETURN"))
    private void purefps$preserveUnfocusedMuteAfterMasterChange(SoundCategory category, float volume, CallbackInfo ci) {
        if (category == SoundCategory.MASTER && LowLatencyAudioConfigurator.isUnfocusedMuted()) {
            LowLatencyAudioConfigurator.reapplyUnfocusedGainIfNeeded();
        }
    }

    @Inject(method = "updateAllSounds", at = @At("HEAD"))
    private void purefps$onUpdateAllSoundsHead(CallbackInfo ci) {
        purefps$syncMasterVolume();
        LowLatencyAudioConfigurator.pumpPendingReloadIfReady(Minecraft.getMinecraft());
        LowLatencyAudioConfigurator.onSoundTick(this.playTime + 1);
        boolean ready = this.loaded && !LowLatencyAudioConfigurator.isReloadInProgress();
        dev.purefps.core.FastResourcePackReload.setOpenAlLoaded(ready);
        if (!ready) {
            return;
        }
        if (!MashAudioEngine.isSoundSystemLoaded() && !LowLatencyAudioConfigurator.hasPendingReload()) {
            try {
                if (org.lwjgl.openal.AL.isCreated() && org.lwjgl.openal.AL.getContext() != null) {
                    MashAudioEngine.setSoundSystemLoaded(true);
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        if (!this.purefps$engineTuned) {
            this.purefps$engineTuned = true;
            LowLatencyAudioConfigurator.ensureOpenALBoundToConfiguredDevice();
            LowLatencyAudioConfigurator.reapplyUnfocusedGainIfNeeded();
            SoundSystem sys = purefps$resolveSoundSystem();
            purefps$boostPaulscodeThreadPriority(sys);
            MashAudioEngine.migrateToOpenALIfReady();
            if (PureFPSConfig.enabled && sys != null && this.sndHandler != null) {
                purefps$collectPrewarmLocations();
            }
        }
        if (!this.purefps$prewarmQueue.isEmpty() && PureFPSConfig.enabled) {
            SoundSystem sys = purefps$resolveSoundSystem();
            if (sys == null) {
                this.purefps$prewarmQueue.clear();
                return;
            }
            int budget = 3;
            while (budget-- > 0 && !this.purefps$prewarmQueue.isEmpty()) {
                ResourceLocation rl = this.purefps$prewarmQueue.pollFirst();
                if (rl != null) {
                    try {
                        URL url = getURLForSoundResource(rl);
                        if (url != null) {
                            sys.loadSound(url, rl.toString());
                        }
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
        }
    }

    @Inject(method = "playSound", at = @At("HEAD"), cancellable = true)
    private void purefps$rateLimitDuplicateBurstSounds(ISound sound, CallbackInfo ci) {
        if (!this.loaded || sound == null || !PureFPSConfig.enabled) {
            return;
        }
        ResourceLocation loc = sound.getSoundLocation();
        if (loc == null) {
            return;
        }
        boolean repeating = sound.canRepeat() && sound.getRepeatDelay() == 0;
        // Horloge monotone (System.nanoTime()) : ne gèle jamais lorsque le jeu est en pause
        if (!LowLatencyAudioConfigurator.shouldAllowGameSoundMonotonic(loc.toString(), repeating)) {
            ci.cancel();
        }
    }

    @Inject(method = "getNormalizedVolume", at = @At("RETURN"), cancellable = true)
    private void purefps$applyModuleVolumeAdjustments(
            ISound sound,
            SoundPoolEntry entry,
            SoundCategory category,
            CallbackInfoReturnable<Float> cir
    ) {
        if (!PureFPSConfig.enabled || sound == null || sound.getSoundLocation() == null) {
            return;
        }
        float base = cir.getReturnValueF();
        if (Float.isNaN(base) || base <= 0.0F) {
            return;
        }
        float mult = LowLatencyAudioConfigurator.computeModuleVolumeScale(sound.getSoundLocation().getResourcePath());
        if (!Float.isNaN(mult) && mult != 1.0F) {
            cir.setReturnValue(MathHelper.clamp_float(base * mult, 0.0F, 1.0F));
        }
    }

    @Inject(method = "getNormalizedPitch", at = @At("RETURN"), cancellable = true)
    private void purefps$applyModulePitchAdjustments(
            ISound sound,
            SoundPoolEntry entry,
            CallbackInfoReturnable<Float> cir
    ) {
        if (!PureFPSConfig.enabled || sound == null || sound.getSoundLocation() == null) {
            return;
        }
        float base = cir.getReturnValueF();
        float mult = LowLatencyAudioConfigurator.computeModulePitchScale(sound.getSoundLocation().getResourcePath());
        if (!Float.isNaN(base) && !Float.isNaN(mult) && mult != 1.0F) {
            cir.setReturnValue(MathHelper.clamp_float(base * mult, 0.5F, 2.0F));
        }
    }

    @Inject(method = "setListener", at = @At("HEAD"), cancellable = true)
    private void purefps$skipRedundantListenerQueueSpam(EntityPlayer player, float partialTicks, CallbackInfo ci) {
        // Synchronisation Master Volume + pompe reload même lorsque le jeu est en pause (zéro allocation)
        purefps$syncMasterVolume();
        if (LowLatencyAudioConfigurator.hasPendingReload()) {
            LowLatencyAudioConfigurator.pumpPendingReloadIfReady(Minecraft.getMinecraft());
        }
        if (!this.loaded || player == null || !PureFPSConfig.enabled) {
            return;
        }
        if (LowLatencyAudioConfigurator.isReloadInProgress()) {
            ci.cancel();
            return;
        }
        float pitch = player.prevRotationPitch + (player.rotationPitch - player.prevRotationPitch) * partialTicks;
        float yaw = player.prevRotationYaw + (player.rotationYaw - player.prevRotationYaw) * partialTicks;
        float x = (float) (player.prevPosX + (player.posX - player.prevPosX) * (double) partialTicks);
        float y = (float) (player.prevPosY + (player.posY - player.prevPosY) * (double) partialTicks + (double) player.getEyeHeight());
        float z = (float) (player.prevPosZ + (player.posZ - player.prevPosZ) * (double) partialTicks);
        if (Float.isNaN(x) || Float.isNaN(y) || Float.isNaN(z) || Float.isNaN(yaw) || Float.isNaN(pitch)) {
            return;
        }

        if (this.purefps$hasLastListener) {
            float dx = x - this.purefps$lastListX;
            float dy = y - this.purefps$lastListY;
            float dz = z - this.purefps$lastListZ;
            float dyaw = Math.abs(yaw - this.purefps$lastListYaw);
            float dpitch = Math.abs(pitch - this.purefps$lastListPitch);

            // 1. Immobile : court-circuit immédiat sans lire System.nanoTime()
            if (Math.abs(dx) < 1.0E-4F
                    && Math.abs(dy) < 1.0E-4F
                    && Math.abs(dz) < 1.0E-4F
                    && dyaw < 1.0E-3F
                    && dpitch < 1.0E-3F) {
                ci.cancel();
                return;
            }

            // 2. Plafond dur 60 Hz (16 ms) pendant le mouvement/rotation continu ;
            //    bypass immédiat uniquement sur téléportation réelle (> 8.0 blocs : lobby/spawn).
            float distSq = dx * dx + dy * dy + dz * dz;
            boolean teleported = distSq > PUREFPS_LISTENER_TELEPORT_POS_SQ;
            long nowNs = System.nanoTime();
            if (!teleported) {
                long elapsedNs = nowNs - this.purefps$lastListenerUpdateNs;
                if (elapsedNs >= 0L && elapsedNs < PUREFPS_LISTENER_MIN_INTERVAL_NS) {
                    ci.cancel();
                    return;
                }
            }
            this.purefps$lastListenerUpdateNs = nowNs;
        } else {
            this.purefps$lastListenerUpdateNs = System.nanoTime();
        }

        this.purefps$hasLastListener = true;
        this.purefps$lastListX = x;
        this.purefps$lastListY = y;
        this.purefps$lastListZ = z;
        this.purefps$lastListYaw = yaw;
        this.purefps$lastListPitch = pitch;
    }

    @Unique
    private void purefps$onSerializedLoaderFinished() {
        boolean alReady = false;
        try {
            alReady = org.lwjgl.openal.AL.isCreated()
                    && org.lwjgl.openal.AL.getContext() != null
                    && org.lwjgl.openal.AL.getDevice() != null;
        } catch (Exception | LinkageError ignored) {
        }
        if (this.loaded && alReady) {
            LowLatencyAudioConfigurator.clearAudioErrorFlag();
            purefps$syncMasterVolumeFrom(this.options);
            LowLatencyAudioConfigurator.reapplyUnfocusedGainIfNeeded();
            dev.purefps.core.FastResourcePackReload.setOpenAlLoaded(true);
            if (!LowLatencyAudioConfigurator.hasPendingReload()) {
                MashAudioEngine.setSoundSystemLoaded(true);
            }
        } else {
            LowLatencyAudioConfigurator.markAudioErrorDetected();
            dev.purefps.core.FastResourcePackReload.setOpenAlLoaded(false);
            MashAudioEngine.setSoundSystemLoaded(false);
            MashAudioEngine.setOpenALReloading(false);
        }
    }

    @Unique
    private void purefps$syncMasterVolume() {
        GameSettings gs = this.options;
        if (gs == null) {
            Minecraft mc = Minecraft.getMinecraft();
            gs = mc != null ? mc.gameSettings : null;
        }
        purefps$syncMasterVolumeFrom(gs);
    }

    @Unique
    private void purefps$syncMasterVolumeFrom(GameSettings settings) {
        if (settings == null) {
            return;
        }
        purefps$applyMasterVolumeValue(settings.getSoundLevel(SoundCategory.MASTER));
    }

    @Unique
    private void purefps$applyMasterVolumeValue(float rawMasterVol) {
        float masterVol = MashAudioEngine.clampVolume(rawMasterVol);
        if (this.purefps$lastSyncedMasterVol < 0.0F
                || Math.abs(masterVol - this.purefps$lastSyncedMasterVol) > 1.0E-4F) {
            this.purefps$lastSyncedMasterVol = masterVol;
            LowLatencyAudioConfigurator.updateTargetMasterGain(masterVol);
            MashAudioEngine.setMasterVolume(masterVol);
        }
    }

    @Unique
    private static void purefps$applyChannelLimits() {
        try {
            if (SoundSystemConfig.getNumberNormalChannels() < LowLatencyAudioConfigurator.TARGET_NORMAL_CHANNELS) {
                SoundSystemConfig.setNumberNormalChannels(LowLatencyAudioConfigurator.TARGET_NORMAL_CHANNELS);
            }
            if (SoundSystemConfig.getNumberStreamingChannels() < LowLatencyAudioConfigurator.TARGET_STREAMING_CHANNELS) {
                SoundSystemConfig.setNumberStreamingChannels(LowLatencyAudioConfigurator.TARGET_STREAMING_CHANNELS);
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    @Unique
    private SoundSystem purefps$resolveSoundSystem() {
        if (!purefps$sndSystemFieldResolved) {
            purefps$sndSystemFieldResolved = true;
            for (Field f : SoundManager.class.getDeclaredFields()) {
                if (SoundSystem.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    purefps$sndSystemField = f;
                    break;
                }
            }
        }
        if (purefps$sndSystemField == null) {
            return null;
        }
        try {
            return (SoundSystem) purefps$sndSystemField.get(this);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    @Unique
    private static void purefps$boostPaulscodeThreadPriority(SoundSystem sys) {
        if (sys == null) {
            return;
        }
        try {
            Field cmdField = SoundSystem.class.getDeclaredField("commandThread");
            cmdField.setAccessible(true);
            Object cmdObj = cmdField.get(sys);
            if (cmdObj instanceof Thread) {
                ((Thread) cmdObj).setPriority(Math.min(Thread.MAX_PRIORITY, Thread.MAX_PRIORITY - 1));
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    @Unique
    private void purefps$collectPrewarmLocations() {
        Set<ResourceLocation> seen = new HashSet<>(64);
        for (String eventName : PUREFPS_CORE_PREWARM_EVENTS) {
            try {
                SoundEventAccessorComposite comp = this.sndHandler.getSound(new ResourceLocation(eventName));
                if (comp == null) {
                    continue;
                }
                for (int sample = 0; sample < 4; sample++) {
                    SoundPoolEntry entry = comp.cloneEntry();
                    if (entry != null && entry != SoundHandler.missing_sound && !entry.isStreamingSound()) {
                        ResourceLocation rl = entry.getSoundPoolEntryLocation();
                        if (rl != null && seen.add(rl)) {
                            this.purefps$prewarmQueue.addLast(rl);
                        }
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
    }
}
