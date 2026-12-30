package dev.purefps.module;

import org.lwjgl.input.Keyboard;

/**
 * Champs primitifs statiques mis en cache par MashModules.syncRuntimeFlags() :
 * garantit un accès O(1) zéro-allocation dans tous les Mixins de rendu et boucles de ticks !
 */
public final class MashFlags {

    // Curseur personnalisé (pvp_crosshair)
    public static boolean customCrosshair = false;
    public static int crosshairShape = 0; // 0=Croix, 1=Croix+Point, 2=Point, 3=Cercle, 4=Chevron, 5=Carré
    public static float crosshairSize = 4.5F;
    public static float crosshairGap = 2.5F;
    public static float crosshairThickness = 1.2F;
    public static boolean crosshairOutline = true;
    public static float crosshairOutlinePx = 1.0F;
    public static int crosshairColor = 0xFFFFFFFF;
    public static boolean crosshairChroma = false;
    public static boolean crosshairHighlightEntity = true;
    public static int crosshairTargetColor = 0xFFF87171;
    public static volatile boolean crosshairTargetChroma = false;
    public static volatile boolean crosshairF3Axes = true;
    public static boolean crosshairDynamicSpread = false;
    public static boolean crosshairShowInThirdPerson = false;

    // Champ de vision PvP (pvp_fov)
    public static boolean pvpFovEnabled = false;
    public static boolean pvpFovOverrideBase = false;
    public static float pvpFovBase = 90.0F;
    public static boolean pvpFovDynamic = true;
    public static float pvpFovSpeed1Mult = 1.10F;
    public static float pvpFovSpeed2Mult = 1.20F;
    public static float pvpFovSprintBoost = 0.08F;
    public static float pvpFovBowZoom = 0.85F;
    public static float pvpFovFlyMult = 1.05F;
    public static boolean pvpFovIgnoreSlowness = true;

    // Zoom optique (pvp_zoom)
    public static boolean zoomEnabled = true;
    public static int zoomKeyCode = Keyboard.KEY_C;
    public static float zoomInitialDivisor = 4.0F;
    public static boolean zoomScrollEnabled = true;
    public static float zoomScrollStep = 1.18F;
    public static float zoomMaxDivisor = 18.0F;
    public static boolean zoomSmoothTransition = true;
    public static float zoomTransitionSpeed = 18.0F;
    public static boolean zoomSmoothCamera = false;
    public static float zoomSensitivityPct = 65.0F;

    // Toggle Sprint & Sneak (pvp_toggle_sprint)
    public static boolean toggleSprintEnabled = true;
    public static boolean toggleSneakEnabled = false;
    public static volatile boolean toggleSprintFlyKeep = true;
    public static boolean sneakerActive = false;

    // Feu Bas, HurtCam & Viewmodel (pvp_low_fire, pvp_no_hurtcam, pvp_viewmodel)
    public static boolean lowFireEnabled = true;
    public static float lowFireOffset = -0.26F;
    public static volatile boolean lowFireHideCreative = true;
    public static boolean hurtCamCustom = false;
    public static float hurtCamIntensity = 0.0F; // 0.0 = désactivé, 1.0 = Vanilla
    public static boolean viewmodelEnabled = false;
    public static float viewmodelX = 0.0F;
    public static float viewmodelY = 0.0F;
    public static float viewmodelZ = 0.0F;
    public static float viewmodelScale = 1.0F;

    // Hit Color & Hitboxes & PvP Gameplay
    public static boolean hitColorEnabled = false;
    public static int hitColorArgb = 0x55FF2B2B;
    public static boolean hitColorChroma = false;
    public static volatile boolean hitColorTintArmor = true;
    public static boolean bowChargeIndicator = false;
    public static boolean criticalHealthVignette = false;
    public static float criticalHealthThreshold = 6.0F;
    public static volatile boolean oldAnimationsEnabled = true;
    public static volatile boolean hitboxEnabled = false;
    public static volatile int hitboxColorArgb = 0xFFFFFFFF;
    public static volatile boolean hitboxEyeLine = true;
    public static volatile boolean particlesMultEnabled = false;
    public static volatile int particlesMultFactor = 2;
    public static volatile boolean minimalBobbingEnabled = false;
    public static volatile float minimalBobbingScale = 0.35F;
    public static volatile boolean cleanWaterOverlayEnabled = false;
    public static volatile boolean sprintParticlesDisabled = false;
    public static volatile boolean bowFovEnabled = true;

