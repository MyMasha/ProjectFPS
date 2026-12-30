package dev.purefps.client.audio;

import com.sun.jna.Function;
import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.NativeLibrary;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.PureFPSIo;
import dev.purefps.module.MashFlags;
import paulscode.sound.Channel;
import paulscode.sound.SoundSystemConfig;
import paulscode.sound.SoundSystemException;
import paulscode.sound.libraries.ChannelLWJGLOpenAL;
import paulscode.sound.libraries.LibraryLWJGLOpenAL;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Configurateur OpenAL Soft (WASAPI mmdevapi) stable, sélection de périphérique sûre,
 * sérialisation anti-collision des reloads SoundManager, mute hors-focus non destructif
 * et limiteur de rafales O(1) à horloge monotone (fonctionnel même en pause).
 */
public final class LowLatencyAudioConfigurator {

    public static final String ALSOFT_INI_FILENAME = "mashclient_alsoft.ini";
    public static final int TARGET_NORMAL_CHANNELS = 64;
    public static final int TARGET_STREAMING_CHANNELS = 8;

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static final AtomicBoolean ENV_APPLIED = new AtomicBoolean(false);
    private static final AtomicBoolean SHUTTING_DOWN = new AtomicBoolean(false);
    private static final Object CONFIG_IO_LOCK = new Object();
    private static final Object DEVICE_ENUM_LOCK = new Object();
    private static final Object DEVICE_SWITCH_LOCK = new Object();

    // Sérialisation stricte + coalescence des rechargements SoundManager (anti IllegalStateException OpenAL)
    private static final Object RELOAD_STATE_LOCK = new Object();
    private static final AtomicBoolean RELOAD_IN_PROGRESS = new AtomicBoolean(false);
    private static final AtomicInteger PENDING_RELOAD_SEQ = new AtomicInteger(0);
    private static final long RELOAD_COALESCE_DEBOUNCE_NS = 120_000_000L;
    private static volatile boolean loaderThreadRunning = false;
    private static volatile boolean audioErrorDetected = false;
    private static volatile net.minecraft.client.audio.SoundManager pendingReloadManager = null;
    private static volatile long pendingReloadEarliestNs = 0L;
    private static volatile boolean pendingReloadDispatched = false;

