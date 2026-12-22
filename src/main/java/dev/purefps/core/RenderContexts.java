package dev.purefps.core;

import net.minecraft.client.Minecraft;
import net.minecraft.entity.Entity;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;

import java.util.BitSet;

/**
 * Contextes légers zéro-allocation du pipeline de rendu :
 * 1. État thread client pour le rendu d'items/entités (skip glint distant + distance caméra partagée entre couches).
 * 2. Contexte ThreadLocal par worker de chunk pour BlockModelRenderer (Standard et Ambient Occlusion).
 */
public final class RenderContexts {

    // --- Contexte client-thread items / entités vivantes ---

    public static boolean skipGlintForCurrentItem = false;

    public static Entity currentLivingEntity = null;
    public static double currentLivingDistSq = -1.0D;
    public static boolean currentLivingIsSelf = false;

    // --- Contexte ThreadLocal BlockModelRenderer (Standard + AO) ---

    public static final int AO_RING_SIZE = 32;
    public static final int AO_RING_MASK = AO_RING_SIZE - 1;

    public static final class BlockModel {
        public final BitSet boundsFlags = new BitSet(3);
        public final BitSet aoBoundsFlags = new BitSet(3);
        public final BlockPos.MutableBlockPos offsetPos = new BlockPos.MutableBlockPos();
        public final BlockPos.MutableBlockPos aoOffsetPos = new BlockPos.MutableBlockPos();
        public final BlockPos.MutableBlockPos[] aoFaceRing = new BlockPos.MutableBlockPos[AO_RING_SIZE];

        BlockModel() {
            for (int i = 0; i < AO_RING_SIZE; i++) {
                this.aoFaceRing[i] = new BlockPos.MutableBlockPos();
            }
        }
    }

    private static final ThreadLocal<BlockModel> BLOCK_MODEL_LOCAL =
            ThreadLocal.withInitial(BlockModel::new);

    private RenderContexts() {
    }

    /**
     * Retourne -1.0D si l'entité est le joueur caméra lui-même (ne jamais culler ses propres couches),
     * sinon retourne la distance carrée au spectateur (O(1) depuis le cache doRender).
     */
    public static double getViewerDistSqForLayer(Entity entity) {
        if (entity == null) {
            return -1.0D;
        }
        if (entity == currentLivingEntity) {
            if (currentLivingIsSelf) {
                return -1.0D;
            }
            double cached = currentLivingDistSq;
            return Double.isNaN(cached) ? -1.0D : cached;
        }
        Minecraft mc = Minecraft.getMinecraft();
        Entity viewer = mc != null ? mc.getRenderViewEntity() : null;
        if (viewer == null || viewer == entity) {
            return -1.0D;
        }
        double distSq = viewer.getDistanceSqToEntity(entity);
        return Double.isNaN(distSq) ? -1.0D : distSq;
    }

    public static void clearLivingRefs() {
        currentLivingEntity = null;
        currentLivingDistSq = -1.0D;
        currentLivingIsSelf = false;
        skipGlintForCurrentItem = false;
    }

    public static BlockModel getBlockModel() {
        BlockModel ctx = BLOCK_MODEL_LOCAL.get();
        ctx.boundsFlags.clear();
        return ctx;
    }

    public static BitSet getBoundsFlags() {
        return getBlockModel().boundsFlags;
    }

    public static BlockPos offsetStandardPos(BlockPos base, EnumFacing facing) {
        return setOffset(BLOCK_MODEL_LOCAL.get().offsetPos, base, facing);
    }

    public static BitSet getAoBoundsFlags() {
        BlockModel ctx = BLOCK_MODEL_LOCAL.get();
        ctx.aoBoundsFlags.clear();
        return ctx.aoBoundsFlags;
    }

    public static BlockPos offsetAoPos(BlockPos base, EnumFacing facing) {
        return setOffset(BLOCK_MODEL_LOCAL.get().aoOffsetPos, base, facing);
    }

    private static BlockPos setOffset(BlockPos.MutableBlockPos mp, BlockPos base, EnumFacing facing) {
        if (base == null) {
            return null;
        }
        if (facing == null) {
            return mp.set(base.getX(), base.getY(), base.getZ());
        }
        return mp.set(
                base.getX() + facing.getFrontOffsetX(),
                base.getY() + facing.getFrontOffsetY(),
                base.getZ() + facing.getFrontOffsetZ()
        );
    }

    public static BlockPos.MutableBlockPos[] getAoFaceRing() {
        return BLOCK_MODEL_LOCAL.get().aoFaceRing;
    }

    public static void clearCurrentThread() {
        BLOCK_MODEL_LOCAL.remove();
    }
}
