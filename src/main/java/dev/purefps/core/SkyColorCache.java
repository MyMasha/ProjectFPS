package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.util.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.ForgeModContainer;

/**
 * Cache zéro-allocation de ForgeHooksClient.getSkyBlendColour(World, BlockPos).
 * Corrige le bug Forge 1.8.9 (ForgeHooksClient.java L250 : skyZ = center.getY() au lieu de center.getZ())
 * qui invalidait le cache à chaque frame lorsque Y != Z et allouait jusqu'à 4 761 BlockPos par frame,
 * tout en incluant la tranche d'altitude Y > 64 (température biome) et le basculement vis_sky_color.
 */
public final class SkyColorCache {

    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private static boolean initialized = false;
    private static World cachedWorld = null;
    private static int cachedX = 0;
    private static int cachedY = 64;
    private static int cachedZ = 0;
    private static int cachedRenderDistance = -1;
    private static boolean cachedFancy = false;
    private static int cachedBlendDistance = -1;
    private static boolean cachedSkyColorEnabled = false;
    private static int cachedSkyColorArgb = 0;
    private static int cachedRgb = 0;

    private SkyColorCache() {
    }

    public static void invalidate() {
        initialized = false;
        cachedWorld = null;
        cachedY = 64;
        cachedRenderDistance = -1;
        cachedBlendDistance = -1;
        cachedSkyColorEnabled = false;
        cachedSkyColorArgb = 0;
    }

    public static int getSkyBlendColour(World world, BlockPos center) {
        boolean customSky = PureFPSConfig.enabled && MashFlags.skyColorEnabled;
        int customRgb = MashFlags.skyColorArgb & 0x00FFFFFF;
        if (customSky) {
            if (!cachedSkyColorEnabled || cachedSkyColorArgb != customRgb) {
                cachedSkyColorEnabled = true;
                cachedSkyColorArgb = customRgb;
                cachedRgb = customRgb;
                initialized = false;
            }
            return customRgb;
        }
        if (cachedSkyColorEnabled) {
            cachedSkyColorEnabled = false;
            cachedSkyColorArgb = 0;
            initialized = false;
        }

        Minecraft mc = Minecraft.getMinecraft();
        GameSettings settings = mc != null ? mc.gameSettings : null;
        if (world == null || center == null || settings == null) {
            return cachedRgb;
        }

        boolean fancy = settings.fancyGraphics;
        int renderDistance = settings.renderDistanceChunks;
        int[] ranges = ForgeModContainer.blendRanges;
        int distance = 0;
        if (fancy && ranges != null && renderDistance >= 0 && renderDistance < ranges.length) {
            distance = ranges[renderDistance];
            if (distance < 0) {
                distance = 0;
            }
        }

        int cx = center.getX();
        int cy = center.getY();
        int effY = (cy <= 64 ? 64 : cy);
        int cz = center.getZ();

        if (initialized
                && cachedWorld == world
                && cachedX == cx
                && cachedY == effY
                && cachedZ == cz
                && cachedRenderDistance == renderDistance
                && cachedFancy == fancy
                && cachedBlendDistance == distance) {
            return cachedRgb;
        }

        int r = 0;
        int g = 0;
        int b = 0;
        int divider = 0;

        BlockPos.MutableBlockPos pos = SCRATCH_POS;
        for (int x = -distance; x <= distance; ++x) {
            int px = cx + x;
            for (int z = -distance; z <= distance; ++z) {
                pos.set(px, cy, cz + z);
                BiomeGenBase biome = world.getBiomeGenForCoords(pos);
                if (biome == null) {
                    continue;
                }
                int colour = biome.getSkyColorByTemp(biome.getFloatTemperature(pos));
                r += (colour & 0x00FF0000) >> 16;
                g += (colour & 0x0000FF00) >> 8;
                b += colour & 0x000000FF;
                divider++;
            }
        }

        int multiplier = divider > 0
                ? (((r / divider & 255) << 16) | ((g / divider & 255) << 8) | (b / divider & 255))
                : cachedRgb;

        cachedWorld = world;
        cachedX = cx;
        cachedY = effY;
        cachedZ = cz;
        cachedRenderDistance = renderDistance;
        cachedFancy = fancy;
        cachedBlendDistance = distance;
        cachedSkyColorEnabled = false;
        cachedRgb = multiplier;
        initialized = true;
        return multiplier;
    }
}
