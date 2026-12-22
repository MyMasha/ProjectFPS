package dev.purefps.core;

import net.minecraft.client.Minecraft;
import net.minecraft.client.settings.GameSettings;
import net.minecraft.util.BlockPos;
import net.minecraft.world.World;
import net.minecraft.world.biome.BiomeGenBase;
import net.minecraftforge.common.ForgeModContainer;

/**
 * Cache zéro-allocation de ForgeHooksClient.getSkyBlendColour(World, BlockPos).
 * Corrige le bug Forge 1.8.9 (ForgeHooksClient.java L250 : skyZ = center.getY() au lieu de center.getZ())
 * qui invalidait le cache à chaque frame lorsque Y != Z et allouait jusqu'à 4 761 BlockPos par frame.
 */
public final class SkyColorCache {

    private static final BlockPos.MutableBlockPos SCRATCH_POS = new BlockPos.MutableBlockPos();

    private static boolean initialized = false;
    private static World cachedWorld = null;
    private static int cachedX = 0;
    private static int cachedZ = 0;
    private static int cachedRenderDistance = -1;
    private static boolean cachedFancy = false;
    private static int cachedBlendDistance = -1;
    private static int cachedRgb = 0;

    private SkyColorCache() {
    }

    public static void invalidate() {
        initialized = false;
        cachedWorld = null;
        cachedRenderDistance = -1;
        cachedBlendDistance = -1;
    }

    public static int getSkyBlendColour(World world, BlockPos center) {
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
        int cz = center.getZ();

        if (initialized
                && cachedWorld == world
                && cachedX == cx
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
                int colour = biome.getSkyColorByTemp(biome.getFloatTemperature(pos));
                r += (colour & 0x00FF0000) >> 16;
                g += (colour & 0x0000FF00) >> 8;
                b += colour & 0x000000FF;
                divider++;
            }
        }

        int multiplier = ((r / divider & 255) << 16) | ((g / divider & 255) << 8) | (b / divider & 255);

        cachedWorld = world;
        cachedX = cx;
        cachedZ = cz;
        cachedRenderDistance = renderDistance;
        cachedFancy = fancy;
        cachedBlendDistance = distance;
        cachedRgb = multiplier;
        initialized = true;
        return multiplier;
    }
}
