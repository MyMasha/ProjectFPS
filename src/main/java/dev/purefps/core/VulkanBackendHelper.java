package dev.purefps.core;

import com.sun.jna.Library;
import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.ptr.IntByReference;
import dev.purefps.config.PureFPSConfig;
import org.lwjgl.Sys;
import org.lwjgl.opengl.Display;
import org.lwjgl.opengl.GL11;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Détection, contournement de Windows KnownDLLs (\KnownDlls\opengl32.dll) et liaison directe PE64 IAT
 * du backend de rendu MashClient 4.5.9 :
 * - Standard : OpenGL natif (1.8.9 PureFPS)
 * - Bêta : Traduction OpenGL 4.6 -> Vulkan 1.3 via Mesa3D Zink (1.8.9 PureFPS Vulkan [Bêta])
 *
 * Pourquoi Windows 10/11 ignorait opengl32.dll auparavant :
 * 1. Sur Windows 10/11, "opengl32.dll" figure dans HKLM\SYSTEM\CurrentControlSet\Control\Session Manager\KnownDLLs.
 *    Le chargeur PE de Windows ignore SetDllDirectoryW, PATH et .local pour toute DLL inscrite dans KnownDLLs
 *    lorsqu'elle est importée ou chargée sous le nom court "opengl32.dll", forçant C:\Windows\System32\opengl32.dll.
 * 2. De plus, lwjgl64.dll importe ChoosePixelFormat, DescribePixelFormat, SetPixelFormat et SwapBuffers depuis
 *    GDI32.dll, qui délègue au pilote ICD OpenGL système au lieu des fonctions wgl* de Mesa3D Zink.
 *
 * Solution 100 % espace utilisateur (sans droits administrateur) :
 * 1. Copie opengl32.dll vers "zinkgl32.dll" (12 octets ASCII, absent de KnownDLLs) et remplace les chaînes internes
 *    "opengl32.dll\0" par "zinkgl32.dll\0" (dans zinkgl32.dll et dans natives-1.8.9-vulkan\lwjgl64.dll).
 * 2. Injecte les variables d'environnement Zink/Kopper à la fois via Kernel32.SetEnvironmentVariableW et via
 *    ucrtbase._putenv / msvcrt._putenv avant le chargement de zinkgl32.dll.
 * 3. Charge zinkgl32.dll, initialise lwjgl64.dll via Sys.initialize(), puis redirige en mémoire (VirtualProtect)
 *    la table d'importation PE64 (IAT) de lwjgl64.dll pour GDI32.dll (ChoosePixelFormat -> wglChoosePixelFormat,
 *    DescribePixelFormat -> wglDescribePixelFormat, SetPixelFormat -> wglSetPixelFormat, SwapBuffers -> wglSwapBuffers)
 *    et OPENGL32.dll / zinkgl32.dll vers zinkgl32.dll !
 */
public final class VulkanBackendHelper {

    public static final String BACKEND_PROP = "purefps.rendererBackend";
    public static final String VULKAN_DLL_PROP = "purefps.vulkanDllPath";
    public static final String ZINK_ALIAS_DLL = "zinkgl32.dll";

