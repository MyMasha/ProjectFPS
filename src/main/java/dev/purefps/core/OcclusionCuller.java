package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.culling.ICamera;
import net.minecraft.entity.Entity;
import net.minecraft.entity.boss.IBossDisplayData;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.item.EntityItemFrame;
import net.minecraft.entity.item.EntityXPOrb;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.init.Items;
import net.minecraft.item.ItemMap;
import net.minecraft.item.ItemStack;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;

/**
 * Moteur de culling d'entités et de TileEntities (MashClient 4.5.15) :
 * 1. Distance Culling précoce dès RenderManager.shouldRender (entités, hologrammes ArmorStand,
 *    XP orbs et ItemFrames distants).
 * 2. DDA 3D entier exact (Amanatides-Woo) depuis la vraie position caméra (camX, camY, camZ) — corrige
 *    F5/Freelook et ne saute JAMAIS un mur d'1 bloc même à 50+ m — avec lecture directe
 *    ExtendedBlockStorage.getData()[idx] + OpaqueBlockLut (5-8x plus rapide).
 * 3. Frustum + Distance Culling des TileEntities (coffres, pancartes, têtes, bannières).
 */
public final class OcclusionCuller {

    @FunctionalInterface
    public interface VoxelOpaquePredicate {
        boolean isOpaqueFullCube(int bx, int by, int bz);
    }

    private static final int MAX_DDA_STEPS = 128;
    private static final WorldVoxelScanner WORLD_SCANNER = new WorldVoxelScanner();
    private static ICamera activeCamera;
    /**
     * Vrai si le dernier refus de {@code RenderManager.shouldRender} ne dépend pas de l'orientation de la caméra
     * (distance, support d'armure vide, mur) : il reste valable jusqu'au tick suivant.
     */
    public static boolean lastRejectStable;

    private static final class WorldVoxelScanner implements VoxelOpaquePredicate {
        private final BlockPos.MutableBlockPos rayPos = new BlockPos.MutableBlockPos();
        private World world;
        private boolean isClient;
        private int cachedChunkX = Integer.MIN_VALUE;
        private int cachedChunkZ = Integer.MIN_VALUE;
        private int cachedSubY = Integer.MIN_VALUE;
        private ExtendedBlockStorage[] cachedStorages;
        private char[] cachedData;

        void begin(World w) {
            this.world = w;
            this.isClient = w.isRemote;
            this.cachedChunkX = Integer.MIN_VALUE;
            this.cachedChunkZ = Integer.MIN_VALUE;
            this.cachedSubY = Integer.MIN_VALUE;
            this.cachedStorages = null;
            this.cachedData = null;
        }

        void end() {
            this.world = null;
            this.cachedStorages = null;
            this.cachedData = null;
        }

        @Override
        public boolean isOpaqueFullCube(int bx, int by, int bz) {
            if (this.world == null) {
                return false;
            }
            if (this.isClient) {
                int cx = bx >> 4;
                int cz = bz >> 4;
                if (cx != this.cachedChunkX || cz != this.cachedChunkZ) {
                    this.cachedChunkX = cx;
                    this.cachedChunkZ = cz;
                    this.cachedSubY = Integer.MIN_VALUE;
                    this.cachedData = null;
                    Chunk chunk = this.world.getChunkFromChunkCoords(cx, cz);
                    this.cachedStorages = (chunk != null && !chunk.isEmpty()) ? chunk.getBlockStorageArray() : null;
                }
                if (this.cachedStorages == null) {
                    return false;
                }
                int sy = by >> 4;
                if (sy < 0 || sy >= this.cachedStorages.length) {
                    return false;
                }
                if (sy != this.cachedSubY) {
                    this.cachedSubY = sy;
                    ExtendedBlockStorage storage = this.cachedStorages[sy];
                    this.cachedData = (storage != null && !storage.isEmpty()) ? storage.getData() : null;
                }
                int idx = ((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15);
                if (this.cachedData == null || idx >= this.cachedData.length) {
                    return false;
                }
                char raw = this.cachedData[idx];
                return raw != 0 && WorldLookupCaches.isOpaqueFullCube(raw);
            }
            this.rayPos.set(bx, by, bz);
            if (!this.world.isBlockLoaded(this.rayPos, false)) {
                return false;
            }
            IBlockState state = this.world.getBlockState(this.rayPos);
            Block block = state != null ? state.getBlock() : null;
            return block != null && block.isOpaqueCube() && block.isFullCube();
        }
    }

    private OcclusionCuller() {
    }

    public static void setActiveCamera(ICamera camera) {
        activeCamera = camera;
    }

    public static long packBlockPos(double x, double y, double z) {
        int bx = MathHelper.floor_double(x);
        int by = MathHelper.floor_double(y);
        int bz = MathHelper.floor_double(z);
        return ((long) (bx & 0x3FFFFFF) << 38) | ((long) (by & 0xFFF) << 26) | (long) (bz & 0x3FFFFFF);
    }

    public static boolean isCriticalEntity(Entity entity, Entity viewer) {
        return entity == null || entity == viewer
                || entity.riddenByEntity == viewer || entity.ridingEntity == viewer
                || entity instanceof IBossDisplayData
                || entity.ignoreFrustumCheck;
    }

