package dev.purefps.core;

import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumWorldBlockLayer;

/**
 * Caches de lookup monde zéro-allocation partagés entre les Mixins de rendu et les workers de chunks :
 * 1. Tableaux d'enums constants (EnumFacing / EnumWorldBlockLayer) évitant les clones .values().
 * 2. Pool annulaire ThreadLocal de 32 MutableBlockPos évitant les allocations BlockPos.offset().
 * 3. Table LUT O(1) (4 096 octets en cache L1) pour isOpaqueCube() / isOpaqueFullCube() depuis char[4096].
 */
public final class WorldLookupCaches {

    public static final EnumFacing[] FACINGS = EnumFacing.VALUES;

    public static final EnumWorldBlockLayer[] BLOCK_LAYERS = new EnumWorldBlockLayer[]{
            EnumWorldBlockLayer.SOLID,
            EnumWorldBlockLayer.CUTOUT_MIPPED,
            EnumWorldBlockLayer.CUTOUT,
            EnumWorldBlockLayer.TRANSLUCENT
    };

    private static final int POS_POOL_SIZE = 32;
    private static final int POS_POOL_MASK = POS_POOL_SIZE - 1;

    private static final class PosRing {
        final BlockPos.MutableBlockPos[] slots = new BlockPos.MutableBlockPos[POS_POOL_SIZE];
        int cursor = 0;

        PosRing() {
            for (int i = 0; i < POS_POOL_SIZE; i++) {
                slots[i] = new BlockPos.MutableBlockPos();
            }
        }

        BlockPos nextOffset(BlockPos base, EnumFacing facing) {
            BlockPos.MutableBlockPos m = slots[cursor & POS_POOL_MASK];
            cursor++;
            return m.set(
                    base.getX() + facing.getFrontOffsetX(),
                    base.getY() + facing.getFrontOffsetY(),
                    base.getZ() + facing.getFrontOffsetZ()
            );
        }

        BlockPos nextSet(int x, int y, int z) {
            BlockPos.MutableBlockPos m = slots[cursor & POS_POOL_MASK];
            cursor++;
            return m.set(x, y, z);
        }
    }

    private static final ThreadLocal<PosRing> THREAD_POS_RING = ThreadLocal.withInitial(PosRing::new);

    private static final byte OPAQUE_UNKNOWN = 0;
    private static final byte OPAQUE_NO = 1;
    private static final byte OPAQUE_ONLY = 2;
    private static final byte OPAQUE_FULL_CUBE = 3;

    // Publication volatile d'un nouveau tableau à l'invalidation (resource pack / Fast-Fancy leaves)
    // afin que tous les threads workers voient immédiatement la LUT purgée sans course mémoire.
    private static volatile byte[] opaqueFlags = createEmptyOpaqueFlags();

    private static byte[] createEmptyOpaqueFlags() {
        byte[] flags = new byte[4096];
        // ID 0 = Blocks.air : toujours non-opaque
        flags[0] = OPAQUE_NO;
        return flags;
    }

    private WorldLookupCaches() {
    }

    public static BlockPos offset(BlockPos base, EnumFacing facing) {
        if (base == null || facing == null) {
            return base;
        }
        return THREAD_POS_RING.get().nextOffset(base, facing);
    }

    public static BlockPos acquirePos(int x, int y, int z) {
        return THREAD_POS_RING.get().nextSet(x, y, z);
    }

    public static boolean isOpaqueCube(char rawState) {
        if (rawState == 0) {
            return false;
        }
        int blockId = (rawState >>> 4) & 4095;
        byte[] table = opaqueFlags;
        byte f = table[blockId];
        if (f == OPAQUE_UNKNOWN) {
            f = populateOpaqueFlag(table, blockId, rawState);
        }
        return f >= OPAQUE_ONLY;
    }

    public static boolean isOpaqueFullCube(char rawState) {
        if (rawState == 0) {
            return false;
        }
        int blockId = (rawState >>> 4) & 4095;
        byte[] table = opaqueFlags;
        byte f = table[blockId];
        if (f == OPAQUE_UNKNOWN) {
            f = populateOpaqueFlag(table, blockId, rawState);
        }
        return f == OPAQUE_FULL_CUBE;
    }

    private static byte populateOpaqueFlag(byte[] table, int blockId, char rawState) {
        Block block = Block.getBlockById(blockId);
        if (block == null && Block.BLOCK_STATE_IDS != null) {
            IBlockState state = (IBlockState) Block.BLOCK_STATE_IDS.getByValue(rawState);
            block = (state != null) ? state.getBlock() : null;
        }
        if (block == null) {
            table[blockId] = OPAQUE_NO;
            return OPAQUE_NO;
        }
        byte f;
        if (!block.isOpaqueCube()) {
            f = OPAQUE_NO;
        } else if (block.isFullCube()) {
            f = OPAQUE_FULL_CUBE;
        } else {
            f = OPAQUE_ONLY;
        }
        table[blockId] = f;
        return f;
    }

    public static void clearOpaqueLut() {
        opaqueFlags = createEmptyOpaqueFlags();
    }
}
