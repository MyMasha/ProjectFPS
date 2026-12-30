package dev.purefps.client.ui;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.HudCache;

/**
 * Palettes de thèmes unifiées style Opti Client pour MashClient (menu principal,
 * Mod Menu RSHIFT, éditeur HUD et shader Trou Noir).
 * Synchronisées via {@link PureFPSConfig#uiTheme} avec le Launcher Bureau Rust.
 */
public final class UiThemePalette {

    public static final String THEME_CARBON = "carbon";
    public static final String THEME_OBSIDIAN_GOLD = "obsidian_gold";
    public static final String THEME_NORD_SLATE = "nord_slate";
    public static final String THEME_CRIMSON_NOIR = "crimson_noir";
    public static final String THEME_EMERALD_MATTE = "emerald_matte";
    public static final String THEME_ARCTIC_LIGHT = "arctic_light";

    public static final UiThemePalette CARBON = new UiThemePalette(
            THEME_CARBON, "Carbon", false,
            0xEA09090B, // canvasBg
            0x10FFFFFF, // gridLine
            0xF2111114, // shellBg
            0xFF2C2C34, // shellBorder
            0xE616161B, // cardBg
            0xF01E1E25, // cardBgHover
            0xF2202027, // cardBgActive
            0xFF2C2C34, // cardBorder
            0xFF464652, // cardBorderHover
            0x75FFFFFF, // cardBorderActive
            0xFF18181E, // pillBg
            0xFFFFFFFF, // pillBgActive
            0xFF0D0D10, // inputBg
            0xFF2C2C34, // inputBorder
            0xFFD4D4D8, // inputBorderFocus
            0xFFFAFAFA, // textPrimary
            0xFFA8A8B3, // textSecondary
            0xFF898996, // textMuted (5.22 / 4.69 WCAG AA)
            0xFF09090B, // textOnAccent (19.90 WCAG AAA)
            0xFFFFFFFF, // accent
            0xFFFFFFFF, // accentFg
            0x22FFFFFF, // accentSoft
            0xFF2C2C34, // toggleTrackOff
            0xFFFFFFFF, // toggleTrackOn
            0xFFA8A8B3, // toggleKnobOff
            0xFF09090B, // toggleKnobOn
            0xCC0C0C0F, // hudBg
            0x2EFFFFFF, // hudBorder
            0xFFF4F4F5, // hudText
            0xFFA8A8B3, // hudSubtext
            0xE6FFFFFF, // hudKeyActiveBg
            0xFF09090B, // hudKeyActiveText
            0xFFF87171, // danger (6.52 / 5.85 WCAG AA)
            0x2EF87171, // dangerBg
            0xFF22C55E, // success
            0xFFF59E0B, // warning
            0xF719191F, // surfaceElevated
            0x16FFFFFF, // innerHighlight
            0x18FFFFFF, // hudInnerHighlight
            0xD9FFFFFF, // focusRing
            0x18FFFFFF, // scrollbarTrack
            0x52FFFFFF, // scrollbarThumb
            0x9409090B, // scrimBackdrop
            0xBA000000, // shadowColor
            0.94F, 0.95F, 0.98F
    );

    public static final UiThemePalette OBSIDIAN_GOLD = new UiThemePalette(
            THEME_OBSIDIAN_GOLD, "Obsidian Gold", false,
            0xEA08090D, // canvasBg
            0x10E8C15A, // gridLine
            0xF20E1118, // shellBg
            0xFF2A3040, // shellBorder
            0xE6141823, // cardBg
            0xF01B202E, // cardBgHover
            0xF21F1D1A, // cardBgActive
            0xFF2A3040, // cardBorder
            0xFF444C63, // cardBorderHover
            0x8AE8C15A, // cardBorderActive
            0xFF151924, // pillBg
            0xFFE8C15A, // pillBgActive
            0xFF0A0C12, // inputBg
            0xFF2A3040, // inputBorder
            0xFFE8C15A, // inputBorderFocus
            0xFFF7F4EC, // textPrimary
            0xFFABB3C8, // textSecondary
            0xFF8B94AA, // textMuted (5.84 / 5.54 WCAG AA)
            0xFF0B0D12, // textOnAccent (11.30 WCAG AAA)
            0xFFE8C15A, // accent
            0xFFE8C15A, // accentFg
            0x29E8C15A, // accentSoft
            0xFF2A3040, // toggleTrackOff
            0xFFE8C15A, // toggleTrackOn
            0xFFABB3C8, // toggleKnobOff
            0xFF0B0D12, // toggleKnobOn
            0xCC0A0C13, // hudBg
            0x36E8C15A, // hudBorder
            0xFFF7F4EC, // hudText
            0xFFABB3C8, // hudSubtext
            0xE6E8C15A, // hudKeyActiveBg
            0xFF0B0D12, // hudKeyActiveText
            0xFFF87171, // danger
            0x2EF87171, // dangerBg
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0xF7161B26, // surfaceElevated
            0x16FFF6DF, // innerHighlight
            0x1AE8C15A, // hudInnerHighlight
            0xD9E8C15A, // focusRing
            0x18E8C15A, // scrollbarTrack
            0x58E8C15A, // scrollbarThumb
            0x9408090D, // scrimBackdrop
            0xBA000000, // shadowColor
            1.00F, 0.82F, 0.45F
    );

