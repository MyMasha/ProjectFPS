package dev.purefps.client.audio;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.WString;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.PureFPSIo;
import dev.purefps.module.MashFlags;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Configurateur basse latence OpenAL Soft (WASAPI mmdevapi) & régulateur anti-saturation SoundManager :
 * - Par défaut, l'OpenAL64.dll (OpenAL Soft 1.15.1) embarquée avec LWJGL 2.9.4 ouvre un tampon de
 *   4 x 1024 échantillons à 44.1 kHz (~93 ms de latence interne, voire 180+ ms en repli DirectSound).
 * - Génère config/mashclient_alsoft.ini (drivers=mmdevapi,dsound, periods=3, period_size=320 -> aligné
 *   par MMDevApiResetPlayback sur exactement 2 périodes matérielles WASAPI de 10 ms = ~20 ms au total)
 *   et injecte ALSOFT_CONF dans le bloc d'environnement Win32 AVANT le chargement de OpenAL64.dll.
 * - Fournit également le limiteur O(1) par tick (wld_sound_limiter) afin d'éviter l'engorgement du
 *   CommandThread Paulscode lors des salves d'explosions TNT / Fireball / cosmétiques de lobby.
 */
public final class LowLatencyAudioConfigurator {

    public static final String ALSOFT_INI_FILENAME = "mashclient_alsoft.ini";
    public static final int TARGET_NORMAL_CHANNELS = 64;
    public static final int TARGET_STREAMING_CHANNELS = 8;

    private static final boolean IS_WINDOWS =
            System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");

    private static final AtomicBoolean ENV_APPLIED = new AtomicBoolean(false);
    private static final Object CONFIG_IO_LOCK = new Object();
    private static final Object DEVICE_ENUM_LOCK = new Object();
    private static final Object DEVICE_SWITCH_LOCK = new Object();

