package dev.purefps;

import dev.purefps.client.ClientEventBridge;
import dev.purefps.client.audio.LowLatencyAudioConfigurator;
import dev.purefps.client.audio.MashAudioEngine;
import dev.purefps.command.PureFPSCommand;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ClientHangWatchdog;
import dev.purefps.core.ModernTlsTrustHelper;
import dev.purefps.core.VulkanBackendHelper;
import dev.purefps.module.MashModules;
import net.minecraftforge.client.ClientCommandHandler;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.event.FMLInitializationEvent;
import net.minecraftforge.fml.common.event.FMLPreInitializationEvent;
import org.lwjgl.opengl.Display;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.nio.ByteBuffer;

@Mod(
        modid = PureFPSMod.MODID,
        name = PureFPSMod.NAME,
        version = PureFPSMod.VERSION,
        clientSideOnly = true,
        acceptableRemoteVersions = "*"
)
public class PureFPSMod {

    public static final String MODID = "purefps";
    public static final String NAME = "MashClient";
    public static final String VERSION = "1.0.3";

    @Mod.EventHandler
    public void preInit(FMLPreInitializationEvent event) {
        File mcDir = event.getModConfigurationDirectory().getParentFile();
        ClientHangWatchdog.start(mcDir);
        ClientHangWatchdog.markPhase("FML:preInit", true);
        ModernTlsTrustHelper.installModernRootTrustIfNeeded();
        VulkanBackendHelper.preloadZinkIfConfigured();
        LowLatencyAudioConfigurator.applyBeforeOpenALInit(mcDir);
        PureFPSConfig.init(mcDir);
        MashModules.init(mcDir);
        MashAudioEngine.ensurePrewarmed();
        applyMashWindowIcon();
        ClientHangWatchdog.markPhase("FML:preInit:done", true);
    }

    @Mod.EventHandler
    public void init(FMLInitializationEvent event) {
        ClientHangWatchdog.markPhase("FML:init", true);
        MinecraftForge.EVENT_BUS.register(new ClientEventBridge());
        ClientCommandHandler.instance.registerCommand(new PureFPSCommand());

        PureFPSConfig.syncStartupGameSettingsIfNeeded();
        if (Display.isCreated()) {
            Display.setTitle(VulkanBackendHelper.getWindowTitle(VERSION));
            applyMashWindowIcon();
        }
        ClientHangWatchdog.markPhase("FML:init:done", true);
    }

    private static void applyMashWindowIcon() {
        if (!Display.isCreated()) {
            return;
        }
        try {
            ByteBuffer icon16 = loadIconRgbaBuffer("/assets/purefps/textures/gui/mash_icon_16.png");
            ByteBuffer icon32 = loadIconRgbaBuffer("/assets/purefps/textures/gui/mash_icon_32.png");
            if (icon16 != null && icon32 != null) {
                Display.setIcon(new ByteBuffer[]{icon16, icon32});
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static ByteBuffer loadIconRgbaBuffer(String resourcePath) throws Exception {
        try (InputStream in = PureFPSMod.class.getResourceAsStream(resourcePath)) {
            if (in == null) {
                return null;
            }
            BufferedImage img = ImageIO.read(in);
            if (img == null) {
                return null;
            }
            int w = img.getWidth();
            int h = img.getHeight();
            int[] argb = img.getRGB(0, 0, w, h, null, 0, w);
            ByteBuffer buf = ByteBuffer.allocateDirect(w * h * 4);
            for (int px : argb) {
                buf.put((byte) (px >> 16)).put((byte) (px >> 8)).put((byte) px).put((byte) (px >>> 24));
            }
            buf.flip();
            return buf;
        }
    }
}