    public static final UiThemePalette NORD_SLATE = new UiThemePalette(
            THEME_NORD_SLATE, "Nord Slate", false,
            0xEA0C1119, // canvasBg
            0x107DD3FC, // gridLine
            0xF2121924, // shellBg
            0xFF2B3C52, // shellBorder
            0xE6172130, // cardBg
            0xF01E2B3E, // cardBgHover
            0xF21D2C40, // cardBgActive
            0xFF2B3C52, // cardBorder
            0xFF425B7A, // cardBorderHover
            0x8A7DD3FC, // cardBorderActive
            0xFF172231, // pillBg
            0xFF7DD3FC, // pillBgActive
            0xFF0E141E, // inputBg
            0xFF2B3C52, // inputBorder
            0xFF7DD3FC, // inputBorderFocus
            0xFFF1F5F9, // textPrimary
            0xFFA3B3C9, // textSecondary
            0xFF889BB3, // textMuted (5.70 / 4.97 WCAG AA)
            0xFF0B111A, // textOnAccent (11.35 WCAG AAA)
            0xFF7DD3FC, // accent
            0xFF7DD3FC, // accentFg
            0x297DD3FC, // accentSoft
            0xFF2B3C52, // toggleTrackOff
            0xFF7DD3FC, // toggleTrackOn
            0xFFA3B3C9, // toggleKnobOff
            0xFF0B111A, // toggleKnobOn
            0xCC0D141F, // hudBg
            0x367DD3FC, // hudBorder
            0xFFF1F5F9, // hudText
            0xFFA3B3C9, // hudSubtext
            0xE67DD3FC, // hudKeyActiveBg
            0xFF0B111A, // hudKeyActiveText
            0xFFF87171, // danger
            0x2EF87171, // dangerBg
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0xF71A2535, // surfaceElevated
            0x16E0F2FE, // innerHighlight
            0x1A7DD3FC, // hudInnerHighlight
            0xD97DD3FC, // focusRing
            0x187DD3FC, // scrollbarTrack
            0x587DD3FC, // scrollbarThumb
            0x940C1119, // scrimBackdrop
            0xBA000000, // shadowColor
            0.55F, 0.84F, 1.00F
    );

    public static final UiThemePalette CRIMSON_NOIR = new UiThemePalette(
            THEME_CRIMSON_NOIR, "Crimson Noir", false,
            0xEA0B090A, // canvasBg
            0x10FB7185, // gridLine
            0xF2140F12, // shellBg
            0xFF38262E, // shellBorder
            0xE61B1418, // cardBg
            0xF0251B20, // cardBgHover
            0xF2291820, // cardBgActive
            0xFF38262E, // cardBorder
            0xFF573845, // cardBorderHover
            0x99FB7185, // cardBorderActive
            0xFF1D1519, // pillBg
            0xFFE11D48, // pillBgActive
            0xFF100B0E, // inputBg
            0xFF38262E, // inputBorder
            0xFFFB7185, // inputBorderFocus
            0xFFFAF5F6, // textPrimary
            0xFFC2AEB5, // textSecondary
            0xFF9E8890, // textMuted (5.50 / 5.12 WCAG AA)
            0xFFFFFFFF, // textOnAccent (4.70 on #E11D48 WCAG AA)
            0xFFE11D48, // accent
            0xFFFB7185, // accentFg (6.73 / 6.26 on dark surfaces WCAG AA)
            0x2BE11D48, // accentSoft
            0xFF38262E, // toggleTrackOff
            0xFFE11D48, // toggleTrackOn
            0xFFC2AEB5, // toggleKnobOff
            0xFFFFFFFF, // toggleKnobOn
            0xCC110C0F, // hudBg
            0x3DFB7185, // hudBorder
            0xFFFAF5F6, // hudText
            0xFFC2AEB5, // hudSubtext
            0xE6E11D48, // hudKeyActiveBg
            0xFFFFFFFF, // hudKeyActiveText
            0xFFFB7185, // danger
            0x2EFB7185, // dangerBg
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0xF720171C, // surfaceElevated
            0x16FFE4E6, // innerHighlight
            0x1AFB7185, // hudInnerHighlight
            0xD9FB7185, // focusRing
            0x18FB7185, // scrollbarTrack
            0x5CFB7185, // scrollbarThumb
            0x940B090A, // scrimBackdrop
            0xBA000000, // shadowColor
            0.98F, 0.34F, 0.45F
    );

