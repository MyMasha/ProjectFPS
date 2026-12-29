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
            0xFF27272A, // shellBorder
            0xE616161A, // cardBg
            0xF01E1E24, // cardBgHover
            0xF2202026, // cardBgActive
            0xFF26262B, // cardBorder
            0xFF3F3F46, // cardBorderHover
            0x66FFFFFF, // cardBorderActive
            0xFF18181B, // pillBg
            0xFFFFFFFF, // pillBgActive
            0xFF0D0D10, // inputBg
            0xFF27272A, // inputBorder
            0xFFD4D4D8, // inputBorderFocus
            0xFFFAFAFA, // textPrimary
            0xFFA1A1AA, // textSecondary
            0xFF71717A, // textMuted
            0xFF09090B, // textOnAccent
            0xFFFFFFFF, // accent
            0x22FFFFFF, // accentSoft
            0xFF27272A, // toggleTrackOff
            0xFFFFFFFF, // toggleTrackOn
            0xFFA1A1AA, // toggleKnobOff
            0xFF09090B, // toggleKnobOn
            0xCC0C0C0F, // hudBg
            0x29FFFFFF, // hudBorder
            0xFFF4F4F5, // hudText
            0xFFA1A1AA, // hudSubtext
            0xE6FFFFFF, // hudKeyActiveBg
            0xFF09090B, // hudKeyActiveText
            0xFFEF4444, // danger
            0xFF22C55E, // success
            0xFFF59E0B, // warning
            0.94F, 0.95F, 0.98F
    );

    public static final UiThemePalette OBSIDIAN_GOLD = new UiThemePalette(
            THEME_OBSIDIAN_GOLD, "Obsidian Gold", false,
            0xEA080A0F, // canvasBg
            0x10E8C15A, // gridLine
            0xF20D1017, // shellBg
            0xFF262A36, // shellBorder
            0xE612151F, // cardBg
            0xF0181C28, // cardBgHover
            0xF21C1B1A, // cardBgActive
            0xFF242936, // cardBorder
            0xFF3E4458, // cardBorderHover
            0x80E8C15A, // cardBorderActive
            0xFF141822, // pillBg
            0xFFE8C15A, // pillBgActive
            0xFF0A0C12, // inputBg
            0xFF252A36, // inputBorder
            0xFFE8C15A, // inputBorderFocus
            0xFFF7F4EC, // textPrimary
            0xFFA3AABF, // textSecondary
            0xFF6E778D, // textMuted
            0xFF0B0D12, // textOnAccent
            0xFFE8C15A, // accent
            0x29E8C15A, // accentSoft
            0xFF262B38, // toggleTrackOff
            0xFFE8C15A, // toggleTrackOn
            0xFF9AA3B8, // toggleKnobOff
            0xFF0B0D12, // toggleKnobOn
            0xCC0A0C13, // hudBg
            0x33E8C15A, // hudBorder
            0xFFF7F4EC, // hudText
            0xFF9AA3B8, // hudSubtext
            0xE6E8C15A, // hudKeyActiveBg
            0xFF0B0D12, // hudKeyActiveText
            0xFFF87171, // danger
            0xFF34D399, // success
            0xFFFBBF24, // warning
            1.00F, 0.82F, 0.45F
    );

    public static final UiThemePalette NORD_SLATE = new UiThemePalette(
            THEME_NORD_SLATE, "Nord Slate", false,
            0xEA0C1119, // canvasBg
            0x107DD3FC, // gridLine
            0xF2121924, // shellBg
            0xFF263345, // shellBorder
            0xE6161F2D, // cardBg
            0xF01D293B, // cardBgHover
            0xF21A2A3D, // cardBgActive
            0xFF263549, // cardBorder
            0xFF3B516E, // cardBorderHover
            0x807DD3FC, // cardBorderActive
            0xFF172231, // pillBg
            0xFF7DD3FC, // pillBgActive
            0xFF0E141E, // inputBg
            0xFF27364A, // inputBorder
            0xFF7DD3FC, // inputBorderFocus
            0xFFF1F5F9, // textPrimary
            0xFF94A3B8, // textSecondary
            0xFF64748B, // textMuted
            0xFF0B111A, // textOnAccent
            0xFF7DD3FC, // accent
            0x297DD3FC, // accentSoft
            0xFF253447, // toggleTrackOff
            0xFF7DD3FC, // toggleTrackOn
            0xFF94A3B8, // toggleKnobOff
            0xFF0B111A, // toggleKnobOn
            0xCC0D141F, // hudBg
            0x337DD3FC, // hudBorder
            0xFFF1F5F9, // hudText
            0xFF94A3B8, // hudSubtext
            0xE67DD3FC, // hudKeyActiveBg
            0xFF0B111A, // hudKeyActiveText
            0xFFF87171, // danger
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0.55F, 0.84F, 1.00F
    );

    public static final UiThemePalette CRIMSON_NOIR = new UiThemePalette(
            THEME_CRIMSON_NOIR, "Crimson Noir", false,
            0xEA0C090B, // canvasBg
            0x10F43F5E, // gridLine
            0xF2140F12, // shellBg
            0xFF2F2127, // shellBorder
            0xE61A1317, // cardBg
            0xF023191F, // cardBgHover
            0xF229161E, // cardBgActive
            0xFF312128, // cardBorder
            0xFF4F313D, // cardBorderHover
            0x80F43F5E, // cardBorderActive
            0xFF1D1519, // pillBg
            0xFFF43F5E, // pillBgActive
            0xFF100B0E, // inputBg
            0xFF312128, // inputBorder
            0xFFF43F5E, // inputBorderFocus
            0xFFFAF5F6, // textPrimary
            0xFFB8A3AA, // textSecondary
            0xFF806B73, // textMuted
            0xFFFFFFFF, // textOnAccent
            0xFFF43F5E, // accent
            0x29F43F5E, // accentSoft
            0xFF312128, // toggleTrackOff
            0xFFF43F5E, // toggleTrackOn
            0xFFB8A3AA, // toggleKnobOff
            0xFFFFFFFF, // toggleKnobOn
            0xCC110C0F, // hudBg
            0x38F43F5E, // hudBorder
            0xFFFAF5F6, // hudText
            0xFFB8A3AA, // hudSubtext
            0xE6F43F5E, // hudKeyActiveBg
            0xFFFFFFFF, // hudKeyActiveText
            0xFFFB7185, // danger
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0.98F, 0.34F, 0.45F
    );

    public static final UiThemePalette EMERALD_MATTE = new UiThemePalette(
            THEME_EMERALD_MATTE, "Emerald Matte", false,
            0xEA080E0C, // canvasBg
            0x1034D399, // gridLine
            0xF20E1714, // shellBg
            0xFF1F332B, // shellBorder
            0xE6131E1A, // cardBg
            0xF0192923, // cardBgHover
            0xF2152B23, // cardBgActive
            0xFF21362E, // cardBorder
            0xFF325447, // cardBorderHover
            0x8034D399, // cardBorderActive
            0xFF15221D, // pillBg
            0xFF34D399, // pillBgActive
            0xFF0A120F, // inputBg
            0xFF21362E, // inputBorder
            0xFF34D399, // inputBorderFocus
            0xFFF2FBF7, // textPrimary
            0xFF9AB8AC, // textSecondary
            0xFF648276, // textMuted
            0xFF06120E, // textOnAccent
            0xFF34D399, // accent
            0x2934D399, // accentSoft
            0xFF21362E, // toggleTrackOff
            0xFF34D399, // toggleTrackOn
            0xFF9AB8AC, // toggleKnobOff
            0xFF06120E, // toggleKnobOn
            0xCC0A120F, // hudBg
            0x3334D399, // hudBorder
            0xFFF2FBF7, // hudText
            0xFF9AB8AC, // hudSubtext
            0xE634D399, // hudKeyActiveBg
            0xFF06120E, // hudKeyActiveText
            0xFFF87171, // danger
            0xFF34D399, // success
            0xFFFBBF24, // warning
            0.36F, 0.90F, 0.68F
    );

    public static final UiThemePalette ARCTIC_LIGHT = new UiThemePalette(
            THEME_ARCTIC_LIGHT, "Arctic Light", true,
            0xEFF5F5F7, // canvasBg
            0x10111114, // gridLine
            0xF7FFFFFF, // shellBg
            0xFFD8D8DF, // shellBorder
            0xF2F8F8FA, // cardBg
            0xFAEFEFF3, // cardBgHover
            0xFAECECF2, // cardBgActive
            0xFFDCDCE4, // cardBorder
            0xFFB8B8C4, // cardBorderHover
            0xFF111114, // cardBorderActive
            0xFFECECF0, // pillBg
            0xFF111114, // pillBgActive
            0xFFFFFFFF, // inputBg
            0xFFD4D4DC, // inputBorder
            0xFF111114, // inputBorderFocus
            0xFF111114, // textPrimary
            0xFF52525B, // textSecondary
            0xFF71717A, // textMuted
            0xFFFFFFFF, // textOnAccent
            0xFF111114, // accent
            0x18111114, // accentSoft
            0xFFD4D4DC, // toggleTrackOff
            0xFF111114, // toggleTrackOn
            0xFFFFFFFF, // toggleKnobOff
            0xFFFFFFFF, // toggleKnobOn
            0xDCF6F6F9, // hudBg
            0x33111114, // hudBorder
            0xFF111114, // hudText
            0xFF52525B, // hudSubtext
            0xE6111114, // hudKeyActiveBg
            0xFFFFFFFF, // hudKeyActiveText
            0xFFDC2626, // danger
            0xFF16A34A, // success
            0xFFD97706, // warning
            0.86F, 0.90F, 0.96F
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
    public final int success;
    public final int warning;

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
            int accent, int accentSoft,
            int toggleTrackOff, int toggleTrackOn, int toggleKnobOff, int toggleKnobOn,
            int hudBg, int hudBorder, int hudText, int hudSubtext, int hudKeyActiveBg, int hudKeyActiveText,
            int danger, int success, int warning,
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
        this.success = success;
        this.warning = warning;
        this.shaderTintR = shaderTintR;
        this.shaderTintG = shaderTintG;
        this.shaderTintB = shaderTintB;
    }

    public static UiThemePalette current() {
        return byId(PureFPSConfig.uiTheme);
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
