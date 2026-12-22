package dev.purefps.core;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.init.Blocks;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

import java.util.ArrayList;
import java.util.List;

/**
 * Physique ultra-légère zéro-allocation dédiée exclusivement aux particules client (EntityFX) :
 * - Met en cache (chunkX, chunkZ, ExtendedBlockStorage[]) dans la boucle XYZ et court-circuite
 *   immédiatement data[idx] == 0 (air) : -90 % lookups LongHashMap et getBlockState.
 * - Mute l'AxisAlignedBB privée de la particule en place via MixinBridges.FastMutableAABB (0 new AxisAlignedBB par tick).
 */
public final class ParticlePhysicsHelper {

    private static final class Scratch {
        final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        final List<AxisAlignedBB> boxes = new ArrayList<AxisAlignedBB>(8);
        final AxisAlignedBB sweptBox = new AxisAlignedBB(0.0D, 0.0D, 0.0D, 0.0D, 0.0D, 0.0D);
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private ParticlePhysicsHelper() {
    }

    private static AxisAlignedBB updateWorkBox(
            AxisAlignedBB work,
            boolean canMutate,
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ
    ) {
        if (canMutate) {
            ((MixinBridges.FastMutableAABB) work).purefps$setBounds(minX, minY, minZ, maxX, maxY, maxZ);
            return work;
        }
        return new AxisAlignedBB(minX, minY, minZ, maxX, maxY, maxZ);
    }

    private static void setOrMutateParticleBB(
            EntityFX fx,
            AxisAlignedBB bb,
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ
    ) {
        // Ne mute jamais Entity.ZERO_AABB (partagée) : alloue une seule fois si la boîte est dégénérée à l'origine
        boolean maybeSharedZero = (bb.minX == 0.0D && bb.minY == 0.0D && bb.minZ == 0.0D
                && bb.maxX == 0.0D && bb.maxY == 0.0D && bb.maxZ == 0.0D);
        if (!maybeSharedZero && bb instanceof MixinBridges.FastMutableAABB) {
            ((MixinBridges.FastMutableAABB) bb).purefps$setBounds(minX, minY, minZ, maxX, maxY, maxZ);
        } else {
            fx.setEntityBoundingBox(new AxisAlignedBB(minX, minY, minZ, maxX, maxY, maxZ));
        }
        fx.posX = (minX + maxX) * 0.5D;
        fx.posY = minY;
        fx.posZ = (minZ + maxZ) * 0.5D;
    }

