package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.event.ClickEvent;
import net.minecraft.event.HoverEvent;
import net.minecraft.util.ChatComponentText;
import net.minecraft.util.ChatStyle;
import net.minecraft.util.EnumChatFormatting;
import net.minecraft.util.IChatComponent;

import javax.imageio.ImageIO;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.datatransfer.UnsupportedFlavorException;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.ref.SoftReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pipeline asynchrone de captures d'écran F2 (0 ms de gel en PvP) :
 * - Convertit et inverse verticalement les pixels OpenGL en une seule passe System.arraycopy vers DataBufferInt.
 * - Encode le PNG sur un thread dédié en arrière-plan (file bornée, zéro saturation mémoire).
 * - Ajoute les actions cliquables [Ouvrir] et [Copier] dans le chat pour coller directement dans Discord (Ctrl+V).
 */
public final class AsyncScreenshotManager {

    private static final String CHAT_PREFIX = "\u00a76[MashClient] ";
    private static final SimpleDateFormat TIMESTAMP_FORMAT = new SimpleDateFormat("yyyy-MM-dd_HH.mm.ss", Locale.ROOT);
    private static final int MAX_CACHED_RECORDS = 8;
    private static final int MAX_IMAGE_DIM = 16384;
    private static final long MAX_IMAGE_PIXELS = 64L * 1024L * 1024L;
    private static final long MAX_CLIPBOARD_PNG_BYTES = 32L * 1024L * 1024L;

    private static final ExecutorService SCREENSHOT_IO = newBoundedDaemonExecutor("MashClient-ScreenshotIO", 6);
    private static final ExecutorService CLIPBOARD_IO = newBoundedDaemonExecutor("MashClient-ClipboardIO", 2);

    private static final AtomicBoolean CLIPBOARD_BUSY = new AtomicBoolean(false);

    private static ExecutorService newBoundedDaemonExecutor(final String threadName, int queueCapacity) {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1,
                1,
                30L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(queueCapacity),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, threadName);
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static final class Record {
        final File file;
        final CountDownLatch ready = new CountDownLatch(1);
        volatile SoftReference<BufferedImage> cachedImage;
        volatile boolean failed = false;

        Record(File file) {
            this.file = file;
        }
    }

