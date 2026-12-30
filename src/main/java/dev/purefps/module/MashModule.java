package dev.purefps.module;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Représentation d'un module MashClient 4.1 (HUD déplaçable ou Module Client/PvP/Visuel/Hypixel/Monde/Moteur) :
 * - Chaque module dispose d'un nom français et d'un nom officiel anglais (Lunar / Badlion) pour une recherche bilingue.
 * - Chaque module dispose de ses propres sous-paramètres accessibles par clic droit dans le menu RSHIFT.
 * - Chaque module HUD possède sa position (hudX, hudY), sa boîte englobante en direct (hudW, hudH) et ses réglages
 *   universels de style (échelle, fond, opacité, arrondi, bordure, ombre texte, couleur texte/accent, chroma).
 */
public final class MashModule {

    private static final String[] EMPTY_STRINGS = new String[0];
    private static final String[][] UK_US_SPELLINGS = {
            {"armour", "armor"},
            {"colour", "color"},
            {"centred", "center"},
            {"centered", "center"},
            {"centre", "center"},
            {"minimise", "minimize"},
            {"customise", "customize"},
            {"optimise", "optimize"},
            {"favourite", "favorite"}
    };

    private final String id;
    private final String name;
    private final String englishName;
    private final String description;
    private final MashCategory category;
    private final boolean defaultEnabled;
    private final boolean hudWidget;

    // Index bilingues pré-calculés pour la recherche FR + EN pertinente
    private final String normEnglish;
    private final String compactEnglish;
    private final String[] englishWords;
    private final String normFrench;
    private final String compactFrench;
    private final String[] frenchWords;
    private final String normAliases;
    private final String compactAliases;
    private final String[] aliasWords;
    private final String normId;
    private final String compactId;
    private final String normFullId;
    private final String compactFullId;
    private final String normFull;
    private final String compactFull;
    private final String[] fullWords;

    private boolean enabled;
    private boolean favorite;

    public static final float HUD_REF_WIDTH = 960.0F;
    public static final float HUD_REF_HEIGHT = 540.0F;

    // Coordonnées canoniques (espace de référence 960x540), ancres normalisées [0..1] et position rendue non-destructive
    private final float defaultHudX;
    private final float defaultHudY;
    private float hudX;
    private float hudY;
    private float hudAnchorX;
    private float hudAnchorY;
    private float renderedHudX;
    private float renderedHudY;
    private boolean hasRenderedHudPos = false;
    private float baseHudW;
    private float baseHudH;

    // Sous-paramètres universels pour les widgets HUD
    public final MashSetting.BooleanSetting hudUseGlobal;
    public final MashSetting.NumberSetting hudScale;
    public final MashSetting.BooleanSetting hudShowBg;
    public final MashSetting.NumberSetting hudBgOpacity;
    public final MashSetting.NumberSetting hudCornerRadius;
    public final MashSetting.BooleanSetting hudShowBorder;
    public final MashSetting.NumberSetting hudBorderWidth;
    public final MashSetting.BooleanSetting hudTextShadow;
    public final MashSetting.ColorSetting hudTextColor;
    public final MashSetting.ColorSetting hudAccentColor;

    private final List<MashSetting> settings = new ArrayList<>();
    private final List<MashSetting> unmodifiableSettings = Collections.unmodifiableList(settings);
    private final java.util.HashMap<String, MashSetting> settingsById = new java.util.HashMap<>(16);
    private int settingsRevision = 0;
    MashHudRenderer.WidgetSettings hudSettingsCache = null;