    // Freelook 360° & Snaplook (caméra locale uniquement, 0 paquet serveur modifié !)
    public static boolean freelookEnabled = true;
    public static int freelookKeyCode = Keyboard.KEY_LMENU;
    public static volatile boolean freelookToggleMode = false; // false = Hold, true = Toggle
    public static boolean freelookInvertY = false;
    public static boolean freelookActive = false;
    public static float freelookYaw = 0.0F;
    public static float freelookPitch = 0.0F;
    public static volatile float prevFreelookYaw = 0.0F;
    public static volatile float prevFreelookPitch = 0.0F;
    public static volatile int freelookSavedThirdPerson = -1;

    public static boolean snaplookEnabled = false;
    public static int snaplookKeyCode = Keyboard.KEY_V;
    public static boolean snaplookActive = false;

    // Synchronisation instantanée des touches et de la souris en sortie de menu (0 délai clavier)
    public static boolean autoSprintResume = true;
    public static boolean cursorLockFix = true;

    // Visuel (Fullbright, Time/Weather, Scoreboard, Tab Ping, Chat, TNT Timer, Block Overlay)
    public static boolean fullbrightEnabled = true;
    public static float fullbrightStrength = 100.0F;
    public static boolean timeChangerEnabled = false;
    public static long customWorldTime = 6000L;
    public static boolean weatherChangerEnabled = false;
    public static int weatherMode = 0; // 0=Clair, 1=Pluie, 2=Orage
    public static boolean tabPingNumbers = true;
    public static volatile boolean tabShowHeader = true;
    public static volatile boolean tabShowFooter = true;
    public static boolean scoreboardHideNumbers = false;
    public static int scoreboardOffsetY = 0;
    public static boolean scoreboardHidden = false;
    public static boolean chatTransparent = false;
    public static boolean chatTimestamps = false;
    public static volatile boolean chatTextShadow = true;
    public static volatile boolean compactJoinKeepFriends = true;
    public static volatile boolean hypGgFilterEnabled = false;
    public static volatile boolean hypGuildMotdCleanEnabled = false;
    public static boolean nickHiderEnabled = false;
    public static volatile String nickReplacement = "MashPlayer";
    public static volatile boolean muteUnfocusedAudio = false;
    public static boolean uhcGoldScale = false;
    public static float uhcGoldScaleFactor = 1.35F;

    // Modules Visuels supplémentaires (Block Overlay, Bossbar, Fog, Sky, Clouds, Rain, Fireworks, Inv, Titles, Smooth HUD Font)
    public static volatile boolean blockOverlayEnabled = false;
    public static volatile int blockOverlayColorArgb = 0xCCFFFFFF;
    public static volatile float blockOverlayLineWidth = 2.0F;
    public static volatile boolean blockOverlayFill = false;
    public static volatile boolean bossbarEnabled = true;
    public static volatile float bossbarScale = 1.0F;
    public static volatile boolean fogCustomizerEnabled = false;
    public static volatile boolean fogDisable = false;
    public static volatile float fogStartScale = 1.0F;
    public static volatile boolean skyColorEnabled = false;
    public static volatile int skyColorArgb = 0xFF6BA6FF;
    public static volatile boolean cloudHeightEnabled = false;
    public static volatile float cloudHeightValue = 160.0F;
    public static volatile boolean rainSplashDisabled = false;
    public static volatile boolean fireworksReduced = false;
    public static volatile boolean invShiftFixEnabled = true;
    public static volatile boolean titlesScaleEnabled = false;
    public static volatile float titlesScaleFactor = 0.85F;
    public static volatile boolean hudSmoothFont = true;

