package dev.purefps.client.audio;

import dev.purefps.config.PureFPSConfig;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;

import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.Clip;
import javax.sound.sampled.FloatControl;
import javax.sound.sampled.LineEvent;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReferenceArray;

/**
 * Moteur audio zéro latence MashClient 4.4.6 :
 * - Dès que le contexte OpenAL (WASAPI mmdevapi basse latence) est actif, joue tous les effets UI
 *   et l'ambiance du Trou Noir directement via des tampons matériels OpenAL 2D pré-chargés (< 0.05 ms,
 *   zéro ouverture de ligne DirectSound, session audio unique partagée avec Minecraft pour Discord).
 * - Pendant les toutes premières millisecondes du démarrage (avant AL.create()), bascule proprement
 *   sur un repli léger pré-synthétisé puis libère toute ligne JavaSound dès qu'OpenAL prend le relais.
 * - Sécurisé contre les fuites de lignes/threads (Clip/Executor bornés), les machines headless sans
 *   périphérique audio, les accès concurrents et les valeurs de volume NaN/Infinity.
 */
public final class MashAudioEngine {

    private static final int SAMPLE_RATE_HZ = 44100;
    private static final float SAMPLE_RATE = 44100.0F;
    private static final double TWO_PI = 2.0 * Math.PI;
    private static final double TWO_PI_OVER_SR = TWO_PI / SAMPLE_RATE;
    private static final double INV_SR = 1.0 / SAMPLE_RATE;
    private static final double INV_TWO_PI = 1.0 / TWO_PI;
    private static final AudioFormat STEREO_16 = new AudioFormat(SAMPLE_RATE, 16, 2, true, false);

    private static final int CLIP_HOVER = 0;
    private static final int CLIP_CLICK = 1;
    private static final int CLIP_TOGGLE_ON = 2;
    private static final int CLIP_TOGGLE_OFF = 3;
    private static final int CLIP_MENU_OPEN = 4;
    private static final int CLIP_JOIN = 5;
    private static final int CLIP_EMERGENCE = 6;
    private static final int CLIP_AMBIENT_LOOP = 7;
    private static final int CLIP_MENU_CLOSE = 8;
    private static final int CLIP_COUNT = 9;
    private static final long HOVER_COOLDOWN_NS = 75_000_000L;
    private static final int UI_SOURCE_POOL_SIZE = 6;
    private static final int MAX_FALLBACK_ONESHOTS = 4;
    private static final int AUDIO_QUEUE_CAPACITY = 64;
    private static final long FALLBACK_RETRY_COOLDOWN_NS = 10_000_000_000L;

    private static final Object BAKE_INTERACTIVE_LOCK = new Object();
    private static final Object BAKE_AMBIENT_LOCK = new Object();
    private static final Object OPENAL_LOCK = new Object();
    private static final Object FALLBACK_CLIP_LOCK = new Object();

    private static final AtomicBoolean INIT_STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean EMERGENCE_PLAYED = new AtomicBoolean(false);
    private static final AtomicBoolean SHUTTING_DOWN = new AtomicBoolean(false);
    private static final AtomicLong LAST_HOVER_NS = new AtomicLong(0L);
    private static final AtomicReferenceArray<byte[]> PCM_CLIPS = new AtomicReferenceArray<>(CLIP_COUNT);

    private static final int[] alBuffers = new int[CLIP_COUNT];
    private static final int[] alUiSources = new int[UI_SOURCE_POOL_SIZE];
    private static int alUiRoundRobin = 0;
    private static int alAmbientSource = 0;

    private static volatile float masterVolume = 1.0F;
    private static volatile boolean unfocusedMuted = false;
    private static volatile boolean soundSystemLoaded = false;
    private static volatile boolean openAlReloading = false;
    private static volatile boolean menuAmbientDesired = false;
    private static volatile boolean menuAmbientLastDispatched = false;
    private static volatile boolean alAmbientPlaying = false;
    private static volatile long fallbackUnavailableUntilNs = 0L;
    private static Clip activeAmbientClip = null;
    private static final Set<Clip> ACTIVE_FALLBACK_ONESHOTS = new LinkedHashSet<>(MAX_FALLBACK_ONESHOTS + 2);

    private static final ExecutorService AUDIO_EXEC = createAudioExecutor();