    public MashModule(
            String id,
            String name,
            String description,
            String keywords,
            MashCategory category,
            boolean defaultEnabled,
            boolean hudWidget,
            float defaultHudX,
            float defaultHudY,
            float initialW,
            float initialH
    ) {
        this.id = id != null ? id : "";
        this.name = name != null ? name : "";
        this.description = description != null ? description : "";
        this.category = category != null ? category : MashCategory.ALL;
        this.defaultEnabled = defaultEnabled;
        this.enabled = defaultEnabled;
        this.hudWidget = hudWidget;
        this.defaultHudX = Float.isFinite(defaultHudX) ? defaultHudX : 0.0F;
        this.defaultHudY = Float.isFinite(defaultHudY) ? defaultHudY : 0.0F;
        this.hudX = this.defaultHudX;
        this.hudY = this.defaultHudY;
        this.hudAnchorX = computeAnchorFromCanonical(this.hudX, HUD_REF_WIDTH);
        this.hudAnchorY = computeAnchorFromCanonical(this.hudY, HUD_REF_HEIGHT);
        this.renderedHudX = this.hudX;
        this.renderedHudY = this.hudY;
        this.baseHudW = Float.isFinite(initialW) ? Math.max(24.0F, initialW) : 24.0F;
        this.baseHudH = Float.isFinite(initialH) ? Math.max(14.0F, initialH) : 14.0F;

        MashEnglishCatalog.Entry catEntry = MashEnglishCatalog.lookup(this.id);
        String resolvedEn = catEntry != null ? catEntry.englishName : humanizeIdFallback(this.id);
        String extraEn = catEntry != null ? catEntry.englishAliases : "";
        String descEn = catEntry != null ? catEntry.englishDesc : "";
        this.englishName = resolvedEn;

        String strippedId = stripCategoryPrefix(this.id);
        this.normEnglish = normalizeSearch(resolvedEn);
        this.compactEnglish = removeSpaces(this.normEnglish);
        this.englishWords = splitWords(this.normEnglish);

        this.normFrench = normalizeSearch(this.name);
        this.compactFrench = removeSpaces(this.normFrench);
        this.frenchWords = splitWords(this.normFrench);

        this.normAliases = normalizeSearch(extraEn + " " + (keywords != null ? keywords : "") + " " + strippedId);
        this.compactAliases = removeSpaces(this.normAliases);
        this.aliasWords = splitWords(this.normAliases);

        this.normId = normalizeSearch(strippedId);
        this.compactId = removeSpaces(this.normId);
        this.normFullId = normalizeSearch(this.id);
        this.compactFullId = removeSpaces(this.normFullId);

        String catKeywords = this.category == MashCategory.HUD ? "hud widget display overlay"
                : (this.category == MashCategory.PVP ? "pvp combat camera"
                : (this.category == MashCategory.VISUAL ? "visual visuel render ui"
                : (this.category == MashCategory.HYPIXEL ? "hypixel bedwars skywars chat"
                : (this.category == MashCategory.WORLD ? "world monde window audio"
                : "fps engine moteur gpu cpu boost performance"))));

        this.normFull = normalizeSearch(
                resolvedEn + " " + extraEn + " " + descEn + " " + this.name + " "
                        + (keywords != null ? keywords : "") + " "
                        + strippedId + " " + this.id + " " + this.description + " "
                        + this.category.getEnglishName() + " " + this.category.getFrenchName() + " "
                        + this.category.name() + " " + catKeywords
        );
        this.compactFull = removeSpaces(this.normFull);
        this.fullWords = splitWords(this.normFull);

        if (hudWidget) {
            this.hudUseGlobal = addSetting(new MashSetting.BooleanSetting("hud_use_global", "Style global", "Utilise les paramètres visuels globaux du HUD", true));
            this.hudScale = addSetting(new MashSetting.NumberSetting("hud_scale", "Échelle", "Taille de l'élément à l'écran", 1.0F, 0.50F, 2.00F, 0.05F, "x"));
            this.hudShowBg = addSetting(new MashSetting.BooleanSetting("hud_bg", "Arrière-plan", "Fond sombre derrière le texte", true));
            this.hudBgOpacity = addSetting(new MashSetting.NumberSetting("hud_bg_alpha", "Opacité du fond", "Transparence du fond", 80.0F, 0.0F, 100.0F, 5.0F, "%"));
            this.hudCornerRadius = addSetting(new MashSetting.NumberSetting("hud_radius", "Arrondi", "Rayon des angles", 4.0F, 0.0F, 12.0F, 0.5F, "px"));
            this.hudShowBorder = addSetting(new MashSetting.BooleanSetting("hud_border", "Bordure", "Contour fin autour du widget", true));
            this.hudBorderWidth = addSetting(new MashSetting.NumberSetting("hud_border_width", "Épaisseur bordure", "Largeur du contour autour du widget", 1.0F, 0.5F, 3.0F, 0.5F, "px"));
            this.hudTextShadow = addSetting(new MashSetting.BooleanSetting("hud_shadow", "Ombre du texte", "Ombre portée sous les caractères", true));
            this.hudTextColor = addSetting(new MashSetting.ColorSetting("hud_text_col", "Couleur du texte", "Couleur principale ou mode Chroma", 0xFFF2F4F8, false));
            this.hudAccentColor = addSetting(new MashSetting.ColorSetting("hud_accent_col", "Couleur d'accent", "Couleur des repères du widget", 0xFFF5B85C, false));
        } else {
            this.hudUseGlobal = null;
            this.hudScale = null;
            this.hudShowBg = null;
            this.hudBgOpacity = null;
            this.hudCornerRadius = null;
            this.hudShowBorder = null;
            this.hudBorderWidth = null;
            this.hudTextShadow = null;
            this.hudTextColor = null;
            this.hudAccentColor = null;
        }
    }

