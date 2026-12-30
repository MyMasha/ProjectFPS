package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.gui.GuiMashClientMenu;
import dev.purefps.module.MashHudRenderer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiChat;
import net.minecraft.client.gui.GuiScreen;

/**
 * Gestionnaire de déchargement automatique des ressources inutiles dans les menus (MashClient 4.3) :
 * - Détecte quand un menu bloquant (Menu RSHIFT MashClient, Boutique BedWars, Coffre, Inventaire, Pause, Options)
 *   recouvre le monde afin de décharger immédiatement les chunks lointains, particules, pluies, entités distantes,
 *   TileEntities distantes et recompilations statiques.
 * - Libère instantanément les tampons FBO du menu principal en entrant dans un monde, et purge tous les caches
 *   dynamiques à chaque changement de serveur/lobby ou retour au menu principal.
 */
public final class MenuUnloadManager {

    public interface TablistCacheTarget {
        void purefps$invalidateTabCache();
    }

    /** Contexte client-thread dédié au filtrage du glint en boutique/coffre (dissocié de limitDistantGlint). */
    public static boolean skipShopGlintForCurrentSlot = false;

    private MenuUnloadManager() {
    }

    public static boolean isWorldDimmedByMenu(Minecraft mc) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.menuWorldUnload || mc == null || mc.theWorld == null) {
            return false;
        }
        GuiScreen screen = mc.currentScreen;
        if (screen == null || screen instanceof GuiChat) {
            return false;
        }
        if (screen instanceof GuiMashClientMenu) {
            return !((GuiMashClientMenu) screen).isCanvasPeekActive();
        }
        return true;
    }

    public static boolean isWorldDimmedByMenu() {
        return isWorldDimmedByMenu(Minecraft.getMinecraft());
    }

    public static void onWorldChangeOrUnload() {
        skipShopGlintForCurrentSlot = false;
        BlackHoleEmergenceRenderer.releaseMenuResources();
        FastSkullCache.clear();
        FastItemFrameRenderer.clearMapCache();
        FastScoreboardRenderer.clearCache();
        HudCache.cleanup();
        FastBiomeColors.onChunkRebuildStart();
        FastCameraMatrices.invalidate();
        EntityModelBatcher.abortBatch();
        EntityShadowBatcher.reset();
        TileEntityBatcher.cleanup();
        ClientLightQueue.clear();
        SkyColorCache.invalidate();
        FastNametagRenderer.clearBatch();
        TntTimerRenderer.clearBatch();
        MashHudRenderer.clearWorldRefs();
        ChunkRegionManager.clearAll();
        SmartChunkUpdateScheduler.clear();
        IslandCoreCuller.clearCurrentThread();
        OcclusionCuller.setActiveCamera(null);
        RenderContexts.clearLivingRefs();
        RealPingEstimator.reset();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.ingameGUI != null && mc.ingameGUI.getTabList() instanceof TablistCacheTarget) {
            ((TablistCacheTarget) mc.ingameGUI.getTabList()).purefps$invalidateTabCache();
        }
        PureFPSConfig.unloadedIslandCoresTotal = 0;
        PureFPSConfig.throttledStaticUpdatesTotal = 0;
    }
}
