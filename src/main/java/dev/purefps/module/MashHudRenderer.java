package dev.purefps.module;

import dev.purefps.client.ClientEventBridge;
import dev.purefps.client.CpsTracker;
import dev.purefps.client.MusicHudBridge;
import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.client.ui.SmoothFontRenderer;
import dev.purefps.client.ui.UiThemePalette;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.BorderlessWindowHelper;
import dev.purefps.core.RealPingEstimator;
import net.minecraft.client.Minecraft;
import net.minecraft.client.audio.SoundCategory;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.gui.ScaledResolution;
import net.minecraft.client.network.NetworkPlayerInfo;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.RenderHelper;
import net.minecraft.client.renderer.entity.RenderItem;
import net.minecraft.client.resources.I18n;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Blocks;
import net.minecraft.init.Items;
import net.minecraft.item.Item;
import net.minecraft.item.ItemBlock;
import net.minecraft.item.ItemBow;
import net.minecraft.item.ItemPotion;
import net.minecraft.item.ItemStack;
import net.minecraft.potion.Potion;
import net.minecraft.potion.PotionEffect;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.EnumSkyBlock;
import net.minecraft.world.biome.BiomeGenBase;
import org.lwjgl.input.Mouse;

import java.awt.Color;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Moteur de rendu HUD unifié MashClient 4.1 :
 * - Dessine les 66 modules HUD déplaçables, le Curseur Personnalisé, l'Indicateur d'Arc et l'Alerte Vie Critique.
 * - Regroupe TOUTES les formes vectorielles SDF (cartes, graphes, keystrokes, curseur) en UN SEUL appel GPU NanoUiRenderer.
 * - Lorsqu'un élément HUD est sélectionné dans le menu RSHIFT, son opacité passe automatiquement en semi-transparence
 *   (~48 %) pour permettre un placement chirurgical tout en voyant à travers !
 * - Met en cache les métriques coûteuses (inventaire, ping, RAM, biome, pack) côté tick (4 Hz) -> 0 allocation par frame.
 */
public final class MashHudRenderer {

    private static final long SESSION_START_MS = System.currentTimeMillis();

    // Télémétrie PvP & combat
    private static float lastReachBlocks = 0.0F;
    private static long lastHitTimeMs = 0L;
    private static int currentCombo = 0;
    private static int sessionHitCount = 0;
    private static float lastDamageHearts = 0.0F;
    private static float prevPlayerHealth = -1.0F;
    private static int prevHurtTime = 0;
    private static EntityLivingBase lastTargetEntity = null;
    private static long lastTargetSeenMs = 0L;

    // Cooldowns automatiques (Perle & Pomme d'Or) avec garde anti-inventaire / drop Q / mort
    private static long lastPearlThrowMs = 0L;
    private static long lastGappleEatMs = 0L;
    private static long lastHeldPearlMs = 0L;
    private static long lastHeldGappleMs = 0L;
    private static long lastDropKeyMs = 0L;
    private static int prevPearlCount = -1;
    private static int prevGappleCount = -1;

    // Chronomètre manuel
    private static boolean stopwatchRunning = false;
    private static long stopwatchAccumulatedMs = 0L;
    private static long stopwatchLastStartMs = 0L;

    // Vitesse, TPS serveur, cadence client réelle (anneau monotone 1s) & Souris
    private static float currentSpeedBps = 0.0F;
    private static float currentSpeed3DBps = 0.0F;
    private static float estimatedServerTps = 20.0F;
    private static long lastWorldTimeSample = -1L;
    private static long lastWorldWallMs = 0L;
    private static final int CLIENT_TICK_RING_SIZE = 64;
    private static final long[] CLIENT_TICK_TIMES_NS = new long[CLIENT_TICK_RING_SIZE];
    private static int clientTickRingHead = 0;
    private static int clientTickRingCount = 0;
    private static float measuredClientTps = 20.0F;
    private static int cachedClientTpsTenths = Integer.MIN_VALUE;
    private static String cachedClientTpsText = "20.0 TPS";
    private static float mouseRadarX = 0.0F;
    private static float mouseRadarY = 0.0F;

    // Graphes circulaires (64 échantillons)
    private static final int GRAPH_LEN = 48;
    private static final float[] FPS_HISTORY = new float[GRAPH_LEN];
    private static final float[] CPS_HISTORY = new float[GRAPH_LEN];
    private static final float[] PING_HISTORY = new float[GRAPH_LEN];
    private static int graphCursor = 0;
    private static long lastGraphSampleMs = 0L;

    // Frametime lissé
    private static long lastFrameNano = 0L;
    private static float smoothedFrameMs = 4.0F;

    // Caches 4 Hz (zéro surcharge pendant le rendu)
    private static long lastSlowCacheMs = 0L;
    private static int cachedPingMs = -1;
    private static int cachedRamPct = 25;
    private static String cachedRamMbText = "512 / 2048 MB";
    private static String cachedClock24 = "12:00";
    private static String cachedClock24Sec = "12:00:00";
    private static String cachedClock12 = "12:00 PM";
    private static String cachedClock12Sec = "12:00:00 PM";
    private static String cachedBiomeName = "Plains";
    private static String cachedPackName = "Default";
    private static int cachedLightLevel = 15;

    // Caches zéro-allocation pour widgets à rafraîchissement continu (supprime String.format + Regex par frame)
    private static final StringBuilder HUD_FMT_SB = new StringBuilder(64);
    private static final String[] DIRECTIONS_EN = {"N", "NE", "E", "SE", "S", "SW", "W", "NW"};
    private static final String[] DIRECTIONS_FR = {"N", "NE", "E", "SE", "S", "SO", "O", "NO"};
    private static final String[] MOON_PHASES_EN = {
            "Full Moon", "Waning Gib.", "Last Quarter", "Waning Cres.",
            "New Moon", "Waxing Cres.", "First Quarter", "Waxing Gib."
    };
    private static final String[] MOON_PHASES_FR = {
            "Pleine Lune", "Gibbeuse D.", "Dernier Q.", "Croissant D.",
            "Nouvelle Lune", "Premier C.", "Premier Q.", "Gibbeuse C."
    };
    private static final String[] CUSTOM_LABEL_PRESETS = {
            "MashClient", "MASH \u2022 FPS", "GG \u2022 FairPlay", "PvP"
    };
    private static int cachedFrameMsTenths = Integer.MIN_VALUE;
    private static String cachedFrameMsText = "4.0 ms";
    private static int cachedTpsTenths = Integer.MIN_VALUE;
    private static String cachedTpsText = "20.0 TPS";
    private static long cachedSessionSec = -1L;
    private static String cachedSessionText = "00:00";
    private static int cachedGameTimeMin = -1;
    private static String cachedGameTimeText = "12:00";
    private static int cachedReachHundredths = Integer.MIN_VALUE;
    private static boolean cachedReachLangEn = false;
    private static String cachedReachText = "0.00 blocs";
    private static int cachedSpeedScaled = Integer.MIN_VALUE;
    private static int cachedSpeedUnit = -1;
    private static String cachedSpeedText = "0.00 m/s";

    // Caches zéro-allocation pour les widgets les plus fréquents (FPS, CPS, Ping, Coords)
    private static final String[] SMALL_INT_LUT = buildSmallIntLut();
    private static String[] buildSmallIntLut() {
        String[] lut = new String[257];
        for (int i = 0; i < lut.length; i++) {
            lut[i] = Integer.toString(i);
        }
        return lut;
    }

    private static String formatSmallInt(int v) {
        return (v >= 0 && v < SMALL_INT_LUT.length) ? SMALL_INT_LUT[v] : Integer.toString(v);
    }

    // Throttle de formatage dynamique HUD à 20 Hz (50 ms)
    private static final long FAST_FORMAT_INTERVAL_MS = 50L;
    private static long lastFastFormatMs = 0L;
    private static boolean activeFastFormatTick = true;

    // Cache typé pour wld_discord_status_fmt (évite 2 lookups HashMap par frame dans hud_server_ip)
    private static long lastDiscordRefCheckMs = 0L;
    private static MashModule cachedDiscordFmtMod = null;
    private static MashSetting.BooleanSetting cachedDiscordHideIp = null;

    // Caches zéro-allocation par widget dynamique
    private static int cachedWmFps = Integer.MIN_VALUE;
    private static String cachedWmFpsText = "0 FPS";

    // Animations fluides zéro-allocation (Keystrokes + TargetHUD)
    private static long lastOverlayAnimNano = 0L;
    private static float activeAnimDt = 0.016F;
    private static final float[] KEY_PRESS_ANIM = new float[7];
    private static int lastTrackedTargetId = Integer.MIN_VALUE;
    private static float smoothedTargetHpFrac = 1.0F;
    private static float targetDamageTrailFrac = 1.0F;
    private static long targetTrailHoldUntilMs = 0L;

    private static int cachedComboVal = Integer.MIN_VALUE;
    private static boolean cachedComboEn = false;
    private static String cachedComboText = "Aucun combo";

    private static String cachedServerRawIp = null;
    private static boolean cachedServerHideIp = false;
    private static boolean cachedServerEn = false;
    private static String cachedServerResolvedIp = "Mode Solo";

    private static String cachedHeldRawName = null;
    private static String cachedHeldCleanName = "";

    private static int cachedBwIron = -1, cachedBwGold = -1, cachedBwDiamond = -1, cachedBwEmerald = -1;
    private static boolean cachedBwHideZero = false, cachedBwEn = false, cachedBwPreview = false;
    private static String cachedBwText = "";

    private static long cachedSwTenths = -1L;
    private static boolean cachedSwEn = false;
    private static String cachedSwText = "Chrono: 00:00.0";

    private static int cachedYawInt = Integer.MIN_VALUE;
    private static int cachedPitchInt = Integer.MIN_VALUE;
    private static String cachedAnglesText = "0\u00b0 / 0\u00b0";

    private static int cachedSatTenths = Integer.MIN_VALUE;
    private static String cachedSatText = "20.0";

    private static int cachedAbsTenths = Integer.MIN_VALUE;
    private static String cachedAbsText = "+0.0";

    private static int cachedXpLvl = Integer.MIN_VALUE;
    private static int cachedXpPct = Integer.MIN_VALUE;
    private static boolean cachedXpEn = false;
    private static String cachedXpText = "XP Niv.0 (0%)";

    private static long cachedDayVal = -1L;
    private static String cachedDayText = "0";

    private static int cachedChunkBx = Integer.MIN_VALUE;
    private static int cachedChunkBz = Integer.MIN_VALUE;
    private static String cachedChunkText = "[0, 0] (0,0)";

    private static int cachedEntTotal = -1;
    private static int cachedEntCulled = -1;
    private static boolean cachedEntEn = false;
    private static String cachedEntText = "Entités: 0 (-0)";

    private static int cachedVboChunks = -1;
    private static int cachedVboDraws = -1;
    private static boolean cachedVboEn = false;
    private static String cachedVboText = "0c -> 0 lots";

    private static int cachedRatioL = Integer.MIN_VALUE;
    private static int cachedRatioR = Integer.MIN_VALUE;
    private static String cachedRatioText = "0:0";

    private static int cachedDmgTenths = Integer.MIN_VALUE;
    private static boolean cachedDmgEn = false;
    private static String cachedDmgText = "-0.0 cœurs";

    private static int cachedFlyTenths = Integer.MIN_VALUE;
    private static String cachedFlyText = "1.0x";

    private static int cachedDirStyle = -1;
    private static int cachedDirIdx = -1;
    private static int cachedDirDeg = -1;
    private static boolean cachedDirShowDeg = true;
    private static boolean cachedDirEn = false;
    private static String cachedDirText = "N";

    private static final int[] ARMOR_DURA_REM = new int[5];
    private static final int[] ARMOR_DURA_MAX = new int[5];
    private static final int[] ARMOR_DURA_MODE = new int[5];
    private static final String[] ARMOR_DURA_TEXT = new String[5];
    static {
        for (int i = 0; i < 5; i++) {
            ARMOR_DURA_REM[i] = Integer.MIN_VALUE;
            ARMOR_DURA_MAX[i] = Integer.MIN_VALUE;
            ARMOR_DURA_MODE[i] = -1;
        }
    }

    private static int cachedPotionCount = -1;
    private static float cachedPotionMaxW = 92.0F;
    private static final int[] POTION_COLORS = new int[16];
    private static final boolean[] POTION_LOW = new boolean[16];
    private static final StringBuilder STRIP_SB = new StringBuilder(64);

    private static String cachedTargetNameRaw = null;
    private static String cachedTargetNameClean = "";
    private static boolean cachedTargetNickOn = false;
    private static String cachedTargetNickRep = null;
    private static int cachedTargetHpTenths = Integer.MIN_VALUE;
    private static int cachedTargetHpPct = Integer.MIN_VALUE;
    private static int cachedTargetDistTenths = Integer.MIN_VALUE;
    private static boolean cachedTargetShowDist = true;
    private static boolean cachedTargetEn = false;
    private static String cachedTargetHpText = "";
    private static String cachedTargetSubText = "";

    private static int cachedPearlCdTenths = Integer.MIN_VALUE;
    private static boolean cachedPearlCdEn = false;
    private static String cachedPearlCdText = "";
    private static int cachedGappleCdTenths = Integer.MIN_VALUE;
    private static boolean cachedGappleCdEn = false;
    private static String cachedGappleCdText = "";

    // Caches zéro-allocation pour hud_music (formatés au plus 1 fois/s ou sur changement de piste/ligne)
    private static final int MUSIC_COLOR_SPOTIFY = 0xFF10B981;
    private static final int MUSIC_COLOR_APPLE = 0xFFF43F5E;
    private static long cachedMusicTimerPosSec = -1L;
    private static long cachedMusicTimerDurSec = -1L;
    private static boolean cachedMusicTimerCompact = false;
    private static String cachedMusicTimerText = "";
    private static String cachedMusicTitleRaw = null;
    private static int cachedMusicTitleMaxWKey = -1;
    private static boolean cachedMusicTitleSmooth = false;
    private static String cachedMusicTitleFit = "";
    private static String cachedMusicArtistRaw = null;
    private static int cachedMusicArtistMaxWKey = -1;
    private static boolean cachedMusicArtistSmooth = false;
    private static String cachedMusicArtistFit = "";
    private static String cachedMusicLyricRaw = null;
    private static int cachedMusicLyricMaxWKey = -1;
    private static boolean cachedMusicLyricSmooth = false;
    private static String cachedMusicLyricFit = "";

    // Couleur par défaut de la touche pressée Keystrokes (suit le thème tant que non personnalisée)
    private static final int DEFAULT_KEYSTROKE_PRESSED_ARGB = 0xE6F5B85C;

    /**
     * Références MashSetting typées et cache de chaîne formatée attachés à chaque MashModule HUD
     * (élimine les lookups HashMap<String, MashSetting> et les allocations String à 600+ FPS).
     */
    static final class WidgetSettings {
        int settingsRev = -1;
        MashSetting.BooleanSetting showPrefix;
        MashSetting.BooleanSetting brackets;
        MashSetting.BooleanSetting dotIndicator;
        MashSetting.BooleanSetting flag1;
        MashSetting.BooleanSetting flag2;
        MashSetting.BooleanSetting flag3;
        MashSetting.BooleanSetting flag4;
        MashSetting.NumberSetting num1;
        MashSetting.ModeSetting mode1;
        MashSetting.ModeSetting mode2;
        MashSetting.ColorSetting color1;

        String lastBadgePrefix;
        String lastBadgeVal;
        boolean lastBadgeShowPrefix;
        boolean lastBadgeBrackets;
        boolean lastBadgeSuffix;
        String cachedBadgeText;

        int lastIntVal = Integer.MIN_VALUE;
        String cachedIntText;
    }

    private static WidgetSettings getWidgetSettings(MashModule mod) {
        WidgetSettings ws = mod.hudSettingsCache;
        int rev = mod.getSettingsRevision();
        if (ws != null && ws.settingsRev == rev) {
            return ws;
        }
        ws = new WidgetSettings();
        ws.settingsRev = rev;
        ws.showPrefix = mod.getSetting("show_prefix", MashSetting.BooleanSetting.class);
        ws.brackets = mod.getSetting("brackets", MashSetting.BooleanSetting.class);
        ws.dotIndicator = mod.getSetting("dot_indicator", MashSetting.BooleanSetting.class);

        switch (mod.getId()) {
            case "hud_watermark":
                ws.mode1 = mod.getSetting("style", MashSetting.ModeSetting.class);
                ws.flag1 = mod.getSetting("show_fps_inline", MashSetting.BooleanSetting.class);
                break;
            case "hud_fps":
                ws.flag1 = mod.getSetting("fast_color", MashSetting.BooleanSetting.class);
                break;
            case "hud_cps":
                ws.flag1 = mod.getSetting("right_cps", MashSetting.BooleanSetting.class);
                break;
            case "hud_ping":
                ws.num1 = mod.getSetting("warn_ms", MashSetting.NumberSetting.class);
                break;
            case "hud_sprint":
                ws.flag1 = mod.getSetting("hide_idle", MashSetting.BooleanSetting.class);
                ws.mode1 = mod.getSetting("format", MashSetting.ModeSetting.class);
                break;
            case "hud_keystrokes":
                ws.flag1 = mod.getSetting("show_mouse", MashSetting.BooleanSetting.class);
                ws.flag2 = mod.getSetting("show_cps_on_mouse", MashSetting.BooleanSetting.class);
                ws.flag3 = mod.getSetting("show_space", MashSetting.BooleanSetting.class);
                ws.color1 = mod.getSetting("pressed_col", MashSetting.ColorSetting.class);
                break;
            case "hud_armor":
                ws.mode1 = mod.getSetting("layout", MashSetting.ModeSetting.class);
                ws.mode2 = mod.getSetting("dura_mode", MashSetting.ModeSetting.class);
                ws.flag1 = mod.getSetting("include_hand", MashSetting.BooleanSetting.class);
                break;
            case "hud_potions":
                ws.flag1 = mod.getSetting("compact", MashSetting.BooleanSetting.class);
                ws.flag2 = mod.getSetting("blink_low", MashSetting.BooleanSetting.class);
                break;
            case "hud_coords":
                ws.num1 = mod.getSetting("decimals", MashSetting.NumberSetting.class);
                ws.flag1 = mod.getSetting("show_y", MashSetting.BooleanSetting.class);
                ws.mode1 = mod.getSetting("layout", MashSetting.ModeSetting.class);
                break;
            case "hud_direction":
                ws.flag1 = mod.getSetting("show_deg", MashSetting.BooleanSetting.class);
                ws.mode1 = mod.getSetting("style", MashSetting.ModeSetting.class);
                break;
            case "hud_reach":
                ws.num1 = mod.getSetting("decay_sec", MashSetting.NumberSetting.class);
                break;
            case "hud_speed":
                ws.mode1 = mod.getSetting("unit", MashSetting.ModeSetting.class);
                ws.flag1 = mod.getSetting("include_y", MashSetting.BooleanSetting.class);
                break;
            case "hud_clock":
                ws.flag1 = mod.getSetting("format_24h", MashSetting.BooleanSetting.class);
                ws.flag2 = mod.getSetting("show_sec", MashSetting.BooleanSetting.class);
                break;
            case "hud_memory":
                ws.mode1 = mod.getSetting("display", MashSetting.ModeSetting.class);
                break;
            case "hud_fps_graph":
                ws.num1 = mod.getSetting("target_fps", MashSetting.NumberSetting.class);
                break;
            case "hud_cps_graph":
                ws.num1 = mod.getSetting("max_cps", MashSetting.NumberSetting.class);
                break;
            case "hud_ping_graph":
                ws.num1 = mod.getSetting("ceil_ms", MashSetting.NumberSetting.class);
                break;
            case "hud_held_item":
                ws.flag1 = mod.getSetting("show_name", MashSetting.BooleanSetting.class);
                break;
            case "hud_bw_resources":
                ws.flag1 = mod.getSetting("hide_zero", MashSetting.BooleanSetting.class);
                break;
            case "hud_mouse_stroker":
                ws.num1 = mod.getSetting("sens_vis", MashSetting.NumberSetting.class);
                break;
            case "hud_hotbar_mirror":
                ws.flag1 = mod.getSetting("highlight_slot", MashSetting.BooleanSetting.class);
                break;
            case "hud_inventory_grid":
                ws.flag1 = mod.getSetting("show_counts", MashSetting.BooleanSetting.class);
                break;
            case "hud_pearl_cooldown":
            case "hud_gapple_cooldown":
                ws.num1 = mod.getSetting("duration", MashSetting.NumberSetting.class);
                break;
            case "hud_target_hud":
                ws.flag1 = mod.getSetting("show_dist", MashSetting.BooleanSetting.class);
                ws.flag2 = mod.getSetting("show_hearts", MashSetting.BooleanSetting.class);
                break;
            case "hud_custom_label":
                ws.mode1 = mod.getSetting("preset_label", MashSetting.ModeSetting.class);
                break;
            case "hud_music":
                ws.flag1 = mod.getSetting("show_lyrics", MashSetting.BooleanSetting.class);
                ws.flag2 = mod.getSetting("show_progress", MashSetting.BooleanSetting.class);
                ws.flag3 = mod.getSetting("show_artist", MashSetting.BooleanSetting.class);
                ws.flag4 = mod.getSetting("compact_mode", MashSetting.BooleanSetting.class);
                break;
            default:
                break;
        }
        mod.hudSettingsCache = ws;
        return ws;
    }

    private static boolean wsBool(MashSetting.BooleanSetting s, boolean fallback) {
        return s != null ? s.get() : fallback;
    }

    private static float wsNum(MashSetting.NumberSetting s, float fallback) {
        return s != null ? s.get() : fallback;
    }

    private static int wsMode(MashSetting.ModeSetting s, int fallback) {
        return s != null ? s.getIndex() : fallback;
    }

    private static int wsColor(MashSetting.ColorSetting s, long nowMs, int fallback) {
        return s != null ? s.resolveArgb(nowMs, 0) : fallback;
    }

    private static boolean isDiscordHideIpEnabled(long nowMs) {
        if (cachedDiscordFmtMod == null || nowMs < lastDiscordRefCheckMs || nowMs - lastDiscordRefCheckMs >= 1000L) {
            lastDiscordRefCheckMs = nowMs;
            MashModule mod = MashModules.getById("wld_discord_status_fmt");
            if (mod != cachedDiscordFmtMod) {
                cachedDiscordFmtMod = mod;
                cachedDiscordHideIp = mod != null ? mod.getSetting("hide_ip", MashSetting.BooleanSetting.class) : null;
            }
        }
        return cachedDiscordFmtMod != null && cachedDiscordFmtMod.isEnabled() && wsBool(cachedDiscordHideIp, true);
    }

    private static int cachedFpsVal = Integer.MIN_VALUE;
    private static boolean cachedFpsPrefix = true;
    private static boolean cachedFpsBrackets = false;
    private static String cachedFpsLabel = "0 FPS";

    private static int cachedCpsL = Integer.MIN_VALUE;
    private static int cachedCpsR = Integer.MIN_VALUE;
    private static boolean cachedCpsRight = true;
    private static boolean cachedCpsPrefix = true;
    private static boolean cachedCpsBrackets = false;
    private static String cachedCpsLabel = "0 \u2022 0 CPS";

    private static int cachedPingLabelVal = Integer.MIN_VALUE;
    private static boolean cachedPingPrefix = true;
    private static boolean cachedPingBrackets = false;
    private static boolean cachedPingEn = false;
    private static String cachedPingLabel = "Ping: Solo";

    private static long cachedCoordQx = Long.MIN_VALUE;
    private static long cachedCoordQy = Long.MIN_VALUE;
    private static long cachedCoordQz = Long.MIN_VALUE;
    private static int cachedCoordDec = -1;
    private static boolean cachedCoordShowY = true;
    private static int cachedCoordLayout = -1;
    private static String cachedCoordInline = "XYZ: 0  64  0";
    private static String cachedCoordRowX = "X: 0";
    private static String cachedCoordRowY = "Y: 64";
    private static String cachedCoordRowZ = "Z: 0";

