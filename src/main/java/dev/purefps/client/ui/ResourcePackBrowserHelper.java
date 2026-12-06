package dev.purefps.client.ui;

import dev.purefps.module.MashModule;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.ResourcePackListEntry;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.util.EnumChatFormatting;

import java.io.File;
import java.io.FileFilter;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Navigation par sous-dossiers et recherche temps-réel dans le dossier {@code resourcepacks/} :
 * - Explore récursivement les sous-dossiers d'organisation (ex: "PvP 16x", "BedWars") jusqu'à 3 niveaux.
 * - Normalise les noms et descriptions de packs (sans codes couleurs § ni accents) pour le filtrage instantané.
 */
public final class ResourcePackBrowserHelper {

    private static final int MAX_SUBFOLDER_DEPTH = 3;
    private static Field entryFileField;
    private static boolean entryFileFieldResolved = false;

    private ResourcePackBrowserHelper() {
    }

    public static File[] collectPackFilesRecursively(File rootDir, FileFilter vanillaPackFilter) {
        if (rootDir != null && !rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rootDir.mkdirs();
        }
        List<File> collected = new ArrayList<>();
        java.util.Set<String> seenNames = new java.util.HashSet<>();
        if (rootDir != null && rootDir.isDirectory()) {
            scanDirectory(rootDir, vanillaPackFilter, 0, collected, seenNames);
        }
        File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();
        if (fallbackRoot != null && fallbackRoot.isDirectory() && (rootDir == null || !isSameDirectory(rootDir, fallbackRoot))) {
            scanDirectory(fallbackRoot, vanillaPackFilter, 0, collected, seenNames);
        }
        return collected.toArray(new File[0]);
    }

    public static File resolveDefaultMinecraftResourcePacksDir() {
        String appdata = System.getenv("APPDATA");
        if (appdata != null && !appdata.trim().isEmpty()) {
            File std = new File(new File(appdata.trim(), ".minecraft"), "resourcepacks");
            if (std.isDirectory()) {
                return std;
            }
        }
        return null;
    }

    public static void openFolderInFileManager(File dir) {
        if (dir == null) {
            return;
        }
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String absPath = dir.getAbsolutePath();
        String os = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT);
        try {
            if (os.contains("win")) {
                String sysRoot = System.getenv("SystemRoot");
                if (sysRoot == null || sysRoot.trim().isEmpty()) {
                    sysRoot = System.getenv("WINDIR");
                }
                if (sysRoot == null || sysRoot.trim().isEmpty()) {
                    sysRoot = "C:\\Windows";
                }
                File explorer = new File(sysRoot.trim(), "explorer.exe");
                String explorerCmd = explorer.isFile() ? explorer.getAbsolutePath() : "C:\\Windows\\explorer.exe";
                new ProcessBuilder(explorerCmd, absPath).start();
                return;
            }
            if (java.awt.Desktop.isDesktopSupported()) {
                java.awt.Desktop.getDesktop().open(dir);
                return;
            }
        } catch (Exception | LinkageError ignored) {
        }
        try {
            org.lwjgl.Sys.openURL(dir.toURI().toString());
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void scanDirectory(File dir, FileFilter packFilter, int depth, List<File> out, java.util.Set<String> seenNames) {
        File[] children = dir.listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, Comparator.comparing(f -> f.getName().toLowerCase(java.util.Locale.ROOT)));
        for (File child : children) {
            if (packFilter != null && packFilter.accept(child)) {
                String key = child.getName().toLowerCase(java.util.Locale.ROOT);
                if (seenNames.add(key)) {
                    out.add(child);
                }
            } else if (depth < MAX_SUBFOLDER_DEPTH && isNavigableSubfolder(child)) {
                scanDirectory(child, packFilter, depth + 1, out, seenNames);
            }
        }
    }

    public static boolean isNavigableSubfolder(File file) {
        if (file == null || !file.isDirectory() || file.isHidden()) {
            return false;
        }
        String name = file.getName();
        if (name.startsWith(".")) {
            return false;
        }
        // Un dossier contenant pack.mcmeta est un Resource Pack décompressé, pas un sous-dossier de rangement
        return !new File(file, "pack.mcmeta").isFile();
    }

    public static List<File> listSubfolders(File currentDir) {
        List<File> folders = new ArrayList<>();
        if (currentDir == null || !currentDir.isDirectory()) {
            return folders;
        }
        File[] children = currentDir.listFiles();
        if (children == null) {
            return folders;
        }
        for (File child : children) {
            if (isNavigableSubfolder(child)) {
                folders.add(child);
            }
        }
        folders.sort(Comparator.comparing(f -> f.getName().toLowerCase(java.util.Locale.ROOT)));
        return folders;
    }