    static {
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
                @Override
                public void run() {
                    SHUTTING_DOWN.set(true);
                    menuAmbientDesired = false;
                    menuAmbientLastDispatched = false;
                    closeAllFallbackClips();
                    AUDIO_EXEC.shutdownNow();
                }
            }, "MashClient-Audio-Shutdown"));
        } catch (Exception | LinkageError ignored) {
        }
    }

    private MashAudioEngine() {
    }

    private static ExecutorService createAudioExecutor() {
        ThreadFactory factory = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "MashClient-Audio");
                t.setDaemon(true);
                t.setPriority(Math.min(Thread.MAX_PRIORITY, Thread.NORM_PRIORITY + 1));
                return t;
            }
        };
        return new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(AUDIO_QUEUE_CAPACITY),
                factory,
                new ThreadPoolExecutor.DiscardPolicy()
        );
    }

    private static boolean submitAudioTask(Runnable task) {
        if (task == null || SHUTTING_DOWN.get() || AUDIO_EXEC.isShutdown()) {
            return false;
        }
        try {
            AUDIO_EXEC.execute(task);
            return true;
        } catch (RejectedExecutionException ignored) {
            return false;
        }
    }

    /**
     * Borne un volume linéaire dans {@code [0.0f, 1.0f]} en protégeant contre {@code NaN} et {@code ±Infinity}.
     */
    public static float clampVolume(float volume) {
        if (Float.isNaN(volume) || volume <= 0.0F) {
            return 0.0F;
        }
        if (volume == Float.POSITIVE_INFINITY || volume >= 1.0F) {
            return 1.0F;
        }
        return volume;
    }

    public static float getMasterVolume() {
        return clampVolume(masterVolume);
    }

    public static boolean isSoundSystemLoaded() {
        return soundSystemLoaded;
    }

    public static void setSoundSystemLoaded(boolean loaded) {
        soundSystemLoaded = loaded;
        if (loaded) {
            openAlReloading = false;
        }
    }

    public static void setOpenALReloading(boolean reloading) {
        openAlReloading = reloading;
        if (reloading) {
            soundSystemLoaded = false;
        }
    }

    public static boolean isUnfocusedMuted() {
        return unfocusedMuted;
    }

    private static boolean isEffectivelyMuted() {
        return unfocusedMuted || getMasterVolume() <= 0.0F;
    }

    private static float getEffectiveFallbackVolume() {
        return unfocusedMuted ? 0.0F : getMasterVolume();
    }

    private static Object resolveOpenAlSyncLock() {
        try {
            Object lock = paulscode.sound.SoundSystemConfig.THREAD_SYNC;
            if (lock != null) {
                return lock;
            }
        } catch (Exception | LinkageError ignored) {
        }
        return OPENAL_LOCK;
    }

    private static void drainAlErrorsQuietly() {
        try {
            for (int i = 0; i < 8; i++) {
                if (AL10.alGetError() == AL10.AL_NO_ERROR) {
                    break;
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Coupe ou rétablit proprement MashAudioEngine lors de la perte/reprise de focus fenêtre,
     * sans altérer le masterVolume stocké ni les paramètres Minecraft.
     */
    public static void setUnfocusedMuted(boolean muted) {
        boolean prev = unfocusedMuted;
        unfocusedMuted = muted;
        if (prev == muted) {
            return;
        }
        syncActiveSourceGains();
    }

    public static void setMasterVolume(float volume) {
        float prev = masterVolume;
        float clamped = clampVolume(volume);
        masterVolume = clamped;
        boolean muteEdge = (prev <= 0.0F) != (clamped <= 0.0F);
        if (muteEdge) {
            syncActiveSourceGains();
        } else {
            // Sur OpenAL, AL_LISTENER.AL_GAIN applique déjà masterVolume linéairement (pas de double masterVolume²).
            // Seul le repli JavaSound a besoin d'une mise à jour continue du gain linéaire.
            float fallbackVol = getEffectiveFallbackVolume();
            synchronized (FALLBACK_CLIP_LOCK) {
                applyClipGainQuietly(activeAmbientClip, fallbackVol);
                for (Clip c : ACTIVE_FALLBACK_ONESHOTS) {
                    applyClipGainQuietly(c, fallbackVol);
                }
            }
        }
    }

    private static void syncActiveSourceGains() {
        float openAlSourceGain = isEffectivelyMuted() ? 0.0F : 1.0F;
        if (isOpenALReady()) {
            synchronized (resolveOpenAlSyncLock()) {
                synchronized (OPENAL_LOCK) {
                    if (isOpenALReady()) {
                        drainAlErrorsQuietly();
                        try {
                            if (alAmbientSource != 0) {
                                try {
                                    if (AL10.alIsSource(alAmbientSource)) {
                                        AL10.alSourcef(alAmbientSource, AL10.AL_GAIN, openAlSourceGain);
                                    }
                                } catch (Exception | LinkageError ignored) {
                                }
                            }
                            for (int i = 0; i < UI_SOURCE_POOL_SIZE; i++) {
                                int src = alUiSources[i];
                                if (src != 0) {
                                    try {
                                        if (AL10.alIsSource(src)
                                                && AL10.alGetSourcei(src, AL10.AL_SOURCE_STATE) == AL10.AL_PLAYING) {
                                            AL10.alSourcef(src, AL10.AL_GAIN, openAlSourceGain);
                                        }
                                    } catch (Exception | LinkageError ignored) {
                                    }
                                }
                            }
                        } finally {
                            drainAlErrorsQuietly();
                        }
                    }
                }
            }
        }
        float fallbackVol = getEffectiveFallbackVolume();
        synchronized (FALLBACK_CLIP_LOCK) {
            applyClipGainQuietly(activeAmbientClip, fallbackVol);
            for (Clip c : ACTIVE_FALLBACK_ONESHOTS) {
                applyClipGainQuietly(c, fallbackVol);
            }
        }
    }

    public static void ensurePrewarmed() {
        if (SHUTTING_DOWN.get()) {
            return;
        }
        if (INIT_STARTED.compareAndSet(false, true)) {
            if (!submitAudioTask(new Runnable() {
                @Override
                public void run() {
                    bakeInteractiveClips();
                    bakeAmbientLoopIfNeeded();
                }
            })) {
                INIT_STARTED.set(false);
            }
        }
    }

    public static void resetBootState() {
        EMERGENCE_PLAYED.set(false);
        ensurePrewarmed();
    }

    /**
     * Arrête immédiatement toute boucle ambiante (OpenAL et JavaSound) lors d'une déconnexion
     * ou d'un changement de monde, sans fermer le moteur pour le reste de la session.
     */
    public static void stopAmbient() {
        menuAmbientDesired = false;
        menuAmbientLastDispatched = false;
        stopOpenALAmbientImmediate();
        closeFallbackAmbientClip();
    }

    /**
     * Arrêt propre complet du moteur audio (fermeture du client) : idempotent, libère OpenAL,
     * toutes les lignes JavaSound actives et interrompt les executors audio.
     */
    public static void shutdown() {
        if (!SHUTTING_DOWN.compareAndSet(false, true)) {
            return;
        }
        menuAmbientDesired = false;
        menuAmbientLastDispatched = false;
        unfocusedMuted = false;
        openAlReloading = true;
        onOpenALUnloading();
        closeAllFallbackClips();
        AUDIO_EXEC.shutdownNow();
        LowLatencyAudioConfigurator.shutdown();
    }

    private static boolean isOpenALContextAlive() {
        try {
            return AL.isCreated() && AL.getContext() != null;
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static boolean isOpenALReady() {
        if (SHUTTING_DOWN.get() || !soundSystemLoaded || openAlReloading) {
            return false;
        }
        return isOpenALContextAlive();
    }

    private static boolean isAmbientAudioAllowed() {
        return PureFPSConfig.enabled
                && PureFPSConfig.sfxEnabled
                && PureFPSConfig.blackHoleMenuSound
                && !isEffectivelyMuted();
    }

    private static void deleteSourceQuietly(int src) {
        if (src == 0) {
            return;
        }
        try {
            if (AL10.alIsSource(src)) {
                AL10.alSourceStop(src);
                AL10.alSourcei(src, AL10.AL_BUFFER, 0);
                AL10.alDeleteSources(src);
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Appelé par MixinSoundManager juste avant le déchargement/rechargement OpenAL (F3+T / pack de ressources)
     * afin de purger proprement les identifiants de tampons et sources OpenAL avant AL.destroy().
     */
    public static void onOpenALUnloading() {
        soundSystemLoaded = false;
        synchronized (resolveOpenAlSyncLock()) {
            synchronized (OPENAL_LOCK) {
                soundSystemLoaded = false;
                if (isOpenALContextAlive()) {
                    drainAlErrorsQuietly();
                    try {
                        for (int i = 0; i < UI_SOURCE_POOL_SIZE; i++) {
                            deleteSourceQuietly(alUiSources[i]);
                        }
                        deleteSourceQuietly(alAmbientSource);
                        for (int i = 0; i < CLIP_COUNT; i++) {
                            int buf = alBuffers[i];
                            if (buf != 0) {
                                try {
                                    if (AL10.alIsBuffer(buf)) {
                                        AL10.alDeleteBuffers(buf);
                                    }
                                } catch (Exception | LinkageError ignored) {
                                }
                            }
                        }
                    } finally {
                        drainAlErrorsQuietly();
                    }
                }
                Arrays.fill(alUiSources, 0);
                Arrays.fill(alBuffers, 0);
                alAmbientSource = 0;
                alUiRoundRobin = 0;
                alAmbientPlaying = false;
                menuAmbientLastDispatched = false;
            }
        }
        closeAllFallbackClips();
    }

    /**
     * Appelé sur le thread client dès que SoundManager a démarré OpenAL : ferme immédiatement toute boucle
     * JavaSound résiduelle et bascule l'ambiance sur OpenAL 2D depuis le thread client.
     */
    public static void migrateToOpenALIfReady() {
        if (SHUTTING_DOWN.get() || !isOpenALReady()) {
            return;
        }
        if (!submitAudioTask(MashAudioEngine::closeFallbackAmbientClip)) {
            closeFallbackAmbientClip();
        }
        byte[] data = PCM_CLIPS.get(CLIP_AMBIENT_LOOP);
        if (menuAmbientDesired && isAmbientAudioAllowed() && data != null && !alAmbientPlaying) {
            startOpenALAmbientImmediate(data);
        }
    }

    /**
     * Pilote la boucle sonore gravitationnelle du Trou Noir sur le menu principal.
     * Zéro allocation par frame : tous les appels OpenAL s'exécutent sur le thread client.
     */
    public static void updateMenuAmbientLoop(boolean onBlackHoleMenu) {
        boolean shouldPlay = !SHUTTING_DOWN.get() && onBlackHoleMenu && isAmbientAudioAllowed();
        menuAmbientDesired = shouldPlay;

        if (!shouldPlay) {
            if (alAmbientPlaying) {
                stopOpenALAmbientImmediate();
            }
            if (menuAmbientLastDispatched) {
                menuAmbientLastDispatched = false;
                if (!submitAudioTask(MashAudioEngine::closeFallbackAmbientClip)) {
                    closeFallbackAmbientClip();
                }
            }
            return;
        }

        ensurePrewarmed();
        if (isOpenALReady()) {
            if (menuAmbientLastDispatched) {
                menuAmbientLastDispatched = false;
                if (!submitAudioTask(MashAudioEngine::closeFallbackAmbientClip)) {
                    closeFallbackAmbientClip();
                }
            }
            if (!alAmbientPlaying) {
                byte[] data = PCM_CLIPS.get(CLIP_AMBIENT_LOOP);
                if (data != null) {
                    startOpenALAmbientImmediate(data);
                }
            }
            return;
        }

        if (!menuAmbientLastDispatched && isFallbackAudioAvailable()) {
            menuAmbientLastDispatched = true;
            if (!submitAudioTask(MashAudioEngine::syncFallbackAmbientPlayback)) {
                menuAmbientLastDispatched = false;
            }
        }
    }

    private static boolean isFallbackAudioAvailable() {
        long until = fallbackUnavailableUntilNs;
        return until == 0L || (System.nanoTime() - until) >= 0L;
    }

    private static void markFallbackAudioTemporarilyUnavailable() {
        fallbackUnavailableUntilNs = System.nanoTime() + FALLBACK_RETRY_COOLDOWN_NS;
    }

    private static void stopOpenALAmbientImmediate() {
        if (!alAmbientPlaying && alAmbientSource == 0) {
            return;
        }
        synchronized (resolveOpenAlSyncLock()) {
            synchronized (OPENAL_LOCK) {
                alAmbientPlaying = false;
                if (alAmbientSource != 0 && isOpenALReady()) {
                    drainAlErrorsQuietly();
                    try {
                        if (AL10.alIsSource(alAmbientSource)) {
                            AL10.alSourceStop(alAmbientSource);
                        }
                    } catch (Exception | LinkageError ignored) {
                    } finally {
                        drainAlErrorsQuietly();
                    }
                }
            }
        }
    }

    private static void closeClipQuietly(Clip clip) {
        if (clip == null) {
            return;
        }
        try {
            clip.stop();
        } catch (Exception | LinkageError ignored) {
        }
        try {
            clip.close();
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void closeFallbackAmbientClip() {
        Clip toClose;
        synchronized (FALLBACK_CLIP_LOCK) {
            toClose = activeAmbientClip;
            activeAmbientClip = null;
        }
        closeClipQuietly(toClose);
    }

    private static void closeAllFallbackClips() {
        Clip ambientToClose;
        Clip[] oneshotsToClose;
        synchronized (FALLBACK_CLIP_LOCK) {
            ambientToClose = activeAmbientClip;
            activeAmbientClip = null;
            if (ACTIVE_FALLBACK_ONESHOTS.isEmpty()) {
                oneshotsToClose = null;
            } else {
                oneshotsToClose = ACTIVE_FALLBACK_ONESHOTS.toArray(new Clip[ACTIVE_FALLBACK_ONESHOTS.size()]);
                ACTIVE_FALLBACK_ONESHOTS.clear();
            }
        }
        closeClipQuietly(ambientToClose);
        if (oneshotsToClose != null) {
            for (Clip c : oneshotsToClose) {
                closeClipQuietly(c);
            }
        }
    }

    private static void applyClipGainQuietly(Clip clip, float linearVolume) {
        if (clip == null) {
            return;
        }
        try {
            if (!clip.isOpen() || !clip.isControlSupported(FloatControl.Type.MASTER_GAIN)) {
                return;
            }
            FloatControl gain = (FloatControl) clip.getControl(FloatControl.Type.MASTER_GAIN);
            float vol = clampVolume(linearVolume);
            float db = (vol <= 0.0001F) ? gain.getMinimum() : (float) (20.0D * Math.log10(vol));
            if (!Float.isFinite(db)) {
                db = gain.getMinimum();
            }
            db = Math.max(gain.getMinimum(), Math.min(gain.getMaximum(), db));
            gain.setValue(db);
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void syncFallbackAmbientPlayback() {
        if (SHUTTING_DOWN.get() || !menuAmbientDesired || !isAmbientAudioAllowed() || isOpenALReady()) {
            closeFallbackAmbientClip();
            return;
        }
        if (!isFallbackAudioAvailable()) {
            menuAmbientLastDispatched = false;
            return;
        }
        if (PCM_CLIPS.get(CLIP_AMBIENT_LOOP) == null) {
            bakeAmbientLoopIfNeeded();
        }
        byte[] data = PCM_CLIPS.get(CLIP_AMBIENT_LOOP);
        if (data == null || data.length == 0 || isOpenALReady() || SHUTTING_DOWN.get() || !menuAmbientDesired) {
            closeFallbackAmbientClip();
            return;
        }
        synchronized (FALLBACK_CLIP_LOCK) {
            if (activeAmbientClip != null && activeAmbientClip.isOpen() && activeAmbientClip.isRunning()) {
                applyClipGainQuietly(activeAmbientClip, getEffectiveFallbackVolume());
                return;
            }
        }
        closeFallbackAmbientClip();
        Clip clip = null;
        try {
            clip = AudioSystem.getClip();
            clip.open(STEREO_16, data, 0, data.length);
            applyClipGainQuietly(clip, getEffectiveFallbackVolume());
            synchronized (FALLBACK_CLIP_LOCK) {
                if (SHUTTING_DOWN.get() || !menuAmbientDesired || !isAmbientAudioAllowed() || isOpenALReady()) {
                    closeClipQuietly(clip);
                    return;
                }
                activeAmbientClip = clip;
                clip.loop(Clip.LOOP_CONTINUOUSLY);
            }
        } catch (Exception | LinkageError ignored) {
            closeClipQuietly(clip);
            menuAmbientLastDispatched = false;
            markFallbackAudioTemporarilyUnavailable();
        }
    }

    private static boolean startOpenALAmbientImmediate(byte[] pcm) {
        if (pcm == null || pcm.length == 0 || SHUTTING_DOWN.get() || isEffectivelyMuted()) {
            return false;
        }
        synchronized (resolveOpenAlSyncLock()) {
            synchronized (OPENAL_LOCK) {
                if (!isOpenALReady() || isEffectivelyMuted()) {
                    alAmbientPlaying = false;
                    return false;
                }
                drainAlErrorsQuietly();
                try {
                    int buf = ensureOpenALBufferLocked(CLIP_AMBIENT_LOOP, pcm);
                    if (buf == 0) {
                        alAmbientPlaying = false;
                        return false;
                    }
                    if (alAmbientSource == 0 || !AL10.alIsSource(alAmbientSource)) {
                        alAmbientSource = AL10.alGenSources();
                        if (alAmbientSource == 0) {
                            alAmbientPlaying = false;
                            return false;
                        }
                        configure2DSourceLocked(alAmbientSource, true);
                    }
                    // AL_LISTENER.AL_GAIN applique déjà masterVolume linéairement : source à 1.0F (pas de masterVolume²)
                    AL10.alSourcef(alAmbientSource, AL10.AL_GAIN, 1.0F);
                    if (AL10.alGetSourcei(alAmbientSource, AL10.AL_SOURCE_STATE) == AL10.AL_PLAYING) {
                        alAmbientPlaying = true;
                        return true;
                    }
                    AL10.alSourceStop(alAmbientSource);
                    AL10.alSourcei(alAmbientSource, AL10.AL_BUFFER, buf);
                    AL10.alSourcei(alAmbientSource, AL10.AL_LOOPING, AL10.AL_TRUE);
                    AL10.alSourcePlay(alAmbientSource);
                    alAmbientPlaying = true;
                    return true;
                } catch (Exception | LinkageError ignored) {
                    alAmbientPlaying = false;
                    return false;
                } finally {
                    drainAlErrorsQuietly();
                }
            }
        }
    }

    private static void playOneShot(final int clipIdx) {
        if (SHUTTING_DOWN.get() || !PureFPSConfig.sfxEnabled || isEffectivelyMuted()) {
            return;
        }
        if (clipIdx < 0 || clipIdx >= CLIP_COUNT) {
            return;
        }
        ensurePrewarmed();
        byte[] data = PCM_CLIPS.get(clipIdx);
        if (data != null && isOpenALReady() && playOpenALOneShotImmediate(clipIdx, data)) {
            return;
        }
        submitAudioTask(new Runnable() {
            @Override
            public void run() {
                if (SHUTTING_DOWN.get()) {
                    return;
                }
                if (PCM_CLIPS.get(clipIdx) == null) {
                    bakeInteractiveClips();
                }
                dispatchOneShotAfterBake(clipIdx, PCM_CLIPS.get(clipIdx));
            }
        });
    }

    public static void playBlackHoleEmergenceOnce() {
        if (SHUTTING_DOWN.get()
                || !PureFPSConfig.enabled
                || !PureFPSConfig.sfxEnabled
                || !PureFPSConfig.blackHoleMenuSound
                || isEffectivelyMuted()) {
            return;
        }
        if (!EMERGENCE_PLAYED.compareAndSet(false, true)) {
            return;
        }
        playOneShot(CLIP_EMERGENCE);
    }

    public static void playHover() {
        if (SHUTTING_DOWN.get() || !PureFPSConfig.sfxEnabled || isEffectivelyMuted()) {
            return;
        }
        long now = System.nanoTime();
        long prev = LAST_HOVER_NS.get();
        if (prev != 0L && (now - prev) < HOVER_COOLDOWN_NS) {
            return;
        }
        if (!LAST_HOVER_NS.compareAndSet(prev, now)) {
            return;
        }
        ensurePrewarmed();
        final byte[] data = PCM_CLIPS.get(CLIP_HOVER);
        if (data == null) {
            return;
        }
        if (isOpenALReady() && playOpenALOneShotImmediate(CLIP_HOVER, data)) {
            return;
        }
        submitAudioTask(new Runnable() {
            @Override
            public void run() {
                dispatchOneShotAfterBake(CLIP_HOVER, data);
            }
        });
    }

    public static void playClick() {
        playOneShot(CLIP_CLICK);
    }

    public static void playToggle(boolean enabled) {
        playOneShot(enabled ? CLIP_TOGGLE_ON : CLIP_TOGGLE_OFF);
    }

    public static void playMenuOpen() {
        playOneShot(CLIP_MENU_OPEN);
    }

    public static void playMenuClose() {
        playOneShot(CLIP_MENU_CLOSE);
    }

    public static void playJoinAction() {
        playOneShot(CLIP_JOIN);
    }

    private static void bakeInteractiveClips() {
        if (PCM_CLIPS.get(CLIP_EMERGENCE) != null
                && PCM_CLIPS.get(CLIP_CLICK) != null
                && PCM_CLIPS.get(CLIP_MENU_CLOSE) != null) {
            return;
        }
        synchronized (BAKE_INTERACTIVE_LOCK) {
            if (PCM_CLIPS.get(CLIP_HOVER) == null) PCM_CLIPS.set(CLIP_HOVER, synthHover());
            if (PCM_CLIPS.get(CLIP_CLICK) == null) PCM_CLIPS.set(CLIP_CLICK, synthClick());
            if (PCM_CLIPS.get(CLIP_TOGGLE_ON) == null) PCM_CLIPS.set(CLIP_TOGGLE_ON, synthToggle(true));
            if (PCM_CLIPS.get(CLIP_TOGGLE_OFF) == null) PCM_CLIPS.set(CLIP_TOGGLE_OFF, synthToggle(false));
            if (PCM_CLIPS.get(CLIP_MENU_OPEN) == null) PCM_CLIPS.set(CLIP_MENU_OPEN, synthMenuOpen());
            if (PCM_CLIPS.get(CLIP_MENU_CLOSE) == null) PCM_CLIPS.set(CLIP_MENU_CLOSE, synthMenuClose());
            if (PCM_CLIPS.get(CLIP_JOIN) == null) PCM_CLIPS.set(CLIP_JOIN, synthJoin());
            if (PCM_CLIPS.get(CLIP_EMERGENCE) == null) PCM_CLIPS.set(CLIP_EMERGENCE, synthBlackHoleEmergence());
        }
    }

    private static void bakeAmbientLoopIfNeeded() {
        if (PCM_CLIPS.get(CLIP_AMBIENT_LOOP) != null) {
            return;
        }
        synchronized (BAKE_AMBIENT_LOCK) {
            if (PCM_CLIPS.get(CLIP_AMBIENT_LOOP) == null) {
                PCM_CLIPS.set(CLIP_AMBIENT_LOOP, synthBlackHoleAmbientLoop());
            }
        }
    }

    private static void dispatchOneShotAfterBake(int clipIdx, byte[] pcm) {
        if (SHUTTING_DOWN.get() || pcm == null || pcm.length == 0 || !PureFPSConfig.sfxEnabled || isEffectivelyMuted()) {
            return;
        }
        if (clipIdx == CLIP_EMERGENCE && (!PureFPSConfig.enabled || !PureFPSConfig.blackHoleMenuSound)) {
            return;
        }
        if (isOpenALReady()) {
            playOpenALOneShotImmediate(clipIdx, pcm);
            return;
        }
        // Ne pas ouvrir de ligne JavaSound parasite pendant un rechargement OpenAL en cours
        if (openAlReloading) {
            return;
        }
        playFallbackJavaSoundNow(pcm);
    }

    private static boolean playOpenALOneShotImmediate(int clipIdx, byte[] pcm) {
        if (SHUTTING_DOWN.get() || pcm == null || pcm.length == 0 || !PureFPSConfig.sfxEnabled) {
            return false;
        }
        if (clipIdx < 0 || clipIdx >= CLIP_COUNT) {
            return false;
        }
        if (clipIdx == CLIP_EMERGENCE && (!PureFPSConfig.enabled || !PureFPSConfig.blackHoleMenuSound)) {
            return true;
        }
        if (isEffectivelyMuted()) {
            return true;
        }
        synchronized (resolveOpenAlSyncLock()) {
            synchronized (OPENAL_LOCK) {
                if (!isOpenALReady()) {
                    return false;
                }
                if (isEffectivelyMuted()) {
                    return true;
                }
                drainAlErrorsQuietly();
                try {
                    int buf = ensureOpenALBufferLocked(clipIdx, pcm);
                    if (buf == 0) {
                        return false;
                    }
                    int src = acquireUiSourceLocked();
                    if (src == 0) {
                        return false;
                    }
                    float pitch = 1.0F;
                    // AL_LISTENER.AL_GAIN applique déjà masterVolume linéairement : ne pas remultiplier (zéro masterVolume²)
                    float effectiveGain = 1.0F;
                    if (clipIdx != CLIP_EMERGENCE && clipIdx != CLIP_AMBIENT_LOOP) {
                        ThreadLocalRandom tlr = ThreadLocalRandom.current();
                        pitch = 0.975F + tlr.nextFloat() * 0.050F; // Humanisation organique ±2.5 %
                        effectiveGain = 0.95F + tlr.nextFloat() * 0.05F;
                    }
                    AL10.alSourceStop(src);
                    AL10.alSourcei(src, AL10.AL_BUFFER, buf);
                    AL10.alSourcei(src, AL10.AL_LOOPING, AL10.AL_FALSE);
                    AL10.alSourcef(src, AL10.AL_PITCH, pitch);
                    AL10.alSourcef(src, AL10.AL_GAIN, effectiveGain);
                    AL10.alSourcePlay(src);
                    return true;
                } catch (Exception | LinkageError ignored) {
                    return false;
                } finally {
                    drainAlErrorsQuietly();
                }
            }
        }
    }

    private static int ensureOpenALBufferLocked(int clipIdx, byte[] pcm) {
        if (clipIdx < 0 || clipIdx >= CLIP_COUNT || pcm == null || pcm.length == 0) {
            return 0;
        }
        int existing = alBuffers[clipIdx];
        if (existing != 0 && AL10.alIsBuffer(existing)) {
            return existing;
        }
        int buf = AL10.alGenBuffers();
        if (buf == 0) {
            return 0;
        }
        try {
            ByteBuffer direct = ByteBuffer.allocateDirect(pcm.length).order(ByteOrder.nativeOrder());
            direct.put(pcm);
            direct.flip();
            AL10.alBufferData(buf, AL10.AL_FORMAT_STEREO16, direct, SAMPLE_RATE_HZ);
            alBuffers[clipIdx] = buf;
            return buf;
        } catch (Exception | LinkageError t) {
            try {
                AL10.alDeleteBuffers(buf);
            } catch (Exception | LinkageError ignored) {
            }
            return 0;
        }
    }

    private static int acquireUiSourceLocked() {
        for (int i = 0; i < UI_SOURCE_POOL_SIZE; i++) {
            int idx = (alUiRoundRobin + i) % UI_SOURCE_POOL_SIZE;
            int src = alUiSources[idx];
            if (src == 0 || !AL10.alIsSource(src)) {
                src = AL10.alGenSources();
                if (src == 0) {
                    continue;
                }
                configure2DSourceLocked(src, false);
                alUiSources[idx] = src;
                alUiRoundRobin = (idx + 1) % UI_SOURCE_POOL_SIZE;
                return src;
            }
            if (AL10.alGetSourcei(src, AL10.AL_SOURCE_STATE) != AL10.AL_PLAYING) {
                alUiRoundRobin = (idx + 1) % UI_SOURCE_POOL_SIZE;
                return src;
            }
        }
        int stealIdx = alUiRoundRobin;
        alUiRoundRobin = (alUiRoundRobin + 1) % UI_SOURCE_POOL_SIZE;
        int stolen = alUiSources[stealIdx];
        return (stolen != 0 && AL10.alIsSource(stolen)) ? stolen : 0;
    }

    private static void configure2DSourceLocked(int src, boolean loop) {
        AL10.alSourcei(src, AL10.AL_SOURCE_RELATIVE, AL10.AL_TRUE);
        AL10.alSource3f(src, AL10.AL_POSITION, 0.0F, 0.0F, 0.0F);
        AL10.alSource3f(src, AL10.AL_VELOCITY, 0.0F, 0.0F, 0.0F);
        AL10.alSourcef(src, AL10.AL_ROLLOFF_FACTOR, 0.0F);
        AL10.alSourcef(src, AL10.AL_GAIN, isEffectivelyMuted() ? 0.0F : 1.0F);
        AL10.alSourcef(src, AL10.AL_PITCH, 1.0F);
        AL10.alSourcei(src, AL10.AL_LOOPING, loop ? AL10.AL_TRUE : AL10.AL_FALSE);
    }

    private static void playFallbackJavaSoundNow(byte[] pcm) {
        if (SHUTTING_DOWN.get() || pcm == null || pcm.length == 0 || !PureFPSConfig.sfxEnabled
                || isEffectivelyMuted() || !isFallbackAudioAvailable()) {
            return;
        }
        Clip evicted = null;
        synchronized (FALLBACK_CLIP_LOCK) {
            if (ACTIVE_FALLBACK_ONESHOTS.size() >= MAX_FALLBACK_ONESHOTS) {
                Iterator<Clip> it = ACTIVE_FALLBACK_ONESHOTS.iterator();
                if (it.hasNext()) {
                    evicted = it.next();
                    it.remove();
                }
            }
        }
        closeClipQuietly(evicted);

        Clip clip = null;
        try {
            final Clip c = AudioSystem.getClip();
            clip = c;
            c.addLineListener(evt -> {
                LineEvent.Type type = evt.getType();
                if (type == LineEvent.Type.STOP || type == LineEvent.Type.CLOSE) {
                    synchronized (FALLBACK_CLIP_LOCK) {
                        ACTIVE_FALLBACK_ONESHOTS.remove(c);
                    }
                    if (type == LineEvent.Type.STOP) {
                        closeClipQuietly(c);
                    }
                }
            });
            c.open(STEREO_16, pcm, 0, pcm.length);
            applyClipGainQuietly(c, getEffectiveFallbackVolume());
            synchronized (FALLBACK_CLIP_LOCK) {
                if (SHUTTING_DOWN.get()) {
                    closeClipQuietly(c);
                    return;
                }
                ACTIVE_FALLBACK_ONESHOTS.add(c);
            }
            c.start();
        } catch (Exception | LinkageError ignored) {
            if (clip != null) {
                synchronized (FALLBACK_CLIP_LOCK) {
                    ACTIVE_FALLBACK_ONESHOTS.remove(clip);
                }
                closeClipQuietly(clip);
            }
            markFallbackAudioTemporarilyUnavailable();
        }
    }

    private static final class Biquad {
        private double b0, b1, b2, a1, a2;
        private double z1, z2;

        private static double clampFreq(double fcHz) {
            double maxFc = SAMPLE_RATE * 0.45D;
            if (fcHz < 20.0D) return 20.0D;
            return fcHz > maxFc ? maxFc : fcHz;
        }

        void setBandPass(double fcHz, double q) {
            double w0 = TWO_PI_OVER_SR * clampFreq(fcHz);
            double sinW0 = Math.sin(w0);
            double cosW0 = Math.cos(w0);
            double alpha = sinW0 / (2.0D * Math.max(0.1D, q));
            double invA0 = 1.0D / (1.0D + alpha);
            this.b0 = alpha * invA0;
            this.b1 = 0.0D;
            this.b2 = -alpha * invA0;
            this.a1 = (-2.0D * cosW0) * invA0;
            this.a2 = (1.0D - alpha) * invA0;
        }

        void setLowPass(double fcHz, double q) {
            double w0 = TWO_PI_OVER_SR * clampFreq(fcHz);
            double sinW0 = Math.sin(w0);
            double cosW0 = Math.cos(w0);
            double alpha = sinW0 / (2.0D * Math.max(0.1D, q));
            double invA0 = 1.0D / (1.0D + alpha);
            double oneMinusCos = 1.0D - cosW0;
            this.b0 = (0.5D * oneMinusCos) * invA0;
            this.b1 = oneMinusCos * invA0;
            this.b2 = this.b0;
            this.a1 = (-2.0D * cosW0) * invA0;
            this.a2 = (1.0D - alpha) * invA0;
        }

        double process(double x) {
            double y = this.b0 * x + this.z1;
            this.z1 = this.b1 * x - this.a1 * y + this.z2;
            this.z2 = this.b2 * x - this.a2 * y;
            return y;
        }
    }

    private static final class PinkNoise {
        private double b0, b1, b2, b3, b4, b5, b6;

        double next(double white) {
            b0 = 0.99886D * b0 + white * 0.0555179D;
            b1 = 0.99332D * b1 + white * 0.0750759D;
            b2 = 0.96900D * b2 + white * 0.1538520D;
            b3 = 0.86650D * b3 + white * 0.3104856D;
            b4 = 0.55000D * b4 + white * 0.5329522D;
            b5 = -0.76160D * b5 - white * 0.0168980D;
            double pink = b0 + b1 + b2 + b3 + b4 + b5 + b6 + white * 0.5362D;
            b6 = white * 0.115926D;
            return pink * 0.11D;
        }
    }

    private static void prewarmBiquad(Biquad filter, Random rng, int samples) {
        for (int i = 0; i < samples; i++) {
            filter.process(rng.nextDouble() * 2.0D - 1.0D);
        }
    }

    private static double softSat(double x, double drive) {
        return Math.tanh(x * drive) / drive;
    }

    private static double tailFade(int i, int frames, int fadeFrames) {
        int start = frames - fadeFrames;
        if (i < start) {
            return 1.0D;
        }
        if (fadeFrames <= 1) {
            return 0.0D;
        }
        double u = (double) (i - start) / (double) (fadeFrames - 1);
        if (u >= 1.0D) {
            return 0.0D;
        }
        return 0.5D * (1.0D + Math.cos(Math.PI * u));
    }

    /**
     * Lit d'air organique sub-grave du Trou Noir (6.00 s exactes, stéréo décorrélée sans couture) :
     * - Bruit brun/rose stéréo décorrélé filtré passe-bas circulaire (70–122 Hz) sans pile de sinusoïdes en quintes
     * - Très légère couche d'air chaud (~210 Hz) + trace sub-harmonique douce saturée tanh (38 Hz).
     */
    public static byte[] synthBlackHoleAmbientLoop() {
        final int frames = SAMPLE_RATE_HZ * 6; // Exactement 6.00 secondes = 264 600 échantillons
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x50555245465053L);

        float[] whiteL = new float[frames];
        float[] whiteR = new float[frames];
        for (int i = 0; i < frames; i++) {
            double mid = rng.nextDouble() * 2.0D - 1.0D;
            double sideL = rng.nextDouble() * 2.0D - 1.0D;
            double sideR = rng.nextDouble() * 2.0D - 1.0D;
            whiteL[i] = (float) (0.22D * mid + 0.78D * sideL);
            whiteR[i] = (float) (0.22D * mid + 0.78D * sideR);
        }

        final double twoPiOverN = TWO_PI / (double) frames;
        final int warmup = 16384;

        PinkNoise pinkL = new PinkNoise();
        PinkNoise pinkR = new PinkNoise();
        double brownL = 0.0D, brownR = 0.0D;
        double lp1L = 0.0D, lp1R = 0.0D;
        double lp2L = 0.0D, lp2R = 0.0D;
        Biquad airBpL = new Biquad();
        Biquad airBpR = new Biquad();
        airBpL.setBandPass(210.0D, 0.72D);
        airBpR.setBandPass(210.0D, 0.72D);

        // Pré-chauffage circulaire complet sur les 16 384 derniers échantillons -> continuité < 2 LSB au bouclage
        for (int w = frames - warmup; w < frames; w++) {
            double u = twoPiOverN * w;
            double wL = whiteL[w];
            double wR = whiteR[w];
            double pL = pinkL.next(wL);
            double pR = pinkR.next(wR);
            brownL = 0.992D * brownL + 0.08D * wL;
            brownR = 0.992D * brownR + 0.08D * wR;

            double bedL = 0.65D * brownL + 0.35D * pL;
            double bedR = 0.65D * brownR + 0.35D * pR;
            double cutoff = 96.0D + 26.0D * Math.sin(u); // 70..122 Hz
            double alpha = INV_SR / (INV_TWO_PI / cutoff + INV_SR);
            lp1L += alpha * (bedL - lp1L);
            lp1R += alpha * (bedR - lp1R);
            lp2L += alpha * (lp1L - lp2L);
            lp2R += alpha * (lp1R - lp2R);
            airBpL.process(pL);
            airBpR.process(pR);
        }

        for (int i = 0; i < frames; i++) {
            double u = twoPiOverN * i;
            double sinU = Math.sin(u);
            double breath = 0.92D + 0.08D * Math.sin(u + 0.8D);

            double wL = whiteL[i];
            double wR = whiteR[i];
            double pL = pinkL.next(wL);
            double pR = pinkR.next(wR);
            brownL = 0.992D * brownL + 0.08D * wL;
            brownR = 0.992D * brownR + 0.08D * wR;

            double bedL = 0.65D * brownL + 0.35D * pL;
            double bedR = 0.65D * brownR + 0.35D * pR;
            double cutoff = 96.0D + 26.0D * sinU; // 70..122 Hz
            double alpha = INV_SR / (INV_TWO_PI / cutoff + INV_SR);
            lp1L += alpha * (bedL - lp1L);
            lp1R += alpha * (bedR - lp1R);
            lp2L += alpha * (lp1L - lp2L);
            lp2R += alpha * (lp1R - lp2R);

            double airL = airBpL.process(pL) * 0.042D;
            double airR = airBpR.process(pR) * 0.042D;

            // Unique fondation sub ultra-douce (228 cycles / 6 s = 38 Hz exact, saturée tanh)
            double sub = softSat(Math.sin(228.0D * u), 1.55D) * 0.014D * breath;

            double outL = softSat((lp2L * 0.062D * breath) + airL + sub, 1.20D);
            double outR = softSat((lp2R * 0.062D * breath) + airR + sub, 1.20D);
            writeStereoFrame(out, i, outL, outR);
        }
        return out;
    }

    /**
     * Émergence organique sub-grave hors de l'Horizon des Événements (2.45 s = 432 180 octets > 400 Ko, stéréo) :
     * - Bruit brun/rose stéréo décorrélé filtré passe-bas doux <= 270 Hz (zéro sifflement 2 kHz, zéro accord synthé)
     * - Sous-basse douce saturée tanh + fade-out demi-cosinus exact à 0.
     */
    public static byte[] synthBlackHoleEmergence() {
        final int frames = (int) (SAMPLE_RATE * 2.45F); // 108 045 frames = 432 180 octets (> 400 KB)
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.045F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x4D415348L);

        PinkNoise pinkL = new PinkNoise();
        PinkNoise pinkR = new PinkNoise();
        Biquad lpL = new Biquad();
        Biquad lpR = new Biquad();
        lpL.setLowPass(68.0D, 0.707D);
        lpR.setLowPass(68.0D, 0.707D);

        double brownL = 0.0D, brownR = 0.0D;
        double smoothL = 0.0D, smoothR = 0.0D;
        double subPhase = 0.0D;
        final double smoothAlpha = INV_SR / (INV_TWO_PI / 300.0D + INV_SR);

        // Pré-chauffage bref des générateurs de bruit pour texture organique immédiate sans clic
        for (int w = 0; w < 256; w++) {
            double mid = rng.nextDouble() * 2.0D - 1.0D;
            double wL = 0.30D * mid + 0.70D * (rng.nextDouble() * 2.0D - 1.0D);
            double wR = 0.30D * mid + 0.70D * (rng.nextDouble() * 2.0D - 1.0D);
            pinkL.next(wL);
            pinkR.next(wR);
            brownL = 0.992D * brownL + 0.08D * wL;
            brownR = 0.992D * brownR + 0.08D * wR;
        }

        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double attack = smoothstep(0.0D, 0.24D, t);
            double release = 1.0D - smoothstep(1.38D, 2.40D, t);
            double masterEnv = attack * release;

            // Ouverture grave veloutée strictement <= 270 Hz (jamais de souffle aigu)
            double swell = smoothstep(0.04D, 0.85D, t) * (1.0D - 0.82D * smoothstep(1.12D, 2.38D, t));
            double cutoffHz = 65.0D + 205.0D * swell; // 65 -> 270 -> 102 Hz
            lpL.setLowPass(cutoffHz, 0.707D);
            lpR.setLowPass(cutoffHz, 0.707D);

            double mid = rng.nextDouble() * 2.0D - 1.0D;
            double wL = 0.30D * mid + 0.70D * (rng.nextDouble() * 2.0D - 1.0D);
            double wR = 0.30D * mid + 0.70D * (rng.nextDouble() * 2.0D - 1.0D);
            double pL = pinkL.next(wL);
            double pR = pinkR.next(wR);
            brownL = 0.992D * brownL + 0.08D * wL;
            brownR = 0.992D * brownR + 0.08D * wR;

            double rumbleL = lpL.process(0.60D * brownL + 0.40D * pL);
            double rumbleR = lpR.process(0.60D * brownR + 0.40D * pR);
            smoothL += smoothAlpha * (rumbleL - smoothL);
            smoothR += smoothAlpha * (rumbleR - smoothR);

            // Pression sub très calme (36 -> 46 -> 34 Hz), zéro glissando d'octave
            double subFreq = 36.0D + 10.0D * swell - 2.0D * smoothstep(1.10D, 2.40D, t);
            subPhase += TWO_PI_OVER_SR * subFreq;
            double sub = softSat(Math.sin(subPhase), 1.50D) * 0.095D;

            double fade = tailFade(i, frames, fadeOutFrames);
            double outL = softSat((smoothL * 0.22D + sub) * masterEnv, 1.15D) * fade;
            double outR = softSat((smoothR * 0.22D + sub) * masterEnv, 1.15D) * fade;
            writeStereoFrame(out, i, outL, outR);
        }
        return out;
    }

    /**
     * Micro-tick feutré au survol (11 ms) : pur transitoire de bruit passe-bande amorti (2.4 kHz, tau 1.8 ms).
     */
    private static byte[] synthHover() {
        final int frames = (int) (SAMPLE_RATE * 0.011F); // 485 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.0025F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x484F564552L);

        Biquad bp = new Biquad();
        bp.setBandPass(2400.0D, 1.05D);
        prewarmBiquad(bp, rng, 64);

        Biquad lp = new Biquad();
        lp.setLowPass(3800.0D, 0.707D);

        double bodyPhase = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double att = smoothstep(0.0D, 0.0004D, t);
            double white = rng.nextDouble() * 2.0D - 1.0D;
            double contact = bp.process(white) * att * Math.exp(-t / 0.0018D) * 0.076D;

            bodyPhase += TWO_PI_OVER_SR * 215.0D;
            double body = Math.sin(bodyPhase) * att * Math.exp(-t / 0.0020D) * 0.009D;

            double s = lp.process(contact + body) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    /**
     * Micro-clic mécanique lubrifié (20 ms) : transitoire BP 2.75 kHz (tau 1.9 ms) + corps thock 135 Hz (tau 5.2 ms).
     */
    private static byte[] synthClick() {
        final int frames = (int) (SAMPLE_RATE * 0.020F); // 882 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.0035F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x434C49434BL);

        Biquad bp = new Biquad();
        bp.setBandPass(2750.0D, 0.95D);
        prewarmBiquad(bp, rng, 64);

        Biquad lp = new Biquad();
        lp.setLowPass(4200.0D, 0.707D);

        double bodyPhase = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double white = rng.nextDouble() * 2.0D - 1.0D;
            double contact = bp.process(white) * smoothstep(0.0D, 0.00025D, t) * Math.exp(-t / 0.0019D) * 0.092D;

            double fBody = 135.0D + 60.0D * Math.exp(-t * 240.0D);
            bodyPhase += TWO_PI_OVER_SR * fBody;
            double body = Math.sin(bodyPhase) * smoothstep(0.0D, 0.00035D, t) * Math.exp(-t / 0.0052D) * 0.080D;

            double s = lp.process(softSat(contact + body, 1.25D)) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    /**
     * Relais mécanique double micro-impulsion (32 ms, ZÉRO glissando sinusoïdal) :
     * - ON : pré-contact 1.8 kHz puis verrouillage sec 3.15 kHz + corps boisé clair 285 Hz.
     * - OFF : décrochage 2.25 kHz puis repos mat 1.28 kHz + corps sourd 158 Hz.
     */
    private static byte[] synthToggle(boolean on) {
        final int frames = (int) (SAMPLE_RATE * 0.032F); // 1411 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.0045F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(on ? 0x544F474F4EL : 0x544F474F46L);

        Biquad bp1 = new Biquad();
        bp1.setBandPass(on ? 1800.0D : 2250.0D, 1.00D);
        prewarmBiquad(bp1, rng, 64);

        Biquad bp2 = new Biquad();
        bp2.setBandPass(on ? 3150.0D : 1280.0D, on ? 0.95D : 0.90D);
        prewarmBiquad(bp2, rng, 64);

        Biquad lp = new Biquad();
        lp.setLowPass(on ? 4600.0D : 2600.0D, 0.707D);

        final double tLatch = on ? 0.009D : 0.010D;
        final double bodyBaseHz = on ? 285.0D : 158.0D;
        final double bodyKickHz = on ? 35.0D : 24.0D;
        final double bodyTau = on ? 0.0050D : 0.0058D;
        final double bodyGain = on ? 0.070D : 0.076D;
        final double latchNoiseTau = on ? 0.0020D : 0.0023D;
        final double latchNoiseGain = on ? 0.096D : 0.084D;

        double bodyPhase = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double w1 = rng.nextDouble() * 2.0D - 1.0D;
            double w2 = rng.nextDouble() * 2.0D - 1.0D;

            double preClick = bp1.process(w1) * smoothstep(0.0D, 0.00025D, t) * Math.exp(-t / 0.0014D) * (on ? 0.044D : 0.040D);

            double latchClick = 0.0D;
            double latchBody = 0.0D;
            if (t >= tLatch) {
                double dt = t - tLatch;
                latchClick = bp2.process(w2) * smoothstep(0.0D, 0.00025D, dt) * Math.exp(-dt / latchNoiseTau) * latchNoiseGain;
                double fBody = bodyBaseHz + bodyKickHz * Math.exp(-dt * 280.0D);
                bodyPhase += TWO_PI_OVER_SR * fBody;
                latchBody = Math.sin(bodyPhase) * smoothstep(0.0D, 0.00032D, dt) * Math.exp(-dt / bodyTau) * bodyGain;
            } else {
                bp2.process(w2);
            }

            double s = lp.process(softSat(preClick + latchClick + latchBody, 1.25D)) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    /**
     * Ouverture de menu feutrée (56 ms) : micro-thock d'ancrage 165 Hz + souffle rose discret (zéro glissando dissonant).
     */
    private static byte[] synthMenuOpen() {
        final int frames = (int) (SAMPLE_RATE * 0.056F); // 2469 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.007F);
        final double dur = frames * INV_SR;
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x4D454E554FL);

        Biquad bpTick = new Biquad();
        bpTick.setBandPass(2100.0D, 0.95D);
        prewarmBiquad(bpTick, rng, 64);

        PinkNoise pink = new PinkNoise();
        Biquad bpAir = new Biquad();
        bpAir.setBandPass(460.0D, 0.65D);
        for (int w = 0; w < 64; w++) {
            bpAir.process(pink.next(rng.nextDouble() * 2.0D - 1.0D));
        }

        Biquad lp = new Biquad();
        lp.setLowPass(3400.0D, 0.707D);

        double bodyPhase = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double progress = t / dur;
            double w1 = rng.nextDouble() * 2.0D - 1.0D;
            double w2 = rng.nextDouble() * 2.0D - 1.0D;

            double att = smoothstep(0.0D, 0.0004D, t);
            double tick = bpTick.process(w1) * att * Math.exp(-t / 0.0018D) * 0.036D;

            double fBody = 165.0D + 28.0D * Math.exp(-t * 220.0D);
            bodyPhase += TWO_PI_OVER_SR * fBody;
            double body = Math.sin(bodyPhase) * att * Math.exp(-t / 0.0058D) * 0.044D;

            bpAir.setBandPass(460.0D + 620.0D * progress, 0.65D);
            double sinEnv = Math.sin(Math.PI * progress);
            double air = bpAir.process(pink.next(w2)) * (sinEnv * sinEnv) * 0.10D;

            double s = lp.process(softSat(tick + body + air, 1.15D)) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    /**
     * Fermeture de menu mate (46 ms) : souffle rose descendant discret + amorti grave 142 Hz.
     */
    private static byte[] synthMenuClose() {
        final int frames = (int) (SAMPLE_RATE * 0.046F); // 2028 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.006F);
        final double dur = frames * INV_SR;
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x4D454E5543L);

        Biquad bpTick = new Biquad();
        bpTick.setBandPass(1450.0D, 0.95D);
        prewarmBiquad(bpTick, rng, 64);

        PinkNoise pink = new PinkNoise();
        Biquad bpAir = new Biquad();
        bpAir.setBandPass(920.0D, 0.65D);
        for (int w = 0; w < 64; w++) {
            bpAir.process(pink.next(rng.nextDouble() * 2.0D - 1.0D));
        }

        Biquad lp = new Biquad();
        lp.setLowPass(2600.0D, 0.707D);

        final double tSettle = 0.004D;
        double bodyPhase = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double progress = t / dur;
            double w1 = rng.nextDouble() * 2.0D - 1.0D;
            double w2 = rng.nextDouble() * 2.0D - 1.0D;

            bpAir.setBandPass(920.0D - 520.0D * progress, 0.65D);
            double sinEnv = Math.sin(Math.PI * progress);
            double air = bpAir.process(pink.next(w2)) * (sinEnv * sinEnv) * 0.085D;

            double tick = 0.0D;
            double body = 0.0D;
            if (t >= tSettle) {
                double dt = t - tSettle;
                double att = smoothstep(0.0D, 0.00035D, dt);
                tick = bpTick.process(w1) * att * Math.exp(-dt / 0.0017D) * 0.032D;
                double fBody = 142.0D + 22.0D * Math.exp(-dt * 230.0D);
                bodyPhase += TWO_PI_OVER_SR * fBody;
                body = Math.sin(bodyPhase) * att * Math.exp(-dt / 0.0052D) * 0.044D;
            } else {
                bpTick.process(w1);
            }

            double s = lp.process(softSat(tick + body + air, 1.15D)) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    /**
     * Confirmation ferme d'action / connexion (68 ms) : double thock mécanique profond (ZÉRO carillon accord majeur).
     */
    private static byte[] synthJoin() {
        final int frames = (int) (SAMPLE_RATE * 0.068F); // 2998 frames
        final int fadeOutFrames = (int) (SAMPLE_RATE * 0.009F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x4A4F494EL);

        Biquad bp1 = new Biquad();
        bp1.setBandPass(2500.0D, 0.95D);
        prewarmBiquad(bp1, rng, 64);

        Biquad bp2 = new Biquad();
        bp2.setBandPass(1650.0D, 0.95D);
        prewarmBiquad(bp2, rng, 64);

        Biquad lp = new Biquad();
        lp.setLowPass(3500.0D, 0.707D);

        final double tSecond = 0.022D;
        double p1 = 0.0D, p2 = 0.0D;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double w1 = rng.nextDouble() * 2.0D - 1.0D;
            double w2 = rng.nextDouble() * 2.0D - 1.0D;

            double click1 = bp1.process(w1) * smoothstep(0.0D, 0.00025D, t) * Math.exp(-t / 0.0019D) * 0.094D;
            double f1 = 140.0D + 45.0D * Math.exp(-t * 220.0D);
            p1 += TWO_PI_OVER_SR * f1;
            double body1 = Math.sin(p1) * smoothstep(0.0D, 0.00035D, t) * Math.exp(-t / 0.0105D) * 0.092D;

            double click2 = 0.0D;
            double body2 = 0.0D;
            if (t >= tSecond) {
                double dt = t - tSecond;
                click2 = bp2.process(w2) * smoothstep(0.0D, 0.00030D, dt) * Math.exp(-dt / 0.0024D) * 0.056D;
                double f2 = 192.0D + 24.0D * Math.exp(-dt * 240.0D);
                p2 += TWO_PI_OVER_SR * f2;
                body2 = Math.sin(p2) * smoothstep(0.0D, 0.00040D, dt) * Math.exp(-dt / 0.0110D) * 0.054D;
            } else {
                bp2.process(w2);
            }

            double s = lp.process(softSat(click1 + body1 + click2 + body2, 1.20D)) * tailFade(i, frames, fadeOutFrames);
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    private static double smoothstep(double e0, double e1, double x) {
        if (e1 == e0) {
            return x < e0 ? 0.0 : 1.0;
        }
        double t = (x - e0) / (e1 - e0);
        if (t < 0.0) t = 0.0;
        else if (t > 1.0) t = 1.0;
        return t * t * (3.0 - 2.0 * t);
    }

    private static void writeStereoFrame(byte[] buf, int frameIdx, double left, double right) {
        int l = (int) Math.round(Math.max(-0.96, Math.min(0.96, left)) * 32767.0);
        int r = (int) Math.round(Math.max(-0.96, Math.min(0.96, right)) * 32767.0);
        int o = frameIdx * 4;
        buf[o] = (byte) (l & 0xFF);
        buf[o + 1] = (byte) ((l >>> 8) & 0xFF);
        buf[o + 2] = (byte) (r & 0xFF);
        buf[o + 3] = (byte) ((r >>> 8) & 0xFF);
    }
}
