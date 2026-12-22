package dev.purefps.core;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.IImageBuffer;
import net.minecraft.client.renderer.ThreadDownloadImageData;
import net.minecraft.client.renderer.texture.TextureUtil;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLConnection;
import java.util.Iterator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Pool borné à 4 threads daemon (file bornée) pour le téléchargement HTTP des skins/capes (ThreadDownloadImageData) :
 * - Remplace la création illimitée de 60 à 120 threads OS simultanés à l'entrée d'un lobby Hypixel.
 * - Ajoute des timeouts réseau stricts (10 s) et une validation anti-bombe de décompression image.
 */
public final class SkinDownloadPool {

    private static final Logger LOGGER = LogManager.getLogger("PureFPS-SkinDL");
    private static final AtomicInteger THREAD_ID = new AtomicInteger(0);
    private static final int MAX_SKIN_DOWNLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_SKIN_IMAGE_DIM = 2048;
    private static final long MAX_SKIN_IMAGE_PIXELS = 2048L * 2048L;
    private static final int MAX_QUEUED_DOWNLOADS = 256;

    /**
     * Thread sentinelle jamais démarré : stocké dans ThreadDownloadImageData.imageThread afin que
     * loadTexture() voie imageThread != null et ne soumette jamais deux téléchargements identiques.
     */
    public static final Thread MARKER_THREAD = new Thread("PureFPS-SkinDL-Marker");

    private static final ExecutorService POOL = createPool();

    private static ExecutorService createPool() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                4,
                4,
                30L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(MAX_QUEUED_DOWNLOADS),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "PureFPS-SkinDL-" + THREAD_ID.incrementAndGet());
                        t.setDaemon(true);
                        t.setPriority(Thread.MIN_PRIORITY + 1);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private SkinDownloadPool() {
    }

    public static void shutdown() {
        POOL.shutdownNow();
    }

    public static void submitDownload(
            final ThreadDownloadImageData target,
            final File cacheFile,
            final String imageUrl,
            final IImageBuffer imageBuffer
    ) {
        if (target == null || imageUrl == null || imageUrl.isEmpty()) {
            return;
        }
        try {
            POOL.execute(new Runnable() {
                @Override
                public void run() {
                    downloadBlocking(target, cacheFile, imageUrl, imageBuffer);
                }
            });
        } catch (RuntimeException ex) {
            LOGGER.debug("Skin download queue saturated, dropping {}", imageUrl);
        }
    }

    private static boolean isSafeImageDimensions(byte[] payload) {
        ImageInputStream iis = null;
        ImageReader reader = null;
        try {
            iis = ImageIO.createImageInputStream(new ByteArrayInputStream(payload));
            if (iis == null) {
                return false;
            }
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) {
                return false;
            }
            reader = readers.next();
            reader.setInput(iis, true, true);
            int w = reader.getWidth(0);
            int h = reader.getHeight(0);
            return w > 0 && h > 0
                    && w <= MAX_SKIN_IMAGE_DIM
                    && h <= MAX_SKIN_IMAGE_DIM
                    && (long) w * (long) h <= MAX_SKIN_IMAGE_PIXELS;
        } catch (Exception | LinkageError ignored) {
            return false;
        } finally {
            if (reader != null) {
                try {
                    reader.dispose();
                } catch (Exception ignored) {
                }
            }
            if (iis != null) {
                try {
                    iis.close();
                } catch (IOException ignored) {
                }
            }
        }
    }

    private static void downloadBlocking(
            ThreadDownloadImageData target, File cacheFile, String imageUrl, IImageBuffer imageBuffer
    ) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(imageUrl);
            String protocol = url.getProtocol();
            String host = url.getHost();
            if ((!"http".equalsIgnoreCase(protocol) && !"https".equalsIgnoreCase(protocol))
                    || host == null || host.isEmpty()) {
                return;
            }
            Minecraft mc = Minecraft.getMinecraft();
            URLConnection rawConn = (mc != null && mc.getProxy() != null)
                    ? url.openConnection(mc.getProxy())
                    : url.openConnection();
            if (!(rawConn instanceof HttpURLConnection)) {
                return;
            }
            conn = (HttpURLConnection) rawConn;
            conn.setDoInput(true);
            conn.setDoOutput(false);
            conn.setConnectTimeout(10_000);
            conn.setReadTimeout(10_000);
            conn.connect();
            if (conn.getResponseCode() / 100 != 2 || conn.getContentLengthLong() > MAX_SKIN_DOWNLOAD_BYTES) {
                return;
            }
            byte[] payload;
            try (InputStream stream = conn.getInputStream()) {
                payload = PureFPSIo.readAllBytesBounded(stream, MAX_SKIN_DOWNLOAD_BYTES);
            }
            if (payload == null || payload.length == 0 || !isSafeImageDimensions(payload)) {
                return;
            }
            BufferedImage img = TextureUtil.readBufferedImage(new ByteArrayInputStream(payload));
            if (img == null) {
                return;
            }
            if (cacheFile != null) {
                PureFPSIo.writeAtomic(cacheFile, payload);
            }
            if (imageBuffer != null) {
                img = imageBuffer.parseUserSkin(img);
            }
            if (img != null) {
                target.setBufferedImage(img);
            }
        } catch (Exception | LinkageError e) {
            LOGGER.debug("Couldn't download http texture from {}", imageUrl, e);
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }
}
