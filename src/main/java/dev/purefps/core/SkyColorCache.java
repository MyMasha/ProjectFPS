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
 * Cache zéro-allocation de ForgeHooksClient.getSkyBlendColour(World, BlockPos) tolérant au mouvement :
 * - Corrige le bug Forge 1.8.9 (ForgeHooksClient.java L250 : skyZ = center.getY() au lieu de center.getZ()).
 * - Quantifie la tranche d'altitude Y > 64 par pas de 4 blocs (variation température < 0.5 unité RGB).
 * - En Fast (distance == 0) : quantifie sur une cellule 4x4 blocs.
 * - En Fancy (distance >= 2) :
 *   1. Si la boîte de blend est uniforme (même biome et couleur constante), court-circuite 100 % des
 *      lookups sur un pas de 4–8 blocs puis revalide par sonde 9 points au lieu de 1 089–4 761 lectures.
 *   2. En traversée de frontière multi-biomes, maintient une somme coulissante 2D exacte
 *      (2*(2d+1) lectures au lieu de (2d+1)^2, 16x–34x plus rapide et sans dérive).
 */
public final class SkyColorCache {

    private static final int MAX_SLIDES_BEFORE_RESYNC = 64;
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

    // Fast-path zone uniforme (même biome + même teinte de ciel sur toute la fenêtre)
    private static boolean cachedUniform = false;
    private static BiomeGenBase cachedUniformBiome = null;