    public static final UiThemePalette EMERALD_MATTE = new UiThemePalette(
            THEME_EMERALD_MATTE, "Emerald Matte", false,
            0xEA080C0A, // canvasBg
            0x1034D399, // gridLine
            0xF20E1714, // shellBg
            0xFF253D33, // shellBorder
            0xE613201B, // cardBg
            0xF01A2C25, // cardBgHover
            0xF2172C24, // cardBgActive
            0xFF253D33, // cardBorder
            0xFF3A5F50, // cardBorderHover
            0x8A34D399, // cardBorderActive
            0xFF15221D, // pillBg
            0xFF34D399, // pillBgActive
            0xFF0A120F, // inputBg
            0xFF253D33, // inputBorder
            0xFF34D399, // inputBorderFocus
            0xFFF2FBF7, // textPrimary
            0xFFA3C2B6, // textSecondary
            0xFF84A498, // textMuted (6.20 / 5.45 WCAG AA)
            0xFF06120E, // textOnAccent (9.93 WCAG AAA)
            0xFF34D399, // accent
            0xFF34D399, // accentFg
            0x2934D399, // accentSoft
            0xFF253D33, // toggleTrackOff
            0xFF34D399, // toggleTrackOn
            0xFFA3C2B6, // toggleKnobOff
            0xFF06120E, // toggleKnobOn
            0xCC0A120F, // hudBg
            0x3634D399, // hudBorder
            0xFFF2FBF7, // hudText
            0xFFA3C2B6, // hudSubtext
            0xE634D399, // hudKeyActiveBg
            0xFF06120E, // hudKeyActiveText
            0xFFF87171, // danger
            0x2EF87171, // dangerBg
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0xF716251F, // surfaceElevated
            0x16D1FAE5, // innerHighlight
            0x1A34D399, // hudInnerHighlight
            0xD934D399, // focusRing
            0x1834D399, // scrollbarTrack
            0x5834D399, // scrollbarThumb
            0x94080C0A, // scrimBackdrop
            0xBA000000, // shadowColor
            0.36F, 0.90F, 0.68F
    );

