package dev.purefps.core;

import net.minecraft.util.Session;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Pont de session éphémère MashClient 1.0.0 :
 * Lit le jeton d'accès Minecraft depuis un fichier temporaire privé (permissions restreintes)
 * désigné par la variable d'environnement {@code MASHCLIENT_SESSION_TOKEN_FILE}, puis écrase et
 * supprime immédiatement ce fichier afin d'éviter l'exposition du {@code --accessToken} dans la
 * ligne de commande JVM visible par d'autres processus locaux.
 */
public final class EphemeralSessionBridge {

    public static final String ENV_TOKEN_FILE = "MASHCLIENT_SESSION_TOKEN_FILE";
    public static final String PLACEHOLDER_TOKEN = "__MASHCLIENT_EPHEMERAL__";
    private static final int MAX_TOKEN_FILE_BYTES = 16 * 1024;
    private static final String TOKEN_PREFIX = ".session_token_";
    private static final String TOKEN_SUFFIX = ".tmp";

    private EphemeralSessionBridge() {
    }

    public static Session resolveSession(Session current) {
        if (current == null) {
            return null;
        }
        String tokenPath = System.getenv(ENV_TOKEN_FILE);
        if (tokenPath == null || tokenPath.trim().isEmpty()) {
            return current;
        }
        String realToken = readAndBurnTokenFile(new File(tokenPath.trim()));
        if (realToken == null || realToken.isEmpty()) {
            return current;
        }
        String sessionType = current.getSessionType() == Session.Type.LEGACY ? "legacy" : "mojang";
        return new Session(current.getUsername(), current.getPlayerID(), realToken, sessionType);
    }

