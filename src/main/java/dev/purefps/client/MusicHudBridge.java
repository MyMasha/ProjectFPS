package dev.purefps.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import dev.purefps.core.HudCache;
import dev.purefps.core.PureFPSIo;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;

import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Comparator;

/**
 * Pont asynchrone zéro-FPS entre le launcher MashClient ({@code <mcDataDir>/cache/now_playing.json})
 * et le widget HUD {@code hud_music} :
 * - Thread daemon léger {@code "MashClient-MusicHudBridge"} démarré paresseusement uniquement quand
 *   {@link MashFlags#hudMusic} est actif, et parqué sans réveil (0 % CPU) dès qu'il est désactivé.
 * - Sonde {@code lastModified()} + {@code length()} toutes les 350 ms -> 0 lecture disque si inchangé.
 * - Lecture UTF-8 bornée ({@code <= 128 Ko}) et snapshot immuable {@code volatile} avec tableaux primitifs
 *   triés {@code long[] lyricTimesMs} + {@code String[] lyricTexts} -> 0 allocation par frame en jeu.
 */
public final class MusicHudBridge {

    public static final String CACHE_DIR_NAME = "cache";
    public static final String CACHE_FILE_NAME = "now_playing.json";
    public static final long POLL_INTERVAL_MS = 350L;
    public static final int MAX_JSON_BYTES = 128 * 1024;
    public static final long STALE_PAUSED_MS = 180_000L;
    private static final int MAX_LYRIC_LINES = 2048;

    private static final long[] EMPTY_LONGS = new long[0];
    private static final String[] EMPTY_STRINGS = new String[0];

    // Cache zéro-allocation pour 00:00 .. 09:59 (couvre >99 % des morceaux en O(1) sans verrou)
    private static final int MM_SS_CACHE_MAX_SEC = 600;
    private static final String[] MM_SS_CACHE = new String[MM_SS_CACHE_MAX_SEC];

    private static final Object LIFECYCLE_LOCK = new Object();
    private static final Object POLL_WAKE_LOCK = new Object();

    private static volatile boolean running = false;
    private static volatile Thread workerThread = null;
    private static volatile File configuredMcDataDir = null;
    private static volatile MusicSnapshot currentSnapshot = null;

    // État du polling fichier (uniquement accédé par le thread worker ou par tests synchrones)
    private static final Object POLL_IO_LOCK = new Object();
    private static boolean lastFileExisted = false;
    private static long lastFileMtime = Long.MIN_VALUE;
    private static long lastFileLength = -1L;
    private static int consecutiveParseFailures = 0;

    public static final class MusicSnapshot {
        public final boolean enabled;
        public final boolean playing;
        public final String status;
        public final String source;
        public final String sourceLabel;
        public final String title;
        public final String artist;
        public final String album;
        public final long positionMs;
        public final long durationMs;
        public final long updatedAtMs;
        public final String lyricsStatus;
        public final long[] lyricTimesMs;
        public final String[] lyricTexts;
        public final String plainLyrics;
        public final String firstPlainLine;

        public MusicSnapshot(
                boolean enabled,
                boolean playing,
                String status,
                String source,
                String sourceLabel,
                String title,
                String artist,
                String album,
                long positionMs,
                long durationMs,
                long updatedAtMs,
                String lyricsStatus,
                long[] lyricTimesMs,
                String[] lyricTexts,
                String plainLyrics
        ) {
            this.enabled = enabled;
            this.playing = playing;
            this.status = status != null ? status : "";
            this.source = source != null ? source : "";
            this.sourceLabel = sourceLabel != null ? sourceLabel : "";
            this.title = title != null ? title : "";
            this.artist = artist != null ? artist : "";
            this.album = album != null ? album : "";
            this.positionMs = Math.max(0L, positionMs);
            this.durationMs = Math.max(0L, durationMs);
            this.updatedAtMs = Math.max(0L, updatedAtMs);
            this.lyricsStatus = lyricsStatus != null ? lyricsStatus : "";
            this.lyricTimesMs = lyricTimesMs != null ? lyricTimesMs : EMPTY_LONGS;
            this.lyricTexts = lyricTexts != null ? lyricTexts : EMPTY_STRINGS;
            this.plainLyrics = plainLyrics != null ? plainLyrics : "";
            this.firstPlainLine = extractFirstPlainLine(this.plainLyrics);
        }