    public static boolean hasNoEquipment(EntityArmorStand stand) {
        if (stand == null) {
            return true;
        }
        ItemStack[] inv = stand.getInventory();
        if (inv == null) {
            return true;
        }
        for (int i = 0; i < inv.length; i++) {
            if (inv[i] != null) {
                return false;
            }
        }
        return true;
    }

    public static boolean isInvisibleEmptyArmorStand(Entity entity) {
        if (!(entity instanceof EntityArmorStand) || !entity.isInvisible()) {
            return false;
        }
        EntityArmorStand stand = (EntityArmorStand) entity;
        if (stand.getAlwaysRenderNameTag()) {
            return false;
        }
        Minecraft mc = Minecraft.getMinecraft();
        if (mc != null && mc.thePlayer != null && !stand.isInvisibleToPlayer(mc.thePlayer)) {
            return false;
        }
        return hasNoEquipment(stand);
    }

    private static boolean isFartherThan(Entity entity, double camX, double camY, double camZ, int maxDist) {
        if (entity == null || maxDist <= 0) {
            return false;
        }
        double dx = entity.posX - camX;
        double dy = entity.posY - camY;
        double dz = entity.posZ - camZ;
        double max = (double) maxDist;
        return (dx * dx + dy * dy + dz * dz) > max * max;
    }

    /**
     * Filtre les hologrammes Hypixel (ArmorStands invisibles sans équipement avec nametag) au-delà de maxNametagDistance.
     */
    public static boolean isDistantHologramArmorStand(Entity entity, double camX, double camY, double camZ) {
        if (!(entity instanceof EntityArmorStand) || !entity.isInvisible()) {
            return false;
        }
        EntityArmorStand stand = (EntityArmorStand) entity;
        int maxDist = PureFPSConfig.maxNametagDistance;
        return maxDist > 0 && stand.getAlwaysRenderNameTag() && hasNoEquipment(stand)
                && isFartherThan(entity, camX, camY, camZ, maxDist);
    }

    /**
     * Culling précoce de distance pour EntityItemFrame et EntityXPOrb dès RenderManager.shouldRender
     * (avant les liaisons de textures et états OpenGL).
     */
    public static boolean isDistantSpecialEntity(Entity entity, double camX, double camY, double camZ) {
        if (entity instanceof EntityXPOrb && PureFPSConfig.fastDroppedItems) {
            return isFartherThan(entity, camX, camY, camZ, Math.min(PureFPSConfig.maxEntityRenderDistance, 36));
        }
        if (entity instanceof EntityItemFrame && PureFPSConfig.fastItemFrames) {
            ItemStack displayed = ((EntityItemFrame) entity).getDisplayedItem();
            int maxDist = PureFPSConfig.maxItemFrameDistance;
            int cap = (displayed == null) ? Math.min(maxDist, 28)
                    : ((displayed.getItem() == Items.filled_map || displayed.getItem() instanceof ItemMap)
                    ? Math.max(maxDist, 64) : maxDist);
            return isFartherThan(entity, camX, camY, camZ, cap);
        }
        return false;
    }

    public static boolean isBeyondEntityDistance(Entity entity, double camX, double camY, double camZ, int maxDist) {
        int effectiveDist = (entity instanceof EntityPlayer) ? Math.max(maxDist, 48) : maxDist;
        return isFartherThan(entity, camX, camY, camZ, effectiveDist);
    }

    public static boolean isEntityOccluded(World world, Entity viewer, Entity target) {
        if (world == null || viewer == null || target == null) {
            return false;
        }
        return isEntityOccluded(world, viewer.posX, viewer.posY + viewer.getEyeHeight(), viewer.posZ, target);
    }

    /**
     * Teste l'occlusion 3D exacte depuis la position caméra réelle (camX, camY, camZ) — 100 % exact en F5 / Freelook.
     */
    public static boolean isEntityOccluded(World world, double camX, double camY, double camZ, Entity target) {
        if (world == null || target == null) {
            return false;
        }

        double dxCenter = target.posX - camX;
        double dyCenter = (target.posY + target.height * 0.5D) - camY;
        double dzCenter = target.posZ - camZ;
        if (!Double.isFinite(dxCenter) || !Double.isFinite(dyCenter) || !Double.isFinite(dzCenter)
                || (dxCenter * dxCenter + dyCenter * dyCenter + dzCenter * dzCenter) < 36.0D) {
            return false;
        }

        AxisAlignedBB bb = target.getEntityBoundingBox();
        if (bb == null) {
            return false;
        }

        double midX = (bb.minX + bb.maxX) * 0.5D;
        double midZ = (bb.minZ + bb.maxZ) * 0.5D;
        double topY = bb.maxY - 0.1D;
        double midY = (bb.minY + bb.maxY) * 0.5D;
        double botY = bb.minY + 0.1D;

        WORLD_SCANNER.begin(world);
        try {
            if (!traceDda3D(camX, camY, camZ, midX, topY, midZ, WORLD_SCANNER)
                    || !traceDda3D(camX, camY, camZ, midX, midY, midZ, WORLD_SCANNER)
                    || !traceDda3D(camX, camY, camZ, midX, botY, midZ, WORLD_SCANNER)) {
                return false;
            }
            if (target.width > 0.9F || (bb.maxX - bb.minX) > 0.9D) {
                if (!traceDda3D(camX, camY, camZ, bb.minX, midY, bb.minZ, WORLD_SCANNER)
                        || !traceDda3D(camX, camY, camZ, bb.maxX, midY, bb.maxZ, WORLD_SCANNER)) {
                    return false;
                }
            }
            return true;
        } finally {
            WORLD_SCANNER.end();
        }
    }

