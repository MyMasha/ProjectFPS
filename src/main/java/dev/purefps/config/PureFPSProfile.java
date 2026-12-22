package dev.purefps.config;

import java.util.Locale;

/**
 * Profils de performance prédéfinis pour PureFPS :
 * - FPS      : Compétitif / Max FPS absolu (PvP, Hypixel BedWars/SkyBlock, culling agressif + Fast Graphics).
 * - BALANCED : Équilibré (visuels soignés + très hauts FPS constants, recommandé par défaut).
 * - QUALITY  : Qualité 100 % fidèle Vanilla (zéro compromis visuel, garde toutes les optimisations CPU/GPU sans perte).
 * - CUSTOM   : Activé automatiquement dès qu'un réglage individuel est personnalisé manuellement.
 */
public enum PureFPSProfile {
    FPS("fps", "FPS", "\u00a7a",
            "Competitive Max FPS (Aggressive culling, Fast Graphics, 0 VSync)",
            "Max FPS & PvP Compétitif (Culling fort, Fast Graphics, 0 VSync)"),
    BALANCED("balanced", "Balanced", "\u00a7e",
            "Balanced (Clean visuals + High stable FPS)",
            "Équilibré (Visuels propres + Hauts FPS stables)"),
    QUALITY("quality", "Quality", "\u00a7b",
            "100% Vanilla Fidelity + Lossless Zero-Allocation Engine",
            "Fidélité 100% Vanilla + Moteur Zéro-Allocation sans perte"),
    CUSTOM("custom", "Custom", "\u00a7d",
            "Manually customized configuration",
            "Configuration personnalisée manuellement");

    private final String id;
    private final String displayName;
    private final String colorCode;
    private final String coloredName;
    private final String descriptionEn;
    private final String descriptionFr;

    PureFPSProfile(String id, String displayName, String colorCode, String descriptionEn, String descriptionFr) {
        this.id = id;
        this.displayName = displayName;
        this.colorCode = colorCode;
        this.coloredName = colorCode + displayName;
        this.descriptionEn = descriptionEn;
        this.descriptionFr = descriptionFr;
    }

    public String getId() {
        return this.id;
    }

    public String getDisplayName() {
        return this.displayName;
    }

    public String getColorCode() {
        return this.colorCode;
    }

    public String getColoredName() {
        return this.coloredName;
    }

    public String getDescription() {
        return getDescription(PureFPSConfig.isEnglish());
    }

    public String getDescription(boolean english) {
        return english ? this.descriptionEn : this.descriptionFr;
    }

    public boolean isPreset() {
        return this != CUSTOM;
    }

    /**
     * Analyse strictement un nom ou alias de profil sans repli implicite.
     * Retourne {@code null} si l'entrée est nulle, vide ou inconnue.
     */
    public static PureFPSProfile parseOrNull(String raw) {
        if (raw == null) {
            return null;
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return null;
        }
        switch (normalized) {
            case "fps":
            case "maxfps":
            case "performance":
            case "perf":
                return FPS;
            case "balanced":
            case "equilibre":
            case "\u00e9quilibr\u00e9":
            case "equilibr\u00e9":
            case "\u00e9quilibre":
            case "default":
                return BALANCED;
            case "quality":
            case "qualite":
            case "qualit\u00e9":
            case "ultra":
            case "fancy":
                return QUALITY;
            case "custom":
            case "personnalise":
            case "personnalis\u00e9":
                return CUSTOM;
            default:
                return null;
        }
    }

    public static PureFPSProfile fromString(String raw) {
        PureFPSProfile parsed = parseOrNull(raw);
        return parsed != null ? parsed : BALANCED;
    }
}