        public boolean hasTrack() {
            if (!enabled || title.isEmpty()) {
                return false;
            }
            return !"stopped".equalsIgnoreCase(status)
                    && !"idle".equalsIgnoreCase(status)
                    && !"closed".equalsIgnoreCase(status);
        }

        public boolean hasSyncedLyrics() {
            return lyricTimesMs.length > 0 && lyricTexts.length == lyricTimesMs.length;
        }

        public boolean isInstrumental() {
            return "instrumental".equalsIgnoreCase(lyricsStatus);
        }
    }

    private MusicHudBridge() {
    }

    public static void setMcDataDir(File mcDataDir) {
        if (mcDataDir == null) {
            return;
        }
        File prev = configuredMcDataDir;
        configuredMcDataDir = mcDataDir;
        if (prev == null || !prev.equals(mcDataDir)) {
            synchronized (POLL_IO_LOCK) {
                lastFileExisted = false;
                lastFileMtime = Long.MIN_VALUE;
                lastFileLength = -1L;
                consecutiveParseFailures = 0;
            }
            synchronized (POLL_WAKE_LOCK) {
                POLL_WAKE_LOCK.notifyAll();
            }
        }
    }

    public static void onFlagUpdated(boolean hudMusicEnabled) {
        if (hudMusicEnabled) {
            ensureStarted();
        }
        synchronized (POLL_WAKE_LOCK) {
            POLL_WAKE_LOCK.notifyAll();
        }
    }

