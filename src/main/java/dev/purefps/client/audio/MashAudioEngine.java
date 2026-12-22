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
    private static final int CLIP_COUNT = 8;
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

    public static void setMasterVolume(float volume) {
        float clamped = clampVolume(volume);
        masterVolume = clamped;
        synchronized (OPENAL_LOCK) {
            if (alAmbientSource != 0 && isOpenALReady()) {
                try {
                    if (AL10.alIsSource(alAmbientSource)) {
                        AL10.alSourcef(alAmbientSource, AL10.AL_GAIN, clamped);
                    }
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
        synchronized (FALLBACK_CLIP_LOCK) {
            applyClipGainQuietly(activeAmbientClip, clamped);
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
     * Arrêt propre complet du moteur audio (fermeture du client) : libère OpenAL, toutes les
     * lignes JavaSound actives et interrompt le thread worker.
     */
    public static void shutdown() {
        if (!SHUTTING_DOWN.compareAndSet(false, true)) {
            return;
        }
        menuAmbientDesired = false;
        menuAmbientLastDispatched = false;
        onOpenALUnloading();
        closeAllFallbackClips();
        AUDIO_EXEC.shutdownNow();
    }

    private static boolean isOpenALReady() {
        try {
            return AL.isCreated() && AL.getContext() != null;
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static boolean isAmbientAudioAllowed() {
        return PureFPSConfig.enabled && PureFPSConfig.sfxEnabled && PureFPSConfig.blackHoleMenuSound && getMasterVolume() > 0.0F;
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
        synchronized (OPENAL_LOCK) {
            if (isOpenALReady()) {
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
            }
            Arrays.fill(alUiSources, 0);
            Arrays.fill(alBuffers, 0);
            alAmbientSource = 0;
            alUiRoundRobin = 0;
            alAmbientPlaying = false;
            menuAmbientLastDispatched = false;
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
        synchronized (OPENAL_LOCK) {
            alAmbientPlaying = false;
            if (alAmbientSource != 0 && isOpenALReady()) {
                try {
                    if (AL10.alIsSource(alAmbientSource)) {
                        AL10.alSourceStop(alAmbientSource);
                    }
                } catch (Exception | LinkageError ignored) {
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
                applyClipGainQuietly(activeAmbientClip, masterVolume);
                return;
            }
        }
        closeFallbackAmbientClip();
        Clip clip = null;
        try {
            clip = AudioSystem.getClip();
            clip.open(STEREO_16, data, 0, data.length);
            applyClipGainQuietly(clip, masterVolume);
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
        if (pcm == null || pcm.length == 0 || SHUTTING_DOWN.get()) {
            return false;
        }
        float gain = getMasterVolume();
        if (gain <= 0.0F) {
            return false;
        }
        synchronized (OPENAL_LOCK) {
            if (!isOpenALReady()) {
                alAmbientPlaying = false;
                return false;
            }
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
                AL10.alSourcef(alAmbientSource, AL10.AL_GAIN, gain);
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
            }
        }
    }

    private static void playOneShot(final int clipIdx) {
        if (SHUTTING_DOWN.get() || !PureFPSConfig.sfxEnabled || getMasterVolume() <= 0.0F) {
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
        if (SHUTTING_DOWN.get() || !PureFPSConfig.sfxEnabled || !EMERGENCE_PLAYED.compareAndSet(false, true)) {
            return;
        }
        playOneShot(CLIP_EMERGENCE);
    }

    public static void playHover() {
        if (SHUTTING_DOWN.get() || !PureFPSConfig.sfxEnabled || getMasterVolume() <= 0.0F) {
            return;
        }
        long now = System.nanoTime();
        long prev = LAST_HOVER_NS.get();
        if (prev != 0L && (now - prev) < 48_000_000L) {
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

    public static void playJoinAction() {
        playOneShot(CLIP_JOIN);
    }

    private static void bakeInteractiveClips() {
        if (PCM_CLIPS.get(CLIP_EMERGENCE) != null && PCM_CLIPS.get(CLIP_CLICK) != null) {
            return;
        }
        synchronized (BAKE_INTERACTIVE_LOCK) {
            if (PCM_CLIPS.get(CLIP_HOVER) == null) PCM_CLIPS.set(CLIP_HOVER, synthHover());
            if (PCM_CLIPS.get(CLIP_CLICK) == null) PCM_CLIPS.set(CLIP_CLICK, synthClick());
            if (PCM_CLIPS.get(CLIP_TOGGLE_ON) == null) PCM_CLIPS.set(CLIP_TOGGLE_ON, synthToggle(true));
            if (PCM_CLIPS.get(CLIP_TOGGLE_OFF) == null) PCM_CLIPS.set(CLIP_TOGGLE_OFF, synthToggle(false));
            if (PCM_CLIPS.get(CLIP_MENU_OPEN) == null) PCM_CLIPS.set(CLIP_MENU_OPEN, synthMenuOpen());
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
        if (SHUTTING_DOWN.get() || pcm == null || pcm.length == 0 || !PureFPSConfig.sfxEnabled || getMasterVolume() <= 0.0F) {
            return;
        }
        if (isOpenALReady()) {
            playOpenALOneShotImmediate(clipIdx, pcm);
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
        float gain = getMasterVolume();
        if (gain <= 0.0F) {
            return true;
        }
        synchronized (OPENAL_LOCK) {
            if (!isOpenALReady()) {
                return false;
            }
            try {
                int buf = ensureOpenALBufferLocked(clipIdx, pcm);
                if (buf == 0) {
                    return false;
                }
                int src = acquireUiSourceLocked();
                if (src == 0) {
                    return false;
                }
                AL10.alSourceStop(src);
                AL10.alSourcei(src, AL10.AL_BUFFER, buf);
                AL10.alSourcei(src, AL10.AL_LOOPING, AL10.AL_FALSE);
                AL10.alSourcef(src, AL10.AL_PITCH, 1.0F);
                AL10.alSourcef(src, AL10.AL_GAIN, gain);
                AL10.alSourcePlay(src);
                return true;
            } catch (Exception | LinkageError ignored) {
                return false;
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
        AL10.alSourcef(src, AL10.AL_GAIN, getMasterVolume());
        AL10.alSourcef(src, AL10.AL_PITCH, 1.0F);
        AL10.alSourcei(src, AL10.AL_LOOPING, loop ? AL10.AL_TRUE : AL10.AL_FALSE);
    }

    private static void playFallbackJavaSoundNow(byte[] pcm) {
        if (SHUTTING_DOWN.get() || pcm == null || pcm.length == 0 || !PureFPSConfig.sfxEnabled
                || getMasterVolume() <= 0.0F || !isFallbackAudioAvailable()) {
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
            applyClipGainQuietly(c, masterVolume);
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

    /**
     * Boucle gravitationnelle spatiale du Trou Noir (6.00 s, stéréo sans couture — phase exacte sur multiples entiers) :
     * - Onde sub-grave d'horizon (36 Hz / 54 Hz) + résonance chaude du disque d'accrétion (72 Hz / 108 Hz / 162 Hz)
     * - Souffle relativiste filtré circulaire garantissant 0 clic lors du bouclage continu.
     */
    public static byte[] synthBlackHoleAmbientLoop() {
        final int frames = SAMPLE_RATE_HZ * 6; // Exactement 6.00 secondes = 264 600 échantillons
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x50555245465053L);

        float[] noiseL = new float[frames];
        float[] noiseR = new float[frames];
        for (int i = 0; i < frames; i++) {
            noiseL[i] = (float) (rng.nextDouble() * 2.0 - 1.0);
            noiseR[i] = (float) (rng.nextDouble() * 2.0 - 1.0);
        }

        double twoPiOverN = TWO_PI / (double) frames;

        // Pré-chauffage circulaire du filtre passe-bas sur les 4 096 derniers échantillons pour zéro discontinuité
        double lp1L = 0.0, lp1R = 0.0;
        double lp2L = 0.0, lp2R = 0.0;
        for (int w = frames - 4096; w < frames; w++) {
            double cutoff = 115.0 + 95.0 * (0.5 + 0.5 * Math.sin(twoPiOverN * w));
            double alpha = INV_SR / (INV_TWO_PI / cutoff + INV_SR);
            lp1L += alpha * (noiseL[w] * 0.16 - lp1L);
            lp1R += alpha * (noiseR[w] * 0.16 - lp1R);
            lp2L += alpha * (lp1L - lp2L);
            lp2R += alpha * (lp1R - lp2R);
        }

        for (int i = 0; i < frames; i++) {
            double u = twoPiOverN * i;
            double sinU = Math.sin(u);
            double cosU = Math.cos(u);

            // LFO lents de respiration gravitationnelle (1 et 2 cycles exacts sur 6 secondes)
            double breath1 = 0.78 + 0.22 * sinU;
            double breath2 = 0.82 + 0.18 * (1.0 - 2.0 * sinU * sinU);
            double hiScale = 0.011 * (1.0 - 0.5 * cosU);

            // Harmoniques exactes (k cycles sur 6.0 s -> continuité C-infinie au point de bouclage)
            // 216/6 = 36 Hz, 324/6 = 54 Hz, 432/6 = 72 Hz, 648/6 = 108 Hz, 972/6 = 162 Hz
            double subL = Math.sin(216.0 * u) * 0.068 + Math.sin(324.0 * u) * 0.036;
            double subR = Math.sin(217.0 * u) * 0.068 + Math.sin(323.0 * u) * 0.036;

            double droneL = (Math.sin(432.0 * u) * 0.044
                    + Math.sin(648.0 * u) * 0.025 * breath2
                    + Math.sin(972.0 * u) * hiScale) * breath1;
            double droneR = (Math.sin(433.0 * u) * 0.044
                    + Math.sin(647.0 * u) * 0.025 * breath2
                    + Math.sin(971.0 * u) * hiScale) * breath1;

            double cutoff = 115.0 + 95.0 * (0.5 + 0.5 * sinU);
            double alpha = INV_SR / (INV_TWO_PI / cutoff + INV_SR);

            lp1L += alpha * (noiseL[i] * 0.16 - lp1L);
            lp1R += alpha * (noiseR[i] * 0.16 - lp1R);
            lp2L += alpha * (lp1L - lp2L);
            lp2R += alpha * (lp1R - lp2R);

            writeStereoFrame(out, i, subL + droneL + lp2L * 0.52, subR + droneR + lp2R * 0.52);
        }
        return out;
    }

    /**
     * Émergence cinématique hors de l'Horizon des Événements (3.05 s, stéréo spatiale).
     */
    public static byte[] synthBlackHoleEmergence() {
        int frames = (int) (SAMPLE_RATE * 3.05F);
        byte[] out = new byte[frames * 4];
        Random rng = new Random(0x4D415348L);
        double invFrames = 1.0 / (double) frames;
        final double dH1L = TWO_PI_OVER_SR * 73.42, dH1R = TWO_PI_OVER_SR * 73.68;
        final double dH2L = TWO_PI_OVER_SR * 110.00, dH2R = TWO_PI_OVER_SR * 109.65;
        final double dH3L = TWO_PI_OVER_SR * 164.81, dH3R = TWO_PI_OVER_SR * 165.22;
        final double dH4L = TWO_PI_OVER_SR * 220.00, dH4R = TWO_PI_OVER_SR * 219.45;
        final double invBellSigma = 1.0 / 0.58;

        double subPhase = 0.0;
        double h1L = 0.0, h1R = 0.0, h2L = 0.0, h2R = 0.0;
        double h3L = 0.0, h3R = 0.0, h4L = 0.0, h4R = 0.0;
        double lpL = 0.0, lpR = 0.0, lp2L = 0.0, lp2R = 0.0;

        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double p = i * invFrames;

            double masterEnv = smoothstep(0.0, 0.30, t) * (1.0 - smoothstep(1.85, 3.05, t));
            double subFreq = 31.0 + 24.0 * smoothstep(0.0, 1.8, t);
            subPhase += TWO_PI_OVER_SR * subFreq;
            double sub = Math.sin(subPhase) * 0.24 * (1.0 - 0.35 * p);

            double swell = smoothstep(0.18, 1.35, t);
            h1L += dH1L; h1R += dH1R;
            h2L += dH2L; h2R += dH2R;
            h3L += dH3L; h3R += dH3R;
            h4L += dH4L; h4R += dH4R;

            double padL = (Math.sin(h1L) * 0.14 + Math.sin(h2L) * 0.11 + Math.sin(h3L) * 0.065 + Math.sin(h4L) * 0.045) * swell;
            double padR = (Math.sin(h1R) * 0.14 + Math.sin(h2R) * 0.11 + Math.sin(h3R) * 0.065 + Math.sin(h4R) * 0.045) * swell;

            double bellArg = (t - 0.82) * invBellSigma;
            double airGain = 0.13 * Math.exp(-(bellArg * bellArg));
            double whiteL = (rng.nextDouble() * 2.0 - 1.0) * airGain;
            double whiteR = (rng.nextDouble() * 2.0 - 1.0) * airGain;

            double cutoffHz = 90.0 + 1950.0 * smoothstep(0.05, 1.45, t);
            double alpha = INV_SR / (INV_TWO_PI / cutoffHz + INV_SR);

            lpL += alpha * ((padL + whiteL) - lpL);
            lpR += alpha * ((padR + whiteR) - lpR);
            lp2L += alpha * (lpL - lp2L);
            lp2R += alpha * (lpR - lp2R);

            double envScale = masterEnv * 0.72;
            writeStereoFrame(out, i, (sub + lp2L) * envScale, (sub + lp2R) * envScale);
        }
        return out;
    }

    private static byte[] synthHover() {
        int frames = (int) (SAMPLE_RATE * 0.022F);
        byte[] out = new byte[frames * 4];
        double invFrames = 1.0 / (double) frames;
        double phase = 0.0;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double freq = 1320.0 - 420.0 * (i * invFrames);
            phase += TWO_PI_OVER_SR * freq;
            double env = Math.sin(0.5 * Math.PI * Math.min(1.0, i / 45.0)) * Math.exp(-t * 210.0);
            double s = Math.sin(phase) * env * 0.042;
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    private static byte[] synthClick() {
        int frames = (int) (SAMPLE_RATE * 0.046F);
        byte[] out = new byte[frames * 4];
        final double dP2 = TWO_PI_OVER_SR * 1680.0;
        double p1 = 0.0, p2 = 0.0;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double fBody = 310.0 * Math.exp(-t * 48.0) + 95.0;
            p1 += TWO_PI_OVER_SR * fBody;
            p2 += dP2;
            double att = Math.min(1.0, i / 32.0);
            double s = (Math.sin(p1) * Math.exp(-t * 95.0) * 0.13 + Math.sin(p2) * Math.exp(-t * 260.0) * 0.045) * att;
            writeStereoFrame(out, i, s, s);
        }
        return out;
    }

    private static byte[] synthToggle(boolean on) {
        int frames = (int) (SAMPLE_RATE * 0.072F);
        byte[] out = new byte[frames * 4];
        double p1 = 0.0, p2 = 0.0;
        double fStart = on ? 440.0 : 587.33;
        double fDelta = (on ? 659.25 : 392.00) - fStart;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            double f = fStart + fDelta * smoothstep(0.0, 0.032, t);
            double step = TWO_PI_OVER_SR * f;
            p1 += step;
            p2 += step * 2.0;
            double env = Math.min(1.0, i / 40.0) * Math.exp(-t * 58.0);
            double s = (Math.sin(p1) * 0.11 + Math.sin(p2) * 0.03) * env;
            writeStereoFrame(out, i, s * 0.96, s * 1.04);
        }
        return out;
    }

    private static byte[] synthMenuOpen() {
        int frames = (int) (SAMPLE_RATE * 0.14F);
        byte[] out = new byte[frames * 4];
        final double dP2 = TWO_PI_OVER_SR * 587.33;
        double p1 = 0.0, p2 = 0.0;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            p1 += TWO_PI_OVER_SR * (293.66 + 80.0 * smoothstep(0.0, 0.10, t));
            p2 += dP2;
            double env = smoothstep(0.0, 0.018, t) * Math.exp(-t * 28.0);
            double s = (Math.sin(p1) * 0.085 + Math.sin(p2) * 0.035) * env;
            writeStereoFrame(out, i, s * 0.94, s * 1.06);
        }
        return out;
    }

    private static byte[] synthJoin() {
        int frames = (int) (SAMPLE_RATE * 0.24F);
        byte[] out = new byte[frames * 4];
        final double dP1 = TWO_PI_OVER_SR * 440.0;
        final double dP2 = TWO_PI_OVER_SR * 554.37;
        final double dP3 = TWO_PI_OVER_SR * 659.25;
        double p1 = 0.0, p2 = 0.0, p3 = 0.0;
        for (int i = 0; i < frames; i++) {
            double t = i * INV_SR;
            p1 += dP1;
            p2 += dP2;
            p3 += dP3;
            double s1 = Math.sin(p1);
            double s2 = Math.sin(p2);
            double s3 = Math.sin(p3);
            double env1 = smoothstep(0.0, 0.012, t) * Math.exp(-t * 18.0);
            double env2 = smoothstep(0.035, 0.055, t) * Math.exp(-Math.max(0.0, t - 0.035) * 16.0);
            writeStereoFrame(
                    out,
                    i,
                    s1 * 0.09 * env1 + s2 * 0.06 * env1 + s3 * 0.08 * env2,
                    s1 * 0.08 * env1 + s2 * 0.07 * env1 + s3 * 0.09 * env2
            );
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
