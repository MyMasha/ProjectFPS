package dev.purefps.module;

import dev.purefps.config.PureFPSConfig;

public enum MashCategory {
    ALL("All", "Tous", 0xFFF5B85C),
    HUD("HUD", "HUD", 0xFF38BDF8),
    PVP("PvP", "PvP", 0xFFF87171),
    VISUAL("Visual", "Visuel", 0xFFA78BFA),
    HYPIXEL("Hypixel", "Hypixel", 0xFFFBBF24),
    WORLD("World", "Monde", 0xFF34D399),
    ENGINE("Performance", "Performance", 0xFF60A5FA);

    private final String englishName;
    private final String frenchName;
    private final int accentArgb;

    MashCategory(String englishName, String frenchName, int accentArgb) {
        this.englishName = englishName;
        this.frenchName = frenchName;
        this.accentArgb = accentArgb;
    }

    public String getEnglishName() {
        return englishName;
    }

    public String getFrenchName() {
        return frenchName;
    }

    public String getDisplayName() {
        return PureFPSConfig.isEnglish() ? englishName : frenchName;
    }

    public int getAccentArgb() {
        return accentArgb;
    }

    public boolean matchesQuery(String rawQuery) {
        String q = MashModule.normalizeSearch(rawQuery);
        if (q.isEmpty()) {
            return false;
        }
        String normEnum = MashModule.normalizeSearch(name());
        String normEn = MashModule.normalizeSearch(englishName);
        String normFr = MashModule.normalizeSearch(frenchName);
        return normEnum.contains(q) || normEn.contains(q) || normFr.contains(q);
    }

    public static MashCategory fromName(String rawName) {
        String q = MashModule.normalizeSearch(rawName);
        if (q.isEmpty()) {
            return null;
        }
        MashCategory[] values = values();
        for (int i = 0; i < values.length; i++) {
            MashCategory c = values[i];
            if (q.equals(MashModule.normalizeSearch(c.name()))
                    || q.equals(MashModule.normalizeSearch(c.englishName))
                    || q.equals(MashModule.normalizeSearch(c.frenchName))) {
                return c;
            }
        }
        return null;
    }
}