    public <T extends MashSetting> T addSetting(T setting) {
        if (setting == null) {
            return null;
        }
        this.settings.add(setting);
        if (setting.getId() != null) {
            this.settingsById.put(setting.getId(), setting);
        }
        this.settingsRevision++;
        this.hudSettingsCache = null;
        return setting;
    }

    int getSettingsRevision() {
        return this.settingsRevision;
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return name;
    }

    public String getEnglishName() {
        return englishName;
    }

    public String getDisplayName() {
        return dev.purefps.config.PureFPSConfig.isEnglish() ? englishName : name;
    }

    public String getDescription() {
        return dev.purefps.config.PureFPSConfig.isEnglish()
                ? MashEnglishCatalog.translateDescription(id, description)
                : description;
    }

    public MashCategory getCategory() {
        return category;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean value) {
        if (this.enabled != value) {
            this.enabled = value;
            MashModules.onModuleToggled(this);
        }
    }

    public void setEnabledSilent(boolean value) {
        this.enabled = value;
    }

    public void toggle() {
        setEnabled(!this.enabled);
    }

    public boolean isFavorite() {
        return favorite;
    }

    public void toggleFavorite() {
        this.favorite = !this.favorite;
        MashModules.markDirty();
    }

    public boolean isHudWidget() {
        return hudWidget;
    }

    public boolean isDefaultEnabled() {
        return defaultEnabled;
    }

    public float getDefaultHudX() {
        return defaultHudX;
    }

    public float getDefaultHudY() {
        return defaultHudY;
    }

    private static float computeAnchorFromCanonical(float coord, float refSize) {
        if (!Float.isFinite(coord) || refSize <= 0.0F) {
            return 0.0F;
        }
        float effectiveRef = coord > refSize ? (refSize * 2.0F) : refSize;
        float a = coord / effectiveRef;
        return a < 0.0F ? 0.0F : (a > 1.0F ? 1.0F : a);
    }

    public float getHudX() {
        return hudX;
    }

    public float getHudY() {
        return hudY;
    }

    public float getHudAnchorX() {
        return hudAnchorX;
    }

    public float getHudAnchorY() {
        return hudAnchorY;
    }