    private static final StringBuilder BADGE_FMT_SB = new StringBuilder(64);
    private static final Date REUSABLE_DATE = new Date();
    private static final BlockPos.MutableBlockPos SLOW_POS_SCRATCH = new BlockPos.MutableBlockPos();
    private static final String[] POTION_LINES = new String[16];
    private static final int[] KEYSTROKE_CACHED_CODES = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
    private static final String[] KEYSTROKE_CACHED_LABELS = new String[4];
    private static int cachedKeyCpsL = Integer.MIN_VALUE;
    private static int cachedKeyCpsR = Integer.MIN_VALUE;
    private static String cachedKeyCpsLLabel = "0 CPS";
    private static String cachedKeyCpsRLabel = "0 CPS";
    private static String cachedRamPctText = "RAM 25%";
    private static int cachedGraphFps = Integer.MIN_VALUE;
    private static String cachedGraphFpsText = "0 FPS";
    private static int cachedGraphCps = Integer.MIN_VALUE;
    private static String cachedGraphCpsText = "0 CPS";
    private static int cachedGraphPing = Integer.MIN_VALUE;
    private static boolean cachedGraphPingEn = false;
    private static String cachedGraphPingText = "Solo";

    // Compteurs inventaire mis en cache (ticks)
    private static int invArrows = 0;
    private static int invHealPots = 0;
    private static int invGapples = 0;
    private static int invPearls = 0;
    private static int invSoups = 0;
    private static int invBlocks = 0;
    private static int invFireballs = 0;
    private static int invIron = 0;
    private static int invGold = 0;
    private static int invDiamond = 0;
    private static int invEmerald = 0;

    // Sourdine automatique hors focus (AL_LISTENER.AL_GAIN + MashAudioEngine, sans jamais toucher options.txt)
    private static boolean mutedByFocusLoss = false;

    // File d'attente de texte différé pour le lot SmoothFontRenderer
    private static final class QueuedText {
        String text;
        float x;
        float y;
        float scale;
        int argb;
        boolean shadow;
        boolean centered;
        boolean bold;
    }

    private static final List<QueuedText> TEXT_QUEUE = new ArrayList<>(128);
    private static int textQueueUsed = 0;

    // File d'attente d'icônes d'objets 3D à dessiner après la passe SDF/Texte
    private static final class QueuedItem {
        ItemStack stack;
        float x;
        float y;
        float scale;
        boolean overlay;
    }

    private static final List<QueuedItem> ITEM_QUEUE = new ArrayList<>(64);
    private static int itemQueueUsed = 0;

    private static final SimpleDateFormat FMT_24 = new SimpleDateFormat("HH:mm", Locale.ROOT);
    private static final SimpleDateFormat FMT_24_SEC = new SimpleDateFormat("HH:mm:ss", Locale.ROOT);
    private static final SimpleDateFormat FMT_12 = new SimpleDateFormat("hh:mm a", Locale.US);
    private static final SimpleDateFormat FMT_12_SEC = new SimpleDateFormat("hh:mm:ss a", Locale.US);

    private static ItemStack sampleSword;
    private static ItemStack[] sampleArmor;

    // Bornes d'écran ScaledResolution et tampons pré-alloués pour le layout anti-chevauchement (0 allocation/frame)
    private static final int MAX_HUD_LAYOUT_COUNT = 72;
    private static final float[] LAYOUT_X = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_Y = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_W = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_H = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_IN_X = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_IN_Y = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_IN_W = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_IN_H = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_OUT_X = new float[MAX_HUD_LAYOUT_COUNT];
    private static final float[] LAYOUT_OUT_Y = new float[MAX_HUD_LAYOUT_COUNT];
    private static boolean cachedLayoutValid = false;
    private static MashModule[] cachedLayoutModsRef = null;
    private static int cachedLayoutCount = -1;
    private static float cachedLayoutScreenW = -1.0F;
    private static float cachedLayoutScreenH = -1.0F;
    private static boolean cachedLayoutAntiOverlap = false;
    private static int cachedLayoutPinnedIdx = -2;
    private static float activeScreenW = 0.0F;
    private static float activeScreenH = 0.0F;
    private static float activeGuiScaleFactor = 1.0F;
    private static float activeWidgetScale = 1.0F;
    private static boolean activeEditorPreview = false;

    private MashHudRenderer() {
    }

    private static float clampHudX(float rawX, float scaledW) {
        return HudSnapEngine.clampCoordinate(rawX, scaledW, activeScreenW, HudSnapEngine.MIN_CLAMP_MARGIN);
    }

    private static float clampHudY(float rawY, float scaledH) {
        return HudSnapEngine.clampCoordinate(rawY, scaledH, activeScreenH, HudSnapEngine.MIN_CLAMP_MARGIN);
    }

    /**
     * Met à jour uniquement la position rendue transitoire du widget (clamped + anti-overlap),
     * SANS JAMAIS écraser destructivement {@code mod.hudX} / {@code mod.hudY} / ancres stockées.
     */
    private static void syncPreviewPosIfNeeded(MashModule mod, float clampedX, float clampedY) {
        if (mod != null) {
            mod.setRenderedHudPos(clampedX, clampedY);
        }
    }

    /**
     * Libère toute référence d'entité/monde lors d'un changement de lobby ou déchargement de monde.
     */
    public static void clearWorldRefs() {
        lastTargetEntity = null;
        prevPlayerHealth = -1.0F;
        prevHurtTime = 0;
        currentCombo = 0;
        prevPearlCount = -1;
        prevGappleCount = -1;
        lastPearlThrowMs = 0L;
        lastGappleEatMs = 0L;
        lastHeldPearlMs = 0L;
        lastHeldGappleMs = 0L;
        lastDropKeyMs = 0L;
        lastWorldTimeSample = -1L;
        lastFastFormatMs = 0L;
        lastDiscordRefCheckMs = 0L;
        cachedDiscordFmtMod = null;
        cachedDiscordHideIp = null;
        cachedTargetNameRaw = null;
        cachedTargetNameClean = "";
        cachedTargetNickOn = false;
        cachedTargetNickRep = null;
        cachedTargetHpTenths = Integer.MIN_VALUE;
        cachedTargetHpPct = Integer.MIN_VALUE;
        cachedTargetDistTenths = Integer.MIN_VALUE;
        cachedTargetHpText = "";
        cachedTargetSubText = "";
        lastTrackedTargetId = Integer.MIN_VALUE;
        smoothedTargetHpFrac = 1.0F;
        targetDamageTrailFrac = 1.0F;
        targetTrailHoldUntilMs = 0L;
        lastOverlayAnimNano = 0L;
        Arrays.fill(KEY_PRESS_ANIM, 0.0F);
        cachedHeldRawName = null;
        cachedHeldCleanName = "";
        cachedServerRawIp = null;
        cachedPotionCount = -1;
        for (int i = 0; i < POTION_LINES.length; i++) {
            POTION_LINES[i] = null;
            POTION_COLORS[i] = 0;
            POTION_LOW[i] = false;
        }
        clearQueuedTexts(TEXT_QUEUE.size());
        clearQueuedItems(ITEM_QUEUE.size());
        cachedLayoutValid = false;
        cachedLayoutModsRef = null;
    }

    private static void clearQueuedTexts(int count) {
        for (int i = 0; i < count; i++) {
            TEXT_QUEUE.get(i).text = null;
        }
        textQueueUsed = 0;
    }

    private static void clearQueuedItems(int count) {
        for (int i = 0; i < count; i++) {
            ITEM_QUEUE.get(i).stack = null;
        }
        itemQueueUsed = 0;
    }

    public static void onAttackEntity(EntityPlayer attacker, Entity target) {
        if (attacker == null || target == null) {
            return;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || attacker != mc.thePlayer) {
            return;
        }
        if (target instanceof EntityArmorStand) {
            return;
        }
        long now = System.currentTimeMillis();
        if (mc.objectMouseOver != null && mc.objectMouseOver.hitVec != null) {
            double dist = attacker.getPositionEyes(1.0F).distanceTo(mc.objectMouseOver.hitVec);
            lastReachBlocks = (float) Math.min(6.0D, Math.max(0.0D, dist));
        } else {
            float raw = attacker.getDistanceToEntity(target) - target.getCollisionBorderSize();
            lastReachBlocks = NanoUiRenderer.clamp(raw, 0.0F, 6.0F);
        }
        lastHitTimeMs = now;
        boolean countHit = !(target instanceof EntityLivingBase)
                || ((EntityLivingBase) target).hurtResistantTime <= 10;
        if (countHit) {
            currentCombo++;
            sessionHitCount++;
        }
        if (target instanceof EntityLivingBase) {
            lastTargetEntity = (EntityLivingBase) target;
            lastTargetSeenMs = now;
        }
    }

    public static void toggleStopwatch() {
        long now = System.currentTimeMillis();
        if (stopwatchRunning) {
            stopwatchAccumulatedMs += Math.max(0L, now - stopwatchLastStartMs);
            stopwatchRunning = false;
        } else {
            stopwatchLastStartMs = now;
            stopwatchRunning = true;
        }
    }

    public static void resetStopwatch() {
        stopwatchRunning = false;
        stopwatchAccumulatedMs = 0L;
        stopwatchLastStartMs = System.currentTimeMillis();
    }

    private static void recordClientTickTimestamp(long nowNs) {
        CLIENT_TICK_TIMES_NS[clientTickRingHead] = nowNs;
        clientTickRingHead = (clientTickRingHead + 1) & (CLIENT_TICK_RING_SIZE - 1);
        if (clientTickRingCount < CLIENT_TICK_RING_SIZE) {
            clientTickRingCount++;
        }
    }

    private static float computeMeasuredClientTps(long nowNs) {
        int count = clientTickRingCount;
        if (count <= 0) {
            return measuredClientTps;
        }
        int inWindow = 0;
        long oldestInWindow = 0L;
        long newestInWindow = 0L;
        for (int i = 1; i <= count; i++) {
            int idx = (clientTickRingHead - i) & (CLIENT_TICK_RING_SIZE - 1);
            long ts = CLIENT_TICK_TIMES_NS[idx];
            long age = nowNs - ts;
            if (age < 0L) {
                continue;
            }
            if (age > 1_000_000_000L) {
                break;
            }
            if (inWindow == 0) {
                newestInWindow = ts;
            }
            oldestInWindow = ts;
            inWindow++;
        }
        float instant;
        if (inWindow <= 0) {
            instant = 0.0F;
        } else if ((nowNs - newestInWindow) <= 120_000_000L && inWindow >= 2) {
            long spanNs = Math.max(50_000_000L, newestInWindow - oldestInWindow);
            instant = ((float) (inWindow - 1) * 1.0e9F) / (float) spanNs;
        } else {
            instant = (float) inWindow;
        }
        float clamped = NanoUiRenderer.clamp(instant, 0.0F, 20.0F);
        measuredClientTps = measuredClientTps * 0.72F + clamped * 0.28F;
        return measuredClientTps;
    }

    public static void onClientTick(Minecraft mc) {
        if (mc == null) {
            return;
        }
        recordClientTickTimestamp(System.nanoTime());

        // Sourdine automatique hors focus (wld_mute_unfocused) via AL_GAIN uniquement (ne touche jamais options.txt !)
        if (mc.gameSettings != null && BorderlessWindowHelper.isCachedDisplayCreated()) {
            updateUnfocusedMute(BorderlessWindowHelper.isCachedDisplayActive(), mc.gameSettings.getSoundLevel(SoundCategory.MASTER));
        }
        if (!(mc.currentScreen instanceof dev.purefps.gui.GuiPureMainMenu)) {
            MashAudioEngine.updateMenuAmbientLoop(false);
        }

        long now = System.currentTimeMillis();

        if (mc.thePlayer != null && mc.theWorld != null) {
            EntityPlayer p = mc.thePlayer;
            double dx = p.posX - p.prevPosX;
            double dy = p.posY - p.prevPosY;
            double dz = p.posZ - p.prevPosZ;
            currentSpeedBps = (float) (Math.sqrt(dx * dx + dz * dz) * 20.0D);
            currentSpeed3DBps = (float) (Math.sqrt(dx * dx + dy * dy + dz * dz) * 20.0D);

            // Suivi main active & touche Drop (Q) pour éviter tout faux cooldown Perle/Gapple
            if (mc.currentScreen == null && !p.isDead) {
                ItemStack held = p.getHeldItem();
                if (held != null) {
                    Item heldItem = held.getItem();
                    if (heldItem == Items.ender_pearl) {
                        lastHeldPearlMs = now;
                    } else if (heldItem == Items.golden_apple) {
                        lastHeldGappleMs = now;
                    }
                }
                if (mc.gameSettings != null && mc.gameSettings.keyBindDrop != null
                        && ClientEventBridge.isKeybindPhysicallyDown(mc.gameSettings.keyBindDrop.getKeyCode())) {
                    lastDropKeyMs = now;
                }
            }

            // Détection de dégâts reçus -> reset combo + dernier impact (tolérant au décalage réseau 1 tick)
            float hp = p.getHealth() + p.getAbsorptionAmount();
            if (p.hurtTime > 0 && prevPlayerHealth > hp + 0.01F) {
                lastDamageHearts = (prevPlayerHealth - hp) * 0.5F;
                currentCombo = 0;
            } else if (p.hurtTime > prevHurtTime && p.hurtTime >= 8) {
                currentCombo = 0;
            }
            prevHurtTime = p.hurtTime;
            prevPlayerHealth = hp;

            // Expiration naturelle du combo
            if (currentCombo > 0 && (now - lastHitTimeMs) > (long) MashFlags.hudComboResetMs) {
                currentCombo = 0;
            }

            // Cible sous le viseur (exclut strictement les hologrammes EntityArmorStand)
            if (mc.objectMouseOver != null
                    && mc.objectMouseOver.entityHit instanceof EntityLivingBase
                    && !(mc.objectMouseOver.entityHit instanceof EntityArmorStand)) {
                lastTargetEntity = (EntityLivingBase) mc.objectMouseOver.entityHit;
                lastTargetSeenMs = now;
            }

            // Estimation TPS serveur (protégée contre recul NTP)
            long wt = mc.theWorld.getTotalWorldTime();
            if (lastWorldTimeSample >= 0L && wt >= lastWorldTimeSample && now >= lastWorldWallMs && now - lastWorldWallMs >= 1000L) {
                float dtSec = (now - lastWorldWallMs) * 0.001F;
                float rawTps = (wt - lastWorldTimeSample) / Math.max(0.05F, dtSec);
                float clamped = NanoUiRenderer.clamp(rawTps, 0.0F, 20.0F);
                estimatedServerTps = estimatedServerTps * 0.7F + clamped * 0.3F;
                lastWorldTimeSample = wt;
                lastWorldWallMs = now;
            } else if (lastWorldTimeSample < 0L || wt < lastWorldTimeSample || now < lastWorldWallMs) {
                lastWorldTimeSample = wt;
                lastWorldWallMs = now;
                estimatedServerTps = 20.0F;
            }
        } else {
            prevPlayerHealth = -1.0F;
            lastWorldTimeSample = -1L;
            lastTargetEntity = null;
        }

        // Mise à jour 4 Hz (toutes les 250 ms) uniquement pour les widgets HUD réellement activés
        if (now - lastSlowCacheMs >= 250L || now < lastSlowCacheMs) {
            lastSlowCacheMs = now;
            updateSlowCaches(mc, now);
        }
    }

    private static void updateSlowCaches(Minecraft mc, long now) {
        MashModule[] activeHud = MashModules.getEnabledHudModules();
        boolean needPing = false;
        boolean needMemory = false;
        boolean needClock = false;
        boolean needPack = false;
        boolean needBiomeOrLight = false;
        boolean needInventory = false;

        for (int i = 0; i < activeHud.length; i++) {
            String id = activeHud[i].getId();
            switch (id) {
                case "hud_ping":
                case "hud_ping_graph":
                    needPing = true;
                    break;
                case "hud_memory":
                    needMemory = true;
                    break;
                case "hud_clock":
                    needClock = true;
                    break;
                case "hud_pack_display":
                    needPack = true;
                    break;
                case "hud_biome":
                case "hud_light_level":
                    needBiomeOrLight = true;
                    break;
                case "hud_arrow_count":
                case "hud_pot_count":
                case "hud_gapple_count":
                case "hud_pearl_count":
                case "hud_soup_count":
                case "hud_totem_block":
                case "hud_fireball_count":
                case "hud_bw_resources":
                case "hud_pearl_cooldown":
                case "hud_gapple_cooldown":
                    needInventory = true;
                    break;
                default:
                    break;
            }
        }

        if (needPing) {
            cachedPingMs = resolvePing(mc);
        }

        if (needMemory) {
            Runtime rt = Runtime.getRuntime();
            long maxB = Math.max(1L, rt.maxMemory());
            long usedB = Math.max(0L, rt.totalMemory() - rt.freeMemory());
            cachedRamPct = (int) Math.min(100L, (usedB * 100L) / maxB);
            cachedRamPctText = "RAM " + cachedRamPct + "%";
            cachedRamMbText = (usedB >> 20) + " / " + (maxB >> 20) + (PureFPSConfig.isEnglish() ? " MB" : " Mo");
        }

        if (needClock) {
            REUSABLE_DATE.setTime(now);
            cachedClock24 = FMT_24.format(REUSABLE_DATE);
            cachedClock24Sec = FMT_24_SEC.format(REUSABLE_DATE);
            cachedClock12 = FMT_12.format(REUSABLE_DATE);
            cachedClock12Sec = FMT_12_SEC.format(REUSABLE_DATE);
        }

        if (needPack && mc.getResourcePackRepository() != null) {
            List<ResourcePackRepository.Entry> entries = mc.getResourcePackRepository().getRepositoryEntries();
            if (entries != null && !entries.isEmpty()) {
                String raw = entries.get(entries.size() - 1).getResourcePackName();
                cachedPackName = stripFormatting(raw).replace(".zip", "");
            } else {
                cachedPackName = "Default";
            }
        }

        if ((needBiomeOrLight || needInventory) && mc.thePlayer != null && mc.theWorld != null) {
            if (needBiomeOrLight) {
                SLOW_POS_SCRATCH.set(
                        MathHelper.floor_double(mc.thePlayer.posX),
                        MathHelper.floor_double(mc.thePlayer.posY),
                        MathHelper.floor_double(mc.thePlayer.posZ)
                );
                if (mc.theWorld.isBlockLoaded(SLOW_POS_SCRATCH)) {
                    BiomeGenBase biome = mc.theWorld.getBiomeGenForCoords(SLOW_POS_SCRATCH);
                    if (biome != null && biome.biomeName != null) {
                        cachedBiomeName = biome.biomeName;
                    }
                    cachedLightLevel = mc.theWorld.getLightFor(EnumSkyBlock.BLOCK, SLOW_POS_SCRATCH);
                    int sky = mc.theWorld.getLightFor(EnumSkyBlock.SKY, SLOW_POS_SCRATCH) - mc.theWorld.getSkylightSubtracted();
                    if (sky > cachedLightLevel) {
                        cachedLightLevel = sky;
                    }
                }
            }
            if (needInventory) {
                scanPlayerInventory(mc, mc.thePlayer, now);
            }
        }
    }

    private static void scanPlayerInventory(Minecraft mc, EntityPlayer player, long now) {
        if (player == null || player.inventory == null || player.inventory.mainInventory == null) {
            return;
        }
        int arrows = 0, pots = 0, gapples = 0, pearls = 0, soups = 0, blocks = 0, fireballs = 0;
        int iron = 0, gold = 0, diamond = 0, emerald = 0;

        Item tntItem = Item.getItemFromBlock(Blocks.tnt);
        ItemStack[] main = player.inventory.mainInventory;
        for (int i = 0; i < main.length; i++) {
            ItemStack st = main[i];
            if (st == null || st.stackSize <= 0) {
                continue;
            }
            Item it = st.getItem();
            int n = st.stackSize;
            if (it == Items.arrow) {
                arrows += n;
            } else if (it == Items.golden_apple) {
                gapples += n;
            } else if (it == Items.ender_pearl) {
                pearls += n;
            } else if (it == Items.mushroom_stew) {
                soups += n;
            } else if (it == Items.fire_charge || it == tntItem) {
                fireballs += n;
            } else if (it == Items.iron_ingot) {
                iron += n;
            } else if (it == Items.gold_ingot) {
                gold += n;
            } else if (it == Items.diamond) {
                diamond += n;
            } else if (it == Items.emerald) {
                emerald += n;
            } else if (it instanceof ItemPotion && ItemPotion.isSplash(st.getMetadata())) {
                List<PotionEffect> fx = ((ItemPotion) it).getEffects(st);
                if (fx != null) {
                    for (int k = 0; k < fx.size(); k++) {
                        if (fx.get(k).getPotionID() == Potion.heal.id) {
                            pots += n;
                            break;
                        }
                    }
                }
            } else if (it instanceof ItemBlock) {
                blocks += n;
            }
        }

        boolean inGuiOrCursor = (mc != null && mc.currentScreen != null)
                || player.isDead
                || player.getHealth() <= 0.0F
                || player.inventory.getItemStack() != null;
        boolean droppedRecently = (lastDropKeyMs > 0L && now >= lastDropKeyMs && (now - lastDropKeyMs) <= 450L)
                || (mc != null && mc.gameSettings != null && mc.gameSettings.keyBindDrop != null
                && ClientEventBridge.isKeybindPhysicallyDown(mc.gameSettings.keyBindDrop.getKeyCode()));
        if (!inGuiOrCursor && !droppedRecently) {
            ItemStack held = player.getHeldItem();
            boolean holdingPearl = (held != null && held.getItem() == Items.ender_pearl)
                    || (lastHeldPearlMs > 0L && now >= lastHeldPearlMs && (now - lastHeldPearlMs) <= 450L);
            boolean holdingGapple = (held != null && held.getItem() == Items.golden_apple)
                    || (lastHeldGappleMs > 0L && now >= lastHeldGappleMs && (now - lastHeldGappleMs) <= 450L);
            if (prevPearlCount > pearls && pearls >= 0 && holdingPearl) {
                lastPearlThrowMs = now;
            }
            if (prevGappleCount > gapples && gapples >= 0 && holdingGapple) {
                lastGappleEatMs = now;
            }
        }
        prevPearlCount = pearls;
        prevGappleCount = gapples;

        invArrows = arrows;
        invHealPots = pots;
        invGapples = gapples;
        invPearls = pearls;
        invSoups = soups;
        invBlocks = blocks;
        invFireballs = fireballs;
        invIron = iron;
        invGold = gold;
        invDiamond = diamond;
        invEmerald = emerald;
    }

    /** Appelé à chaque image, même quand le HUD vient du cache, pour que le temps par image reste exact. */
    public static void onFrame(long nowNano) {
        if (!BorderlessWindowHelper.isCachedDisplayCreated() || BorderlessWindowHelper.isCachedDisplayActive()) {
            if (lastFrameNano != 0L) {
                float dtMs = (nowNano - lastFrameNano) * 1.0e-6F;
                if (dtMs > 0.05F && dtMs < 200.0F) {
                    smoothedFrameMs = smoothedFrameMs * 0.90F + dtMs * 0.10F;
                }
            }
            lastFrameNano = nowNano;
        } else {
            lastFrameNano = 0L;
        }
    }