    public static File getEntryFile(ResourcePackRepository.Entry entry) {
        if (entry == null) {
            return null;
        }
        if (!entryFileFieldResolved) {
            entryFileFieldResolved = true;
            for (Field f : ResourcePackRepository.Entry.class.getDeclaredFields()) {
                if (f.getType() == File.class) {
                    f.setAccessible(true);
                    entryFileField = f;
                    break;
                }
            }
        }
        if (entryFileField != null) {
            try {
                return (File) entryFileField.get(entry);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return null;
    }

    public static boolean isSameDirectory(File a, File b) {
        if (a == null || b == null) {
            return false;
        }
        try {
            return a.getCanonicalFile().equals(b.getCanonicalFile());
        } catch (Exception | LinkageError ignored) {
            return a.getAbsoluteFile().equals(b.getAbsoluteFile());
        }
    }

    public static boolean isInsideDirectory(File file, File folder) {
        if (file == null || folder == null) {
            return false;
        }
        try {
            String fp = file.getCanonicalPath();
            String dp = folder.getCanonicalPath();
            if (!dp.endsWith(File.separator)) {
                dp = dp + File.separator;
            }
            return fp.startsWith(dp);
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    public static boolean matchesSearch(String packName, String packDescription, File packFile, String rawQuery) {
        String normQ = MashModule.normalizeSearch(rawQuery);
        if (normQ.isEmpty()) {
            return true;
        }
        String cleanName = MashModule.normalizeSearch(stripFormatting(packName));
        String cleanDesc = MashModule.normalizeSearch(stripFormatting(packDescription));
        String folderName = (packFile != null && packFile.getParentFile() != null)
                ? MashModule.normalizeSearch(packFile.getParentFile().getName())
                : "";
        String haystack = cleanName + " " + cleanDesc + " " + folderName;
        for (String token : normQ.split(" ")) {
            if (!token.isEmpty() && !haystack.contains(token)) {
                return false;
            }
        }
        return true;
    }

    public static String stripFormatting(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String stripped = EnumChatFormatting.getTextWithoutFormattingCodes(text);
        return stripped != null ? stripped : text;
    }

    /**
     * Entrée de dossier navigable dans l'écran Resource Packs de Minecraft 1.8.9.
     */
    public static final class FolderEntry extends ResourcePackListEntry {

        private final File targetFolder;
        private final boolean parentLink;
        private final int packCount;
        private final Runnable onNavigate;

        public FolderEntry(
                GuiScreenResourcePacks screen,
                File targetFolder,
                boolean parentLink,
                int packCount,
                Runnable onNavigate
        ) {
            super(screen);
            this.targetFolder = targetFolder;
            this.parentLink = parentLink;
            this.packCount = packCount;
            this.onNavigate = onNavigate;
        }

        public File getTargetFolder() {
            return targetFolder;
        }

        @Override
        public void drawEntry(int slotIndex, int x, int y, int listWidth, int slotHeight, int mouseX, int mouseY, boolean isSelected) {
            boolean hovered = mouseX >= x && mouseX <= x + listWidth && mouseY >= y && mouseY <= y + slotHeight;
            int bg = hovered ? 0x4422293A : 0x24141824;
            Gui.drawRect(x, y, x + listWidth - 6, y + 32, bg);

            // Icône dossier minimaliste (32x32)
            int iconBg = hovered ? 0xFF23293A : 0xFF171B26;
            int tabCol = parentLink ? 0xFF94A3B8 : 0xFFF5B85C;
            int bodyCol = parentLink ? 0xFFCBD5E1 : 0xFFE5A23C;
            Gui.drawRect(x + 1, y + 1, x + 31, y + 31, iconBg);
            Gui.drawRect(x + 6, y + 8, x + 15, y + 11, tabCol);
            Gui.drawRect(x + 6, y + 11, x + 26, y + 24, bodyCol);
            Gui.drawRect(x + 7, y + 13, x + 25, y + 23, hovered ? 0xFFFAD38A : (parentLink ? 0xFF94A3B8 : 0xFFF5B85C));
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

            String title = func_148312_b();
            int maxW = Math.max(40, listWidth - 42);
            if (this.mc.fontRendererObj.getStringWidth(title) > maxW) {
                title = this.mc.fontRendererObj.trimStringToWidth(title, maxW - this.mc.fontRendererObj.getStringWidth("...")) + "...";
            }
            this.mc.fontRendererObj.drawStringWithShadow(title, x + 35, y + 4, hovered ? 0xFFFFDF9E : 0xFFF1F5F9);
            this.mc.fontRendererObj.drawStringWithShadow(func_148311_a(), x + 35, y + 17, 0xFF8C96AC);
        }

        @Override
        protected int func_183019_a() {
            return 1;
        }

        @Override
        protected String func_148311_a() {
            if (parentLink) {
                return "Retour au dossier supérieur";
            }
            return packCount + (packCount > 1 ? " packs disponibles" : " pack disponible");
        }

        @Override
        protected String func_148312_b() {
            if (parentLink) {
                return "\u00a7e.. \u00a77(Dossier parent)";
            }
            return targetFolder != null ? targetFolder.getName() : "";
        }

        @Override
        protected void func_148313_c() {
        }

        @Override
        protected boolean func_148310_d() {
            return false;
        }

        @Override
        public boolean mousePressed(int slotIndex, int mouseX, int mouseY, int mouseEvent, int relativeX, int relativeY) {
            if (mouseEvent == 0 && this.onNavigate != null) {
                this.onNavigate.run();
                return true;
            }
            return false;
        }
    }
}
