package dev.purefps.client.ui;

import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.GlStateCache;
import dev.purefps.module.MashModule;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiScreen;
import net.minecraft.client.gui.GuiScreenResourcePacks;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.client.renderer.texture.TextureUtil;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.resources.IResourcePack;
import net.minecraft.client.resources.ResourcePackListEntry;
import net.minecraft.client.resources.ResourcePackListEntryDefault;
import net.minecraft.client.resources.ResourcePackListEntryFound;
import net.minecraft.client.resources.ResourcePackRepository;
import net.minecraft.client.resources.data.PackMetadataSection;
import net.minecraft.util.ChatAllowedCharacters;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.ResourceLocation;
import org.lwjgl.input.Keyboard;
import org.lwjgl.input.Mouse;
import org.lwjgl.opengl.GL11;

import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileFilter;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Moteur de l'écran Custom Resource Packs MashClient + navigation sécurisée par sous-dossiers :
 * - Explore récursivement les sous-dossiers d'organisation (ex: "PvP 16x", "BedWars") jusqu'à 3 niveaux.
 * - Normalise et confine strictement la navigation dans {@code rootDir} via {@link Path#toRealPath}
 *   (anti path-traversal {@code ..}, anti symlinks hors racine et anti boucles de symlinks).
 * - Rend un écran modal flottant moderne 100 % multi-thèmes (zéro fond terre Vanilla, vraies miniatures
 *   {@code pack.png} 38x38, recherche temps-réel, réordonnancement ↑/↓/×, scrollbars interactives et
 *   rechargement compatible {@code FastResourcePackReload}).
 */
public final class ResourcePackBrowserHelper {

    public static final int MAX_SUBFOLDER_DEPTH = 3;
    private static final int MAX_NAVIGATION_DEPTH = 16;

    private static volatile Field entryFileField;
    private static volatile boolean entryFileFieldResolved = false;

    private static volatile Field defaultEntryIconField;
    private static volatile boolean defaultEntryIconFieldResolved = false;

    private static String persistedSearchQuery = "";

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

    public static File resolveResourcePacksDir(Minecraft mc, File preferredDir) {
        if (preferredDir != null && preferredDir.isDirectory()) {
            return preferredDir;
        }
        if (mc != null) {
            ResourcePackRepository repo = mc.getResourcePackRepository();
            if (repo != null && repo.getDirResourcepacks() != null) {
                return repo.getDirResourcepacks();
            }
            if (mc.mcDataDir != null) {
                return new File(mc.mcDataDir, "resourcepacks");
            }
        }
        return resolveDefaultMinecraftResourcePacksDir();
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
            if (!realChild.startsWith(canonicalRoot) || realChild.equals(canonicalRoot)) {
                continue;
            }
            if (packFilter != null && packFilter.accept(child)) {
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

    public static int getPackFormatSafe(ResourcePackRepository.Entry entry) {
        if (entry == null) {
            return 1;
        }
        try {
            return entry.func_183027_f();
        } catch (Exception | LinkageError ignored) {
            return 1;
        }
    }

    public static ResourceLocation extractDefaultEntryIcon(ResourcePackListEntryDefault defaultEntry) {
        if (defaultEntry == null) {
            return null;
        }
        if (!defaultEntryIconFieldResolved) {
            Field resolved = null;
            for (Field f : ResourcePackListEntryDefault.class.getDeclaredFields()) {
                if (f.getType() == ResourceLocation.class) {
                    f.setAccessible(true);
                    resolved = f;
                    break;
                }
            }
            defaultEntryIconField = resolved;
            defaultEntryIconFieldResolved = true;
        }
        Field field = defaultEntryIconField;
        if (field != null) {
            try {
                return (ResourceLocation) field.get(defaultEntry);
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
     * Formate un nom de pack pour l'affichage UI : retire l'extension {@code .zip} finale et adapte
     * proprement les codes couleurs {@code §} au thème actif (sombre ou Arctic Light) pour garder un
     * contraste WCAG AA constant.
     */
    public static String formatDisplayPackTitle(String rawName, UiThemePalette theme) {
        if (rawName == null || rawName.isEmpty()) {
            return "";
        }
        String s = rawName;
        if (s.length() > 4 && s.regionMatches(true, s.length() - 4, ".zip", 0, 4)) {
            s = s.substring(0, s.length() - 4);
        }
        return adaptFormattingForTheme(s.trim(), theme);
    }

    /**
     * Formate une description {@code pack.mcmeta} pour l'affichage sur 1 à 2 lignes tout en gardant
     * les codes {@code §} lisibles sur les 6 thèmes MashClient.
     */
    public static String formatDisplayPackDescription(String rawDesc, UiThemePalette theme) {
        if (rawDesc == null || rawDesc.isEmpty()) {
            return "";
        }
        String normalized = rawDesc.replace("\r\n", "\n").replace('\r', '\n').trim();
        return adaptFormattingForTheme(normalized, theme);
    }

    /**
     * Adapte les codes couleurs Minecraft {@code §} au thème actif :
     * - Sur thèmes sombres : remplace uniquement {@code §0} (noir illisible sur fond sombre) par {@code §8}.
     * - Sur {@code Arctic Light} : remplace les teintes trop claires ({@code §f}, {@code §7}, {@code §e},
     *   {@code §a}, {@code §b}) par des équivalents foncés contrastés.
     */
    public static String adaptFormattingForTheme(String text, UiThemePalette theme) {
        if (text == null || text.isEmpty() || text.indexOf('\u00a7') < 0) {
            return text != null ? text : "";
        }
        boolean light = theme != null && theme.light;
        int len = text.length();
        StringBuilder sb = new StringBuilder(len);
        for (int i = 0; i < len; i++) {
            char c = text.charAt(i);
            if (c == '\u00a7' && i + 1 < len) {
                char code = Character.toLowerCase(text.charAt(i + 1));
                if (code == 'k' || code == 'l' || code == 'm' || code == 'n' || code == 'o') {
                    i++;
                    continue;
                }
                if (light) {
                    if (code == 'f') {
                        code = 'r';
                    } else if (code == '7') {
                        code = '8';
                    } else if (code == 'e') {
                        code = '6';
                    } else if (code == 'a') {
                        code = '2';
                    } else if (code == 'b') {
                        code = '3';
                    } else if (code == 'd') {
                        code = '5';
                    }
                } else if (code == '0') {
                    code = '8';
                }
                sb.append('\u00a7').append(code);
                i++;
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * Contrôleur complet de l'écran Custom Resource Packs MashClient en viewport Bureau ({@code 1280x720}).
     * Zéro fond terre Vanilla, 6 thèmes sombre & clair, compatible OpenGL & Vulkan Zink.
     */
    public static final class CustomPackScreenController {

        private static final float MODAL_TARGET_W = 820.0F;
        private static final float MODAL_TARGET_H = 500.0F;
        private static final float HEADER_H = 44.0F;
        private static final float FOOTER_H = 46.0F;
        private static final float BODY_PAD_X = 14.0F;
        private static final float BODY_PAD_Y = 12.0F;
        private static final float COL_GAP = 12.0F;
        private static final float COL_HEADER_H = 30.0F;

        private static final float CARD_H = 54.0F;
        private static final float CARD_GAP = 6.0F;
        private static final float CARD_STRIDE = CARD_H + CARD_GAP;
        private static final float THUMB_SIZE = 38.0F;

        private static final long OPEN_ANIM_MS = 140L;
        private static final long DOUBLE_CLICK_MS = 380L;

        private boolean initializedOnce = false;
        private long openedAtMs = 0L;
        private long lastFrameNs = 0L;
        private float currentOpenSlideY = 0.0F;

        private File rootDir;
        private File currentDir;
        private String searchQuery = "";
        private boolean searchFocused = false;

        private final List<ResourcePackListEntryFound> allDiscoveredPacks = new ArrayList<>();
        private final List<ResourcePackRepository.Entry> initialSelectedSnapshot = new ArrayList<>();

        private float leftScroll = 0.0F;
        private float leftScrollTarget = 0.0F;
        private float leftMaxScroll = 0.0F;

        private float rightScroll = 0.0F;
        private float rightScrollTarget = 0.0F;
        private float rightMaxScroll = 0.0F;

        // Scrollbar interactive (0 = aucun, 1 = colonne Available, 2 = colonne Selected)
        private int activeScrollbar = 0;
        private float sbTrackY = 0.0F;
        private float sbTrackH = 100.0F;
        private float sbThumbH = 24.0F;
        private float sbGrabOffsetY = 0.0F;

        // Double-clic sur carte
        private ResourcePackListEntry lastClickedEntry = null;
        private long lastClickedTimeMs = 0L;
        private int lastClickedColumn = 0;

        // Hover audio & tooltips
        private int lastHoverId = -1;
        private String pendingTooltip = null;
        private float pendingTooltipX = 0.0F;
        private float pendingTooltipY = 0.0F;

        // Cache icône & description du pack Default
        private ResourceLocation fallbackDefaultIcon = null;
        private String cachedDefaultDesc = null;
        private boolean cachedDefaultDescEn = false;

        // Géométrie partagée (recalculée par computeLayout pour rendu + hit-testing exact)
        private float panelX;
        private float panelY;
        private float panelW;
        private float panelH;

        private float closeBtnX;
        private float closeBtnY;
        private float searchX;
        private float searchY;
        private float searchW;
        private float searchH;
        private float clearSearchX;
        private float clearSearchY;

        private float leftColX;
        private float rightColX;
        private float colY;
        private float colW;
        private float colH;
        private float listY;
        private float listH;
        private float cardW;

        private float backPillX;
        private float backPillY;
        private float backPillW;
        private float backPillH;
        private boolean backPillVisible = false;

        private float clearSelectedX;
        private float clearSelectedY;
        private float clearSelectedW;
        private float clearSelectedH;
        private boolean clearSelectedVisible = false;

        private float emptyCtaX;
        private float emptyCtaY;
        private float emptyCtaW;
        private float emptyCtaH;
        private int emptyCtaAction = 0; // 0=none, 1=clear search, 2=open folder

        private float openFolderX;
        private float openFolderY;
        private float openFolderW;
        private float openFolderH;

        private float refreshBtnX;
        private float refreshBtnY;
        private float refreshBtnSize;

        private float cancelBtnX;
        private float cancelBtnY;
        private float cancelBtnW;
        private float cancelBtnH;

        private float applyBtnX;
        private float applyBtnY;
        private float applyBtnW;
        private float applyBtnH;

        public void onInitGui(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            if (mc == null || mc.getResourcePackRepository() == null) {
                return;
            }
            if (Keyboard.isCreated()) {
                Keyboard.enableRepeatEvents(true);
            }
            ResourcePackRepository repo = mc.getResourcePackRepository();
            this.rootDir = repo.getDirResourcepacks();
            if (this.rootDir != null && !this.rootDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                this.rootDir.mkdirs();
            }

            if (!this.initializedOnce) {
                this.initializedOnce = true;
                this.openedAtMs = System.currentTimeMillis();
                this.lastFrameNs = System.nanoTime();
                this.searchQuery = persistedSearchQuery != null ? persistedSearchQuery : "";
                this.searchFocused = false;
                this.currentDir = this.rootDir;
                this.leftScroll = 0.0F;
                this.leftScrollTarget = 0.0F;
                this.rightScroll = 0.0F;
                this.rightScrollTarget = 0.0F;
                this.initialSelectedSnapshot.clear();
                List<ResourcePackRepository.Entry> repoSelected = repo.getRepositoryEntries();
                if (repoSelected != null) {
                    this.initialSelectedSnapshot.addAll(repoSelected);
                }
                MashAudioEngine.playMenuOpen();
            } else {
                this.lastFrameNs = System.nanoTime();
            }

            validateCurrentDir();
            indexAllPacks(screen, mc, availableList, selectedList);
            ensureDefaultPinnedAtBottom(screen, selectedList);
            rebuildAvailableList(screen, availableList, selectedList, false);
        }

        public void onGuiClosed() {
            if (Keyboard.isCreated()) {
                Keyboard.enableRepeatEvents(false);
            }
            persistedSearchQuery = this.searchQuery != null ? this.searchQuery : "";
            this.activeScrollbar = 0;
            this.searchFocused = false;
            this.lastHoverId = -1;
        }

        private void validateCurrentDir() {
            File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();
            boolean valid = this.currentDir != null
                    && this.currentDir.isDirectory()
                    && ((this.rootDir != null
                    && (isSameDirectory(this.currentDir, this.rootDir)
                    || isInsideDirectory(this.currentDir, this.rootDir)))
                    || (fallbackRoot != null
                    && isInsideDirectory(this.currentDir, fallbackRoot)));
            if (!valid) {
                this.currentDir = this.rootDir;
            }
        }

        private boolean isInSubfolderView() {
            if (this.currentDir == null || this.rootDir == null) {
                return false;
            }
            if (isSameDirectory(this.currentDir, this.rootDir)) {
                return false;
            }
            File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();
            return fallbackRoot == null || !isSameDirectory(this.currentDir, fallbackRoot);
        }

        private File resolveParentDir() {
            if (!isInSubfolderView()) {
                return null;
            }
            File parent = this.currentDir.getParentFile();
            if (parent != null) {
                if (isSameDirectory(parent, this.rootDir) || isInsideDirectory(parent, this.rootDir)) {
                    return parent;
                }
                File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();
                if (fallbackRoot != null) {
                    if (isInsideDirectory(parent, fallbackRoot)) {
                        return parent;
                    }
                    if (isSameDirectory(parent, fallbackRoot)) {
                        return this.rootDir;
                    }
                }
            }
            return this.rootDir;
        }

        private boolean navigateToParent(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            File target = resolveParentDir();
            if (target == null) {
                return false;
            }
            this.currentDir = target;
            rebuildAvailableList(screen, availableList, selectedList, true);
            return true;
        }

        private void indexAllPacks(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            this.allDiscoveredPacks.clear();
            Set<ResourcePackRepository.Entry> seen = new HashSet<>();
            if (selectedList != null) {
                for (int i = 0; i < selectedList.size(); i++) {
                    ResourcePackListEntry e = selectedList.get(i);
                    if (e instanceof ResourcePackListEntryFound) {
                        ResourcePackListEntryFound found = (ResourcePackListEntryFound) e;
                        ResourcePackRepository.Entry repoEntry = found.func_148318_i();
                        if (repoEntry != null && seen.add(repoEntry)) {
                            this.allDiscoveredPacks.add(found);
                        }
                    }
                }
            }
            if (availableList != null) {
                for (int i = 0; i < availableList.size(); i++) {
                    ResourcePackListEntry e = availableList.get(i);
                    if (e instanceof ResourcePackListEntryFound) {
                        ResourcePackListEntryFound found = (ResourcePackListEntryFound) e;
                        ResourcePackRepository.Entry repoEntry = found.func_148318_i();
                        if (repoEntry != null && seen.add(repoEntry)) {
                            this.allDiscoveredPacks.add(found);
                        }
                    }
                }
            }
            ResourcePackRepository repo = mc != null ? mc.getResourcePackRepository() : null;
            if (repo != null) {
                List<ResourcePackRepository.Entry> allRepo = repo.getRepositoryEntriesAll();
                if (allRepo != null) {
                    for (int i = 0; i < allRepo.size(); i++) {
                        ResourcePackRepository.Entry repoEntry = allRepo.get(i);
                        if (repoEntry != null && seen.add(repoEntry)) {
                            this.allDiscoveredPacks.add(new ResourcePackListEntryFound(screen, repoEntry));
                        }
                    }
                }
            }
        }

        private void ensureDefaultPinnedAtBottom(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> selectedList
        ) {
            if (selectedList == null) {
                return;
            }
            ResourcePackListEntryDefault defaultEntry = null;
            for (int i = selectedList.size() - 1; i >= 0; i--) {
                ResourcePackListEntry e = selectedList.get(i);
                if (e instanceof ResourcePackListEntryDefault) {
                    defaultEntry = (ResourcePackListEntryDefault) e;
                    selectedList.remove(i);
                }
            }
            if (defaultEntry == null && screen != null) {
                defaultEntry = new ResourcePackListEntryDefault(screen);
            }
            if (defaultEntry != null) {
                selectedList.add(defaultEntry);
            }
        }

        private int countCustomSelected(List<ResourcePackListEntry> selectedList) {
            if (selectedList == null) {
                return 0;
            }
            int count = 0;
            for (int i = 0; i < selectedList.size(); i++) {
                if (selectedList.get(i) instanceof ResourcePackListEntryFound) {
                    count++;
                }
            }
            return count;
        }

        private int countAvailablePacks(List<ResourcePackListEntry> availableList) {
            if (availableList == null) {
                return 0;
            }
            int count = 0;
            for (int i = 0; i < availableList.size(); i++) {
                if (availableList.get(i) instanceof ResourcePackListEntryFound) {
                    count++;
                }
            }
            return count;
        }

        private int countTotalUnselectedPacks(List<ResourcePackListEntry> selectedList) {
            Set<ResourcePackRepository.Entry> selectedSet = collectSelectedRepoEntries(selectedList);
            int count = 0;
            for (int i = 0; i < this.allDiscoveredPacks.size(); i++) {
                ResourcePackRepository.Entry e = this.allDiscoveredPacks.get(i).func_148318_i();
                if (e != null && !selectedSet.contains(e)) {
                    count++;
                }
            }
            return count;
        }

        private Set<ResourcePackRepository.Entry> collectSelectedRepoEntries(List<ResourcePackListEntry> selectedList) {
            Set<ResourcePackRepository.Entry> set = new HashSet<>();
            if (selectedList != null) {
                for (int i = 0; i < selectedList.size(); i++) {
                    ResourcePackListEntry e = selectedList.get(i);
                    if (e instanceof ResourcePackListEntryFound) {
                        ResourcePackRepository.Entry re = ((ResourcePackListEntryFound) e).func_148318_i();
                        if (re != null) {
                            set.add(re);
                        }
                    }
                }
            }
            return set;
        }

        private int countAvailableInSubtree(File folder, Set<ResourcePackRepository.Entry> selectedSet) {
            int count = 0;
            for (int i = 0; i < this.allDiscoveredPacks.size(); i++) {
                ResourcePackRepository.Entry repoEntry = this.allDiscoveredPacks.get(i).func_148318_i();
                if (repoEntry == null || selectedSet.contains(repoEntry)) {
                    continue;
                }
                File f = getEntryFile(repoEntry);
                if (isInsideDirectory(f, folder)) {
                    count++;
                }
            }
            return count;
        }

        private void rebuildAvailableList(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                boolean resetScroll
        ) {
            if (availableList == null) {
                return;
            }
            Set<ResourcePackRepository.Entry> selectedSet = collectSelectedRepoEntries(selectedList);
            String query = this.searchQuery != null ? this.searchQuery : "";
            boolean hasQuery = !query.trim().isEmpty();

            availableList.clear();
            boolean inSubfolder = isInSubfolderView();
            boolean atRoot = !inSubfolder;
            File fallbackRoot = resolveDefaultMinecraftResourcePacksDir();

            if (!hasQuery && this.rootDir != null && this.currentDir != null) {
                List<File> subfolders = listSubfolders(this.currentDir);
                if (atRoot && fallbackRoot != null && !isSameDirectory(this.rootDir, fallbackRoot)) {
                    List<File> extra = listSubfolders(fallbackRoot);
                    for (int i = 0; i < extra.size(); i++) {
                        File ef = extra.get(i);
                        boolean dup = false;
                        for (int j = 0; j < subfolders.size(); j++) {
                            if (subfolders.get(j).getName().equalsIgnoreCase(ef.getName())) {
                                dup = true;
                                break;
                            }
                        }
                        if (!dup) {
                            subfolders.add(ef);
                        }
                    }
                }
                for (int i = 0; i < subfolders.size(); i++) {
                    final File folder = subfolders.get(i);
                    int subCount = countAvailableInSubtree(folder, selectedSet);
                    availableList.add(new FolderEntry(screen, folder, false, subCount, null));
                }
            }

            for (int i = 0; i < this.allDiscoveredPacks.size(); i++) {
                ResourcePackListEntryFound packEntry = this.allDiscoveredPacks.get(i);
                ResourcePackRepository.Entry repoEntry = packEntry.func_148318_i();
                if (repoEntry == null || selectedSet.contains(repoEntry)) {
                    continue;
                }
                File packFile = getEntryFile(repoEntry);
                if (hasQuery) {
                    if (matchesSearch(
                            repoEntry.getResourcePackName(),
                            repoEntry.getTexturePackDescription(),
                            packFile,
                            query
                    )) {
                        availableList.add(packEntry);
                    }
                } else {
                    File parentDir = packFile != null ? packFile.getParentFile() : this.rootDir;
                    boolean matchesCurrent = this.currentDir == null
                            || parentDir == null
                            || isSameDirectory(parentDir, this.currentDir)
                            || (atRoot && fallbackRoot != null && isSameDirectory(parentDir, fallbackRoot));
                    if (matchesCurrent) {
                        availableList.add(packEntry);
                    }
                }
            }

            if (resetScroll) {
                this.leftScroll = 0.0F;
                this.leftScrollTarget = 0.0F;
            }
        }

        private void rescanPacksFolder(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            if (mc == null || mc.getResourcePackRepository() == null || selectedList == null) {
                return;
            }
            List<String> preservedNames = new ArrayList<>();
            for (int i = 0; i < selectedList.size(); i++) {
                ResourcePackListEntry e = selectedList.get(i);
                if (e instanceof ResourcePackListEntryFound) {
                    ResourcePackRepository.Entry re = ((ResourcePackListEntryFound) e).func_148318_i();
                    if (re != null && re.getResourcePackName() != null) {
                        preservedNames.add(re.getResourcePackName());
                    }
                }
            }

            ResourcePackRepository repo = mc.getResourcePackRepository();
            repo.updateRepositoryEntriesAll();

            List<ResourcePackRepository.Entry> allRepo = repo.getRepositoryEntriesAll();
            selectedList.clear();
            if (allRepo != null) {
                for (int p = 0; p < preservedNames.size(); p++) {
                    String want = preservedNames.get(p);
                    for (int j = 0; j < allRepo.size(); j++) {
                        ResourcePackRepository.Entry cand = allRepo.get(j);
                        if (cand != null && want.equals(cand.getResourcePackName())) {
                            selectedList.add(new ResourcePackListEntryFound(screen, cand));
                            break;
                        }
                    }
                }
            }
            ensureDefaultPinnedAtBottom(screen, selectedList);
            if (screen != null) {
                screen.markChanged();
            }
            validateCurrentDir();
            indexAllPacks(screen, mc, availableList, selectedList);
            rebuildAvailableList(screen, availableList, selectedList, false);
        }

        private boolean hasPendingChanges(List<ResourcePackListEntry> selectedList) {
            List<ResourcePackRepository.Entry> currentReversed = buildRepositorySelectionOrder(selectedList);
            if (currentReversed.size() != this.initialSelectedSnapshot.size()) {
                return true;
            }
            for (int i = 0; i < currentReversed.size(); i++) {
                ResourcePackRepository.Entry a = currentReversed.get(i);
                ResourcePackRepository.Entry b = this.initialSelectedSnapshot.get(i);
                if (a == null ? b != null : !a.equals(b)) {
                    return true;
                }
            }
            return false;
        }

        private List<ResourcePackRepository.Entry> buildRepositorySelectionOrder(List<ResourcePackListEntry> selectedList) {
            List<ResourcePackRepository.Entry> entries = new ArrayList<>();
            if (selectedList != null) {
                for (int i = 0; i < selectedList.size(); i++) {
                    ResourcePackListEntry e = selectedList.get(i);
                    if (e instanceof ResourcePackListEntryFound) {
                        ResourcePackRepository.Entry re = ((ResourcePackListEntryFound) e).func_148318_i();
                        if (re != null) {
                            entries.add(re);
                        }
                    }
                }
            }
            Collections.reverse(entries);
            return entries;
        }

        private void activatePack(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                ResourcePackListEntryFound pack
        ) {
            if (pack == null || selectedList == null) {
                return;
            }
            if (!selectedList.contains(pack)) {
                selectedList.add(0, pack);
            }
            ensureDefaultPinnedAtBottom(screen, selectedList);
            if (screen != null) {
                screen.markChanged();
            }
            rebuildAvailableList(screen, availableList, selectedList, false);
            this.rightScrollTarget = 0.0F;
            MashAudioEngine.playToggle(true);
        }

        private void deactivatePack(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                int selectedIdx
        ) {
            if (selectedList == null || selectedIdx < 0 || selectedIdx >= selectedList.size()) {
                return;
            }
            ResourcePackListEntry e = selectedList.get(selectedIdx);
            if (!(e instanceof ResourcePackListEntryFound)) {
                return;
            }
            selectedList.remove(selectedIdx);
            ensureDefaultPinnedAtBottom(screen, selectedList);
            if (screen != null) {
                screen.markChanged();
            }
            rebuildAvailableList(screen, availableList, selectedList, false);
            MashAudioEngine.playToggle(false);
        }

        private void moveSelectedPack(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> selectedList,
                int index,
                int delta
        ) {
            if (selectedList == null) {
                return;
            }
            int customCount = countCustomSelected(selectedList);
            int target = index + delta;
            if (index < 0 || index >= customCount || target < 0 || target >= customCount) {
                return;
            }
            ResourcePackListEntry item = selectedList.remove(index);
            selectedList.add(target, item);
            ensureDefaultPinnedAtBottom(screen, selectedList);
            if (screen != null) {
                screen.markChanged();
            }
            MashAudioEngine.playClick();
        }

        private void clearAllSelectedPacks(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            if (selectedList == null || countCustomSelected(selectedList) == 0) {
                return;
            }
            for (int i = selectedList.size() - 1; i >= 0; i--) {
                if (selectedList.get(i) instanceof ResourcePackListEntryFound) {
                    selectedList.remove(i);
                }
            }
            ensureDefaultPinnedAtBottom(screen, selectedList);
            if (screen != null) {
                screen.markChanged();
            }
            rebuildAvailableList(screen, availableList, selectedList, false);
            this.rightScrollTarget = 0.0F;
            MashAudioEngine.playToggle(false);
        }

        private void applyAndClose(
                Minecraft mc,
                GuiScreen parentScreen,
                List<ResourcePackListEntry> selectedList
        ) {
            if (mc == null) {
                return;
            }
            persistedSearchQuery = this.searchQuery != null ? this.searchQuery : "";
            boolean dirty = hasPendingChanges(selectedList);
            if (dirty && mc.getResourcePackRepository() != null && mc.gameSettings != null) {
                List<ResourcePackRepository.Entry> entries = buildRepositorySelectionOrder(selectedList);
                mc.getResourcePackRepository().setRepositories(entries);
                mc.gameSettings.resourcePacks.clear();
                mc.gameSettings.incompatibleResourcePacks.clear();
                for (int i = 0; i < entries.size(); i++) {
                    ResourcePackRepository.Entry entry = entries.get(i);
                    String name = entry.getResourcePackName();
                    mc.gameSettings.resourcePacks.add(name);
                    if (getPackFormatSafe(entry) != 1) {
                        mc.gameSettings.incompatibleResourcePacks.add(name);
                    }
                }
                mc.gameSettings.saveOptions();
                mc.refreshResources();
            }
            MashAudioEngine.playMenuClose();
            mc.displayGuiScreen(parentScreen);
        }

        private void cancelAndClose(Minecraft mc, GuiScreen parentScreen) {
            if (mc == null) {
                return;
            }
            persistedSearchQuery = this.searchQuery != null ? this.searchQuery : "";
            MashAudioEngine.playMenuClose();
            mc.displayGuiScreen(parentScreen);
        }

        private void computeLayout(
                float dw,
                float dh,
                SmoothFontRenderer titleF,
                SmoothFontRenderer smallF,
                SmoothFontRenderer boldSmallF,
                boolean en,
                int availCount,
                int activeCount
        ) {
            float maxW = Math.max(580.0F, dw - 48.0F);
            float maxH = Math.max(380.0F, dh - 44.0F);
            this.panelW = (float) Math.round(Math.min(MODAL_TARGET_W, maxW));
            this.panelH = (float) Math.round(Math.min(MODAL_TARGET_H, maxH));
            this.panelX = (float) Math.round((dw - this.panelW) * 0.5F);
            this.panelY = (float) Math.round((dh - this.panelH) * 0.5F);

            // Header (44 px)
            this.closeBtnY = this.panelY + 9.0F;
            this.closeBtnX = this.panelX + this.panelW - 14.0F - 26.0F;

            String titleTxt = en ? "Resource Packs" : "Packs de textures";
            String availPillTxt = (en ? "Available " : "Dispo ") + availCount;
            String activePillTxt = (en ? "Active " : "Actifs ") + activeCount;
            float leftUsedW = 24.0F + titleF.getStringWidth(titleTxt) + 10.0F
                    + (smallF.getStringWidth(availPillTxt) + 16.0F) + 6.0F
                    + (smallF.getStringWidth(activePillTxt) + 16.0F) + 14.0F;
            float maxSearchW = Math.max(118.0F, (this.closeBtnX - 8.0F) - (this.panelX + leftUsedW));
            this.searchW = Math.min(232.0F, maxSearchW);
            this.searchH = 26.0F;
            this.searchX = this.closeBtnX - 8.0F - this.searchW;
            this.searchY = this.panelY + 9.0F;
            this.clearSearchX = this.searchX + this.searchW - 22.0F;
            this.clearSearchY = this.searchY + 4.0F;

            // Body : 2 colonnes larges et équilibrées
            this.colY = this.panelY + HEADER_H + BODY_PAD_Y;
            this.colH = Math.max(140.0F, this.panelH - HEADER_H - FOOTER_H - BODY_PAD_Y * 2.0F);
            this.colW = (this.panelW - BODY_PAD_X * 2.0F - COL_GAP) * 0.5F;
            this.leftColX = this.panelX + BODY_PAD_X;
            this.rightColX = this.leftColX + this.colW + COL_GAP;
            this.listY = this.colY + COL_HEADER_H + 1.0F;
            this.listH = Math.max(80.0F, this.colH - COL_HEADER_H - 5.0F);
            this.cardW = Math.max(140.0F, this.colW - 20.0F); // 7px gauche + 13px droite (scrollbar)

            // Footer (46 px)
            float footY = this.panelY + this.panelH - FOOTER_H;
            float footBtnY = footY + 9.0F;
            float footBtnH = 28.0F;

            String openTxt = en ? "Open Folder" : "Ouvrir le dossier";
            this.openFolderX = this.panelX + 14.0F;
            this.openFolderY = footBtnY;
            this.openFolderW = Math.max(106.0F, smallF.getStringWidth(openTxt) + 34.0F);
            this.openFolderH = footBtnH;

            this.refreshBtnX = this.openFolderX + this.openFolderW + 6.0F;
            this.refreshBtnY = footBtnY;
            this.refreshBtnSize = footBtnH;

            String applyTxt = en ? "Apply & Done" : "Appliquer";
            this.applyBtnW = Math.max(108.0F, boldSmallF.getStringWidth(applyTxt) + 36.0F);
            this.applyBtnH = footBtnH;
            this.applyBtnX = this.panelX + this.panelW - 14.0F - this.applyBtnW;
            this.applyBtnY = footBtnY;

            String cancelTxt = en ? "Cancel" : "Annuler";
            this.cancelBtnW = Math.max(76.0F, smallF.getStringWidth(cancelTxt) + 26.0F);
            this.cancelBtnH = footBtnH;
            this.cancelBtnX = this.applyBtnX - 8.0F - this.cancelBtnW;
            this.cancelBtnY = footBtnY;
        }

        private static float smoothScroll(float current, float target) {
            float next = current + (target - current) * 0.32F;
            return Math.abs(target - next) < 0.1F ? target : next;
        }

        private void updateScrollbarDrag(float dmy) {
            if (this.activeScrollbar == 0) {
                return;
            }
            float travel = Math.max(1.0F, this.sbTrackH - this.sbThumbH);
            float frac = NanoUiRenderer.clamp01((dmy - this.sbGrabOffsetY - this.sbTrackY) / travel);
            if (this.activeScrollbar == 1) {
                this.leftScrollTarget = frac * this.leftMaxScroll;
                this.leftScroll = this.leftScrollTarget;
            } else if (this.activeScrollbar == 2) {
                this.rightScrollTarget = frac * this.rightMaxScroll;
                this.rightScroll = this.rightScrollTarget;
            }
        }

        public void handleMouseWheel(Minecraft mc) {
            if (mc == null || !Mouse.isCreated()) {
                return;
            }
            int wheel = Mouse.getEventDWheel();
            if (wheel == 0) {
                return;
            }
            float dmx = NanoUiRenderer.desktopEventMouseX(mc);
            float dmy = NanoUiRenderer.desktopEventMouseY(mc);
            float delta = wheel > 0 ? -54.0F : 54.0F;
            if (NanoUiRenderer.inside(dmx, dmy, this.leftColX, this.listY, this.colW, this.listH)) {
                this.leftScrollTarget = NanoUiRenderer.clamp(this.leftScrollTarget + delta, 0.0F, this.leftMaxScroll);
            } else if (NanoUiRenderer.inside(dmx, dmy, this.rightColX, this.listY, this.colW, this.listH)) {
                this.rightScrollTarget = NanoUiRenderer.clamp(this.rightScrollTarget + delta, 0.0F, this.rightMaxScroll);
            }
        }

        public void drawScreen(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList
        ) {
            if (mc == null) {
                return;
            }
            long nowMs = System.currentTimeMillis();
            long nowNs = System.nanoTime();
            float dt = this.lastFrameNs == 0L ? 0.016F : (float) ((nowNs - this.lastFrameNs) * 1.0E-9D);
            this.lastFrameNs = nowNs;
            if (!Float.isFinite(dt) || dt < 0.001F || dt > 0.1F) {
                dt = 0.016F;
            }

            UiThemePalette theme = UiThemePalette.active();
            boolean en = PureFPSConfig.isEnglish();
            float dw = NanoUiRenderer.desktopWidth(mc);
            float dh = NanoUiRenderer.desktopHeight(mc);
            float dmx = NanoUiRenderer.desktopMouseX(mc);
            float dmy = NanoUiRenderer.desktopMouseY(mc);

            if (this.activeScrollbar != 0 && Mouse.isCreated() && !Mouse.isButtonDown(0)) {
                this.activeScrollbar = 0;
            }
            if (this.activeScrollbar != 0) {
                updateScrollbarDrag(dmy);
            }

            float openT = NanoUiRenderer.clamp01((float) (nowMs - this.openedAtMs) / (float) OPEN_ANIM_MS);
            float openInv = 1.0F - openT;
            float openEase = 1.0F - openInv * openInv * openInv;
            float alpha = openEase;
            float openSlideY = (1.0F - openEase) * 6.0F;

            SmoothFontRenderer titleF = SmoothFontRenderer.uiCardTitle();
            SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();
            SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();

            int availDisplayCount = !this.searchQuery.trim().isEmpty()
                    ? countAvailablePacks(availableList)
                    : countTotalUnselectedPacks(selectedList);
            int activeCustomCount = countCustomSelected(selectedList);
            computeLayout(dw, dh, titleF, smallF, boldSmallF, en, availDisplayCount, activeCustomCount);

            int leftCount = availableList != null ? availableList.size() : 0;
            int rightCount = selectedList != null ? selectedList.size() : 0;
            this.leftMaxScroll = Math.max(0.0F, (leftCount * CARD_STRIDE + 8.0F) - this.listH);
            this.rightMaxScroll = Math.max(0.0F, (rightCount * CARD_STRIDE + 8.0F) - this.listH);
            this.leftScrollTarget = NanoUiRenderer.clamp(this.leftScrollTarget, 0.0F, this.leftMaxScroll);
            this.rightScrollTarget = NanoUiRenderer.clamp(this.rightScrollTarget, 0.0F, this.rightMaxScroll);
            this.leftScroll = NanoUiRenderer.clamp(smoothScroll(this.leftScroll, this.leftScrollTarget), 0.0F, this.leftMaxScroll);
            this.rightScroll = NanoUiRenderer.clamp(smoothScroll(this.rightScroll, this.rightScrollTarget), 0.0F, this.rightMaxScroll);

            this.pendingTooltip = null;
            int hoveredElement = -1;

            NanoUiRenderer.beginDesktopViewport(mc);
            GlStateManager.disableDepth();
            try {
                // 1. Fond plein écran (ZÉRO texture terre Vanilla options_background.png !)
                renderFullBackdrop(mc, dw, dh, openEase, theme);

                this.currentOpenSlideY = openSlideY > 0.05F ? openSlideY : 0.0F;
                if (this.currentOpenSlideY > 0.0F) {
                    GL11.glPushMatrix();
                    GL11.glTranslatef(0.0F, this.currentOpenSlideY, 0.0F);
                }
                try {
                    hoveredElement = renderModalContent(
                            screen, mc, dw, dh, dmx, dmy, alpha, nowMs,
                            theme, en, titleF, boldSmallF, smallF,
                            availableList, selectedList, availDisplayCount, activeCustomCount
                    );
                } finally {
                    if (this.currentOpenSlideY > 0.0F) {
                        GL11.glPopMatrix();
                    }
                    this.currentOpenSlideY = 0.0F;
                }

                if (this.pendingTooltip != null) {
                    drawForegroundTooltip(dw, dh, alpha, theme, smallF);
                }
            } finally {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
                NanoUiRenderer.endDesktopViewport();
                GlStateCache.unbindVertexArray();
                GlStateManager.enableDepth();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                GlStateManager.enableAlpha();
            }

            if (hoveredElement != this.lastHoverId) {
                if (hoveredElement >= 0) {
                    MashAudioEngine.playHover();
                }
                this.lastHoverId = hoveredElement;
            }
        }

        private void renderFullBackdrop(Minecraft mc, float dw, float dh, float openEase, UiThemePalette theme) {
            NanoUiRenderer.beginBatch();
            try {
                if (mc.theWorld != null) {
                    // En jeu : voile translucide sur le monde live
                    int scrim = NanoUiRenderer.mulAlpha(theme.scrimBackdrop, openEase * (theme.light ? 0.78F : 0.88F));
                    NanoUiRenderer.drawRoundedRect(-2.0F, -2.0F, dw + 4.0F, dh + 4.0F, 0.0F, scrim, 0, 0.0F);
                } else {
                    // Depuis le Menu Principal : fond plein écran propre harmonisé avec UiThemePalette.active()
                    int topBg = NanoUiRenderer.withAlpha(theme.canvasBg, 0xFF);
                    int botBg = NanoUiRenderer.withAlpha(
                            NanoUiRenderer.lerpColor(theme.canvasBg, theme.shellBg, theme.light ? 0.65F : 0.82F),
                            0xFF
                    );
                    NanoUiRenderer.drawRoundedGradient(-2.0F, -2.0F, dw + 4.0F, dh + 4.0F, 0.0F, topBg, botBg, 0, 0.0F);
                    // Lueurs atmosphériques très discrètes en haut pour la profondeur
                    int ambientTop = NanoUiRenderer.mulAlpha(theme.accent, theme.light ? 0.035F : 0.055F);
                    NanoUiRenderer.drawRoundedGradient(0.0F, 0.0F, dw, Math.min(200.0F, dh * 0.34F), 0.0F, ambientTop, 0x00000000, 0, 0.0F);
                    NanoUiRenderer.drawMicroGrid(0.0F, 0.0F, dw, dh, 28.0F, theme.gridLine);
                }
            } finally {
                NanoUiRenderer.endBatch();
            }
        }

        private int renderModalContent(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                float dw,
                float dh,
                float dmx,
                float dmy,
                float alpha,
                long nowMs,
                UiThemePalette theme,
                boolean en,
                SmoothFontRenderer titleF,
                SmoothFontRenderer boldSmallF,
                SmoothFontRenderer smallF,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                int availDisplayCount,
                int activeCustomCount
        ) {
            int hoveredElement = -1;
            float px = this.panelX;
            float py = this.panelY;
            float pw = this.panelW;
            float ph = this.panelH;
            boolean hasQuery = this.searchQuery != null && !this.searchQuery.isEmpty();
            boolean inSubfolder = isInSubfolderView() && !hasQuery;
            boolean pendingChanges = hasPendingChanges(selectedList);

            String titleTxt = en ? "Resource Packs" : "Packs de textures";
            String availPillTxt = (en ? "Available " : "Dispo ") + availDisplayCount;
            String activePillTxt = (en ? "Active " : "Actifs ") + activeCustomCount;
            float titleW = titleF.getStringWidth(titleTxt);
            float availPillX = px + 24.0F + titleW + 10.0F;
            float availPillW = smallF.getStringWidth(availPillTxt) + 16.0F;
            float activePillX = availPillX + availPillW + 6.0F;
            float activePillW = smallF.getStringWidth(activePillTxt) + 16.0F;
            boolean showHeaderPills = (activePillX + activePillW + 8.0F) <= this.searchX;

            boolean closeHov = NanoUiRenderer.inside(dmx, dmy, this.closeBtnX, this.closeBtnY, 26.0F, 26.0F);
            boolean searchHov = NanoUiRenderer.inside(dmx, dmy, this.searchX, this.searchY, this.searchW, this.searchH);
            boolean clearSearchHov = hasQuery && NanoUiRenderer.inside(dmx, dmy, this.clearSearchX, this.clearSearchY, 18.0F, 18.0F);
            boolean openHov = NanoUiRenderer.inside(dmx, dmy, this.openFolderX, this.openFolderY, this.openFolderW, this.openFolderH);
            boolean refreshHov = NanoUiRenderer.inside(dmx, dmy, this.refreshBtnX, this.refreshBtnY, this.refreshBtnSize, this.refreshBtnSize);
            boolean cancelHov = NanoUiRenderer.inside(dmx, dmy, this.cancelBtnX, this.cancelBtnY, this.cancelBtnW, this.cancelBtnH);
            boolean applyHov = NanoUiRenderer.inside(dmx, dmy, this.applyBtnX, this.applyBtnY, this.applyBtnW, this.applyBtnH);

            if (closeHov) {
                hoveredElement = 1001;
                setTooltip(en ? "Close without applying" : "Fermer sans appliquer", dmx, dmy);
            } else if (clearSearchHov) {
                hoveredElement = 1002;
                setTooltip(en ? "Clear search" : "Effacer la recherche", dmx, dmy);
            } else if (openHov) {
                hoveredElement = 1003;
                setTooltip(en ? "Open resourcepacks folder in Explorer" : "Ouvrir le dossier resourcepacks", dmx, dmy);
            } else if (refreshHov) {
                hoveredElement = 1004;
                setTooltip(en ? "Rescan resourcepacks folder" : "Rafraîchir la liste des packs", dmx, dmy);
            } else if (cancelHov) {
                hoveredElement = 1005;
            } else if (applyHov) {
                hoveredElement = 1006;
            }

            // Calcul des boutons contextuels dans les sous-en-têtes de colonnes
            this.backPillVisible = inSubfolder;
            boolean backPillHov = false;
            if (inSubfolder) {
                String backTxt = "..";
                this.backPillW = Math.max(36.0F, smallF.getStringWidth(backTxt) + 22.0F);
                this.backPillH = 20.0F;
                this.backPillX = this.leftColX + 8.0F;
                this.backPillY = this.colY + 5.0F;
                backPillHov = NanoUiRenderer.inside(dmx, dmy, this.backPillX, this.backPillY, this.backPillW, this.backPillH);
                if (backPillHov) {
                    hoveredElement = 1007;
                    setTooltip(en ? "Back to parent folder" : "Retour au dossier parent", dmx, dmy);
                }
            }

            this.clearSelectedVisible = activeCustomCount > 0;
            boolean clearSelHov = false;
            if (this.clearSelectedVisible) {
                String clrTxt = en ? "Clear" : "Vider";
                this.clearSelectedW = smallF.getStringWidth(clrTxt) + 14.0F;
                this.clearSelectedH = 19.0F;
                this.clearSelectedX = this.rightColX + this.colW - 8.0F - this.clearSelectedW;
                this.clearSelectedY = this.colY + 5.5F;
                clearSelHov = NanoUiRenderer.inside(dmx, dmy, this.clearSelectedX, this.clearSelectedY, this.clearSelectedW, this.clearSelectedH);
                if (clearSelHov) {
                    hoveredElement = 1008;
                    setTooltip(en ? "Remove all custom active packs" : "Retirer tous les packs actifs", dmx, dmy);
                }
            }

            // Passe 1 : coque modale + en-tête + 2 conteneurs de colonnes + pied de page (1 seul batch SDF !)
            NanoUiRenderer.beginBatch();
            try {
                // Modal flottant centré (~820x500)
                NanoUiRenderer.drawElevatedCard(
                        px, py, pw, ph, 12.0F,
                        theme.shellBg, theme.shellBorder, theme.innerHighlight,
                        theme, true, alpha
                );
                NanoUiRenderer.drawTopHighlight(px, py, pw, 12.0F, NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha));

                // Séparateurs Header & Footer
                NanoUiRenderer.drawHairlineDivider(px + 1.0F, py + HEADER_H, pw - 2.0F, false, NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));
                NanoUiRenderer.drawHairlineDivider(px + 1.0F, py + ph - FOOTER_H, pw - 2.0F, false, NanoUiRenderer.mulAlpha(theme.shellBorder, alpha));

                // Marque accent à gauche du titre
                NanoUiRenderer.drawRoundedRect(
                        px + 14.0F, py + 14.0F, 3.0F, 16.0F, 1.5F,
                        NanoUiRenderer.mulAlpha(theme.accentFg, alpha), 0, 0.0F
                );

                // Pastilles Available N / Active M
                if (showHeaderPills) {
                    NanoUiRenderer.drawPillBadge(availPillX, py + 12.0F, availPillW, 20.0F, theme.pillBg, theme.cardBorder, alpha);
                    int actFill = activeCustomCount > 0 ? theme.accentSoft : theme.pillBg;
                    int actBrd = activeCustomCount > 0 ? theme.cardBorderActive : theme.cardBorder;
                    NanoUiRenderer.drawPillBadge(activePillX, py + 12.0F, activePillW, 20.0F, actFill, actBrd, alpha);
                }

                // Barre de recherche fluide (focus ring + loupe + bouton clear)
                if (this.searchFocused) {
                    NanoUiRenderer.drawFocusRing(this.searchX, this.searchY, this.searchW, this.searchH, 6.5F, theme, alpha * 0.78F);
                }
                int searchBrd = this.searchFocused
                        ? theme.inputBorderFocus
                        : (searchHov ? theme.cardBorderHover : theme.inputBorder);
                NanoUiRenderer.drawRoundedRect(
                        this.searchX, this.searchY, this.searchW, this.searchH, 6.5F,
                        NanoUiRenderer.mulAlpha(theme.inputBg, alpha),
                        NanoUiRenderer.mulAlpha(searchBrd, alpha),
                        1.0F
                );
                NanoUiRenderer.drawSearchIcon(
                        this.searchX + 12.0F, this.searchY + this.searchH * 0.5F, 9.5F,
                        NanoUiRenderer.mulAlpha(this.searchFocused ? theme.accentFg : theme.textMuted, alpha)
                );
                if (hasQuery) {
                    if (clearSearchHov) {
                        NanoUiRenderer.drawRoundedRect(
                                this.clearSearchX, this.clearSearchY, 18.0F, 18.0F, 4.5F,
                                NanoUiRenderer.mulAlpha(theme.dangerBg, alpha), 0, 0.0F
                        );
                    }
                    NanoUiRenderer.drawCloseIcon(
                            this.clearSearchX + 9.0F, this.clearSearchY + 9.0F, 8.5F,
                            NanoUiRenderer.mulAlpha(clearSearchHov ? theme.danger : theme.textMuted, alpha)
                    );
                } else if (!this.searchFocused) {
                    NanoUiRenderer.drawRoundedRect(
                            this.searchX + this.searchW - 21.0F, this.searchY + 5.0F, 16.0F, 16.0F, 4.0F,
                            NanoUiRenderer.mulAlpha(theme.pillBg, alpha),
                            NanoUiRenderer.mulAlpha(theme.cardBorder, alpha),
                            1.0F
                    );
                }

                // Bouton Fermer ×
                NanoUiRenderer.drawRoundedRect(
                        this.closeBtnX, this.closeBtnY, 26.0F, 26.0F, 6.5F,
                        NanoUiRenderer.mulAlpha(closeHov ? theme.dangerBg : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(closeHov ? theme.danger : theme.cardBorder, alpha),
                        1.0F
                );
                NanoUiRenderer.drawCloseIcon(
                        this.closeBtnX + 13.0F, this.closeBtnY + 13.0F, 9.0F,
                        NanoUiRenderer.mulAlpha(closeHov ? theme.danger : theme.textSecondary, alpha)
                );

                // Conteneurs des 2 colonnes
                int wellBg = NanoUiRenderer.mulAlpha(theme.light ? theme.cardBg : theme.inputBg, alpha * (theme.light ? 0.65F : 0.58F));
                int wellBrd = NanoUiRenderer.mulAlpha(theme.cardBorder, alpha);
                NanoUiRenderer.drawRoundedRect(this.leftColX, this.colY, this.colW, this.colH, 8.5F, wellBg, wellBrd, 1.0F);
                NanoUiRenderer.drawRoundedRect(this.rightColX, this.colY, this.colW, this.colH, 8.5F, wellBg, wellBrd, 1.0F);
                NanoUiRenderer.drawHairlineDivider(this.leftColX + 1.0F, this.colY + COL_HEADER_H, this.colW - 2.0F, false, wellBrd);
                NanoUiRenderer.drawHairlineDivider(this.rightColX + 1.0F, this.colY + COL_HEADER_H, this.colW - 2.0F, false, wellBrd);

                if (inSubfolder) {
                    NanoUiRenderer.drawRoundedRect(
                            this.backPillX, this.backPillY, this.backPillW, this.backPillH, 5.0F,
                            NanoUiRenderer.mulAlpha(backPillHov ? theme.cardBgHover : theme.pillBg, alpha),
                            NanoUiRenderer.mulAlpha(backPillHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                            1.0F
                    );
                    drawArrowLeftIcon(
                            this.backPillX + 11.0F, this.backPillY + this.backPillH * 0.5F, 8.0F,
                            NanoUiRenderer.mulAlpha(backPillHov ? theme.accentFg : theme.textSecondary, alpha)
                    );
                }

                if (this.clearSelectedVisible) {
                    NanoUiRenderer.drawRoundedRect(
                            this.clearSelectedX, this.clearSelectedY, this.clearSelectedW, this.clearSelectedH, 5.0F,
                            NanoUiRenderer.mulAlpha(clearSelHov ? theme.dangerBg : theme.pillBg, alpha),
                            NanoUiRenderer.mulAlpha(clearSelHov ? theme.danger : theme.cardBorder, alpha),
                            1.0F
                    );
                }

                // Footer : Open Folder + Refresh + Pending dot + Cancel + Apply & Done CTA
                NanoUiRenderer.drawSurfacePanel(
                        this.openFolderX, this.openFolderY, this.openFolderW, this.openFolderH, 6.5F,
                        NanoUiRenderer.mulAlpha(openHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(openHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(openHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha * 0.70F),
                        1.0F
                );
                int fBody = openHov ? theme.accentFg : theme.textSecondary;
                int fTab = NanoUiRenderer.lerpColor(fBody, theme.textMuted, 0.25F);
                NanoUiRenderer.drawFolderIcon(
                        this.openFolderX + 15.0F, this.openFolderY + this.openFolderH * 0.5F + 0.5F, 14.0F,
                        false,
                        NanoUiRenderer.mulAlpha(fTab, alpha),
                        NanoUiRenderer.mulAlpha(fBody, alpha),
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha)
                );

                NanoUiRenderer.drawSurfacePanel(
                        this.refreshBtnX, this.refreshBtnY, this.refreshBtnSize, this.refreshBtnSize, 6.5F,
                        NanoUiRenderer.mulAlpha(refreshHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(refreshHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(refreshHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha * 0.70F),
                        1.0F
                );
                NanoUiRenderer.drawResetIcon(
                        this.refreshBtnX + this.refreshBtnSize * 0.5F,
                        this.refreshBtnY + this.refreshBtnSize * 0.5F,
                        11.0F,
                        NanoUiRenderer.mulAlpha(refreshHov ? theme.accentFg : theme.textSecondary, alpha)
                );

                if (pendingChanges && (this.cancelBtnX - (this.refreshBtnX + this.refreshBtnSize)) > 110.0F) {
                    NanoUiRenderer.drawCircle(
                            this.refreshBtnX + this.refreshBtnSize + 13.0F,
                            this.openFolderY + this.openFolderH * 0.5F,
                            3.0F,
                            NanoUiRenderer.mulAlpha(theme.accentFg, alpha)
                    );
                }

                NanoUiRenderer.drawSurfacePanel(
                        this.cancelBtnX, this.cancelBtnY, this.cancelBtnW, this.cancelBtnH, 6.5F,
                        NanoUiRenderer.mulAlpha(cancelHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(cancelHov ? theme.cardBgHover : theme.pillBg, alpha),
                        NanoUiRenderer.mulAlpha(cancelHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha * 0.65F),
                        1.0F
                );

                int applyFill = applyHov
                        ? NanoUiRenderer.lerpColor(theme.accent, theme.light ? theme.textSecondary : 0xFFFFFFFF, 0.14F)
                        : theme.accent;
                NanoUiRenderer.drawRoundedRect(
                        this.applyBtnX, this.applyBtnY, this.applyBtnW, this.applyBtnH, 6.5F,
                        NanoUiRenderer.mulAlpha(applyFill, alpha), 0, 0.0F
                );
                NanoUiRenderer.drawTopHighlight(
                        this.applyBtnX, this.applyBtnY, this.applyBtnW, 6.5F,
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha * 0.65F)
                );
                NanoUiRenderer.drawCheckIcon(
                        this.applyBtnX + 15.0F, this.applyBtnY + this.applyBtnH * 0.5F, 10.5F,
                        NanoUiRenderer.mulAlpha(theme.textOnAccent, alpha)
                );
            } finally {
                NanoUiRenderer.endBatch();
            }

            // Passe 2 : typographie Header, Sous-en-têtes de colonnes et Footer
            titleF.beginBatch();
            try {
                titleF.drawVerticallyCentered(titleTxt, px + 24.0F, py, HEADER_H, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
            } finally {
                titleF.endBatch();
            }

            boldSmallF.beginBatch();
            try {
                float leftTitleX = inSubfolder ? (this.backPillX + this.backPillW + 8.0F) : (this.leftColX + 10.0F);
                String leftColTitle = inSubfolder && this.currentDir != null
                        ? this.currentDir.getName()
                        : (en ? "Available Packs" : "Packs disponibles");
                float maxLeftTitleW = Math.max(60.0F, (this.leftColX + this.colW - 44.0F) - leftTitleX);
                boldSmallF.drawVerticallyCentered(
                        boldSmallF.trimToWidthEllipsis(leftColTitle, maxLeftTitleW),
                        leftTitleX, this.colY, COL_HEADER_H,
                        NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false
                );

                String rightColTitle = en ? "Selected Packs" : "Packs sélectionnés";
                float maxRightTitleW = Math.max(60.0F, (this.clearSelectedVisible ? (this.clearSelectedX - 8.0F) : (this.rightColX + this.colW - 10.0F)) - (this.rightColX + 10.0F));
                boldSmallF.drawVerticallyCentered(
                        boldSmallF.trimToWidthEllipsis(rightColTitle, maxRightTitleW),
                        this.rightColX + 10.0F, this.colY, COL_HEADER_H,
                        NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false
                );

                String applyTxt = en ? "Apply & Done" : "Appliquer";
                boldSmallF.drawVerticallyCentered(
                        applyTxt,
                        this.applyBtnX + 25.0F + (this.applyBtnW - 31.0F) * 0.5F,
                        this.applyBtnY, this.applyBtnH,
                        NanoUiRenderer.mulAlpha(theme.textOnAccent, alpha), true
                );
            } finally {
                boldSmallF.endBatch();
            }

            smallF.beginBatch();
            try {
                if (showHeaderPills) {
                    smallF.drawVerticallyCentered(
                            availPillTxt, availPillX + availPillW * 0.5F, py + 12.0F, 20.0F,
                            NanoUiRenderer.mulAlpha(theme.textSecondary, alpha), true
                    );
                    smallF.drawVerticallyCentered(
                            activePillTxt, activePillX + activePillW * 0.5F, py + 12.0F, 20.0F,
                            NanoUiRenderer.mulAlpha(activeCustomCount > 0 ? theme.accentFg : theme.textSecondary, alpha), true
                    );
                }

                // Texte du champ de recherche
                String searchDisp;
                int searchTxtCol;
                if (!hasQuery && !this.searchFocused) {
                    searchDisp = en ? "Search packs..." : "Rechercher un pack...";
                    searchTxtCol = theme.textMuted;
                } else {
                    boolean showCaret = this.searchFocused && ((nowMs / 460L) & 1L) == 0L;
                    searchDisp = showCaret ? (this.searchQuery + "|") : this.searchQuery;
                    searchTxtCol = theme.textPrimary;
                }
                float maxSearchTxtW = Math.max(24.0F, this.searchW - 46.0F);
                smallF.drawVerticallyCentered(
                        smallF.trimToWidthEllipsis(searchDisp, maxSearchTxtW),
                        this.searchX + 22.0F, this.searchY, this.searchH,
                        NanoUiRenderer.mulAlpha(searchTxtCol, alpha), false
                );
                if (!hasQuery && !this.searchFocused) {
                    smallF.drawVerticallyCentered(
                            "/", this.searchX + this.searchW - 13.0F, this.searchY + 5.0F, 16.0F,
                            NanoUiRenderer.mulAlpha(theme.textMuted, alpha), true
                    );
                }

                if (inSubfolder) {
                    smallF.drawVerticallyCentered(
                            "..", this.backPillX + 19.0F, this.backPillY, this.backPillH,
                            NanoUiRenderer.mulAlpha(backPillHov ? theme.accentFg : theme.textPrimary, alpha), false
                    );
                }

                int shownAvail = countAvailablePacks(availableList);
                String leftBadge = String.valueOf(shownAvail);
                float lbW = smallF.getStringWidth(leftBadge);
                smallF.drawVerticallyCentered(
                        leftBadge, this.leftColX + this.colW - 10.0F - lbW, this.colY, COL_HEADER_H,
                        NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false
                );

                if (this.clearSelectedVisible) {
                    smallF.drawVerticallyCentered(
                            en ? "Clear" : "Vider",
                            this.clearSelectedX + this.clearSelectedW * 0.5F,
                            this.clearSelectedY, this.clearSelectedH,
                            NanoUiRenderer.mulAlpha(clearSelHov ? theme.danger : theme.textSecondary, alpha), true
                    );
                } else {
                    String prioHint = en ? "Top = Priority" : "Haut = Prioritaire";
                    float phW = smallF.getStringWidth(prioHint);
                    smallF.drawVerticallyCentered(
                            prioHint, this.rightColX + this.colW - 10.0F - phW, this.colY, COL_HEADER_H,
                            NanoUiRenderer.mulAlpha(theme.textMuted, alpha), false
                    );
                }

                String openTxt = en ? "Open Folder" : "Ouvrir le dossier";
                smallF.drawVerticallyCentered(
                        openTxt, this.openFolderX + 26.0F, this.openFolderY, this.openFolderH,
                        NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false
                );

                if (pendingChanges && (this.cancelBtnX - (this.refreshBtnX + this.refreshBtnSize)) > 110.0F) {
                    String pendingTxt = en ? "Unsaved changes" : "Non appliqué";
                    float maxPendingW = (this.cancelBtnX - 10.0F) - (this.refreshBtnX + this.refreshBtnSize + 21.0F);
                    smallF.drawVerticallyCentered(
                            smallF.trimToWidthEllipsis(pendingTxt, maxPendingW),
                            this.refreshBtnX + this.refreshBtnSize + 21.0F,
                            this.openFolderY, this.openFolderH,
                            NanoUiRenderer.mulAlpha(theme.accentFg, alpha), false
                    );
                }

                smallF.drawVerticallyCentered(
                        en ? "Cancel" : "Annuler",
                        this.cancelBtnX + this.cancelBtnW * 0.5F,
                        this.cancelBtnY, this.cancelBtnH,
                        NanoUiRenderer.mulAlpha(cancelHov ? theme.textPrimary : theme.textSecondary, alpha), true
                );
            } finally {
                smallF.endBatch();
            }

            // Passe 3 : Colonne gauche (Available Packs) avec glScissor dédié
            int leftHover = renderColumnList(
                    mc, true, this.leftColX, this.listY, this.colW, this.listH,
                    availableList, this.leftScroll, this.leftMaxScroll,
                    dmx, dmy, alpha, theme, en, boldSmallF, smallF
            );
            if (leftHover >= 0) {
                hoveredElement = leftHover;
            }

            // Passe 4 : Colonne droite (Selected Packs) avec glScissor dédié
            int rightHover = renderColumnList(
                    mc, false, this.rightColX, this.listY, this.colW, this.listH,
                    selectedList, this.rightScroll, this.rightMaxScroll,
                    dmx, dmy, alpha, theme, en, boldSmallF, smallF
            );
            if (rightHover >= 0) {
                hoveredElement = rightHover;
            }

            return hoveredElement;
        }

        private int renderColumnList(
                Minecraft mc,
                boolean isAvailableCol,
                float colX,
                float vpY,
                float cW,
                float vpH,
                List<ResourcePackListEntry> entries,
                float scroll,
                float maxScroll,
                float dmx,
                float dmy,
                float alpha,
                UiThemePalette theme,
                boolean en,
                SmoothFontRenderer boldSmallF,
                SmoothFontRenderer smallF
        ) {
            int hoveredId = -1;
            int total = entries != null ? entries.size() : 0;
            int customSelectedCount = isAvailableCol ? 0 : countCustomSelected(entries);
            float itemX = colX + 7.0F;
            float itemW = this.cardW;
            boolean inViewport = NanoUiRenderer.inside(dmx, dmy, colX, vpY, cW, vpH);

            NanoUiRenderer.enableDesktopScissor(mc, colX + 1.0F, vpY + this.currentOpenSlideY, cW - 2.0F, vpH);
            try {
                if (isAvailableCol) {
                    this.emptyCtaAction = 0;
                }
                if (total == 0) {
                    if (isAvailableCol) {
                        hoveredId = renderAvailableEmptyState(colX, vpY, cW, vpH, dmx, dmy, alpha, theme, en, boldSmallF, smallF);
                    }
                    return hoveredId;
                }

                int firstIdx = Math.max(0, (int) Math.floor((scroll - 4.0F) / CARD_STRIDE));
                int lastIdx = Math.min(total - 1, (int) Math.ceil((scroll + vpH + 4.0F) / CARD_STRIDE));

                // 1) Formes des cartes, boutons d'action & icônes dossiers en 1 batch SDF
                NanoUiRenderer.beginBatch();
                try {
                    for (int i = firstIdx; i <= lastIdx; i++) {
                        ResourcePackListEntry entry = entries.get(i);
                        if (entry == null) {
                            continue;
                        }
                        float cy = vpY + 4.0F + i * CARD_STRIDE - scroll;
                        if (cy + CARD_H < vpY - 2.0F || cy > vpY + vpH + 2.0F) {
                            continue;
                        }
                        boolean isFolder = entry instanceof FolderEntry;
                        boolean isDefault = entry instanceof ResourcePackListEntryDefault;
                        boolean cardHov = inViewport && NanoUiRenderer.inside(dmx, dmy, itemX, cy, itemW, CARD_H);
                        if (cardHov) {
                            hoveredId = (isAvailableCol ? 2000 : 5000) + i;
                        }

                        // Survol élevé surfaceElevated + top highlight
                        int bg = cardHov
                                ? theme.surfaceElevated
                                : (isDefault ? NanoUiRenderer.mulAlpha(theme.cardBg, 0.78F) : theme.cardBg);
                        int brd = cardHov
                                ? theme.cardBorderHover
                                : (isDefault ? NanoUiRenderer.mulAlpha(theme.cardBorder, 0.85F) : theme.cardBorder);
                        if (cardHov) {
                            NanoUiRenderer.drawSurfacePanel(
                                    itemX, cy, itemW, CARD_H, 8.0F,
                                    NanoUiRenderer.mulAlpha(bg, alpha),
                                    NanoUiRenderer.mulAlpha(bg, alpha),
                                    NanoUiRenderer.mulAlpha(brd, alpha),
                                    NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha),
                                    1.0F
                            );
                        } else {
                            NanoUiRenderer.drawRoundedRect(
                                    itemX, cy, itemW, CARD_H, 8.0F,
                                    NanoUiRenderer.mulAlpha(bg, alpha),
                                    NanoUiRenderer.mulAlpha(brd, alpha),
                                    1.0F
                            );
                        }

                        // Liseré accent gauche discret sur les packs actifs sélectionnés (hors Default)
                        if (!isAvailableCol && !isDefault) {
                            NanoUiRenderer.drawRoundedRect(
                                    itemX + 2.5F, cy + 12.0F, 2.2F, CARD_H - 24.0F, 1.1F,
                                    NanoUiRenderer.mulAlpha(theme.accentFg, alpha * (cardHov ? 1.0F : 0.78F)),
                                    0, 0.0F
                            );
                        }

                        // Fond de la miniature 38x38 (ou icône dossier)
                        float iconX = itemX + 8.0F;
                        float iconY = cy + 8.0F;
                        if (isFolder) {
                            FolderEntry fe = (FolderEntry) entry;
                            int fBg = cardHov ? theme.accentSoft : theme.pillBg;
                            int fBrd = cardHov ? theme.cardBorderActive : theme.cardBorder;
                            NanoUiRenderer.drawRoundedRect(
                                    iconX, iconY, THUMB_SIZE, THUMB_SIZE, 6.0F,
                                    NanoUiRenderer.mulAlpha(fBg, alpha),
                                    NanoUiRenderer.mulAlpha(fBrd, alpha),
                                    1.0F
                            );
                            int bodyCol = cardHov ? theme.accentFg : NanoUiRenderer.lerpColor(theme.accentFg, theme.textSecondary, 0.30F);
                            int tabCol = NanoUiRenderer.lerpColor(bodyCol, theme.textMuted, 0.22F);
                            NanoUiRenderer.drawFolderIcon(
                                    iconX + THUMB_SIZE * 0.5F, iconY + THUMB_SIZE * 0.5F + 0.5F, 22.0F,
                                    fe.isParentLink(),
                                    NanoUiRenderer.mulAlpha(tabCol, alpha),
                                    NanoUiRenderer.mulAlpha(bodyCol, alpha),
                                    NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha)
                            );
                        } else {
                            NanoUiRenderer.drawRoundedRect(
                                    iconX, iconY, THUMB_SIZE, THUMB_SIZE, 5.0F,
                                    NanoUiRenderer.mulAlpha(theme.pillBg, alpha), 0, 0.0F
                            );
                        }

                        // Boutons d'action nets
                        if (isAvailableCol) {
                            float btnX = itemX + itemW - 34.0F;
                            float btnY = cy + 14.0F;
                            boolean btnHov = inViewport && NanoUiRenderer.inside(dmx, dmy, btnX, btnY, 26.0F, 26.0F);
                            if (isFolder) {
                                NanoUiRenderer.drawRoundedRect(
                                        btnX, btnY, 26.0F, 26.0F, 6.0F,
                                        NanoUiRenderer.mulAlpha(cardHov ? theme.accentSoft : theme.pillBg, alpha),
                                        NanoUiRenderer.mulAlpha(cardHov ? theme.cardBorderActive : theme.cardBorder, alpha),
                                        1.0F
                                );
                                drawArrowRightIcon(
                                        btnX + 13.0F, btnY + 13.0F, 10.5F,
                                        NanoUiRenderer.mulAlpha(cardHov ? theme.accentFg : theme.textSecondary, alpha)
                                );
                            } else {
                                if (btnHov) {
                                    hoveredId = 3000 + i;
                                    setTooltip(en ? "Add pack (or double-click)" : "Activer le pack (ou double-clic)", dmx, dmy);
                                }
                                int aBg = btnHov ? theme.accent : (cardHov ? theme.accentSoft : theme.pillBg);
                                int aBrd = btnHov ? 0 : (cardHov ? theme.cardBorderActive : theme.cardBorder);
                                int aIcon = btnHov ? theme.textOnAccent : (cardHov ? theme.accentFg : theme.textSecondary);
                                NanoUiRenderer.drawRoundedRect(
                                        btnX, btnY, 26.0F, 26.0F, 6.0F,
                                        NanoUiRenderer.mulAlpha(aBg, alpha),
                                        NanoUiRenderer.mulAlpha(aBrd, alpha),
                                        btnHov ? 0.0F : 1.0F
                                );
                                drawPlusIcon(btnX + 13.0F, btnY + 13.0F, 10.5F, NanoUiRenderer.mulAlpha(aIcon, alpha));
                            }
                        } else if (!isDefault) {
                            // Selected non-Default : ↑, ↓, ×
                            float btnSize = 22.0F;
                            float btnGap = 4.0F;
                            float btnY = cy + 16.0F;
                            float rmX = itemX + itemW - 8.0F - btnSize;
                            float dnX = rmX - btnGap - btnSize;
                            float upX = dnX - btnGap - btnSize;

                            boolean canUp = i > 0;
                            boolean canDn = i < customSelectedCount - 1;
                            boolean upHov = canUp && inViewport && NanoUiRenderer.inside(dmx, dmy, upX, btnY, btnSize, btnSize);
                            boolean dnHov = canDn && inViewport && NanoUiRenderer.inside(dmx, dmy, dnX, btnY, btnSize, btnSize);
                            boolean rmHov = inViewport && NanoUiRenderer.inside(dmx, dmy, rmX, btnY, btnSize, btnSize);

                            if (upHov) {
                                hoveredId = 6000 + i * 3;
                                setTooltip(en ? "Move up (higher priority)" : "Monter (plus prioritaire)", dmx, dmy);
                            } else if (dnHov) {
                                hoveredId = 6000 + i * 3 + 1;
                                setTooltip(en ? "Move down (lower priority)" : "Descendre (moins prioritaire)", dmx, dmy);
                            } else if (rmHov) {
                                hoveredId = 6000 + i * 3 + 2;
                                setTooltip(en ? "Remove pack" : "Retirer le pack", dmx, dmy);
                            }

                            // Bouton ↑
                            float upAlpha = canUp ? alpha : alpha * 0.35F;
                            NanoUiRenderer.drawRoundedRect(
                                    upX, btnY, btnSize, btnSize, 5.5F,
                                    NanoUiRenderer.mulAlpha(upHov ? theme.accentSoft : theme.pillBg, upAlpha),
                                    NanoUiRenderer.mulAlpha(upHov ? theme.cardBorderActive : theme.cardBorder, upAlpha),
                                    1.0F
                            );
                            drawArrowUpIcon(
                                    upX + btnSize * 0.5F, btnY + btnSize * 0.5F, 9.5F,
                                    NanoUiRenderer.mulAlpha(upHov ? theme.accentFg : theme.textSecondary, upAlpha)
                            );

                            // Bouton ↓
                            float dnAlpha = canDn ? alpha : alpha * 0.35F;
                            NanoUiRenderer.drawRoundedRect(
                                    dnX, btnY, btnSize, btnSize, 5.5F,
                                    NanoUiRenderer.mulAlpha(dnHov ? theme.accentSoft : theme.pillBg, dnAlpha),
                                    NanoUiRenderer.mulAlpha(dnHov ? theme.cardBorderActive : theme.cardBorder, dnAlpha),
                                    1.0F
                            );
                            drawArrowDownIcon(
                                    dnX + btnSize * 0.5F, btnY + btnSize * 0.5F, 9.5F,
                                    NanoUiRenderer.mulAlpha(dnHov ? theme.accentFg : theme.textSecondary, dnAlpha)
                            );

                            // Bouton ×
                            NanoUiRenderer.drawRoundedRect(
                                    rmX, btnY, btnSize, btnSize, 5.5F,
                                    NanoUiRenderer.mulAlpha(rmHov ? theme.dangerBg : theme.pillBg, alpha),
                                    NanoUiRenderer.mulAlpha(rmHov ? theme.danger : theme.cardBorder, alpha),
                                    1.0F
                            );
                            NanoUiRenderer.drawCloseIcon(
                                    rmX + btnSize * 0.5F, btnY + btnSize * 0.5F, 8.5F,
                                    NanoUiRenderer.mulAlpha(rmHov ? theme.danger : theme.textSecondary, alpha)
                            );
                        } else {
                            // Pastille "Pinned / Base" pour Default
                            String pinLbl = en ? "Base" : "Base";
                            float pinW = Math.max(40.0F, smallF.getStringWidth(pinLbl) + 14.0F);
                            NanoUiRenderer.drawPillBadge(
                                    itemX + itemW - 8.0F - pinW, cy + 17.0F, pinW, 20.0F,
                                    theme.pillBg, theme.cardBorder, alpha
                            );
                        }
                    }
                } finally {
                    NanoUiRenderer.endBatch();
                }

                // 2) Vraies miniatures 38x38 px des packs (pack.png)
                for (int i = firstIdx; i <= lastIdx; i++) {
                    ResourcePackListEntry entry = entries.get(i);
                    if (entry == null || entry instanceof FolderEntry) {
                        continue;
                    }
                    float cy = vpY + 4.0F + i * CARD_STRIDE - scroll;
                    if (cy + CARD_H < vpY - 2.0F || cy > vpY + vpH + 2.0F) {
                        continue;
                    }
                    drawPackThumbnail(mc, entry, itemX + 8.0F, cy + 8.0F, THUMB_SIZE, alpha);
                }

                // 3) Cadre fin 1px sur les miniatures + badge d'incompatibilité éventuel
                NanoUiRenderer.beginBatch();
                try {
                    for (int i = firstIdx; i <= lastIdx; i++) {
                        ResourcePackListEntry entry = entries.get(i);
                        if (entry == null || entry instanceof FolderEntry) {
                            continue;
                        }
                        float cy = vpY + 4.0F + i * CARD_STRIDE - scroll;
                        if (cy + CARD_H < vpY - 2.0F || cy > vpY + vpH + 2.0F) {
                            continue;
                        }
                        boolean cardHov = inViewport && NanoUiRenderer.inside(dmx, dmy, itemX, cy, itemW, CARD_H);
                        NanoUiRenderer.drawRoundedRect(
                                itemX + 8.0F, cy + 8.0F, THUMB_SIZE, THUMB_SIZE, 5.0F,
                                0x00000000,
                                NanoUiRenderer.mulAlpha(cardHov ? theme.cardBorderHover : theme.cardBorder, alpha),
                                1.0F
                        );
                        if (entry instanceof ResourcePackListEntryFound) {
                            int fmt = getPackFormatSafe(((ResourcePackListEntryFound) entry).func_148318_i());
                            if (fmt != 1) {
                                float badgeX = itemX + 8.0F + THUMB_SIZE - 11.0F;
                                float badgeY = cy + 8.0F + THUMB_SIZE - 11.0F;
                                float bcx = badgeX + 5.5F;
                                float bcy = badgeY + 5.5F;
                                NanoUiRenderer.drawCircle(bcx, bcy, 5.5F, NanoUiRenderer.mulAlpha(theme.warning, alpha));
                                int glyphCol = NanoUiRenderer.mulAlpha(0xFF09090B, alpha);
                                NanoUiRenderer.drawLine(bcx, bcy - 2.6F, bcx, bcy + 0.4F, 1.35F, glyphCol);
                                NanoUiRenderer.drawCircle(bcx, bcy + 2.4F, 0.85F, glyphCol);
                                if (inViewport && NanoUiRenderer.inside(dmx, dmy, badgeX, badgeY, 12.0F, 12.0F)) {
                                    setTooltip(
                                            en ? ("Made for another MC version (format " + fmt + ")")
                                                    : ("Conçu pour une autre version MC (format " + fmt + ")"),
                                            dmx, dmy
                                    );
                                }
                            }
                        }
                    }
                } finally {
                    NanoUiRenderer.endBatch();
                }

                // 4) Titres en gras (codes § propres et adaptés au thème)
                boolean textShadow = !theme.light;
                boldSmallF.beginBatch();
                try {
                    for (int i = firstIdx; i <= lastIdx; i++) {
                        ResourcePackListEntry entry = entries.get(i);
                        if (entry == null) {
                            continue;
                        }
                        float cy = vpY + 4.0F + i * CARD_STRIDE - scroll;
                        if (cy + CARD_H < vpY - 2.0F || cy > vpY + vpH + 2.0F) {
                            continue;
                        }
                        float textX = itemX + 54.0F;
                        float rightReserve = computeCardRightReserve(isAvailableCol, entry, smallF);
                        float maxTextW = Math.max(48.0F, itemW - 54.0F - rightReserve - 8.0F);

                        String rawTitle = resolveEntryTitle(entry, en);
                        String formattedTitle = (entry instanceof FolderEntry || entry instanceof ResourcePackListEntryDefault)
                                ? rawTitle
                                : formatDisplayPackTitle(rawTitle, theme);
                        String trimmedTitle = boldSmallF.trimToWidthEllipsis(formattedTitle, maxTextW);
                        int titleCol = (entry instanceof FolderEntry)
                                ? (inViewport && NanoUiRenderer.inside(dmx, dmy, itemX, cy, itemW, CARD_H) ? theme.accentFg : theme.textPrimary)
                                : theme.textPrimary;
                        boldSmallF.drawBatchedScaled(
                                trimmedTitle,
                                textX,
                                cy + 8.0F,
                                1.0F,
                                NanoUiRenderer.mulAlpha(titleCol, alpha),
                                textShadow,
                                false
                        );
                    }
                } finally {
                    boldSmallF.endBatch();
                }

                // 5) Descriptions 1-2 lignes + badges Base
                smallF.beginBatch();
                try {
                    for (int i = firstIdx; i <= lastIdx; i++) {
                        ResourcePackListEntry entry = entries.get(i);
                        if (entry == null) {
                            continue;
                        }
                        float cy = vpY + 4.0F + i * CARD_STRIDE - scroll;
                        if (cy + CARD_H < vpY - 2.0F || cy > vpY + vpH + 2.0F) {
                            continue;
                        }
                        float textX = itemX + 54.0F;
                        float rightReserve = computeCardRightReserve(isAvailableCol, entry, smallF);
                        float maxTextW = Math.max(48.0F, itemW - 54.0F - rightReserve - 8.0F);

                        String desc = resolveEntryDescription(mc, entry, en, theme);
                        smallF.drawWrappedText(
                                desc,
                                textX,
                                cy + 23.5F,
                                maxTextW,
                                2,
                                12.0F,
                                NanoUiRenderer.mulAlpha(theme.textSecondary, alpha),
                                false
                        );

                        if (!isAvailableCol && entry instanceof ResourcePackListEntryDefault) {
                            String pinLbl = "Base";
                            float pinW = Math.max(40.0F, smallF.getStringWidth(pinLbl) + 14.0F);
                            smallF.drawVerticallyCentered(
                                    pinLbl,
                                    itemX + itemW - 8.0F - pinW * 0.5F,
                                    cy + 17.0F,
                                    20.0F,
                                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha),
                                    true
                            );
                        }
                    }
                } finally {
                    smallF.endBatch();
                }

                // 6) Fondus de bord supérieur/inférieur + scrollbar interactive
                if (maxScroll > 0.5F) {
                    NanoUiRenderer.beginBatch();
                    try {
                        int fadeBg = NanoUiRenderer.mulAlpha(theme.shellBg, alpha);
                        NanoUiRenderer.drawScrollEdgeFades(colX + 1.0F, vpY, cW - 2.0F, vpH, scroll, maxScroll, fadeBg);
                        float sbX = colX + cW - 7.5F;
                        int sbId = isAvailableCol ? 1 : 2;
                        boolean sbHov = NanoUiRenderer.inside(dmx, dmy, sbX - 4.0F, vpY, 11.0F, vpH);
                        NanoUiRenderer.drawScrollbar(
                                sbX, vpY + 5.0F, 3.0F, vpH - 10.0F,
                                scroll, maxScroll, vpH,
                                sbHov, this.activeScrollbar == sbId, theme, alpha
                        );
                    } finally {
                        NanoUiRenderer.endBatch();
                    }
                }
            } finally {
                GL11.glDisable(GL11.GL_SCISSOR_TEST);
            }

            return hoveredId;
        }

        private float computeCardRightReserve(boolean isAvailableCol, ResourcePackListEntry entry, SmoothFontRenderer smallF) {
            if (isAvailableCol) {
                return 34.0F;
            }
            if (entry instanceof ResourcePackListEntryDefault) {
                return Math.max(40.0F, smallF.getStringWidth("Base") + 14.0F) + 8.0F;
            }
            return 82.0F; // 3 boutons 22px + 2*4px gap + 8px marge
        }

        private int renderAvailableEmptyState(
                float colX,
                float vpY,
                float cW,
                float vpH,
                float dmx,
                float dmy,
                float alpha,
                UiThemePalette theme,
                boolean en,
                SmoothFontRenderer boldSmallF,
                SmoothFontRenderer smallF
        ) {
            boolean hasQuery = this.searchQuery != null && !this.searchQuery.trim().isEmpty();
            boolean hasAnyDiscovered = !this.allDiscoveredPacks.isEmpty();
            float midX = colX + cW * 0.5F;
            float midY = vpY + vpH * 0.44F;

            String headline;
            String subline;
            String ctaLabel = null;
            int ctaCode = 0;

            if (hasQuery) {
                headline = en ? "No matching packs" : "Aucun pack trouvé";
                subline = en ? "Try another keyword or clear search" : "Essayez un autre mot-clé ou effacez la recherche";
                ctaLabel = en ? "Clear search" : "Effacer la recherche";
                ctaCode = 1;
            } else if (!hasAnyDiscovered) {
                headline = en ? "No resource packs installed" : "Aucun pack installé";
                subline = en ? "Drop .zip packs into your folder" : "Déposez vos packs .zip dans le dossier";
                ctaLabel = en ? "Open Folder" : "Ouvrir le dossier";
                ctaCode = 2;
            } else {
                headline = en ? "All packs are active" : "Tous les packs sont actifs";
                subline = en ? "Remove a pack on the right to move it back" : "Retirez un pack à droite pour le désactiver";
            }

            boolean ctaHov = false;
            if (ctaLabel != null) {
                this.emptyCtaW = Math.max(106.0F, smallF.getStringWidth(ctaLabel) + 24.0F);
                this.emptyCtaH = 26.0F;
                this.emptyCtaX = midX - this.emptyCtaW * 0.5F;
                this.emptyCtaY = midY + 34.0F;
                this.emptyCtaAction = ctaCode;
                ctaHov = NanoUiRenderer.inside(dmx, dmy, this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH);

                NanoUiRenderer.beginBatch();
                try {
                    NanoUiRenderer.drawRoundedRect(
                            this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH, 6.5F,
                            NanoUiRenderer.mulAlpha(ctaHov ? theme.accentSoft : theme.pillBg, alpha),
                            NanoUiRenderer.mulAlpha(ctaHov ? theme.cardBorderActive : theme.cardBorder, alpha),
                            1.0F
                    );
                } finally {
                    NanoUiRenderer.endBatch();
                }
            }

            boldSmallF.drawCentered(headline, midX, midY - 6.0F, NanoUiRenderer.mulAlpha(theme.textPrimary, alpha), false);
            smallF.drawCentered(
                    smallF.trimToWidthEllipsis(subline, cW - 28.0F),
                    midX, midY + 12.0F,
                    NanoUiRenderer.mulAlpha(theme.textMuted, alpha),
                    false
            );
            if (ctaLabel != null) {
                smallF.drawVerticallyCentered(
                        ctaLabel,
                        midX, this.emptyCtaY, this.emptyCtaH,
                        NanoUiRenderer.mulAlpha(ctaHov ? theme.accentFg : theme.textPrimary, alpha),
                        true
                );
            }
            return ctaHov ? 1099 : -1;
        }

        private void drawPackThumbnail(
                Minecraft mc,
                ResourcePackListEntry entry,
                float x,
                float y,
                float size,
                float alpha
        ) {
            if (mc == null || mc.getTextureManager() == null || alpha <= 0.01F) {
                return;
            }
            TextureManager tm = mc.getTextureManager();
            boolean bound = false;
            try {
                if (entry instanceof ResourcePackListEntryFound) {
                    ResourcePackRepository.Entry repoEntry = ((ResourcePackListEntryFound) entry).func_148318_i();
                    if (repoEntry != null) {
                        repoEntry.bindTexturePackIcon(tm);
                        bound = true;
                    }
                } else if (entry instanceof ResourcePackListEntryDefault) {
                    ResourceLocation iconLoc = extractDefaultEntryIcon((ResourcePackListEntryDefault) entry);
                    if (iconLoc == null) {
                        iconLoc = ensureFallbackDefaultIcon(mc);
                    }
                    if (iconLoc != null) {
                        tm.bindTexture(iconLoc);
                        bound = true;
                    }
                }
            } catch (Exception | LinkageError ignored) {
                bound = false;
            }
            if (!bound) {
                ResourceLocation fb = ensureFallbackDefaultIcon(mc);
                if (fb == null) {
                    return;
                }
                try {
                    tm.bindTexture(fb);
                } catch (Exception | LinkageError ignored) {
                    return;
                }
            }

            GlStateCache.unbindVertexArray();
            GlStateManager.setActiveTexture(OpenGlHelper.defaultTexUnit);
            GlStateManager.disableLighting();
            GlStateManager.disableDepth();
            GlStateManager.disableCull();
            GlStateManager.enableTexture2D();
            GlStateManager.enableBlend();
            GlStateManager.disableAlpha();
            GlStateManager.tryBlendFuncSeparate(
                    GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA,
                    GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA
            );
            GlStateManager.color(1.0F, 1.0F, 1.0F, alpha);

            boolean began = false;
            try {
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);

                Tessellator tess = Tessellator.getInstance();
                WorldRenderer wr = tess.getWorldRenderer();
                wr.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
                began = true;
                wr.pos(x, y + size, 0.0D).tex(0.0D, 1.0D).endVertex();
                wr.pos(x + size, y + size, 0.0D).tex(1.0D, 1.0D).endVertex();
                wr.pos(x + size, y, 0.0D).tex(1.0D, 0.0D).endVertex();
                wr.pos(x, y, 0.0D).tex(0.0D, 0.0D).endVertex();
                tess.draw();
                began = false;
            } finally {
                if (began) {
                    try {
                        Tessellator.getInstance().getWorldRenderer().finishDrawing();
                    } catch (Exception ignored) {
                    }
                }
                GlStateManager.enableCull();
                GlStateCache.unbindVertexArray();
                GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
                GlStateManager.enableAlpha();
            }
        }

        private ResourceLocation ensureFallbackDefaultIcon(Minecraft mc) {
            if (this.fallbackDefaultIcon != null) {
                return this.fallbackDefaultIcon;
            }
            if (mc == null || mc.getTextureManager() == null) {
                return null;
            }
            DynamicTexture dyn = null;
            try {
                IResourcePack defPack = mc.getResourcePackRepository() != null
                        ? mc.getResourcePackRepository().rprDefaultResourcePack
                        : mc.mcDefaultResourcePack;
                if (defPack != null) {
                    BufferedImage img = defPack.getPackImage();
                    if (img != null) {
                        dyn = new DynamicTexture(img);
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
            if (dyn == null) {
                dyn = TextureUtil.missingTexture;
            }
            try {
                this.fallbackDefaultIcon = mc.getTextureManager().getDynamicTextureLocation("purefps_default_pack", dyn);
            } catch (Exception | LinkageError ignored) {
                this.fallbackDefaultIcon = null;
            }
            return this.fallbackDefaultIcon;
        }

        private String resolveEntryTitle(ResourcePackListEntry entry, boolean en) {
            if (entry instanceof ResourcePackListEntryFound) {
                ResourcePackRepository.Entry re = ((ResourcePackListEntryFound) entry).func_148318_i();
                return (re != null && re.getResourcePackName() != null) ? re.getResourcePackName() : "";
            }
            if (entry instanceof ResourcePackListEntryDefault) {
                return en ? "Default" : "Par défaut";
            }
            if (entry instanceof FolderEntry) {
                return ((FolderEntry) entry).getDisplayTitle();
            }
            return "";
        }

        private String resolveEntryDescription(
                Minecraft mc,
                ResourcePackListEntry entry,
                boolean en,
                UiThemePalette theme
        ) {
            if (entry instanceof ResourcePackListEntryFound) {
                ResourcePackRepository.Entry re = ((ResourcePackListEntryFound) entry).func_148318_i();
                String raw = (re != null && re.getTexturePackDescription() != null) ? re.getTexturePackDescription() : "";
                return formatDisplayPackDescription(raw, theme);
            }
            if (entry instanceof ResourcePackListEntryDefault) {
                return resolveDefaultDescription(mc, en, theme);
            }
            if (entry instanceof FolderEntry) {
                return ((FolderEntry) entry).getDisplaySubtitle();
            }
            return "";
        }

        private String resolveDefaultDescription(Minecraft mc, boolean en, UiThemePalette theme) {
            if (this.cachedDefaultDesc != null && this.cachedDefaultDescEn == en) {
                return formatDisplayPackDescription(this.cachedDefaultDesc, theme);
            }
            String desc = null;
            if (mc != null && mc.getResourcePackRepository() != null) {
                ResourcePackRepository repo = mc.getResourcePackRepository();
                if (repo.rprDefaultResourcePack != null && repo.rprMetadataSerializer != null) {
                    try {
                        PackMetadataSection meta = repo.rprDefaultResourcePack.getPackMetadata(repo.rprMetadataSerializer, "pack");
                        if (meta != null && meta.getPackDescription() != null) {
                            desc = meta.getPackDescription().getFormattedText();
                        }
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
            if (desc == null || desc.trim().isEmpty()) {
                desc = en ? "The default look of Minecraft" : "L'apparence par défaut de Minecraft";
            }
            this.cachedDefaultDesc = desc;
            this.cachedDefaultDescEn = en;
            return formatDisplayPackDescription(desc, theme);
        }

        private void setTooltip(String text, float x, float y) {
            this.pendingTooltip = text;
            this.pendingTooltipX = x;
            this.pendingTooltipY = y;
        }

        private void drawForegroundTooltip(
                float dw,
                float dh,
                float alpha,
                UiThemePalette theme,
                SmoothFontRenderer smallF
        ) {
            if (this.pendingTooltip == null || this.pendingTooltip.isEmpty()) {
                return;
            }
            float padX = 9.0F;
            float tipH = 22.0F;
            float tipW = Math.min(dw - 20.0F, smallF.getStringWidth(this.pendingTooltip) + padX * 2.0F);
            float tx = NanoUiRenderer.clamp(this.pendingTooltipX - tipW * 0.5F, 10.0F, Math.max(10.0F, dw - tipW - 10.0F));
            float ty = this.pendingTooltipY - tipH - 10.0F;
            if (ty < 10.0F) {
                ty = Math.min(dh - tipH - 10.0F, this.pendingTooltipY + 16.0F);
            }
            NanoUiRenderer.beginBatch();
            try {
                NanoUiRenderer.drawElevationShadow(tx, ty, tipW, tipH, 6.0F, theme, false, alpha * 0.85F);
                NanoUiRenderer.drawSurfacePanel(
                        tx, ty, tipW, tipH, 6.0F,
                        NanoUiRenderer.mulAlpha(theme.surfaceElevated, alpha),
                        NanoUiRenderer.mulAlpha(theme.surfaceElevated, alpha),
                        NanoUiRenderer.mulAlpha(theme.shellBorder, alpha),
                        NanoUiRenderer.mulAlpha(theme.innerHighlight, alpha),
                        1.0F
                );
            } finally {
                NanoUiRenderer.endBatch();
            }
            smallF.drawVerticallyCentered(
                    smallF.trimToWidthEllipsis(this.pendingTooltip, tipW - padX * 2.0F),
                    tx + tipW * 0.5F, ty, tipH,
                    NanoUiRenderer.mulAlpha(theme.textPrimary, alpha),
                    true
            );
        }

        public void mouseClicked(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                GuiScreen parentScreen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                int mouseButton
        ) {
            if (mc == null) {
                return;
            }
            float dw = NanoUiRenderer.desktopWidth(mc);
            float dh = NanoUiRenderer.desktopHeight(mc);
            float dmx = NanoUiRenderer.desktopEventMouseX(mc);
            float dmy = NanoUiRenderer.desktopEventMouseY(mc);
            boolean en = PureFPSConfig.isEnglish();

            SmoothFontRenderer titleF = SmoothFontRenderer.uiCardTitle();
            SmoothFontRenderer boldSmallF = SmoothFontRenderer.uiBoldSmall();
            SmoothFontRenderer smallF = SmoothFontRenderer.uiSmall();
            int availDisplayCount = !this.searchQuery.trim().isEmpty()
                    ? countAvailablePacks(availableList)
                    : countTotalUnselectedPacks(selectedList);
            int activeCustomCount = countCustomSelected(selectedList);
            computeLayout(dw, dh, titleF, smallF, boldSmallF, en, availDisplayCount, activeCustomCount);

            // Clic droit dans la barre de recherche -> efface et focus
            if (mouseButton == 1 && NanoUiRenderer.inside(dmx, dmy, this.searchX, this.searchY, this.searchW, this.searchH)) {
                this.searchQuery = "";
                persistedSearchQuery = "";
                this.searchFocused = true;
                rebuildAvailableList(screen, availableList, selectedList, true);
                MashAudioEngine.playClick();
                return;
            }
            if (mouseButton != 0) {
                return;
            }

            // 1. Bouton fermer ×
            if (NanoUiRenderer.inside(dmx, dmy, this.closeBtnX, this.closeBtnY, 26.0F, 26.0F)) {
                cancelAndClose(mc, parentScreen);
                return;
            }

            // 2. Bouton clear search ×
            boolean hasQuery = this.searchQuery != null && !this.searchQuery.isEmpty();
            if (hasQuery && NanoUiRenderer.inside(dmx, dmy, this.clearSearchX, this.clearSearchY, 18.0F, 18.0F)) {
                this.searchQuery = "";
                persistedSearchQuery = "";
                this.searchFocused = true;
                rebuildAvailableList(screen, availableList, selectedList, true);
                MashAudioEngine.playClick();
                return;
            }

            // 3. Champ de recherche
            if (NanoUiRenderer.inside(dmx, dmy, this.searchX, this.searchY, this.searchW, this.searchH)) {
                this.searchFocused = true;
                MashAudioEngine.playClick();
                return;
            }
            this.searchFocused = false;

            // 4. Footer : Open Folder, Refresh, Cancel, Apply & Done
            if (NanoUiRenderer.inside(dmx, dmy, this.openFolderX, this.openFolderY, this.openFolderW, this.openFolderH)) {
                File dir = resolveResourcePacksDir(mc, this.currentDir);
                openFolderInFileManager(dir);
                MashAudioEngine.playClick();
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, this.refreshBtnX, this.refreshBtnY, this.refreshBtnSize, this.refreshBtnSize)) {
                rescanPacksFolder(screen, mc, availableList, selectedList);
                MashAudioEngine.playClick();
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, this.cancelBtnX, this.cancelBtnY, this.cancelBtnW, this.cancelBtnH)) {
                cancelAndClose(mc, parentScreen);
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, this.applyBtnX, this.applyBtnY, this.applyBtnW, this.applyBtnH)) {
                applyAndClose(mc, parentScreen, selectedList);
                return;
            }

            // 5. Boutons des sous-en-têtes de colonnes (< .. et Clear)
            if (this.backPillVisible && NanoUiRenderer.inside(dmx, dmy, this.backPillX, this.backPillY, this.backPillW, this.backPillH)) {
                if (navigateToParent(screen, availableList, selectedList)) {
                    MashAudioEngine.playClick();
                }
                return;
            }
            if (this.clearSelectedVisible && NanoUiRenderer.inside(dmx, dmy, this.clearSelectedX, this.clearSelectedY, this.clearSelectedW, this.clearSelectedH)) {
                clearAllSelectedPacks(screen, availableList, selectedList);
                return;
            }

            // 6. Scrollbars interactives (clic piste ou prise curseur)
            if (tryStartScrollbarDrag(1, this.leftColX, this.listY, this.colW, this.listH, this.leftScroll, this.leftMaxScroll, dmx, dmy)) {
                return;
            }
            if (tryStartScrollbarDrag(2, this.rightColX, this.listY, this.colW, this.listH, this.rightScroll, this.rightMaxScroll, dmx, dmy)) {
                return;
            }

            // 7. État vide CTA dans colonne gauche
            if (this.emptyCtaAction != 0
                    && (availableList == null || availableList.isEmpty())
                    && NanoUiRenderer.inside(dmx, dmy, this.emptyCtaX, this.emptyCtaY, this.emptyCtaW, this.emptyCtaH)) {
                if (this.emptyCtaAction == 1) {
                    this.searchQuery = "";
                    persistedSearchQuery = "";
                    rebuildAvailableList(screen, availableList, selectedList, true);
                    MashAudioEngine.playClick();
                } else if (this.emptyCtaAction == 2) {
                    openFolderInFileManager(resolveResourcePacksDir(mc, this.currentDir));
                    MashAudioEngine.playClick();
                }
                return;
            }

            // 8. Clics dans la colonne gauche (Available Packs)
            if (availableList != null && NanoUiRenderer.inside(dmx, dmy, this.leftColX, this.listY, this.colW - 10.0F, this.listH)) {
                handleAvailableListClick(screen, availableList, selectedList, dmx, dmy);
                return;
            }

            // 9. Clics dans la colonne droite (Selected Packs)
            if (selectedList != null && NanoUiRenderer.inside(dmx, dmy, this.rightColX, this.listY, this.colW - 10.0F, this.listH)) {
                handleSelectedListClick(screen, availableList, selectedList, dmx, dmy);
            }
        }

        private boolean tryStartScrollbarDrag(
                int sbId,
                float colX,
                float vpY,
                float cW,
                float vpH,
                float scroll,
                float maxScroll,
                float dmx,
                float dmy
        ) {
            if (maxScroll <= 0.5F) {
                return false;
            }
            float sbX = colX + cW - 7.5F;
            float trackY = vpY + 5.0F;
            float trackH = Math.max(12.0F, vpH - 10.0F);
            if (!NanoUiRenderer.inside(dmx, dmy, sbX - 5.0F, trackY, 13.0F, trackH)) {
                return false;
            }
            float totalH = vpH + maxScroll;
            float ratio = NanoUiRenderer.clamp(vpH / Math.max(1.0F, totalH), 0.10F, 1.0F);
            float thumbH = NanoUiRenderer.clamp(trackH * ratio, Math.min(trackH, 20.0F), trackH);
            float frac = NanoUiRenderer.clamp01(scroll / maxScroll);
            float thumbY = trackY + (trackH - thumbH) * frac;

            this.activeScrollbar = sbId;
            this.sbTrackY = trackY;
            this.sbTrackH = trackH;
            this.sbThumbH = thumbH;
            if (dmy >= thumbY && dmy <= thumbY + thumbH) {
                this.sbGrabOffsetY = dmy - thumbY;
            } else {
                this.sbGrabOffsetY = thumbH * 0.5F;
                updateScrollbarDrag(dmy);
            }
            MashAudioEngine.playClick();
            return true;
        }

        private void handleAvailableListClick(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                float dmx,
                float dmy
        ) {
            float itemX = this.leftColX + 7.0F;
            float relY = (dmy - this.listY - 4.0F) + this.leftScroll;
            if (relY < 0.0F) {
                return;
            }
            int idx = (int) Math.floor(relY / CARD_STRIDE);
            if (idx < 0 || idx >= availableList.size()) {
                return;
            }
            float cy = this.listY + 4.0F + idx * CARD_STRIDE - this.leftScroll;
            if (!NanoUiRenderer.inside(dmx, dmy, itemX, cy, this.cardW, CARD_H)) {
                return;
            }
            ResourcePackListEntry entry = availableList.get(idx);
            if (entry instanceof FolderEntry) {
                FolderEntry fe = (FolderEntry) entry;
                if (fe.isParentLink()) {
                    if (navigateToParent(screen, availableList, selectedList)) {
                        MashAudioEngine.playClick();
                    }
                } else if (fe.getTargetFolder() != null && fe.getTargetFolder().isDirectory()) {
                    this.currentDir = fe.getTargetFolder();
                    rebuildAvailableList(screen, availableList, selectedList, true);
                    MashAudioEngine.playClick();
                }
                this.lastClickedEntry = null;
                return;
            }
            if (!(entry instanceof ResourcePackListEntryFound)) {
                return;
            }
            ResourcePackListEntryFound found = (ResourcePackListEntryFound) entry;
            float addBtnX = itemX + this.cardW - 34.0F;
            float addBtnY = cy + 14.0F;
            if (NanoUiRenderer.inside(dmx, dmy, addBtnX, addBtnY, 26.0F, 26.0F)) {
                this.lastClickedEntry = null;
                activatePack(screen, availableList, selectedList, found);
                return;
            }
            long now = System.currentTimeMillis();
            if (this.lastClickedColumn == 1 && this.lastClickedEntry == entry && (now - this.lastClickedTimeMs) <= DOUBLE_CLICK_MS) {
                this.lastClickedEntry = null;
                activatePack(screen, availableList, selectedList, found);
            } else {
                this.lastClickedColumn = 1;
                this.lastClickedEntry = entry;
                this.lastClickedTimeMs = now;
                MashAudioEngine.playClick();
            }
        }

        private void handleSelectedListClick(
                GuiScreenResourcePacks screen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                float dmx,
                float dmy
        ) {
            float itemX = this.rightColX + 7.0F;
            float relY = (dmy - this.listY - 4.0F) + this.rightScroll;
            if (relY < 0.0F) {
                return;
            }
            int idx = (int) Math.floor(relY / CARD_STRIDE);
            if (idx < 0 || idx >= selectedList.size()) {
                return;
            }
            float cy = this.listY + 4.0F + idx * CARD_STRIDE - this.rightScroll;
            if (!NanoUiRenderer.inside(dmx, dmy, itemX, cy, this.cardW, CARD_H)) {
                return;
            }
            ResourcePackListEntry entry = selectedList.get(idx);
            if (!(entry instanceof ResourcePackListEntryFound)) {
                return; // Default épinglé en bas : non déplaçable / non supprimable
            }

            float btnSize = 22.0F;
            float btnGap = 4.0F;
            float btnY = cy + 16.0F;
            float rmX = itemX + this.cardW - 8.0F - btnSize;
            float dnX = rmX - btnGap - btnSize;
            float upX = dnX - btnGap - btnSize;

            if (NanoUiRenderer.inside(dmx, dmy, upX, btnY, btnSize, btnSize)) {
                this.lastClickedEntry = null;
                moveSelectedPack(screen, selectedList, idx, -1);
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, dnX, btnY, btnSize, btnSize)) {
                this.lastClickedEntry = null;
                moveSelectedPack(screen, selectedList, idx, 1);
                return;
            }
            if (NanoUiRenderer.inside(dmx, dmy, rmX, btnY, btnSize, btnSize)) {
                this.lastClickedEntry = null;
                deactivatePack(screen, availableList, selectedList, idx);
                return;
            }

            long now = System.currentTimeMillis();
            if (this.lastClickedColumn == 2 && this.lastClickedEntry == entry && (now - this.lastClickedTimeMs) <= DOUBLE_CLICK_MS) {
                this.lastClickedEntry = null;
                deactivatePack(screen, availableList, selectedList, idx);
            } else {
                this.lastClickedColumn = 2;
                this.lastClickedEntry = entry;
                this.lastClickedTimeMs = now;
                MashAudioEngine.playClick();
            }
        }

        public void mouseReleased(int state) {
            if (state == 0) {
                this.activeScrollbar = 0;
            }
        }

        public void keyTyped(
                GuiScreenResourcePacks screen,
                Minecraft mc,
                GuiScreen parentScreen,
                List<ResourcePackListEntry> availableList,
                List<ResourcePackListEntry> selectedList,
                char typedChar,
                int keyCode
        ) {
            if (keyCode == Keyboard.KEY_ESCAPE) {
                if (Keyboard.isRepeatEvent()) {
                    return;
                }
                if (this.searchQuery != null && !this.searchQuery.isEmpty()) {
                    this.searchQuery = "";
                    persistedSearchQuery = "";
                    this.searchFocused = false;
                    rebuildAvailableList(screen, availableList, selectedList, true);
                    MashAudioEngine.playClick();
                    return;
                }
                if (navigateToParent(screen, availableList, selectedList)) {
                    MashAudioEngine.playClick();
                    return;
                }
                cancelAndClose(mc, parentScreen);
                return;
            }

            boolean ctrl = GuiScreen.isCtrlKeyDown()
                    && !Keyboard.isKeyDown(Keyboard.KEY_LMENU)
                    && !Keyboard.isKeyDown(Keyboard.KEY_RMENU);

            if (ctrl && (keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER)) {
                if (!Keyboard.isRepeatEvent()) {
                    applyAndClose(mc, parentScreen, selectedList);
                }
                return;
            }

            if ((keyCode == Keyboard.KEY_RETURN || keyCode == Keyboard.KEY_NUMPADENTER) && this.searchFocused) {
                this.searchFocused = false;
                return;
            }

            if (!this.searchFocused && typedChar == '/' && !Keyboard.isRepeatEvent()) {
                this.searchFocused = true;
                MashAudioEngine.playClick();
                return;
            }

            if (ctrl) {
                if (keyCode == Keyboard.KEY_F) {
                    this.searchFocused = true;
                    if (!Keyboard.isRepeatEvent()) {
                        MashAudioEngine.playClick();
                    }
                    return;
                }
                if (keyCode == Keyboard.KEY_A || keyCode == Keyboard.KEY_BACK || keyCode == Keyboard.KEY_DELETE) {
                    if (!this.searchQuery.isEmpty()) {
                        this.searchQuery = "";
                        persistedSearchQuery = "";
                        rebuildAvailableList(screen, availableList, selectedList, true);
                        if (!Keyboard.isRepeatEvent()) {
                            MashAudioEngine.playClick();
                        }
                    }
                    this.searchFocused = true;
                    return;
                }
                if (keyCode == Keyboard.KEY_V) {
                    String clip = GuiScreen.getClipboardString();
                    if (clip != null && !clip.isEmpty()) {
                        StringBuilder sb = new StringBuilder(this.searchQuery);
                        for (int i = 0; i < clip.length() && sb.length() < 48; i++) {
                            char ch = clip.charAt(i);
                            if (ChatAllowedCharacters.isAllowedCharacter(ch) && ch >= 32) {
                                sb.append(ch);
                            }
                        }
                        String updated = sb.toString();
                        if (!updated.equals(this.searchQuery)) {
                            this.searchQuery = updated;
                            persistedSearchQuery = updated;
                            this.searchFocused = true;
                            rebuildAvailableList(screen, availableList, selectedList, true);
                        }
                    }
                    return;
                }
                return;
            }

            if (keyCode == Keyboard.KEY_BACK) {
                if ((this.searchFocused || !Keyboard.isRepeatEvent()) && !this.searchQuery.isEmpty()) {
                    this.searchFocused = true;
                    this.searchQuery = this.searchQuery.substring(0, this.searchQuery.length() - 1);
                    persistedSearchQuery = this.searchQuery;
                    rebuildAvailableList(screen, availableList, selectedList, true);
                }
                return;
            }

            if (!this.searchFocused && (Keyboard.isRepeatEvent() || (System.currentTimeMillis() - this.openedAtMs) < 120L)) {
                return;
            }

            if (ChatAllowedCharacters.isAllowedCharacter(typedChar) && typedChar >= 32) {
                this.searchFocused = true;
                if (this.searchQuery.length() < 48) {
                    this.searchQuery += typedChar;
                    persistedSearchQuery = this.searchQuery;
                    rebuildAvailableList(screen, availableList, selectedList, true);
                }
            }
        }

        private static void drawPlusIcon(float cx, float cy, float size, int argb) {
            float r = size * 0.36F;
            float stroke = Math.max(1.3F, size * 0.14F);
            NanoUiRenderer.drawLine(cx - r, cy, cx + r, cy, stroke, argb);
            NanoUiRenderer.drawLine(cx, cy - r, cx, cy + r, stroke, argb);
        }

        private static void drawArrowRightIcon(float cx, float cy, float size, int argb) {
            float hw = size * 0.34F;
            float hh = size * 0.28F;
            float stroke = Math.max(1.25F, size * 0.135F);
            NanoUiRenderer.drawLine(cx - hw, cy, cx + hw * 0.85F, cy, stroke, argb);
            NanoUiRenderer.drawLine(cx + hw * 0.12F, cy - hh, cx + hw, cy, stroke, argb);
            NanoUiRenderer.drawLine(cx + hw * 0.12F, cy + hh, cx + hw, cy, stroke, argb);
        }

        private static void drawArrowLeftIcon(float cx, float cy, float size, int argb) {
            float hw = size * 0.34F;
            float hh = size * 0.28F;
            float stroke = Math.max(1.2F, size * 0.14F);
            NanoUiRenderer.drawLine(cx - hw * 0.85F, cy, cx + hw, cy, stroke, argb);
            NanoUiRenderer.drawLine(cx - hw, cy, cx - hw * 0.12F, cy - hh, stroke, argb);
            NanoUiRenderer.drawLine(cx - hw, cy, cx - hw * 0.12F, cy + hh, stroke, argb);
        }

        private static void drawArrowUpIcon(float cx, float cy, float size, int argb) {
            float hw = size * 0.30F;
            float hh = size * 0.34F;
            float stroke = Math.max(1.25F, size * 0.14F);
            NanoUiRenderer.drawLine(cx, cy - hh, cx, cy + hh, stroke, argb);
            NanoUiRenderer.drawLine(cx - hw, cy - hh * 0.08F, cx, cy - hh, stroke, argb);
            NanoUiRenderer.drawLine(cx + hw, cy - hh * 0.08F, cx, cy - hh, stroke, argb);
        }

        private static void drawArrowDownIcon(float cx, float cy, float size, int argb) {
            float hw = size * 0.30F;
            float hh = size * 0.34F;
            float stroke = Math.max(1.25F, size * 0.14F);
            NanoUiRenderer.drawLine(cx, cy - hh, cx, cy + hh, stroke, argb);
            NanoUiRenderer.drawLine(cx - hw, cy + hh * 0.08F, cx, cy + hh, stroke, argb);
            NanoUiRenderer.drawLine(cx + hw, cy + hh * 0.08F, cx, cy + hh, stroke, argb);
        }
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

        public boolean isParentLink() {
            return parentLink;
        }

        public String getDisplayTitle() {
            return func_148312_b();
        }

        public String getDisplaySubtitle() {
            return func_148311_a();
        }

        @Override
        public void drawEntry(int slotIndex, int x, int y, int listWidth, int slotHeight, int mouseX, int mouseY, boolean isSelected) {
            if (this.mc == null || this.mc.fontRendererObj == null) {
                return;
            }
            UiThemePalette theme = UiThemePalette.active();
            float cardW = Math.max(40.0F, listWidth - 6.0F);
            float cardH = 30.0F;
            float cardY = y + 1.0F;
            boolean hovered = NanoUiRenderer.inside(mouseX, mouseY, x, cardY, cardW, cardH);

            int sf = 1;
            if (this.mc.currentScreen != null && this.mc.currentScreen.width > 0 && this.mc.displayWidth > 0) {
                sf = NanoUiRenderer.clamp(Math.round((float) this.mc.displayWidth / (float) this.mc.currentScreen.width), 1, 8);
            }
            NanoUiRenderer.setScaleFactor(sf);

            int cardAlpha = theme.light ? (hovered ? 0xF5 : 0xE4) : (hovered ? 0xEE : 0xD8);
            int cardBg = NanoUiRenderer.withAlpha(hovered ? theme.cardBgHover : theme.cardBg, cardAlpha);
            int cardBorder = hovered ? theme.cardBorderHover : theme.cardBorder;
            int iconBadgeBg = hovered ? theme.accentSoft : theme.pillBg;
            int iconBadgeBorder = hovered ? theme.cardBorderHover : theme.cardBorder;

            int folderTab;
            int folderBody;
            int folderAccent;
            if (parentLink) {
                folderTab = theme.textMuted;
                folderBody = hovered ? theme.cardBorderHover : theme.cardBorder;
                folderAccent = hovered ? theme.accentFg : theme.textPrimary;
            } else {
                int baseTone = hovered ? theme.accentFg : NanoUiRenderer.lerpColor(theme.accentFg, theme.textSecondary, 0.25F);
                folderTab = NanoUiRenderer.lerpColor(baseTone, theme.textMuted, 0.22F);
                folderBody = baseTone;
                folderAccent = theme.innerHighlight;
            }

            NanoUiRenderer.beginBatch();
            try {
                NanoUiRenderer.drawSurfacePanel(
                        x, cardY, cardW, cardH, 4.0F,
                        cardBg, cardBg, cardBorder,
                        hovered ? theme.innerHighlight : NanoUiRenderer.mulAlpha(theme.innerHighlight, 0.65F),
                        1.0F
                );
                NanoUiRenderer.drawRoundedRect(x + 3.0F, cardY + 2.0F, 26.0F, 26.0F, 4.0F, iconBadgeBg, iconBadgeBorder, 1.0F);
                NanoUiRenderer.drawFolderIcon(x + 16.0F, cardY + 15.5F, 18.0F, parentLink, folderTab, folderBody, folderAccent);
            } finally {
                NanoUiRenderer.endBatch();
            }

            GlStateManager.enableTexture2D();
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 0);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

            String title = func_148312_b();
            if (title == null) {
                title = "";
            }
            int maxW = Math.max(40, listWidth - 44);
            if (this.mc.fontRendererObj.getStringWidth(title) > maxW) {
                int ellipsisW = this.mc.fontRendererObj.getStringWidth("...");
                title = this.mc.fontRendererObj.trimStringToWidth(title, Math.max(0, maxW - ellipsisW)) + "...";
            }
            boolean textShadow = !theme.light;
            int titleCol = hovered ? theme.accentFg : theme.textPrimary;
            int descCol = theme.textSecondary;
            this.mc.fontRendererObj.drawString(title, (float) (x + 35), (float) (y + 5), titleCol, textShadow);
            String desc = func_148311_a();
            this.mc.fontRendererObj.drawString(desc != null ? desc : "", (float) (x + 35), (float) (y + 17), descCol, textShadow);
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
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
                        ? ".. (Parent folder)"
                        : ".. (Dossier parent)";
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