    public static void ensureStarted() {
        if (!MashFlags.hudMusic) {
            return;
        }
        if (running && workerThread != null && workerThread.isAlive()) {
            return;
        }
        synchronized (LIFECYCLE_LOCK) {
            if (!MashFlags.hudMusic) {
                return;
            }
            if (running && workerThread != null && workerThread.isAlive()) {
                return;
            }
            running = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPollLoop();
                }
            }, "MashClient-MusicHudBridge");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            workerThread = t;
            t.start();
        }
    }

    public static void shutdown() {
        Thread t;
        synchronized (LIFECYCLE_LOCK) {
            running = false;
            t = workerThread;
            workerThread = null;
            synchronized (POLL_WAKE_LOCK) {
                POLL_WAKE_LOCK.notifyAll();
            }
            if (t != null) {
                t.interrupt();
            }
        }
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(250L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static void resetForTest() {
        shutdown();
        synchronized (POLL_IO_LOCK) {
            lastFileExisted = false;
            lastFileMtime = Long.MIN_VALUE;
            lastFileLength = -1L;
            consecutiveParseFailures = 0;
            currentSnapshot = null;
        }
    }

    /**
     * Lecture O(1) zéro-allocation du dernier snapshot musical connu.
     * Démarre paresseusement le thread daemon si {@code hud_music} est actif.
     */
    public static MusicSnapshot getSnapshot() {
        if (MashFlags.hudMusic && !running) {
            ensureStarted();
        }
        return currentSnapshot;
    }

    /**
     * Indique si le snapshot est vide, désactivé ou expiré (en pause depuis plus de 180 s).
     */
    public static boolean isExpired(MusicSnapshot snap, long nowMs) {
        if (snap == null || !snap.hasTrack()) {
            return true;
        }
        if (!snap.playing && snap.updatedAtMs > 0L) {
            long ageMs = nowMs - snap.updatedAtMs;
            if (ageMs > STALE_PAUSED_MS) {
                return true;
            }
        }
        return false;
    }

    /**
     * Calcule la position effective du morceau à {@code nowMs} sans aucune allocation :
     * - Si {@code snap.playing} : interpole {@code positionMs + (nowMs - updatedAtMs)}, clampé à {@code durationMs}.
     * - Si {@code !snap.playing} et {@code nowMs - updatedAtMs > 180_000L} (ou snapshot vide/désactivé) :
     *   retourne {@code -1L} (expiré).
     */
    public static long computeEffectivePositionMs(MusicSnapshot snap, long nowMs) {
        if (isExpired(snap, nowMs)) {
            return -1L;
        }
        long pos = snap.positionMs;
        if (snap.playing && snap.updatedAtMs > 0L) {
            long elapsed = nowMs - snap.updatedAtMs;
            if (elapsed > 0L) {
                pos += elapsed;
            }
        }
        if (pos < 0L) {
            pos = 0L;
        }
        if (snap.durationMs > 0L && pos > snap.durationMs) {
            pos = snap.durationMs;
        }
        return pos;
    }

    /**
     * Recherche binaire O(log N) zéro-allocation de l'index de parole synchronisée active à {@code posMs}.
     * Retourne le plus grand index {@code i} tel que {@code lyricTimesMs[i] <= posMs}, ou {@code -1} avant la 1re ligne.
     */
    public static int findActiveLyricIndex(MusicSnapshot snap, long posMs) {
        if (snap == null || posMs < 0L) {
            return -1;
        }
        long[] times = snap.lyricTimesMs;
        int len = times.length;
        if (len == 0 || snap.lyricTexts.length != len || posMs < times[0]) {
            return -1;
        }
        int lo = 0;
        int hi = len - 1;
        int ans = -1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            if (times[mid] <= posMs) {
                ans = mid;
                lo = mid + 1;
            } else {
                hi = mid - 1;
            }
        }
        return ans;
    }

    /**
     * Formate une durée en millisecondes au format {@code mm:ss} (zéro-allocation en cache pour {@code 00:00..09:59}).
     */
    public static String formatTimeMmSs(long ms) {
        long safeMs = ms > 0L ? ms : 0L;
        long totalSec = safeMs / 1000L;
        if (totalSec < MM_SS_CACHE_MAX_SEC) {
            int idx = (int) totalSec;
            String cached = MM_SS_CACHE[idx];
            if (cached != null) {
                return cached;
            }
            int min = idx / 60;
            int sec = idx % 60;
            char[] buf = new char[5];
            buf[0] = (char) ('0' + (min / 10));
            buf[1] = (char) ('0' + (min % 10));
            buf[2] = ':';
            buf[3] = (char) ('0' + (sec / 10));
            buf[4] = (char) ('0' + (sec % 10));
            String built = new String(buf);
            MM_SS_CACHE[idx] = built;
            return built;
        }
        long min = totalSec / 60L;
        int sec = (int) (totalSec % 60L);
        StringBuilder sb = new StringBuilder(8);
        if (min < 10L) {
            sb.append('0');
        }
        sb.append(min).append(':');
        if (sec < 10) {
            sb.append('0');
        }
        sb.append(sec);
        return sb.toString();
    }

    private static void runPollLoop() {
        while (running) {
            if (MashFlags.hudMusic) {
                File dir = resolveMcDataDir();
                if (dir != null) {
                    File file = new File(new File(dir, CACHE_DIR_NAME), CACHE_FILE_NAME);
                    pollFileNow(file);
                }
            }
            synchronized (POLL_WAKE_LOCK) {
                if (!running) {
                    break;
                }
                try {
                    if (!MashFlags.hudMusic) {
                        POLL_WAKE_LOCK.wait();
                    } else {
                        POLL_WAKE_LOCK.wait(POLL_INTERVAL_MS);
                    }
                } catch (InterruptedException ignored) {
                    if (!running) {
                        break;
                    }
                }
            }
        }
    }

    private static File resolveMcDataDir() {
        File dir = configuredMcDataDir;
        if (dir != null) {
            return dir;
        }
        try {
            Minecraft mc = Minecraft.getMinecraft();
            if (mc != null && mc.mcDataDir != null) {
                configuredMcDataDir = mc.mcDataDir;
                return mc.mcDataDir;
            }
        } catch (Exception | LinkageError ignored) {
        }
        return null;
    }

    /**
     * Vérifie {@code lastModified()} et {@code length()} avant toute lecture disque :
     * retourne {@code true} uniquement si le snapshot en mémoire a effectivement été mis à jour.
     */
    public static boolean pollFileNow(File file) {
        synchronized (POLL_IO_LOCK) {
            if (file == null || !file.isFile()) {
                if (lastFileExisted || currentSnapshot != null) {
                    lastFileExisted = false;
                    lastFileMtime = Long.MIN_VALUE;
                    lastFileLength = -1L;
                    consecutiveParseFailures = 0;
                    currentSnapshot = null;
                    HudCache.markDirty();
                    return true;
                }
                return false;
            }

            long mtime = file.lastModified();
            long len = file.length();
            if (lastFileExisted && mtime == lastFileMtime && len == lastFileLength) {
                return false;
            }

            if (!PureFPSIo.isSafeRegularFile(file)) {
                return false;
            }
            if (len <= 0L) {
                return false;
            }
            if (len > MAX_JSON_BYTES) {
                lastFileExisted = true;
                lastFileMtime = mtime;
                lastFileLength = len;
                consecutiveParseFailures = 0;
                return false;
            }

            byte[] raw;
            try (FileInputStream fis = new FileInputStream(file)) {
                raw = PureFPSIo.readAllBytesBounded(fis, MAX_JSON_BYTES);
            } catch (Exception | LinkageError ignored) {
                // Fichier temporairement verrouillé pendant une écriture : réessaie au prochain cycle
                return false;
            }
            if (raw == null || raw.length == 0) {
                return false;
            }

            String jsonText = new String(raw, StandardCharsets.UTF_8);
            MusicSnapshot parsed = parseJson(jsonText);
            if (parsed != null) {
                lastFileExisted = true;
                lastFileMtime = mtime;
                lastFileLength = len;
                consecutiveParseFailures = 0;
                currentSnapshot = parsed;
                HudCache.markDirty();
                return true;
            }

            consecutiveParseFailures++;
            if (consecutiveParseFailures >= 2) {
                lastFileExisted = true;
                lastFileMtime = mtime;
                lastFileLength = len;
            }
            return false;
        }
    }

    /**
     * Parse le JSON {@code now_playing.json} en un {@link MusicSnapshot} immuable avec paroles triées par {@code time_ms}.
     */
    public static MusicSnapshot parseJson(String json) {
        if (json == null || json.isEmpty()) {
            return null;
        }
        try {
            JsonElement rootEl = new JsonParser().parse(json);
            if (rootEl == null || !rootEl.isJsonObject()) {
                return null;
            }
            JsonObject obj = rootEl.getAsJsonObject();

            boolean enabled = readBool(obj, "enabled", true);
            String status = readString(obj, "status", "").trim();
            boolean playing = readBool(obj, "playing", "playing".equalsIgnoreCase(status));
            String source = readString(obj, "source", "").trim().toLowerCase(java.util.Locale.ROOT);
            String sourceLabel = sanitizeSingleLine(readString(obj, "source_label", ""));
            String title = sanitizeSingleLine(readString(obj, "title", ""));
            String artist = sanitizeSingleLine(readString(obj, "artist", ""));
            String album = sanitizeSingleLine(readString(obj, "album", ""));
            long positionMs = Math.max(0L, readLong(obj, "position_ms", 0L));
            long durationMs = Math.max(0L, readLong(obj, "duration_ms", 0L));
            long updatedAtMs = Math.max(0L, readLong(obj, "updated_at_ms", 0L));
            String lyricsStatus = readString(obj, "lyrics_status", "").trim().toLowerCase(java.util.Locale.ROOT);
            String plainLyrics = readString(obj, "plain_lyrics", "");

            long[] times = EMPTY_LONGS;
            String[] texts = EMPTY_STRINGS;
            JsonElement lyricsEl = obj.get("synced_lyrics");
            if (lyricsEl != null && lyricsEl.isJsonArray()) {
                JsonArray arr = lyricsEl.getAsJsonArray();
                int rawCount = Math.min(arr.size(), MAX_LYRIC_LINES);
                if (rawCount > 0) {
                    long[] tmpTimes = new long[rawCount];
                    String[] tmpTexts = new String[rawCount];
                    int valid = 0;
                    boolean sorted = true;
                    long prevTime = Long.MIN_VALUE;

                    for (int i = 0; i < rawCount; i++) {
                        JsonElement itemEl = arr.get(i);
                        if (itemEl == null || !itemEl.isJsonObject()) {
                            continue;
                        }
                        JsonObject lineObj = itemEl.getAsJsonObject();
                        JsonElement tEl = lineObj.get("time_ms");
                        if (tEl == null || !tEl.isJsonPrimitive()) {
                            continue;
                        }
                        long tMs = readLong(lineObj, "time_ms", -1L);
                        if (tMs < 0L) {
                            continue;
                        }
                        String lineText = sanitizeSingleLine(readString(lineObj, "text", ""));
                        if (valid > 0 && tMs < prevTime) {
                            sorted = false;
                        }
                        tmpTimes[valid] = tMs;
                        tmpTexts[valid] = lineText;
                        prevTime = tMs;
                        valid++;
                    }

                    if (valid > 0) {
                        if (sorted) {
                            times = (valid == rawCount) ? tmpTimes : Arrays.copyOf(tmpTimes, valid);
                            texts = (valid == rawCount) ? tmpTexts : Arrays.copyOf(tmpTexts, valid);
                        } else {
                            Integer[] order = new Integer[valid];
                            for (int i = 0; i < valid; i++) {
                                order[i] = i;
                            }
                            final long[] sortTimes = tmpTimes;
                            Arrays.sort(order, new Comparator<Integer>() {
                                @Override
                                public int compare(Integer a, Integer b) {
                                    return Long.compare(sortTimes[a], sortTimes[b]);
                                }
                            });
                            times = new long[valid];
                            texts = new String[valid];
                            for (int i = 0; i < valid; i++) {
                                int srcIdx = order[i];
                                times[i] = tmpTimes[srcIdx];
                                texts[i] = tmpTexts[srcIdx];
                            }
                        }
                    }
                }
            }

            return new MusicSnapshot(
                    enabled,
                    playing,
                    status,
                    source,
                    sourceLabel,
                    title,
                    artist,
                    album,
                    positionMs,
                    durationMs,
                    updatedAtMs,
                    lyricsStatus,
                    times,
                    texts,
                    plainLyrics
            );
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static boolean readBool(JsonObject obj, String key, boolean def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return def;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (prim.isBoolean()) {
            return prim.getAsBoolean();
        }
        if (prim.isString()) {
            String s = prim.getAsString();
            if ("true".equalsIgnoreCase(s)) return true;
            if ("false".equalsIgnoreCase(s)) return false;
        }
        return def;
    }

    private static String readString(JsonObject obj, String key, String def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return def;
        }
        try {
            String s = el.getAsString();
            return s != null ? s : def;
        } catch (Exception ignored) {
            return def;
        }
    }

    private static long readLong(JsonObject obj, String key, long def) {
        JsonElement el = obj.get(key);
        if (el == null || el.isJsonNull() || !el.isJsonPrimitive()) {
            return def;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        try {
            return prim.getAsLong();
        } catch (Exception ignored) {
            try {
                double d = prim.getAsDouble();
                return Double.isFinite(d) ? Math.round(d) : def;
            } catch (Exception ignored2) {
                return def;
            }
        }
    }

    private static String extractFirstPlainLine(String plainLyrics) {
        if (plainLyrics == null || plainLyrics.isEmpty()) {
            return "";
        }
        int len = plainLyrics.length();
        int lineStart = 0;
        while (lineStart < len) {
            int nl = plainLyrics.indexOf('\n', lineStart);
            int lineEnd = nl >= 0 ? nl : len;
            String candidate = sanitizeSingleLine(plainLyrics.substring(lineStart, lineEnd));
            if (!candidate.isEmpty()) {
                return candidate;
            }
            if (nl < 0) {
                break;
            }
            lineStart = nl + 1;
        }
        return "";
    }

    /**
     * Normalise une chaîne d'affichage HUD sur 1 seule ligne (remplace sauts de ligne/contrôles
     * et guillemets typographiques absents de l'atlas SmoothFontRenderer).
     */
    private static String sanitizeSingleLine(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        int len = raw.length();
        StringBuilder sb = new StringBuilder(Math.min(len, 160));
        boolean prevSpace = true;
        for (int i = 0; i < len; i++) {
            char c = raw.charAt(i);
            if (c == '\u00a7' && i + 1 < len) {
                i++;
                continue;
            }
            if (c == '\r' || c == '\n' || c == '\t' || c == ' ') {
                if (!prevSpace) {
                    sb.append(' ');
                    prevSpace = true;
                }
                continue;
            }
            if (c < 0x20 || c == 0x7F) {
                continue;
            }
            if (c == '\u2018') {
                c = '\'';
            } else if (c == '\u201C' || c == '\u201D') {
                c = '"';
            }
            sb.append(c);
            prevSpace = false;
        }
        int outLen = sb.length();
        if (outLen > 0 && sb.charAt(outLen - 1) == ' ') {
            sb.setLength(outLen - 1);
        }
        return sb.toString();
    }
}