    public static final UiThemePalette ARCTIC_LIGHT = new UiThemePalette(
            THEME_ARCTIC_LIGHT, "Daylight", true,
            0xF5E8EDF5, // canvasBg — Albâtre-ardoise doux (#E8EDF5)
            0x140F172A, // gridLine — Micro-grille ardoise subtile
            0xFAFFFFFF, // shellBg — Porcelaine nette (#FFFFFF)
            0xFFCBD5E1, // shellBorder — Bordure hairline #CBD5E1
            0xFCF8FAFC, // cardBg — Sous-carte porcelaine #F8FAFC
            0xFFF1F5F9, // cardBgHover — Survol brume claire #F1F5F9
            0xFFEFF6FF, // cardBgActive — Carte active teintée saphir doux
            0xFFD4DCE8, // cardBorder — Hairline carte #D4DCE8
            0xFF94A3B8, // cardBorderHover — Hairline survol ardoise #94A3B8
            0x662563EB, // cardBorderActive — Contour actif Bleu Saphir Royal
            0xFFEEF2F8, // pillBg — Surface en creux brume #EEF2F8
            0xFF2563EB, // pillBgActive — Pilule active Saphir Royal #2563EB
            0xFFEEF2F8, // inputBg — Input en creux brume #EEF2F8
            0xFFC7D2E2, // inputBorder — Bordure input #C7D2E2
            0xFF2563EB, // inputBorderFocus — Focus input Saphir Royal #2563EB
            0xFF0F172A, // textPrimary — Encre ardoise #0F172A (17.2:1 WCAG AAA)
            0xFF334155, // textSecondary — Ardoise #334155 (10.1:1 WCAG AAA)
            0xFF475569, // textMuted — Ardoise feutrée #475569 (6.6+:1 WCAG AA)
            0xFFFFFFFF, // textOnAccent — Blanc pur sur #2563EB (5.17:1 WCAG AA)
            0xFF2563EB, // accent — Bleu Saphir Royal #2563EB
            0xFF1D4ED8, // accentFg — Saphir profond #1D4ED8 sur surfaces claires (6.70:1 WCAG AA+)
            0x1C2563EB, // accentSoft — rgba(37, 99, 235, 0.11)
            0xFFCBD5E1, // toggleTrackOff — Piste en creux ardoise claire #CBD5E1
            0xFF2563EB, // toggleTrackOn — Piste active Saphir Royal #2563EB
            0xFFFFFFFF, // toggleKnobOff — Pastille porcelaine blanche
            0xFFFFFFFF, // toggleKnobOn — Pastille porcelaine blanche
            0xE6F8FAFD, // hudBg — Verre porcelaine givré rgba(248, 250, 253, 0.90)
            0xE6C7D2E2, // hudBorder — Bordure HUD #C7D2E2
            0xFF0F172A, // hudText — Texte HUD #0F172A
            0xFF475569, // hudSubtext — Sous-texte HUD #475569
            0xEB2563EB, // hudKeyActiveBg — Touche active Saphir Royal #2563EB
            0xFFFFFFFF, // hudKeyActiveText — Texte touche active blanc pur
            0xFFDC2626, // danger — Danger #DC2626 (4.83:1 WCAG AA)
            0x1ADC2626, // dangerBg — Fond danger doux
            0xFF059669, // success — Succès #059669
            0xFFD97706, // warning — Alerte #D97706
            0xFDFFFFFF, // surfaceElevated — Popovers/modales porcelaine nette #FFFFFF
            0xE6FFFFFF, // innerHighlight — Filet spéculaire porcelaine #FFFFFF
            0xE6FFFFFF, // hudInnerHighlight — Filet spéculaire HUD #FFFFFF
            0xD92563EB, // focusRing — Anneau focus Saphir Royal
            0x1A0F172A, // scrollbarTrack — Piste scrollbar discrète
            0x4D334155, // scrollbarThumb — Curseur scrollbar ardoise
            0x5CE8EDF5, // scrimBackdrop — Voile Daylight atmosphérique subtil
            0x1D0F172A, // shadowColor — Ombre ambiante bleu-ardoise (~rgba(15,23,42,0.08))
            0.145F, 0.388F, 0.922F
    );

    public static final UiThemePalette[] ALL = {
            CARBON,
            OBSIDIAN_GOLD,
            NORD_SLATE,
            CRIMSON_NOIR,
            EMERALD_MATTE,
            ARCTIC_LIGHT
    };

    public final String id;
    public final String displayName;
    public final boolean light;

    public final int canvasBg;
    public final int gridLine;
    public final int shellBg;
    public final int shellBorder;

    public final int cardBg;
    public final int cardBgHover;
    public final int cardBgActive;
    public final int cardBorder;
    public final int cardBorderHover;
    public final int cardBorderActive;

    public final int pillBg;
    public final int pillBgActive;
    public final int inputBg;
    public final int inputBorder;
    public final int inputBorderFocus;

    public final int textPrimary;
    public final int textSecondary;
    public final int textMuted;
    public final int textOnAccent;

    public final int accent;
    public final int accentFg;
    public final int accentSoft;

    public final int toggleTrackOff;
    public final int toggleTrackOn;
    public final int toggleKnobOff;
    public final int toggleKnobOn;

    public final int hudBg;
    public final int hudBorder;
    public final int hudText;
    public final int hudSubtext;
    public final int hudKeyActiveBg;
    public final int hudKeyActiveText;

    public final int danger;
    public final int dangerBg;
    public final int success;
    public final int warning;

    public final int surfaceElevated;
    public final int innerHighlight;
    public final int hudInnerHighlight;
    public final int focusRing;
    public final int scrollbarTrack;
    public final int scrollbarThumb;
    public final int scrimBackdrop;
    public final int shadowColor;

    public final float shaderTintR;
    public final float shaderTintG;
    public final float shaderTintB;