    public void setHudPos(float x, float y) {
        if (!Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        this.hudX = x;
        this.hudY = y;
        this.hudAnchorX = computeAnchorFromCanonical(x, HUD_REF_WIDTH);
        this.hudAnchorY = computeAnchorFromCanonical(y, HUD_REF_HEIGHT);
        this.hasRenderedHudPos = false;
        MashModules.markDirty();
    }

    public void setHudPosSilent(float x, float y) {
        if (!Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        this.hudX = x;
        this.hudY = y;
        this.hudAnchorX = computeAnchorFromCanonical(x, HUD_REF_WIDTH);
        this.hudAnchorY = computeAnchorFromCanonical(y, HUD_REF_HEIGHT);
        this.hasRenderedHudPos = false;
    }

    /**
     * Enregistre une position manipulée par l'utilisateur sur un écran de dimensions {@code screenW x screenH} :
     * met à jour l'ancre normalisée {@code [0..1]} ET la coordonnée canonique {@code 960x540} (parité Launcher)
     * sans jamais perdre la répartition relative lors d'un changement de résolution ou de {@code guiScale}.
     */
    public void setHudPosForScreen(float screenX, float screenY, float screenW, float screenH) {
        if (!Float.isFinite(screenX) || !Float.isFinite(screenY)) {
            return;
        }
        float safeW = (Float.isFinite(screenW) && screenW > 1.0F) ? screenW : HUD_REF_WIDTH;
        float safeH = (Float.isFinite(screenH) && screenH > 1.0F) ? screenH : HUD_REF_HEIGHT;
        float ax = screenX / safeW;
        float ay = screenY / safeH;
        this.hudAnchorX = ax < 0.0F ? 0.0F : (ax > 1.0F ? 1.0F : ax);
        this.hudAnchorY = ay < 0.0F ? 0.0F : (ay > 1.0F ? 1.0F : ay);
        this.hudX = this.hudAnchorX * HUD_REF_WIDTH;
        this.hudY = this.hudAnchorY * HUD_REF_HEIGHT;
        this.renderedHudX = screenX;
        this.renderedHudY = screenY;
        this.hasRenderedHudPos = true;
        dev.purefps.core.HudCache.markDirty();
        MashModules.markDirty();
    }

    /**
     * Projette de manière non-destructive l'ancre normalisée vers les coordonnées d'écran actuelles,
     * puis borne dans {@code [1, screenW - scaledW - 1]} sans jamais modifier {@link #hudX} / {@link #hudY}.
     */
    public float resolveScreenX(float screenW, float scaledW) {
        float safeScreenW = (Float.isFinite(screenW) && screenW > 0.0F) ? screenW : HUD_REF_WIDTH;
        float projected = this.hudAnchorX * safeScreenW;
        return HudSnapEngine.clampCoordinate(projected, scaledW, safeScreenW, HudSnapEngine.MIN_CLAMP_MARGIN);
    }

    public float resolveScreenY(float screenH, float scaledH) {
        float safeScreenH = (Float.isFinite(screenH) && screenH > 0.0F) ? screenH : HUD_REF_HEIGHT;
        float projected = this.hudAnchorY * safeScreenH;
        return HudSnapEngine.clampCoordinate(projected, scaledH, safeScreenH, HudSnapEngine.MIN_CLAMP_MARGIN);
    }

    public void setRenderedHudPos(float x, float y) {
        if (!Float.isFinite(x) || !Float.isFinite(y)) {
            return;
        }
        this.renderedHudX = x;
        this.renderedHudY = y;
        this.hasRenderedHudPos = true;
    }

    public void invalidateRenderedHudPos() {
        this.hasRenderedHudPos = false;
    }

    public float getRenderedHudX(float screenW) {
        if (this.hasRenderedHudPos && Float.isFinite(this.renderedHudX)) {
            return HudSnapEngine.clampCoordinate(this.renderedHudX, getScaledHudW(), screenW, HudSnapEngine.MIN_CLAMP_MARGIN);
        }
        return resolveScreenX(screenW, getScaledHudW());
    }

    public float getRenderedHudY(float screenH) {
        if (this.hasRenderedHudPos && Float.isFinite(this.renderedHudY)) {
            return HudSnapEngine.clampCoordinate(this.renderedHudY, getScaledHudH(), screenH, HudSnapEngine.MIN_CLAMP_MARGIN);
        }
        return resolveScreenY(screenH, getScaledHudH());
    }

    public boolean usesGlobalHudStyle() {
        return hudUseGlobal != null && hudUseGlobal.get();
    }

    public boolean isInheritingGlobalHudStyle() {
        return hudWidget && dev.purefps.config.PureFPSConfig.globalHudStyleEnabled && usesGlobalHudStyle();
    }

    public float getBorderWidth() {
        return hudBorderWidth != null ? hudBorderWidth.get() : 1.0F;
    }

    public float getScale() {
        return hudScale != null ? hudScale.get() : 1.0F;
    }

    public float getHudScale() {
        return getScale();
    }

    public float getEffectiveHudScale() {
        float local = HudSnapEngine.sanitizeScale(getScale());
        float global = dev.purefps.config.PureFPSConfig.sanitizeFloat(
                dev.purefps.config.PureFPSConfig.globalHudScale, 0.50F, 2.00F, 1.0F
        );
        float combined = local * global;
        if (!Float.isFinite(combined)) {
            return 1.0F;
        }
        return combined < 0.35F ? 0.35F : (combined > 3.0F ? 3.0F : combined);
    }

    public void setBaseHudSize(float w, float h) {
        if (Float.isFinite(w)) {
            this.baseHudW = Math.max(18.0F, w);
        }
        if (Float.isFinite(h)) {
            this.baseHudH = Math.max(12.0F, h);
        }
    }

    public float getBaseHudW() {
        return baseHudW;
    }

    public float getBaseHudH() {
        return baseHudH;
    }

    public float getScaledHudW() {
        return baseHudW * getEffectiveHudScale();
    }

    public float getScaledHudH() {
        return baseHudH * getEffectiveHudScale();
    }

    public float getScaledHudWidth() {
        return getScaledHudW();
    }

    public float getScaledHudHeight() {
        return getScaledHudH();
    }

    public List<MashSetting> getSettings() {
        return unmodifiableSettings;
    }

    public MashSetting findSetting(String settingId) {
        if (settingId == null) {
            return null;
        }
        return this.settingsById.get(settingId);
    }

    public MashSetting getSetting(String settingId) {
        return findSetting(settingId);
    }

    public <T extends MashSetting> T getSetting(String settingId, Class<T> type) {
        if (settingId == null || type == null) {
            return null;
        }
        MashSetting s = this.settingsById.get(settingId);
        return type.isInstance(s) ? type.cast(s) : null;
    }

    public boolean getBoolSetting(String settingId, boolean fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.BooleanSetting) ? ((MashSetting.BooleanSetting) s).get() : fallback;
    }

    public float getNumberSetting(String settingId, float fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.NumberSetting) ? ((MashSetting.NumberSetting) s).get() : fallback;
    }

