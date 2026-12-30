package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.SmartChunkUpdateScheduler;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * 1. Early-out O(1) et mise à jour incrémentale de tranche (~528 slots au lieu de 17 424) dans
 *    ViewFrustum.updateChunkPositions lors des déplacements en vol ou franchissements de bordure.
 * 2. Élimine les allocations inutiles de BlockPos et expose un lookup direct O(1) via FastViewFrustumAccess.
 */
@Mixin(ViewFrustum.class)
public abstract class MixinViewFrustum implements MixinBridges.FastViewFrustumAccess {

    @Shadow
    @Final
    protected World world;

    @Shadow
    protected int countChunksY;

    @Shadow
    protected int countChunksX;

    @Shadow
    protected int countChunksZ;

    @Shadow
    public RenderChunk[] renderChunks;

    @Shadow
    private int func_178157_a(int baseCoord, int spanBlocks, int chunkIndex) {
        return 0;
    }

    @Unique
    private boolean purefps$posCacheValid = false;

    @Unique
    private int purefps$lastCellX = 0;

    @Unique
    private int purefps$lastCellZ = 0;

    @Unique
    private int purefps$lastCxCount = 0;

    @Unique
    private int purefps$lastCyCount = 0;

    @Unique
    private int purefps$lastCzCount = 0;

    @Unique
    private RenderChunk[] purefps$lastChunksRef = null;

    @Override
    public RenderChunk purefps$getRenderChunk(int blockX, int blockY, int blockZ) {
        int cxCount = this.countChunksX;
        int cyCount = this.countChunksY;
        int czCount = this.countChunksZ;
        RenderChunk[] chunks = this.renderChunks;
        if (chunks == null || cxCount <= 0 || cyCount <= 0 || czCount <= 0) {
            return null;
        }
        int cy = blockY >> 4;
        if (cy < 0 || cy >= cyCount) {
            return null;
        }
        int cx = (blockX >> 4) % cxCount;
        if (cx < 0) {
            cx += cxCount;
        }
        int cz = (blockZ >> 4) % czCount;
        if (cz < 0) {
            cz += czCount;
        }
        int idx = (cz * cyCount + cy) * cxCount + cx;
        return (idx >= 0 && idx < chunks.length) ? chunks[idx] : null;
    }

    @Unique
    private static int purefps$floorMod(int value, int modulus) {
        int m = value % modulus;
        return m < 0 ? m + modulus : m;
    }

    @Unique
    private boolean purefps$updateColumn(
            RenderChunk[] chunks,
            int lx,
            int lz,
            int cxCount,
            int cyCount,
            int worldX,
            int worldZ,
            boolean checkSamePos
    ) {
        int zBaseIdx = lz * cyCount;
        boolean colShifted = false;
        for (int ly = 0; ly < cyCount; ++ly) {
            int idx = (zBaseIdx + ly) * cxCount + lx;
            if (idx < 0 || idx >= chunks.length) {
                continue;
            }
            RenderChunk rc = chunks[idx];
            if (rc == null) {
                continue;
            }
            int worldY = ly << 4;
            BlockPos cur = rc.getPosition();
            if (checkSamePos && cur != null
                    && cur.getX() == worldX && cur.getY() == worldY && cur.getZ() == worldZ) {
                continue;
            }
            BlockPos next = new BlockPos(worldX, worldY, worldZ);
            if (!next.equals(cur)) {
                rc.setPosition(next);
                colShifted = true;
            }
        }
        return colShifted;
    }

    @Unique
    private boolean purefps$isLoadedNonEmptyColumn(int worldX, int worldZ) {
        World w = this.world;
        if (w == null) {
            return true;
        }
        Chunk c = w.getChunkFromChunkCoords(worldX >> 4, worldZ >> 4);
        return c != null && !c.isEmpty();
    }

