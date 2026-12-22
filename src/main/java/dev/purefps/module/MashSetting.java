package dev.purefps.module;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import dev.purefps.client.ui.NanoUiRenderer;
import dev.purefps.config.PureFPSConfig;
import org.lwjgl.input.Keyboard;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Sous-paramètres typés MashClient 4.0 (clic droit sur n'importe quel module dans le menu RSHIFT) :
 * - BooleanSetting (interrupteur ON/OFF)
 * - NumberSetting (curseur continu ou entier avec min, max, pas, unité)
 * - ModeSetting (sélecteur multi-options)
 * - ColorSetting (sélecteur HSB + Opacité + Mode Chroma arc-en-ciel)
 * - KeybindSetting (touche clavier ou bouton souris configurable)
 */
public abstract class MashSetting {

    protected final String id;
    protected final String name;
    protected final String description;

    protected MashSetting(String id, String name, String description) {
        this.id = id != null ? id : "";
        this.name = name != null ? name : "";
        this.description = description != null ? description : "";
    }

    public String getId() {
        return id;
    }

    public String getName() {
        return PureFPSConfig.isEnglish()
                ? MashEnglishCatalog.translateSettingName(id, name)
                : name;
    }

    public String getDescription() {
        return PureFPSConfig.isEnglish()
                ? MashEnglishCatalog.translateSettingDesc(id, description)
                : description;
    }

    public abstract void resetToDefault();

    public abstract boolean isDefault();

    abstract boolean resetToDefaultSilent();

    public abstract void writeJson(JsonObject out);

    public abstract void readJson(JsonObject in);

    static Boolean readStrictJsonBoolean(JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (prim.isBoolean()) {
            return Boolean.valueOf(prim.getAsBoolean());
        }
        if (prim.isString()) {
            String s = prim.getAsString().trim();
            if ("true".equalsIgnoreCase(s)) {
                return Boolean.TRUE;
            }
            if ("false".equalsIgnoreCase(s)) {
                return Boolean.FALSE;
            }
        }
        return null;
    }

    static Double readStrictJsonDouble(JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) {
            return null;
        }
        JsonPrimitive prim = el.getAsJsonPrimitive();
        if (!prim.isNumber()) {
            return null;
        }
        try {
            double d = prim.getAsDouble();
            return Double.isFinite(d) ? Double.valueOf(d) : null;
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    static Integer readStrictJsonInt(JsonElement el) {
        Double dObj = readStrictJsonDouble(el);
        if (dObj == null) {
            return null;
        }
        double d = dObj.doubleValue();
        if (d >= (double) Integer.MIN_VALUE && d <= (double) Integer.MAX_VALUE && d == Math.rint(d)) {
            return Integer.valueOf((int) d);
        }
        return null;
    }

    public static final class BooleanSetting extends MashSetting {
        private final boolean defaultValue;
        private boolean value;

        public BooleanSetting(String id, String name, String description, boolean defaultValue) {
            super(id, name, description);
            this.defaultValue = defaultValue;
            this.value = defaultValue;
        }

        public boolean get() {
            return value;
        }

        public boolean getDefault() {
            return defaultValue;
        }

        public void set(boolean v) {
            if (this.value != v) {
                this.value = v;
                MashModules.onSettingMutated();
            }
        }

        public void toggle() {
            set(!this.value);
        }

        public void setSilent(boolean v) {
            this.value = v;
        }

        @Override
        public void resetToDefault() {
            set(this.defaultValue);
        }

        @Override
        public boolean isDefault() {
            return this.value == this.defaultValue;
        }

        @Override
        boolean resetToDefaultSilent() {
            if (this.value != this.defaultValue) {
                this.value = this.defaultValue;
                return true;
            }
            return false;
        }

        @Override
        public void writeJson(JsonObject out) {
            if (out == null || id.isEmpty()) {
                return;
            }
            out.addProperty(id, value);
        }

        @Override
        public void readJson(JsonObject in) {
            if (in == null) {
                return;
            }
            Boolean parsed = readStrictJsonBoolean(in.get(id));
            if (parsed != null) {
                this.value = parsed.booleanValue();
            }
        }
    }

    public static final class NumberSetting extends MashSetting {
        private final float min;
        private final float max;
        private final float step;
        private final float defaultValue;
        private final String suffix;
        private float value;
        private float cachedFmtVal = Float.NaN;
        private boolean cachedFmtEn = false;
        private String cachedFmtStr = null;

        public NumberSetting(String id, String name, String description, float defaultValue, float min, float max, float step, String suffix) {
            super(id, name, description);
            float safeMin = Float.isFinite(min) ? min : 0.0F;
            float safeMax = Float.isFinite(max) ? max : (safeMin + 1.0F);
            this.min = safeMin;
            this.max = Math.max(safeMin + 0.0001F, safeMax);
            this.step = (Float.isFinite(step) && step > 0.0F) ? step : 0.01F;
            this.suffix = suffix != null ? suffix : "";
            float safeDef = Float.isFinite(defaultValue) ? defaultValue : safeMin;
            this.defaultValue = snapAndClamp(safeDef, safeMin);
            this.value = this.defaultValue;
        }

        public float get() {
            return value;
        }

        public float getDefault() {
            return defaultValue;
        }

        public int getInt() {
            return Math.round(value);
        }

        public float getMin() {
            return min;
        }

        public float getMax() {
            return max;
        }

        public float getStep() {
            return step;
        }

        public float getFraction() {
            float span = max - min;
            if (!(span > 0.0F) || !Float.isFinite(span)) {
                return 0.0F;
            }
            return NanoUiRenderer.clamp01((value - min) / span);
        }

        public void setFraction(float frac) {
            if (!Float.isFinite(frac)) {
                return;
            }
            set(min + NanoUiRenderer.clamp01(frac) * (max - min));
        }

        public void setValue(float raw) {
            set(raw);
        }

        public void set(float raw) {
            if (!Float.isFinite(raw)) {
                return;
            }
            float snapped = snapAndClamp(raw, this.defaultValue);
            float eps = Math.min(0.0001F, this.step * 0.1F);
            if (Float.compare(this.value, snapped) != 0 && Math.abs(this.value - snapped) > eps) {
                this.value = snapped;
                MashModules.onSettingMutated();
            }
        }

        public void setSilent(float raw) {
            if (Float.isFinite(raw)) {
                this.value = snapAndClamp(raw, this.defaultValue);
            }
        }

        private float snapAndClamp(float raw, float fallback) {
            if (!Float.isFinite(raw)) {
                return fallback;
            }
            double c = raw < min ? min : (raw > max ? max : raw);
            double steps = Math.floor(((c - (double) min) / (double) step) + 0.5D);
            double snapped = (double) min + steps * (double) step;
            float s = (float) snapped;
            if (!Float.isFinite(s)) {
                s = (float) c;
            }
            if (s < min) {
                return min;
            }
            if (s > max) {
                return max;
            }
            return s == 0.0F ? 0.0F : s;
        }

        public String formatValue() {
            boolean en = PureFPSConfig.isEnglish();
            if (cachedFmtStr != null && cachedFmtVal == value && cachedFmtEn == en) {
                return cachedFmtStr;
            }
            String sfx = (" cœurs".equals(suffix) && en) ? " hearts" : suffix;
            String formatted;
            if (step >= 0.99F) {
                formatted = Math.round(value) + sfx;
            } else if (step >= 0.09F) {
                formatted = String.format(Locale.US, "%.1f", value) + sfx;
            } else {
                formatted = String.format(Locale.US, "%.2f", value) + sfx;
            }
            cachedFmtVal = value;
            cachedFmtEn = en;
            cachedFmtStr = formatted;
            return formatted;
        }

        @Override
        public void resetToDefault() {
            set(this.defaultValue);
        }

        @Override
        public boolean isDefault() {
            float eps = Math.min(0.0001F, this.step * 0.1F);
            return Math.abs(this.value - this.defaultValue) <= eps;
        }

        @Override
        boolean resetToDefaultSilent() {
            float eps = Math.min(0.0001F, this.step * 0.1F);
            if (Float.compare(this.value, this.defaultValue) != 0 && Math.abs(this.value - this.defaultValue) > eps) {
                this.value = this.defaultValue;
                return true;
            }
            this.value = this.defaultValue;
            return false;
        }

        @Override
        public void writeJson(JsonObject out) {
            if (out == null || id.isEmpty()) {
                return;
            }
            out.addProperty(id, value);
        }

        @Override
        public void readJson(JsonObject in) {
            if (in == null) {
                return;
            }
            Double parsed = readStrictJsonDouble(in.get(id));
            if (parsed != null) {
                double d = parsed.doubleValue();
                double clamped = d < (double) min ? (double) min : (d > (double) max ? (double) max : d);
                this.value = snapAndClamp((float) clamped, this.defaultValue);
            }
        }
    }

    public static final class ModeSetting extends MashSetting {
        private final String[] options;
        private final int defaultIndex;
        private int index;

        public ModeSetting(String id, String name, String description, int defaultIndex, String... options) {
            super(id, name, description);
            this.options = sanitizeOptions(options);
            this.defaultIndex = NanoUiRenderer.clamp(defaultIndex, 0, this.options.length - 1);
            this.index = this.defaultIndex;
        }

        private static String[] sanitizeOptions(String[] raw) {
            if (raw == null || raw.length == 0) {
                return new String[]{"Standard"};
            }
            List<String> clean = new ArrayList<>(raw.length);
            for (int i = 0; i < raw.length; i++) {
                String opt = raw[i];
                if (opt != null && !opt.isEmpty()) {
                    clean.add(opt);
                }
            }
            if (clean.isEmpty()) {
                return new String[]{"Standard"};
            }
            return clean.toArray(new String[clean.size()]);
        }

        public int getIndex() {
            return index;
        }

        public int getDefaultIndex() {
            return defaultIndex;
        }

        public int getOptionCount() {
            return options.length;
        }

        public String getRawMode() {
            return options[NanoUiRenderer.clamp(index, 0, options.length - 1)];
        }

        public String getMode() {
            String raw = getRawMode();
            return PureFPSConfig.isEnglish()
                    ? MashEnglishCatalog.translateModeOption(raw)
                    : raw;
        }

        public String[] getOptions() {
            return options.clone();
        }

        public void setIndex(int idx) {
            if (idx < 0 || idx >= options.length) {
                return;
            }
            if (this.index != idx) {
                this.index = idx;
                MashModules.onSettingMutated();
            }
        }

        public void setIndexSilent(int idx) {
            if (idx >= 0 && idx < options.length) {
                this.index = idx;
            }
        }

        public boolean setMode(String mode) {
            int found = findModeIndex(mode);
            if (found < 0) {
                return false;
            }
            setIndex(found);
            return true;
        }

        public boolean setModeSilent(String mode) {
            int found = findModeIndex(mode);
            if (found < 0) {
                return false;
            }
            this.index = found;
            return true;
        }

        private int findModeIndex(String mode) {
            if (mode == null) {
                return -1;
            }
            String trimmed = mode.trim();
            if (trimmed.isEmpty()) {
                return -1;
            }
            for (int i = 0; i < options.length; i++) {
                if (options[i].equalsIgnoreCase(trimmed)
                        || MashEnglishCatalog.translateModeOption(options[i]).equalsIgnoreCase(trimmed)) {
                    return i;
                }
            }
            return -1;
        }

        public void cycleNext() {
            setIndex((index + 1) % options.length);
        }

        public void cyclePrev() {
            setIndex((index - 1 + options.length) % options.length);
        }

        @Override
        public void resetToDefault() {
            setIndex(this.defaultIndex);
        }

        @Override
        public boolean isDefault() {
            return this.index == this.defaultIndex;
        }

        @Override
        boolean resetToDefaultSilent() {
            if (this.index != this.defaultIndex) {
                this.index = this.defaultIndex;
                return true;
            }
            return false;
        }

        @Override
        public void writeJson(JsonObject out) {
            if (out == null || id.isEmpty()) {
                return;
            }
            out.addProperty(id, index);
        }

        @Override
        public void readJson(JsonObject in) {
            if (in == null) {
                return;
            }
            JsonElement el = in.get(id);
            if (el == null || !el.isJsonPrimitive()) {
                return;
            }
            JsonPrimitive prim = el.getAsJsonPrimitive();
            if (prim.isNumber()) {
                Integer parsed = readStrictJsonInt(el);
                if (parsed != null) {
                    setIndexSilent(parsed.intValue());
                }
            } else if (prim.isString()) {
                setModeSilent(prim.getAsString());
            }
        }
    }

    public static final class ColorSetting extends MashSetting {
        private static final ThreadLocal<float[]> HSB_SCRATCH = ThreadLocal.withInitial(() -> new float[3]);

        private final int defaultArgb;
        private final boolean defaultChroma;
        private int argb;
        private boolean chroma;
        private float hue;
        private float saturation;
        private float brightness;

        public ColorSetting(String id, String name, String description, int defaultArgb, boolean defaultChroma) {
            super(id, name, description);
            this.defaultArgb = defaultArgb;
            this.defaultChroma = defaultChroma;
            setSilent(defaultArgb, defaultChroma);
        }

        public int getRawArgb() {
            return argb;
        }

        public int getDefaultArgb() {
            return defaultArgb;
        }

        public boolean isChroma() {
            return chroma;
        }

        public boolean isDefaultChroma() {
            return defaultChroma;
        }

        public float getHue() {
            return hue;
        }

        public float getSaturation() {
            return saturation;
        }

        public float getBrightness() {
            return brightness;
        }

        public int getAlpha() {
            return (argb >>> 24) & 0xFF;
        }

        public int resolveArgb(long nowMs, int phaseOffsetMs) {
            if (!chroma) {
                return argb;
            }
            float h = Math.floorMod(nowMs + (long) phaseOffsetMs, 3600L) / 3600.0F;
            int rgb = Color.HSBtoRGB(h, 0.78F, 0.98F) & 0x00FFFFFF;
            return (argb & 0xFF000000) | rgb;
        }

        public void setChroma(boolean c) {
            if (this.chroma != c) {
                this.chroma = c;
                MashModules.onSettingMutated();
            }
        }

        public void setHsbAndAlpha(float h, float s, float b, int alpha) {
            this.hue = clamp01WithFallback(h, this.hue);
            this.saturation = clamp01WithFallback(s, this.saturation);
            this.brightness = clamp01WithFallback(b, this.brightness);
            int next = NanoUiRenderer.withAlpha(Color.HSBtoRGB(this.hue, this.saturation, this.brightness), alpha);
            if (this.argb != next) {
                this.argb = next;
                MashModules.onSettingMutated();
            }
        }

        public void setArgb(int nextArgb) {
            if (this.argb != nextArgb) {
                syncHsbFromArgb(nextArgb);
                MashModules.onSettingMutated();
            }
        }

        public void setArgbSilent(int nextArgb) {
            syncHsbFromArgb(nextArgb);
        }

        public void setRgb(int rgb) {
            setArgb((this.argb & 0xFF000000) | (rgb & 0x00FFFFFF));
        }

        public void setAlpha(int alpha) {
            setArgb(NanoUiRenderer.withAlpha(this.argb, alpha));
        }

        public boolean setFromHex(String hex) {
            Integer parsed = parseColorHex(hex);
            if (parsed == null) {
                return false;
            }
            setArgb(parsed.intValue());
            return true;
        }

        public static Integer parseColorHex(String raw) {
            if (raw == null) {
                return null;
            }
            String s = raw.trim();
            if (s.startsWith("#")) {
                s = s.substring(1);
            } else if (s.startsWith("0x") || s.startsWith("0X")) {
                s = s.substring(2);
            }
            int len = s.length();
            if (len != 6 && len != 8) {
                return null;
            }
            long acc = 0L;
            for (int i = 0; i < len; i++) {
                int digit = Character.digit(s.charAt(i), 16);
                if (digit < 0) {
                    return null;
                }
                acc = (acc << 4) | (long) digit;
            }
            if (len == 6) {
                acc |= 0xFF000000L;
            }
            return Integer.valueOf((int) acc);
        }

        private void setSilent(int c, boolean ch) {
            this.chroma = ch;
            syncHsbFromArgb(c);
        }

        private void syncHsbFromArgb(int c) {
            this.argb = c;
            float[] hsb = Color.RGBtoHSB((c >>> 16) & 0xFF, (c >>> 8) & 0xFF, c & 0xFF, HSB_SCRATCH.get());
            this.hue = hsb[0];
            this.saturation = hsb[1];
            this.brightness = hsb[2];
        }

        private static float clamp01WithFallback(float v, float fallback) {
            return Float.isFinite(v) ? NanoUiRenderer.clamp01(v) : NanoUiRenderer.clamp01(fallback);
        }

        @Override
        public void resetToDefault() {
            if (resetToDefaultSilent()) {
                MashModules.onSettingMutated();
            }
        }

        @Override
        public boolean isDefault() {
            return this.argb == this.defaultArgb && this.chroma == this.defaultChroma;
        }

        @Override
        boolean resetToDefaultSilent() {
            boolean changed = this.argb != this.defaultArgb || this.chroma != this.defaultChroma;
            setSilent(defaultArgb, defaultChroma);
            return changed;
        }

        @Override
        public void writeJson(JsonObject out) {
            if (out == null || id.isEmpty()) {
                return;
            }
            out.addProperty(id, argb);
            out.addProperty(id + "_chroma", chroma);
        }

        @Override
        public void readJson(JsonObject in) {
            if (in == null) {
                return;
            }
            JsonElement el = in.get(id);
            if (el != null && el.isJsonPrimitive()) {
                JsonPrimitive prim = el.getAsJsonPrimitive();
                if (prim.isNumber()) {
                    Double dObj = readStrictJsonDouble(el);
                    if (dObj != null) {
                        double d = dObj.doubleValue();
                        if (d == Math.rint(d) && d >= (double) Integer.MIN_VALUE && d <= 4294967295.0D) {
                            syncHsbFromArgb((int) ((long) d & 0xFFFFFFFFL));
                        }
                    }
                } else if (prim.isString()) {
                    Integer parsed = parseColorHex(prim.getAsString());
                    if (parsed != null) {
                        syncHsbFromArgb(parsed.intValue());
                    }
                }
            }
            Boolean ch = readStrictJsonBoolean(in.get(id + "_chroma"));
            if (ch != null) {
                this.chroma = ch.booleanValue();
            }
        }
    }

    public static final class KeybindSetting extends MashSetting {
        public static final int UNBOUND = 0;
        private static final int MAX_KEYBOARD_KEYCODE = 255;
        private static final int MIN_MOUSE_KEYCODE = -100;
        private static final int MAX_MOUSE_KEYCODE = -85;

        private final int defaultKeyCode;
        private int keyCode; // 0 = Aucun, 1..255 = LWJGL Keyboard, -100..-85 = Bouton souris (-100 + btn)

        public KeybindSetting(String id, String name, String description, int defaultKeyCode) {
            super(id, name, description);
            this.defaultKeyCode = isValidKeyCode(defaultKeyCode) ? defaultKeyCode : UNBOUND;
            this.keyCode = this.defaultKeyCode;
        }

        public static boolean isValidKeyCode(int code) {
            return code == UNBOUND
                    || (code > 0 && code <= MAX_KEYBOARD_KEYCODE)
                    || (code >= MIN_MOUSE_KEYCODE && code <= MAX_MOUSE_KEYCODE);
        }

        public int getKeyCode() {
            return keyCode;
        }

        public int getDefaultKeyCode() {
            return defaultKeyCode;
        }

        public void setKeyCode(int code) {
            if (!isValidKeyCode(code)) {
                return;
            }
            if (this.keyCode != code) {
                this.keyCode = code;
                MashModules.onSettingMutated();
            }
        }

        public void setKeyCodeSilent(int code) {
            if (isValidKeyCode(code)) {
                this.keyCode = code;
            }
        }

        public String getDisplayString() {
            boolean en = PureFPSConfig.isEnglish();
            if (keyCode == UNBOUND) {
                return en ? "NONE" : "AUCUNE";
            }
            if (keyCode >= MIN_MOUSE_KEYCODE && keyCode <= MAX_MOUSE_KEYCODE) {
                int mouseBtn = keyCode + 100;
                return (en ? "MOUSE " : "SOURIS ") + (mouseBtn + 1);
            }
            if (keyCode > 0 && keyCode <= MAX_KEYBOARD_KEYCODE) {
                try {
                    String name = Keyboard.getKeyName(keyCode);
                    return (name != null && !name.isEmpty()) ? name.toUpperCase(Locale.ROOT) : ("KEY " + keyCode);
                } catch (Exception | LinkageError ignored) {
                    return "KEY " + keyCode;
                }
            }
            return en ? "NONE" : "AUCUNE";
        }

        @Override
        public void resetToDefault() {
            setKeyCode(this.defaultKeyCode);
        }

        @Override
        public boolean isDefault() {
            return this.keyCode == this.defaultKeyCode;
        }

        @Override
        boolean resetToDefaultSilent() {
            if (this.keyCode != this.defaultKeyCode) {
                this.keyCode = this.defaultKeyCode;
                return true;
            }
            return false;
        }

        @Override
        public void writeJson(JsonObject out) {
            if (out == null || id.isEmpty()) {
                return;
            }
            out.addProperty(id, keyCode);
        }

        @Override
        public void readJson(JsonObject in) {
            if (in == null) {
                return;
            }
            Integer parsed = readStrictJsonInt(in.get(id));
            if (parsed != null && isValidKeyCode(parsed.intValue())) {
                this.keyCode = parsed.intValue();
            }
        }
    }
}