    private static final Map<String, Record> RECENT_RECORDS = new LinkedHashMap<String, Record>(16, 0.75F, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Record> eldest) {
            return size() > MAX_CACHED_RECORDS;
        }
    };

    private AsyncScreenshotManager() {
    }

    public static void shutdown() {
        SCREENSHOT_IO.shutdown();
        CLIPBOARD_IO.shutdown();
        synchronized (AsyncScreenshotManager.class) {
            RECENT_RECORDS.clear();
        }
    }

    public static String sanitizeScreenshotFileName(String rawName) {
        if (rawName == null) {
            return null;
        }
        String trimmed = rawName.trim();
        if (trimmed.length() <= 4 || trimmed.length() > 160 || trimmed.startsWith(".")) {
            return null;
        }
        if (trimmed.contains("/") || trimmed.contains("\\") || trimmed.contains(":") || trimmed.contains("..")) {
            return null;
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c < 0x20 || c == 0x7F
                    || c == '<' || c == '>' || c == '"' || c == '|' || c == '?' || c == '*') {
                return null;
            }
        }
        if (!trimmed.toLowerCase(Locale.ROOT).endsWith(".png")) {
            return null;
        }
        return trimmed;
    }

    private static boolean isConfinedInDirectory(File baseDir, File candidate) {
        if (baseDir == null || candidate == null) {
            return false;
        }
        try {
            Path candPath = candidate.toPath();
            if (Files.isSymbolicLink(candPath)) {
                return false;
            }
            File canonBase = baseDir.getCanonicalFile();
            File canonCandidate = candidate.getCanonicalFile();
            File parent = canonCandidate.getParentFile();
            return parent != null && parent.equals(canonBase);
        } catch (IOException | SecurityException ex) {
            return false;
        }
    }

    public static synchronized File allocateScreenshotFile(File screenshotsDir, String customName) {
        File dir = (screenshotsDir != null) ? screenshotsDir : new File("screenshots");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        String normalizedCustom = null;
        if (customName != null) {
            String trimmed = customName.trim();
            if (!trimmed.isEmpty()) {
                normalizedCustom = trimmed.toLowerCase(Locale.ROOT).endsWith(".png")
                        ? trimmed
                        : (trimmed + ".png");
            }
        }
        String safeCustom = sanitizeScreenshotFileName(normalizedCustom);
        if (safeCustom != null) {
            File candidate = new File(dir, safeCustom);
            if (isConfinedInDirectory(dir, candidate)) {
                return candidate;
            }
        }
        String base = TIMESTAMP_FORMAT.format(new Date());
        for (int idx = 1; idx <= 10_000; idx++) {
            File candidate = new File(dir, base + (idx == 1 ? "" : "_" + idx) + ".png");
            if (!candidate.exists() && !RECENT_RECORDS.containsKey(candidate.getName())) {
                return candidate;
            }
        }
        return new File(dir, base + "_" + System.nanoTime() + ".png");
    }

    public static IChatComponent allocateAndSubmitAsyncEncode(
            final File screenshotsDir,
            final String customName,
            final int[] rawPixels,
            final int texWidth,
            final int texHeight,
            final int viewWidth,
            final int viewHeight,
            final boolean fboMode
    ) {
        final File targetFile;
        final Record rec;
        synchronized (AsyncScreenshotManager.class) {
            targetFile = allocateScreenshotFile(screenshotsDir, customName);
            if (targetFile == null) {
                boolean en = PureFPSConfig.isEnglish();
                return new ChatComponentText(CHAT_PREFIX + (en ? "\u00a7cScreenshot failed" : "\u00a7c\u00c9chec de la capture"));
            }
            rec = new Record(targetFile);
            RECENT_RECORDS.put(targetFile.getName(), rec);
        }
        return submitRecordEncode(targetFile, rec, rawPixels, texWidth, texHeight, viewWidth, viewHeight, fboMode);
    }

    public static IChatComponent submitAsyncEncode(
            final File targetFile,
            final int[] rawPixels,
            final int texWidth,
            final int texHeight,
            final int viewWidth,
            final int viewHeight,
            final boolean fboMode
    ) {
        if (targetFile == null) {
            boolean en = PureFPSConfig.isEnglish();
            return new ChatComponentText(CHAT_PREFIX + (en ? "\u00a7cScreenshot failed" : "\u00a7c\u00c9chec de la capture"));
        }
        final Record rec = new Record(targetFile);
        synchronized (AsyncScreenshotManager.class) {
            RECENT_RECORDS.put(targetFile.getName(), rec);
        }
        return submitRecordEncode(targetFile, rec, rawPixels, texWidth, texHeight, viewWidth, viewHeight, fboMode);
    }

    private static IChatComponent submitRecordEncode(
            final File targetFile,
            final Record rec,
            final int[] rawPixels,
            final int texWidth,
            final int texHeight,
            final int viewWidth,
            final int viewHeight,
            final boolean fboMode
    ) {
        final String recordKey = targetFile.getName();
        try {
            SCREENSHOT_IO.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        Path targetPath = targetFile.toPath();
                        if (Files.isSymbolicLink(targetPath)) {
                            throw new IOException("Refusing to overwrite symbolic link");
                        }
                        final BufferedImage img = buildFlippedRgbImage(
                                rawPixels, texWidth, texHeight, viewWidth, viewHeight, fboMode
                        );
                        rec.cachedImage = new SoftReference<BufferedImage>(img);
                        PureFPSIo.writeAtomic(targetFile, new PureFPSIo.OutputWriter() {
                            @Override
                            public void write(OutputStream out) throws IOException {
                                if (!ImageIO.write(img, "png", out)) {
                                    throw new IOException("No PNG ImageIO writer available");
                                }
                            }
                        }, true);
                    } catch (Exception | LinkageError ex) {
                        rec.failed = true;
                        removeRecordIfSame(recordKey, rec);
                        boolean en = PureFPSConfig.isEnglish();
                        String detail = (ex.getMessage() != null && !ex.getMessage().trim().isEmpty())
                                ? ex.getMessage().trim()
                                : ex.getClass().getSimpleName();
                        postClientChat(CHAT_PREFIX + (en
                                ? "\u00a7cFailed to save screenshot (" + recordKey + "): "
                                : "\u00a7c\u00c9chec d'enregistrement de la capture (" + recordKey + ") : ") + detail);
                    } finally {
                        rec.ready.countDown();
                    }
                }
            });
        } catch (RuntimeException rejected) {
            rec.failed = true;
            removeRecordIfSame(recordKey, rec);
            rec.ready.countDown();
            boolean en = PureFPSConfig.isEnglish();
            return new ChatComponentText(CHAT_PREFIX + (en
                    ? "\u00a7eScreenshot queue busy, please wait..."
                    : "\u00a7eFile de captures satur\u00e9e, patientez..."));
        }

        return buildInteractiveChatMessage(targetFile);
    }

    private static void removeRecordIfSame(String key, Record rec) {
        if (key == null || rec == null) {
            return;
        }
        synchronized (AsyncScreenshotManager.class) {
            if (RECENT_RECORDS.get(key) == rec) {
                RECENT_RECORDS.remove(key);
            }
        }
    }

    public static BufferedImage buildFlippedRgbImage(
            int[] rawPixels,
            int texWidth,
            int texHeight,
            int viewWidth,
            int viewHeight,
            boolean fboMode
    ) {
        // Inversion verticale directe en 1 seule passe (OpenGL ligne 0 = bas -> BufferedImage ligne 0 = haut)
        int outW = Math.min(MAX_IMAGE_DIM, Math.max(1, fboMode ? viewWidth : texWidth));
        int outH = Math.min(MAX_IMAGE_DIM, Math.max(1, fboMode ? viewHeight : texHeight));
        if ((long) outW * (long) outH > MAX_IMAGE_PIXELS) {
            outH = (int) Math.max(1L, MAX_IMAGE_PIXELS / outW);
        }
        BufferedImage image = new BufferedImage(outW, outH, BufferedImage.TYPE_INT_RGB);
        if (rawPixels == null || texWidth <= 0 || texHeight <= 0) {
            return image;
        }
        int[] dst = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();

        int copyW = Math.min(outW, texWidth);
        for (int y = 0; y < outH; y++) {
            int glSrcRow = (outH - 1) - y;
            if (glSrcRow >= 0 && glSrcRow < texHeight) {
                long srcOffLong = (long) glSrcRow * (long) texWidth;
                if (srcOffLong >= 0L && srcOffLong + copyW <= rawPixels.length) {
                    System.arraycopy(rawPixels, (int) srcOffLong, dst, y * outW, copyW);
                }
            }
        }
        return image;
    }

    private static ChatComponentText buildChatAction(
            String label,
            EnumChatFormatting color,
            boolean underlined,
            ClickEvent.Action action,
            String clickValue,
            String hoverText
    ) {
        ChatComponentText comp = new ChatComponentText(label);
        ChatStyle style = new ChatStyle()
                .setColor(color)
                .setChatClickEvent(new ClickEvent(action, clickValue))
                .setChatHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, new ChatComponentText(hoverText)));
        if (underlined) {
            style.setUnderlined(Boolean.TRUE);
        }
        comp.setChatStyle(style);
        return comp;
    }

    public static IChatComponent buildInteractiveChatMessage(File targetFile) {
        boolean en = PureFPSConfig.isEnglish();
        if (targetFile == null) {
            return new ChatComponentText(CHAT_PREFIX + (en ? "\u00a7cScreenshot unavailable" : "\u00a7cCapture indisponible"));
        }
        String fileName = targetFile.getName();
        String absPath = targetFile.getAbsolutePath();
        ChatComponentText root = new ChatComponentText(CHAT_PREFIX + (en ? "\u00a7fScreenshot: " : "\u00a7fCapture : "));
        root.appendSibling(buildChatAction(fileName, EnumChatFormatting.GRAY, true,
                ClickEvent.Action.OPEN_FILE, absPath, en ? "\u00a77Open PNG file" : "\u00a77Ouvrir le fichier PNG"));
        root.appendText("  ");
        root.appendSibling(buildChatAction(en ? "[Open]" : "[Ouvrir]", EnumChatFormatting.GREEN, false,
                ClickEvent.Action.OPEN_FILE, absPath, en ? "\u00a7aOpen screenshot" : "\u00a7aOuvrir la capture d'écran"));
        root.appendText(" ");
        root.appendSibling(buildChatAction(en ? "[Copy]" : "[Copier]", EnumChatFormatting.GOLD, false,
                ClickEvent.Action.RUN_COMMAND, "/mashclient copyshot " + fileName,
                en ? "\u00a7eCopy to clipboard (Ctrl+V in Discord)" : "\u00a7eCopier dans le presse-papiers (Ctrl+V sur Discord)"));
        return root;
    }

    public static void copyScreenshotToClipboardAsync(final String fileName) {
        final String cleanName = sanitizeScreenshotFileName(fileName);
        if (cleanName == null || !CLIPBOARD_BUSY.compareAndSet(false, true)) {
            return;
        }
        try {
            CLIPBOARD_IO.execute(new Runnable() {
                @Override
                public void run() {
                    boolean en = PureFPSConfig.isEnglish();
                    try {
                        Record rec;
                        synchronized (AsyncScreenshotManager.class) {
                            rec = RECENT_RECORDS.get(cleanName);
                        }
                        BufferedImage img = null;
                        File diskFile = null;
                        if (rec != null) {
                            rec.ready.await(3, TimeUnit.SECONDS);
                            if (!rec.failed) {
                                SoftReference<BufferedImage> ref = rec.cachedImage;
                                img = (ref != null) ? ref.get() : null;
                                diskFile = rec.file;
                            }
                        }
                        if (img == null) {
                            Minecraft mc = Minecraft.getMinecraft();
                            File baseDir = (mc != null && mc.mcDataDir != null) ? mc.mcDataDir : new File(".");
                            File screenshotsDir = new File(baseDir, "screenshots");
                            if (diskFile == null) {
                                diskFile = new File(screenshotsDir, cleanName);
                            }
                            if (isConfinedInDirectory(screenshotsDir, diskFile)
                                    && PureFPSIo.isSafeRegularFile(diskFile)
                                    && diskFile.length() > 0L
                                    && diskFile.length() <= MAX_CLIPBOARD_PNG_BYTES) {
                                img = ImageIO.read(diskFile);
                            }
                        }
                        if (img == null) {
                            postClientChat(CHAT_PREFIX + (en ? "\u00a7cScreenshot not found: " : "\u00a7cCapture introuvable : ") + cleanName);
                            return;
                        }
                        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new ImageTransferable(img), null);
                        postClientChat(CHAT_PREFIX + (en
                                ? "\u00a7aScreenshot copied to clipboard! (Ctrl+V)"
                                : "\u00a7aCapture copiée dans le presse-papiers ! (Ctrl+V)"));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                    } catch (Exception | LinkageError t) {
                        postClientChat(CHAT_PREFIX + (en
                                ? "\u00a7cFailed to copy screenshot: "
                                : "\u00a7cImpossible de copier la capture : ") + t.getClass().getSimpleName());
                    } finally {
                        CLIPBOARD_BUSY.set(false);
                    }
                }
            });
        } catch (RuntimeException ex) {
            CLIPBOARD_BUSY.set(false);
        }
    }

    private static void postClientChat(final String message) {
        final Minecraft mc = Minecraft.getMinecraft();
        if (mc != null) {
            mc.addScheduledTask(new Runnable() {
                @Override
                public void run() {
                    if (mc.ingameGUI != null && mc.ingameGUI.getChatGUI() != null) {
                        mc.ingameGUI.getChatGUI().printChatMessage(new ChatComponentText(message));
                    }
                }
            });
        }
    }

    private static final class ImageTransferable implements Transferable {
        private final BufferedImage image;

        ImageTransferable(BufferedImage image) {
            this.image = image;
        }

        @Override
        public DataFlavor[] getTransferDataFlavors() {
            return new DataFlavor[]{DataFlavor.imageFlavor};
        }

        @Override
        public boolean isDataFlavorSupported(DataFlavor flavor) {
            return DataFlavor.imageFlavor.equals(flavor);
        }

        @Override
        public Object getTransferData(DataFlavor flavor) throws UnsupportedFlavorException {
            if (!DataFlavor.imageFlavor.equals(flavor)) {
                throw new UnsupportedFlavorException(flavor);
            }
            return this.image;
        }
    }
}