    // Somme coulissante 2D exacte pour les transitions multi-biomes en vol
    private static boolean slidingValid = false;
    private static int cachedSumR = 0;
    private static int cachedSumG = 0;
    private static int cachedSumB = 0;
    private static int cachedDivider = 0;
    private static int slideCount = 0;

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
        cachedUniform = false;
        cachedUniformBiome = null;
        slidingValid = false;
        cachedSumR = 0;
        cachedSumG = 0;
        cachedSumB = 0;
        cachedDivider = 0;
        slideCount = 0;
    }

    private static boolean probeUniformBox(World world, int cx, int effY, int cz, int d) {
        BiomeGenBase expected = cachedUniformBiome;
        if (expected == null) {
            return false;
        }
        BlockPos.MutableBlockPos pos = SCRATCH_POS;
        int sumR = 0;
        int sumG = 0;
        int sumB = 0;
        int refR = -1;
        int refG = -1;
        int refB = -1;
        for (int ox = -1; ox <= 1; ox++) {
            int px = cx + ox * d;
            for (int oz = -1; oz <= 1; oz++) {
                pos.set(px, effY, cz + oz * d);
                BiomeGenBase b = world.getBiomeGenForCoords(pos);
                if (b != expected) {
                    return false;
                }
                int colour = b.getSkyColorByTemp(b.getFloatTemperature(pos));
                int cr = (colour & 0x00FF0000) >> 16;
                int cg = (colour & 0x0000FF00) >> 8;
                int cb = colour & 0x000000FF;
                if (refR < 0) {
                    refR = cr;
                    refG = cg;
                    refB = cb;
                } else if (Math.abs(cr - refR) > 1 || Math.abs(cg - refG) > 1 || Math.abs(cb - refB) > 1) {
                    return false;
                }
                sumR += cr;
                sumG += cg;
                sumB += cb;
            }
        }
        int avgR = (sumR / 9) & 255;
        int avgG = (sumG / 9) & 255;
        int avgB = (sumB / 9) & 255;
        cachedRgb = (avgR << 16) | (avgG << 8) | avgB;
        return true;
    }

    private static boolean trySlideWindow(World world, int effY, int d, int dx, int dz) {
        int divider = cachedDivider;
        if (divider <= 0) {
            return false;
        }
        int curX = cachedX;
        int curZ = cachedZ;
        int sumR = cachedSumR;
        int sumG = cachedSumG;
        int sumB = cachedSumB;
        BlockPos.MutableBlockPos pos = SCRATCH_POS;

        if (dx != 0) {
            int oldX = curX - dx * d;
            int newX = curX + dx * (d + 1);
            for (int z = curZ - d; z <= curZ + d; ++z) {
                pos.set(oldX, effY, z);
                BiomeGenBase oldBiome = world.getBiomeGenForCoords(pos);
                if (oldBiome == null) {
                    return false;
                }
                int oldCol = oldBiome.getSkyColorByTemp(oldBiome.getFloatTemperature(pos));
                sumR -= (oldCol & 0x00FF0000) >> 16;
                sumG -= (oldCol & 0x0000FF00) >> 8;
                sumB -= oldCol & 0x000000FF;

                pos.set(newX, effY, z);
                BiomeGenBase newBiome = world.getBiomeGenForCoords(pos);
                if (newBiome == null) {
                    return false;
                }
                int newCol = newBiome.getSkyColorByTemp(newBiome.getFloatTemperature(pos));
                sumR += (newCol & 0x00FF0000) >> 16;
                sumG += (newCol & 0x0000FF00) >> 8;
                sumB += newCol & 0x000000FF;
            }
            curX += dx;
        }

        if (dz != 0) {
            int oldZ = curZ - dz * d;
            int newZ = curZ + dz * (d + 1);
            for (int x = curX - d; x <= curX + d; ++x) {
                pos.set(x, effY, oldZ);
                BiomeGenBase oldBiome = world.getBiomeGenForCoords(pos);
                if (oldBiome == null) {
                    return false;
                }
                int oldCol = oldBiome.getSkyColorByTemp(oldBiome.getFloatTemperature(pos));
                sumR -= (oldCol & 0x00FF0000) >> 16;
                sumG -= (oldCol & 0x0000FF00) >> 8;
                sumB -= oldCol & 0x000000FF;

                pos.set(x, effY, newZ);
                BiomeGenBase newBiome = world.getBiomeGenForCoords(pos);
                if (newBiome == null) {
                    return false;
                }
                int newCol = newBiome.getSkyColorByTemp(newBiome.getFloatTemperature(pos));
                sumR += (newCol & 0x00FF0000) >> 16;
                sumG += (newCol & 0x0000FF00) >> 8;
                sumB += newCol & 0x000000FF;
            }
            curZ += dz;
        }

        int maxSum = divider * 255;
        if (sumR < 0 || sumG < 0 || sumB < 0 || sumR > maxSum || sumG > maxSum || sumB > maxSum) {
            return false;
        }

        cachedX = curX;
        cachedZ = curZ;
        cachedSumR = sumR;
        cachedSumG = sumG;
        cachedSumB = sumB;
        slideCount++;
        cachedRgb = (((sumR / divider) & 255) << 16)
                | (((sumG / divider) & 255) << 8)
                | ((sumB / divider) & 255);
        return true;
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
        int effY = (cy <= 64 ? 64 : (cy & ~3));
        int cz = center.getZ();

        boolean envMatches = initialized
                && cachedWorld == world
                && cachedRenderDistance == renderDistance
                && cachedFancy == fancy
                && cachedBlendDistance == distance;

        if (distance == 0) {
            int qx = cx & ~3;
            int qz = cz & ~3;
            if (envMatches && cachedX == qx && cachedY == effY && cachedZ == qz) {
                return cachedRgb;
            }
            BlockPos.MutableBlockPos pos = SCRATCH_POS;
            pos.set(cx, effY, cz);
            BiomeGenBase biome = world.getBiomeGenForCoords(pos);
            int rgb = cachedRgb;
            if (biome != null) {
                rgb = biome.getSkyColorByTemp(biome.getFloatTemperature(pos)) & 0x00FFFFFF;
            }
            cachedWorld = world;
            cachedX = qx;
            cachedY = effY;
            cachedZ = qz;
            cachedRenderDistance = renderDistance;
            cachedFancy = fancy;
            cachedBlendDistance = 0;
            cachedSkyColorEnabled = false;
            cachedUniform = false;
            cachedUniformBiome = null;
            slidingValid = false;
            slideCount = 0;
            cachedRgb = rgb;
            initialized = true;
            return rgb;
        }

        if (envMatches) {
            int dx = cx - cachedX;
            int dz = cz - cachedZ;
            if (dx == 0 && dz == 0 && cachedY == effY) {
                return cachedRgb;
            }

            if (distance >= 2) {
                int uniformStep = Math.min(8, Math.max(4, distance >> 1));
                if (cachedUniform && cachedUniformBiome != null) {
                    if (cachedY == effY
                            && dx > -uniformStep && dx < uniformStep
                            && dz > -uniformStep && dz < uniformStep) {
                        return cachedRgb;
                    }
                    int probeLimit = uniformStep << 1;
                    if (dx >= -probeLimit && dx <= probeLimit
                            && dz >= -probeLimit && dz <= probeLimit
                            && probeUniformBox(world, cx, effY, cz, distance)) {
                        cachedX = cx;
                        cachedY = effY;
                        cachedZ = cz;
                        slidingValid = false;
                        slideCount = 0;
                        return cachedRgb;
                    }
                }

                if (cachedY == effY
                        && slidingValid
                        && slideCount < MAX_SLIDES_BEFORE_RESYNC
                        && dx >= -1 && dx <= 1
                        && dz >= -1 && dz <= 1
                        && trySlideWindow(world, effY, distance, dx, dz)) {
                    return cachedRgb;
                }
            }
        }

        int r = 0;
        int g = 0;
        int b = 0;
        int divider = 0;
        boolean uniform = (distance >= 2);
        BiomeGenBase firstBiome = null;
        int firstR = 0;
        int firstG = 0;
        int firstB = 0;

        BlockPos.MutableBlockPos pos = SCRATCH_POS;
        for (int x = -distance; x <= distance; ++x) {
            int px = cx + x;
            for (int z = -distance; z <= distance; ++z) {
                pos.set(px, effY, cz + z);
                BiomeGenBase biome = world.getBiomeGenForCoords(pos);
                if (biome == null) {
                    uniform = false;
                    continue;
                }
                int colour = biome.getSkyColorByTemp(biome.getFloatTemperature(pos));
                int cr = (colour & 0x00FF0000) >> 16;
                int cg = (colour & 0x0000FF00) >> 8;
                int cb = colour & 0x000000FF;
                if (uniform) {
                    if (firstBiome == null) {
                        firstBiome = biome;
                        firstR = cr;
                        firstG = cg;
                        firstB = cb;
                    } else if (biome != firstBiome
                            || Math.abs(cr - firstR) > 1
                            || Math.abs(cg - firstG) > 1
                            || Math.abs(cb - firstB) > 1) {
                        uniform = false;
                    }
                }
                r += cr;
                g += cg;
                b += cb;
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

        int expectedCells = (2 * distance + 1) * (2 * distance + 1);
        cachedUniform = uniform && firstBiome != null && divider == expectedCells;
        cachedUniformBiome = cachedUniform ? firstBiome : null;

        slidingValid = (distance >= 2) && (divider == expectedCells);
        cachedSumR = r;
        cachedSumG = g;
        cachedSumB = b;
        cachedDivider = divider;
        slideCount = 0;
        initialized = true;
        return multiplier;
    }
}