    public static void renderOverlay(
            Minecraft mc,
            ScaledResolution sr,
            boolean editorPreview,
            String selectedHudId,
            boolean draggingSelected
    ) {
        if (mc == null || sr == null || mc.fontRendererObj == null) {
            return;
        }
        if (!editorPreview) {
            if (!PureFPSConfig.enabled || !PureFPSConfig.hudEnabled) {
                return;
            }
            if (mc.gameSettings != null && (mc.gameSettings.hideGUI || mc.gameSettings.showDebugInfo)) {
                return;
            }
        }

        int screenWInt = sr.getScaledWidth();
        int screenHInt = sr.getScaledHeight();
        if (screenWInt <= 0 || screenHInt <= 0) {
            return;
        }

        MashModule[] activeHudMods = MashModules.getEnabledHudModules();
        int scaleFactor = sr.getScaleFactor();
        NanoUiRenderer.setScaleFactor(scaleFactor > 0 ? scaleFactor : 1);

        long nowMs = System.currentTimeMillis();
        long animNowNano = System.nanoTime();
        if (lastOverlayAnimNano != 0L && animNowNano > lastOverlayAnimNano) {
            activeAnimDt = NanoUiRenderer.clamp((animNowNano - lastOverlayAnimNano) * 1.0e-9F, 0.001F, 0.10F);
        } else {
            activeAnimDt = 0.016F;
        }
        lastOverlayAnimNano = animNowNano;

        activeFastFormatTick = (lastFastFormatMs == 0L || nowMs < lastFastFormatMs || nowMs - lastFastFormatMs >= FAST_FORMAT_INTERVAL_MS);
        if (activeFastFormatTick) {
            lastFastFormatMs = nowMs;
        }
        int fps = Minecraft.getDebugFPS();
        int lCps = CpsTracker.getLeftCps();
        int rCps = CpsTracker.getRightCps();

        if (nowMs - lastGraphSampleMs >= 100L || nowMs < lastGraphSampleMs) {
            lastGraphSampleMs = nowMs;
            FPS_HISTORY[graphCursor] = fps;
            CPS_HISTORY[graphCursor] = lCps + rCps;
            PING_HISTORY[graphCursor] = Math.max(0, cachedPingMs);
            graphCursor = (graphCursor + 1) % GRAPH_LEN;
        }

        if (MashFlags.hudMouseStrokerEnabled && mc.currentScreen == null && mc.mouseHelper != null) {
            mouseRadarX = NanoUiRenderer.clamp(mouseRadarX * 0.82F + mc.mouseHelper.deltaX * 0.14F, -18.0F, 18.0F);
            mouseRadarY = NanoUiRenderer.clamp(mouseRadarY * 0.82F - mc.mouseHelper.deltaY * 0.14F, -18.0F, 18.0F);
        } else if (mouseRadarX != 0.0F || mouseRadarY != 0.0F) {
            mouseRadarX *= 0.90F;
            mouseRadarY *= 0.90F;
            if (Math.abs(mouseRadarX) < 0.01F) mouseRadarX = 0.0F;
            if (Math.abs(mouseRadarY) < 0.01F) mouseRadarY = 0.0F;
        }

        textQueueUsed = 0;
        itemQueueUsed = 0;

        // =========================================================================
        // PASSE 0 : PROJECTION PROPORTIONNELLE + ÉVITEMENT DES CHEVAUCHEMENTS (0 alloc)
        // =========================================================================
        activeScreenW = (float) screenWInt;
        activeScreenH = (float) screenHInt;
        activeGuiScaleFactor = (float) (scaleFactor > 0 ? scaleFactor : 1);
        activeEditorPreview = editorPreview;

        int hudCount = Math.min(activeHudMods.length, MAX_HUD_LAYOUT_COUNT);
        int pinnedIdx = -1;
        boolean layoutMatch = cachedLayoutValid
                && activeHudMods == cachedLayoutModsRef
                && hudCount == cachedLayoutCount
                && activeScreenW == cachedLayoutScreenW
                && activeScreenH == cachedLayoutScreenH
                && PureFPSConfig.hudAntiOverlap == cachedLayoutAntiOverlap;
        for (int i = 0; i < hudCount; i++) {
            MashModule mod = activeHudMods[i];
            float effScale = mod.getEffectiveHudScale();
            float sw = mod.getBaseHudW() * effScale;
            float sh = mod.getBaseHudH() * effScale;
            float rx = mod.resolveScreenX(activeScreenW, sw);
            float ry = mod.resolveScreenY(activeScreenH, sh);
            LAYOUT_W[i] = sw;
            LAYOUT_H[i] = sh;
            LAYOUT_X[i] = rx;
            LAYOUT_Y[i] = ry;
            if (layoutMatch
                    && (LAYOUT_IN_X[i] != rx || LAYOUT_IN_Y[i] != ry
                    || LAYOUT_IN_W[i] != sw || LAYOUT_IN_H[i] != sh)) {
                layoutMatch = false;
            }
            if (draggingSelected && selectedHudId != null && selectedHudId.equals(mod.getId())) {
                pinnedIdx = i;
            }
        }
        if (layoutMatch && pinnedIdx != cachedLayoutPinnedIdx) {
            layoutMatch = false;
        }
        if (layoutMatch) {
            for (int i = 0; i < hudCount; i++) {
                activeHudMods[i].setRenderedHudPos(LAYOUT_OUT_X[i], LAYOUT_OUT_Y[i]);
            }
        } else {
            System.arraycopy(LAYOUT_X, 0, LAYOUT_IN_X, 0, hudCount);
            System.arraycopy(LAYOUT_Y, 0, LAYOUT_IN_Y, 0, hudCount);
            System.arraycopy(LAYOUT_W, 0, LAYOUT_IN_W, 0, hudCount);
            System.arraycopy(LAYOUT_H, 0, LAYOUT_IN_H, 0, hudCount);
            if (PureFPSConfig.hudAntiOverlap && hudCount > 1) {
                HudSnapEngine.resolveHudOverlapsInPlace(
                        LAYOUT_X, LAYOUT_Y, LAYOUT_W, LAYOUT_H,
                        hudCount, activeScreenW, activeScreenH,
                        pinnedIdx, HudSnapEngine.DEFAULT_OVERLAP_GAP
                );
            }
            System.arraycopy(LAYOUT_X, 0, LAYOUT_OUT_X, 0, hudCount);
            System.arraycopy(LAYOUT_Y, 0, LAYOUT_OUT_Y, 0, hudCount);
            cachedLayoutModsRef = activeHudMods;
            cachedLayoutCount = hudCount;
            cachedLayoutScreenW = activeScreenW;
            cachedLayoutScreenH = activeScreenH;
            cachedLayoutAntiOverlap = PureFPSConfig.hudAntiOverlap;
            cachedLayoutPinnedIdx = pinnedIdx;
            cachedLayoutValid = true;
            for (int i = 0; i < hudCount; i++) {
                activeHudMods[i].setRenderedHudPos(LAYOUT_X[i], LAYOUT_Y[i]);
            }
        }

        // =========================================================================
        // PASSE 1 : TOUTES LES FORMES VECTORIELLES SDF EN UN SEUL APPEL GPU !
        // =========================================================================
        NanoUiRenderer.beginBatch();
        try {
            if (!editorPreview) {
                if (MashFlags.criticalHealthVignette && mc.thePlayer != null
                        && (mc.thePlayer.capabilities == null || !mc.thePlayer.capabilities.isCreativeMode)) {
                    renderCriticalHealthVignette(mc.thePlayer, sr, nowMs);
                }
                if (MashFlags.customCrosshair && mc.currentScreen == null && mc.gameSettings != null) {
                    boolean spectatorBlocked = mc.playerController != null
                            && mc.playerController.isSpectator()
                            && mc.pointedEntity == null;
                    if (!spectatorBlocked && (mc.gameSettings.thirdPersonView == 0 || MashFlags.crosshairShowInThirdPerson)) {
                        renderCustomCrosshair(mc, sr, nowMs);
                    }
                }
                if (MashFlags.bowChargeIndicator && mc.currentScreen == null && mc.thePlayer != null) {
                    renderBowChargeArc(mc.thePlayer, sr);
                }
            }

            for (int i = 0; i < activeHudMods.length; i++) {
                MashModule mod = activeHudMods[i];
                // Lorsqu'un module est sélectionné sur le menu RSHIFT, il devient translucide (~48%) !
                boolean isSelected = selectedHudId != null && selectedHudId.equals(mod.getId());
                float alphaMul = isSelected ? (draggingSelected ? 0.44F : 0.54F) : 1.0F;
                emitHudWidget(mc, mod, nowMs, fps, lCps, rCps, editorPreview, alphaMul);
            }
        } finally {
            NanoUiRenderer.endBatch();
            activeScreenW = 0.0F;
            activeScreenH = 0.0F;
            activeWidgetScale = 1.0F;
            activeEditorPreview = false;
        }

        // =========================================================================
        // PASSE 2 : TOUS LES TEXTES (ATLAS ADAPTATIF NET À TOUTE ÉCHELLE)
        // =========================================================================
        if (textQueueUsed > 0) {
            try {
                if (useHudSmoothFont()) {
                    SmoothFontRenderer activeFont = null;
                    try {
                        for (int i = 0; i < textQueueUsed; i++) {
                            QueuedText qt = TEXT_QUEUE.get(i);
                            SmoothFontRenderer targetFont = qt.bold
                                    ? selectBoldHudAtlas(qt.scale, activeGuiScaleFactor)
                                    : SmoothFontRenderer.selectHudAtlas(qt.scale, activeGuiScaleFactor);
                            if (targetFont != activeFont) {
                                if (activeFont != null) {
                                    activeFont.endBatch();
                                }
                                activeFont = targetFont;
                                activeFont.beginBatch();
                            }
                            float drawScale = qt.scale * activeFont.getHudMetricScaleRelativeToSmall();
                            activeFont.drawBatchedScaled(qt.text, qt.x, qt.y, drawScale, qt.argb, qt.shadow, qt.centered);
                            qt.text = null;
                        }
                    } finally {
                        if (activeFont != null) {
                            activeFont.endBatch();
                        }
                    }
                } else {
                    FontRenderer fr = mc.fontRendererObj;
                    for (int i = 0; i < textQueueUsed; i++) {
                        QueuedText qt = TEXT_QUEUE.get(i);
                        GlStateManager.pushMatrix();
                        try {
                            GlStateManager.translate(qt.x, qt.y, 0.0F);
                            if (Math.abs(qt.scale - 1.0F) > 0.015F) {
                                GlStateManager.scale(qt.scale, qt.scale, 1.0F);
                            }
                            float drawX = qt.centered ? -fr.getStringWidth(qt.text) * 0.5F : 0.0F;
                            fr.drawString(qt.text, drawX, 0.5F, qt.argb, qt.shadow);
                            if (qt.bold && ((qt.argb >>> 24) & 0xFF) >= 220) {
                                fr.drawString(qt.text, drawX + 0.5F, 0.5F, qt.argb, false);
                            }
                        } finally {
                            GlStateManager.popMatrix();
                        }
                        qt.text = null;
                    }
                }
            } finally {
                clearQueuedTexts(textQueueUsed);
            }
        }

        // =========================================================================
        // PASSE 3 : ICÔNES D'OBJETS (Armure, Main, Hotbar, Inventaire)
        // =========================================================================
        if (itemQueueUsed > 0) {
            RenderItem ri = mc.getRenderItem();
            if (ri != null) {
                GlStateManager.pushMatrix();
                RenderHelper.enableGUIStandardItemLighting();
                try {
                    for (int i = 0; i < itemQueueUsed; i++) {
                        QueuedItem qi = ITEM_QUEUE.get(i);
                        ItemStack st = qi.stack;
                        qi.stack = null;
                        if (st == null) {
                            continue;
                        }
                        GlStateManager.pushMatrix();
                        try {
                            GlStateManager.translate(qi.x, qi.y, 0.0F);
                            if (Math.abs(qi.scale - 1.0F) > 0.015F) {
                                GlStateManager.scale(qi.scale, qi.scale, 1.0F);
                            }
                            ri.renderItemAndEffectIntoGUI(st, 0, 0);
                            if (qi.overlay) {
                                ri.renderItemOverlays(mc.fontRendererObj, st, 0, 0);
                            }
                        } finally {
                            GlStateManager.popMatrix();
                        }
                    }
                } finally {
                    clearQueuedItems(itemQueueUsed);
                    RenderHelper.disableStandardItemLighting();
                    GlStateManager.disableLighting();
                    GlStateManager.popMatrix();
                }
            } else {
                clearQueuedItems(itemQueueUsed);
            }
        }

        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
    }

    /**
     * Applique la sourdine hors focus (wld_mute_unfocused) uniquement au niveau du listener OpenAL
     * et de {@link MashAudioEngine}, sans jamais modifier {@code GameSettings} ni {@code options.txt}.
     */
    public static void updateUnfocusedMute(boolean windowActive, float currentMasterGain) {
        LowLatencyAudioConfigurator.updateTargetMasterGain(currentMasterGain);
        if (PureFPSConfig.enabled && MashFlags.muteUnfocusedAudio && !windowActive) {
            MashAudioEngine.updateMenuAmbientLoop(false);
            if (!mutedByFocusLoss || !LowLatencyAudioConfigurator.isUnfocusedMuted()) {
                LowLatencyAudioConfigurator.setUnfocusedMuted(true);
                mutedByFocusLoss = true;
            }
        } else if (mutedByFocusLoss || LowLatencyAudioConfigurator.isUnfocusedMuted()) {
            LowLatencyAudioConfigurator.setUnfocusedMuted(false);
            mutedByFocusLoss = false;
        }
    }

    private static boolean useHudSmoothFont() {
        return PureFPSConfig.smoothClientFont && MashFlags.hudSmoothFont;
    }

    public static boolean isUsingGlobalStyle(MashModule mod) {
        return PureFPSConfig.globalHudStyleEnabled && mod != null && mod.usesGlobalHudStyle();
    }

    public static boolean resolveHudShowBg(MashModule mod) {
        if (isUsingGlobalStyle(mod)) {
            return PureFPSConfig.globalHudBg;
        }
        return mod != null && mod.hudShowBg != null && mod.hudShowBg.get();
    }

    public static float resolveHudBgOpacity(MashModule mod) {
        if (isUsingGlobalStyle(mod)) {
            return (float) PureFPSConfig.clampInt(PureFPSConfig.globalHudBgAlpha, 0, 100);
        }
        return (mod != null && mod.hudBgOpacity != null) ? mod.hudBgOpacity.get() : 80.0F;
    }

    public static int resolveHudBgBaseColor(MashModule mod, UiThemePalette theme) {
        if (isUsingGlobalStyle(mod) && PureFPSConfig.globalHudBgColor != 0) {
            return PureFPSConfig.globalHudBgColor;
        }
        return theme.hudBg;
    }

    public static boolean resolveHudShowBorder(MashModule mod) {
        if (isUsingGlobalStyle(mod)) {
            return PureFPSConfig.globalHudBorder;
        }
        return mod != null && mod.hudShowBorder != null && mod.hudShowBorder.get();
    }

    public static int resolveHudBorderColor(MashModule mod, UiThemePalette theme, float alphaMul) {
        int raw = (isUsingGlobalStyle(mod) && PureFPSConfig.globalHudBorderColor != 0)
                ? PureFPSConfig.globalHudBorderColor
                : theme.hudBorder;
        return NanoUiRenderer.mulAlpha(raw, alphaMul);
    }

    public static float resolveHudBorderWidth(MashModule mod) {
        if (isUsingGlobalStyle(mod)) {
            return PureFPSConfig.sanitizeFloat(PureFPSConfig.globalHudBorderWidth, 0.5F, 3.0F, 1.0F);
        }
        if (mod != null && mod.hudBorderWidth != null && Float.isFinite(mod.hudBorderWidth.get())) {
            return PureFPSConfig.sanitizeFloat(mod.hudBorderWidth.get(), 0.5F, 3.0F, 1.0F);
        }
        return 1.0F;
    }

    public static float resolveHudBorderPhysPx(MashModule mod, float effectiveScale) {
        if (!resolveHudShowBorder(mod)) {
            return 0.0F;
        }
        float bw = resolveHudBorderWidth(mod);
        float s = HudSnapEngine.sanitizeScale(effectiveScale);
        float dpiScale = Math.max(1.0F, NanoUiRenderer.getScaleFactor() * 0.5F);
        return NanoUiRenderer.clamp(bw * s * dpiScale, 0.75F, 12.0F);
    }

    public static int resolveHudTextColor(MashModule mod, UiThemePalette theme, long nowMs, int phaseOffset, float alphaMul) {
        int raw;
        if (isUsingGlobalStyle(mod)) {
            raw = PureFPSConfig.globalHudTextColor != 0 ? PureFPSConfig.globalHudTextColor : theme.hudText;
        } else if (mod == null || mod.hudTextColor == null || mod.hudTextColor.isDefault()) {
            raw = theme.hudText;
        } else {
            raw = mod.hudTextColor.resolveArgb(nowMs, phaseOffset);
        }
        return NanoUiRenderer.mulAlpha(raw, alphaMul);
    }

    public static int resolveHudAccentColor(MashModule mod, UiThemePalette theme, long nowMs, float alphaMul) {
        int raw;
        if (isUsingGlobalStyle(mod)) {
            raw = PureFPSConfig.globalHudAccentColor != 0 ? PureFPSConfig.globalHudAccentColor : theme.accent;
        } else if (mod == null || mod.hudAccentColor == null || mod.hudAccentColor.isDefault()) {
            raw = theme.accent;
        } else {
            raw = mod.hudAccentColor.resolveArgb(nowMs, 180);
        }
        return NanoUiRenderer.mulAlpha(raw, alphaMul);
    }

    private static int resolveHudAccentTextColor(MashModule mod, UiThemePalette theme, long nowMs, float alphaMul) {
        int raw;
        if (isUsingGlobalStyle(mod)) {
            raw = PureFPSConfig.globalHudAccentColor != 0 ? PureFPSConfig.globalHudAccentColor : theme.accentFg;
        } else if (mod == null || mod.hudAccentColor == null || mod.hudAccentColor.isDefault()) {
            raw = theme.accentFg;
        } else {
            raw = mod.hudAccentColor.resolveArgb(nowMs, 180);
        }
        return NanoUiRenderer.mulAlpha(raw, alphaMul);
    }

    public static boolean resolveHudTextShadow(MashModule mod, UiThemePalette theme) {
        if (isUsingGlobalStyle(mod)) {
            boolean usingDefaultLightText = theme.light && PureFPSConfig.globalHudTextColor == 0;
            return PureFPSConfig.globalHudShadow && !usingDefaultLightText;
        }
        boolean usingDefaultLightText = theme.light && (mod == null || mod.hudTextColor == null || mod.hudTextColor.isDefault());
        return mod != null && mod.hudTextShadow != null && mod.hudTextShadow.get() && !usingDefaultLightText;
    }

    public static float resolveHudCornerRadius(MashModule mod) {
        if (isUsingGlobalStyle(mod)) {
            return PureFPSConfig.sanitizeFloat(PureFPSConfig.globalHudRadius, 0.0F, 12.0F, 4.0F);
        }
        if (mod == null || mod.hudCornerRadius == null || !Float.isFinite(mod.hudCornerRadius.get())) {
            return 4.0F;
        }
        return Math.max(0.0F, mod.hudCornerRadius.get());
    }