    public int getIntSetting(String settingId, int fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.NumberSetting) ? ((MashSetting.NumberSetting) s).getInt() : fallback;
    }

    public int getModeIndex(String settingId, int fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.ModeSetting) ? ((MashSetting.ModeSetting) s).getIndex() : fallback;
    }

    public String getModeSetting(String settingId, String fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.ModeSetting) ? ((MashSetting.ModeSetting) s).getMode() : fallback;
    }

    public int getColorSetting(String settingId, long nowMs, int fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.ColorSetting) ? ((MashSetting.ColorSetting) s).resolveArgb(nowMs, 0) : fallback;
    }

    public int getRawColorSetting(String settingId, int fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.ColorSetting) ? ((MashSetting.ColorSetting) s).getRawArgb() : fallback;
    }

    public int getKeybindSetting(String settingId, int fallback) {
        MashSetting s = findSetting(settingId);
        return (s instanceof MashSetting.KeybindSetting) ? ((MashSetting.KeybindSetting) s).getKeyCode() : fallback;
    }

    public boolean matchesQuery(String rawQuery) {
        return scoreQuery(rawQuery) > 0;
    }

    /**
     * Calcule un score de pertinence bilingue (Anglais Lunar/Badlion + Français) :
     * - 0 = aucune correspondance
     * - Plus le score est élevé, plus le module correspond directement à la recherche (exact > préfixe > mots > alias).
     */
    public int scoreQuery(String rawQuery) {
        if (rawQuery == null) {
            return 1;
        }
        String q = normalizeSearch(rawQuery);
        if (q.isEmpty()) {
            return 1;
        }
        return scoreNormalizedQuery(q, removeSpaces(q), splitWords(q));
    }

    int scoreNormalizedQuery(String q, String qCompact, String[] qTokens) {
        if (q == null || q.isEmpty()) {
            return 1;
        }
        int score = scoreTitle(normEnglish, compactEnglish, q, qCompact, 1500, 950, 680)
                + scoreTitle(normFrench, compactFrench, q, qCompact, 1450, 900, 640);

        if (normFullId.equals(q) || (!qCompact.isEmpty() && compactFullId.equals(qCompact))) {
            score += 1400;
        } else if (normId.equals(q) || (!qCompact.isEmpty() && compactId.equals(qCompact))) {
            score += 1350;
        } else if (qCompact.length() >= 3 && (compactId.contains(qCompact) || compactFullId.contains(qCompact))) {
            score += 520;
        }

        boolean compoundInFull = qCompact.length() >= 4 && compactFull.contains(qCompact);
        if (compoundInFull) {
            score += 360;
        }

        // 2. Analyse multi-mots (indépendante de l'ordre, tolérante aux pluriels, mots soudés et fautes de frappe)
        int matchedCoreTokens = 0;
        int requiredCoreTokens = 0;
        for (int i = 0; i < qTokens.length; i++) {
            String tok = qTokens[i];
            if (tok.isEmpty()) {
                continue;
            }
            boolean optionalModifier = qTokens.length > 1 && isGenericUiModifier(tok);
            if (!optionalModifier) {
                requiredCoreTokens++;
            }
            int tokScore = matchSingleToken(tok);
            if (tokScore > 0) {
                score += tokScore;
                if (!optionalModifier) {
                    matchedCoreTokens++;
                }
            } else if (!optionalModifier && !compoundInFull) {
                return 0;
            }
        }

        if ((requiredCoreTokens == 0 && score == 0) || (requiredCoreTokens > 0 && matchedCoreTokens == 0 && !compoundInFull)) {
            return 0;
        }
        return Math.max(score, 1);
    }

    private static int scoreTitle(String norm, String compact, String q, String qCompact, int exact, int prefix, int contains) {
        if (norm.equals(q) || (!qCompact.isEmpty() && compact.equals(qCompact))) {
            return exact;
        }
        if (norm.startsWith(q) || (qCompact.length() >= 2 && compact.startsWith(qCompact))) {
            return prefix;
        }
        if (norm.contains(q) || (qCompact.length() >= 3 && compact.contains(qCompact))) {
            return contains;
        }
        return 0;
    }

    private int matchSingleToken(String tok) {
        int len = tok.length();
        // 1. Correspondances exactes sur mot entier (Titre EN > Titre FR > Alias/Mots-clés EN/FR)
        if (containsExactWord(tok, englishWords)) return 280;
        if (containsExactWord(tok, frenchWords)) return 260;
        if (containsExactWord(tok, aliasWords)) return 230;

        // 2. Préfixe de mot ou mot composé soudé dans le titre anglais / français / alias
        if (hasPrefixInWordList(tok, englishWords)) return 195;
        if (len >= 3 && compactEnglish.contains(tok)) return 175;
        if (hasPrefixInWordList(tok, frenchWords)) return 180;
        if (len >= 3 && compactFrench.contains(tok)) return 155;
        if (hasPrefixInWordList(tok, aliasWords)) return 145;
        if (len >= 3 && compactAliases.contains(tok)) return 130;

        // 3. Description et index complet
        if (containsExactWord(tok, fullWords)) return 105;
        if (hasPrefixInWordList(tok, fullWords)) return 75;
        if (len >= 3 && (normFull.contains(tok) || compactId.contains(tok))) return 60;

        // 4. Racine singulier / pluriel anglais & français ("hitboxes" -> "hitbox", "potions" -> "potion")
        if (len >= 4 && tok.charAt(len - 1) == 's') {
            int stemScore = matchStem(tok.substring(0, len - 1), true);
            if (stemScore > 0) return stemScore;
            if (len >= 5 && tok.endsWith("es")) {
                stemScore = matchStem(tok.substring(0, len - 2), false);
                if (stemScore > 0) return stemScore;
            }
        }

        // 5. Tolérance d'une faute de frappe (distance d'édition <= 1) sur les mots d'au moins 5 lettres
        if (len >= 5) {
            if (hasWordWithinOneEdit(tok, englishWords, 4)) return 115;
            if (hasWordWithinOneEdit(tok, frenchWords, 4)) return 105;
            if (hasWordWithinOneEdit(tok, aliasWords, 5)) return 85;
            if (hasWordWithinOneEdit(tok, fullWords, 5)) return 50;
        }
        return 0;
    }

    private int matchStem(String stem, boolean checkFull) {
        if (containsExactWord(stem, englishWords) || hasPrefixInWordList(stem, englishWords)) return 165;
        if (containsExactWord(stem, frenchWords) || containsExactWord(stem, aliasWords)) return 135;
        if (checkFull && containsExactWord(stem, fullWords)) return 90;
        return 0;
    }

    private static boolean hasWordWithinOneEdit(String tok, String[] words, int minWordLen) {
        for (int i = 0; i < words.length; i++) {
            if (words[i].length() >= minWordLen && isWithinOneEdit(tok, words[i])) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsExactWord(String tok, String[] words) {
        for (int i = 0; i < words.length; i++) {
            if (words[i].equals(tok)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPrefixInWordList(String tok, String[] words) {
        for (int i = 0; i < words.length; i++) {
            if (words[i].startsWith(tok)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isGenericUiModifier(String tok) {
        switch (tok) {
            case "mod":
            case "mods":
            case "module":
            case "hud":
            case "display":
            case "counter":
            case "status":
            case "overlay":
            case "changer":
            case "pro":
            case "custom":
            case "indicator":
                return true;
            default:
                return false;
        }
    }

    private static boolean isWithinOneEdit(String a, String b) {
        int la = a.length();
        int lb = b.length();
        int diff = la - lb;
        if (diff > 1 || diff < -1) {
            return false;
        }
        if (la == lb) {
            int mismatches = 0;
            for (int i = 0; i < la; i++) {
                if (a.charAt(i) != b.charAt(i)) {
                    // Transposition adjacente (ex: "croshiar" / "perspetcive")
                    if (i + 1 < la && a.charAt(i) == b.charAt(i + 1) && a.charAt(i + 1) == b.charAt(i)) {
                        i++;
                    }
                    if (++mismatches > 1) {
                        return false;
                    }
                }
            }
            return mismatches <= 1;
        }
        String shorter = la < lb ? a : b;
        String longer = la < lb ? b : a;
        int si = 0;
        int li = 0;
        boolean skipped = false;
        while (si < shorter.length() && li < longer.length()) {
            if (shorter.charAt(si) == longer.charAt(li)) {
                si++;
                li++;
            } else {
                if (skipped) {
                    return false;
                }
                skipped = true;
                li++;
            }
        }
        return true;
    }

    /**
     * Réinitialise tous les sous-paramètres du module à leur valeur par défaut
     * sans altérer son état d'activation ou de favori.
     */
    public void resetSettingsToDefaults() {
        for (int i = 0; i < settings.size(); i++) {
            settings.get(i).resetToDefaultSilent();
        }
        MashModules.onSettingMutated();
    }

    /**
     * Réinitialise la position (hudX, hudY) et l'échelle d'un widget HUD à leurs valeurs par défaut.
     */
    public void resetHudToDefault() {
        if (!hudWidget) {
            return;
        }
        this.hudX = this.defaultHudX;
        this.hudY = this.defaultHudY;
        this.hudAnchorX = computeAnchorFromCanonical(this.hudX, HUD_REF_WIDTH);
        this.hudAnchorY = computeAnchorFromCanonical(this.hudY, HUD_REF_HEIGHT);
        this.hasRenderedHudPos = false;
        if (this.hudScale != null) {
            this.hudScale.resetToDefaultSilent();
        }
        MashModules.onSettingMutated();
    }

    void resetDefaultsSilent() {
        this.enabled = this.defaultEnabled;
        this.hudX = this.defaultHudX;
        this.hudY = this.defaultHudY;
        this.hudAnchorX = computeAnchorFromCanonical(this.hudX, HUD_REF_WIDTH);
        this.hudAnchorY = computeAnchorFromCanonical(this.hudY, HUD_REF_HEIGHT);
        this.hasRenderedHudPos = false;
        for (int i = 0; i < settings.size(); i++) {
            settings.get(i).resetToDefaultSilent();
        }
    }

    public void resetDefaults() {
        resetDefaultsSilent();
        MashModules.onModuleReset(this);
    }

    public JsonObject toJson() {
        JsonObject obj = new JsonObject();
        obj.addProperty("enabled", enabled);
        obj.addProperty("favorite", favorite);
        if (hudWidget) {
            obj.addProperty("x", hudX);
            obj.addProperty("y", hudY);
            obj.addProperty("ax", hudAnchorX);
            obj.addProperty("ay", hudAnchorY);
        }
        JsonObject cfg = new JsonObject();
        for (int i = 0; i < settings.size(); i++) {
            settings.get(i).writeJson(cfg);
        }
        obj.add("settings", cfg);
        return obj;
    }

    public void fromJson(JsonObject obj) {
        if (obj == null) {
            return;
        }
        this.enabled = readJsonBool(obj, "enabled", this.enabled);
        this.favorite = readJsonBool(obj, "favorite", this.favorite);
        if (hudWidget) {
            this.hudX = readJsonClampedFloat(obj, "x", this.hudX, 0.0F, 3840.0F);
            this.hudY = readJsonClampedFloat(obj, "y", this.hudY, 0.0F, 2160.0F);
            float derivedAx = computeAnchorFromCanonical(this.hudX, HUD_REF_WIDTH);
            float derivedAy = computeAnchorFromCanonical(this.hudY, HUD_REF_HEIGHT);
            Double rawAx = MashSetting.readStrictJsonDouble(obj.get("ax"));
            Double rawAy = MashSetting.readStrictJsonDouble(obj.get("ay"));
            if (rawAx != null && rawAy != null) {
                float parsedAx = (float) Math.max(0.0D, Math.min(1.0D, rawAx.doubleValue()));
                float parsedAy = (float) Math.max(0.0D, Math.min(1.0D, rawAy.doubleValue()));
                // Respecte les modifications externes de x/y par le Launcher si ax/ay n'ont pas été mis à jour
                boolean syncedWithXY = Math.abs(parsedAx * HUD_REF_WIDTH - this.hudX) <= 1.5F
                        && Math.abs(parsedAy * HUD_REF_HEIGHT - this.hudY) <= 1.5F;
                this.hudAnchorX = syncedWithXY ? parsedAx : derivedAx;
                this.hudAnchorY = syncedWithXY ? parsedAy : derivedAy;
            } else {
                this.hudAnchorX = derivedAx;
                this.hudAnchorY = derivedAy;
            }
            this.hasRenderedHudPos = false;
        }
        JsonElement cfgEl = obj.get("settings");
        if (cfgEl != null && cfgEl.isJsonObject()) {
            JsonObject cfg = cfgEl.getAsJsonObject();
            boolean legacyHudFormat = hudWidget && !cfg.has("hud_use_global");
            for (int i = 0; i < settings.size(); i++) {
                settings.get(i).readJson(cfg);
            }
            // Migration rétro-compatible unique de l'ancien défaut 5.5px vers le nouveau défaut 4.0px
            if (legacyHudFormat && this.hudCornerRadius != null
                    && Math.abs(this.hudCornerRadius.get() - 5.5F) < 0.01F) {
                this.hudCornerRadius.setSilent(4.0F);
            }
        }
    }

    private static boolean readJsonBool(JsonObject obj, String key, boolean fallback) {
        Boolean parsed = MashSetting.readStrictJsonBoolean(obj.get(key));
        return parsed != null ? parsed.booleanValue() : fallback;
    }

    private static float readJsonClampedFloat(JsonObject obj, String key, float fallback, float min, float max) {
        Double parsed = MashSetting.readStrictJsonDouble(obj.get(key));
        if (parsed != null) {
            double d = parsed.doubleValue();
            double clamped = d < (double) min ? (double) min : (d > (double) max ? (double) max : d);
            float f = (float) clamped;
            if (Float.isFinite(f)) {
                return f;
            }
        }
        return fallback;
    }

    private static String stripCategoryPrefix(String id) {
        if (id == null) {
            return "";
        }
        int idx = id.indexOf('_');
        return (idx >= 0 && idx + 1 < id.length()) ? id.substring(idx + 1) : id;
    }

    private static String humanizeIdFallback(String id) {
        String base = stripCategoryPrefix(id).replace('_', ' ').trim();
        if (base.isEmpty()) {
            return "Module";
        }
        return Character.toUpperCase(base.charAt(0)) + base.substring(1);
    }

    static String removeSpaces(String s) {
        if (s == null || s.isEmpty() || s.indexOf(' ') < 0) {
            return s != null ? s : "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != ' ') {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    static String[] splitWords(String normalized) {
        if (normalized == null || normalized.isEmpty()) {
            return EMPTY_STRINGS;
        }
        return normalized.split(" ");
    }

    /**
     * Normalise une chaîne de recherche FR/EN :
     * - minuscules + retrait des accents français (é->e, œ->oe, ç->c...)
     * - harmonisation orthographique UK -> US (armour->armor, colour->color, centre->center...)
     * - ponctuation/séparateurs convertis en espaces uniques.
     */
    public static String normalizeSearch(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String folded = stripAccents(input);
        StringBuilder sb = new StringBuilder(folded.length());
        boolean prevSpace = true;
        for (int i = 0; i < folded.length(); i++) {
            char c = folded.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                prevSpace = false;
            } else if (!prevSpace) {
                sb.append(' ');
                prevSpace = true;
            }
        }
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == ' ') {
            sb.setLength(len - 1);
        }
        String clean = sb.toString();
        if (clean.isEmpty()) {
            return "";
        }
        for (int i = 0; i < UK_US_SPELLINGS.length; i++) {
            clean = replaceLiteralFast(clean, UK_US_SPELLINGS[i][0], UK_US_SPELLINGS[i][1]);
        }
        return clean;
    }

    private static String replaceLiteralFast(String src, String target, String replacement) {
        int idx = src.indexOf(target);
        if (idx < 0) {
            return src;
        }
        int targetLen = target.length();
        StringBuilder sb = new StringBuilder(src.length() + 8);
        int pos = 0;
        do {
            sb.append(src, pos, idx).append(replacement);
            pos = idx + targetLen;
            idx = src.indexOf(target, pos);
        } while (idx >= 0);
        sb.append(src, pos, src.length());
        return sb.toString();
    }

    public static String stripAccents(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 4);
        for (int i = 0; i < input.length(); i++) {
            char c = Character.toLowerCase(input.charAt(i));
            switch (c) {
                case 'à': case 'â': case 'ä': case 'á': sb.append('a'); break;
                case 'é': case 'è': case 'ê': case 'ë': sb.append('e'); break;
                case 'î': case 'ï': case 'í': sb.append('i'); break;
                case 'ô': case 'ö': case 'ó': sb.append('o'); break;
                case 'ù': case 'û': case 'ü': case 'ú': sb.append('u'); break;
                case 'ç': sb.append('c'); break;
                case 'œ': sb.append("oe"); break;
                case 'æ': sb.append("ae"); break;
                default: sb.append(c); break;
            }
        }
        return sb.toString();
    }
}