    private static final ExecutorService SOUND_LOADER_EXEC = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "MashClient-SoundLoader");
            t.setDaemon(true);
            return t;
        }
    });

    // Mute hors-focus non destructif (AL_LISTENER.AL_GAIN uniquement, jamais GameSettings/options.txt)
    private static volatile boolean unfocusedMuted = false;
    private static volatile float targetMasterGain = 1.0F;
    private static volatile boolean targetMasterGainInitialized = false;

    // État O(1) zéro-boxing du limiteur de sons par tick explicite ({tickEpoch, count})
    private static final Object LIMITER_LOCK = new Object();
    private static final int MAX_TRACKED_SOUNDS_PER_TICK = 512;
    private static int currentSoundTick = Integer.MIN_VALUE;
    private static int soundTickEpoch = 0;
    private static final Map<String, int[]> perTickSoundCounts = new HashMap<>(64);

    // État O(1) à horloge monotone (50 ms = 1 tick, ne gèle jamais en pause)
    private static final long MONOTONIC_ORIGIN_NS = System.nanoTime();
    private static final long MONOTONIC_BUCKET_NS = 50_000_000L;
    private static long currentMonotonicBucket = Long.MIN_VALUE;
    private static int monotonicEpoch = 0;
    private static final Map<String, int[]> perWindowSoundCounts = new HashMap<>(64);

    public static final int ALC_DEFAULT_ALL_DEVICES_SPECIFIER = 0x1012;
    public static final int ALC_ALL_DEVICES_SPECIFIER = 0x1013;

    private static final long DEVICE_CACHE_TTL_NS = 3_000_000_000L;
    private static final int MAX_INI_DEVICE_NAME_LEN = 256;

    private static volatile List<String> cachedOutputDevices = Collections.emptyList();
    private static volatile long lastDeviceEnumNs = 0L;

    private LowLatencyAudioConfigurator() {
    }

    public static String buildAlsoftIniContent() {
        return buildAlsoftIniContent("");
    }

    public static String buildAlsoftIniContent(String preferredDevice) {
        StringBuilder sb = new StringBuilder(320);
        sb.append("# MashClient — Profil OpenAL Soft WASAPI Stable (48 kHz sans underruns)\n")
                .append("[general]\n")
                .append("drivers = mmdevapi,dsound\n")
                .append("channels = stereo\n")
                .append("sample-type = int16\n")
                .append("periods = 4\n")
                .append("period_size = 512\n")
                .append("sources = 256\n")
                .append("slots = 4\n")
                .append("cf_level = 0\n");
        String clean = sanitizeIniDeviceName(preferredDevice);
        if (!clean.isEmpty()) {
            sb.append("device = ").append(clean).append('\n');
        }
        return sb.toString();
    }

    private static String sanitizeIniDeviceName(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_INI_DEVICE_NAME_LEN));
        for (int i = 0; i < raw.length() && sb.length() < MAX_INI_DEVICE_NAME_LEN; i++) {
            char c = raw.charAt(i);
            if (c >= 0x20 && c != 0x7F) {
                sb.append(c);
            }
        }
        return sb.toString().trim();
    }

    public static File ensureConfigFile(File mcDir) {
        synchronized (CONFIG_IO_LOCK) {
            try {
                File baseDir = mcDir != null ? mcDir : new File(".");
                File cfgDir = new File(baseDir, "config");
                if (!cfgDir.exists() && !cfgDir.mkdirs()) {
                    return null;
                }
                File iniFile = new File(cfgDir, ALSOFT_INI_FILENAME);
                String expected = buildAlsoftIniContent(PureFPSConfig.audioOutputDevice);
                if (iniFile.isFile()) {
                    try {
                        String existing = new String(Files.readAllBytes(iniFile.toPath()), StandardCharsets.UTF_8);
                        if (expected.equals(existing)) {
                            return iniFile;
                        }
                    } catch (Exception | LinkageError ignored) {
                    }
                }
                return PureFPSIo.writeAtomicUtf8(iniFile, expected, true) ? iniFile : null;
            } catch (Exception | LinkageError ignored) {
                return null;
            }
        }
    }

    /**
     * Écrit mashclient_alsoft.ini et positionne ALSOFT_CONF / ALSOFT_DRIVERS / ALSOFT_DEFAULT_DEVICE
     * au niveau Win32 + CRT (_wputenv) avant le chargement de OpenAL64.dll.
     */
    public static void applyBeforeOpenALInit(File mcDir) {
        File iniFile = ensureConfigFile(mcDir);
        if (iniFile == null) {
            return;
        }
        String absPath = iniFile.getAbsolutePath();
        System.setProperty("purefps.alsoftConf", absPath);
        if (!IS_WINDOWS) {
            ENV_APPLIED.set(true);
            return;
        }
        try {
            String prefDev = sanitizeIniDeviceName(PureFPSConfig.audioOutputDevice);
            Win32EnvBridge.setProcessEnv(absPath, prefDev);
            ENV_APPLIED.set(true);
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Enregistre DeviceAwareOpenALLibrary devant LibraryLWJGLOpenAL dans Paulscode afin que le
     * périphérique choisi dans PureFPSConfig.audioOutputDevice soit ouvert dès AL.create()
     * AVANT l'allocation des 72 sources/buffers Paulscode (zéro destruction de contexte post-init).
     */
    @SuppressWarnings("unchecked")
    public static void installDeviceAwareOpenALLibrary() {
        try {
            LinkedList<Class> libs = SoundSystemConfig.getLibraries();
            if (libs == null) {
                SoundSystemConfig.addLibrary(DeviceAwareOpenALLibrary.class);
                SoundSystemConfig.addLibrary(LibraryLWJGLOpenAL.class);
                return;
            }
            libs.remove(DeviceAwareOpenALLibrary.class);
            int idx = libs.indexOf(LibraryLWJGLOpenAL.class);
            if (idx >= 0) {
                libs.add(idx, DeviceAwareOpenALLibrary.class);
            } else {
                libs.addFirst(DeviceAwareOpenALLibrary.class);
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    public static boolean isReloadInProgress() {
        return RELOAD_IN_PROGRESS.get() || loaderThreadRunning;
    }

    public static boolean isLoaderThreadRunning() {
        return loaderThreadRunning;
    }

    public static boolean hasPendingReload() {
        return pendingReloadManager != null;
    }

    public static boolean isAudioErrorDetected() {
        return audioErrorDetected;
    }

    public static void markAudioErrorDetected() {
        audioErrorDetected = true;
    }

    public static void clearAudioErrorFlag() {
        audioErrorDetected = false;
    }

    /**
     * Si un chargement OpenAL est déjà en cours, coalesce la demande dans un seul rechargement différé
     * et retourne true (l'appelant doit annuler son reload concurrent).
     */
    public static boolean tryDeferOverlappingReload(net.minecraft.client.audio.SoundManager sm) {
        synchronized (RELOAD_STATE_LOCK) {
            if (!loaderThreadRunning && !RELOAD_IN_PROGRESS.get()) {
                RELOAD_IN_PROGRESS.set(true);
                return false;
            }
            if (sm != null) {
                pendingReloadManager = sm;
                PENDING_RELOAD_SEQ.incrementAndGet();
                pendingReloadEarliestNs = System.nanoTime() + RELOAD_COALESCE_DEBOUNCE_NS;
                pendingReloadDispatched = false;
            }
            return true;
        }
    }

    public static void clearReloadInProgressIfIdle() {
        synchronized (RELOAD_STATE_LOCK) {
            if (!loaderThreadRunning) {
                RELOAD_IN_PROGRESS.set(false);
            }
        }
    }

    /**
     * Attend de manière bornée la fin d'un thread de chargement OpenAL avant unloadSoundSystem()
     * afin que cleanup()/AL.destroy() voie bien le contexte réellement créé et ne laisse aucun AL orphelin.
     */
    public static void awaitInFlightLoadBeforeUnload(long timeoutMs) {
        long deadlineNs = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        synchronized (RELOAD_STATE_LOCK) {
            while (loaderThreadRunning) {
                long remNs = deadlineNs - System.nanoTime();
                if (remNs <= 0L) {
                    break;
                }
                long waitMs = Math.max(1L, Math.min(50L, (remNs + 999_999L) / 1_000_000L));
                try {
                    RELOAD_STATE_LOCK.wait(waitMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
    }

    /**
     * Exécute le Sound Library Loader sur un unique thread sérialisé afin qu'aucun second AL.create()
     * ne puisse jamais s'exécuter en parallèle.
     */
    public static void startSerializedSoundLoader(
            final net.minecraft.client.audio.SoundManager sm,
            final Thread loaderThread,
            final Runnable onComplete
    ) {
        if (loaderThread == null) {
            clearReloadInProgressIfIdle();
            return;
        }
        synchronized (RELOAD_STATE_LOCK) {
            if (SHUTTING_DOWN.get() || SOUND_LOADER_EXEC.isShutdown()) {
                RELOAD_IN_PROGRESS.set(false);
                return;
            }
            RELOAD_IN_PROGRESS.set(true);
            loaderThreadRunning = true;
        }
        try {
            SOUND_LOADER_EXEC.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Sécurité : si une panne antérieure a laissé AL créé sans SoundManager.loaded, le libérer ici
                        destroyDanglingOpenALIfNotLoaded(false);
                        loaderThread.run();
                    } catch (Throwable t) {
                        audioErrorDetected = true;
                    } finally {
                        try {
                            if (onComplete != null) {
                                onComplete.run();
                            }
                        } catch (Throwable ignored) {
                        }
                        net.minecraft.client.audio.SoundManager nextSm = null;
                        // Si d'autres clics sont arrivés pendant le chargement, attendre la courte fenêtre d'anti-rebond
                        while (!SHUTTING_DOWN.get()) {
                            long waitNs;
                            synchronized (RELOAD_STATE_LOCK) {
                                nextSm = pendingReloadManager;
                                if (nextSm == null) {
                                    break;
                                }
                                waitNs = pendingReloadEarliestNs - System.nanoTime();
                            }
                            if (waitNs <= 0L) {
                                break;
                            }
                            try {
                                Thread.sleep(Math.min(40L, Math.max(5L, (waitNs + 999_999L) / 1_000_000L)));
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                        synchronized (RELOAD_STATE_LOCK) {
                            loaderThreadRunning = false;
                            nextSm = SHUTTING_DOWN.get() ? null : pendingReloadManager;
                            if (nextSm == null) {
                                RELOAD_IN_PROGRESS.set(false);
                            } else {
                                RELOAD_IN_PROGRESS.set(false);
                                pendingReloadDispatched = false;
                            }
                            RELOAD_STATE_LOCK.notifyAll();
                        }
                        if (nextSm != null) {
                            dispatchPendingReloadToClientThread();
                        }
                    }
                }
            });
        } catch (Exception | LinkageError e) {
            synchronized (RELOAD_STATE_LOCK) {
                loaderThreadRunning = false;
                RELOAD_IN_PROGRESS.set(false);
                RELOAD_STATE_LOCK.notifyAll();
            }
        }
    }

    private static void dispatchPendingReloadToClientThread() {
        try {
            final net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            if (mc != null) {
                mc.addScheduledTask(new Runnable() {
                    @Override
                    public void run() {
                        pumpPendingReloadIfReady(mc);
                    }
                });
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Exécute un éventuel reload coalescé sur le thread client dès que le chargement précédent est terminé.
     * Coût nominal : 1 lecture volatile (zéro allocation).
     */
    public static void pumpPendingReloadIfReady(net.minecraft.client.Minecraft mc) {
        if (pendingReloadManager == null || loaderThreadRunning || SHUTTING_DOWN.get()) {
            return;
        }
        net.minecraft.client.audio.SoundManager smToReload;
        synchronized (RELOAD_STATE_LOCK) {
            if (loaderThreadRunning || RELOAD_IN_PROGRESS.get() || pendingReloadManager == null || pendingReloadDispatched) {
                return;
            }
            if ((pendingReloadEarliestNs - System.nanoTime()) > 0L) {
                return;
            }
            smToReload = pendingReloadManager;
            pendingReloadManager = null;
            pendingReloadDispatched = true;
        }
        if (smToReload != null) {
            try {
                applyBeforeOpenALInit(mc != null ? mc.mcDataDir : new File("."));
                smToReload.reloadSoundSystem();
            } catch (Exception | LinkageError ignored) {
                clearReloadInProgressIfIdle();
            } finally {
                synchronized (RELOAD_STATE_LOCK) {
                    pendingReloadDispatched = false;
                }
            }
        }
    }

    /**
     * Nettoie un contexte OpenAL orphelin uniquement lorsque SoundManager n'est pas chargé et qu'aucun loader
     * ne s'exécute — empêche définitivement IllegalStateException lors du prochain AL.create().
     */
    public static void destroyDanglingOpenALIfNotLoaded(boolean soundManagerLoaded) {
        if (soundManagerLoaded) {
            return;
        }
        try {
            synchronized (resolveOpenAlSyncLock()) {
                if (org.lwjgl.openal.AL.isCreated()) {
                    MashAudioEngine.onOpenALUnloading();
                    org.lwjgl.openal.AL.destroy();
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    public static void shutdown() {
        if (!SHUTTING_DOWN.compareAndSet(false, true)) {
            return;
        }
        synchronized (RELOAD_STATE_LOCK) {
            pendingReloadManager = null;
            pendingReloadDispatched = false;
            RELOAD_IN_PROGRESS.set(false);
            RELOAD_STATE_LOCK.notifyAll();
        }
        unfocusedMuted = false;
        SOUND_LOADER_EXEC.shutdownNow();
    }

    /**
     * Met à jour le gain Master cible connu (sans toucher GameSettings ni options.txt).
     */
    public static void updateTargetMasterGain(float masterGain) {
        targetMasterGain = clamp01(masterGain);
        targetMasterGainInitialized = true;
        if (unfocusedMuted) {
            applyEffectiveListenerGain();
        }
    }

    public static boolean isUnfocusedMuted() {
        return unfocusedMuted;
    }

    /**
     * Active/désactive le mute hors-focus (wld_mute_unfocused) proprement au niveau OpenAL
     * ({@code AL10.alListenerf(AL_GAIN, muted ? 0.0F : targetMasterGain)}) + {@link MashAudioEngine},
     * SANS jamais modifier {@code GameSettings.setSoundLevel} ni {@code options.txt}.
     */
    public static void setUnfocusedMuted(boolean muted) {
        unfocusedMuted = muted;
        if (!targetMasterGainInitialized) {
            float resolved = resolveCurrentMasterGainSafe();
            targetMasterGain = resolved;
            targetMasterGainInitialized = true;
        }
        MashAudioEngine.setUnfocusedMuted(muted);
        applyEffectiveListenerGain();
    }

    /**
     * Réapplique le gain listener effectif après un reload OpenAL ou un changement de catégorie MASTER.
     */
    public static void reapplyUnfocusedGainIfNeeded() {
        if (unfocusedMuted) {
            applyListenerGainToContext(0.0F);
        }
    }

    private static float resolveCurrentMasterGainSafe() {
        try {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
            if (mc != null && mc.gameSettings != null) {
                return clamp01(mc.gameSettings.getSoundLevel(net.minecraft.client.audio.SoundCategory.MASTER));
            }
        } catch (Exception | LinkageError ignored) {
        }
        try {
            return clamp01(SoundSystemConfig.getMasterGain());
        } catch (Exception | LinkageError ignored) {
        }
        return clamp01(targetMasterGain);
    }

    private static void applyEffectiveListenerGain() {
        if (!MashAudioEngine.isSoundSystemLoaded() || isReloadInProgress()) {
            return;
        }
        float effective = unfocusedMuted
                ? 0.0F
                : (targetMasterGainInitialized ? clamp01(targetMasterGain) : resolveCurrentMasterGainSafe());
        applyListenerGainToContext(effective);
    }

    private static void applyListenerGainToContext(float gain) {
        try {
            synchronized (resolveOpenAlSyncLock()) {
                if (!org.lwjgl.openal.AL.isCreated() || org.lwjgl.openal.AL.getContext() == null) {
                    return;
                }
                drainAlErrorsQuietly();
                try {
                    org.lwjgl.openal.AL10.alListenerf(org.lwjgl.openal.AL10.AL_GAIN, clamp01(gain));
                } finally {
                    drainAlErrorsQuietly();
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static Object resolveOpenAlSyncLock() {
        try {
            Object lock = SoundSystemConfig.THREAD_SYNC;
            if (lock != null) {
                return lock;
            }
        } catch (Exception | LinkageError ignored) {
        }
        return DEVICE_SWITCH_LOCK;
    }

    private static void drainAlErrorsQuietly() {
        try {
            for (int i = 0; i < 8; i++) {
                if (org.lwjgl.openal.AL10.alGetError() == org.lwjgl.openal.AL10.AL_NO_ERROR) {
                    break;
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Énumère les périphériques de sortie audio disponibles via OpenAL Soft (ALC_ALL_DEVICES_SPECIFIER 0x1013)
     * avec lecture correcte du ByteBuffer double-null-terminé (UTF-8), et repli Java Sound uniquement
     * si OpenAL n'est pas encore prêt ou ne retourne aucun périphérique.
     */
    public static List<String> listAvailableOutputDevices(boolean forceRefresh) {
        long nowNs = System.nanoTime();
        List<String> cached = cachedOutputDevices;
        long lastNs = lastDeviceEnumNs;
        if (isReloadInProgress() && !cached.isEmpty()) {
            return cached;
        }
        if (!forceRefresh && !cached.isEmpty() && lastNs != 0L && (nowNs - lastNs) >= 0L && (nowNs - lastNs) < DEVICE_CACHE_TTL_NS) {
            return cached;
        }
        synchronized (DEVICE_ENUM_LOCK) {
            nowNs = System.nanoTime();
            cached = cachedOutputDevices;
            lastNs = lastDeviceEnumNs;
            if (isReloadInProgress() && !cached.isEmpty()) {
                return cached;
            }
            if (!forceRefresh && !cached.isEmpty() && lastNs != 0L && (nowNs - lastNs) >= 0L && (nowNs - lastNs) < DEVICE_CACHE_TTL_NS) {
                return cached;
            }

            List<String> result = new ArrayList<>();
            boolean openAlEnumerated = false;
            try {
                if (MashAudioEngine.isSoundSystemLoaded()
                        && !isReloadInProgress()
                        && org.lwjgl.openal.AL.isCreated()
                        && org.lwjgl.openal.AL.getContext() != null) {
                    synchronized (resolveOpenAlSyncLock()) {
                        if (org.lwjgl.openal.AL.isCreated() && org.lwjgl.openal.AL.getContext() != null) {
                            readOpenAlMultiString(ALC_ALL_DEVICES_SPECIFIER, result);
                            if (result.isEmpty()) {
                                readOpenAlMultiString(org.lwjgl.openal.ALC10.ALC_DEVICE_SPECIFIER, result);
                            }
                            tryAddAlcString(ALC_DEFAULT_ALL_DEVICES_SPECIFIER, result);
                            tryAddAlcString(org.lwjgl.openal.ALC10.ALC_DEFAULT_DEVICE_SPECIFIER, result);
                            try {
                                org.lwjgl.openal.ALC10.alcGetError(null);
                            } catch (Exception | LinkageError ignored) {
                            }
                            openAlEnumerated = !result.isEmpty();
                        }
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }

            // Ne pas polluer la liste WASAPI complète d'OpenAL avec des noms WinMM tronqués à 31 caractères :
            // repli Java Sound uniquement si OpenAL n'a retourné aucun périphérique.
            if (!openAlEnumerated) {
                if (!cached.isEmpty() && isReloadInProgress()) {
                    return cached;
                }
                appendJavaSoundOutputDevices(result);
            }

            if (result.isEmpty() && !cached.isEmpty()) {
                return cached;
            }
            cachedOutputDevices = Collections.unmodifiableList(result);
            lastDeviceEnumNs = System.nanoTime();
            return cachedOutputDevices;
        }
    }

    private static void appendJavaSoundOutputDevices(List<String> result) {
        try {
            javax.sound.sampled.Mixer.Info[] mixers = javax.sound.sampled.AudioSystem.getMixerInfo();
            if (mixers == null) {
                return;
            }
            for (javax.sound.sampled.Mixer.Info info : mixers) {
                if (info == null) continue;
                String name = info.getName();
                if (name == null) continue;
                String trim = name.trim();
                if (trim.isEmpty()
                        || trim.startsWith("Port ")
                        || trim.equalsIgnoreCase("Java Sound Audio Engine")
                        || trim.equalsIgnoreCase("Primary Sound Driver")
                        || trim.equalsIgnoreCase("Périphérique audio principal")) {
                    continue;
                }
                String lowerTrim = trim.toLowerCase(Locale.ROOT);
                if (lowerTrim.contains("microphone") || lowerTrim.contains("capture")) {
                    continue;
                }
                try {
                    javax.sound.sampled.Mixer mixer = javax.sound.sampled.AudioSystem.getMixer(info);
                    javax.sound.sampled.Line.Info[] srcLines = mixer != null ? mixer.getSourceLineInfo() : null;
                    if (srcLines != null && srcLines.length > 0) {
                        boolean alreadyCovered = false;
                        for (String existing : result) {
                            if (existing.equalsIgnoreCase(trim)
                                    || existing.toLowerCase(Locale.ROOT).contains(lowerTrim)) {
                                alreadyCovered = true;
                                break;
                            }
                        }
                        if (!alreadyCovered) {
                            addUniqueDevice(result, trim);
                        }
                    }
                } catch (Exception | LinkageError ignored) {
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void tryAddAlcString(int pname, List<String> result) {
        try {
            addUniqueDevice(result, org.lwjgl.openal.ALC10.alcGetString(null, pname));
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void readOpenAlMultiString(int pname, List<String> out) {
        try {
            Method nalcGetString =
                    org.lwjgl.openal.ALC10.class.getDeclaredMethod("nalcGetString", long.class, int.class);
            nalcGetString.setAccessible(true);
            Object ret = nalcGetString.invoke(null, 0L, pname);
            if (ret instanceof ByteBuffer) {
                ByteBuffer bb = ((ByteBuffer) ret).duplicate();
                int beforeCount = out.size();
                boolean sawDoubleNull = readDoubleNullUtf8FromByteBuffer(bb, out);
                // Certains builds LWJGL2 dimensionnent le ByteBuffer via strlen() sur 0x1013 (stop au 1er '\0') :
                // poursuivre de manière bornée depuis l'adresse native si la liste continue au-delà du 1er '\0'.
                boolean isMultiListToken = (pname == ALC_ALL_DEVICES_SPECIFIER
                        || pname == org.lwjgl.openal.ALC10.ALC_DEVICE_SPECIFIER);
                if (isMultiListToken && !sawDoubleNull && bb.isDirect()) {
                    try {
                        long addr = org.lwjgl.MemoryUtil.getAddressSafe(bb);
                        int bbRemaining = bb.remaining();
                        if (addr != 0L && bbRemaining > 0) {
                            Pointer ptr = new Pointer(addr);
                            if (ptr.getByte(bbRemaining) == 0 && ptr.getByte(bbRemaining + 1L) != 0) {
                                readDoubleNullUtf8FromPointer(ptr, bbRemaining + 1L, out);
                            }
                        }
                    } catch (Exception | LinkageError ignored) {
                    }
                }
                if (out.size() > beforeCount) {
                    return;
                }
            } else if (ret instanceof Long) {
                long addr = (Long) ret;
                if (addr != 0L) {
                    readDoubleNullUtf8FromPointer(new Pointer(addr), 0L, out);
                    return;
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
        try {
            String single = org.lwjgl.openal.ALC10.alcGetString(null, pname);
            if (single != null && !single.isEmpty()) {
                if (single.indexOf('\0') >= 0) {
                    int start = 0;
                    int len = single.length();
                    while (start < len) {
                        int nul = single.indexOf('\0', start);
                        if (nul < 0) {
                            addUniqueDevice(out, single.substring(start));
                            break;
                        }
                        if (nul > start) {
                            addUniqueDevice(out, single.substring(start, nul));
                        } else {
                            break;
                        }
                        start = nul + 1;
                    }
                } else {
                    addUniqueDevice(out, single);
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static boolean readDoubleNullUtf8FromByteBuffer(ByteBuffer bb, List<String> out) {
        if (bb == null) {
            return false;
        }
        int pos = bb.position();
        int limit = bb.limit();
        int start = pos;
        int entries = 0;
        for (int i = pos; i < limit && entries < 64; i++) {
            byte b = bb.get(i);
            if (b == 0) {
                if (i == start) {
                    // Double '\0\0' atteint
                    return true;
                }
                int len = i - start;
                if (len > 0 && len < 1024) {
                    byte[] raw = new byte[len];
                    for (int k = 0; k < len; k++) {
                        raw[k] = bb.get(start + k);
                    }
                    addUniqueDevice(out, new String(raw, StandardCharsets.UTF_8).trim());
                    entries++;
                }
                start = i + 1;
            }
        }
        if (start < limit && entries < 64) {
            int len = limit - start;
            if (len > 0 && len < 1024) {
                byte[] raw = new byte[len];
                for (int k = 0; k < len; k++) {
                    raw[k] = bb.get(start + k);
                }
                addUniqueDevice(out, new String(raw, StandardCharsets.UTF_8).trim());
            }
        }
        return false;
    }

    private static void readDoubleNullUtf8FromPointer(Pointer ptr, long initialOffset, List<String> out) {
        long offset = initialOffset;
        for (int i = 0; i < 64 && offset < 16384L; i++) {
            if (ptr.getByte(offset) == 0) {
                break;
            }
            int len = 0;
            while (len < 512 && (offset + len) < 16384L && ptr.getByte(offset + len) != 0) {
                len++;
            }
            if (len == 0 || len >= 512) {
                break;
            }
            addUniqueDevice(out, new String(ptr.getByteArray(offset, len), StandardCharsets.UTF_8).trim());
            offset += (len + 1L);
        }
    }

    private static void addUniqueDevice(List<String> list, String raw) {
        String clean = sanitizeIniDeviceName(raw);
        if (clean.isEmpty()) return;
        for (String existing : list) {
            if (existing.equalsIgnoreCase(clean)) {
                return;
            }
        }
        list.add(clean);
    }

    public static String formatCleanDeviceName(String rawDevice) {
        if (rawDevice == null || rawDevice.trim().isEmpty()) {
            return PureFPSConfig.isEnglish() ? "System Default" : "Par défaut (Système)";
        }
        String clean = sanitizeIniDeviceName(rawDevice);
        if (clean.isEmpty()) {
            return PureFPSConfig.isEnglish() ? "System Default" : "Par défaut (Système)";
        }
        if (clean.startsWith("OpenAL Soft on ")) {
            clean = clean.substring("OpenAL Soft on ".length()).trim();
        }
        if (clean.length() > 36) {
            clean = clean.substring(0, 33) + "...";
        }
        return clean;
    }

    public static String getCurrentAudioOutputDisplayLabel() {
        String prefix = PureFPSConfig.isEnglish() ? "Audio Output: " : "Sortie Audio : ";
        return prefix + "\u00a7b" + formatCleanDeviceName(PureFPSConfig.audioOutputDevice);
    }

    public static void cycleAudioOutputDevice(net.minecraft.client.Minecraft mc) {
        List<String> devices = listAvailableOutputDevices(!isReloadInProgress());
        List<String> choices = new ArrayList<>(devices.size() + 1);
        choices.add(""); // "" = System Default
        choices.addAll(devices);

        String current = PureFPSConfig.audioOutputDevice != null ? PureFPSConfig.audioOutputDevice.trim() : "";
        int idx = 0;
        for (int i = 0; i < choices.size(); i++) {
            if (choices.get(i).equalsIgnoreCase(current)) {
                idx = i;
                break;
            }
        }
        String nextDevice = choices.get((idx + 1) % choices.size());
        PureFPSConfig.audioOutputDevice = nextDevice;
        PureFPSConfig.save();

        applyBeforeOpenALInit(mc != null ? mc.mcDataDir : new File("."));

        // Voie prioritaire sans coupure ni destruction de sources : alcReopenDeviceSOFT (OpenAL Soft récent)
        if (!isReloadInProgress() && tryReopenCurrentDeviceInPlace(nextDevice)) {
            return;
        }

        // Sinon : rechargement sérialisé + coalescé (jamais deux Sound Library Loader concurrents)
        net.minecraft.client.audio.SoundManager sm = resolveSoundManager(mc);
        if (sm != null) {
            requestSerializedReload(sm);
        }
    }

    private static net.minecraft.client.audio.SoundManager resolveSoundManager(net.minecraft.client.Minecraft mc) {
        if (mc == null || mc.getSoundHandler() == null) {
            return null;
        }
        try {
            for (Field f : net.minecraft.client.audio.SoundHandler.class.getDeclaredFields()) {
                if (net.minecraft.client.audio.SoundManager.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    return (net.minecraft.client.audio.SoundManager) f.get(mc.getSoundHandler());
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
        return null;
    }

    private static void requestSerializedReload(net.minecraft.client.audio.SoundManager sm) {
        if (sm == null || SHUTTING_DOWN.get()) {
            return;
        }
        synchronized (RELOAD_STATE_LOCK) {
            if (loaderThreadRunning || RELOAD_IN_PROGRESS.get()) {
                pendingReloadManager = sm;
                PENDING_RELOAD_SEQ.incrementAndGet();
                pendingReloadEarliestNs = System.nanoTime() + RELOAD_COALESCE_DEBOUNCE_NS;
                pendingReloadDispatched = false;
                return;
            }
        }
        try {
            sm.reloadSoundSystem();
        } catch (Exception | LinkageError ignored) {
            clearReloadInProgressIfIdle();
        }
    }

    /**
     * Tente de réouvrir le périphérique matériel IN-PLACE via l'extension OpenAL Soft
     * {@code ALC_SOFT_reopen_device} ({@code alcReopenDeviceSOFT}), en préservant 100 % du contexte
     * OpenAL, des 72 sources Paulscode et de tous les buffers OGG/UI.
     */
    private static boolean tryReopenCurrentDeviceInPlace(String desiredDevice) {
        String target = sanitizeIniDeviceName(desiredDevice);
        synchronized (DEVICE_SWITCH_LOCK) {
            try {
                if (!MashAudioEngine.isSoundSystemLoaded()
                        || !org.lwjgl.openal.AL.isCreated()
                        || org.lwjgl.openal.AL.getContext() == null) {
                    return false;
                }
                org.lwjgl.openal.ALCdevice currentDev = org.lwjgl.openal.AL.getDevice();
                if (currentDev == null) {
                    return false;
                }
                synchronized (resolveOpenAlSyncLock()) {
                    if (!org.lwjgl.openal.AL.isCreated() || org.lwjgl.openal.AL.getDevice() != currentDev) {
                        return false;
                    }
                    if (!org.lwjgl.openal.ALC10.alcIsExtensionPresent(currentDev, "ALC_SOFT_reopen_device")) {
                        return false;
                    }
                    long devPtr = extractNativeDevicePointer(currentDev);
                    if (devPtr == 0L) {
                        return false;
                    }
                    Function reopenFn = OpenAlSoftReopenBridge.resolveReopenFunction();
                    if (reopenFn == null) {
                        return false;
                    }
                    drainAlErrorsQuietly();
                    int ok;
                    if (target.isEmpty()) {
                        ok = reopenFn.invokeInt(new Object[]{new Pointer(devPtr), null, null});
                    } else {
                        ok = reopenFn.invokeInt(new Object[]{new Pointer(devPtr), target, null});
                        if (ok == 0 && !target.startsWith("OpenAL Soft on ")) {
                            ok = reopenFn.invokeInt(new Object[]{new Pointer(devPtr), "OpenAL Soft on " + target, null});
                        }
                    }
                    try {
                        org.lwjgl.openal.ALC10.alcGetError(currentDev);
                    } catch (Exception | LinkageError ignored) {
                    }
                    drainAlErrorsQuietly();
                    if (ok != 0) {
                        reapplyUnfocusedGainIfNeeded();
                        return true;
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
            return false;
        }
    }

    private static long extractNativeDevicePointer(org.lwjgl.openal.ALCdevice dev) {
        if (dev == null) {
            return 0L;
        }
        try {
            Field f = org.lwjgl.openal.ALCdevice.class.getDeclaredField("device");
            f.setAccessible(true);
            return f.getLong(dev);
        } catch (Exception | LinkageError ignored) {
            return 0L;
        }
    }

    /**
     * Lie le périphérique configuré SANS JAMAIS détruire un contexte OpenAL vivant après LibraryLWJGLOpenAL.init().
     * Utilise uniquement {@code alcReopenDeviceSOFT} si le runtime OpenAL Soft le supporte ; sinon le choix
     * de périphérique est déjà appliqué proprement dès {@code AL.create()} via {@link DeviceAwareOpenALLibrary}.
     */
    public static void ensureOpenALBoundToConfiguredDevice() {
        String target = sanitizeIniDeviceName(PureFPSConfig.audioOutputDevice);
        if (target.isEmpty() || isReloadInProgress() || !MashAudioEngine.isSoundSystemLoaded()) {
            return;
        }
        try {
            if (!org.lwjgl.openal.AL.isCreated() || org.lwjgl.openal.AL.getContext() == null) {
                return;
            }
            org.lwjgl.openal.ALCdevice currentDev = org.lwjgl.openal.AL.getDevice();
            if (currentDev == null) {
                return;
            }
            String currentSpec = "";
            synchronized (resolveOpenAlSyncLock()) {
                if (!org.lwjgl.openal.AL.isCreated() || org.lwjgl.openal.AL.getDevice() != currentDev) {
                    return;
                }
                currentSpec = org.lwjgl.openal.ALC10.alcGetString(currentDev, ALC_ALL_DEVICES_SPECIFIER);
                if (currentSpec == null || currentSpec.isEmpty()) {
                    currentSpec = org.lwjgl.openal.ALC10.alcGetString(currentDev, org.lwjgl.openal.ALC10.ALC_DEVICE_SPECIFIER);
                }
            }
            if (currentSpec != null && (currentSpec.equalsIgnoreCase(target)
                    || currentSpec.toLowerCase(Locale.ROOT).contains(target.toLowerCase(Locale.ROOT)))) {
                return;
            }
            // Jamais de destruction de contexte post-init : uniquement alcReopenDeviceSOFT in-place si supporté.
            tryReopenCurrentDeviceInPlace(target);
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Sous-classe Paulscode de LibraryLWJGLOpenAL qui ouvre directement le périphérique configuré
     * lors de AL.create() AVANT d'allouer les 72 sources/buffers Paulscode, avec repli sûr sur
     * le périphérique par défaut si le casque enregistré est débranché.
     */
    public static final class DeviceAwareOpenALLibrary extends LibraryLWJGLOpenAL {

        public DeviceAwareOpenALLibrary() throws SoundSystemException {
            super();
        }

        public static boolean libraryCompatible() {
            return LibraryLWJGLOpenAL.libraryCompatible();
        }

        public static String getTitle() {
            return LibraryLWJGLOpenAL.getTitle();
        }

        public static String getDescription() {
            return LibraryLWJGLOpenAL.getDescription();
        }

        @Override
        public void init() throws SoundSystemException {
            String target = sanitizeIniDeviceName(PureFPSConfig.audioOutputDevice);
            if (target.isEmpty()) {
                super.init();
                return;
            }
            if (initOnConfiguredDevice(target)) {
                return;
            }
            // Périphérique enregistré indisponible/débranché : nettoyer et basculer sur le défaut système
            cleanupPartialInit();
            super.init();
        }

        private void cleanupPartialInit() {
            try {
                if (this.streamingChannels != null) {
                    this.streamingChannels.clear();
                }
                if (this.normalChannels != null) {
                    this.normalChannels.clear();
                }
            } catch (java.lang.Exception | LinkageError ignored) {
            }
            try {
                if (org.lwjgl.openal.AL.isCreated()) {
                    org.lwjgl.openal.AL.destroy();
                }
            } catch (java.lang.Exception | LinkageError ignored) {
            }
        }

        private boolean initOnConfiguredDevice(String target) {
            boolean created = tryCreateOpenAlOnDevice(target);
            if (!created && !target.startsWith("OpenAL Soft on ")) {
                created = tryCreateOpenAlOnDevice("OpenAL Soft on " + target);
            }
            if (!created) {
                return false;
            }
            try {
                drainAlErrorsQuietly();

                FloatBuffer posBuf = org.lwjgl.BufferUtils.createFloatBuffer(3).put(new float[]{
                        this.listener.position.x,
                        this.listener.position.y,
                        this.listener.position.z
                });
                FloatBuffer oriBuf = org.lwjgl.BufferUtils.createFloatBuffer(6).put(new float[]{
                        this.listener.lookAt.x,
                        this.listener.lookAt.y,
                        this.listener.lookAt.z,
                        this.listener.up.x,
                        this.listener.up.y,
                        this.listener.up.z
                });
                FloatBuffer velBuf = org.lwjgl.BufferUtils.createFloatBuffer(3).put(new float[]{
                        0.0F, 0.0F, 0.0F
                });
                posBuf.flip();
                oriBuf.flip();
                velBuf.flip();

                Field posField = LibraryLWJGLOpenAL.class.getDeclaredField("listenerPositionAL");
                Field oriField = LibraryLWJGLOpenAL.class.getDeclaredField("listenerOrientation");
                Field velField = LibraryLWJGLOpenAL.class.getDeclaredField("listenerVelocity");
                posField.setAccessible(true);
                oriField.setAccessible(true);
                velField.setAccessible(true);
                posField.set(this, posBuf);
                oriField.set(this, oriBuf);
                velField.set(this, velBuf);

                org.lwjgl.openal.AL10.alListener(org.lwjgl.openal.AL10.AL_POSITION, posBuf);
                boolean err = (org.lwjgl.openal.AL10.alGetError() != org.lwjgl.openal.AL10.AL_NO_ERROR);
                org.lwjgl.openal.AL10.alListener(org.lwjgl.openal.AL10.AL_ORIENTATION, oriBuf);
                err |= (org.lwjgl.openal.AL10.alGetError() != org.lwjgl.openal.AL10.AL_NO_ERROR);
                org.lwjgl.openal.AL10.alListener(org.lwjgl.openal.AL10.AL_VELOCITY, velBuf);
                err |= (org.lwjgl.openal.AL10.alGetError() != org.lwjgl.openal.AL10.AL_NO_ERROR);
                org.lwjgl.openal.AL10.alDopplerFactor(SoundSystemConfig.getDopplerFactor());
                err |= (org.lwjgl.openal.AL10.alGetError() != org.lwjgl.openal.AL10.AL_NO_ERROR);
                org.lwjgl.openal.AL10.alDopplerVelocity(SoundSystemConfig.getDopplerVelocity());
                err |= (org.lwjgl.openal.AL10.alGetError() != org.lwjgl.openal.AL10.AL_NO_ERROR);
                if (err) {
                    return false;
                }

                // Allocation des canaux streaming et normaux directement dans le contexte du périphérique choisi
                int numStream = SoundSystemConfig.getNumberStreamingChannels();
                for (int x = 0; x < numStream; x++) {
                    Channel ch = this.createChannel(SoundSystemConfig.TYPE_STREAMING);
                    if (ch == null) {
                        break;
                    }
                    this.streamingChannels.add(ch);
                }
                int numNormal = SoundSystemConfig.getNumberNormalChannels();
                for (int x = 0; x < numNormal; x++) {
                    Channel ch = this.createChannel(SoundSystemConfig.TYPE_NORMAL);
                    if (ch == null) {
                        break;
                    }
                    this.normalChannels.add(ch);
                }
                if (this.normalChannels.size() < 2) {
                    return false;
                }

                ChannelLWJGLOpenAL testChan = (ChannelLWJGLOpenAL) this.normalChannels.get(1);
                org.lwjgl.openal.AL10.alSourcef(testChan.ALSource.get(0), org.lwjgl.openal.AL10.AL_PITCH, 1.0F);
                boolean pitchOk = (org.lwjgl.openal.AL10.alGetError() == org.lwjgl.openal.AL10.AL_NO_ERROR);
                Method pitchMethod = LibraryLWJGLOpenAL.class.getDeclaredMethod("alPitchSupported", boolean.class, boolean.class);
                pitchMethod.setAccessible(true);
                pitchMethod.invoke(null, Boolean.TRUE, Boolean.valueOf(pitchOk));
                drainAlErrorsQuietly();
                return pitchOk;
            } catch (java.lang.Exception | LinkageError ignored) {
                return false;
            }
        }

        private static boolean tryCreateOpenAlOnDevice(String deviceName) {
            try {
                if (org.lwjgl.openal.AL.isCreated()) {
                    return false;
                }
                org.lwjgl.openal.AL.create(deviceName, 44100, 60, false);
                return org.lwjgl.openal.AL.isCreated() && org.lwjgl.openal.AL.getContext() != null;
            } catch (java.lang.Exception | LinkageError ignored) {
                try {
                    if (org.lwjgl.openal.AL.isCreated()) {
                        org.lwjgl.openal.AL.destroy();
                    }
                } catch (java.lang.Exception | LinkageError ignored2) {
                }
                return false;
            }
        }
    }

    private static final class OpenAlSoftReopenBridge {
        public interface Win32KernelModule extends Library {
            Pointer GetModuleHandleW(WString lpModuleName);
            Pointer GetProcAddress(Pointer hModule, String lpProcName);
        }

        private static Win32KernelModule kernelMod;
        private static boolean lookupAttempted = false;
        private static Function cachedReopenFn = null;

        static synchronized Function resolveReopenFunction() {
            if (lookupAttempted) {
                return cachedReopenFn;
            }
            lookupAttempted = true;
            try {
                if (IS_WINDOWS) {
                    if (kernelMod == null) {
                        kernelMod = (Win32KernelModule) Native.loadLibrary("kernel32", Win32KernelModule.class);
                    }
                    if (kernelMod != null) {
                        Pointer hMod = kernelMod.GetModuleHandleW(new WString("OpenAL64.dll"));
                        if (hMod == null) {
                            hMod = kernelMod.GetModuleHandleW(new WString("OpenAL32.dll"));
                        }
                        if (hMod != null) {
                            Pointer fnPtr = kernelMod.GetProcAddress(hMod, "alcReopenDeviceSOFT");
                            if (fnPtr != null) {
                                cachedReopenFn = Function.getFunction(fnPtr);
                            }
                        }
                    }
                } else {
                    NativeLibrary lib = NativeLibrary.getInstance("openal");
                    cachedReopenFn = lib.getFunction("alcReopenDeviceSOFT");
                }
            } catch (Exception | LinkageError ignored) {
                cachedReopenFn = null;
            }
            return cachedReopenFn;
        }
    }

    private static final class Win32EnvBridge {
        public interface Win32KernelEnv extends Library {
            boolean SetEnvironmentVariableW(WString lpName, WString lpValue);
        }

        public interface Win32CrtEnv extends Library {
            int _wputenv(WString envString);
        }

        private static Win32KernelEnv kernelEnvLib;
        private static boolean kernelEnvFailed = false;
        private static Win32CrtEnv msvcrtEnvLib;
        private static boolean msvcrtEnvFailed = false;
        private static Win32CrtEnv ucrtEnvLib;
        private static boolean ucrtEnvFailed = false;

        static synchronized void setProcessEnv(String absPath, String preferredDevice) {
            String existingDrivers = System.getenv("ALSOFT_DRIVERS");
            boolean setDrivers = (existingDrivers == null || existingDrivers.trim().isEmpty());
            boolean hasPrefDev = (preferredDevice != null && !preferredDevice.isEmpty());

            if (!kernelEnvFailed) {
                try {
                    if (kernelEnvLib == null) {
                        kernelEnvLib = (Win32KernelEnv) Native.loadLibrary("kernel32", Win32KernelEnv.class);
                    }
                    if (kernelEnvLib != null) {
                        kernelEnvLib.SetEnvironmentVariableW(new WString("ALSOFT_CONF"), new WString(absPath));
                        if (setDrivers) {
                            kernelEnvLib.SetEnvironmentVariableW(new WString("ALSOFT_DRIVERS"), new WString("mmdevapi,dsound"));
                        }
                        kernelEnvLib.SetEnvironmentVariableW(
                                new WString("ALSOFT_DEFAULT_DEVICE"),
                                hasPrefDev ? new WString(preferredDevice) : null
                        );
                    }
                } catch (Exception | LinkageError t) {
                    kernelEnvFailed = true;
                }
            }

            applyCrtEnv("msvcrt", absPath, setDrivers, preferredDevice, hasPrefDev);
            applyCrtEnv("ucrtbase", absPath, setDrivers, preferredDevice, hasPrefDev);
        }

        private static void applyCrtEnv(
                String crtName,
                String absPath,
                boolean setDrivers,
                String preferredDevice,
                boolean hasPrefDev
        ) {
            boolean isMsvcrt = "msvcrt".equals(crtName);
            if (isMsvcrt ? msvcrtEnvFailed : ucrtEnvFailed) {
                return;
            }
            try {
                Win32CrtEnv crt = isMsvcrt ? msvcrtEnvLib : ucrtEnvLib;
                if (crt == null) {
                    crt = (Win32CrtEnv) Native.loadLibrary(crtName, Win32CrtEnv.class);
                    if (isMsvcrt) {
                        msvcrtEnvLib = crt;
                    } else {
                        ucrtEnvLib = crt;
                    }
                }
                if (crt != null) {
                    crt._wputenv(new WString("ALSOFT_CONF=" + absPath));
                    if (setDrivers) {
                        crt._wputenv(new WString("ALSOFT_DRIVERS=mmdevapi,dsound"));
                    }
                    crt._wputenv(new WString("ALSOFT_DEFAULT_DEVICE=" + (hasPrefDev ? preferredDevice : "")));
                }
            } catch (Exception | LinkageError t) {
                if (isMsvcrt) {
                    msvcrtEnvFailed = true;
                } else {
                    ucrtEnvFailed = true;
                }
            }
        }
    }

    private static void advanceSoundTickLocked(int playTime) {
        if (playTime != currentSoundTick) {
            currentSoundTick = playTime;
            soundTickEpoch++;
            if (soundTickEpoch == 0 || perTickSoundCounts.size() > 256) {
                perTickSoundCounts.clear();
            }
        }
    }

    private static void advanceMonotonicBucketLocked(long bucket) {
        if (bucket != currentMonotonicBucket) {
            currentMonotonicBucket = bucket;
            monotonicEpoch++;
            if (monotonicEpoch == 0 || perWindowSoundCounts.size() > 256) {
                perWindowSoundCounts.clear();
            }
        }
    }

    public static void onSoundTick(int playTime) {
        synchronized (LIMITER_LOCK) {
            advanceSoundTickLocked(playTime);
        }
    }

    public static void resetLimiterState() {
        synchronized (LIMITER_LOCK) {
            currentSoundTick = Integer.MIN_VALUE;
            soundTickEpoch++;
            perTickSoundCounts.clear();
            currentMonotonicBucket = Long.MIN_VALUE;
            monotonicEpoch++;
            perWindowSoundCounts.clear();
        }
    }

    /**
     * Plafonne le nombre d'instances identiques lancées durant le même tick client afin d'empêcher
     * la file FIFO CommandQueue de Paulscode de prendre du retard lors de grosses explosions.
     */
    public static boolean allowSoundOnTick(int playTime, String soundLocation, int maxSamePerTick) {
        if (soundLocation == null || soundLocation.isEmpty() || maxSamePerTick <= 0) {
            return true;
        }
        synchronized (LIMITER_LOCK) {
            advanceSoundTickLocked(playTime);
            int epoch = soundTickEpoch;
            int[] state = perTickSoundCounts.get(soundLocation);
            if (state == null) {
                if (perTickSoundCounts.size() >= MAX_TRACKED_SOUNDS_PER_TICK) {
                    return false;
                }
                perTickSoundCounts.put(soundLocation, new int[]{epoch, 1});
                return true;
            }
            if (state[0] != epoch) {
                state[0] = epoch;
                state[1] = 1;
                return true;
            }
            if (state[1] >= maxSamePerTick) {
                return false;
            }
            state[1]++;
            return true;
        }
    }

    /**
     * Plafonne les rafales sur une fenêtre monotone de 50 ms (équivalent 1 tick) basée sur
     * {@link System#nanoTime()}, afin que le limiteur ne gèle jamais lorsque le jeu est en pause.
     */
    public static boolean allowSoundOnMonotonicWindow(long nowNs, String soundLocation, int maxSamePerWindow) {
        if (soundLocation == null || soundLocation.isEmpty() || maxSamePerWindow <= 0) {
            return true;
        }
        long elapsedNs = nowNs - MONOTONIC_ORIGIN_NS;
        long bucket = elapsedNs >= 0L ? (elapsedNs / MONOTONIC_BUCKET_NS) : ((elapsedNs / MONOTONIC_BUCKET_NS) - 1L);
        synchronized (LIMITER_LOCK) {
            advanceMonotonicBucketLocked(bucket);
            int epoch = monotonicEpoch;
            int[] state = perWindowSoundCounts.get(soundLocation);
            if (state == null) {
                if (perWindowSoundCounts.size() >= MAX_TRACKED_SOUNDS_PER_TICK) {
                    return false;
                }
                perWindowSoundCounts.put(soundLocation, new int[]{epoch, 1});
                return true;
            }
            if (state[0] != epoch) {
                state[0] = epoch;
                state[1] = 1;
                return true;
            }
            if (state[1] >= maxSamePerWindow) {
                return false;
            }
            state[1]++;
            return true;
        }
    }

    public static boolean shouldAllowGameSound(int playTime, String soundLocation, boolean repeating) {
        if (repeating || !PureFPSConfig.enabled || !MashFlags.soundLimiterEnabled) {
            return true;
        }
        return allowSoundOnTick(playTime, soundLocation, MashFlags.soundLimiterMaxSame);
    }

    public static boolean shouldAllowGameSoundMonotonic(String soundLocation, boolean repeating) {
        if (repeating || !PureFPSConfig.enabled || !MashFlags.soundLimiterEnabled) {
            return true;
        }
        return allowSoundOnMonotonicWindow(System.nanoTime(), soundLocation, MashFlags.soundLimiterMaxSame);
    }

    /**
     * Calcule le multiplicateur de volume des modules audio MashClient sans aucune allocation ni HashMap.get,
     * strictement borné dans {@code [0.0f, 1.0f]} avec garde {@code NaN}/{@code ±Infinity}.
     */
    public static float computeModuleVolumeScale(String soundPath) {
        if (!PureFPSConfig.enabled || soundPath == null || soundPath.isEmpty()) {
            return 1.0F;
        }
        String path = stripMinecraftDomain(soundPath);
        float scale = 1.0F;
        if (path.startsWith("step.") && dev.purefps.module.MashFlags.footstepVolEnabled) {
            scale *= dev.purefps.module.MashFlags.footstepVolScale;
        } else if (path.startsWith("portal.") && dev.purefps.module.MashFlags.portalSoundMuteEnabled) {
            scale *= dev.purefps.module.MashFlags.portalSoundVolScale;
        } else if ((path.startsWith("mob.enderdragon.") || path.startsWith("mob.wither."))
                && dev.purefps.module.MashFlags.witherDragonMuteEnabled) {
            scale *= dev.purefps.module.MashFlags.witherDragonVolScale;
        } else if (path.startsWith("fireworks.") && dev.purefps.module.MashFlags.mysteryDustMuteEnabled) {
            scale *= dev.purefps.module.MashFlags.mysteryDustVolScale;
        }
        return clamp01(scale);
    }

    /**
     * Calcule le multiplicateur de hauteur (pitch) pour pvp_sound_hit_confirm en O(1),
     * borné dans {@code [0.5f, 2.0f]} avec garde {@code NaN}/{@code ±Infinity}.
     */
    public static float computeModulePitchScale(String soundPath) {
        if (!PureFPSConfig.enabled || !dev.purefps.module.MashFlags.hitConfirmSoundEnabled
                || soundPath == null || soundPath.isEmpty()) {
            return 1.0F;
        }
        String path = stripMinecraftDomain(soundPath);
        if (path.equals("random.successful_hit")
                || path.startsWith("game.player.hurt")
                || path.startsWith("game.neutral.hurt")
                || path.equals("random.bowhit")) {
            return clampPitch(dev.purefps.module.MashFlags.hitConfirmPitch);
        }
        return 1.0F;
    }

    private static String stripMinecraftDomain(String s) {
        return s.startsWith("minecraft:") ? s.substring(10) : s;
    }

    /**
     * Borne un volume dans {@code [0.0f, 1.0f]} en rejetant {@code NaN} et {@code ±Infinity}.
     */
    public static float clamp01(float v) {
        if (Float.isNaN(v) || v <= 0.0F) {
            return 0.0F;
        }
        if (v == Float.POSITIVE_INFINITY || v >= 1.0F) {
            return 1.0F;
        }
        return v;
    }

    private static float clampPitch(float v) {
        if (Float.isNaN(v)) {
            return 1.0F;
        }
        if (v == Float.NEGATIVE_INFINITY || v <= 0.5F) {
            return 0.5F;
        }
        if (v == Float.POSITIVE_INFINITY || v >= 2.0F) {
            return 2.0F;
        }
        return v;
    }
}
