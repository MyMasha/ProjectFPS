package dev.purefps.command;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.AsyncScreenshotManager;
import dev.purefps.core.VulkanBackendHelper;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public class PureFPSCommand extends CommandBase {

    private static final String CHAT_PREFIX = "\u00a76[MashClient 1.0.0] ";
    private static final List<String> ALIASES = Collections.unmodifiableList(
            Arrays.asList("mash", "pureclient", "purefps"));

    @Override
    public String getCommandName() {
        return "mashclient";
    }

    @Override
    public List<String> getCommandAliases() {
        return ALIASES;
    }

    @Override
    public String getCommandUsage(ICommandSender sender) {
        return "/mashclient [fps|balanced|quality|hud|status|toggle]";
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (args.length > 0) {
            String sub = args[0];
            if ("profile".equalsIgnoreCase(sub) && args.length > 1) {
                sub = args[1];
            }
            switch (sub.toLowerCase(Locale.ROOT)) {
                case "fps":
                    applyAndNotify(sender, PureFPSProfile.FPS);
                    return;
                case "balanced":
                case "equilibre":
                    applyAndNotify(sender, PureFPSProfile.BALANCED);
                    return;
                case "quality":
                case "qualite":
                    applyAndNotify(sender, PureFPSProfile.QUALITY);
                    return;
                case "hud":
                    openGuiNextTick(true);
                    return;
                case "copyshot":
                case "copyscreenshot":
                    if (args.length > 1) {
                        AsyncScreenshotManager.copyScreenshotToClipboardAsync(buildString(args, 1));
                    }
                    return;
                case "toggle":
                    PureFPSConfig.enabled = !PureFPSConfig.enabled;
                    PureFPSConfig.refreshProfileAfterManualEdit();
                    PureFPSConfig.save();
                    if (Minecraft.getMinecraft().renderGlobal != null) {
                        Minecraft.getMinecraft().renderGlobal.loadRenderers();
                    }
                    boolean en = PureFPSConfig.isEnglish();
                    send(sender, "\u00a7fClient & Optimizations: "
                            + (PureFPSConfig.enabled ? (en ? "\u00a7aENABLED" : "\u00a7aACTIVÉS")
                            : (en ? "\u00a7cDISABLED" : "\u00a7cDÉSACTIVÉS")));
                    return;
                case "status":
                    send(sender, "\u00a77" + (PureFPSConfig.isEnglish() ? "Profile: " : "Profil: ")
                            + PureFPSConfig.activeProfile.getColoredName()
                            + " \u00a77| Backend: " + VulkanBackendHelper.getF3BackendBadge()
                            + " \u00a77| Modules: \u00a7e" + MashModules.getActiveCount() + "/203"
                            + " \u00a77| MultiDraw: \u00a7a" + PureFPSConfig.chunksBatchedLastFrame + "c->" + PureFPSConfig.multiDrawsLastFrame + "d"
                            + " \u00a77| Culled E:\u00a7a" + PureFPSConfig.culledEntitiesLastFrame
                            + " \u00a77TE:\u00a7a" + PureFPSConfig.culledTileEntitiesLastFrame
                            + " \u00a77P:\u00a7a" + PureFPSConfig.culledParticlesLastFrame);
                    return;
                default:
                    break;
            }
        }
        openGuiNextTick(false);
    }

    private static void send(ICommandSender sender, String body) {
        sender.addChatMessage(new ChatComponentText(CHAT_PREFIX + body));
    }

    private static void openGuiNextTick(final boolean focusHudTab) {
        MinecraftForge.EVENT_BUS.register(new Object() {
            @SubscribeEvent
            public void onClientTick(TickEvent.ClientTickEvent event) {
                if (event.phase == TickEvent.Phase.END) {
                    MinecraftForge.EVENT_BUS.unregister(this);
                    Minecraft.getMinecraft().displayGuiScreen(
                            focusHudTab ? GuiMashClientMenu.openHudEditor(null) : new GuiMashClientMenu(null));
                }
            }
        });
    }

    private static void applyAndNotify(ICommandSender sender, PureFPSProfile profile) {
        PureFPSConfig.applyProfile(profile, true);
        MashModules.syncFromPureConfig();
        PureFPSConfig.save();
        send(sender, "\u00a77" + (PureFPSConfig.isEnglish() ? "Applied profile: " : "Profil appliqué : ")
                + profile.getColoredName() + " \u00a78(\u00a77" + profile.getDescription() + "\u00a78)");
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args, BlockPos pos) {
        if (args.length == 1) {
            return getListOfStringsMatchingLastWord(args, "fps", "balanced", "quality", "hud", "profile", "status", "toggle");
        }
        if (args.length == 2 && "profile".equalsIgnoreCase(args[0])) {
            return getListOfStringsMatchingLastWord(args, "fps", "balanced", "quality");
        }
        return null;
    }
}
