package dev.purefps.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;

/**
 * Utilitaires I/O partagés pour écriture atomique (.tmp + Files.move REPLACE_EXISTING),
 * lecture bornée sécurisée (mise à zéro du tampon temporaire) et validation des fichiers ponts Launcher <-> Mod.
 */
public final class PureFPSIo {

    @FunctionalInterface
    public interface OutputWriter {
        void write(OutputStream out) throws IOException;
    }

    private PureFPSIo() {
    }

    /**
     * Écrit atomiquement un fichier via un fichier temporaire frère puis Files.move(ATOMIC_MOVE -> REPLACE_EXISTING).
     *
     * @param fallbackDirectOnFailure si true, tente une écriture directe sur target si le déplacement atomique échoue
     * @return true si l'écriture a réussi
     */
    public static boolean writeAtomic(File target, OutputWriter writer, boolean fallbackDirectOnFailure) {
        if (target == null || writer == null) {
            return false;
        }
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        File tmpDir = (parent != null) ? parent : new File(".");
        File tmp = new File(tmpDir, target.getName() + "." + Thread.currentThread().getId() + "." + System.nanoTime() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp, false)) {
                writer.write(out);
                out.flush();
            }
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicUnsupported) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Exception | LinkageError ignored) {
            deleteQuietly(tmp);
            if (fallbackDirectOnFailure) {
                try (FileOutputStream out = new FileOutputStream(target, false)) {
                    writer.write(out);
                    out.flush();
                    return true;
                } catch (Exception | LinkageError ignored2) {
                    return false;
                }
            }
            return false;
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
            if (file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    /**
     * Lit un flux en bornant strictement la taille maximale (fail-closed) et en effaçant le tampon temporaire.
     */
    public static byte[] readAllBytesBounded(InputStream in, int maxBytes) throws IOException {
        if (in == null) {
            return null;
        }
        if (maxBytes < 0) {
            throw new IOException("Invalid maxBytes: " + maxBytes);
        }
        byte[] buf = new byte[Math.min(4096, Math.max(1024, maxBytes))];
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                if (total + n > maxBytes) {
                    throw new IOException("Stream exceeds max allowed size (" + maxBytes + " bytes)");
                }
                baos.write(buf, 0, n);
                total += n;
            }
            return baos.toByteArray();
        } finally {
            Arrays.fill(buf, (byte) 0);
        }
    }

    /**
     * Valide qu'un fichier pont Launcher <-> Mod existe, respecte la taille maximale et n'est pas expiré.
     */
    public static boolean isFreshBridgeFile(File file, long nowMs, long maxFutureSkewMs, long expiryMs, long maxBytes) {
        if (file == null || !file.isFile()) {
            return false;
        }
        if (maxBytes > 0L && file.length() > maxBytes) {
            return false;
        }
        long age = nowMs - file.lastModified();
        return age >= -maxFutureSkewMs && age <= expiryMs;
    }
}