    private UiThemePalette(
            String id, String displayName, boolean light,
            int canvasBg, int gridLine, int shellBg, int shellBorder,
            int cardBg, int cardBgHover, int cardBgActive,
            int cardBorder, int cardBorderHover, int cardBorderActive,
            int pillBg, int pillBgActive,
            int inputBg, int inputBorder, int inputBorderFocus,
            int textPrimary, int textSecondary, int textMuted, int textOnAccent,
            int accent, int accentFg, int accentSoft,
            int toggleTrackOff, int toggleTrackOn, int toggleKnobOff, int toggleKnobOn,
            int hudBg, int hudBorder, int hudText, int hudSubtext, int hudKeyActiveBg, int hudKeyActiveText,
            int danger, int dangerBg, int success, int warning,
            int surfaceElevated, int innerHighlight, int hudInnerHighlight, int focusRing,
            int scrollbarTrack, int scrollbarThumb, int scrimBackdrop, int shadowColor,
            float shaderTintR, float shaderTintG, float shaderTintB
    ) {
        this.id = id;
        this.displayName = displayName;
        this.light = light;
        this.canvasBg = canvasBg;
        this.gridLine = gridLine;
        this.shellBg = shellBg;
        this.shellBorder = shellBorder;
        this.cardBg = cardBg;
        this.cardBgHover = cardBgHover;
        this.cardBgActive = cardBgActive;
        this.cardBorder = cardBorder;
        this.cardBorderHover = cardBorderHover;
        this.cardBorderActive = cardBorderActive;
        this.pillBg = pillBg;
        this.pillBgActive = pillBgActive;
        this.inputBg = inputBg;
        this.inputBorder = inputBorder;
        this.inputBorderFocus = inputBorderFocus;
        this.textPrimary = textPrimary;
        this.textSecondary = textSecondary;
        this.textMuted = textMuted;
        this.textOnAccent = textOnAccent;
        this.accent = accent;
        this.accentFg = accentFg;
        this.accentSoft = accentSoft;
        this.toggleTrackOff = toggleTrackOff;
        this.toggleTrackOn = toggleTrackOn;
        this.toggleKnobOff = toggleKnobOff;
        this.toggleKnobOn = toggleKnobOn;
        this.hudBg = hudBg;
        this.hudBorder = hudBorder;
        this.hudText = hudText;
        this.hudSubtext = hudSubtext;
        this.hudKeyActiveBg = hudKeyActiveBg;
        this.hudKeyActiveText = hudKeyActiveText;
        this.danger = danger;
        this.dangerBg = dangerBg;
        this.success = success;
        this.warning = warning;
        this.surfaceElevated = surfaceElevated;
        this.innerHighlight = innerHighlight;
        this.hudInnerHighlight = hudInnerHighlight;
        this.focusRing = focusRing;
        this.scrollbarTrack = scrollbarTrack;
        this.scrollbarThumb = scrollbarThumb;
        this.scrimBackdrop = scrimBackdrop;
        this.shadowColor = shadowColor;
        this.shaderTintR = shaderTintR;
        this.shaderTintG = shaderTintG;
        this.shaderTintB = shaderTintB;
    }

    public static UiThemePalette current() {
        return byId(PureFPSConfig.uiTheme);
    }

    /**
     * Alias de {@link #current()} exposant la palette active du thème sélectionné.
     */
    public static UiThemePalette active() {
        return current();
    }

    public static UiThemePalette byId(String id) {
        String norm = PureFPSConfig.normalizeUiTheme(id);
        switch (norm) {
            case THEME_OBSIDIAN_GOLD:
                return OBSIDIAN_GOLD;
            case THEME_NORD_SLATE:
                return NORD_SLATE;
            case THEME_CRIMSON_NOIR:
                return CRIMSON_NOIR;
            case THEME_EMERALD_MATTE:
                return EMERALD_MATTE;
            case THEME_ARCTIC_LIGHT:
                return ARCTIC_LIGHT;
            case THEME_CARBON:
            default:
                return CARBON;
        }
    }

    public static UiThemePalette nextTheme() {
        UiThemePalette curr = current();
        int idx = 0;
        for (int i = 0; i < ALL.length; i++) {
            if (ALL[i] == curr) {
                idx = i;
                break;
            }
        }
        UiThemePalette next = ALL[(idx + 1) % ALL.length];
        PureFPSConfig.uiTheme = next.id;
        HudCache.markDirty();
        PureFPSConfig.markDirty();
        PureFPSConfig.saveIfDirty();
        return next;
    }
}