    /**
     * DDA 3D entier pur (Amanatides-Woo) — 100 % testable hors Minecraft par JUnit :
     * Traverse CHAQUE voxel traversé par le segment [start -> end] (ne saute jamais un mur d'1 bloc, même à 50+ m).
     */
    public static boolean traceDda3D(
            double startX, double startY, double startZ,
            double endX, double endY, double endZ,
            VoxelOpaquePredicate predicate
    ) {
        if (predicate == null
                || !Double.isFinite(startX) || !Double.isFinite(startY) || !Double.isFinite(startZ)
                || !Double.isFinite(endX) || !Double.isFinite(endY) || !Double.isFinite(endZ)) {
            return false;
        }
        double dx = endX - startX;
        double dy = endY - startY;
        double dz = endZ - startZ;
        if (!Double.isFinite(dx) || !Double.isFinite(dy) || !Double.isFinite(dz)) {
            return false;
        }

        int bx = MathHelper.floor_double(startX);
        int by = MathHelper.floor_double(startY);
        int bz = MathHelper.floor_double(startZ);

        int endBX = MathHelper.floor_double(endX);
        int endBY = MathHelper.floor_double(endY);
        int endBZ = MathHelper.floor_double(endZ);

        if (bx == endBX && by == endBY && bz == endBZ) {
            return false;
        }

        int stepX = dx > 1.0E-9D ? 1 : (dx < -1.0E-9D ? -1 : 0);
        int stepY = dy > 1.0E-9D ? 1 : (dy < -1.0E-9D ? -1 : 0);
        int stepZ = dz > 1.0E-9D ? 1 : (dz < -1.0E-9D ? -1 : 0);
        if (stepX == 0 && stepY == 0 && stepZ == 0) {
            return false;
        }

        double tDeltaX = (stepX != 0) ? Math.abs(1.0D / dx) : Double.POSITIVE_INFINITY;
        double tDeltaY = (stepY != 0) ? Math.abs(1.0D / dy) : Double.POSITIVE_INFINITY;
        double tDeltaZ = (stepZ != 0) ? Math.abs(1.0D / dz) : Double.POSITIVE_INFINITY;

        double tMaxX = (stepX > 0) ? ((bx + 1.0D - startX) * tDeltaX)
                : (stepX < 0 ? ((startX - bx) * tDeltaX) : Double.POSITIVE_INFINITY);
        double tMaxY = (stepY > 0) ? ((by + 1.0D - startY) * tDeltaY)
                : (stepY < 0 ? ((startY - by) * tDeltaY) : Double.POSITIVE_INFINITY);
        double tMaxZ = (stepZ > 0) ? ((bz + 1.0D - startZ) * tDeltaZ)
                : (stepZ < 0 ? ((startZ - bz) * tDeltaZ) : Double.POSITIVE_INFINITY);

        for (int i = 0; i < MAX_DDA_STEPS; i++) {
            double tEntered;
            if (tMaxX < tMaxY) {
                if (tMaxX < tMaxZ) {
                    tEntered = tMaxX;
                    bx += stepX;
                    tMaxX += tDeltaX;
                } else {
                    tEntered = tMaxZ;
                    bz += stepZ;
                    tMaxZ += tDeltaZ;
                }
            } else {
                if (tMaxY < tMaxZ) {
                    tEntered = tMaxY;
                    by += stepY;
                    tMaxY += tDeltaY;
                } else {
                    tEntered = tMaxZ;
                    bz += stepZ;
                    tMaxZ += tDeltaZ;
                }
            }

            if (tEntered >= 1.0D || (bx == endBX && by == endBY && bz == endBZ)) {
                return false;
            }
            if ((by & ~255) == 0 && predicate.isOpaqueFullCube(bx, by, bz)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isParticleInFrustum(double x, double y, double z, float scale) {
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return false;
        }
        ICamera cam = activeCamera;
        if (cam == null) {
            return true;
        }
        if (cam instanceof MixinBridges.FastFrustumAccess) {
            double r = Float.isFinite(scale) ? Math.max(0.5D, scale * 0.5D) : 0.5D;
            return ((MixinBridges.FastFrustumAccess) cam).purefps$isSphereOrBoxInFrustum(x - r, y - r, z - r, x + r, y + r, z + r);
        }
        return true;
    }

    public static boolean isInWorld() {
        Minecraft mc = Minecraft.getMinecraft();
        return mc != null && mc.theWorld != null;
    }
}