    public static boolean isAllowedTokenFile(File tokenFile) {
        if (tokenFile == null) {
            return false;
        }
        String name = tokenFile.getName();
        if (!name.startsWith(TOKEN_PREFIX)
                || !name.endsWith(TOKEN_SUFFIX)
                || name.length() <= TOKEN_PREFIX.length() + TOKEN_SUFFIX.length()
                || name.length() > 80
                || name.contains("..")) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-')) {
                return false;
            }
        }
        try {
            Path rawPath = tokenFile.toPath();
            for (Path segment : rawPath) {
                if ("..".equals(segment.toString())) {
                    return false;
                }
            }
            if (!PureFPSIo.isSafeRegularFile(rawPath)) {
                return false;
            }
            Path absPath = rawPath.toAbsolutePath().normalize();
            if (!PureFPSIo.isSafeRegularFile(absPath)) {
                return false;
            }
            if (absPath.getParent() == null) {
                return false;
            }

            // 1. Racines de stockage applicatif autorisées (.PureFPS / MashClient sous AppData/Home) : enfant direct uniquement
            List<Path> storageRoots = collectAllowedStorageRoots();
            for (int i = 0; i < storageRoots.size(); i++) {
                Path root = storageRoots.get(i);
                if (isStrictlyInsideAllowedRoot(absPath, root, true)) {
                    return true;
                }
            }

            // 2. Répertoire temporaire JVM (java.io.tmpdir) : aucun composant relatif ne peut être un lien symbolique
            String tmpDir = System.getProperty("java.io.tmpdir");
            if (tmpDir != null && !tmpDir.trim().isEmpty()) {
                Path tmpRoot = new File(tmpDir.trim()).toPath();
                if (isStrictlyInsideAllowedRoot(absPath, tmpRoot, false)) {
                    return true;
                }
            }
            return false;
        } catch (Exception | LinkageError ex) {
            return false;
        }
    }

    private static List<Path> collectAllowedStorageRoots() {
        List<Path> roots = new ArrayList<Path>(10);
        addStorageSubdirs(roots, System.getenv("APPDATA"));
        String userProfile = System.getenv("USERPROFILE");
        if (userProfile != null && !userProfile.trim().isEmpty()) {
            addStorageSubdirs(roots, new File(new File(userProfile.trim(), "AppData"), "Roaming").getPath());
        }
        String home = System.getenv("HOME");
        if (home == null || home.trim().isEmpty()) {
            home = System.getProperty("user.home");
        }
        if (home != null && !home.trim().isEmpty()) {
            String cleanHome = home.trim();
            addStorageSubdirs(roots, cleanHome);
            addStorageSubdirs(roots, new File(new File(cleanHome, ".local"), "share").getPath());
            addStorageSubdirs(roots, new File(new File(cleanHome, "Library"), "Application Support").getPath());
        }
        return roots;
    }

    private static void addStorageSubdirs(List<Path> out, String baseDir) {
        if (baseDir == null || baseDir.trim().isEmpty()) {
            return;
        }
        File base = new File(baseDir.trim());
        out.add(new File(base, ".PureFPS").toPath());
        out.add(new File(base, "MashClient").toPath());
    }

    private static boolean isStrictlyInsideAllowedRoot(Path absCandidate, Path allowedRoot, boolean directChildOnly) {
        if (absCandidate == null || allowedRoot == null) {
            return false;
        }
        try {
            if (!Files.exists(allowedRoot)) {
                return false;
            }
            // Pour les racines de stockage applicatif, la racine elle-même ne doit pas être un lien symbolique
            if (directChildOnly && Files.isSymbolicLink(allowedRoot)) {
                return false;
            }
            Path realRoot = allowedRoot.toRealPath();
            Path realCandidate = absCandidate.toRealPath();
            if (!realCandidate.startsWith(realRoot) || realCandidate.equals(realRoot)) {
                return false;
            }
            if (directChildOnly) {
                Path realParent = realCandidate.getParent();
                if (realParent == null || !realParent.equals(realRoot)) {
                    return false;
                }
            }

            Path absRoot = allowedRoot.toAbsolutePath().normalize();
            Path walkBase;
            if (absCandidate.startsWith(realRoot) && !absCandidate.equals(realRoot)) {
                walkBase = realRoot;
            } else if (absCandidate.startsWith(absRoot) && !absCandidate.equals(absRoot)) {
                walkBase = absRoot;
            } else {
                return false;
            }

            Path rel = walkBase.relativize(absCandidate);
            if (directChildOnly && rel.getNameCount() != 1) {
                return false;
            }
            Path cursor = walkBase;
            for (Path part : rel) {
                cursor = cursor.resolve(part);
                if (Files.isSymbolicLink(cursor)) {
                    return false;
                }
            }

            Path logicalParent = absCandidate.getParent();
            if (logicalParent == null || !logicalParent.toRealPath().equals(realCandidate.getParent())) {
                return false;
            }
            return PureFPSIo.isSafeRegularFile(absCandidate);
        } catch (IOException | SecurityException ex) {
            return false;
        }
    }

    private static InputStream openNoFollowIfSupported(Path path) throws IOException {
        if (!PureFPSIo.isSafeRegularFile(path)) {
            throw new IOException("Refusing to open symlink or non-regular token file");
        }
        try {
            return Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        } catch (UnsupportedOperationException windowsJdk8Fallback) {
            if (!PureFPSIo.isSafeRegularFile(path)) {
                throw new IOException("Refusing to open symlink or non-regular token file");
            }
            return Files.newInputStream(path);
        }
    }

    public static String readAndBurnTokenFile(File tokenFile) {
        if (!isAllowedTokenFile(tokenFile)) {
            return null;
        }
        Path path;
        long len;
        try {
            path = tokenFile.toPath();
            if (!PureFPSIo.isSafeRegularFile(path)) {
                return null;
            }
            len = Files.size(path);
        } catch (Exception | LinkageError ex) {
            return null;
        }
        if (len <= 0L || len > MAX_TOKEN_FILE_BYTES) {
            burnFile(tokenFile, len);
            return null;
        }
        byte[] raw = null;
        try (InputStream in = openNoFollowIfSupported(path)) {
            raw = PureFPSIo.readAllBytesBounded(in, MAX_TOKEN_FILE_BYTES);
            if (raw == null || raw.length == 0) {
                return null;
            }
            int start = 0;
            int end = raw.length;
            while (start < end && (raw[start] & 0xFF) <= 0x20) {
                start++;
            }
            while (end > start && (raw[end - 1] & 0xFF) <= 0x20) {
                end--;
            }
            if (start >= end) {
                return null;
            }
            return new String(raw, start, end - start, StandardCharsets.UTF_8);
        } catch (Exception | LinkageError ex) {
            return null;
        } finally {
            if (raw != null) {
                Arrays.fill(raw, (byte) 0);
            }
            burnFile(tokenFile, len);
        }
    }

    private static void burnFile(File file, long knownLen) {
        if (file == null) {
            return;
        }
        Path path;
        try {
            path = file.toPath();
            if (Files.isSymbolicLink(path)) {
                Files.deleteIfExists(path);
                return;
            }
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
        } catch (Exception | LinkageError ignored) {
            return;
        }
        int overwriteLen = (int) Math.min(Math.max(knownLen, 64L), MAX_TOKEN_FILE_BYTES);
        byte[] zeros = new byte[overwriteLen];
        try (FileOutputStream out = new FileOutputStream(file, false)) {
            out.write(zeros);
            out.flush();
        } catch (IOException ignored) {
        } finally {
            PureFPSIo.deleteQuietly(file);
        }
    }
}