    // TNT Timer 3D (vis_tnt_timer)
    public static boolean tntTimerEnabled = true;
    public static boolean tntTimerDynamicColor = true;
    public static int tntTimerFuseMode = 0; // 0=Auto (BedWars 2.6s / Vanilla 4.0s), 1=Vanilla 4.0s, 2=BedWars 2.6s

    // Pointeur personnalisé optionnel de menu (vis_custom_pointer — désactivé par défaut pour garder le curseur Windows natif)
    public static boolean menuCursorEnabled = false;
    public static int menuCursorStyle = 0; // 0=Flèche Système, 1=Flèche Mash, 2=Diamant, 3=Croix
    public static float menuCursorScale = 1.0F;
    public static int menuCursorColor = 0xFFFFFFFF;
    public static boolean menuCursorChroma = false;
    public static int menuCursorOutlineColor = 0xFF0A0D14;
    public static boolean menuCursorShadow = true;
    public static boolean menuCursorClickPulse = false;

    // Seuils dynamiques reliés aux modules Visuel / Hypixel / Performance
    public static boolean capeCullEnabled = true;
    public static double capeMaxDistSq = 2304.0D;
    public static boolean armorGlintLimitEnabled = true;
    public static double armorGlintMaxDistSq = 400.0D;
    public static boolean signTextLimitEnabled = true;
    public static double signTextMaxDistSq = 576.0D;
    public static boolean itemSpinCustom = true;
    public static float itemSpinSpeed = 1.0F;
    public static int tabPingGoodMs = 55;
    public static int tabPingRedMs = 150;
    public static double playerDetailDistSq = 1024.0D;
    public static boolean nametagShowOwnInF5 = true;
    public static volatile boolean nametagTextShadow = false;
    public static volatile boolean hideLobbyNpcTagsEnabled = true;
    public static volatile float hideLobbyNpcTagsMaxDistSq = 144.0F;
    public static boolean hypChatTabs = true;
    public static boolean hypChatTabsAutoPrefix = true;
    public static boolean hypChatTabsFilter = true;

    // World / Engine flags
    public static volatile boolean asyncScreenshotsEnabled = true;
    public static volatile boolean chunkBordersEnabled = false;
    public static volatile boolean memoryCleanerEnabled = false;
    public static volatile int memoryCleanerThresholdPct = 82;
    public static volatile boolean shopGlintOptEnabled = true;
    public static volatile boolean fboLinearScale = true;

    // Audio & HUD hot-path flags (élimine MashModules.isOn/num par son / par tick / par frame)
    public static volatile boolean soundLimiterEnabled = true;
    public static volatile int soundLimiterMaxSame = 6;
    public static volatile boolean footstepVolEnabled = true;
    public static volatile float footstepVolScale = 1.0F;
    public static volatile boolean portalSoundMuteEnabled = false;
    public static volatile float portalSoundVolScale = 0.15F;
    public static volatile boolean witherDragonMuteEnabled = true;
    public static volatile float witherDragonVolScale = 0.35F;
    public static volatile boolean mysteryDustMuteEnabled = false;
    public static volatile float mysteryDustVolScale = 0.25F;
    public static volatile boolean hitConfirmSoundEnabled = false;
    public static volatile float hitConfirmPitch = 1.0F;
    public static volatile float muteUnfocusedBgVol = 0.0F;
    public static float bowChargeRadius = 10.0F;
    public static float hudComboResetMs = 4000.0F;
    public static boolean hudMouseStrokerEnabled = false;
    public static volatile boolean hudMusic = false;

    private MashFlags() {
    }

    public static void resetTransientCameraState() {
        freelookActive = false;
        freelookYaw = 0.0F;
        freelookPitch = 0.0F;
        prevFreelookYaw = 0.0F;
        prevFreelookPitch = 0.0F;
        freelookSavedThirdPerson = -1;
        snaplookActive = false;
        sneakerActive = false;
    }
}