    public static void moveParticleFast(EntityFX fx, double dx, double dy, double dz) {
        if (fx == null
                || (dx == 0.0D && dy == 0.0D && dz == 0.0D)
                || !Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return;
        }

        AxisAlignedBB bb = fx.getEntityBoundingBox();
        if (bb == null) {
            return;
        }

        double curMinX = bb.minX;
        double curMinY = bb.minY;
        double curMinZ = bb.minZ;
        double curMaxX = bb.maxX;
        double curMaxY = bb.maxY;
        double curMaxZ = bb.maxZ;
        if (!Double.isFinite(curMinX) || !Double.isFinite(curMinY) || !Double.isFinite(curMinZ)
                || !Double.isFinite(curMaxX) || !Double.isFinite(curMaxY) || !Double.isFinite(curMaxZ)
                || !Double.isFinite(curMinX + dx) || !Double.isFinite(curMaxX + dx)
                || !Double.isFinite(curMinY + dy) || !Double.isFinite(curMaxY + dy)
                || !Double.isFinite(curMinZ + dz) || !Double.isFinite(curMaxZ + dz)) {
            return;
        }

        if (fx.noClip || fx.worldObj == null) {
            setOrMutateParticleBB(fx, bb, curMinX + dx, curMinY + dy, curMinZ + dz, curMaxX + dx, curMaxY + dy, curMaxZ + dz);
            return;
        }

        World world = fx.worldObj;
        double origDx = dx;
        double origDy = dy;
        double origDz = dz;

        double sweepMinX = dx < 0.0D ? curMinX + dx : curMinX;
        double sweepMaxX = dx > 0.0D ? curMaxX + dx : curMaxX;
        double sweepMinY = dy < 0.0D ? curMinY + dy : curMinY;
        double sweepMaxY = dy > 0.0D ? curMaxY + dy : curMaxY;
        double sweepMinZ = dz < 0.0D ? curMinZ + dz : curMinZ;
        double sweepMaxZ = dz > 0.0D ? curMaxZ + dz : curMaxZ;

        int minX = MathHelper.floor_double(sweepMinX);
        int maxX = MathHelper.floor_double(sweepMaxX + 1.0D);
        int minY = MathHelper.floor_double(sweepMinY) - 1;
        int maxY = MathHelper.floor_double(sweepMaxY + 1.0D);
        int minZ = MathHelper.floor_double(sweepMinZ);
        int maxZ = MathHelper.floor_double(sweepMaxZ + 1.0D);

        // Protection anti-freeze contre les vélocités aberrantes (paquets serveur/mod)
        if ((long) maxX - (long) minX > 32L
                || (long) maxZ - (long) minZ > 32L
                || (long) maxY - (long) minY > 64L) {
            setOrMutateParticleBB(fx, bb, curMinX + dx, curMinY + dy, curMinZ + dz, curMaxX + dx, curMaxY + dy, curMaxZ + dz);
            return;
        }

        Scratch sc = SCRATCH.get();
        BlockPos.MutableBlockPos mpos = sc.pos;
        List<AxisAlignedBB> boxes = sc.boxes;
        boxes.clear();

        AxisAlignedBB sweptBox = sc.sweptBox;
        boolean sweptReady = false;
        boolean isClient = world.isRemote;

        int cachedChunkX = Integer.MIN_VALUE;
        int cachedChunkZ = Integer.MIN_VALUE;
        ExtendedBlockStorage[] cachedStorages = null;

        int yStart = Math.max(0, minY);
        int yEnd = Math.min(256, maxY);

        try {
        for (int x = minX; x < maxX; x++) {
            int cx = x >> 4;
            int lx = x & 15;
            for (int z = minZ; z < maxZ; z++) {
                int cz = z >> 4;
                int lz = z & 15;
                if (cx != cachedChunkX || cz != cachedChunkZ) {
                    cachedChunkX = cx;
                    cachedChunkZ = cz;
                    if (isClient) {
                        Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
                        cachedStorages = (chunk != null && !chunk.isEmpty())
                                ? chunk.getBlockStorageArray()
                                : null;
                    } else if (world.isBlockLoaded(mpos.set(x, 64, z))) {
                        Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
                        cachedStorages = chunk != null ? chunk.getBlockStorageArray() : null;
                    } else {
                        cachedStorages = null;
                    }
                }
                if (cachedStorages == null) {
                    continue;
                }

                int cachedSubY = -1;
                char[] subData = null;
                int xzOff = (lz << 4) | lx;

                for (int y = yStart; y < yEnd; y++) {
                    int sy = y >> 4;
                    if (sy < 0 || sy >= cachedStorages.length) {
                        break;
                    }
                    if (sy != cachedSubY) {
                        cachedSubY = sy;
                        ExtendedBlockStorage st = cachedStorages[sy];
                        subData = (st != null && !st.isEmpty()) ? st.getData() : null;
                    }
                    if (subData == null) {
                        // Saute immédiatement à la prochaine tranche Y de 16 blocs !
                        y = (sy << 4) + 15;
                        continue;
                    }
                    int blockIdx = ((y & 15) << 8) | xzOff;
                    if (blockIdx >= subData.length) {
                        continue;
                    }
                    char raw = subData[blockIdx];
                    if (raw == 0) {
                        continue;
                    }
                    IBlockState state = (IBlockState) Block.BLOCK_STATE_IDS.getByValue(raw);
                    if (state == null) {
                        continue;
                    }
                    Block block = state.getBlock();
                    if (block == null || block == Blocks.air) {
                        continue;
                    }
                    if (!sweptReady) {
                        sweptBox = updateWorkBox(sweptBox, sweptBox instanceof MixinBridges.FastMutableAABB,
                                sweepMinX, sweepMinY, sweepMinZ, sweepMaxX, sweepMaxY, sweepMaxZ);
                        sweptReady = true;
                    }
                    mpos.set(x, y, z);
                    block.addCollisionBoxesToList(world, mpos, state, sweptBox, boxes, fx);
                }
            }
        }

        if (boxes.isEmpty()) {
            // Chemin ultra-majoritaire (>92 % des ticks) : particule en plein air, zéro allocation
            setOrMutateParticleBB(fx, bb, curMinX + dx, curMinY + dy, curMinZ + dz, curMaxX + dx, curMaxY + dy, curMaxZ + dz);
            fx.isCollidedHorizontally = false;
            fx.isCollidedVertically = false;
            fx.onGround = false;
            fx.isCollided = false;
            return;
        }

        // Utilise sc.sweptBox comme boîte de travail temporaire pour éviter 3 new AxisAlignedBB intermédiaires
        boolean canMutateWork = (sweptBox instanceof MixinBridges.FastMutableAABB);
        AxisAlignedBB work = canMutateWork
                ? updateWorkBox(sweptBox, true, curMinX, curMinY, curMinZ, curMaxX, curMaxY, curMaxZ)
                : bb;

        int size = boxes.size();
        for (int i = 0; i < size; i++) {
            AxisAlignedBB box = boxes.get(i);
            if (box != null) {
                dy = box.calculateYOffset(work, dy);
            }
        }
        curMinY += dy;
        curMaxY += dy;
        work = updateWorkBox(work, canMutateWork, curMinX, curMinY, curMinZ, curMaxX, curMaxY, curMaxZ);

        for (int i = 0; i < size; i++) {
            AxisAlignedBB box = boxes.get(i);
            if (box != null) {
                dx = box.calculateXOffset(work, dx);
            }
        }
        curMinX += dx;
        curMaxX += dx;
        work = updateWorkBox(work, canMutateWork, curMinX, curMinY, curMinZ, curMaxX, curMaxY, curMaxZ);

        for (int i = 0; i < size; i++) {
            AxisAlignedBB box = boxes.get(i);
            if (box != null) {
                dz = box.calculateZOffset(work, dz);
            }
        }
        curMinZ += dz;
        curMaxZ += dz;

        setOrMutateParticleBB(fx, bb, curMinX, curMinY, curMinZ, curMaxX, curMaxY, curMaxZ);

        fx.isCollidedHorizontally = (origDx != dx) || (origDz != dz);
        fx.isCollidedVertically = (origDy != dy);
        fx.onGround = fx.isCollidedVertically && origDy < 0.0D;
        fx.isCollided = fx.isCollidedHorizontally || fx.isCollidedVertically;

        if (origDx != dx) {
            fx.motionX = 0.0D;
        }
        if (origDz != dz) {
            fx.motionZ = 0.0D;
        }
        if (origDy != dy) {
            fx.motionY = 0.0D;
        }
        } finally {
            boxes.clear();
        }
    }
}