    /**
     * @author PureClient
     * @reason Early-out O(1) lorsque la cellule de wrap 16 blocs n'a pas changé + mise à jour incrémentale
     *         des seules tranches enveloppées (~528 slots au lieu de 17 424)
     */
    @Overwrite
    public void updateChunkPositions(double viewEntityX, double viewEntityZ) {
        int baseX = MathHelper.floor_double(viewEntityX) - 8;
        int baseZ = MathHelper.floor_double(viewEntityZ) - 8;
        int cxCount = this.countChunksX;
        int cyCount = this.countChunksY;
        int czCount = this.countChunksZ;
        RenderChunk[] chunks = this.renderChunks;
        if (chunks == null || cxCount <= 0 || cyCount <= 0 || czCount <= 0) {
            this.purefps$posCacheValid = false;
            return;
        }

        int spanX = cxCount * 16;
        int spanZ = czCount * 16;
        // Cellule exacte de wrap de func_178157_a(base, span, idx) :
        // q = floorDiv(idx * 16 - (base - span/2), span) est strictement invariant tant que (base - span/2 - 1) >> 4 est constant.
        int cellX = (baseX - (spanX / 2) - 1) >> 4;
        int cellZ = (baseZ - (spanZ / 2) - 1) >> 4;

        boolean optEnabled = PureFPSConfig.enabled;
        boolean canIncremental = optEnabled
                && this.purefps$posCacheValid
                && this.purefps$lastChunksRef == chunks
                && this.purefps$lastCxCount == cxCount
                && this.purefps$lastCyCount == cyCount
                && this.purefps$lastCzCount == czCount;

        if (canIncremental) {
            long deltaXLong = (long) cellX - (long) this.purefps$lastCellX;
            long deltaZLong = (long) cellZ - (long) this.purefps$lastCellZ;
            if (deltaXLong == 0L && deltaZLong == 0L) {
                return;
            }
            long absDx = Math.abs(deltaXLong);
            long absDz = Math.abs(deltaZLong);
            if (absDx < (long) cxCount && absDz < (long) czCount) {
                int deltaX = (int) deltaXLong;
                int deltaZ = (int) deltaZLong;
                int prevCellX = this.purefps$lastCellX;
                int prevCellZ = this.purefps$lastCellZ;
                boolean shiftedLoaded = false;

                // Tranches X enveloppées : uniquement deltaX tranches (528 slots pour ±1 chunk)
                if (deltaX > 0) {
                    for (int step = 1; step <= deltaX; ++step) {
                        int lx = purefps$floorMod(prevCellX + step, cxCount);
                        int worldX = this.func_178157_a(baseX, spanX, lx);
                        for (int lz = 0; lz < czCount; ++lz) {
                            int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                            if (this.purefps$updateColumn(chunks, lx, lz, cxCount, cyCount, worldX, worldZ, true)
                                    && !shiftedLoaded
                                    && this.purefps$isLoadedNonEmptyColumn(worldX, worldZ)) {
                                shiftedLoaded = true;
                            }
                        }
                    }
                } else if (deltaX < 0) {
                    int steps = -deltaX;
                    for (int step = 0; step < steps; ++step) {
                        int lx = purefps$floorMod(prevCellX - step, cxCount);
                        int worldX = this.func_178157_a(baseX, spanX, lx);
                        for (int lz = 0; lz < czCount; ++lz) {
                            int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                            if (this.purefps$updateColumn(chunks, lx, lz, cxCount, cyCount, worldX, worldZ, true)
                                    && !shiftedLoaded
                                    && this.purefps$isLoadedNonEmptyColumn(worldX, worldZ)) {
                                shiftedLoaded = true;
                            }
                        }
                    }
                }

                // Tranches Z enveloppées : uniquement deltaZ tranches (528 slots pour ±1 chunk)
                if (deltaZ > 0) {
                    for (int step = 1; step <= deltaZ; ++step) {
                        int lz = purefps$floorMod(prevCellZ + step, czCount);
                        int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                        for (int lx = 0; lx < cxCount; ++lx) {
                            int worldX = this.func_178157_a(baseX, spanX, lx);
                            if (this.purefps$updateColumn(chunks, lx, lz, cxCount, cyCount, worldX, worldZ, true)
                                    && !shiftedLoaded
                                    && this.purefps$isLoadedNonEmptyColumn(worldX, worldZ)) {
                                shiftedLoaded = true;
                            }
                        }
                    }
                } else if (deltaZ < 0) {
                    int steps = -deltaZ;
                    for (int step = 0; step < steps; ++step) {
                        int lz = purefps$floorMod(prevCellZ - step, czCount);
                        int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                        for (int lx = 0; lx < cxCount; ++lx) {
                            int worldX = this.func_178157_a(baseX, spanX, lx);
                            if (this.purefps$updateColumn(chunks, lx, lz, cxCount, cyCount, worldX, worldZ, true)
                                    && !shiftedLoaded
                                    && this.purefps$isLoadedNonEmptyColumn(worldX, worldZ)) {
                                shiftedLoaded = true;
                            }
                        }
                    }
                }

                this.purefps$lastCellX = cellX;
                this.purefps$lastCellZ = cellZ;
                if (shiftedLoaded) {
                    SmartChunkUpdateScheduler.onViewFrustumShifted();
                }
                return;
            }
        }

        // Balayage complet (initialisation, téléportation >= renderDistance ou PureFPS désactivé)
        boolean shifted = false;
        boolean shiftedLoaded = false;
        for (int lx = 0; lx < cxCount; ++lx) {
            int worldX = this.func_178157_a(baseX, spanX, lx);
            for (int lz = 0; lz < czCount; ++lz) {
                int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                if (this.purefps$updateColumn(chunks, lx, lz, cxCount, cyCount, worldX, worldZ, optEnabled)) {
                    shifted = true;
                    if (!shiftedLoaded && this.purefps$isLoadedNonEmptyColumn(worldX, worldZ)) {
                        shiftedLoaded = true;
                    }
                }
            }
        }

        if (optEnabled) {
            this.purefps$posCacheValid = true;
            this.purefps$lastCellX = cellX;
            this.purefps$lastCellZ = cellZ;
            this.purefps$lastCxCount = cxCount;
            this.purefps$lastCyCount = cyCount;
            this.purefps$lastCzCount = czCount;
            this.purefps$lastChunksRef = chunks;
        } else {
            this.purefps$posCacheValid = false;
        }

        if (shifted && (!optEnabled || shiftedLoaded)) {
            SmartChunkUpdateScheduler.onViewFrustumShifted();
        }
    }
}
