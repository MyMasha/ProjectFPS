package dev.purefps.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Utilitaires I/O partagés pour écriture atomique (.tmp + Files.move REPLACE_EXISTING),
 * lecture bornée sécurisée (mise à zéro du tampon temporaire) et validation des fichiers ponts Launcher <-> Mod.
 */
public final class PureFPSIo {

    private static final AtomicLong TMP_SEQ = new AtomicLong(0L);
    private static final int MAX_TMP_CREATE_ATTEMPTS = 16;

    @FunctionalInterface
    public interface OutputWriter {
        void write(OutputStream out) throws IOException;
    }

    private static final class ZeroingByteArrayOutputStream extends ByteArrayOutputStream {
        ZeroingByteArrayOutputStream(int initialSize) {
            super(initialSize);
        }

        void wipe() {
            Arrays.fill(this.buf, (byte) 0);
            this.count = 0;
        }
    }

    private PureFPSIo() {
    }

    /**
     * Écrit atomiquement un fichier via un fichier temporaire frère créé en mode exclusif (CREATE_NEW)
     * puis Files.move(ATOMIC_MOVE -> REPLACE_EXISTING). Refuse tout lien symbolique (cible ou temporaire).
     *
     * @param fallbackDirectOnFailure si true, tente une écriture directe sur target si le déplacement atomique échoue
     * @return true si l'écriture a réussi
     */
    public static boolean writeAtomic(File target, OutputWriter writer, boolean fallbackDirectOnFailure) {
        if (target == null || writer == null) {
            return false;
        }
        final Path targetPath;
        try {
            targetPath = target.toPath();
            if (isUnsafeWriteTarget(targetPath)) {
                return false;
            }
        } catch (Exception | LinkageError ignored) {
            return false;
        }

        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmpDir = (parent != null) ? parent : new File(".");
        if (!tmpDir.isDirectory()) {
            return false;
        }

        Path tmpPath = null;
        boolean moved = false;
        try {
            OutputStream out = null;
            for (int attempt = 0; attempt < MAX_TMP_CREATE_ATTEMPTS; attempt++) {
                long seq = TMP_SEQ.incrementAndGet();
                String tmpName = "." + target.getName() + "." + Thread.currentThread().getId()
                        + "." + System.nanoTime() + "." + seq + ".tmp";
                Path candidate = new File(tmpDir, tmpName).toPath();
                try {
                    out = Files.newOutputStream(candidate, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
                    tmpPath = candidate;
                    break;
                } catch (FileAlreadyExistsException retry) {
                    // Collision temporaire : retente avec le compteur suivant
                }
            }
            if (out == null || tmpPath == null) {
                return false;
            }
            try {
                writer.write(out);
                out.flush();
            } finally {
                out.close();
            }
            if (Files.isSymbolicLink(tmpPath) || isUnsafeWriteTarget(targetPath)) {
                return false;
            }
            try {
                Files.move(tmpPath, targetPath,
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                if (isUnsafeWriteTarget(targetPath)) {
                    return false;
                }
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            moved = true;
            return true;
        } catch (Exception | LinkageError ignored) {
            if (tmpPath != null) {
                deleteQuietly(tmpPath.toFile());
                tmpPath = null;
            }
            if (fallbackDirectOnFailure) {
                try {
                    if (isUnsafeWriteTarget(targetPath)) {
                        return false;
                    }
                    try (FileOutputStream out = new FileOutputStream(target, false)) {
                        writer.write(out);
                        out.flush();
                        return true;
                    }
                } catch (Exception | LinkageError ignored2) {
                    return false;
                }
            }
            return false;
        } finally {
            if (!moved && tmpPath != null) {
                deleteQuietly(tmpPath.toFile());
            }
        }
    }

    public static boolean writeAtomic(File target, final byte[] bytes, boolean fallbackDirectOnFailure) {
        if (bytes == null) {
            return false;
        }
        return writeAtomic(target, new OutputWriter() {
            @Override
            public void write(OutputStream out) throws IOException {
                out.write(bytes);
            }
        }, fallbackDirectOnFailure);
    }

    public static boolean writeAtomic(File target, byte[] bytes) {
        return writeAtomic(target, bytes, false);
    }

    public static boolean writeAtomicUtf8(File target, String content, boolean fallbackDirectOnFailure) {
        if (content == null) {
            return false;
        }
        return writeAtomic(target, content.getBytes(StandardCharsets.UTF_8), fallbackDirectOnFailure);
    }

    public static boolean writeAtomicUtf8(File target, String content) {
        return writeAtomicUtf8(target, content, false);
    }

    public static void deleteQuietly(File file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file.toPath());
        } catch (Exception | LinkageError ignored) {
            try {
                if (file.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                }
            } catch (Exception | LinkageError ignored2) {
            }
        }
    }

    /**
     * Lit un flux en bornant strictement la taille maximale (fail-closed, sans débordement d'entier)
     * et en effaçant les tampons temporaires mémoire.
     */
    public static byte[] readAllBytesBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return null;
        }
        if (maxBytes < 0) {
            throw new IOException("Invalid maxBytes: " + maxBytes);
        }
        if (maxBytes == 0) {
            if (in.read() != -1) {
                throw new IOException("Stream exceeds max allowed size (0 bytes)");
            }
            return new byte[0];
        }
        byte[] buf = new byte[Math.min(4096, Math.max(256, maxBytes))];
        ZeroingByteArrayOutputStream baos = new ZeroingByteArrayOutputStream(Math.min(maxBytes, 4096));
        try {
            int total = 0;
            while (true) {
                int remaining = maxBytes - total;
                if (remaining <= 0) {
                    if (in.read() != -1) {
                        throw new IOException("Stream exceeds max allowed size (" + maxBytes + " bytes)");
                    }
                    break;
                }
                int toRead = Math.min(buf.length, remaining);
                int n = in.read(buf, 0, toRead);
                if (n == -1) {
                    break;
                }
                if (n == 0) {
                    continue;
                }
                if (n > remaining) {
                    throw new IOException("Stream exceeds max allowed size (" + maxBytes + " bytes)");
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
        } finally {
            Arrays.fill(buf, (byte) 0);
            baos.wipe();
        }
    }

    /**
     * Retourne true uniquement si le chemin désigne un fichier régulier (non lien symbolique, sans suivi de lien).
     */
    public static boolean isSafeRegularFile(Path path) {
        if (path == null) {
            return false;
        }
        try {
            return !Files.isSymbolicLink(path) && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    public static boolean isSafeRegularFile(File file) {
        if (file == null) {
            return false;
        }
        try {
            return isSafeRegularFile(file.toPath());
        } catch (Exception | LinkageError ignored) {
            return false;
        }
    }

    private static boolean isUnsafeWriteTarget(Path path) {
        return path == null || Files.isSymbolicLink(path) || Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Résout un fichier système Windows strictement dans {@code %SystemRoot%\System32} (fail-closed contre les liens symboliques).
     */
    public static File resolveWindowsSystem32File(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return null;
        }
        String sysRoot = System.getenv("SystemRoot");
        if (sysRoot == null || sysRoot.trim().isEmpty()) {
            sysRoot = "C:\\Windows";
        }
        File candidate = new File(new File(sysRoot.trim(), "System32"), fileName);
        return isSafeRegularFile(candidate) ? candidate : null;
    }

    /**
     * Valide qu'un fichier pont Launcher <-> Mod existe, n'est pas un lien symbolique,
     * respecte la taille maximale et n'est pas expiré.
     */
    public static boolean isFreshBridgeFile(File file, long nowMs, long maxFutureSkewMs, long expiryMs, long maxBytes) {
        if (file == null || !isSafeRegularFile(file)) {
            return false;
        }
        if (maxBytes > 0L && file.length() > maxBytes) {
            return false;
        }
        long lastMod = file.lastModified();
        if (lastMod <= 0L) {
            return false;
        }
        long age = nowMs - lastMod;
        return age >= -maxFutureSkewMs && age <= expiryMs;
    }
}