    private static void emitHudWidget(
            Minecraft mc,
            MashModule mod,
            long nowMs,
            int fps,
            int lCps,
            int rCps,
            boolean preview,
            float alphaMul
    ) {
        if (mod == null || !mod.isHudWidget()
                || mod.hudTextColor == null || mod.hudAccentColor == null || mod.hudTextShadow == null) {
            return;
        }
        String id = mod.getId();
        float x = mod.getRenderedHudX(activeScreenW);
        float y = mod.getRenderedHudY(activeScreenH);
        float s = HudSnapEngine.sanitizeScale(mod.getEffectiveHudScale());
        activeWidgetScale = s;
        alphaMul = Float.isFinite(alphaMul) ? NanoUiRenderer.clamp01(alphaMul) : 1.0F;
        UiThemePalette theme = UiThemePalette.current();
        int textCol = resolveHudTextColor(mod, theme, nowMs, id.hashCode() & 0x3FF, alphaMul);
        int accentCol = resolveHudAccentColor(mod, theme, nowMs, alphaMul);
        boolean shadow = resolveHudTextShadow(mod, theme);
        boolean en = PureFPSConfig.isEnglish();
        WidgetSettings ws = getWidgetSettings(mod);

        switch (id) {
            case "hud_watermark":
                renderWatermarkWidget(mc, mod, ws, x, y, s, fps, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_fps": {
                int col = wsBool(ws.flag1, false)
                        ? NanoUiRenderer.mulAlpha(fps >= 144 ? theme.success : (fps >= 60 ? theme.warning : theme.danger), alphaMul)
                        : textCol;
                boolean showPrefix = wsBool(ws.showPrefix, true);
                boolean brackets = wsBool(ws.brackets, false);
                if ((activeFastFormatTick && fps != cachedFpsVal) || cachedFpsVal == Integer.MIN_VALUE
                        || showPrefix != cachedFpsPrefix || brackets != cachedFpsBrackets) {
                    cachedFpsLabel = formatBadgeTextDirect("FPS", formatSmallInt(fps), true, showPrefix, brackets);
                    cachedFpsVal = fps;
                    cachedFpsPrefix = showPrefix;
                    cachedFpsBrackets = brackets;
                }
                drawStandardBadge(mc, mod, x, y, s, cachedFpsLabel, accentCol, col, shadow, wsBool(ws.dotIndicator, true), alphaMul);
                return;
            }
            case "hud_cps": {
                boolean right = wsBool(ws.flag1, true);
                boolean showPrefix = wsBool(ws.showPrefix, true);
                boolean brackets = wsBool(ws.brackets, false);
                if (lCps != cachedCpsL || rCps != cachedCpsR || right != cachedCpsRight
                        || showPrefix != cachedCpsPrefix || brackets != cachedCpsBrackets) {
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(lCps);
                    if (right) {
                        HUD_FMT_SB.append(" | ").append(rCps);
                    }
                    cachedCpsLabel = formatBadgeTextDirect("CPS", HUD_FMT_SB.toString(), true, showPrefix, brackets);
                    cachedCpsL = lCps;
                    cachedCpsR = rCps;
                    cachedCpsRight = right;
                    cachedCpsPrefix = showPrefix;
                    cachedCpsBrackets = brackets;
                }
                drawStandardBadge(mc, mod, x, y, s, cachedCpsLabel, accentCol, textCol, shadow, wsBool(ws.dotIndicator, true), alphaMul);
                return;
            }
            case "hud_ping": {
                int p = cachedPingMs;
                float warn = wsNum(ws.num1, 120.0F);
                int dot = NanoUiRenderer.mulAlpha(p < 0 ? theme.hudSubtext : (p == 0 ? theme.hudSubtext : (p >= warn ? theme.warning : theme.success)), alphaMul);
                int valCol = (p > 0 && p >= warn) ? NanoUiRenderer.mulAlpha(theme.warning, alphaMul) : textCol;
                boolean showPrefix = wsBool(ws.showPrefix, true);
                boolean brackets = wsBool(ws.brackets, false);
                if (p != cachedPingLabelVal || showPrefix != cachedPingPrefix || brackets != cachedPingBrackets || en != cachedPingEn) {
                    String val = p > 0 ? (p + " ms") : (p == 0 ? "--" : (en ? "Singleplayer" : "Solo"));
                    cachedPingLabel = formatBadgeTextDirect("Ping", val, false, showPrefix, brackets);
                    cachedPingLabelVal = p;
                    cachedPingPrefix = showPrefix;
                    cachedPingBrackets = brackets;
                    cachedPingEn = en;
                }
                drawStandardBadge(mc, mod, x, y, s, cachedPingLabel, dot, valCol, shadow, wsBool(ws.dotIndicator, true), alphaMul);
                return;
            }
            case "hud_sprint": {
                boolean flying = mc.thePlayer != null && mc.thePlayer.capabilities != null && mc.thePlayer.capabilities.isFlying;
                boolean sneaking = MashFlags.toggleSneakEnabled && MashFlags.sneakerActive && !flying;
                boolean sprinting = MashFlags.toggleSprintEnabled && PureFPSConfig.sprintToggledActive
                        && (!flying || MashFlags.toggleSprintFlyKeep);
                if (!preview && wsBool(ws.flag1, false) && !sprinting && !sneaking) {
                    return;
                }
                int fmt = wsMode(ws.mode1, 0);
                String txt;
                if (sneaking) {
                    txt = fmt == 1 ? "[Sneaking (Toggled)]" : (fmt == 2 ? "SNEAK" : (en ? "Sneak \u2022 Active" : "Accroupi \u2022 Actif"));
                } else if (sprinting) {
                    txt = fmt == 1 ? "[Sprinting (Toggled)]" : (fmt == 2 ? "SPRINT" : (en ? "Sprint \u2022 Active" : "Sprint \u2022 Actif"));
                } else {
                    txt = fmt == 1 ? "[Walking]" : (fmt == 2 ? (en ? "MANUAL" : "MANUEL") : (en ? "Sprint \u2022 Manual" : "Sprint \u2022 Manuel"));
                }
                int dot = (sprinting || sneaking) ? accentCol : NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul);
                drawStandardBadge(mc, mod, x, y, s, txt, dot, textCol, shadow, true, alphaMul);
                return;
            }
            case "hud_keystrokes":
                renderKeystrokesWidget(mc, mod, ws, x, y, s, nowMs, lCps, rCps, textCol, shadow, alphaMul);
                return;
            case "hud_armor":
                renderArmorWidget(mc, mod, ws, x, y, s, textCol, shadow, preview, alphaMul);
                return;
            case "hud_potions":
                renderPotionsWidget(mc, mod, ws, x, y, s, nowMs, accentCol, textCol, shadow, preview, alphaMul);
                return;
            case "hud_coords":
                renderCoordsWidget(mc, mod, ws, x, y, s, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_direction":
                renderDirectionWidget(mc, mod, ws, x, y, s, nowMs, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_reach": {
                float decayMs = wsNum(ws.num1, 3.5F) * 1000.0F;
                float r = (nowMs - lastHitTimeMs <= (long) decayMs) ? lastReachBlocks : 0.0F;
                int hundredths = Math.round(r * 100.0F);
                if (en != cachedReachLangEn || cachedReachHundredths == Integer.MIN_VALUE
                        || (activeFastFormatTick && hundredths != cachedReachHundredths)) {
                    HUD_FMT_SB.setLength(0);
                    appendFixed2(HUD_FMT_SB, r);
                    HUD_FMT_SB.append(en ? " blocks" : " blocs");
                    cachedReachText = HUD_FMT_SB.toString();
                    cachedReachHundredths = hundredths;
                    cachedReachLangEn = en;
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Reach", cachedReachText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_combo": {
                if (currentCombo != cachedComboVal || en != cachedComboEn) {
                    cachedComboVal = currentCombo;
                    cachedComboEn = en;
                    if (currentCombo > 0) {
                        HUD_FMT_SB.setLength(0);
                        cachedComboText = HUD_FMT_SB.append(currentCombo).append(" Combo").toString();
                    } else {
                        cachedComboText = en ? "No combo" : "Aucun combo";
                    }
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Combo", cachedComboText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_speed": {
                int unit = wsMode(ws.mode1, 0);
                float bps = wsBool(ws.flag1, false) ? currentSpeed3DBps : currentSpeedBps;
                int scaled = (unit == 1) ? Math.round(bps * 36.0F) : ((unit == 2) ? Math.round(bps * 5.0F) : Math.round(bps * 100.0F));
                if (unit != cachedSpeedUnit || cachedSpeedScaled == Integer.MIN_VALUE
                        || (activeFastFormatTick && scaled != cachedSpeedScaled)) {
                    HUD_FMT_SB.setLength(0);
                    if (unit == 1) {
                        appendFixed1(HUD_FMT_SB, bps * 3.6F);
                        HUD_FMT_SB.append(" km/h");
                    } else if (unit == 2) {
                        appendFixed2(HUD_FMT_SB, bps * 0.05F);
                        HUD_FMT_SB.append(" b/t");
                    } else {
                        appendFixed2(HUD_FMT_SB, bps);
                        HUD_FMT_SB.append(" m/s");
                    }
                    cachedSpeedText = HUD_FMT_SB.toString();
                    cachedSpeedScaled = scaled;
                    cachedSpeedUnit = unit;
                }
                drawStandardBadge(mc, mod, x, y, s, cachedSpeedText, accentCol, textCol, shadow, true, alphaMul);
                return;
            }
            case "hud_clock": {
                boolean is24h = wsBool(ws.flag1, true);
                boolean showSec = wsBool(ws.flag2, false);
                String val = is24h
                        ? (showSec ? cachedClock24Sec : cachedClock24)
                        : (showSec ? cachedClock12Sec : cachedClock12);
                drawStandardBadge(mc, mod, x, y, s, val, accentCol, textCol, shadow, true, alphaMul);
                return;
            }
            case "hud_game_time": {
                long wt = mc.theWorld != null ? Math.floorMod(mc.theWorld.getWorldTime(), 24000L) : 6000L;
                int totalMin = (int) (((wt + 6000L) % 24000L) * 60L / 1000L);
                if (totalMin != cachedGameTimeMin) {
                    HUD_FMT_SB.setLength(0);
                    appendTwoDigits(HUD_FMT_SB, totalMin / 60);
                    HUD_FMT_SB.append(':');
                    appendTwoDigits(HUD_FMT_SB, totalMin % 60);
                    cachedGameTimeText = HUD_FMT_SB.toString();
                    cachedGameTimeMin = totalMin;
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "World" : "Monde", cachedGameTimeText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_memory":
                drawStandardBadge(mc, mod, x, y, s, wsMode(ws.mode1, 0) == 0 ? cachedRamPctText : cachedRamMbText, accentCol, textCol, shadow, true, alphaMul);
                return;
            case "hud_frametime": {
                int tenths = Math.round(smoothedFrameMs * 10.0F);
                if (cachedFrameMsTenths == Integer.MIN_VALUE || (activeFastFormatTick && tenths != cachedFrameMsTenths)) {
                    cachedFrameMsText = formatFixed1(smoothedFrameMs, null, " ms");
                    cachedFrameMsTenths = tenths;
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Frame", cachedFrameMsText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_fps_graph": {
                if (cachedGraphFps == Integer.MIN_VALUE || (activeFastFormatTick && fps != cachedGraphFps)) {
                    cachedGraphFps = fps;
                    HUD_FMT_SB.setLength(0);
                    cachedGraphFpsText = HUD_FMT_SB.append(fps).append(" FPS").toString();
                }
                renderGraphWidget(mc, mod, x, y, s, "FPS", cachedGraphFpsText, FPS_HISTORY, wsNum(ws.num1, 360.0F), accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_cps_graph": {
                int tot = lCps + rCps;
                if (tot != cachedGraphCps) {
                    cachedGraphCps = tot;
                    HUD_FMT_SB.setLength(0);
                    cachedGraphCpsText = HUD_FMT_SB.append(tot).append(" CPS").toString();
                }
                renderGraphWidget(mc, mod, x, y, s, "CPS", cachedGraphCpsText, CPS_HISTORY, wsNum(ws.num1, 20.0F), accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_ping_graph": {
                if (cachedPingMs != cachedGraphPing || en != cachedGraphPingEn) {
                    cachedGraphPing = cachedPingMs;
                    cachedGraphPingEn = en;
                    cachedGraphPingText = cachedPingMs > 0 ? (cachedPingMs + " ms") : (cachedPingMs == 0 ? "--" : (en ? "Singleplayer" : "Solo"));
                }
                renderGraphWidget(mc, mod, x, y, s, "Ping", cachedGraphPingText, PING_HISTORY, wsNum(ws.num1, 200.0F), accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_server_ip": {
                String rawIp = (mc.getCurrentServerData() != null && mc.getCurrentServerData().serverIP != null)
                        ? mc.getCurrentServerData().serverIP
                        : null;
                boolean hideIp = isDiscordHideIpEnabled(nowMs);
                if (hideIp != cachedServerHideIp || en != cachedServerEn
                        || (rawIp == null ? cachedServerRawIp != null : !rawIp.equals(cachedServerRawIp))) {
                    cachedServerRawIp = rawIp;
                    cachedServerHideIp = hideIp;
                    cachedServerEn = en;
                    if (rawIp == null) {
                        cachedServerResolvedIp = en ? "Singleplayer" : "Mode Solo";
                    } else if (hideIp && isNumericOrPrivateIp(rawIp)) {
                        cachedServerResolvedIp = en ? "Private Server" : "Serveur Privé";
                    } else {
                        cachedServerResolvedIp = rawIp;
                    }
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "IP", cachedServerResolvedIp, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_tps": {
                int tenths = Math.round(estimatedServerTps * 10.0F);
                if (cachedTpsTenths == Integer.MIN_VALUE || (activeFastFormatTick && tenths != cachedTpsTenths)) {
                    cachedTpsText = formatFixed1(estimatedServerTps, null, " TPS");
                    cachedTpsTenths = tenths;
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Server" : "Serveur", cachedTpsText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_pack_display":
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Pack", cachedPackName, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_biome":
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Biome", cachedBiomeName, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_held_item": {
                ItemStack held = mc.thePlayer != null ? mc.thePlayer.getHeldItem() : null;
                if (held == null && preview) {
                    held = getSampleSword();
                }
                if (held == null) {
                    mod.setBaseHudSize(96.0F, 22.0F);
                    return;
                }
                boolean showName = wsBool(ws.flag1, true);
                String nm = "";
                if (showName) {
                    String rawName = held.getDisplayName();
                    if (rawName == null ? cachedHeldRawName != null : !rawName.equals(cachedHeldRawName)) {
                        cachedHeldRawName = rawName;
                        cachedHeldCleanName = stripFormatting(rawName);
                    }
                    nm = cachedHeldCleanName;
                }
                float txtW = showName ? measureText(mc, nm) + 8.0F : 0.0F;
                float bw = 24.0F + txtW;
                float bh = 22.0F;
                mod.setBaseHudSize(bw, bh);
                x = clampHudX(x, bw * s);
                y = clampHudY(y, bh * s);
                syncPreviewPosIfNeeded(mod, x, y);
                drawHudCard(mod, x, y, bw, bh, s, alphaMul);
                queueItem(held, x + 4.0F * s, y + 3.0F * s, s, true);
                if (showName) {
                    queueText(nm, x + 23.0F * s, centeredTextY(y, bh * s, s), s, textCol, shadow, false);
                }
                return;
            }
            case "hud_arrow_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Arrows" : "Flèches", formatSmallInt(invArrows), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_pot_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Pots", formatSmallInt(invHealPots), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_gapple_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Gapples", formatSmallInt(invGapples), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_pearl_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Pearls" : "Perles", formatSmallInt(invPearls), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_soup_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Soups" : "Soupes", formatSmallInt(invSoups), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_totem_block":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Blocks" : "Blocs", formatSmallInt(invBlocks), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_fireball_count":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Explosives" : "Explosifs", formatSmallInt(invFireballs), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_bw_resources": {
                boolean hideZero = wsBool(ws.flag1, false);
                if (invIron != cachedBwIron || invGold != cachedBwGold || invDiamond != cachedBwDiamond
                        || invEmerald != cachedBwEmerald || hideZero != cachedBwHideZero
                        || en != cachedBwEn || preview != cachedBwPreview) {
                    cachedBwIron = invIron;
                    cachedBwGold = invGold;
                    cachedBwDiamond = invDiamond;
                    cachedBwEmerald = invEmerald;
                    cachedBwHideZero = hideZero;
                    cachedBwEn = en;
                    cachedBwPreview = preview;
                    HUD_FMT_SB.setLength(0);
                    appendBwRes(HUD_FMT_SB, "Fe ", invIron, hideZero);
                    appendBwRes(HUD_FMT_SB, en ? "Au " : "Or ", invGold, hideZero);
                    appendBwRes(HUD_FMT_SB, "Di ", invDiamond, hideZero);
                    appendBwRes(HUD_FMT_SB, "Em ", invEmerald, hideZero);
                    if (HUD_FMT_SB.length() == 0) {
                        if (!preview) {
                            cachedBwText = "";
                        } else {
                            HUD_FMT_SB.append("Fe 0  \u2022  ").append(en ? "Au 0" : "Or 0").append("  \u2022  Di 0  \u2022  Em 0");
                            cachedBwText = HUD_FMT_SB.toString();
                        }
                    } else {
                        cachedBwText = HUD_FMT_SB.toString();
                    }
                }
                if (cachedBwText.isEmpty()) {
                    return;
                }
                drawStandardBadge(mc, mod, x, y, s, cachedBwText, accentCol, textCol, shadow, true, alphaMul);
                return;
            }
            case "hud_session_timer": {
                long sec = Math.max(0L, (nowMs - SESSION_START_MS) / 1000L);
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Session", formatDurationSec(sec), accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_stopwatch": {
                long totalMs = Math.max(0L, stopwatchAccumulatedMs + (stopwatchRunning ? Math.max(0L, nowMs - stopwatchLastStartMs) : 0L));
                long tenthsTotal = totalMs / 100L;
                if (en != cachedSwEn || cachedSwTenths < 0L || (activeFastFormatTick && tenthsTotal != cachedSwTenths)) {
                    cachedSwTenths = tenthsTotal;
                    cachedSwEn = en;
                    long sec = tenthsTotal / 10L;
                    int tenth = (int) (tenthsTotal % 10L);
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(en ? "Timer: " : "Chrono: ");
                    appendTwoDigits(HUD_FMT_SB, sec / 60L);
                    HUD_FMT_SB.append(':');
                    appendTwoDigits(HUD_FMT_SB, sec % 60L);
                    HUD_FMT_SB.append('.').append(tenth);
                    cachedSwText = HUD_FMT_SB.toString();
                }
                drawStandardBadge(mc, mod, x, y, s, cachedSwText, stopwatchRunning ? accentCol : NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul), textCol, shadow, true, alphaMul);
                return;
            }
            case "hud_pitch_yaw": {
                int yawI = Math.round(mc.thePlayer != null ? MathHelper.wrapAngleTo180_float(mc.thePlayer.rotationYaw) : 0.0F);
                int pitchI = Math.round(mc.thePlayer != null ? mc.thePlayer.rotationPitch : 0.0F);
                if (cachedYawInt == Integer.MIN_VALUE || (activeFastFormatTick && (yawI != cachedYawInt || pitchI != cachedPitchInt))) {
                    cachedYawInt = yawI;
                    cachedPitchInt = pitchI;
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(yawI).append("\u00b0 / ").append(pitchI).append('\u00b0');
                    cachedAnglesText = HUD_FMT_SB.toString();
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Angles", cachedAnglesText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_light_level":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Light" : "Lumière", formatSmallInt(cachedLightLevel), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_saturation": {
                float sat = (mc.thePlayer != null && mc.thePlayer.getFoodStats() != null)
                        ? mc.thePlayer.getFoodStats().getSaturationLevel() : 20.0F;
                int tenths = Math.round(sat * 10.0F);
                if (tenths != cachedSatTenths) {
                    cachedSatTenths = tenths;
                    cachedSatText = formatFixed1(sat, null, null);
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Saturation", cachedSatText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_absorption": {
                float abs = mc.thePlayer != null ? mc.thePlayer.getAbsorptionAmount() * 0.5F : 0.0F;
                int tenths = Math.round(abs * 10.0F);
                if (tenths != cachedAbsTenths) {
                    cachedAbsTenths = tenths;
                    cachedAbsText = formatFixed1(abs, "+", null);
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Absorption", cachedAbsText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_xp_info": {
                int lvl = mc.thePlayer != null ? mc.thePlayer.experienceLevel : 0;
                int pct = mc.thePlayer != null ? Math.round(mc.thePlayer.experience * 100.0F) : 0;
                if (lvl != cachedXpLvl || pct != cachedXpPct || en != cachedXpEn) {
                    cachedXpLvl = lvl;
                    cachedXpPct = pct;
                    cachedXpEn = en;
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(en ? "Lv." : "Niv.").append(lvl).append(" (").append(pct).append("%)");
                    cachedXpText = HUD_FMT_SB.toString();
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "XP", cachedXpText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_day_counter": {
                long rawWorldTime = (mc.theWorld != null && mc.theWorld.getWorldInfo() != null)
                        ? mc.theWorld.getWorldInfo().getWorldTime()
                        : (mc.theWorld != null ? mc.theWorld.getWorldTime() : 0L);
                long day = Math.max(0L, rawWorldTime / 24000L);
                if (day != cachedDayVal) {
                    cachedDayVal = day;
                    cachedDayText = day < SMALL_INT_LUT.length ? SMALL_INT_LUT[(int) day] : Long.toString(day);
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Day" : "Jour", cachedDayText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_chunk_coords": {
                int bx = mc.thePlayer != null ? MathHelper.floor_double(mc.thePlayer.posX) : 0;
                int bz = mc.thePlayer != null ? MathHelper.floor_double(mc.thePlayer.posZ) : 0;
                if (bx != cachedChunkBx || bz != cachedChunkBz) {
                    cachedChunkBx = bx;
                    cachedChunkBz = bz;
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append('[').append(bx >> 4).append(", ").append(bz >> 4).append("] (").append(bx & 15).append(',').append(bz & 15).append(')');
                    cachedChunkText = HUD_FMT_SB.toString();
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Chunk", cachedChunkText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_entity_count": {
                int total = (mc.theWorld != null && mc.theWorld.loadedEntityList != null) ? mc.theWorld.loadedEntityList.size() : 0;
                int culled = PureFPSConfig.culledEntitiesLastFrame;
                if (en != cachedEntEn || cachedEntTotal < 0 || (activeFastFormatTick && (total != cachedEntTotal || culled != cachedEntCulled))) {
                    cachedEntTotal = total;
                    cachedEntCulled = culled;
                    cachedEntEn = en;
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(total).append(" (-").append(culled).append(')');
                    cachedEntText = HUD_FMT_SB.toString();
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Entities" : "Entités", cachedEntText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_vbo_stats": {
                int chunks = PureFPSConfig.chunksBatchedLastFrame;
                int draws = PureFPSConfig.multiDrawsLastFrame;
                if (en != cachedVboEn || cachedVboChunks < 0 || (activeFastFormatTick && (chunks != cachedVboChunks || draws != cachedVboDraws))) {
                    cachedVboChunks = chunks;
                    cachedVboDraws = draws;
                    cachedVboEn = en;
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(chunks).append("c -> ").append(draws).append(en ? " batches" : " lots");
                    cachedVboText = HUD_FMT_SB.toString();
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "GPU", cachedVboText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_cps_ratio": {
                if (lCps != cachedRatioL || rCps != cachedRatioR) {
                    cachedRatioL = lCps;
                    cachedRatioR = rCps;
                    if (rCps <= 0) {
                        HUD_FMT_SB.setLength(0);
                        cachedRatioText = HUD_FMT_SB.append(lCps).append(":0").toString();
                    } else {
                        cachedRatioText = formatFixed1((double) lCps / (double) rCps, null, ":1");
                    }
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Ratio", cachedRatioText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_hit_counter":
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Hits" : "Coups", formatSmallInt(sessionHitCount), accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_damage_taken": {
                int tenths = Math.round(lastDamageHearts * 10.0F);
                if (tenths != cachedDmgTenths || en != cachedDmgEn) {
                    cachedDmgTenths = tenths;
                    cachedDmgEn = en;
                    cachedDmgText = formatFixed1(lastDamageHearts, "-", en ? " hearts" : " cœurs");
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Impact", cachedDmgText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_target_hud":
                renderTargetHudWidget(mc, mod, ws, x, y, s, nowMs, accentCol, textCol, shadow, preview, alphaMul);
                return;
            case "hud_mouse_stroker": {
                float bw = 50.0F;
                float bh = 50.0F;
                mod.setBaseHudSize(bw, bh);
                x = clampHudX(x, bw * s);
                y = clampHudY(y, bh * s);
                syncPreviewPosIfNeeded(mod, x, y);
                drawHudCard(mod, x, y, bw, bh, s, alphaMul);
                float cx = x + bw * 0.5F * s;
                float cy = y + bh * 0.5F * s;
                int cross = NanoUiRenderer.mulAlpha(theme.hudBorder, alphaMul);
                NanoUiRenderer.drawLine(x + 6.0F * s, cy, x + (bw - 6.0F) * s, cy, 0.7F * s, cross);
                NanoUiRenderer.drawLine(cx, y + 6.0F * s, cx, y + (bh - 6.0F) * s, 0.7F * s, cross);
                float amp = wsNum(ws.num1, 1.0F);
                float dx = NanoUiRenderer.clamp(mouseRadarX * amp, -18.0F, 18.0F) * s;
                float dy = NanoUiRenderer.clamp(mouseRadarY * amp, -18.0F, 18.0F) * s;
                NanoUiRenderer.drawCircle(cx + dx, cy + dy, 3.2F * s, accentCol);
                return;
            }
            case "hud_wasd_mini": {
                mod.setBaseHudSize(44.0F, 30.0F);
                x = clampHudX(x, 44.0F * s);
                y = clampHudY(y, 30.0F * s);
                syncPreviewPosIfNeeded(mod, x, y);
                drawHudCard(mod, x, y, 44.0F, 30.0F, s, alphaMul);
                GameSettings gs = mc.gameSettings;
                boolean showLetters = wsBool(ws.showPrefix, false);
                boolean showBrackets = wsBool(ws.brackets, false);
                boolean showDot = wsBool(ws.dotIndicator, true);
                int offBg = NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.hudSubtext, 0x38), alphaMul);
                int onBg = NanoUiRenderer.mulAlpha(theme.hudKeyActiveBg, alphaMul);
                int onTxt = NanoUiRenderer.mulAlpha(theme.hudKeyActiveText, alphaMul);
                int tileBorder = showBrackets ? NanoUiRenderer.mulAlpha(theme.hudBorder, alphaMul) : 0;
                float tileBorderPx = showBrackets ? 1.0F : 0.0F;
                float ksz = 10.0F * s;
                float kr = 2.0F * s;
                boolean kw = gs != null && isKeyBindDownRealtime(mc, gs.keyBindForward);
                boolean ka = gs != null && isKeyBindDownRealtime(mc, gs.keyBindLeft);
                boolean ks = gs != null && isKeyBindDownRealtime(mc, gs.keyBindBack);
                boolean kd = gs != null && isKeyBindDownRealtime(mc, gs.keyBindRight);
                NanoUiRenderer.drawRoundedRect(x + 17.0F * s, y + 4.0F * s, ksz, ksz, kr, kw ? onBg : offBg, tileBorder, tileBorderPx);
                NanoUiRenderer.drawRoundedRect(x + 5.0F * s, y + 16.0F * s, ksz, ksz, kr, ka ? onBg : offBg, tileBorder, tileBorderPx);
                NanoUiRenderer.drawRoundedRect(x + 17.0F * s, y + 16.0F * s, ksz, ksz, kr, ks ? onBg : offBg, tileBorder, tileBorderPx);
                NanoUiRenderer.drawRoundedRect(x + 29.0F * s, y + 16.0F * s, ksz, ksz, kr, kd ? onBg : offBg, tileBorder, tileBorderPx);
                if (showDot) {
                    NanoUiRenderer.drawCircle(x + 7.0F * s, y + 7.0F * s, 1.6F * s, (kw || ka || ks || kd) ? accentCol : NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul));
                }
                if (showLetters && gs != null) {
                    float ls = s * 0.72F;
                    float topRowY = centeredTextY(y + 4.0F * s, ksz, ls);
                    float botRowY = centeredTextY(y + 16.0F * s, ksz, ls);
                    queueText(cachedKeyLabel(0, gs.keyBindForward.getKeyCode(), "W"), x + 22.0F * s, topRowY, ls, kw ? onTxt : textCol, false, true);
                    queueText(cachedKeyLabel(1, gs.keyBindLeft.getKeyCode(), "A"), x + 10.0F * s, botRowY, ls, ka ? onTxt : textCol, false, true);
                    queueText(cachedKeyLabel(2, gs.keyBindBack.getKeyCode(), "S"), x + 22.0F * s, botRowY, ls, ks ? onTxt : textCol, false, true);
                    queueText(cachedKeyLabel(3, gs.keyBindRight.getKeyCode(), "D"), x + 34.0F * s, botRowY, ls, kd ? onTxt : textCol, false, true);
                }
                if (showBrackets) {
                    int bCol = NanoUiRenderer.mulAlpha(theme.accent, alphaMul * 0.65F);
                    NanoUiRenderer.drawRoundedRect(x + 1.5F * s, y + 5.0F * s, 1.2F * s, 20.0F * s, 0.5F * s, bCol, 0, 0.0F);
                    NanoUiRenderer.drawRoundedRect(x + 41.3F * s, y + 5.0F * s, 1.2F * s, 20.0F * s, 0.5F * s, bCol, 0, 0.0F);
                }
                return;
            }
            case "hud_sneak_badge": {
                boolean flying = mc.thePlayer != null && mc.thePlayer.capabilities != null && mc.thePlayer.capabilities.isFlying;
                boolean snk = (mc.thePlayer != null && mc.thePlayer.isSneaking()) || (MashFlags.toggleSneakEnabled && MashFlags.sneakerActive && !flying);
                String val = snk ? (en ? "Active" : "Actif") : (en ? "Standing" : "Debout");
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Sneak" : "Accroupi", val, snk ? accentCol : NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul), textCol, shadow, alphaMul);
                return;
            }
            case "hud_fly_speed": {
                float fs = (mc.thePlayer != null && mc.thePlayer.capabilities != null)
                        ? mc.thePlayer.capabilities.getFlySpeed() * 20.0F : 1.0F;
                int tenths = Math.round(fs * 10.0F);
                if (tenths != cachedFlyTenths) {
                    cachedFlyTenths = tenths;
                    cachedFlyText = formatFixed1(fs, null, "x");
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Fly" : "Vol", cachedFlyText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_packet_rate": {
                float clientTps = computeMeasuredClientTps(System.nanoTime());
                int tenths = Math.round(clientTps * 10.0F);
                if (cachedClientTpsTenths == Integer.MIN_VALUE || (activeFastFormatTick && tenths != cachedClientTpsTenths)) {
                    cachedClientTpsText = formatFixed1(clientTps, null, " TPS");
                    cachedClientTpsTenths = tenths;
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, "Client", cachedClientTpsText, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_weather_badge": {
                String w = en ? "Clear" : "Clair";
                if (MashFlags.weatherChangerEnabled) {
                    w = MashFlags.weatherMode == 0 ? (en ? "Clear" : "Clair") : (MashFlags.weatherMode == 1 ? (en ? "Rain" : "Pluie") : (en ? "Storm" : "Orage"));
                } else if (mc.theWorld != null) {
                    if (mc.theWorld.isThundering()) w = en ? "Storm" : "Orage";
                    else if (mc.theWorld.isRaining()) w = en ? "Rain" : "Pluie";
                }
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Weather" : "Météo", w, accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_moon_phase": {
                int phase = mc.theWorld != null ? mc.theWorld.getMoonPhase() : 0;
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Moon" : "Lune", (en ? MOON_PHASES_EN : MOON_PHASES_FR)[phase & 7], accentCol, textCol, shadow, alphaMul);
                return;
            }
            case "hud_durability_helmet":
                drawArmorSlotDuraBadge(mc, mod, ws, 3, en ? "Helmet" : "Casque", x, y, s, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_durability_chest":
                drawArmorSlotDuraBadge(mc, mod, ws, 2, en ? "Chestplate" : "Plastron", x, y, s, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_durability_legs":
                drawArmorSlotDuraBadge(mc, mod, ws, 1, en ? "Leggings" : "Jambières", x, y, s, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_durability_boots":
                drawArmorSlotDuraBadge(mc, mod, ws, 0, en ? "Boots" : "Bottes", x, y, s, accentCol, textCol, shadow, alphaMul);
                return;
            case "hud_weapon_dura": {
                ItemStack held = mc.thePlayer != null ? mc.thePlayer.getHeldItem() : null;
                int rem = (held != null && held.isItemStackDamageable())
                        ? (held.getMaxDamage() - held.getItemDamage()) : -1;
                if (rem != ws.lastIntVal || ws.cachedIntText == null) {
                    ws.lastIntVal = rem;
                    ws.cachedIntText = rem >= 0 ? formatSmallInt(rem) : "--";
                }
                int valCol = resolveDurabilityColor(held, theme, textCol, alphaMul);
                drawPrefixedBadge(mc, mod, ws, x, y, s, en ? "Weapon" : "Arme", ws.cachedIntText, accentCol, valCol, shadow, alphaMul);
                return;
            }
            case "hud_hotbar_mirror": {
                mod.setBaseHudSize(184.0F, 22.0F);
                x = clampHudX(x, 184.0F * s);
                y = clampHudY(y, 22.0F * s);
                syncPreviewPosIfNeeded(mod, x, y);
                drawHudCard(mod, x, y, 184.0F, 22.0F, s, alphaMul);
                int sel = (mc.thePlayer != null && mc.thePlayer.inventory != null)
                        ? NanoUiRenderer.clamp(mc.thePlayer.inventory.currentItem, 0, 8) : 0;
                if (wsBool(ws.flag1, true)) {
                    float slotBorderPx = NanoUiRenderer.clamp(s * Math.max(1.0F, NanoUiRenderer.getScaleFactor() * 0.5F), 0.75F, 4.0F);
                    NanoUiRenderer.drawRoundedRect(x + (3.0F + sel * 20.0F) * s, y + 2.0F * s, 18.0F * s, 18.0F * s, 3.5F * s, NanoUiRenderer.mulAlpha(theme.accentSoft, alphaMul), accentCol, slotBorderPx);
                }
                if (mc.thePlayer != null && mc.thePlayer.inventory != null && mc.thePlayer.inventory.mainInventory != null) {
                    ItemStack[] main = mc.thePlayer.inventory.mainInventory;
                    int limit = Math.min(9, main.length);
                    for (int slot = 0; slot < limit; slot++) {
                        ItemStack st = main[slot];
                        if (st != null) {
                            queueItem(st, x + (4.0F + slot * 20.0F) * s, y + 3.0F * s, s, true);
                        }
                    }
                }
                return;
            }
            case "hud_inventory_grid": {
                mod.setBaseHudSize(166.0F, 58.0F);
                x = clampHudX(x, 166.0F * s);
                y = clampHudY(y, 58.0F * s);
                syncPreviewPosIfNeeded(mod, x, y);
                drawHudCard(mod, x, y, 166.0F, 58.0F, s, alphaMul);
                boolean counts = wsBool(ws.flag1, true);
                if (mc.thePlayer != null && mc.thePlayer.inventory != null && mc.thePlayer.inventory.mainInventory != null) {
                    ItemStack[] main = mc.thePlayer.inventory.mainInventory;
                    for (int row = 0; row < 3; row++) {
                        for (int col = 0; col < 9; col++) {
                            int idx = 9 + row * 9 + col;
                            if (idx < main.length && main[idx] != null) {
                                queueItem(main[idx], x + (3.0F + col * 18.0F) * s, y + (3.0F + row * 18.0F) * s, s, counts);
                            }
                        }
                    }
                }
                return;
            }
            case "hud_pearl_cooldown":
                drawCooldownBadge(mc, mod, ws, true, x, y, s, nowMs, lastPearlThrowMs, 15.0F, en ? "Pearl: " : "Perle: ", en ? "Pearl: Ready" : "Perle: Prête", accentCol, textCol, shadow, preview, en, alphaMul);
                return;
            case "hud_gapple_cooldown":
                drawCooldownBadge(mc, mod, ws, false, x, y, s, nowMs, lastGappleEatMs, 5.0F, en ? "Regen: " : "Régén: ", en ? "Regen: Ready" : "Régén: Prête", accentCol, textCol, shadow, preview, en, alphaMul);
                return;
            case "hud_music":
                renderMusicWidget(mc, mod, ws, x, y, s, nowMs, accentCol, textCol, shadow, preview, alphaMul);
                return;
            case "hud_custom_label":
            default: {
                int idx = wsMode(ws.mode1, 0);
                String val = CUSTOM_LABEL_PRESETS[NanoUiRenderer.clamp(idx, 0, CUSTOM_LABEL_PRESETS.length - 1)];
                drawStandardBadge(mc, mod, x, y, s, val, accentCol, textCol, shadow, true, alphaMul);
            }
        }
    }

    private static void appendBwRes(StringBuilder sb, String label, int count, boolean hideZero) {
        if (!hideZero || count > 0) {
            if (sb.length() > 0) {
                sb.append("  \u2022  ");
            }
            sb.append(label).append(count);
        }
    }

    private static void drawPrefixedBadge(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s,
            String prefix, String val, int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        drawStandardBadge(mc, mod, x, y, s, formatBadgeTextCached(ws, prefix, val, false), accentCol, textCol, shadow, wsBool(ws.dotIndicator, true), alphaMul);
    }

    private static void drawCooldownBadge(
            Minecraft mc, MashModule mod, WidgetSettings ws, boolean isPearl, float x, float y, float s, long nowMs, long lastTriggerMs,
            float defDur, String activePrefix, String readyText,
            int accentCol, int textCol, boolean shadow, boolean preview, boolean en, float alphaMul
    ) {
        float dur = wsNum(ws.num1, defDur);
        float rem = (lastTriggerMs > 0L) ? Math.max(0.0F, dur - Math.max(0L, nowMs - lastTriggerMs) * 0.001F) : 0.0F;
        if (!preview && rem <= 0.05F) {
            return;
        }
        String val;
        if (rem > 0.05F) {
            int tenths = Math.round(rem * 10.0F);
            if (isPearl) {
                if (cachedPearlCdTenths == Integer.MIN_VALUE || en != cachedPearlCdEn
                        || (activeFastFormatTick && tenths != cachedPearlCdTenths)) {
                    cachedPearlCdTenths = tenths;
                    cachedPearlCdEn = en;
                    cachedPearlCdText = formatFixed1(rem, activePrefix, "s");
                }
                val = cachedPearlCdText;
            } else {
                if (cachedGappleCdTenths == Integer.MIN_VALUE || en != cachedGappleCdEn
                        || (activeFastFormatTick && tenths != cachedGappleCdTenths)) {
                    cachedGappleCdTenths = tenths;
                    cachedGappleCdEn = en;
                    cachedGappleCdText = formatFixed1(rem, activePrefix, "s");
                }
                val = cachedGappleCdText;
            }
        } else {
            val = readyText;
        }
        drawStandardBadge(mc, mod, x, y, s, val, accentCol, textCol, shadow, true, alphaMul);
    }

    private static boolean isNumericOrPrivateIp(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        String host = raw.trim().toLowerCase(Locale.ROOT);
        int colon = host.indexOf(':');
        if (colon >= 0) {
            host = host.substring(0, colon);
        }
        if ("localhost".equals(host)) {
            return true;
        }
        int dots = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c == '.') {
                dots++;
            } else if (c < '0' || c > '9') {
                return false;
            }
        }
        return dots == 3 && host.length() >= 7;
    }

    private static void drawArmorSlotDuraBadge(
            Minecraft mc, MashModule mod, WidgetSettings ws, int slot, String label,
            float x, float y, float s, int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        ItemStack st = (mc.thePlayer != null && mc.thePlayer.inventory != null
                && mc.thePlayer.inventory.armorInventory != null
                && slot >= 0 && slot < mc.thePlayer.inventory.armorInventory.length)
                ? mc.thePlayer.inventory.armorInventory[slot] : null;
        int rem = (st != null && st.isItemStackDamageable())
                ? (st.getMaxDamage() - st.getItemDamage()) : -1;
        if (rem != ws.lastIntVal || ws.cachedIntText == null) {
            ws.lastIntVal = rem;
            ws.cachedIntText = rem >= 0 ? formatSmallInt(rem) : "--";
        }
        int valCol = resolveDurabilityColor(st, UiThemePalette.current(), textCol, alphaMul);
        drawPrefixedBadge(mc, mod, ws, x, y, s, label, ws.cachedIntText, accentCol, valCol, shadow, alphaMul);
    }

    private static int resolveDurabilityColor(ItemStack st, UiThemePalette theme, int textCol, float alphaMul) {
        if (st == null || !st.isItemStackDamageable()) {
            return textCol;
        }
        int max = st.getMaxDamage();
        if (max <= 0) {
            return textCol;
        }
        float ratio = (float) Math.max(0, max - st.getItemDamage()) / (float) max;
        if (ratio < 0.20F) {
            return NanoUiRenderer.mulAlpha(theme.danger, alphaMul);
        }
        if (ratio <= 0.50F) {
            return NanoUiRenderer.mulAlpha(theme.warning, alphaMul);
        }
        return textCol;
    }

    private static void renderWatermarkWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s,
            int fps, int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        UiThemePalette theme = UiThemePalette.current();
        int style = wsMode(ws.mode1, 0);
        boolean inlineFps = wsBool(ws.flag1, false);
        if (inlineFps && (cachedWmFps == Integer.MIN_VALUE || (activeFastFormatTick && fps != cachedWmFps))) {
            cachedWmFps = fps;
            HUD_FMT_SB.setLength(0);
            cachedWmFpsText = HUD_FMT_SB.append(fps).append(" FPS").toString();
        }

        String leadText = (style == 0) ? "MashClient" : "MASH";
        String tailText = inlineFps ? cachedWmFpsText : (style == 1 ? "FPS" : null);
        boolean hasSep = tailText != null;

        float leftPad = 15.0F;
        float rightPad = 8.0F;
        float sepGap = 5.0F;
        float leadW = measureText(mc, leadText);
        float sepW = hasSep ? measureText(mc, "\u2022") : 0.0F;
        float tailW = hasSep ? measureText(mc, tailText) : 0.0F;
        float contentW = leadW + (hasSep ? (sepGap * 2.0F + sepW + tailW) : 0.0F);
        float bw = Math.max(52.0F, leftPad + contentW + rightPad);
        float bh = 19.0F;

        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);

        drawHudPanel(mod, x, y, bw, bh, s, alphaMul);

        // Pastille d'accent raffinée (halo doux + cœur net)
        float dotCx = x + 7.8F * s;
        float dotCy = y + bh * 0.5F * s;
        NanoUiRenderer.drawCircle(dotCx, dotCy, 2.9F * s, NanoUiRenderer.mulAlpha(accentCol, 0.22F));
        NanoUiRenderer.drawCircle(dotCx, dotCy, 1.65F * s, accentCol);

        float textY = centeredTextY(y, bh * s, s);
        float curX = x + leftPad * s;
        queueText(leadText, curX, textY, s, textCol, shadow, false);
        if (hasSep) {
            curX += (leadW + sepGap) * s;
            int sepCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul * 0.78F);
            queueText("\u2022", curX, textY, s, sepCol, false, false);
            curX += (sepW + sepGap) * s;
            queueText(tailText, curX, textY, s, textCol, shadow, false);
        }
    }

    private static float stepKeyAnim(int idx, boolean down, float dt) {
        float cur = KEY_PRESS_ANIM[idx];
        if (down) {
            if (cur < 0.55F) {
                cur = 0.55F;
            }
            cur = Math.min(1.0F, cur + dt * 18.0F);
        } else {
            cur = Math.max(0.0F, cur - dt * 9.5F);
        }
        KEY_PRESS_ANIM[idx] = cur;
        return cur;
    }

    private static void renderKeystrokesWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s, long nowMs,
            int lCps, int rCps, int textCol, boolean shadow, float alphaMul
    ) {
        boolean showMouse = wsBool(ws.flag1, true);
        boolean cpsOnMouse = wsBool(ws.flag2, true);
        boolean showSpace = wsBool(ws.flag3, true);

        float gap = 2.0F;
        float keyW = 24.0F;
        float keyH = 22.0F;
        float bw = keyW * 3.0F + gap * 2.0F; // 76.0F symétrique exact (24 | 2 | 24 | 2 | 24)
        float mouseH = cpsOnMouse ? 22.0F : 19.0F;
        float spaceH = 15.0F;
        float bh = (keyH * 2.0F + gap)
                + (showMouse ? (gap + mouseH) : 0.0F)
                + (showSpace ? (gap + spaceH) : 0.0F);
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);

        GameSettings gs = mc.gameSettings;
        if (gs == null) {
            return;
        }
        boolean kw = isKeyBindDownRealtime(mc, gs.keyBindForward);
        boolean ka = isKeyBindDownRealtime(mc, gs.keyBindLeft);
        boolean ks = isKeyBindDownRealtime(mc, gs.keyBindBack);
        boolean kd = isKeyBindDownRealtime(mc, gs.keyBindRight);
        boolean kj = isKeyBindDownRealtime(mc, gs.keyBindJump);
        int btnCount = Mouse.isCreated() ? Mouse.getButtonCount() : 0;
        boolean ml = btnCount > 0 && mc.currentScreen == null && Mouse.isButtonDown(0);
        boolean mr = btnCount > 1 && mc.currentScreen == null && Mouse.isButtonDown(1);

        float dt = activeAnimDt;
        float animW = stepKeyAnim(0, kw, dt);
        float animA = stepKeyAnim(1, ka, dt);
        float animS = stepKeyAnim(2, ks, dt);
        float animD = stepKeyAnim(3, kd, dt);
        float animL = stepKeyAnim(4, ml, dt);
        float animR = stepKeyAnim(5, mr, dt);
        float animSpace = stepKeyAnim(6, kj, dt);

        UiThemePalette theme = UiThemePalette.current();
        boolean useThemePressed = (ws.color1 == null)
                || (!ws.color1.isChroma() && ws.color1.getRawArgb() == DEFAULT_KEYSTROKE_PRESSED_ARGB);
        int pressedArgb = useThemePressed
                ? NanoUiRenderer.mulAlpha(theme.hudKeyActiveBg, alphaMul)
                : NanoUiRenderer.mulAlpha(wsColor(ws.color1, nowMs, theme.hudKeyActiveBg), alphaMul);
        int pressedTextArgb;
        if (useThemePressed) {
            pressedTextArgb = NanoUiRenderer.mulAlpha(theme.hudKeyActiveText, alphaMul);
        } else {
            int pr = (pressedArgb >>> 16) & 0xFF;
            int pg = (pressedArgb >>> 8) & 0xFF;
            int pb = pressedArgb & 0xFF;
            int lum = (pr * 299 + pg * 587 + pb * 114) / 1000;
            pressedTextArgb = NanoUiRenderer.mulAlpha(lum >= 140 ? 0xFF09090B : 0xFFFAFAFA, alphaMul);
        }

        String nw = cachedKeyLabel(0, gs.keyBindForward.getKeyCode(), "W");
        String na = cachedKeyLabel(1, gs.keyBindLeft.getKeyCode(), "A");
        String ns = cachedKeyLabel(2, gs.keyBindBack.getKeyCode(), "S");
        String nd = cachedKeyLabel(3, gs.keyBindRight.getKeyCode(), "D");

        float col1X = x + (keyW + gap) * s;
        float col2X = x + (keyW * 2.0F + gap * 2.0F) * s;
        float row2Y = y + (keyH + gap) * s;

        drawKeyCap(mod, theme, col1X, y, keyW, keyH, s, animW, pressedArgb, pressedTextArgb, nw, null, textCol, shadow, alphaMul);
        drawKeyCap(mod, theme, x, row2Y, keyW, keyH, s, animA, pressedArgb, pressedTextArgb, na, null, textCol, shadow, alphaMul);
        drawKeyCap(mod, theme, col1X, row2Y, keyW, keyH, s, animS, pressedArgb, pressedTextArgb, ns, null, textCol, shadow, alphaMul);
        drawKeyCap(mod, theme, col2X, row2Y, keyW, keyH, s, animD, pressedArgb, pressedTextArgb, nd, null, textCol, shadow, alphaMul);

        float curY = keyH * 2.0F + gap * 2.0F;
        if (showMouse) {
            if (cpsOnMouse) {
                if (lCps != cachedKeyCpsL) {
                    cachedKeyCpsL = lCps;
                    HUD_FMT_SB.setLength(0);
                    cachedKeyCpsLLabel = HUD_FMT_SB.append(lCps).append(" CPS").toString();
                }
                if (rCps != cachedKeyCpsR) {
                    cachedKeyCpsR = rCps;
                    HUD_FMT_SB.setLength(0);
                    cachedKeyCpsRLabel = HUD_FMT_SB.append(rCps).append(" CPS").toString();
                }
            }
            float mouseW = (bw - gap) * 0.5F; // 37.0F exact
            float mRowY = y + curY * s;
            drawKeyCap(mod, theme, x, mRowY, mouseW, mouseH, s, animL, pressedArgb, pressedTextArgb, "LMB", cpsOnMouse ? cachedKeyCpsLLabel : null, textCol, shadow, alphaMul);
            drawKeyCap(mod, theme, x + (mouseW + gap) * s, mRowY, mouseW, mouseH, s, animR, pressedArgb, pressedTextArgb, "RMB", cpsOnMouse ? cachedKeyCpsRLabel : null, textCol, shadow, alphaMul);
            curY += mouseH + gap;
        }
        if (showSpace) {
            float spaceY = y + curY * s;
            drawHudPanelAnimated(mod, theme, x, spaceY, bw, spaceH, s, alphaMul, animSpace, pressedArgb);
            float ease = animSpace * (2.0F - animSpace);
            int barCol = NanoUiRenderer.lerpColor(textCol, pressedTextArgb, ease);
            float barW = 36.0F;
            float barH = 1.8F;
            float barX = x + (bw - barW) * 0.5F * s;
            float barY = spaceY + (spaceH - barH) * 0.5F * s;
            NanoUiRenderer.drawRoundedRect(barX, barY, barW * s, barH * s, barH * 0.5F * s, barCol, 0, 0.0F);
        }
    }

    private static void drawKeyCap(
            MashModule mod, UiThemePalette theme, float x, float y, float w, float h, float s,
            float pressAnim, int pressedArgb, int pressedTextArgb,
            String label, String subLabel, int textCol, boolean shadow, float alphaMul
    ) {
        drawHudPanelAnimated(mod, theme, x, y, w, h, s, alphaMul, pressAnim, pressedArgb);
        float ease = pressAnim * (2.0F - pressAnim);
        int curTextCol = NanoUiRenderer.lerpColor(textCol, pressedTextArgb, ease);
        boolean curShadow = shadow && ease < 0.55F;
        float centerX = x + w * 0.5F * s;
        if (subLabel == null) {
            queueText(label, centerX, centeredTextY(y, h * s, s), s, curTextCol, curShadow, true);
        } else {
            float primaryScale = s * 0.90F;
            float subScale = s * 0.72F;
            int restSubCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul);
            int curSubCol = NanoUiRenderer.lerpColor(restSubCol, NanoUiRenderer.mulAlpha(pressedTextArgb, 0.86F), ease);
            queueText(label, centerX, centeredTextY(y + 1.5F * s, 10.5F * s, primaryScale), primaryScale, curTextCol, curShadow, true);
            queueText(subLabel, centerX, centeredTextY(y + 11.5F * s, 9.0F * s, subScale), subScale, curSubCol, false, true);
        }
    }

    private static boolean isKeyBindDownRealtime(Minecraft mc, net.minecraft.client.settings.KeyBinding kb) {
        if (kb == null) {
            return false;
        }
        if (mc != null && mc.currentScreen == null) {
            return dev.purefps.client.ClientEventBridge.isKeybindPhysicallyDown(kb.getKeyCode()) || kb.isKeyDown();
        }
        return kb.isKeyDown();
    }

    private static void renderArmorWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s,
            int textCol, boolean shadow, boolean preview, float alphaMul
    ) {
        boolean vertical = wsMode(ws.mode1, 0) == 1;
        int duraMode = wsMode(ws.mode2, 0);
        boolean incHand = wsBool(ws.flag1, false);

        ItemStack[] armor = (mc.thePlayer != null && mc.thePlayer.inventory != null)
                ? mc.thePlayer.inventory.armorInventory : null;
        ItemStack heldItem = mc.thePlayer != null ? mc.thePlayer.getHeldItem() : null;
        boolean hasAny = false;
        if (armor != null && armor.length >= 4) {
            for (int i = 0; i < 4; i++) {
                if (armor[i] != null) {
                    hasAny = true;
                    break;
                }
            }
        }
        if (!hasAny && incHand && heldItem != null) {
            hasAny = true;
        }
        if (!hasAny && preview) {
            armor = getSampleArmor();
            hasAny = true;
        }
        if (!hasAny) {
            mod.setBaseHudSize(vertical ? 54.0F : 86.0F, vertical ? 78.0F : 22.0F);
            return;
        }

        UiThemePalette theme = UiThemePalette.current();
        int slots = incHand ? 5 : 4;
        float bw = vertical ? (duraMode == 0 ? 24.0F : 60.0F) : (slots * 20.0F + 8.0F);
        float bh = vertical ? (slots * 19.0F + 6.0F) : (duraMode == 0 ? 22.0F : 31.0F);
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, bw, bh, s, alphaMul);

        for (int idx = 0; idx < slots; idx++) {
            ItemStack st = idx < 4
                    ? ((armor != null && armor.length >= 4) ? armor[3 - idx] : null)
                    : (heldItem != null ? heldItem : (preview ? getSampleSword() : null));
            if (st == null) {
                continue;
            }
            if (!vertical) {
                float ix = x + (6.0F + idx * 20.0F) * s;
                queueItem(st, ix, y + 3.0F * s, s, duraMode == 0);
                if (duraMode > 0 && st.isItemStackDamageable()) {
                    float dScale = s * 0.80F;
                    int duraCol = resolveDurabilityColor(st, theme, textCol, alphaMul);
                    queueText(formatItemDura(idx, st, duraMode), ix + 8.0F * s, centeredTextY(y + 19.5F * s, 10.0F * s, dScale), dScale, duraCol, shadow, true);
                }
            } else {
                float iy = y + (4.0F + idx * 19.0F) * s;
                queueItem(st, x + 4.0F * s, iy, s, duraMode == 0);
                if (duraMode > 0 && st.isItemStackDamageable()) {
                    float dScale = s * 0.92F;
                    int duraCol = resolveDurabilityColor(st, theme, textCol, alphaMul);
                    queueText(formatItemDura(idx, st, duraMode), x + 23.5F * s, centeredTextY(iy, 16.0F * s, dScale), dScale, duraCol, shadow, false);
                }
            }
        }
    }

    private static String formatItemDura(int slot, ItemStack st, int mode) {
        int max = st.getMaxDamage();
        int rem = Math.max(0, max - st.getItemDamage());
        if (slot >= 0 && slot < ARMOR_DURA_TEXT.length
                && ARMOR_DURA_REM[slot] == rem && ARMOR_DURA_MAX[slot] == max && ARMOR_DURA_MODE[slot] == mode
                && ARMOR_DURA_TEXT[slot] != null) {
            return ARMOR_DURA_TEXT[slot];
        }
        String text;
        if (mode == 2 && max > 0) {
            HUD_FMT_SB.setLength(0);
            text = HUD_FMT_SB.append(rem * 100 / max).append('%').toString();
        } else {
            text = formatSmallInt(rem);
        }
        if (slot >= 0 && slot < ARMOR_DURA_TEXT.length) {
            ARMOR_DURA_REM[slot] = rem;
            ARMOR_DURA_MAX[slot] = max;
            ARMOR_DURA_MODE[slot] = mode;
            ARMOR_DURA_TEXT[slot] = text;
        }
        return text;
    }

    private static void renderPotionsWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s, long nowMs,
            int accentCol, int textCol, boolean shadow, boolean preview, float alphaMul
    ) {
        Collection<PotionEffect> effects = (mc.thePlayer != null) ? mc.thePlayer.getActivePotionEffects() : null;
        boolean compact = wsBool(ws.flag1, false);
        float rowH = compact ? 12.5F : 15.0F;
        UiThemePalette theme = UiThemePalette.current();

        if (effects == null || effects.isEmpty()) {
            cachedPotionCount = 0;
            if (!preview) {
                mod.setBaseHudSize(112.0F, 34.0F);
                return;
            }
            float bw = 126.0F;
            float bh = rowH * 2.0F + 8.0F;
            mod.setBaseHudSize(bw, bh);
            x = clampHudX(x, bw * s);
            y = clampHudY(y, bh * s);
            syncPreviewPosIfNeeded(mod, x, y);
            drawHudCard(mod, x, y, bw, bh, s, alphaMul);
            boolean en = PureFPSConfig.isEnglish();
            float r0Y = y + 4.0F * s;
            float r1Y = y + (4.0F + rowH) * s;
            NanoUiRenderer.drawCircle(x + 7.8F * s, r0Y + rowH * 0.5F * s, 2.2F * s, NanoUiRenderer.mulAlpha(0xFF7CAFC6, alphaMul));
            NanoUiRenderer.drawCircle(x + 7.8F * s, r1Y + rowH * 0.5F * s, 2.2F * s, NanoUiRenderer.mulAlpha(0xFFE49A3A, alphaMul));
            queueText(en ? "Speed II  \u2022  01:24" : "Rapidité II  \u2022  01:24", x + 13.8F * s, centeredTextY(r0Y, rowH * s, s), s, textCol, shadow, false);
            queueText(en ? "Fire Resistance  \u2022  03:10" : "Résistance Feu  \u2022  03:10", x + 13.8F * s, centeredTextY(r1Y, rowH * s, s), s, textCol, shadow, false);
            return;
        }

        int count = Math.min(POTION_LINES.length, effects.size());
        boolean blink = wsBool(ws.flag2, true);
        boolean blinkOn = blink && ((nowMs / 250L) & 1L) == 0L;
        if (activeFastFormatTick || count != cachedPotionCount || cachedPotionCount <= 0) {
            float maxW = 98.0F;
            int idx = 0;
            for (PotionEffect pe : effects) {
                if (idx >= count) break;
                if (pe == null) continue;
                int pid = pe.getPotionID();
                if (pid < 0 || pid >= Potion.potionTypes.length) continue;
                Potion pot = Potion.potionTypes[pid];
                if (pot == null) continue;
                HUD_FMT_SB.setLength(0);
                HUD_FMT_SB.append(I18n.format(pot.getName()));
                int amp = pe.getAmplifier();
                if (amp == 1) HUD_FMT_SB.append(" II");
                else if (amp == 2) HUD_FMT_SB.append(" III");
                else if (amp >= 3) HUD_FMT_SB.append(' ').append(amp + 1);
                HUD_FMT_SB.append("  \u2022  ").append(Potion.getDurationString(pe));
                String line = HUD_FMT_SB.toString();
                POTION_LINES[idx] = line;
                POTION_COLORS[idx] = pot.getLiquidColor() | 0xFF000000;
                POTION_LOW[idx] = pe.getDuration() < 160;
                idx++;
                maxW = Math.max(maxW, measureText(mc, line) + 21.5F);
            }
            for (int i = idx; i < POTION_LINES.length; i++) {
                POTION_LINES[i] = null;
                POTION_COLORS[i] = 0;
                POTION_LOW[i] = false;
            }
            cachedPotionCount = idx;
            cachedPotionMaxW = maxW;
        }
        int idx = cachedPotionCount;
        if (idx <= 0) {
            return;
        }
        float maxW = cachedPotionMaxW;
        float bh = idx * rowH + 8.0F;
        mod.setBaseHudSize(maxW, bh);
        x = clampHudX(x, maxW * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, maxW, bh, s, alphaMul);
        int lowCol = NanoUiRenderer.mulAlpha(theme.danger, alphaMul);
        for (int i = 0; i < idx; i++) {
            float rowY = y + (4.0F + i * rowH) * s;
            int dotCol = NanoUiRenderer.mulAlpha(POTION_COLORS[i], alphaMul);
            NanoUiRenderer.drawCircle(x + 7.8F * s, rowY + rowH * 0.5F * s, 2.2F * s, dotCol);
            int rowTextCol = (blinkOn && POTION_LOW[i]) ? lowCol : textCol;
            queueText(POTION_LINES[i], x + 13.8F * s, centeredTextY(rowY, rowH * s, s), s, rowTextCol, shadow, false);
        }
    }

    private static void renderCoordsWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s,
            int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        double px = mc.thePlayer != null ? mc.thePlayer.posX : 0.0D;
        double py = mc.thePlayer != null ? mc.thePlayer.posY : 64.0D;
        double pz = mc.thePlayer != null ? mc.thePlayer.posZ : 0.0D;
        int dec = Math.round(wsNum(ws.num1, 0.0F));
        boolean showY = wsBool(ws.flag1, true);
        int layout = wsMode(ws.mode1, 0);
        double qScale = dec <= 0 ? 1.0D : (dec == 1 ? 10.0D : 100.0D);
        long qx = dec <= 0 ? MathHelper.floor_double(px) : Math.round(px * qScale);
        long qy = dec <= 0 ? MathHelper.floor_double(py) : Math.round(py * qScale);
        long qz = dec <= 0 ? MathHelper.floor_double(pz) : Math.round(pz * qScale);

        boolean cfgChanged = (dec != cachedCoordDec || showY != cachedCoordShowY || layout != cachedCoordLayout || cachedCoordQx == Long.MIN_VALUE);
        boolean posChanged = (qx != cachedCoordQx || qy != cachedCoordQy || qz != cachedCoordQz);
        if (cfgChanged || (activeFastFormatTick && posChanged)) {
            cachedCoordQx = qx;
            cachedCoordQy = qy;
            cachedCoordQz = qz;
            cachedCoordDec = dec;
            cachedCoordShowY = showY;
            cachedCoordLayout = layout;
            if (layout == 0) {
                HUD_FMT_SB.setLength(0);
                HUD_FMT_SB.append(showY ? "XYZ: " : "XZ: ");
                appendCoord(HUD_FMT_SB, px, dec);
                if (showY) {
                    HUD_FMT_SB.append("  ");
                    appendCoord(HUD_FMT_SB, py, dec);
                }
                HUD_FMT_SB.append("  ");
                appendCoord(HUD_FMT_SB, pz, dec);
                cachedCoordInline = HUD_FMT_SB.toString();
            } else {
                HUD_FMT_SB.setLength(0);
                HUD_FMT_SB.append("X: ");
                appendCoord(HUD_FMT_SB, px, dec);
                cachedCoordRowX = HUD_FMT_SB.toString();
                if (showY) {
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append("Y: ");
                    appendCoord(HUD_FMT_SB, py, dec);
                    cachedCoordRowY = HUD_FMT_SB.toString();
                }
                HUD_FMT_SB.setLength(0);
                HUD_FMT_SB.append("Z: ");
                appendCoord(HUD_FMT_SB, pz, dec);
                cachedCoordRowZ = HUD_FMT_SB.toString();
            }
        }

        if (layout == 0) {
            drawStandardBadge(mc, mod, x, y, s, cachedCoordInline, accentCol, textCol, shadow, true, alphaMul);
        } else {
            int rows = showY ? 3 : 2;
            float rowH = 12.5F;
            float maxRowW = Math.max(measureText(mc, cachedCoordRowX), measureText(mc, cachedCoordRowZ));
            if (showY) {
                maxRowW = Math.max(maxRowW, measureText(mc, cachedCoordRowY));
            }
            float bw = Math.max(88.0F, maxRowW + 19.0F);
            float bh = rows * rowH + 8.0F;
            mod.setBaseHudSize(bw, bh);
            x = clampHudX(x, bw * s);
            y = clampHudY(y, bh * s);
            syncPreviewPosIfNeeded(mod, x, y);
            drawHudCard(mod, x, y, bw, bh, s, alphaMul);
            NanoUiRenderer.drawRoundedRect(x + 4.8F * s, y + 5.0F * s, 2.0F * s, (bh - 10.0F) * s, 1.0F * s, accentCol, 0, 0.0F);
            float tx = x + 10.8F * s;
            queueText(cachedCoordRowX, tx, centeredTextY(y + 4.0F * s, rowH * s, s), s, textCol, shadow, false);
            if (showY) {
                queueText(cachedCoordRowY, tx, centeredTextY(y + (4.0F + rowH) * s, rowH * s, s), s, textCol, shadow, false);
                queueText(cachedCoordRowZ, tx, centeredTextY(y + (4.0F + rowH * 2.0F) * s, rowH * s, s), s, textCol, shadow, false);
            } else {
                queueText(cachedCoordRowZ, tx, centeredTextY(y + (4.0F + rowH) * s, rowH * s, s), s, textCol, shadow, false);
            }
        }
    }

    private static void renderDirectionWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s, long nowMs,
            int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        float yaw = mc.thePlayer != null ? MathHelper.wrapAngleTo180_float(mc.thePlayer.rotationYaw) : 0.0F;
        float deg360 = (yaw + 180.0F + 360.0F) % 360.0F;
        boolean en = PureFPSConfig.isEnglish();
        String[] dirs = en ? DIRECTIONS_EN : DIRECTIONS_FR;
        int idx = Math.round(deg360 / 45.0F) & 7;
        int degInt = Math.round(deg360) % 360;
        boolean showDeg = wsBool(ws.flag1, true);
        int style = wsMode(ws.mode1, 0);

        if (style != cachedDirStyle || showDeg != cachedDirShowDeg || en != cachedDirEn || cachedDirIdx < 0
                || (activeFastFormatTick && (idx != cachedDirIdx || (showDeg && degInt != cachedDirDeg)))) {
            cachedDirStyle = style;
            cachedDirIdx = idx;
            cachedDirDeg = degInt;
            cachedDirShowDeg = showDeg;
            cachedDirEn = en;
            if (!showDeg) {
                cachedDirText = dirs[idx];
            } else {
                HUD_FMT_SB.setLength(0);
                HUD_FMT_SB.append(dirs[idx]).append(style == 1 ? "  \u2022  " : " ").append(degInt).append('\u00b0');
                cachedDirText = HUD_FMT_SB.toString();
            }
        }

        if (style == 1) {
            drawStandardBadge(mc, mod, x, y, s, cachedDirText, accentCol, textCol, shadow, true, alphaMul);
            return;
        }

        UiThemePalette theme = UiThemePalette.current();
        float bw = 126.0F;
        float bh = 22.0F;
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, bw, bh, s, alphaMul);

        // Fines graduations tactiques sur le bord supérieur du ruban (0.8px)
        float tickW = Math.max(0.65F, 0.8F * s);
        float tickSpan = (bw - 28.0F) * s;
        float tickStart = x + 14.0F * s;
        float tickTop = y + 2.2F * s;
        int majorTickCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul * 0.56F);
        int minorTickCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul * 0.30F);
        for (int t = 0; t <= 8; t++) {
            float tx = tickStart + tickSpan * (t / 8.0F) - tickW * 0.5F;
            if (t == 4) {
                NanoUiRenderer.drawRoundedRect(tx - 0.15F * s, tickTop, tickW + 0.3F * s, 3.2F * s, tickW * 0.5F, accentCol, 0, 0.0F);
            } else if ((t & 1) == 0) {
                NanoUiRenderer.drawRoundedRect(tx, tickTop, tickW, 2.3F * s, tickW * 0.5F, majorTickCol, 0, 0.0F);
            } else {
                NanoUiRenderer.drawRoundedRect(tx, tickTop, tickW, 1.5F * s, tickW * 0.5F, minorTickCol, 0, 0.0F);
            }
        }

        int sideCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul);
        int centerCol = resolveHudAccentTextColor(mod, theme, nowMs, alphaMul);
        float sideScale = s * 0.88F;
        float bandY = y + 6.2F * s;
        float bandH = 14.0F * s;
        queueText(dirs[(idx + 7) & 7], x + 18.0F * s, centeredTextY(bandY, bandH, sideScale), sideScale, sideCol, shadow, true);
        queueText(cachedDirText, x + bw * 0.5F * s, centeredTextY(bandY, bandH, s), s, centerCol, shadow, true);
        queueText(dirs[(idx + 1) & 7], x + (bw - 18.0F) * s, centeredTextY(bandY, bandH, sideScale), sideScale, sideCol, shadow, true);
    }

    private static void renderGraphWidget(
            Minecraft mc, MashModule mod, float x, float y, float s,
            String title, String valueText, float[] ring, float maxScale,
            int accentCol, int textCol, boolean shadow, float alphaMul
    ) {
        UiThemePalette theme = UiThemePalette.current();
        float bw = 114.0F;
        float bh = 34.0F;
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, bw, bh, s, alphaMul);

        float headerY = y + 2.5F * s;
        float headerH = 11.0F * s;
        float titleScale = s * 0.88F;
        float valScale = s * 0.92F;
        queueText(title, x + 6.5F * s, centeredTextY(headerY, headerH, titleScale), titleScale, NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul), shadow, false);
        float valW = measureTextWidth(mc, valueText, valScale);
        queueText(valueText, x + (bw - 6.5F) * s - valW, centeredTextY(headerY, headerH, valScale), valScale, textCol, shadow, false);

        float gx0 = x + 6.5F * s;
        float gy0 = y + 14.5F * s;
        float gw = (bw - 13.0F) * s;
        float gh = 15.0F * s;

        // Ligne de référence subtile à 50 % (1 seul quad SDF pour tout le cadre)
        float refThick = Math.max(0.55F, 0.6F * s);
        int refCol = NanoUiRenderer.mulAlpha(theme.hudBorder, alphaMul * (theme.light ? 0.65F : 0.50F));
        NanoUiRenderer.drawRoundedRect(gx0, gy0 + gh * 0.5F - refThick * 0.5F, gw, refThick, 0.0F, refCol, 0, 0.0F);

        float stepX = gw / (float) GRAPH_LEN;
        float barW = Math.max(1.0F * s, stepX * 0.78F);
        float safeMaxScale = (Float.isFinite(maxScale) && maxScale > 1.0F) ? maxScale : 1.0F;
        float invCeil = 1.0F / safeMaxScale;
        float minBarH = 1.2F * s;
        float barR = 0.6F * s;
        float invDenom = 1.0F / (float) (GRAPH_LEN - 1);

        // 1 seul quad SDF par barre (drawRoundedGradient), avec rampe chronologique 0.42 -> 1.0
        for (int i = 0; i < GRAPH_LEN; i++) {
            float v = ring[(graphCursor + i) % GRAPH_LEN];
            float frac = NanoUiRenderer.clamp(v * invCeil, 0.04F, 1.0F);
            float barH = Math.max(minBarH, gh * frac);
            float ageFade = 0.42F + 0.58F * ((float) i * invDenom);
            int topBarCol = NanoUiRenderer.mulAlpha(accentCol, ageFade);
            int botBarCol = NanoUiRenderer.mulAlpha(accentCol, ageFade * 0.38F);
            NanoUiRenderer.drawRoundedGradient(gx0 + i * stepX, gy0 + gh - barH, barW, barH, barR, topBarCol, botBarCol, 0, 0.0F);
        }
    }

    private static void renderTargetHudWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s, long nowMs,
            int accentCol, int textCol, boolean shadow, boolean preview, float alphaMul
    ) {
        EntityLivingBase target = (lastTargetEntity != null && !lastTargetEntity.isDead && (nowMs - lastTargetSeenMs <= 3500L))
                ? lastTargetEntity : null;
        if (target == null && !preview) {
            mod.setBaseHudSize(138.0F, 38.0F);
            return;
        }

        boolean en = PureFPSConfig.isEnglish();
        String rawName;
        if (target != null) {
            rawName = target.getDisplayName() != null
                    ? target.getDisplayName().getFormattedText()
                    : target.getName();
        } else {
            rawName = en ? "PvP Opponent" : "Adversaire PvP";
        }
        boolean nickOn = MashFlags.nickHiderEnabled;
        String nickRep = nickOn ? MashFlags.nickReplacement : null;
        boolean nameChanged = (rawName == null ? cachedTargetNameRaw != null : !rawName.equals(cachedTargetNameRaw))
                || nickOn != cachedTargetNickOn
                || (nickRep == null ? cachedTargetNickRep != null : !nickRep.equals(cachedTargetNickRep));
        if (nameChanged) {
            cachedTargetNameRaw = rawName;
            cachedTargetNickOn = nickOn;
            cachedTargetNickRep = nickRep;
            String clean = stripFormatting(rawName);
            String playerName = mc.thePlayer != null ? mc.thePlayer.getName() : null;
            if (nickOn && playerName != null && !playerName.isEmpty() && clean.contains(playerName) && nickRep != null) {
                clean = clean.replace(playerName, nickRep);
            }
            if (clean.length() > 26) {
                clean = clean.substring(0, 25) + "\u2026";
            }
            cachedTargetNameClean = clean;
        }
        String name = cachedTargetNameClean;
        float hp = target != null ? Math.max(0.0F, target.getHealth()) : 15.4F;
        float maxHp = target != null ? Math.max(1.0F, target.getMaxHealth()) : 20.0F;
        float dist = (target != null && mc.thePlayer != null) ? mc.thePlayer.getDistanceToEntity(target) : 2.84F;
        float targetFrac = NanoUiRenderer.clamp01(hp / maxHp);

        // Lissage de la barre de vie + traînée de dégâts (0 allocation)
        int targetId = target != null ? target.getEntityId() : -1;
        if (targetId != lastTrackedTargetId) {
            lastTrackedTargetId = targetId;
            smoothedTargetHpFrac = targetFrac;
            targetDamageTrailFrac = (target == null && preview) ? Math.min(1.0F, targetFrac + 0.12F) : targetFrac;
            targetTrailHoldUntilMs = 0L;
        } else if (target != null) {
            if (targetFrac < smoothedTargetHpFrac - 0.015F) {
                if (targetDamageTrailFrac < smoothedTargetHpFrac) {
                    targetDamageTrailFrac = smoothedTargetHpFrac;
                }
                targetTrailHoldUntilMs = nowMs + 120L;
            }
            float hpLerp = NanoUiRenderer.clamp01(activeAnimDt * 14.0F);
            smoothedTargetHpFrac += (targetFrac - smoothedTargetHpFrac) * hpLerp;
            if (Math.abs(targetFrac - smoothedTargetHpFrac) < 0.002F) {
                smoothedTargetHpFrac = targetFrac;
            }
            if (targetDamageTrailFrac < smoothedTargetHpFrac) {
                targetDamageTrailFrac = smoothedTargetHpFrac;
            } else if (nowMs >= targetTrailHoldUntilMs) {
                float trailLerp = NanoUiRenderer.clamp01(activeAnimDt * 4.2F);
                targetDamageTrailFrac += (smoothedTargetHpFrac - targetDamageTrailFrac) * trailLerp;
                if (Math.abs(smoothedTargetHpFrac - targetDamageTrailFrac) < 0.002F) {
                    targetDamageTrailFrac = smoothedTargetHpFrac;
                }
            }
        } else {
            smoothedTargetHpFrac = targetFrac;
            targetDamageTrailFrac = Math.min(1.0F, targetFrac + 0.12F);
        }

        boolean showDist = wsBool(ws.flag1, true);
        boolean showBar = wsBool(ws.flag2, true);
        int hpTenths = Math.round(hp * 10.0F);
        int hpPct = Math.round(targetFrac * 100.0F);
        int distTenths = Math.round(dist * 10.0F);
        if (showDist != cachedTargetShowDist || en != cachedTargetEn || cachedTargetHpTenths == Integer.MIN_VALUE
                || (activeFastFormatTick && (hpTenths != cachedTargetHpTenths || hpPct != cachedTargetHpPct || (showDist && distTenths != cachedTargetDistTenths)))) {
            cachedTargetShowDist = showDist;
            cachedTargetEn = en;
            cachedTargetHpTenths = hpTenths;
            cachedTargetHpPct = hpPct;
            cachedTargetDistTenths = distTenths;

            HUD_FMT_SB.setLength(0);
            appendFixed1(HUD_FMT_SB, hp);
            HUD_FMT_SB.append(en ? " HP" : " PV");
            cachedTargetHpText = HUD_FMT_SB.toString();

            HUD_FMT_SB.setLength(0);
            if (showDist) {
                appendFixed1(HUD_FMT_SB, dist);
                HUD_FMT_SB.append("m  \u2022  ");
            }
            HUD_FMT_SB.append(hpPct).append('%');
            cachedTargetSubText = HUD_FMT_SB.toString();
        }

        UiThemePalette theme = UiThemePalette.current();
        float nameW = measureText(mc, name);
        float hpScale = s * 0.90F;
        float hpWBase = measureText(mc, cachedTargetHpText) * 0.90F;
        float bw = Math.max(138.0F, Math.min(228.0F, nameW + hpWBase + 32.0F));
        float bh = showBar ? 38.0F : 28.0F;
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, bw, bh, s, alphaMul);

        // Barre d'accent gauche arrondie (2.5px)
        NanoUiRenderer.drawRoundedRect(x + 4.5F * s, y + 5.5F * s, 2.5F * s, (bh - 11.0F) * s, 1.25F * s, accentCol, 0, 0.0F);

        float contentX = x + 11.5F * s;
        float rightEdgeX = x + (bw - 8.5F) * s;
        float row1Y = y + 4.2F * s;
        float row1H = 11.0F * s;
        queueText(name, contentX, centeredTextY(row1Y, row1H, s), s, textCol, shadow, false);

        int hpCol = targetFrac <= 0.25F
                ? NanoUiRenderer.mulAlpha(theme.danger, alphaMul)
                : (targetFrac <= 0.50F ? NanoUiRenderer.mulAlpha(theme.warning, alphaMul) : textCol);
        float hpDrawW = measureTextWidth(mc, cachedTargetHpText, hpScale);
        queueText(cachedTargetHpText, rightEdgeX - hpDrawW, centeredTextY(row1Y, row1H, hpScale), hpScale, hpCol, shadow, false);

        float metaScale = s * 0.86F;
        queueText(cachedTargetSubText, contentX, centeredTextY(y + 15.2F * s, 9.5F * s, metaScale), metaScale, NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul), shadow, false);

        if (showBar) {
            float barW = (bw - 20.0F) * s;
            float barH = 4.5F * s;
            float barR = barH * 0.5F;
            float barY = y + 27.8F * s;
            int trackBg = NanoUiRenderer.mulAlpha(NanoUiRenderer.withAlpha(theme.hudBorder, theme.light ? 0x42 : 0x5A), alphaMul);
            NanoUiRenderer.drawRoundedRect(contentX, barY, barW, barH, barR, trackBg, 0, 0.0F);

            float drawHpFrac = NanoUiRenderer.clamp01(smoothedTargetHpFrac);
            float drawTrailFrac = NanoUiRenderer.clamp01(targetDamageTrailFrac);
            if (drawTrailFrac > drawHpFrac + 0.005F) {
                int trailCol = NanoUiRenderer.mulAlpha(theme.danger, alphaMul * 0.58F);
                NanoUiRenderer.drawRoundedRect(contentX, barY, Math.max(barH, barW * drawTrailFrac), barH, barR, trailCol, 0, 0.0F);
            }
            if (drawHpFrac > 0.005F) {
                int fillTop = accentCol;
                int fillBot = NanoUiRenderer.lerpColor(accentCol, NanoUiRenderer.withAlpha(0x000000, (accentCol >>> 24) & 0xFF), 0.16F);
                NanoUiRenderer.drawRoundedGradient(contentX, barY, Math.max(barH, barW * drawHpFrac), barH, barR, fillTop, fillBot, 0, 0.0F);
            }
        }
    }

    private static void renderMusicWidget(
            Minecraft mc, MashModule mod, WidgetSettings ws, float x, float y, float s, long nowMs,
            int accentCol, int textCol, boolean shadow, boolean preview, float alphaMul
    ) {
        boolean showLyrics = wsBool(ws.flag1, true);
        boolean showProgress = wsBool(ws.flag2, true);
        boolean showArtist = wsBool(ws.flag3, true);
        boolean compact = wsBool(ws.flag4, false);

        float bw = compact ? 160.0F : 184.0F;
        String title;
        String artist;
        String source;
        String sourceLabel;
        boolean playing;
        long posMs;
        long durationMs;
        String lyricLine = "";

        if (preview) {
            title = "Blinding Lights";
            artist = "The Weeknd";
            source = "spotify";
            sourceLabel = "Spotify";
            playing = true;
            posMs = 54_000L;
            durationMs = 200_000L;
            if (showLyrics) {
                lyricLine = "You can turn me on with just a touch, baby";
            }
        } else {
            MusicHudBridge.MusicSnapshot snap = MusicHudBridge.getSnapshot();
            if (snap == null || MusicHudBridge.isExpired(snap, nowMs)) {
                mod.setBaseHudSize(bw, compact ? 26.0F : 48.0F);
                return;
            }
            posMs = MusicHudBridge.computeEffectivePositionMs(snap, nowMs);
            if (posMs < 0L) {
                mod.setBaseHudSize(bw, compact ? 26.0F : 48.0F);
                return;
            }
            title = snap.title;
            artist = snap.artist;
            source = snap.source;
            sourceLabel = snap.sourceLabel;
            playing = snap.playing;
            durationMs = snap.durationMs;
            if (showLyrics) {
                if (snap.hasSyncedLyrics()) {
                    int lIdx = MusicHudBridge.findActiveLyricIndex(snap, posMs);
                    lyricLine = (lIdx >= 0 && lIdx < snap.lyricTexts.length) ? snap.lyricTexts[lIdx] : "";
                } else if (snap.isInstrumental()) {
                    lyricLine = "Instrumental";
                } else if (!snap.firstPlainLine.isEmpty()) {
                    lyricLine = snap.firstPlainLine;
                }
            }
        }

        UiThemePalette theme = UiThemePalette.current();
        int subtextCol = NanoUiRenderer.mulAlpha(theme.hudSubtext, alphaMul);

        // Pastille source : Spotify #10B981, Apple Music #F43F5E, sinon accent du thème
        int sourceRawCol = resolveMusicSourceColor(source, accentCol);
        int sourceDotCol = (sourceRawCol == accentCol) ? accentCol : NanoUiRenderer.mulAlpha(sourceRawCol, alphaMul);

        boolean hasProgress = showProgress && durationMs > 0L;
        String displayArtist = (artist != null && !artist.isEmpty()) ? artist : sourceLabel;
        boolean hasArtistRow = showArtist && !compact && ((displayArtist != null && !displayArtist.isEmpty()) || hasProgress);
        boolean showRow1Timer = hasProgress && !hasArtistRow;
        boolean hasLyricRow = showLyrics && lyricLine != null && !lyricLine.isEmpty();

        float padX = compact ? 6.5F : 7.5F;
        float padTop = compact ? 4.5F : 5.5F;
        float padBot = compact ? 4.5F : 5.5F;
        float row1H = compact ? 10.5F : 11.5F;
        float row2H = 9.5F;
        float barGapTop = compact ? 2.8F : 3.5F;
        float barH = 2.5F;
        float lyricGapBeforeLine = compact ? 3.5F : 4.5F;
        float lyricGapAfterLine = compact ? 2.8F : 3.5F;
        float lyricRowH = compact ? 9.5F : 10.5F;

        float curY = padTop + row1H;
        float row2Top = curY;
        if (hasArtistRow) {
            curY += row2H;
        }
        float barTop = curY + barGapTop;
        if (hasProgress) {
            curY = barTop + barH;
        }
        float hairlineY = curY + lyricGapBeforeLine;
        float lyricTop = hairlineY + lyricGapAfterLine;
        if (hasLyricRow) {
            curY = lyricTop + lyricRowH;
        }
        float bh = curY + padBot;

        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);
        drawHudCard(mod, x, y, bw, bh, s, alphaMul);

        // Cache du timer par seconde entière (0 allocation par frame)
        String timerText = "";
        if (hasProgress) {
            long posSec = posMs / 1000L;
            long durSec = durationMs / 1000L;
            if (posSec != cachedMusicTimerPosSec || durSec != cachedMusicTimerDurSec || compact != cachedMusicTimerCompact) {
                cachedMusicTimerPosSec = posSec;
                cachedMusicTimerDurSec = durSec;
                cachedMusicTimerCompact = compact;
                String posStr = MusicHudBridge.formatTimeMmSs(posMs);
                if (compact) {
                    cachedMusicTimerText = posStr;
                } else {
                    HUD_FMT_SB.setLength(0);
                    HUD_FMT_SB.append(posStr).append(" / ").append(MusicHudBridge.formatTimeMmSs(durationMs));
                    cachedMusicTimerText = HUD_FMT_SB.toString();
                }
            }
            timerText = cachedMusicTimerText;
        }

        // Row 1 : pastille colorée source + Titre en gras + indicateur pause II (ou timer si compact/sans artiste)
        float row1Y = y + padTop * s;
        float dotCx = x + (padX + 2.2F) * s;
        float dotCy = row1Y + row1H * 0.5F * s;
        NanoUiRenderer.drawCircle(dotCx, dotCy, 2.85F * s, NanoUiRenderer.mulAlpha(sourceDotCol, playing ? 0.22F : 0.12F));
        NanoUiRenderer.drawCircle(dotCx, dotCy, 1.75F * s, sourceDotCol);

        float rightReserved = 0.0F;
        if (!playing) {
            float pauseBarW = 1.35F * s;
            float pauseBarH = 5.6F * s;
            float pauseGap = 1.35F * s;
            float pauseRightX = x + (bw - padX) * s;
            float pauseY = dotCy - pauseBarH * 0.5F;
            NanoUiRenderer.drawRoundedRect(pauseRightX - pauseBarW, pauseY, pauseBarW, pauseBarH, 0.55F * s, subtextCol, 0, 0.0F);
            NanoUiRenderer.drawRoundedRect(pauseRightX - pauseBarW * 2.0F - pauseGap, pauseY, pauseBarW, pauseBarH, 0.55F * s, subtextCol, 0, 0.0F);
            rightReserved += 7.8F;
        }

        float timerRelScale = compact ? 0.76F : 0.78F;
        float timerScale = s * timerRelScale;
        if (showRow1Timer && !timerText.isEmpty()) {
            float timerDrawW = measureTextWidth(mc, timerText, timerScale);
            float timerRightX = x + (bw - padX - rightReserved) * s;
            queueText(timerText, timerRightX - timerDrawW, centeredTextY(row1Y, row1H * s, timerScale), timerScale, subtextCol, false, false);
            rightReserved += (timerDrawW / s) + 4.5F;
        }

        float titleRelScale = compact ? 0.90F : 0.96F;
        float titleScale = s * titleRelScale;
        float titleStartOff = padX + 7.5F;
        float titleMaxUnscaled = Math.max(24.0F, bw - titleStartOff - padX - rightReserved);
        String fitTitle = getCachedMusicTitleFit(mc, title, titleMaxUnscaled, titleRelScale);
        queueTextBold(fitTitle, x + titleStartOff * s, centeredTextYBold(row1Y, row1H * s, titleScale), titleScale, textCol, shadow, false);

        // Row 2 : Artiste + mm:ss / mm:ss aligné à droite
        if (hasArtistRow) {
            float metaRelScale = 0.80F;
            float metaScale = s * metaRelScale;
            float r2Y = y + row2Top * s;
            float artistRightReserved = 0.0F;
            if (hasProgress && !timerText.isEmpty()) {
                float timerDrawW = measureTextWidth(mc, timerText, metaScale);
                queueText(timerText, x + (bw - padX) * s - timerDrawW, centeredTextY(r2Y, row2H * s, metaScale), metaScale, subtextCol, false, false);
                artistRightReserved = (timerDrawW / s) + 5.5F;
            }
            if (displayArtist != null && !displayArtist.isEmpty()) {
                float artistMaxUnscaled = Math.max(20.0F, bw - padX * 2.0F - artistRightReserved);
                String fitArtist = getCachedMusicArtistFit(mc, displayArtist, artistMaxUnscaled, metaRelScale);
                queueText(fitArtist, x + padX * s, centeredTextY(r2Y, row2H * s, metaScale), metaScale, subtextCol, false, false);
            }
        }

        // Barre de progression arrondie (2.5 px)
        if (hasProgress) {
            float barX = x + padX * s;
            float barY = y + barTop * s;
            float barW = (bw - padX * 2.0F) * s;
            float barHScaled = barH * s;
            float barR = barHScaled * 0.5F;
            int trackRaw = theme.light ? 0x5294A3B8 : NanoUiRenderer.withAlpha(theme.hudBorder, 0x66);
            int trackCol = NanoUiRenderer.mulAlpha(trackRaw, alphaMul);
            NanoUiRenderer.drawRoundedRect(barX, barY, barW, barHScaled, barR, trackCol, 0, 0.0F);

            float frac = NanoUiRenderer.clamp01((float) posMs / (float) Math.max(1L, durationMs));
            if (frac > 0.004F) {
                float fillW = Math.max(barHScaled, barW * frac);
                int fillBot = NanoUiRenderer.lerpColor(accentCol, NanoUiRenderer.withAlpha(0x000000, (accentCol >>> 24) & 0xFF), 0.14F);
                NanoUiRenderer.drawRoundedGradient(barX, barY, fillW, barHScaled, barR, accentCol, fillBot, 0, 0.0F);
            }
        }

        // Paroles synchronisées : fin séparateur hairline + liseré accent gauche + ligne en cours
        if (hasLyricRow) {
            float lineX = x + padX * s;
            float lineW = (bw - padX * 2.0F) * s;
            float sepThick = Math.max(0.55F, 0.65F * s);
            int sepCol = NanoUiRenderer.mulAlpha(theme.hudBorder, alphaMul * (theme.light ? 0.70F : 0.52F));
            NanoUiRenderer.drawRoundedRect(lineX, y + hairlineY * s, lineW, sepThick, 0.0F, sepCol, 0, 0.0F);

            float lRowY = y + lyricTop * s;
            float stripeW = 1.8F * s;
            float stripeH = (lyricRowH - 1.5F) * s;
            NanoUiRenderer.drawRoundedRect(lineX, lRowY + 0.75F * s, stripeW, stripeH, stripeW * 0.5F, accentCol, 0, 0.0F);

            float lyricRelScale = compact ? 0.78F : 0.84F;
            float lyricScale = s * lyricRelScale;
            float lyricMaxUnscaled = Math.max(24.0F, bw - padX * 2.0F - 5.2F);
            String fitLyric = getCachedMusicLyricFit(mc, lyricLine, lyricMaxUnscaled, lyricRelScale);
            int lyricCol = "Instrumental".equals(lyricLine) ? subtextCol : textCol;
            queueText(fitLyric, x + (padX + 5.2F) * s, centeredTextY(lRowY, lyricRowH * s, lyricScale), lyricScale, lyricCol, shadow, false);
        }
    }

    private static int resolveMusicSourceColor(String source, int fallbackAccent) {
        if (source == null || source.isEmpty()) {
            return fallbackAccent;
        }
        if ("spotify".equals(source) || source.contains("spotify")) {
            return MUSIC_COLOR_SPOTIFY;
        }
        if ("apple_music".equals(source) || "apple".equals(source) || source.contains("apple") || source.contains("itunes")) {
            return MUSIC_COLOR_APPLE;
        }
        return fallbackAccent;
    }

    private static String getCachedMusicTitleFit(Minecraft mc, String raw, float maxUnscaledW, float relScale) {
        boolean smooth = useHudSmoothFont();
        int key = Math.round(maxUnscaledW * 2.0F) * 31 + Math.round(relScale * 100.0F);
        if (smooth == cachedMusicTitleSmooth && key == cachedMusicTitleMaxWKey
                && (raw == cachedMusicTitleRaw || (raw != null && raw.equals(cachedMusicTitleRaw)))) {
            return cachedMusicTitleFit;
        }
        cachedMusicTitleRaw = raw;
        cachedMusicTitleMaxWKey = key;
        cachedMusicTitleSmooth = smooth;
        cachedMusicTitleFit = truncateHudText(mc, raw, maxUnscaledW, relScale, true);
        return cachedMusicTitleFit;
    }

    private static String getCachedMusicArtistFit(Minecraft mc, String raw, float maxUnscaledW, float relScale) {
        boolean smooth = useHudSmoothFont();
        int key = Math.round(maxUnscaledW * 2.0F) * 31 + Math.round(relScale * 100.0F);
        if (smooth == cachedMusicArtistSmooth && key == cachedMusicArtistMaxWKey
                && (raw == cachedMusicArtistRaw || (raw != null && raw.equals(cachedMusicArtistRaw)))) {
            return cachedMusicArtistFit;
        }
        cachedMusicArtistRaw = raw;
        cachedMusicArtistMaxWKey = key;
        cachedMusicArtistSmooth = smooth;
        cachedMusicArtistFit = truncateHudText(mc, raw, maxUnscaledW, relScale, false);
        return cachedMusicArtistFit;
    }

    private static String getCachedMusicLyricFit(Minecraft mc, String raw, float maxUnscaledW, float relScale) {
        boolean smooth = useHudSmoothFont();
        int key = Math.round(maxUnscaledW * 2.0F) * 31 + Math.round(relScale * 100.0F);
        if (smooth == cachedMusicLyricSmooth && key == cachedMusicLyricMaxWKey
                && (raw == cachedMusicLyricRaw || (raw != null && raw.equals(cachedMusicLyricRaw)))) {
            return cachedMusicLyricFit;
        }
        cachedMusicLyricRaw = raw;
        cachedMusicLyricMaxWKey = key;
        cachedMusicLyricSmooth = smooth;
        cachedMusicLyricFit = truncateHudText(mc, raw, maxUnscaledW, relScale, false);
        return cachedMusicLyricFit;
    }

    private static String truncateHudText(Minecraft mc, String text, float maxUnscaledW, float relScale, boolean bold) {
        if (text == null || text.isEmpty() || maxUnscaledW <= 0.0F || relScale <= 0.0F) {
            return "";
        }
        if (useHudSmoothFont()) {
            float effectiveScale = activeWidgetScale * relScale;
            SmoothFontRenderer font = bold
                    ? selectBoldHudAtlas(effectiveScale, activeGuiScaleFactor)
                    : SmoothFontRenderer.selectHudAtlas(effectiveScale, activeGuiScaleFactor);
            float denom = relScale * font.getHudMetricScaleRelativeToSmall();
            float nativeMaxW = denom > 0.01F ? (maxUnscaledW / denom) : maxUnscaledW;
            return font.trimToWidthEllipsis(text, nativeMaxW);
        }
        FontRenderer fr = mc != null ? mc.fontRendererObj : null;
        if (fr == null) {
            return text;
        }
        float nativeMaxW = maxUnscaledW / relScale;
        if (fr.getStringWidth(text) <= nativeMaxW) {
            return text;
        }
        String ell = fr.getCharWidth('\u2026') > 0 ? "\u2026" : "...";
        int ellW = fr.getStringWidth(ell);
        int limit = Math.max(4, (int) Math.floor(nativeMaxW) - ellW);
        String cut = fr.trimStringToWidth(text, limit).trim();
        return cut + ell;
    }

    private static SmoothFontRenderer selectBoldHudAtlas(float effectiveScale, float guiScaleFactor) {
        float safeScale = (Float.isFinite(effectiveScale) && effectiveScale > 0.0F) ? effectiveScale : 1.0F;
        float safeGui = (Float.isFinite(guiScaleFactor) && guiScaleFactor > 0.0F) ? guiScaleFactor : 1.0F;
        if (safeScale * safeGui > 3.60F || safeScale > 1.80F) {
            return SmoothFontRenderer.subtitle();
        }
        return SmoothFontRenderer.body();
    }

    private static void drawStandardBadge(
            Minecraft mc, MashModule mod, float x, float y, float s,
            String text, int dotArgb, int textArgb, boolean shadow, boolean showDot, float alphaMul
    ) {
        float textW = measureText(mc, text);
        float leftPad = showDot ? 14.5F : 7.5F;
        float bw = Math.max(46.0F, leftPad + textW + 7.5F);
        float bh = 19.0F;
        mod.setBaseHudSize(bw, bh);
        x = clampHudX(x, bw * s);
        y = clampHudY(y, bh * s);
        syncPreviewPosIfNeeded(mod, x, y);

        drawHudCard(mod, x, y, bw, bh, s, alphaMul);
        if (showDot) {
            NanoUiRenderer.drawCircle(x + 7.5F * s, y + bh * 0.5F * s, 1.75F * s, dotArgb);
        }
        queueText(text, x + leftPad * s, centeredTextY(y, bh * s, s), s, textArgb, shadow, false);
    }

    private static void drawHudCard(MashModule mod, float x, float y, float bw, float bh, float s, float alphaMul) {
        drawHudPanel(mod, x, y, bw, bh, s, alphaMul);
    }

    private static void drawHudPanel(MashModule mod, float x, float y, float bw, float bh, float s, float alphaMul) {
        drawHudPanelAnimated(mod, UiThemePalette.current(), x, y, bw, bh, s, alphaMul, 0.0F, 0);
    }

    private static void drawHudPanelAnimated(
            MashModule mod, UiThemePalette theme, float x, float y, float bw, float bh, float s,
            float alphaMul, float pressAnim, int pressedArgb
    ) {
        if (mod == null) {
            return;
        }
        boolean showBg = resolveHudShowBg(mod);
        boolean pressedActive = pressAnim > 0.004F;
        if (!showBg && !pressedActive) {
            return;
        }

        float sw = bw * s;
        float sh = bh * s;
        float radius = resolveHudCornerRadius(mod);
        float sr = radius * s;
        float effectiveRadius = Math.min(sr, Math.min(sw, sh) * 0.5F);

        boolean border = resolveHudShowBorder(mod);
        float borderPx = border ? resolveHudBorderPhysPx(mod, s) : 0.0F;
        int borderCol = border ? resolveHudBorderColor(mod, theme, alphaMul) : 0;

        int baseAlpha = 0;
        int restTop = 0;
        int restBot = 0;
        if (showBg) {
            int bgCol = resolveHudBgBaseColor(mod, theme);
            float opacity = resolveHudBgOpacity(mod);
            if (isUsingGlobalStyle(mod) && PureFPSConfig.globalHudBgColor != 0) {
                int customA = (bgCol >>> 24) & 0xFF;
                if (customA == 0) {
                    customA = 255;
                }
                baseAlpha = NanoUiRenderer.clamp(Math.round(customA * (opacity / 100.0F) * alphaMul), 0, 255);
            } else {
                int themeAlpha = (bgCol >>> 24) & 0xFF;
                float opacityScale = NanoUiRenderer.clamp(opacity / 80.0F, 0.0F, 1.35F);
                baseAlpha = NanoUiRenderer.clamp(Math.round(themeAlpha * opacityScale * alphaMul), 0, 255);
            }
            if (baseAlpha >= 64) {
                int topRgb = theme.light
                        ? NanoUiRenderer.lerpColor(bgCol, 0xFFFFFFFF, 0.32F)
                        : NanoUiRenderer.lerpColor(bgCol, 0xFFFFFFFF, 0.04F);
                int botRgb = theme.light
                        ? NanoUiRenderer.lerpColor(bgCol, 0xFFDADAE4, 0.16F)
                        : NanoUiRenderer.lerpColor(bgCol, 0xFF000000, 0.03F);
                restTop = NanoUiRenderer.withAlpha(topRgb, baseAlpha);
                restBot = NanoUiRenderer.withAlpha(botRgb, baseAlpha);
            } else {
                restTop = NanoUiRenderer.withAlpha(bgCol, baseAlpha);
                restBot = restTop;
            }
        }

        int finalTop;
        int finalBot;
        int effAlpha;
        float ease = pressedActive ? (pressAnim * (2.0F - pressAnim)) : 0.0F;
        if (pressedActive) {
            int pressA = (pressedArgb >>> 24) & 0xFF;
            int pressTop = NanoUiRenderer.withAlpha(NanoUiRenderer.lerpColor(pressedArgb, 0xFFFFFFFF, 0.05F), pressA);
            int pressBot = NanoUiRenderer.withAlpha(NanoUiRenderer.lerpColor(pressedArgb, 0xFF000000, 0.04F), pressA);
            if (!showBg || baseAlpha == 0) {
                restTop = NanoUiRenderer.withAlpha(pressTop, 0);
                restBot = NanoUiRenderer.withAlpha(pressBot, 0);
            }
            finalTop = NanoUiRenderer.lerpColor(restTop, pressTop, ease);
            finalBot = NanoUiRenderer.lerpColor(restBot, pressBot, ease);
            effAlpha = Math.max((finalTop >>> 24) & 0xFF, (finalBot >>> 24) & 0xFF);
            if (border && borderPx > 0.0F) {
                borderCol = NanoUiRenderer.lerpColor(borderCol, NanoUiRenderer.withAlpha(pressedArgb, Math.min(255, ((borderCol >>> 24) & 0xFF) + 40)), ease * 0.40F);
            }
        } else {
            finalTop = restTop;
            finalBot = restBot;
            effAlpha = baseAlpha;
        }

        if (effAlpha == 0 && (!border || borderPx <= 0.0F)) {
            return;
        }

        // Ombre portée externe ultra-subtile, strictement bornée dans la marge HudCache (max(4, 3*s + 2))
        if (effAlpha >= 38) {
            float bgFactor = NanoUiRenderer.clamp01(effAlpha / 210.0F);
            float shadowAlphaMul = bgFactor * alphaMul * (theme.light ? 0.72F : 0.36F) * (1.0F - ease * 0.50F);
            int shadowCol = NanoUiRenderer.mulAlpha(theme.shadowColor, shadowAlphaMul);
            if (((shadowCol >>> 24) & 0xFF) > 0) {
                float shadowSpread = NanoUiRenderer.clamp(1.85F * s, 1.4F, 4.0F);
                float shadowOffY = NanoUiRenderer.clamp(0.75F * s, 0.5F, 1.6F);
                NanoUiRenderer.drawShadow(x, y, sw, sh, effectiveRadius, shadowSpread, shadowOffY, shadowCol);
            }
        }

        NanoUiRenderer.drawRoundedGradient(x, y, sw, sh, effectiveRadius, finalTop, finalBot, borderCol, borderPx);

        // Filet spéculaire interne supérieur (1px physique, uniquement si fond actif et opaque >= 25 %)
        if (effAlpha >= 64 && sw > 6.0F) {
            float sf = Math.max(1.0F, NanoUiRenderer.getScaleFactor());
            float borderInsetGui = (border && borderPx > 1.0F) ? ((borderPx - 1.0F) / sf) : 0.0F;
            if (sh > 6.0F + borderInsetGui * 2.0F) {
                float hiScale = alphaMul * NanoUiRenderer.clamp01((effAlpha - 40.0F) / 160.0F) * (1.0F - ease * 0.45F);
                int hiCol = NanoUiRenderer.mulAlpha(theme.hudInnerHighlight, hiScale);
                if (((hiCol >>> 24) & 0xFF) > 0) {
                    NanoUiRenderer.drawTopHighlight(x, y + borderInsetGui, sw, effectiveRadius, hiCol);
                }
            }
        }
    }

    private static void renderCustomCrosshair(Minecraft mc, ScaledResolution sr, long nowMs) {
        float cx = sr.getScaledWidth_double() > 0 ? (float) (sr.getScaledWidth_double() * 0.5D) : sr.getScaledWidth() * 0.5F;
        float cy = sr.getScaledHeight_double() > 0 ? (float) (sr.getScaledHeight_double() * 0.5D) : sr.getScaledHeight() * 0.5F;

        int col = MashFlags.crosshairColor;
        if (MashFlags.crosshairChroma) {
            float h = Math.floorMod(nowMs, 3200L) / 3200.0F;
            col = (col & 0xFF000000) | (Color.HSBtoRGB(h, 0.80F, 1.0F) & 0x00FFFFFF);
        }
        if (MashFlags.crosshairHighlightEntity && mc.objectMouseOver != null
                && mc.objectMouseOver.entityHit instanceof EntityLivingBase
                && !(mc.objectMouseOver.entityHit instanceof EntityArmorStand)) {
            col = MashFlags.crosshairTargetColor;
            if (MashFlags.crosshairTargetChroma) {
                float th = Math.floorMod(nowMs + 800L, 3200L) / 3200.0F;
                col = (col & 0xFF000000) | (Color.HSBtoRGB(th, 0.85F, 1.0F) & 0x00FFFFFF);
            }
        }

        float size = Math.max(0.5F, MashFlags.crosshairSize);
        float gap = Math.max(0.0F, MashFlags.crosshairGap);
        float thick = Math.max(0.5F, MashFlags.crosshairThickness);
        boolean outline = MashFlags.crosshairOutline;
        float sf = NanoUiRenderer.getScaleFactor();
        float outGui = outline ? Math.max(0.25F, MashFlags.crosshairOutlinePx) : 0.0F;
        int outCol = outline ? 0xDC050608 : 0;

        if (MashFlags.crosshairDynamicSpread && mc.thePlayer != null) {
            if (!mc.thePlayer.onGround) {
                gap += 2.2F;
            } else if (mc.thePlayer.isSprinting()) {
                gap += 1.0F;
            }
            if (mc.thePlayer.isUsingItem() && mc.thePlayer.getItemInUse() != null && mc.thePlayer.getItemInUse().getItem() instanceof ItemBow) {
                float pull = Math.min(1.0F, mc.thePlayer.getItemInUseDuration() / 20.0F);
                gap = Math.max(0.5F, gap + (1.0F - pull) * 3.5F - pull * 1.2F);
            }
        }

        int shape = MashFlags.crosshairShape;
        switch (shape) {
            case 0: // Croix
            case 1: { // Croix + Point
                float r = thick * 0.35F;
                float ht = thick * 0.5F;
                float dr = Math.max(1.0F, thick * 0.7F);
                if (outline) {
                    // Fond contour élargi de +2*outGui derrière les traits blancs (ne mange jamais le trait intérieur !)
                    float oLen = size + outGui * 2.0F;
                    float oThick = thick + outGui * 2.0F;
                    float oRad = r + outGui * 0.5F;
                    NanoUiRenderer.drawRoundedRect(cx - gap - size - outGui, cy - ht - outGui, oLen, oThick, oRad, outCol, 0, 0.0F);
                    NanoUiRenderer.drawRoundedRect(cx + gap - outGui, cy - ht - outGui, oLen, oThick, oRad, outCol, 0, 0.0F);
                    NanoUiRenderer.drawRoundedRect(cx - ht - outGui, cy - gap - size - outGui, oThick, oLen, oRad, outCol, 0, 0.0F);
                    NanoUiRenderer.drawRoundedRect(cx - ht - outGui, cy + gap - outGui, oThick, oLen, oRad, outCol, 0, 0.0F);
                    if (shape == 1) {
                        float odr = dr + outGui;
                        NanoUiRenderer.drawRoundedRect(cx - odr, cy - odr, odr * 2.0F, odr * 2.0F, odr, outCol, 0, 0.0F);
                    }
                }
                NanoUiRenderer.drawRoundedRect(cx - gap - size, cy - ht, size, thick, r, col, 0, 0.0F);
                NanoUiRenderer.drawRoundedRect(cx + gap, cy - ht, size, thick, r, col, 0, 0.0F);
                NanoUiRenderer.drawRoundedRect(cx - ht, cy - gap - size, thick, size, r, col, 0, 0.0F);
                NanoUiRenderer.drawRoundedRect(cx - ht, cy + gap, thick, size, r, col, 0, 0.0F);
                if (shape == 1) {
                    NanoUiRenderer.drawRoundedRect(cx - dr, cy - dr, dr * 2.0F, dr * 2.0F, dr, col, 0, 0.0F);
                }
                break;
            }
            case 2: { // Point seul
                float r = Math.max(1.2F, size * 0.45F);
                if (outline) {
                    float or = r + outGui;
                    NanoUiRenderer.drawRoundedRect(cx - or, cy - or, or * 2.0F, or * 2.0F, or, outCol, 0, 0.0F);
                }
                NanoUiRenderer.drawRoundedRect(cx - r, cy - r, r * 2.0F, r * 2.0F, r, col, 0, 0.0F);
                break;
            }
            case 3: { // Cercle
                float r = Math.max(2.0F, size + gap * 0.5F);
                if (outline) {
                    NanoUiRenderer.drawRing(cx, cy, r + outGui, (thick + outGui * 2.0F) * sf, outCol);
                }
                NanoUiRenderer.drawRing(cx, cy, r, thick * sf, col);
                break;
            }
            case 4: { // Chevron ^
                float gOff = gap * 0.35F;
                if (outline) {
                    float oThick = thick + outGui * 2.0F;
                    NanoUiRenderer.drawLine(cx - gOff, cy + gOff, cx - gOff - size, cy + gOff + size, oThick, outCol);
                    NanoUiRenderer.drawLine(cx + gOff, cy + gOff, cx + gOff + size, cy + gOff + size, oThick, outCol);
                }
                NanoUiRenderer.drawLine(cx - gOff, cy + gOff, cx - gOff - size, cy + gOff + size, thick, col);
                NanoUiRenderer.drawLine(cx + gOff, cy + gOff, cx + gOff + size, cy + gOff + size, thick, col);
                break;
            }
            case 5: // Carré
            default: {
                float half = Math.max(2.0F, gap + size * 0.5F);
                if (outline) {
                    float oHalf = half + outGui;
                    NanoUiRenderer.drawRoundedRect(cx - oHalf, cy - oHalf, oHalf * 2.0F, oHalf * 2.0F, 1.0F + outGui * 0.5F, 0x00000000, outCol, (thick + outGui * 2.0F) * sf);
                }
                NanoUiRenderer.drawRoundedRect(cx - half, cy - half, half * 2.0F, half * 2.0F, 1.0F, 0x00000000, col, thick * sf);
                break;
            }
        }
    }

    private static void renderBowChargeArc(EntityPlayer player, ScaledResolution sr) {
        if (!player.isUsingItem() || player.getItemInUse() == null || !(player.getItemInUse().getItem() instanceof ItemBow)) {
            return;
        }
        float f = (float) player.getItemInUseDuration() / 20.0F;
        f = (f * f + f * 2.0F) / 3.0F;
        if (f > 1.0F) f = 1.0F;
        if (f <= 0.05F) return;

        UiThemePalette theme = UiThemePalette.current();
        float cx = sr.getScaledWidth() * 0.5F;
        float cy = NanoUiRenderer.clamp(sr.getScaledHeight() * 0.5F + MashFlags.bowChargeRadius + 4.0F, 2.0F, Math.max(2.0F, sr.getScaledHeight() - 5.0F));
        float w = 26.0F;
        float h = 3.0F;
        int barCol = f >= 0.99F ? theme.success : (f >= 0.55F ? theme.warning : theme.danger);
        int trackBg = NanoUiRenderer.mulAlpha(theme.hudBg, 0.88F);
        NanoUiRenderer.drawRoundedRect(cx - w * 0.5F, cy, w, h, h * 0.5F, trackBg, theme.hudBorder, 1.0F);
        NanoUiRenderer.drawRoundedRect(cx - w * 0.5F, cy, Math.max(h, w * f), h, h * 0.5F, barCol, 0, 0.0F);
    }

    private static void renderCriticalHealthVignette(EntityPlayer player, ScaledResolution sr, long nowMs) {
        float hp = player.getHealth();
        if (hp > MashFlags.criticalHealthThreshold || hp <= 0.0F) {
            return;
        }
        float pulse = 0.55F + 0.45F * (float) Math.sin(nowMs * 0.008D);
        int alpha = Math.round(NanoUiRenderer.clamp((1.0F - hp / Math.max(1.0F, MashFlags.criticalHealthThreshold)) * 68.0F * pulse + 18.0F, 8.0F, 86.0F));
        int col = NanoUiRenderer.withAlpha(0xDC2626, alpha);
        float w = sr.getScaledWidth();
        float h = sr.getScaledHeight();
        NanoUiRenderer.drawRoundedGradient(0.0F, 0.0F, w, 18.0F, 0.0F, col, 0x00DC2626, 0, 0.0F);
        NanoUiRenderer.drawRoundedGradient(0.0F, h - 18.0F, w, 18.0F, 0.0F, 0x00DC2626, col, 0, 0.0F);
    }

    private static String formatBadgeTextCached(WidgetSettings ws, String prefix, String val, boolean suffixMode) {
        boolean showPrefix = wsBool(ws.showPrefix, true);
        boolean brackets = wsBool(ws.brackets, false);
        if (ws.cachedBadgeText != null
                && ws.lastBadgeShowPrefix == showPrefix
                && ws.lastBadgeBrackets == brackets
                && ws.lastBadgeSuffix == suffixMode
                && (ws.lastBadgePrefix == prefix || (ws.lastBadgePrefix != null && ws.lastBadgePrefix.equals(prefix)))
                && (ws.lastBadgeVal == val || (ws.lastBadgeVal != null && ws.lastBadgeVal.equals(val)))) {
            return ws.cachedBadgeText;
        }
        String formatted = formatBadgeTextDirect(prefix, val, suffixMode, showPrefix, brackets);
        ws.lastBadgePrefix = prefix;
        ws.lastBadgeVal = val;
        ws.lastBadgeShowPrefix = showPrefix;
        ws.lastBadgeBrackets = brackets;
        ws.lastBadgeSuffix = suffixMode;
        ws.cachedBadgeText = formatted;
        return formatted;
    }

    private static String formatBadgeTextDirect(
            String prefix, String val, boolean suffixMode, boolean showPrefix, boolean brackets
    ) {
        if (!showPrefix && !brackets) {
            return val;
        }
        BADGE_FMT_SB.setLength(0);
        if (brackets) {
            BADGE_FMT_SB.append('[');
        }
        if (!showPrefix) {
            BADGE_FMT_SB.append(val);
        } else if (suffixMode) {
            BADGE_FMT_SB.append(val).append(' ').append(prefix);
        } else {
            BADGE_FMT_SB.append(prefix).append(": ").append(val);
        }
        if (brackets) {
            BADGE_FMT_SB.append(']');
        }
        return BADGE_FMT_SB.toString();
    }

    private static float measureText(Minecraft mc, String text) {
        if (text == null || text.isEmpty()) {
            return 0.0F;
        }
        if (useHudSmoothFont()) {
            SmoothFontRenderer font = SmoothFontRenderer.selectHudAtlas(activeWidgetScale, activeGuiScaleFactor);
            return font.getStringWidth(text) * font.getHudMetricScaleRelativeToSmall();
        }
        return mc != null && mc.fontRendererObj != null ? mc.fontRendererObj.getStringWidth(text) : text.length() * 5.5F;
    }

    private static float measureTextWidth(Minecraft mc, String text, float textScale) {
        if (text == null || text.isEmpty() || !Float.isFinite(textScale) || textScale <= 0.0F) {
            return 0.0F;
        }
        if (useHudSmoothFont()) {
            SmoothFontRenderer font = SmoothFontRenderer.selectHudAtlas(textScale, activeGuiScaleFactor);
            return font.getStringWidth(text) * textScale * font.getHudMetricScaleRelativeToSmall();
        }
        float raw = (mc != null && mc.fontRendererObj != null) ? mc.fontRendererObj.getStringWidth(text) : text.length() * 5.5F;
        return raw * textScale;
    }

    /**
     * Retourne la coordonnée Y optiquement centrée pour {@code textScale} dans la boîte {@code [boxY, boxY + boxH]}
     * en utilisant {@link SmoothFontRenderer#getCenteredY(float, float)} (0 allocation, cohérent de 0.50x à 2.00x).
     */
    private static float centeredTextY(float boxY, float boxH, float textScale) {
        if (useHudSmoothFont()) {
            SmoothFontRenderer font = SmoothFontRenderer.selectHudAtlas(textScale, activeGuiScaleFactor);
            float drawScale = textScale * font.getHudMetricScaleRelativeToSmall();
            float capOffset = -font.getCenteredY(0.0F, 0.0F);
            return boxY + boxH * 0.5F - capOffset * drawScale;
        }
        return boxY + boxH * 0.5F - 4.0F * textScale;
    }

    private static float centeredTextYBold(float boxY, float boxH, float textScale) {
        if (useHudSmoothFont()) {
            SmoothFontRenderer font = selectBoldHudAtlas(textScale, activeGuiScaleFactor);
            float drawScale = textScale * font.getHudMetricScaleRelativeToSmall();
            float capOffset = -font.getCenteredY(0.0F, 0.0F);
            return boxY + boxH * 0.5F - capOffset * drawScale;
        }
        return boxY + boxH * 0.5F - 4.0F * textScale;
    }

    private static void queueText(String text, float x, float y, float scale, int argb, boolean shadow, boolean centered) {
        queueTextInternal(text, x, y, scale, argb, shadow, centered, false);
    }

    private static void queueTextBold(String text, float x, float y, float scale, int argb, boolean shadow, boolean centered) {
        queueTextInternal(text, x, y, scale, argb, shadow, centered, true);
    }

    private static void queueTextInternal(String text, float x, float y, float scale, int argb, boolean shadow, boolean centered, boolean bold) {
        if (text == null || text.isEmpty() || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(scale) || scale <= 0.0F) {
            return;
        }
        QueuedText qt;
        if (textQueueUsed < TEXT_QUEUE.size()) {
            qt = TEXT_QUEUE.get(textQueueUsed);
        } else {
            qt = new QueuedText();
            TEXT_QUEUE.add(qt);
        }
        qt.text = text;
        qt.x = x;
        qt.y = y;
        qt.scale = scale;
        qt.argb = argb;
        qt.shadow = shadow;
        qt.centered = centered;
        qt.bold = bold;
        textQueueUsed++;
    }

    private static void queueItem(ItemStack stack, float x, float y, float scale, boolean overlay) {
        if (stack == null || !Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(scale) || scale <= 0.0F) {
            return;
        }
        QueuedItem qi;
        if (itemQueueUsed < ITEM_QUEUE.size()) {
            qi = ITEM_QUEUE.get(itemQueueUsed);
        } else {
            qi = new QueuedItem();
            ITEM_QUEUE.add(qi);
        }
        qi.stack = stack;
        qi.x = x;
        qi.y = y;
        qi.scale = scale;
        qi.overlay = overlay;
        itemQueueUsed++;
    }

    private static ItemStack getSampleSword() {
        if (sampleSword == null) {
            sampleSword = new ItemStack(Items.diamond_sword);
        }
        return sampleSword;
    }

    private static ItemStack[] getSampleArmor() {
        if (sampleArmor == null) {
            sampleArmor = new ItemStack[]{
                    new ItemStack(Items.diamond_boots),
                    new ItemStack(Items.diamond_leggings),
                    new ItemStack(Items.diamond_chestplate),
                    new ItemStack(Items.diamond_helmet)
            };
        }
        return sampleArmor;
    }

    private static String cachedKeyLabel(int slot, int keyCode, String fallback) {
        if (KEYSTROKE_CACHED_CODES[slot] == keyCode && KEYSTROKE_CACHED_LABELS[slot] != null) {
            return KEYSTROKE_CACHED_LABELS[slot];
        }
        String resolved = fallback;
        try {
            String raw = GameSettings.getKeyDisplayString(keyCode);
            if (raw != null && !raw.isEmpty()) {
                String up = raw.trim().toUpperCase(Locale.ROOT);
                if (up.length() <= 3) {
                    resolved = up;
                } else if ("LEFT".equals(up)) {
                    resolved = "L";
                } else if ("RIGHT".equals(up)) {
                    resolved = "R";
                } else if ("UP".equals(up)) {
                    resolved = "U";
                } else if ("DOWN".equals(up)) {
                    resolved = "D";
                } else if ("SPACE".equals(up)) {
                    resolved = "SPC";
                } else if (up.startsWith("BUTTON ")) {
                    resolved = "M" + up.substring(7).trim();
                } else if (up.startsWith("MOUSE ")) {
                    resolved = "M" + up.substring(6).trim();
                } else if (up.contains("SHIFT")) {
                    resolved = "SHF";
                } else if (up.contains("CONTROL") || up.contains("CTRL")) {
                    resolved = "CTL";
                } else {
                    resolved = up.substring(0, 3);
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
        KEYSTROKE_CACHED_CODES[slot] = keyCode;
        KEYSTROKE_CACHED_LABELS[slot] = resolved;
        return resolved;
    }

    private static String formatDurationSec(long sec) {
        if (sec == cachedSessionSec) {
            return cachedSessionText;
        }
        long h = sec / 3600L;
        long m = (sec % 3600L) / 60L;
        long s = sec % 60L;
        HUD_FMT_SB.setLength(0);
        if (h > 0L) {
            HUD_FMT_SB.append(h).append(':');
        }
        appendTwoDigits(HUD_FMT_SB, m);
        HUD_FMT_SB.append(':');
        appendTwoDigits(HUD_FMT_SB, s);
        cachedSessionSec = sec;
        cachedSessionText = HUD_FMT_SB.toString();
        return cachedSessionText;
    }

    private static void appendTwoDigits(StringBuilder sb, long v) {
        if (v < 10L) {
            sb.append('0');
        }
        sb.append(v);
    }

    private static void appendFixed1(StringBuilder sb, double val) {
        if (!Double.isFinite(val)) {
            sb.append("0.0");
            return;
        }
        long tenths = Math.round(val * 10.0D);
        if (tenths < 0L) {
            sb.append('-');
            tenths = -tenths;
        }
        sb.append(tenths / 10L).append('.').append(tenths % 10L);
    }

    private static void appendFixed2(StringBuilder sb, double val) {
        if (!Double.isFinite(val)) {
            sb.append("0.00");
            return;
        }
        long hundredths = Math.round(val * 100.0D);
        if (hundredths < 0L) {
            sb.append('-');
            hundredths = -hundredths;
        }
        sb.append(hundredths / 100L).append('.');
        long frac = hundredths % 100L;
        if (frac < 10L) {
            sb.append('0');
        }
        sb.append(frac);
    }

    private static String formatFixed1(double val, String prefix, String suffix) {
        HUD_FMT_SB.setLength(0);
        if (prefix != null) {
            HUD_FMT_SB.append(prefix);
        }
        appendFixed1(HUD_FMT_SB, val);
        if (suffix != null) {
            HUD_FMT_SB.append(suffix);
        }
        return HUD_FMT_SB.toString();
    }

    private static void appendCoord(StringBuilder sb, double val, int decimals) {
        if (decimals <= 0) {
            sb.append(MathHelper.floor_double(val));
        } else if (decimals == 1) {
            appendFixed1(sb, val);
        } else {
            appendFixed2(sb, val);
        }
    }

    private static String stripFormatting(String s) {
        if (s == null || s.isEmpty()) {
            return "";
        }
        int idx = s.indexOf('\u00a7');
        if (idx < 0) {
            return s;
        }
        int len = s.length();
        STRIP_SB.setLength(0);
        STRIP_SB.append(s, 0, idx);
        for (int i = idx; i < len; i++) {
            char c = s.charAt(i);
            if (c == '\u00a7' && i + 1 < len) {
                i++;
                continue;
            }
            STRIP_SB.append(c);
        }
        return STRIP_SB.toString();
    }

    private static int resolvePing(Minecraft mc) {
        if (mc == null || mc.isSingleplayer() || mc.thePlayer == null || mc.getNetHandler() == null) {
            return -1;
        }
        NetworkPlayerInfo info = mc.getNetHandler().getPlayerInfo(mc.thePlayer.getUniqueID());
        int rawPing = info != null ? info.getResponseTime() : 0;
        return RealPingEstimator.resolveEffectivePing(mc, rawPing);
    }
}
