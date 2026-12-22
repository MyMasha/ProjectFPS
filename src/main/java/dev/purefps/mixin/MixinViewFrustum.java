package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.SmartChunkUpdateScheduler;
import net.minecraft.client.renderer.ViewFrustum;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Élimine les 10 000 à 17 424 allocations de `new BlockPos(m, q, o)` effectuées par Vanilla
 * dans ViewFrustum.updateChunkPositions à CHAQUE franchissement d'une bordure de chunk de 16 blocs,
 * et expose un lookup direct O(1) zéro-allocation via {@link MixinBridges.FastViewFrustumAccess}.
 */
@Mixin(ViewFrustum.class)
public abstract class MixinViewFrustum implements MixinBridges.FastViewFrustumAccess {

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

    /**
     * @author PureClient
     * @reason Supprime ~97 % des allocations BlockPos lors des déplacements entre chunks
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
            return;
        }
        int spanX = cxCount * 16;
        int spanZ = czCount * 16;
        boolean shifted = false;

        for (int lx = 0; lx < cxCount; ++lx) {
            int worldX = this.func_178157_a(baseX, spanX, lx);
            for (int lz = 0; lz < czCount; ++lz) {
                int worldZ = this.func_178157_a(baseZ, spanZ, lz);
                int zBaseIdx = lz * cyCount;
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
                    if (PureFPSConfig.enabled && cur != null
                            && cur.getX() == worldX && cur.getY() == worldY && cur.getZ() == worldZ) {
                        continue;
                    }
                    BlockPos next = new BlockPos(worldX, worldY, worldZ);
                    if (!next.equals(cur)) {
                        rc.setPosition(next);
                        shifted = true;
                    }
                }
            }
        }
        if (shifted) {
            SmartChunkUpdateScheduler.onViewFrustumShifted();
        }
    }
}