    // État O(1) zéro-boxing du limiteur de sons par tick client ({tickEpoch, count})
    private static final Object LIMITER_LOCK = new Object();
    private static final int MAX_TRACKED_SOUNDS_PER_TICK = 512;
    private static int currentSoundTick = Integer.MIN_VALUE;
    private static int soundTickEpoch = 0;
    private static final Map<String, int[]> perTickSoundCounts = new HashMap<>(64);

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
        StringBuilder sb = new StringBuilder(256);
        sb.append("# MashClient 1.0.0 — Profil OpenAL Soft WASAPI Basse Latence\n")
                .append("[general]\n")
                .append("drivers = mmdevapi,dsound\n")
                .append("periods = 3\n")
                .append("period_size = 320\n")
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
     * Écrit mashclient_alsoft.ini et positionne ALSOFT_CONF / ALSOFT_DRIVERS au niveau Win32
     * avant que LibraryLWJGLOpenAL n'appelle System.loadLibrary("OpenAL64").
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
     * Énumère les périphériques de sortie audio disponibles via OpenAL Soft (ALC_ALL_DEVICES_SPECIFIER 0x1013)
     * avec lecture de la liste double-null-terminée en mémoire native, et repli Java Sound AudioSystem.
     */
    public static List<String> listAvailableOutputDevices(boolean forceRefresh) {
        long nowNs = System.nanoTime();
        List<String> cached = cachedOutputDevices;
        long lastNs = lastDeviceEnumNs;
        if (!forceRefresh && !cached.isEmpty() && lastNs != 0L && (nowNs - lastNs) >= 0L && (nowNs - lastNs) < DEVICE_CACHE_TTL_NS) {
            return cached;
        }
        synchronized (DEVICE_ENUM_LOCK) {
            nowNs = System.nanoTime();
            cached = cachedOutputDevices;
            lastNs = lastDeviceEnumNs;
            if (!forceRefresh && !cached.isEmpty() && lastNs != 0L && (nowNs - lastNs) >= 0L && (nowNs - lastNs) < DEVICE_CACHE_TTL_NS) {
                return cached;
            }

            List<String> result = new ArrayList<>();
            try {
                if (org.lwjgl.openal.AL.isCreated() && org.lwjgl.openal.AL.getContext() != null) {
                    readOpenAlMultiString(ALC_ALL_DEVICES_SPECIFIER, result);
                    readOpenAlMultiString(org.lwjgl.openal.ALC10.ALC_DEVICE_SPECIFIER, result);
                    tryAddAlcString(ALC_DEFAULT_ALL_DEVICES_SPECIFIER, result);
                    tryAddAlcString(org.lwjgl.openal.ALC10.ALC_DEFAULT_DEVICE_SPECIFIER, result);
                }
            } catch (Exception | LinkageError ignored) {
            }

            // Compléter / replier avec les périphériques de lecture Java Sound (WASAPI / DirectAudio)
            try {
                javax.sound.sampled.Mixer.Info[] mixers = javax.sound.sampled.AudioSystem.getMixerInfo();
                if (mixers != null) {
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
                }
            } catch (Exception | LinkageError ignored) {
            }

            cachedOutputDevices = Collections.unmodifiableList(result);
            lastDeviceEnumNs = System.nanoTime();
            return cachedOutputDevices;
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
            java.lang.reflect.Method nalcGetString =
                    org.lwjgl.openal.ALC10.class.getDeclaredMethod("nalcGetString", long.class, int.class);
            nalcGetString.setAccessible(true);
            Object ret = nalcGetString.invoke(null, 0L, pname);
            if (ret instanceof Long) {
                long addr = (Long) ret;
                if (addr != 0L) {
                    com.sun.jna.Pointer ptr = new com.sun.jna.Pointer(addr);
                    long offset = 0L;
                    for (int i = 0; i < 32 && offset < 16384L; i++) {
                        if (ptr.getByte(offset) == 0) {
                            break;
                        }
                        int len = 0;
                        while (len < 512 && ptr.getByte(offset + len) != 0) {
                            len++;
                        }
                        if (len >= 512) {
                            break;
                        }
                        addUniqueDevice(out, new String(ptr.getByteArray(offset, len), StandardCharsets.UTF_8).trim());
                        offset += (len + 1);
                    }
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
        List<String> devices = listAvailableOutputDevices(true);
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
        PureFPSConfig.audioOutputDevice = choices.get((idx + 1) % choices.size());
        PureFPSConfig.save();

        applyBeforeOpenALInit(mc != null ? mc.mcDataDir : new File("."));

        if (mc != null && mc.getSoundHandler() != null) {
            try {
                for (java.lang.reflect.Field f : net.minecraft.client.audio.SoundHandler.class.getDeclaredFields()) {
                    if (net.minecraft.client.audio.SoundManager.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        net.minecraft.client.audio.SoundManager sm =
                                (net.minecraft.client.audio.SoundManager) f.get(mc.getSoundHandler());
                        if (sm != null) {
                            sm.reloadSoundSystem();
                        }
                        break;
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static void destroyContextAndCloseDevice(org.lwjgl.openal.ALCcontext ctx, org.lwjgl.openal.ALCdevice dev) {
        if (ctx != null) {
            try {
                org.lwjgl.openal.ALC10.alcDestroyContext(ctx);
            } catch (Exception | LinkageError ignored) {
            }
        }
        if (dev != null) {
            try {
                org.lwjgl.openal.ALC10.alcCloseDevice(dev);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    /**
     * Vérifie après AL.create() que le contexte OpenAL actif est bien ouvert sur le périphérique
     * sélectionné dans PureFPSConfig.audioOutputDevice (et bascule le contexte ALC10 si nécessaire).
     */
    public static void ensureOpenALBoundToConfiguredDevice() {
        String target = sanitizeIniDeviceName(PureFPSConfig.audioOutputDevice);
        if (target.isEmpty()) {
            return;
        }
        synchronized (DEVICE_SWITCH_LOCK) {
            try {
                if (!org.lwjgl.openal.AL.isCreated() || org.lwjgl.openal.AL.getContext() == null) {
                    return;
                }
                org.lwjgl.openal.ALCdevice currentDev = org.lwjgl.openal.AL.getDevice();
                if (currentDev == null) {
                    return;
                }
                String currentSpec = "";
                try {
                    currentSpec = org.lwjgl.openal.ALC10.alcGetString(currentDev, ALC_ALL_DEVICES_SPECIFIER);
                    if (currentSpec == null || currentSpec.isEmpty()) {
                        currentSpec = org.lwjgl.openal.ALC10.alcGetString(currentDev, org.lwjgl.openal.ALC10.ALC_DEVICE_SPECIFIER);
                    }
                } catch (Exception | LinkageError ignored) {
                }
                if (currentSpec != null && (currentSpec.equalsIgnoreCase(target)
                        || currentSpec.toLowerCase(Locale.ROOT).contains(target.toLowerCase(Locale.ROOT)))) {
                    return;
                }
                org.lwjgl.openal.ALCdevice newDevice = org.lwjgl.openal.ALC10.alcOpenDevice(target);
                if (newDevice == null && !target.startsWith("OpenAL Soft on ")) {
                    newDevice = org.lwjgl.openal.ALC10.alcOpenDevice("OpenAL Soft on " + target);
                }
                if (newDevice == null || newDevice == currentDev) {
                    return;
                }
                org.lwjgl.openal.ALCcontext newCtx = org.lwjgl.openal.ALC10.alcCreateContext(newDevice, (java.nio.IntBuffer) null);
                if (newCtx == null) {
                    destroyContextAndCloseDevice(null, newDevice);
                    return;
                }
                org.lwjgl.openal.ALCcontext oldCtx = org.lwjgl.openal.AL.getContext();
                MashAudioEngine.onOpenALUnloading();
                if (org.lwjgl.openal.ALC10.alcMakeContextCurrent(newCtx) == org.lwjgl.openal.ALC10.ALC_TRUE) {
                    boolean updatedLwjglHandles = false;
                    try {
                        java.lang.reflect.Field devField = org.lwjgl.openal.AL.class.getDeclaredField("device");
                        devField.setAccessible(true);
                        java.lang.reflect.Field ctxField = org.lwjgl.openal.AL.class.getDeclaredField("context");
                        ctxField.setAccessible(true);
                        devField.set(null, newDevice);
                        ctxField.set(null, newCtx);
                        updatedLwjglHandles = true;
                    } catch (Exception | LinkageError ignored) {
                    }
                    if (updatedLwjglHandles) {
                        destroyContextAndCloseDevice(oldCtx, currentDev);
                    } else {
                        // Échec mise à jour des champs statiques LWJGL : rétablir l'ancien contexte pour éviter un double-free au shutdown
                        try {
                            org.lwjgl.openal.ALC10.alcMakeContextCurrent(oldCtx);
                        } catch (Exception | LinkageError ignored) {
                        }
                        destroyContextAndCloseDevice(newCtx, newDevice);
                    }
                } else {
                    destroyContextAndCloseDevice(newCtx, newDevice);
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    private static final class Win32EnvBridge {
        public interface Win32KernelEnv extends Library {
            boolean SetEnvironmentVariableW(WString lpName, WString lpValue);
        }

        private static Win32KernelEnv kernelEnvLib;
        private static boolean kernelEnvFailed = false;

        static synchronized void setProcessEnv(String absPath, String preferredDevice) {
            if (kernelEnvFailed) {
                return;
            }
            try {
                if (kernelEnvLib == null) {
                    kernelEnvLib = (Win32KernelEnv) Native.loadLibrary("kernel32", Win32KernelEnv.class);
                }
                if (kernelEnvLib != null) {
                    kernelEnvLib.SetEnvironmentVariableW(new WString("ALSOFT_CONF"), new WString(absPath));
                    String existingDrivers = System.getenv("ALSOFT_DRIVERS");
                    if (existingDrivers == null || existingDrivers.trim().isEmpty()) {
                        kernelEnvLib.SetEnvironmentVariableW(new WString("ALSOFT_DRIVERS"), new WString("mmdevapi,dsound"));
                    }
                    WString devVal = (preferredDevice != null && !preferredDevice.isEmpty()) ? new WString(preferredDevice) : null;
                    kernelEnvLib.SetEnvironmentVariableW(new WString("ALSOFT_DEFAULT_DEVICE"), devVal);
                }
            } catch (Exception | LinkageError t) {
                kernelEnvFailed = true;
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

    public static boolean shouldAllowGameSound(int playTime, String soundLocation, boolean repeating) {
        if (repeating || !PureFPSConfig.enabled || !MashFlags.soundLimiterEnabled) {
            return true;
        }
        return allowSoundOnTick(playTime, soundLocation, MashFlags.soundLimiterMaxSame);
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
