package dev.purefps.client.ui;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashModule;
import net.minecraft.client.gui.Gui;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.resources.ResourcePackListEntry;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.util.EnumChatFormatting;

import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Navigation par sous-dossiers et recherche temps-réel dans le dossier {@code resourcepacks/} :
 * - Explore récursivement les sous-dossiers d'organisation (ex: "PvP 16x", "BedWars") jusqu'à 3 niveaux.
 * - Normalise et confine strictement la navigation dans {@code rootDir} via {@link Path#toRealPath}
 *   (anti path-traversal {@code ..}, anti symlinks hors racine et anti boucles de symlinks).
 * - Normalise les noms et descriptions de packs (sans codes couleurs § ni accents) pour le filtrage instantané.
 */
public final class ResourcePackBrowserHelper {

    public static final int MAX_SUBFOLDER_DEPTH = 3;
    private static final int MAX_NAVIGATION_DEPTH = 16;

    private static volatile Field entryFileField;
    private static volatile boolean entryFileFieldResolved = false;

    private ResourcePackBrowserHelper() {
    }

    public static File[] collectPackFilesRecursively(File rootDir, FileFilter vanillaPackFilter) {
        return collectPackFilesRecursively(rootDir, vanillaPackFilter, true);
    }

    public static File[] collectPackFilesRecursively(File rootDir, FileFilter vanillaPackFilter, boolean includeDefaultFallback) {
        if (rootDir != null && !rootDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            rootDir.mkdirs();
        }
        List<File> collected = new ArrayList<File>();
        Set<Path> seenPackPaths = new HashSet<Path>();
        Set<Path> visitedDirs = new HashSet<Path>();
        Path canonicalRoot = resolveRealDirectory(rootDir);
        if (canonicalRoot != null) {
            scanDirectory(canonicalRoot, canonicalRoot, vanillaPackFilter, 0, collected, seenPackPaths, visitedDirs);
        }
        if (includeDefaultFallback) {
            File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();
            Path canonicalFallback = resolveRealDirectory(fallbackRoot);
            if (canonicalFallback != null && (canonicalRoot == null || !canonicalRoot.equals(canonicalFallback))) {
                scanDirectory(canonicalFallback, canonicalFallback, vanillaPackFilter, 0, collected, seenPackPaths, visitedDirs);
            }
        }
        return collected.toArray(new File[0]);
    }

    public static File resolveDefaultMinecraftResourcePacksDir() {
        String appdata = System.getenv("APPDATA");
        if (appdata != null && !appdata.trim().isEmpty()) {
            File std = new File(new File(appdata.trim(), ".minecraft"), "resourcepacks");
            Path real = resolveRealDirectory(std);
            if (real != null) {
                return real.toFile();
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
        Path realDirPath = resolveRealDirectory(dir);
        if (realDirPath == null) {
            return;
        }
        File realDir = realDirPath.toFile();
        String absPath = realDir.getAbsolutePath();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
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
                java.awt.Desktop.getDesktop().open(realDir);
                return;
            }
        } catch (Exception | LinkageError ignored) {
        }
        try {
            org.lwjgl.Sys.openURL(realDir.toURI().toString());
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void scanDirectory(
            Path dir,
            Path canonicalRoot,
            FileFilter packFilter,
            int depth,
            List<File> out,
            Set<Path> seenPackPaths,
            Set<Path> visitedDirs
    ) {
        if (dir == null || canonicalRoot == null || depth > MAX_SUBFOLDER_DEPTH) {
            return;
        }
        if (!dir.equals(canonicalRoot) && !dir.startsWith(canonicalRoot)) {
            return;
        }
        if (!visitedDirs.add(dir)) {
            return;
        }
        File[] children = dir.toFile().listFiles();
        if (children == null) {
            return;
        }
        Arrays.sort(children, Comparator.comparing(f -> f != null ? f.getName().toLowerCase(Locale.ROOT) : ""));
        for (File child : children) {
            if (child == null) {
                continue;
            }
            Path realChild = resolveRealPath(child);
            if (realChild == null) {
                continue;
            }
            // Rejette strictement tout symlink pointant hors de canonicalRoot ou revenant sur la racine
            if (!realChild.startsWith(canonicalRoot) || realChild.equals(canonicalRoot)) {
                continue;
            }
            if (packFilter != null && packFilter.accept(child)) {
                // Déduplique par chemin canonique réel afin de conserver les packs homonymes dans des sous-dossiers distincts
                if (seenPackPaths.add(realChild)) {
                    out.add(child);
                }
            } else if (depth < MAX_SUBFOLDER_DEPTH
                    && Files.isDirectory(realChild)
                    && !visitedDirs.contains(realChild)
                    && isNavigableSubfolderNameAndContent(child, realChild)) {
                scanDirectory(realChild, canonicalRoot, packFilter, depth + 1, out, seenPackPaths, visitedDirs);
            }
        }
    }

    /**
     * Normalise et résout le chemin réel d'un dossier existant via {@link Path#toRealPath}.
     * Retourne {@code null} si le dossier n'existe pas, n'est pas un répertoire ou comporte un lien brisé/cyclique.
     */
    public static File resolveCanonicalDirectory(File dir) {
        Path real = resolveRealDirectory(dir);
        return real != null ? real.toFile() : null;
    }

    /**
     * Indique si {@code currentDir} est un sous-dossier valide strictement contenu dans {@code rootDir}.
     */
    public static boolean isInSubfolder(File currentDir, File rootDir) {
        Path realRoot = resolveRealDirectory(rootDir);
        Path realCurrent = resolveRealDirectory(currentDir);
        if (realRoot == null || realCurrent == null) {
            return false;
        }
        return !realCurrent.equals(realRoot) && realCurrent.startsWith(realRoot);
    }

    /**
     * Indique s'il est possible de remonter d'un niveau depuis {@code currentDir} sans dépasser {@code rootDir}.
     */
    public static boolean canNavigateUp(File currentDir, File rootDir) {
        return isInSubfolder(currentDir, rootDir);
    }

    /**
     * Remonte d'un cran depuis {@code currentDir} en garantissant de ne jamais sortir au-dessus de {@code rootDir}.
     * Si {@code currentDir} est déjà à {@code rootDir}, invalide ou hors racine, retourne {@code rootDir} canonique.
     */
    public static File navigateUp(File currentDir, File rootDir) {
        Path realRoot = resolveRealDirectory(rootDir);
        if (realRoot == null) {
            return null;
        }
        Path realCurrent = resolveRealDirectory(currentDir);
        if (realCurrent == null || realCurrent.equals(realRoot) || !realCurrent.startsWith(realRoot)) {
            return realRoot.toFile();
        }
        Path parent = realCurrent.getParent();
        if (parent == null) {
            return realRoot.toFile();
        }
        Path realParent = resolveRealDirectory(parent.toFile());
        if (realParent != null && (realParent.equals(realRoot) || realParent.startsWith(realRoot))) {
            return realParent.toFile();
        }
        return realRoot.toFile();
    }

    /**
     * Résout de façon sûre un répertoire cible ({@code rootDir} ou sous-dossier strictement contenu dans {@code rootDir}).
     * Refuse tout segment {@code ..}, chemin absolu externe, symlink sortant de {@code rootDir} ou boucle de symlinks.
     */
    public static File resolveSafeDirectory(File targetDir, File rootDir) {
        Path realRoot = resolveRealDirectory(rootDir);
        if (realRoot == null || targetDir == null) {
            return null;
        }
        if (containsTraversalAfterRoot(targetDir, rootDir)) {
            return null;
        }
        File candidate = targetDir.isAbsolute() ? targetDir : new File(realRoot.toFile(), targetDir.getPath());
        Path realTarget = resolveRealDirectory(candidate);
        if (realTarget == null) {
            return null;
        }
        int depth = computeRelativeDepth(realRoot, realTarget);
        if (depth < 0 || depth > MAX_NAVIGATION_DEPTH) {
            return null;
        }
        return realTarget.toFile();
    }

    /**
     * Navigue vers un sous-dossier direct nommé {@code childName} depuis {@code currentDir},
     * en refusant tout séparateur de chemin, {@code ..}, nom caché, symlink hors {@code rootDir} ou boucle.
     */
    public static File navigateToSubfolder(File currentDir, File rootDir, String childName) {
        if (!isSafeDirectChildName(childName)) {
            return null;
        }
        Path realRoot = resolveRealDirectory(rootDir);
        if (realRoot == null) {
            return null;
        }
        Path realBase = (currentDir != null) ? resolveRealDirectory(currentDir) : realRoot;
        if (realBase == null || (!realBase.equals(realRoot) && !realBase.startsWith(realRoot))) {
            return null;
        }
        File child = new File(realBase.toFile(), childName);
        return validateSubfolderTarget(realBase, realRoot, child);
    }

    /**
     * Navigue vers un sous-dossier cible {@code targetDir} depuis {@code currentDir},
     * en refusant tout path-traversal ({@code ..}), chemin externe, symlink hors {@code rootDir} ou boucle vers un ancêtre.
     */
    public static File navigateToSubfolder(File currentDir, File rootDir, File targetDir) {
        if (targetDir == null) {
            return null;
        }
        Path realRoot = resolveRealDirectory(rootDir);
        if (realRoot == null) {
            return null;
        }
        Path realBase = (currentDir != null) ? resolveRealDirectory(currentDir) : realRoot;
        if (realBase == null || (!realBase.equals(realRoot) && !realBase.startsWith(realRoot))) {
            return null;
        }
        if (containsTraversalAfterRoot(targetDir, rootDir) || containsTraversalAfterRoot(targetDir, currentDir)) {
            return null;
        }
        File candidate = targetDir.isAbsolute() ? targetDir : new File(realBase.toFile(), targetDir.getPath());
        return validateSubfolderTarget(realBase, realRoot, candidate);
    }

    private static File validateSubfolderTarget(Path realBase, Path realRoot, File candidate) {
        Path realTarget = resolveRealDirectory(candidate);
        if (realTarget == null) {
            return null;
        }
        int depth = computeRelativeDepth(realRoot, realTarget);
        if (depth <= 0 || depth > MAX_NAVIGATION_DEPTH) {
            return null;
        }
        // Interdit de boucler sur le dossier courant ou l'un de ses ancêtres (ex: symlink -> parent)
        if (realBase.startsWith(realTarget)) {
            return null;
        }
        if (!isNavigableSubfolderNameAndContent(candidate, realTarget)) {
            return null;
        }
        return realTarget.toFile();
    }

    public static boolean isNavigableSubfolder(File file) {
        if (file == null) {
            return false;
        }
        Path real = resolveRealDirectory(file);
        if (real == null) {
            return false;
        }
        return isNavigableSubfolderNameAndContent(file, real);
    }

    public static boolean isNavigableSubfolder(File file, File rootDir) {
        if (file == null || rootDir == null) {
            return false;
        }
        if (containsTraversalAfterRoot(file, rootDir)) {
            return false;
        }
        Path realRoot = resolveRealDirectory(rootDir);
        Path real = resolveRealDirectory(file);
        if (realRoot == null || real == null) {
            return false;
        }
        int depth = computeRelativeDepth(realRoot, real);
        if (depth <= 0 || depth > MAX_NAVIGATION_DEPTH) {
            return false;
        }
        return isNavigableSubfolderNameAndContent(file, real);
    }

    private static boolean isNavigableSubfolderNameAndContent(File original, Path realDir) {
        if (original == null || realDir == null || original.isHidden()) {
            return false;
        }
        String name = original.getName();
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name) || name.startsWith(".")) {
            return false;
        }
        // Un dossier contenant pack.mcmeta est un Resource Pack décompressé, pas un sous-dossier de rangement
        return !Files.isRegularFile(realDir.resolve("pack.mcmeta"));
    }

    public static List<File> listSubfolders(File currentDir) {
        return listSubfolders(currentDir, currentDir);
    }

    public static List<File> listSubfolders(File currentDir, File rootDir) {
        List<File> folders = new ArrayList<>();
        Path realRoot = resolveRealDirectory(rootDir);
        Path realCurrent = resolveRealDirectory(currentDir);
        if (realRoot == null || realCurrent == null) {
            return folders;
        }
        if (!realCurrent.equals(realRoot) && !realCurrent.startsWith(realRoot)) {
            return folders;
        }
        File[] children = realCurrent.toFile().listFiles();
        if (children == null) {
            return folders;
        }
        Set<Path> seenRealDirs = new HashSet<>();
        for (File child : children) {
            if (child == null) {
                continue;
            }
            Path realChild = resolveRealDirectory(child);
            if (realChild == null) {
                continue;
            }
            int depth = computeRelativeDepth(realRoot, realChild);
            if (depth <= 0 || depth > MAX_NAVIGATION_DEPTH) {
                continue;
            }
            // Bloque tout symlink pointant vers currentDir ou l'un de ses ancêtres (boucle)
            if (realCurrent.startsWith(realChild)) {
                continue;
            }
            if (!isNavigableSubfolderNameAndContent(child, realChild)) {
                continue;
            }
            if (seenRealDirs.add(realChild)) {
                folders.add(realChild.toFile());
            }
        }
        folders.sort(Comparator.comparing(f -> f.getName().toLowerCase(Locale.ROOT)));
        return folders;
    }

    public static File getEntryFile(ResourcePackRepository.Entry entry) {
        if (entry == null) {
            return null;
        }
        if (!entryFileFieldResolved) {
            Field resolved = null;
            for (Field f : ResourcePackRepository.Entry.class.getDeclaredFields()) {
                if (f.getType() == File.class) {
                    f.setAccessible(true);
                    resolved = f;
                    break;
                }
            }
            entryFileField = resolved;
            entryFileFieldResolved = true;
        }
        Field field = entryFileField;
        if (field != null) {
            try {
                return (File) field.get(entry);
            } catch (Exception | LinkageError ignored) {
            }
        }
        return null;
    }

    public static boolean isSameDirectory(File a, File b) {
        if (a == null || b == null) {
            return false;
        }
        Path pa = resolveCanonicalPath(a);
        Path pb = resolveCanonicalPath(b);
        return pa != null && pb != null && pa.equals(pb);
    }

    public static boolean isInsideDirectory(File file, File folder) {
        if (file == null || folder == null) {
            return false;
        }
        Path realFile = resolveCanonicalPath(file);
        Path realFolder = resolveCanonicalPath(folder);
        if (realFile == null || realFolder == null) {
            return false;
        }
        return !realFile.equals(realFolder) && realFile.startsWith(realFolder);
    }

    private static Path resolveRealPath(File file) {
        if (file == null) {
            return null;
        }
        try {
            return file.toPath().toRealPath();
        } catch (IOException | InvalidPathException | SecurityException ignored) {
            return null;
        }
    }

    private static Path resolveRealDirectory(File dir) {
        Path real = resolveRealPath(dir);
        return (real != null && Files.isDirectory(real)) ? real : null;
    }

    private static Path resolveCanonicalPath(File file) {
        if (file == null) {
            return null;
        }
        Path raw;
        try {
            raw = file.toPath();
        } catch (InvalidPathException | SecurityException ignored) {
            return null;
        }
        try {
            return raw.toRealPath();
        } catch (IOException ignored) {
            // Remonte jusqu'à l'ancêtre existant le plus profond pour résoudre via toRealPath()
            // tout en rejetant en fail-closed tout lien symbolique brisé ou cyclique.
            try {
                Path probe = raw.toAbsolutePath();
                java.util.Deque<Path> suffix = new java.util.ArrayDeque<>();
                while (probe != null && !Files.exists(probe)) {
                    if (Files.isSymbolicLink(probe)) {
                        return null;
                    }
                    Path name = probe.getFileName();
                    if (name == null) {
                        return null;
                    }
                    suffix.addFirst(name);
                    probe = probe.getParent();
                }
                if (probe == null) {
                    return null;
                }
                Path resolved = probe.toRealPath();
                for (Path part : suffix) {
                    resolved = resolved.resolve(part);
                }
                return resolved.normalize();
            } catch (IOException | InvalidPathException | SecurityException ignored2) {
                return null;
            }
        }
    }

    private static int computeRelativeDepth(Path canonicalRoot, Path canonicalTarget) {
        if (canonicalRoot == null || canonicalTarget == null) {
            return -1;
        }
        if (canonicalTarget.equals(canonicalRoot)) {
            return 0;
        }
        if (!canonicalTarget.startsWith(canonicalRoot)) {
            return -1;
        }
        try {
            return canonicalRoot.relativize(canonicalTarget).getNameCount();
        } catch (IllegalArgumentException ignored) {
            return -1;
        }
    }

    private static boolean isSafeDirectChildName(String name) {
        if (name == null || name.isEmpty() || ".".equals(name) || "..".equals(name) || name.startsWith(".")) {
            return false;
        }
        for (int i = 0, len = name.length(); i < len; i++) {
            char c = name.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || c == ':') {
                return false;
            }
        }
        return true;
    }

    private static boolean containsTraversalAfterRoot(File target, File root) {
        if (target == null) {
            return true;
        }
        Path targetPath;
        try {
            targetPath = target.toPath();
        } catch (InvalidPathException ignored) {
            return true;
        }
        int startIdx = 0;
        if (root != null) {
            try {
                Path rootPath = root.toPath();
                if (targetPath.startsWith(rootPath)) {
                    startIdx = rootPath.getNameCount();
                }
            } catch (InvalidPathException ignored) {
            }
        }
        int count = targetPath.getNameCount();
        for (int i = startIdx; i < count; i++) {
            if ("..".equals(targetPath.getName(i).toString())) {
                return true;
            }
        }
        return false;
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
            this.packCount = Math.max(0, packCount);
            this.onNavigate = onNavigate;
        }

        public File getTargetFolder() {
            return targetFolder;
        }

        @Override
        public void drawEntry(int slotIndex, int x, int y, int listWidth, int slotHeight, int mouseX, int mouseY, boolean isSelected) {
            if (this.mc == null || this.mc.fontRendererObj == null) {
                return;
            }
            boolean hovered = NanoUiRenderer.inside(mouseX, mouseY, x, y, listWidth, slotHeight);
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
            if (title == null) {
                title = "";
            }
            int maxW = Math.max(40, listWidth - 42);
            if (this.mc.fontRendererObj.getStringWidth(title) > maxW) {
                int ellipsisW = this.mc.fontRendererObj.getStringWidth("...");
                title = this.mc.fontRendererObj.trimStringToWidth(title, Math.max(0, maxW - ellipsisW)) + "...";
            }
            this.mc.fontRendererObj.drawStringWithShadow(title, x + 35, y + 4, hovered ? 0xFFFFDF9E : 0xFFF1F5F9);
            String desc = func_148311_a();
            this.mc.fontRendererObj.drawStringWithShadow(desc != null ? desc : "", x + 35, y + 17, 0xFF8C96AC);
        }

        @Override
        protected int func_183019_a() {
            return 1;
        }

        @Override
        protected String func_148311_a() {
            boolean en = PureFPSConfig.isEnglish();
            if (parentLink) {
                return en ? "Return to parent folder" : "Retour au dossier sup\u00e9rieur";
            }
            if (en) {
                return packCount + (packCount == 1 ? " pack available" : " packs available");
            }
            return packCount + (packCount > 1 ? " packs disponibles" : " pack disponible");
        }

        @Override
        protected String func_148312_b() {
            if (parentLink) {
                return PureFPSConfig.isEnglish()
                        ? "\u00a7e.. \u00a77(Parent folder)"
                        : "\u00a7e.. \u00a77(Dossier parent)";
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