    private static final int PAGE_READWRITE = 0x04;
    private static final byte[] TARGET_LOWER = "opengl32.dll\0".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] REPLACEMENT_ZINK = "zinkgl32.dll\0".getBytes(StandardCharsets.US_ASCII);

    private static final AtomicBoolean PRELOAD_ATTEMPTED = new AtomicBoolean(false);
    private static final AtomicBoolean ZINK_VSYNC_SYNCED = new AtomicBoolean(false);
    private static volatile int cachedZinkState = 0; // 0 = inconnu, 1 = Zink actif, -1 = OpenGL natif
    private static volatile String cachedRendererString = "";

    private VulkanBackendHelper() {
    }

    public interface Win32KernelDll extends Library {
        boolean SetDllDirectoryW(WString lpPathName);
        boolean SetEnvironmentVariableW(WString lpName, WString lpValue);
        Pointer LoadLibraryW(WString lpLibFileName);
        Pointer GetModuleHandleW(WString lpModuleName);
        Pointer GetProcAddress(Pointer hModule, String lpProcName);
        boolean VirtualProtect(Pointer lpAddress, long dwSize, int flNewProtect, IntByReference lpflOldProtect);
    }

    public interface CrtEnvLibrary extends Library {
        int _putenv(String envString);
    }

    private static boolean isNonNullPtr(Pointer p) {
        return p != null && Pointer.nativeValue(p) != 0L;
    }

    private static boolean matchesOpenGlDllNameAt(byte[] data, int offset) {
        for (int j = 0; j < REPLACEMENT_ZINK.length; j++) {
            int b = data[offset + j] & 0xFF;
            int target = TARGET_LOWER[j] & 0xFF;
            if (b != target) {
                if (b >= 'A' && b <= 'Z') {
                    b += 32;
                }
                if (b != target) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Remplace en place toutes les occurrences exactes de "opengl32.dll\0" (insensible à la casse ASCII,
     * incluant "OPENGL32.DLL\0" et "OpenGL32.dll\0") par "zinkgl32.dll\0" (même longueur exacte de 13 octets).
     */
    public static int patchOpenGlDllNameBytes(byte[] data) {
        if (data == null || data.length < REPLACEMENT_ZINK.length) {
            return 0;
        }
        int patched = 0;
        int limit = data.length - REPLACEMENT_ZINK.length;
        for (int i = 0; i <= limit; i++) {
            if (matchesOpenGlDllNameAt(data, i)) {
                System.arraycopy(REPLACEMENT_ZINK, 0, data, i, REPLACEMENT_ZINK.length);
                patched++;
                i += REPLACEMENT_ZINK.length - 1;
            }
        }
        return patched;
    }

    private static byte[] readFileBytes(File file) throws IOException {
        if (file == null) {
            return null;
        }
        Path path = file.toPath();
        if (!PureFPSIo.isSafeRegularFile(path)) {
            return null;
        }
        long len = Files.size(path);
        if (len <= 0L || len > 128L * 1024L * 1024L) {
            return null;
        }
        byte[] buf = new byte[(int) len];
        try (FileInputStream fis = new FileInputStream(file)) {
            int off = 0;
            while (off < buf.length) {
                int r = fis.read(buf, off, buf.length - off);
                if (r < 0) {
                    break;
                }
                off += r;
            }
            if (off != buf.length || fis.read() != -1) {
                return null;
            }
            return buf;
        }
    }

    private static void writeFileBytes(File file, byte[] data) throws IOException {
        if (file == null || data == null) {
            throw new IOException("Invalid DLL write arguments");
        }
        if (!PureFPSIo.writeAtomic(file, data, true)) {
            throw new IOException("Failed to atomically write DLL: " + file.getName());
        }
    }

    /**
     * Prépare zinkgl32.dll et patche lwjgl64.dll sur disque dans le dossier natives-1.8.9-vulkan
     * afin que le chargeur PE de Windows ne résolve jamais \KnownDlls\opengl32.dll.
     */
    public static File preparePatchedZinkDllFiles(File openglDllFile) {
        if (openglDllFile == null || !openglDllFile.isFile()) {
            return null;
        }
        try {
            if (Files.isSymbolicLink(openglDllFile.toPath())) {
                return null;
            }
        } catch (Exception | LinkageError ignored) {
            return null;
        }
        File parentDir = openglDllFile.getParentFile();
        if (parentDir == null || !parentDir.isDirectory()) {
            return openglDllFile;
        }
        File zinkAliasFile = new File(parentDir, ZINK_ALIAS_DLL);
        try {
            if (Files.isSymbolicLink(zinkAliasFile.toPath())) {
                return openglDllFile;
            }
            if (!zinkAliasFile.isFile()
                    || zinkAliasFile.length() != openglDllFile.length()
                    || zinkAliasFile.lastModified() < openglDllFile.lastModified()) {
                byte[] zinkBytes = readFileBytes(openglDllFile);
                if (zinkBytes != null) {
                    patchOpenGlDllNameBytes(zinkBytes);
                    writeFileBytes(zinkAliasFile, zinkBytes);
                }
            }
        } catch (Exception | LinkageError ignored) {
        }

        File lwjglFile = new File(parentDir, "lwjgl64.dll");
        if (lwjglFile.isFile() && zinkAliasFile.isFile()) {
            try {
                if (!Files.isSymbolicLink(lwjglFile.toPath())) {
                    byte[] lwjglBytes = readFileBytes(lwjglFile);
                    if (lwjglBytes != null && patchOpenGlDllNameBytes(lwjglBytes) > 0) {
                        writeFileBytes(lwjglFile, lwjglBytes);
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        return zinkAliasFile.isFile() ? zinkAliasFile : openglDllFile;
    }

    private static void applyNativeZinkEnvVars(Win32KernelDll kernel32) {
        // Sur Windows, les variables d'environnement sont insensibles à la casse :
        // - WGL_SWAP_INTERVAL / wgl_swap_interval : supprimer impérativement (Mesa 26.3 refuse "0" car plage [1..4],
        //   et wglSwapIntervalEXT ignore l'appel tant que getenv("WGL_SWAP_INTERVAL") != NULL !).
        // - GALLIUM_THREAD / mesa_glthread_driver : éviter le conflit de double file multithread.
        String[] envUnset = new String[]{
                "WGL_SWAP_INTERVAL",
                "GALLIUM_THREAD",
                "mesa_glthread_driver"
        };
        String[][] envPairs = new String[][]{
                {"GALLIUM_DRIVER", "zink"},
                {"MESA_LOADER_DRIVER_OVERRIDE", "zink"},
                {"LIBGL_ALWAYS_SOFTWARE", "0"},
                {"vblank_mode", "0"},
                {"wgl_frame_latency", "2"},
                {"mesa_glthread", "true"},
                {"zink_shader_object_enable", "true"},
                {"MESA_VK_WSI_PRESENT_MODE", "immediate"},
                {"MESA_SHADER_CACHE_DISABLE", "false"},
                {"MESA_SHADER_CACHE_MAX_SIZE", "2G"},
                {"mesa_no_error", "true"}
        };
        // Désactive par processus les layers implicites Vulkan tierces (ReShade, FeedVK) si non déjà configurées.
        String[][] envIfAbsent = new String[][]{
                {"DISABLE_VK_LAYER_reshade_1", "1"},
                {"DISABLE_VK_LAYER_feed_vk", "1"},
                {"VK_LOADER_LAYERS_DISABLE", "~implicit~"}
        };
        CrtEnvLibrary ucrt = null;
        CrtEnvLibrary msvcrt = null;
        try {
            ucrt = (CrtEnvLibrary) Native.loadLibrary("ucrtbase", CrtEnvLibrary.class);
        } catch (Exception | LinkageError ignored) {
        }
        try {
            msvcrt = (CrtEnvLibrary) Native.loadLibrary("msvcrt", CrtEnvLibrary.class);
        } catch (Exception | LinkageError ignored) {
        }
        for (String unsetKey : envUnset) {
            try {
                kernel32.SetEnvironmentVariableW(new WString(unsetKey), null);
            } catch (Exception | LinkageError ignored) {
            }
            String expr = unsetKey + "=";
            if (ucrt != null) {
                try {
                    ucrt._putenv(expr);
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (msvcrt != null) {
                try {
                    msvcrt._putenv(expr);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
        for (int i = 0; i < envPairs.length; i++) {
            setNativeEnvVar(kernel32, ucrt, msvcrt, envPairs[i][0], envPairs[i][1]);
        }
        for (int i = 0; i < envIfAbsent.length; i++) {
            String k = envIfAbsent[i][0];
            if (!isEnvVarPresent(k)) {
                setNativeEnvVar(kernel32, ucrt, msvcrt, k, envIfAbsent[i][1]);
            }
        }
    }

    private static boolean isEnvVarPresent(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if (System.getenv(key) != null) {
            return true;
        }
        for (String existing : System.getenv().keySet()) {
            if (existing != null && existing.equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static void setNativeEnvVar(
            Win32KernelDll kernel32,
            CrtEnvLibrary ucrt,
            CrtEnvLibrary msvcrt,
            String key,
            String value
    ) {
        try {
            kernel32.SetEnvironmentVariableW(new WString(key), new WString(value));
        } catch (Exception | LinkageError ignored) {
        }
        String expr = key + "=" + value;
        if (ucrt != null) {
            try {
                ucrt._putenv(expr);
            } catch (Exception | LinkageError ignored) {
            }
        }
        if (msvcrt != null) {
            try {
                msvcrt._putenv(expr);
            } catch (Exception | LinkageError ignored) {
            }
        }
    }

    public static String mapLwjglImportToZinkExport(String dllName, String funcName) {
        if (dllName == null || funcName == null || funcName.isEmpty()) {
            return null;
        }
        String lowerDll = dllName.toLowerCase(Locale.ROOT);
        if ("opengl32.dll".equals(lowerDll) || ZINK_ALIAS_DLL.equals(lowerDll)) {
            return funcName;
        }
        if ("gdi32.dll".equals(lowerDll)) {
            switch (funcName) {
                case "ChoosePixelFormat": return "wglChoosePixelFormat";
                case "DescribePixelFormat": return "wglDescribePixelFormat";
                case "SetPixelFormat": return "wglSetPixelFormat";
                case "SwapBuffers": return "wglSwapBuffers";
                case "GetPixelFormat": return "wglGetPixelFormat";
                default: return null;
            }
        }
        return null;
    }

    private static String readBoundedPeAscii(Pointer base, int rva, int sizeOfImage, int maxLen) {
        if (base == null || rva <= 0 || rva >= sizeOfImage || maxLen <= 0) {
            return null;
        }
        int limit = Math.min(maxLen, sizeOfImage - rva);
        byte[] buf = new byte[limit];
        int len = 0;
        while (len < limit) {
            byte b = base.getByte((long) rva + len);
            if (b == 0) {
                return len == 0 ? null : new String(buf, 0, len, StandardCharsets.US_ASCII);
            }
            if (b < 0x20 || b == 0x7F) {
                return null;
            }
            buf[len++] = b;
        }
        return null;
    }

    private static int patchLoadedLwjglModuleInMemory(Win32KernelDll kernel32, Pointer lwjglBase, Pointer zinkModule) {
        if (lwjglBase == null || zinkModule == null) {
            return 0;
        }
        final int IMAGE_SCN_MEM_EXECUTE = 0x20000000;
        final int IMAGE_SCN_MEM_READ = 0x40000000;
        int patchedCount = 0;
        try {
            if (lwjglBase.getShort(0L) != 0x5A4D) { // 'MZ'
                return 0;
            }
            int peOffset = lwjglBase.getInt(0x3CL);
            if (peOffset <= 0 || peOffset > 4096 || lwjglBase.getInt(peOffset) != 0x00004550) { // "PE\0\0"
                return 0;
            }
            short optMagic = lwjglBase.getShort(peOffset + 24L);
            boolean is64 = (optMagic == 0x020B);
            if (!is64 && optMagic != 0x010B) {
                return 0;
            }
            int sizeOfImage = lwjglBase.getInt(peOffset + 0x50L);
            if (sizeOfImage <= 0x1000 || sizeOfImage > 64 * 1024 * 1024) {
                return 0;
            }
            int numRvaAndSizesOffset = is64 ? (peOffset + 0x84) : (peOffset + 0x74);
            int importDirOffset = is64 ? (peOffset + 0x90) : (peOffset + 0x80);
            if (importDirOffset + 4 > sizeOfImage || lwjglBase.getInt(numRvaAndSizesOffset) < 2) {
                return 0;
            }
            int importDirRva = lwjglBase.getInt(importDirOffset);
            if (importDirRva <= 0 || importDirRva > sizeOfImage - 20) {
                return 0;
            }

            IntByReference oldProtect = new IntByReference();
            IntByReference restoreProtect = new IntByReference();
            int descOff = importDirRva;
            for (int d = 0; d < 64 && descOff <= sizeOfImage - 20; d++, descOff += 20) {
                int origFirstThunk = lwjglBase.getInt(descOff);
                int nameRva = lwjglBase.getInt(descOff + 12L);
                int firstThunk = lwjglBase.getInt(descOff + 16L);
                if (nameRva == 0 && firstThunk == 0) {
                    break;
                }
                if (nameRva <= 0 || nameRva >= sizeOfImage || firstThunk <= 0 || firstThunk >= sizeOfImage) {
                    continue;
                }
                String dllName = readBoundedPeAscii(lwjglBase, nameRva, sizeOfImage, 256);
                if (dllName == null) {
                    continue;
                }
                String lowerDll = dllName.toLowerCase(Locale.ROOT);
                if (!"opengl32.dll".equals(lowerDll)
                        && !ZINK_ALIAS_DLL.equals(lowerDll)
                        && !"gdi32.dll".equals(lowerDll)) {
                    continue;
                }

                // Ne jamais lire firstThunk comme ILT après résolution par le chargeur Windows (les entrées sont des VA 64-bit)
                if (origFirstThunk <= 0 || origFirstThunk >= sizeOfImage) {
                    continue;
                }
                int ptrSize = is64 ? 8 : 4;
                for (int idx = 0; idx < 512; idx++) {
                    long slotRva = (long) firstThunk + (long) idx * ptrSize;
                    long lookupRva = (long) origFirstThunk + (long) idx * ptrSize;
                    if (slotRva < 0L || slotRva + ptrSize > sizeOfImage
                            || lookupRva < 0L || lookupRva + ptrSize > sizeOfImage) {
                        break;
                    }
                    long thunkData = is64 ? lwjglBase.getLong(lookupRva) : (lwjglBase.getInt(lookupRva) & 0xFFFFFFFFL);
                    if (thunkData == 0L) {
                        break;
                    }
                    boolean isOrdinal = is64 ? ((thunkData & (1L << 63)) != 0L) : ((thunkData & 0x80000000L) != 0L);
                    if (isOrdinal) {
                        continue;
                    }
                    if (thunkData <= 0L || thunkData >= (long) sizeOfImage - 2L) {
                        continue;
                    }
                    int hintNameRva = (int) thunkData;
                    String funcName = readBoundedPeAscii(lwjglBase, hintNameRva + 2, sizeOfImage, 256);
                    String zinkExport = mapLwjglImportToZinkExport(dllName, funcName);
                    if (zinkExport == null) {
                        continue;
                    }
                    Pointer targetProc = kernel32.GetProcAddress(zinkModule, zinkExport);
                    if (!isNonNullPtr(targetProc)) {
                        continue;
                    }
                    Pointer slotPtr = lwjglBase.share(slotRva);
                    if (kernel32.VirtualProtect(slotPtr, ptrSize, PAGE_READWRITE, oldProtect)) {
                        try {
                            if (is64) {
                                slotPtr.setLong(0L, Pointer.nativeValue(targetProc));
                            } else {
                                slotPtr.setInt(0L, (int) Pointer.nativeValue(targetProc));
                            }
                            patchedCount++;
                        } finally {
                            kernel32.VirtualProtect(slotPtr, ptrSize, oldProtect.getValue(), restoreProtect);
                        }
                    }
                }
            }

            // Remplace également la chaîne "opengl32.dll" uniquement dans les sections de données non-exécutables (.data/.rdata)
            int numSections = lwjglBase.getShort(peOffset + 6L) & 0xFFFF;
            int optHeaderSize = lwjglBase.getShort(peOffset + 20L) & 0xFFFF;
            int secTableOff = peOffset + 24 + optHeaderSize;
            if (secTableOff > 0 && secTableOff < sizeOfImage) {
                for (int s = 0; s < numSections && s < 16; s++) {
                    int sh = secTableOff + s * 40;
                    if (sh < 0 || sh > sizeOfImage - 40) {
                        break;
                    }
                    int characteristics = lwjglBase.getInt(sh + 36L);
                    // Ne jamais retirer PAGE_EXECUTE d'une section .text active dans un processus JVM multithread !
                    if ((characteristics & IMAGE_SCN_MEM_EXECUTE) != 0 || (characteristics & IMAGE_SCN_MEM_READ) == 0) {
                        continue;
                    }
                    int vSize = lwjglBase.getInt(sh + 8L);
                    int vRva = lwjglBase.getInt(sh + 12L);
                    if (vRva <= 0 || vSize < REPLACEMENT_ZINK.length || vSize > 2 * 1024 * 1024
                            || ((long) vRva + (long) vSize) > (long) sizeOfImage) {
                        continue;
                    }
                    byte[] secBytes = lwjglBase.getByteArray(vRva, vSize);
                    int limit = secBytes.length - REPLACEMENT_ZINK.length;
                    for (int i = 0; i <= limit; i++) {
                        if (matchesOpenGlDllNameAt(secBytes, i)) {
                            Pointer strPtr = lwjglBase.share((long) vRva + i);
                            if (kernel32.VirtualProtect(strPtr, REPLACEMENT_ZINK.length, PAGE_READWRITE, oldProtect)) {
                                try {
                                    strPtr.write(0L, REPLACEMENT_ZINK, 0, REPLACEMENT_ZINK.length);
                                } finally {
                                    kernel32.VirtualProtect(strPtr, REPLACEMENT_ZINK.length, oldProtect.getValue(), restoreProtect);
                                }
                            }
                            i += REPLACEMENT_ZINK.length - 1;
                        }
                    }
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
        return patchedCount;
    }

    public static boolean isAllowedZinkDllFile(File dllFile, String lwjglLibPath) {
        if (dllFile == null || lwjglLibPath == null || lwjglLibPath.trim().isEmpty()) {
            return false;
        }
        String name = dllFile.getName().toLowerCase(Locale.ROOT);
        if (!"opengl32.dll".equals(name) && !ZINK_ALIAS_DLL.equals(name)) {
            return false;
        }
        try {
            Path dllPath = dllFile.toPath();
            if (!PureFPSIo.isSafeRegularFile(dllPath)) {
                return false;
            }
            Path realLib = new File(lwjglLibPath.trim()).toPath().toRealPath();
            Path realParent = dllPath.toRealPath().getParent();
            return realParent != null && realParent.equals(realLib);
        } catch (IOException | SecurityException ex) {
            return false;
        }
    }

    /**
     * Pré-charge explicitement la DLL Mesa3D Zink (zinkgl32.dll) et relie l'IAT de lwjgl64.dll
     * vers Zink avant toute création de fenêtre Display.create().
     */
    public static void preloadZinkIfConfigured() {
        if (!PRELOAD_ATTEMPTED.compareAndSet(false, true) || !isVulkanFlagSet()) {
            return;
        }
        if (!System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
            return;
        }
        try {
            String libPath = System.getProperty("org.lwjgl.librarypath", "").trim();
            String dllPath = System.getProperty(VULKAN_DLL_PROP, "").trim();
            File dllFile = dllPath.isEmpty() ? null : new File(dllPath);
            if (dllFile != null && !isAllowedZinkDllFile(dllFile, libPath)) {
                dllFile = null;
            }
            if ((dllFile == null || !dllFile.isFile()) && !libPath.isEmpty()) {
                File candidateOgl = new File(libPath, "opengl32.dll");
                File candidateZink = new File(libPath, ZINK_ALIAS_DLL);
                if (candidateOgl.isFile()) {
                    dllFile = candidateOgl;
                } else if (candidateZink.isFile()) {
                    dllFile = candidateZink;
                }
            }
            if (dllFile == null || !isAllowedZinkDllFile(dllFile, libPath) || dllFile.length() <= 100_000L) {
                return;
            }
            Win32KernelDll kernel32 = (Win32KernelDll) Native.loadLibrary("kernel32", Win32KernelDll.class);

            // Charge exclusivement le chargeur Vulkan système depuis System32 (fail-closed, aucun repli non qualifié)
            File sysVulkanDll = PureFPSIo.resolveWindowsSystem32File("vulkan-1.dll");
            if (sysVulkanDll == null
                    || !isNonNullPtr(kernel32.LoadLibraryW(new WString(sysVulkanDll.getAbsolutePath())))) {
                return;
            }

            applyNativeZinkEnvVars(kernel32);
            File effectiveZinkFile = preparePatchedZinkDllFiles(dllFile);
            if (effectiveZinkFile == null || !PureFPSIo.isSafeRegularFile(effectiveZinkFile)) {
                return;
            }
            File parentDir = effectiveZinkFile.getParentFile();
            boolean dllDirChanged = false;
            try {
                if (parentDir != null && parentDir.isDirectory()) {
                    dllDirChanged = kernel32.SetDllDirectoryW(new WString(parentDir.getAbsolutePath()));
                    // Ne jamais charger vulkan-1.dll depuis un dossier local (uniquement les DLL compagnes Mesa3D)
                    String[] companions = {"libglapi.dll", "libgallium_wgl.dll", "zink_dri.dll"};
                    for (String comp : companions) {
                        File compFile = new File(parentDir, comp);
                        if (PureFPSIo.isSafeRegularFile(compFile) && compFile.length() > 1024L) {
                            try {
                                kernel32.LoadLibraryW(new WString(compFile.getAbsolutePath()));
                            } catch (Exception | LinkageError ignored) {
                            }
                        }
                    }
                }

                Pointer zinkHandle = kernel32.LoadLibraryW(new WString(effectiveZinkFile.getAbsolutePath()));
                if (isNonNullPtr(zinkHandle)) {
                    try {
                        Sys.initialize();
                    } catch (Exception | LinkageError ignored) {
                    }
                    Pointer lwjglModule = kernel32.GetModuleHandleW(new WString("lwjgl64.dll"));
                    if (!isNonNullPtr(lwjglModule)) {
                        lwjglModule = kernel32.GetModuleHandleW(new WString("lwjgl.dll"));
                    }
                    if (isNonNullPtr(lwjglModule)) {
                        patchLoadedLwjglModuleInMemory(kernel32, lwjglModule, zinkHandle);
                    }
                }
            } finally {
                if (dllDirChanged) {
                    try {
                        kernel32.SetDllDirectoryW(null);
                    } catch (Exception | LinkageError ignored) {
                    }
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static final class PropCache {
        final String prop;
        final boolean vulkan;

        PropCache(String prop, boolean vulkan) {
            this.prop = prop;
            this.vulkan = vulkan;
        }
    }

    private static volatile PropCache cachedBackendProp = null;
    private static volatile String cachedRightLabel = null;

    public static boolean isVulkanFlagSet() {
        String prop = System.getProperty(BACKEND_PROP);
        PropCache cache = cachedBackendProp;
        if (cache != null && Objects.equals(prop, cache.prop)) {
            return cache.vulkan;
        }
        boolean flag = prop != null && "vulkan".equalsIgnoreCase(prop.trim());
        cachedBackendProp = new PropCache(prop, flag);
        return flag;
    }

    /** Écrit une fois dans le journal ce qui explique le plus souvent un FPS trop bas. */
    public static void logGraphicsSetup() {
        try {
            String renderer = GL11.glGetString(GL11.GL_RENDERER);
            net.minecraft.client.settings.GameSettings gs = net.minecraft.client.Minecraft.getMinecraft().gameSettings;
            MashLog.info("[FPS] Carte graphique utilisée : " + renderer + " | OpenGL " + GL11.glGetString(GL11.GL_VERSION)
                    + " | " + Display.getWidth() + "x" + Display.getHeight()
                    + " | distance " + gs.renderDistanceChunks + " chunks | limite " + gs.limitFramerate
                    + " | VSync " + gs.enableVsync + " | graphismes " + (gs.fancyGraphics ? "détaillés" : "rapides"));
            if (isSlowRenderer(renderer)) {
                MashLog.info("[FPS] Attention : le jeu n'utilise pas de carte graphique dédiée, les FPS seront limités.");
            }
        } catch (Exception | LinkageError e) {
            MashLog.warnOnce("Lecture de la carte graphique", e);
        }
    }

    /** Rendu logiciel ou puce Intel intégrée (les cartes Intel Arc sont des cartes dédiées). */
    static boolean isSlowRenderer(String renderer) {
        String r = renderer == null ? "" : renderer.toLowerCase(Locale.ROOT);
        return r.contains("gdi generic") || r.contains("llvmpipe") || r.contains("lavapipe") || r.contains("swiftshader")
                || (r.contains("intel") && !r.contains("arc"));
    }

    public static boolean isVulkanActive() {
        if (cachedZinkState == 0) {
            try {
                if (Display.isCreated()) {
                    String renderer = GL11.glGetString(GL11.GL_RENDERER);
                    String version = GL11.glGetString(GL11.GL_VERSION);
                    if (renderer != null) {
                        cachedRendererString = renderer;
                        String lowerR = renderer.toLowerCase(Locale.ROOT);
                        String lowerV = version != null ? version.toLowerCase(Locale.ROOT) : "";
                        cachedZinkState = (lowerR.contains("zink")
                                || lowerR.contains("vulkan")
                                || lowerV.contains("zink")) ? 1 : -1;
                        cachedRightLabel = null;
                        if (cachedZinkState == 1 && ZINK_VSYNC_SYNCED.compareAndSet(false, true)) {
                            try {
                                net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getMinecraft();
                                if (mc != null && mc.gameSettings != null && !mc.gameSettings.enableVsync) {
                                    Display.setVSyncEnabled(false);
                                }
                            } catch (Exception | LinkageError ignored) {
                            }
                        }
                    }
                }
            } catch (Exception | LinkageError ignored) {
            }
        }
        return cachedZinkState != 0 ? (cachedZinkState == 1) : isVulkanFlagSet();
    }

    public static boolean isNativeZinkConfirmed() {
        isVulkanActive();
        return cachedZinkState == 1;
    }

    public static String getF3RightBackendLabel() {
        isVulkanActive();
        String label = cachedRightLabel;
        if (label == null) {
            if (cachedZinkState == 1) {
                label = "\u00a7dBackend: Vulkan 1.3 (Mesa3D Zink)";
            } else {
                String r = cachedRendererString;
                label = "\u00a7eBackend: Vulkan Fallback -> OpenGL (" + (r != null && !r.isEmpty() ? r : "native") + ")";
            }
            cachedRightLabel = label;
        }
        return label;
    }

    public static String getWindowTitle(String version) {
        String safeVersion = (version != null && !version.isEmpty()) ? version : "1.0.0";
        if (isVulkanActive()) {
            String badge = PureFPSConfig.isEnglish() ? "[Vulkan Beta]" : "[Vulkan Bêta]";
            return "MashClient " + safeVersion + " " + badge + " | Minecraft 1.8.9";
        }
        return "MashClient " + safeVersion + " | Minecraft 1.8.9";
    }

    public static String getF3BackendBadge() {
        String beta = PureFPSConfig.isEnglish() ? "Vulkan Beta" : "Vulkan Bêta";
        if (isNativeZinkConfirmed()) {
            return "\u00a7d" + beta + " (Zink)";
        }
        if (isVulkanFlagSet()) {
            return (cachedZinkState == -1 ? "\u00a7e" + beta + " -> OpenGL" : "\u00a7d" + beta);
        }
        return "\u00a7aOpenGL";
    }
}
