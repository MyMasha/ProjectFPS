package dev.purefps.command;

import dev.purefps.PureFPSMod;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import dev.purefps.core.AdaptivePerformanceTuner;
import dev.purefps.core.AsyncScreenshotManager;
import dev.purefps.core.HudCache;
import dev.purefps.core.VulkanBackendHelper;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.module.MashCategory;
import dev.purefps.module.MashModule;
import dev.purefps.module.MashModules;
import net.minecraft.client.Minecraft;
import net.minecraft.command.CommandBase;
import net.minecraft.command.ICommandSender;
import net.minecraft.util.BlockPos;
import net.minecraft.util.ChatComponentText;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.common.gameevent.TickEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public class PureFPSCommand extends CommandBase {

    public static final String CHAT_PREFIX = "\u00a76[MashClient " + PureFPSMod.VERSION + "] ";
    private static final List<String> ALIASES = Collections.unmodifiableList(
            Arrays.asList("mash", "pureclient", "purefps"));
    private static final String[] EMPTY_ARGS = new String[0];

    private static final AtomicBoolean GUI_OPEN_PENDING = new AtomicBoolean(false);
    private static volatile boolean pendingFocusHudTab = false;
    private static final PendingGuiOpener GUI_OPEN_LISTENER = new PendingGuiOpener();

    public interface Subcommand {
        String getName();

        default List<String> getAliases() {
            return Collections.emptyList();
        }

        String getUsage();

        String getDescription();

        void execute(ICommandSender sender, String[] args);

        default List<String> tabComplete(ICommandSender sender, String[] args) {
            return Collections.emptyList();
        }
    }

    public static final class PendingGuiOpener {
        @SubscribeEvent
        public void onClientTick(TickEvent.ClientTickEvent event) {
            if (event == null || event.phase != TickEvent.Phase.END) {
                return;
            }
            try {
                if (MinecraftForge.EVENT_BUS != null) {
                    MinecraftForge.EVENT_BUS.unregister(this);
                }
            } finally {
                boolean hudTab = pendingFocusHudTab;
                GUI_OPEN_PENDING.set(false);
                Minecraft mc = getMinecraftSafe();
                if (mc != null) {
                    mc.displayGuiScreen(
                            hudTab ? GuiMashClientMenu.openHudEditor(null) : new GuiMashClientMenu(null));
                }
            }
        }
    }

    private final Map<String, Subcommand> subcommands = new LinkedHashMap<String, Subcommand>();
    private final Map<String, Subcommand> aliasLookup = new LinkedHashMap<String, Subcommand>();

    public PureFPSCommand() {
        registerDefaultSubcommands();
    }

    public void registerSubcommand(Subcommand subcommand) {
        if (subcommand == null) {
            throw new IllegalArgumentException("Subcommand must not be null");
        }
        String rawName = subcommand.getName();
        if (rawName == null || rawName.trim().isEmpty()) {
            throw new IllegalArgumentException("Subcommand name must not be empty");
        }
        String canonical = rawName.trim().toLowerCase(Locale.ROOT);
        subcommands.put(canonical, subcommand);
        aliasLookup.put(canonical, subcommand);

        List<String> aliases = subcommand.getAliases();
        if (aliases != null) {
            for (int i = 0; i < aliases.size(); i++) {
                String alias = aliases.get(i);
                if (alias != null) {
                    String normAlias = alias.trim().toLowerCase(Locale.ROOT);
                    if (!normAlias.isEmpty() && !subcommands.containsKey(normAlias)) {
                        aliasLookup.put(normAlias, subcommand);
                    }
                }
            }
        }
    }

    public Map<String, Subcommand> getRegisteredSubcommands() {
        return Collections.unmodifiableMap(subcommands);
    }

    public Subcommand getSubcommand(String nameOrAlias) {
        if (nameOrAlias == null) {
            return null;
        }
        String normalized = nameOrAlias.trim().toLowerCase(Locale.ROOT);
        if (normalized.isEmpty()) {
            return null;
        }
        return aliasLookup.get(normalized);
    }

    private void registerDefaultSubcommands() {
        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "help";
            }

            @Override
            public List<String> getAliases() {
                return Collections.singletonList("?");
            }

            @Override
            public String getUsage() {
                return "/mashclient help [subcommand]";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "List all available MashClient commands"
                        : "Affiche la liste de toutes les commandes MashClient";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                executeHelp(sender, args);
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    return matchLastWord(args, subcommands.keySet());
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new ProfileShortcutSubcommand("fps", Collections.<String>emptyList(), PureFPSProfile.FPS));
        registerSubcommand(new ProfileShortcutSubcommand(
                "balanced",
                Arrays.asList("equilibre", "\u00e9quilibr\u00e9"),
                PureFPSProfile.BALANCED));
        registerSubcommand(new ProfileShortcutSubcommand(
                "quality",
                Arrays.asList("qualite", "qualit\u00e9"),
                PureFPSProfile.QUALITY));

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "hudcache";
            }

            @Override
            public String getUsage() {
                return "/mashclient hudcache";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Turn the HUD cache on or off (more FPS)"
                        : "Active ou coupe le cache du HUD (plus de FPS)";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                PureFPSConfig.hudCache = !PureFPSConfig.hudCache;
                PureFPSConfig.markDirty();
                MashModules.saveConfigAndModulesNow();
                boolean on = PureFPSConfig.hudCache;
                send(sender, PureFPSConfig.isEnglish()
                        ? "\u00a7fHUD cache: " + (on ? "\u00a7aon" : "\u00a7coff")
                        : "\u00a7fCache du HUD : " + (on ? "\u00a7aactivé" : "\u00a7ccoupé"));
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "hudscale";
            }

            @Override
            public List<String> getAliases() {
                return Collections.singletonList("scale");
            }

            @Override
            public String getUsage() {
                return "/mashclient hudscale <0.5..2.0|reset>";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Set or reset the global HUD scale multiplier"
                        : "Règle ou réinitialise l'échelle globale du HUD";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                boolean en = PureFPSConfig.isEnglish();
                if (args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
                    int pct = Math.round(PureFPSConfig.globalHudScale * 100.0F);
                    send(sender, "\u00a77" + (en ? "Global HUD scale: \u00a7e" : "Échelle HUD globale : \u00a7e")
                            + pct + "% (" + String.format(Locale.ROOT, "%.2fx", PureFPSConfig.globalHudScale) + ")"
                            + " \u00a78| \u00a77" + (en ? "Usage: " : "Utilisation : ") + "\u00a7e" + getUsage());
                    return;
                }
                String raw = args[0].trim().toLowerCase(Locale.ROOT);
                if ("reset".equals(raw) || "default".equals(raw)) {
                    MashModules.resetGlobalHudScale();
                    send(sender, "\u00a7a" + (en ? "Global HUD scale reset to \u00a7e100% (1.00x)" : "Échelle HUD globale réinitialisée à \u00a7e100% (1.00x)"));
                    return;
                }
                boolean isPercent = raw.endsWith("%");
                String cleaned = raw;
                if (cleaned.endsWith("%") || cleaned.endsWith("x")) {
                    cleaned = cleaned.substring(0, cleaned.length() - 1).trim();
                }
                try {
                    float parsed = Float.parseFloat(cleaned);
                    if (isPercent || parsed > 10.0F) {
                        parsed *= 0.01F;
                    }
                    if (!Float.isFinite(parsed) || parsed < 0.50F || parsed > 2.00F) {
                        send(sender, "\u00a7c" + (en ? "Scale must be between 0.50 and 2.00 (50%..200%)."
                                : "L'échelle doit être comprise entre 0.50 et 2.00 (50%..200%)."));
                        return;
                    }
                    PureFPSConfig.setGlobalHudScale(parsed);
                    MashModules.saveConfigAndModulesNow();
                    int pct = Math.round(PureFPSConfig.globalHudScale * 100.0F);
                    send(sender, "\u00a7f" + (en ? "Global HUD scale set to \u00a7a" : "Échelle HUD globale réglée sur \u00a7a")
                            + pct + "% (" + String.format(Locale.ROOT, "%.2fx", PureFPSConfig.globalHudScale) + ")");
                } catch (NumberFormatException ignored) {
                    send(sender, "\u00a7c" + (en ? "Invalid scale: \u00a7f" : "Échelle invalide : \u00a7f")
                            + args[0] + "\u00a77. " + (en ? "Usage: \u00a7e" : "Utilisation : \u00a7e") + getUsage());
                }
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    return getListOfStringsMatchingLastWord(args, "0.75", "1.0", "1.25", "1.5", "2.0", "reset");
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "hudsync";
            }

            @Override
            public List<String> getAliases() {
                return Collections.singletonList("hudstyle");
            }

            @Override
            public String getUsage() {
                return "/mashclient hudsync <on|off|apply|reset>";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Toggle or apply global HUD visual style across all widgets"
                        : "Active, applique ou réinitialise le style visuel global du HUD";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                boolean en = PureFPSConfig.isEnglish();
                if (args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
                    send(sender, "\u00a77" + (en ? "Global HUD sync: " : "Sync Globale HUD : ")
                            + formatStateBadge(PureFPSConfig.globalHudStyleEnabled, en)
                            + " \u00a78| \u00a77" + (en ? "Usage: " : "Utilisation : ") + "\u00a7e" + getUsage());
                    return;
                }
                String action = args[0].trim().toLowerCase(Locale.ROOT);
                switch (action) {
                    case "on":
                    case "enable":
                    case "true":
                        PureFPSConfig.globalHudStyleEnabled = true;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        send(sender, "\u00a7f" + (en ? "Global HUD sync: \u00a7aENABLED" : "Sync Globale HUD : \u00a7aACTIVÉE"));
                        break;
                    case "off":
                    case "disable":
                    case "false":
                        PureFPSConfig.globalHudStyleEnabled = false;
                        HudCache.markDirty();
                        PureFPSConfig.markDirty();
                        MashModules.saveConfigAndModulesNow();
                        send(sender, "\u00a7f" + (en ? "Global HUD sync: \u00a7cDISABLED" : "Sync Globale HUD : \u00a7cDÉSACTIVÉE"));
                        break;
                    case "apply":
                    case "all":
                        MashModules.applyGlobalHudStyleToAll();
                        send(sender, "\u00a7a" + (en
                                ? "Global HUD style applied to all \u00a7e" + MashModules.getHudModules().size() + "\u00a7a HUD widgets."
                                : "Style HUD global appliqué aux \u00a7e" + MashModules.getHudModules().size() + "\u00a7a widgets HUD."));
                        break;
                    case "reset":
                        MashModules.resetGlobalHudStyle();
                        send(sender, "\u00a7a" + (en ? "Global HUD style reset to defaults." : "Style HUD global réinitialisé par défaut."));
                        break;
                    default:
                        send(sender, "\u00a7c" + (en ? "Invalid action: \u00a7f" : "Action invalide : \u00a7f")
                                + args[0] + "\u00a77. " + (en ? "Expected: \u00a7eon|off|apply|reset" : "Attendu : \u00a7eon|off|apply|reset"));
                        break;
                }
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    return getListOfStringsMatchingLastWord(args, "on", "off", "apply", "reset");
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "tier";
            }

            @Override
            public List<String> getAliases() {
                return Arrays.asList("hw", "hardware");
            }

            @Override
            public String getUsage() {
                return "/mashclient tier <auto|low|mid|high>";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Select adaptive hardware performance tier (auto/low/mid/high)"
                        : "Choisit le profil matériel adaptatif (auto/low/mid/high)";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                boolean en = PureFPSConfig.isEnglish();
                if (args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
                    AdaptivePerformanceTuner.HardwareTier eff = AdaptivePerformanceTuner.getEffectiveTier();
                    send(sender, "\u00a77" + (en ? "Hardware tier: \u00a7e" : "Profil matériel : \u00a7e")
                            + PureFPSConfig.adaptivePerformanceTier.toUpperCase(Locale.ROOT)
                            + " \u00a78(" + (en ? "active: " : "actif : ") + "\u00a7b" + eff.name() + "\u00a78)"
                            + " \u00a78| \u00a77" + (en ? "Usage: " : "Utilisation : ") + "\u00a7e" + getUsage());
                    return;
                }
                AdaptivePerformanceTuner.PerformanceTierMode parsed =
                        AdaptivePerformanceTuner.PerformanceTierMode.parseOrNull(args[0]);
                if (parsed == null) {
                    send(sender, "\u00a7c" + (en ? "Unknown tier: \u00a7f" : "Profil matériel inconnu : \u00a7f")
                            + args[0] + "\u00a77. "
                            + (en ? "Valid: \u00a7eauto, low, mid, high" : "Valides : \u00a7eauto, low, mid, high"));
                    return;
                }
                PureFPSConfig.setAdaptivePerformanceTier(parsed.getId());
                HudCache.markDirty();
                MashModules.saveConfigAndModulesNow();
                AdaptivePerformanceTuner.HardwareTier eff = AdaptivePerformanceTuner.getEffectiveTier();
                send(sender, "\u00a7f" + (en ? "Adaptive hardware tier set to \u00a7a" : "Profil matériel réglé sur \u00a7a")
                        + parsed.getId().toUpperCase(Locale.ROOT)
                        + " \u00a78(" + (en ? "active: " : "actif : ") + "\u00a7b" + eff.name() + "\u00a78)");
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    return getListOfStringsMatchingLastWord(args, "auto", "low", "mid", "high");
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "profile";
            }

            @Override
            public String getUsage() {
                return "/mashclient profile <fps|balanced|quality>";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Switch active performance profile"
                        : "Change le profil de performance actif";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                boolean en = PureFPSConfig.isEnglish();
                if (args.length == 0) {
                    PureFPSProfile active = PureFPSConfig.activeProfile != null
                            ? PureFPSConfig.activeProfile : PureFPSProfile.BALANCED;
                    send(sender, "\u00a77" + (en ? "Active profile: " : "Profil actif : ")
                            + active.getColoredName()
                            + " \u00a78| \u00a77" + (en ? "Usage: " : "Utilisation : ") + "\u00a7e" + getUsage());
                    return;
                }
                PureFPSProfile parsed = PureFPSProfile.parseOrNull(args[0]);
                if (parsed == null || !parsed.isPreset()) {
                    send(sender, "\u00a7c" + (en ? "Unknown profile: \u00a7f" : "Profil inconnu : \u00a7f")
                            + args[0] + "\u00a77. "
                            + (en ? "Valid profiles: \u00a7efps, balanced, quality"
                            : "Profils valides : \u00a7efps, balanced, quality"));
                    return;
                }
                applyAndNotify(sender, parsed);
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    return getListOfStringsMatchingLastWord(args, "fps", "balanced", "quality");
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "hud";
            }

            @Override
            public String getUsage() {
                return "/mashclient hud";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Open the HUD layout editor"
                        : "Ouvre l'\u00e9diteur de disposition HUD";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                openGuiNextTick(true);
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "module";
            }

            @Override
            public List<String> getAliases() {
                return Collections.singletonList("mod");
            }

            @Override
            public String getUsage() {
                return "/mashclient module <id> [on|off|toggle]";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Inspect or toggle a module by ID"
                        : "Affiche ou bascule un module par identifiant";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                executeModule(sender, args);
            }

            @Override
            public List<String> tabComplete(ICommandSender sender, String[] args) {
                if (args.length == 1) {
                    List<MashModule> all = MashModules.getAll();
                    List<String> ids = new ArrayList<String>(all.size());
                    for (int i = 0; i < all.size(); i++) {
                        ids.add(all.get(i).getId());
                    }
                    return matchLastWord(args, ids);
                }
                if (args.length == 2) {
                    return getListOfStringsMatchingLastWord(args, "on", "off", "toggle");
                }
                return Collections.emptyList();
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "status";
            }

            @Override
            public String getUsage() {
                return "/mashclient status";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Show active profile, backend, modules, and culling stats"
                        : "Affiche le profil, le backend, les modules et les stats de culling";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                PureFPSProfile active = PureFPSConfig.activeProfile != null
                        ? PureFPSConfig.activeProfile : PureFPSProfile.BALANCED;
                int totalModules = MashModules.getAll().size();
                send(sender, "\u00a77" + (PureFPSConfig.isEnglish() ? "Profile: " : "Profil: ")
                        + active.getColoredName()
                        + " \u00a77| Backend: " + VulkanBackendHelper.getF3BackendBadge()
                        + " \u00a77| Modules: \u00a7e" + MashModules.getActiveCount() + "/" + totalModules
                        + " \u00a77| MultiDraw: \u00a7a" + PureFPSConfig.chunksBatchedLastFrame + "c->" + PureFPSConfig.multiDrawsLastFrame + "d"
                        + " \u00a77| Culled E:\u00a7a" + PureFPSConfig.culledEntitiesLastFrame
                        + " \u00a77TE:\u00a7a" + PureFPSConfig.culledTileEntitiesLastFrame
                        + " \u00a77P:\u00a7a" + PureFPSConfig.culledParticlesLastFrame);
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "toggle";
            }

            @Override
            public String getUsage() {
                return "/mashclient toggle";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Enable or disable MashClient optimizations globally"
                        : "Active ou d\u00e9sactive globalement les optimisations MashClient";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                PureFPSConfig.enabled = !PureFPSConfig.enabled;
                PureFPSConfig.refreshProfileAfterManualEdit();
                PureFPSConfig.save();
                MashModules.syncFromPureConfig();
                MashModules.saveNow();
                reloadRenderersSafe();
                boolean en = PureFPSConfig.isEnglish();
                send(sender, "\u00a7f" + (en ? "Client & Optimizations: " : "Client & Optimisations : ")
                        + (PureFPSConfig.enabled ? (en ? "\u00a7aENABLED" : "\u00a7aACTIV\u00c9S")
                        : (en ? "\u00a7cDISABLED" : "\u00a7cD\u00c9SACTIV\u00c9S")));
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "reset";
            }

            @Override
            public String getUsage() {
                return "/mashclient reset";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Reset configuration and all modules to factory defaults"
                        : "R\u00e9initialise la configuration et tous les modules par d\u00e9faut";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                executeReset(sender);
            }
        });

        registerSubcommand(new Subcommand() {
            @Override
            public String getName() {
                return "copyshot";
            }

            @Override
            public List<String> getAliases() {
                return Collections.singletonList("copyscreenshot");
            }

            @Override
            public String getUsage() {
                return "/mashclient copyshot <filename>";
            }

            @Override
            public String getDescription() {
                return PureFPSConfig.isEnglish()
                        ? "Copy a saved screenshot to the clipboard"
                        : "Copie une capture d'\u00e9cran dans le presse-papiers";
            }

            @Override
            public void execute(ICommandSender sender, String[] args) {
                if (args.length == 0) {
                    boolean en = PureFPSConfig.isEnglish();
                    send(sender, "\u00a7c" + (en ? "Missing filename. Usage: \u00a7e" : "Nom de fichier manquant. Utilisation : \u00a7e")
                            + getUsage());
                    return;
                }
                AsyncScreenshotManager.copyScreenshotToClipboardAsync(buildString(args, 0));
            }
        });
    }

    private final class ProfileShortcutSubcommand implements Subcommand {
        private final String name;
        private final List<String> aliases;
        private final PureFPSProfile profile;

        ProfileShortcutSubcommand(String name, List<String> aliases, PureFPSProfile profile) {
            this.name = name;
            this.aliases = aliases;
            this.profile = profile;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public List<String> getAliases() {
            return aliases;
        }

        @Override
        public String getUsage() {
            return "/mashclient " + name;
        }

        @Override
        public String getDescription() {
            return profile.getDescription();
        }

        @Override
        public void execute(ICommandSender sender, String[] args) {
            applyAndNotify(sender, profile);
        }
    }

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
        StringBuilder sb = new StringBuilder("/mashclient [");
        boolean first = true;
        for (String name : subcommands.keySet()) {
            if (!first) {
                sb.append('|');
            }
            sb.append(name);
            first = false;
        }
        sb.append(']');
        return sb.toString();
    }

    @Override
    public int getRequiredPermissionLevel() {
        return 0;
    }

    @Override
    public void processCommand(ICommandSender sender, String[] args) {
        if (args == null || args.length == 0) {
            openGuiNextTick(false);
            return;
        }
        String rawSub = args[0] != null ? args[0].trim() : "";
        if (rawSub.isEmpty()) {
            openGuiNextTick(false);
            return;
        }

        Subcommand subcommand = getSubcommand(rawSub);
        if (subcommand != null) {
            String[] subArgs = args.length > 1 ? Arrays.copyOfRange(args, 1, args.length) : EMPTY_ARGS;
            subcommand.execute(sender, subArgs);
            return;
        }

        boolean en = PureFPSConfig.isEnglish();
        send(sender, "\u00a7c" + (en ? "Unknown subcommand: \u00a7f" : "Sous-commande inconnue : \u00a7f")
                + rawSub + "\u00a77. "
                + (en ? "Type \u00a7e/mashclient help \u00a77for available commands."
                : "Tapez \u00a7e/mashclient help \u00a77pour voir les commandes disponibles."));
    }

    private void executeHelp(ICommandSender sender, String[] args) {
        boolean en = PureFPSConfig.isEnglish();
        if (args.length > 0 && args[0] != null && !args[0].trim().isEmpty()) {
            Subcommand target = getSubcommand(args[0]);
            if (target == null) {
                send(sender, "\u00a7c" + (en ? "Unknown subcommand: \u00a7f" : "Sous-commande inconnue : \u00a7f")
                        + args[0].trim() + "\u00a77. "
                        + (en ? "Type \u00a7e/mashclient help \u00a77to list all commands."
                        : "Tapez \u00a7e/mashclient help \u00a77pour lister toutes les commandes."));
                return;
            }
            send(sender, "\u00a7e" + target.getUsage() + " \u00a78- \u00a77" + target.getDescription());
            List<String> aliases = target.getAliases();
            if (aliases != null && !aliases.isEmpty()) {
                sendRaw(sender, " \u00a78" + (en ? "Aliases: \u00a77" : "Alias : \u00a77") + joinStrings(aliases, ", "));
            }
            return;
        }

        send(sender, "\u00a7f" + (en ? "Available commands (\u00a7e" : "Commandes disponibles (\u00a7e")
                + subcommands.size() + "\u00a7f):");
        for (Subcommand sub : subcommands.values()) {
            sendRaw(sender, " \u00a7e" + sub.getUsage() + " \u00a78- \u00a77" + sub.getDescription());
        }
        sendRaw(sender, " \u00a78" + (en
                ? "Aliases: \u00a77/mash, /pureclient, /purefps \u00a78| \u00a77Run \u00a7e/mashclient \u00a77with no args to open the menu."
                : "Alias : \u00a77/mash, /pureclient, /purefps \u00a78| \u00a77Lancez \u00a7e/mashclient \u00a77sans argument pour ouvrir le menu."));
    }

    private void executeModule(ICommandSender sender, String[] args) {
        boolean en = PureFPSConfig.isEnglish();
        if (args.length == 0 || args[0] == null || args[0].trim().isEmpty()) {
            send(sender, "\u00a77" + (en ? "Usage: " : "Utilisation : ")
                    + "\u00a7e/mashclient module <id> [on|off|toggle] \u00a78(\u00a7e"
                    + MashModules.getActiveCount() + "/" + MashModules.getAll().size()
                    + (en ? " active\u00a78)" : " actifs\u00a78)"));
            return;
        }

        String rawId = args[0].trim();
        MashModule mod = findModuleById(rawId);
        if (mod == null) {
            List<MashModule> suggestions = MashModules.filter(MashCategory.ALL, false, false, rawId);
            StringBuilder msg = new StringBuilder();
            msg.append("\u00a7c").append(en ? "Module not found: \u00a7f" : "Module introuvable : \u00a7f").append(rawId);
            if (!suggestions.isEmpty()) {
                msg.append("\u00a77. ").append(en ? "Did you mean: \u00a7e" : "Suggestions : \u00a7e");
                int limit = Math.min(3, suggestions.size());
                for (int i = 0; i < limit; i++) {
                    if (i > 0) {
                        msg.append("\u00a77, \u00a7e");
                    }
                    msg.append(suggestions.get(i).getId());
                }
            } else {
                msg.append("\u00a77. ").append(en
                        ? "Use Tab completion to browse module IDs."
                        : "Utilisez la compl\u00e9tion Tab pour parcourir les identifiants.");
            }
            send(sender, msg.toString());
            return;
        }

        if (args.length == 1) {
            send(sender, "\u00a7f" + mod.getDisplayName() + " \u00a78(" + mod.getId() + ")\u00a77: "
                    + formatStateBadge(mod.isEnabled(), en)
                    + " \u00a78| \u00a77" + (en ? "Use " : "Utilisez ")
                    + "\u00a7e/mashclient module " + mod.getId() + " <on|off|toggle>");
            return;
        }

        String action = args[1] != null ? args[1].trim().toLowerCase(Locale.ROOT) : "";
        switch (action) {
            case "on":
            case "enable":
            case "true":
            case "1":
                mod.setEnabled(true);
                break;
            case "off":
            case "disable":
            case "false":
            case "0":
                mod.setEnabled(false);
                break;
            case "toggle":
                mod.toggle();
                break;
            default:
                send(sender, "\u00a7c" + (en ? "Invalid action: \u00a7f" : "Action invalide : \u00a7f")
                        + args[1] + "\u00a77. "
                        + (en ? "Expected: \u00a7eon|off|toggle" : "Attendu : \u00a7eon|off|toggle"));
                return;
        }

        PureFPSConfig.refreshProfileAfterManualEdit();
        PureFPSConfig.save();
        MashModules.saveNow();

        send(sender, "\u00a7f" + mod.getDisplayName() + " \u00a78(" + mod.getId() + ")\u00a77: "
                + formatStateBadge(mod.isEnabled(), en));
    }

    private void executeReset(ICommandSender sender) {
        List<MashModule> all = MashModules.getAll();
        for (int i = 0; i < all.size(); i++) {
            all.get(i).resetDefaults();
        }
        PureFPSConfig.resetToDefaults(true);
        PureFPSConfig.save();
        MashModules.syncFromPureConfig();
        MashModules.saveNow();
        reloadRenderersSafe();

        boolean en = PureFPSConfig.isEnglish();
        send(sender, "\u00a7a" + (en
                ? "Configuration and all \u00a7e" + all.size() + " \u00a7amodules reset to defaults (" + PureFPSProfile.BALANCED.getColoredName() + "\u00a7a)."
                : "Configuration et l'ensemble des \u00a7e" + all.size() + " \u00a7amodules r\u00e9initialis\u00e9s par d\u00e9faut (" + PureFPSProfile.BALANCED.getColoredName() + "\u00a7a)."));
    }

    private static MashModule findModuleById(String rawId) {
        MashModule exact = MashModules.getById(rawId);
        if (exact != null) {
            return exact;
        }
        String lower = rawId.toLowerCase(Locale.ROOT);
        MashModule lowerMatch = MashModules.getById(lower);
        if (lowerMatch != null) {
            return lowerMatch;
        }
        List<MashModule> all = MashModules.getAll();
        for (int i = 0; i < all.size(); i++) {
            MashModule mod = all.get(i);
            if (mod.getId().equalsIgnoreCase(rawId)) {
                return mod;
            }
        }
        return null;
    }

    private static String formatStateBadge(boolean enabled, boolean english) {
        if (enabled) {
            return english ? "\u00a7aENABLED" : "\u00a7aACTIV\u00c9";
        }
        return english ? "\u00a7cDISABLED" : "\u00a7cD\u00c9SACTIV\u00c9";
    }

    private static String joinStrings(List<String> items, String delimiter) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            if (i > 0) {
                sb.append(delimiter);
            }
            sb.append(items.get(i));
        }
        return sb.toString();
    }

    private static List<String> matchLastWord(String[] args, Collection<String> candidates) {
        if (candidates == null || candidates.isEmpty()) {
            return Collections.emptyList();
        }
        String[] arr = candidates.toArray(new String[candidates.size()]);
        return getListOfStringsMatchingLastWord(args, arr);
    }

    private static void send(ICommandSender sender, String body) {
        if (sender != null) {
            sender.addChatMessage(new ChatComponentText(CHAT_PREFIX + body));
        }
    }

    private static void sendRaw(ICommandSender sender, String message) {
        if (sender != null) {
            sender.addChatMessage(new ChatComponentText(message));
        }
    }

    private static Minecraft getMinecraftSafe() {
        try {
            return Minecraft.getMinecraft();
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static void reloadRenderersSafe() {
        Minecraft mc = getMinecraftSafe();
        if (mc != null && mc.renderGlobal != null) {
            mc.renderGlobal.loadRenderers();
        }
    }

    public static boolean isGuiOpenPending() {
        return GUI_OPEN_PENDING.get();
    }

    private static void openGuiNextTick(final boolean focusHudTab) {
        pendingFocusHudTab = focusHudTab;
        if (!GUI_OPEN_PENDING.compareAndSet(false, true)) {
            return;
        }
        try {
            if (MinecraftForge.EVENT_BUS != null) {
                MinecraftForge.EVENT_BUS.register(GUI_OPEN_LISTENER);
            } else {
                GUI_OPEN_PENDING.set(false);
            }
        } catch (Exception | LinkageError e) {
            GUI_OPEN_PENDING.set(false);
        }
    }

    private static void applyAndNotify(ICommandSender sender, PureFPSProfile profile) {
        PureFPSConfig.applyProfile(profile, true);
        PureFPSConfig.save();
        MashModules.syncFromPureConfig();
        MashModules.saveNow();
        send(sender, "\u00a77" + (PureFPSConfig.isEnglish() ? "Applied profile: " : "Profil appliqu\u00e9 : ")
                + profile.getColoredName() + " \u00a78(\u00a77" + profile.getDescription() + "\u00a78)");
    }

    @Override
    public List<String> addTabCompletionOptions(ICommandSender sender, String[] args, BlockPos pos) {
        if (args == null || args.length == 0) {
            return Collections.emptyList();
        }
        if (args.length == 1) {
            return matchLastWord(args, subcommands.keySet());
        }
        Subcommand subcommand = getSubcommand(args[0]);
        if (subcommand == null) {
            return Collections.emptyList();
        }
        String[] subArgs = Arrays.copyOfRange(args, 1, args.length);
        List<String> completions = subcommand.tabComplete(sender, subArgs);
        return completions != null ? completions : Collections.<String>emptyList();
    }
}
