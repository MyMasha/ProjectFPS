package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.core.TileEntityBatcher;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.client.renderer.tileentity.TileEntityRendererDispatcher;
import net.minecraft.init.Blocks;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.tileentity.TileEntityBeacon;
import net.minecraft.tileentity.TileEntityEndPortal;
import net.minecraft.tileentity.TileEntityPiston;
import net.minecraft.util.AxisAlignedBB;
import net.minecraft.util.BlockPos;
import net.minecraft.world.World;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Optimisations zéro-allocation de {@link TileEntity} :
 * 1. {@code @Overwrite shouldRenderInPass} : culling de distance précoce uniquement si
 *    {@code tileEntityDistanceCulling} est activé (zéro TE masquée quand désactivé).
 * 2. {@code @Overwrite getRenderBoundingBox} : cache O(1) TOUJOURS actif dès que {@code PureFPSConfig.enabled}
 *    (indépendant de {@code tileEntityFrustumCulling} / {@code tileEntityDistanceCulling}), éliminant
 *    ~30 Ko/frame d'allocations AxisAlignedBB/BlockPos et la pause GC associée.
 * 3. Cache {@code getCombinedLight} avec fast-path Fullbright 100 %, invalidation immédiate sur mutation
 *    terrain / éclair, et TTL étalé 16-31 ticks.
 */
@Mixin(TileEntity.class)
public abstract class MixinTileEntity implements MixinBridges.TileEntityLightCache {

    @Shadow
    protected World worldObj;

    @Shadow
    protected BlockPos pos;

    @Shadow
    public abstract BlockPos getPos();

    @Shadow
    public abstract Block getBlockType();

    @Shadow
    public abstract double getMaxRenderDistanceSquared();

    @Unique
    private AxisAlignedBB purefps$cachedRenderBB;

    @Unique
    private int purefps$cachedBBX = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedBBY = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedBBZ = Integer.MIN_VALUE;

    @Unique
    private Block purefps$cachedBBBlock;

    @Unique
    private World purefps$cachedBBWorld;

    @Unique
    private int purefps$cachedBBTerrainRev = Integer.MIN_VALUE;

    @Unique
    private boolean purefps$cachedBBVanillaFixed;

    @Unique
    private int purefps$cachedCombinedLight;

    @Unique
    private long purefps$cachedLightTick = Long.MIN_VALUE;

    @Unique
    private World purefps$cachedLightWorld;

    @Unique
    private int purefps$cachedLightX = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedLightY = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedLightZ = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedLightTerrainRev = Integer.MIN_VALUE;

    @Override
    public int purefps$getCachedCombinedLight(World world, BlockPos pos) {
        if (world == null || pos == null) {
            return 0;
        }
        int lightning = world.getLastLightningBolt();
        if (PureFPSConfig.enabled
                && (MashFlags.fullbrightEnabled || PureFPSConfig.fullbright)
                && MashFlags.fullbrightStrength >= 99.0F
                && lightning == 0) {
            return 0x00F000F0;
        }
        int px = pos.getX();
        int py = pos.getY();
        int pz = pos.getZ();
        long nowTick = world.getTotalWorldTime();
        int terrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
        if (lightning == 0
                && world == this.purefps$cachedLightWorld
                && px == this.purefps$cachedLightX
                && py == this.purefps$cachedLightY
                && pz == this.purefps$cachedLightZ
                && terrainRev == this.purefps$cachedLightTerrainRev
                && nowTick >= this.purefps$cachedLightTick) {
            long ttl = 16L + (long) ((px * 31 + pz) & 15);
            if ((nowTick - this.purefps$cachedLightTick) < ttl) {
                return this.purefps$cachedCombinedLight;
            }
        }
        int combined = world.getCombinedLight(pos, 0);
        this.purefps$cachedLightWorld = world;
        this.purefps$cachedLightX = px;
        this.purefps$cachedLightY = py;
        this.purefps$cachedLightZ = pz;
        this.purefps$cachedLightTerrainRev = terrainRev;
        this.purefps$cachedLightTick = nowTick;
        this.purefps$cachedCombinedLight = combined;
        return combined;
    }

    /**
     * @author PureFPS
     * @reason Rejette les TileEntities hors portée AVANT getRenderBoundingBox() et isBoundingBoxInFrustum()
     */
    @Overwrite(remap = false)
    public boolean shouldRenderInPass(int pass) {
        if (pass != 0) {
            return false;
        }
        if (PureFPSConfig.enabled
                && PureFPSConfig.tileEntityDistanceCulling
                && PureFPSConfig.maxTileEntityRenderDistance > 0
                && TileEntityBatcher.isActive()) {
            Object self = this;
            if (!(self instanceof TileEntityBeacon)
                    && !(self instanceof TileEntityEndPortal)
                    && !(self instanceof TileEntityPiston)) {
                TileEntityRendererDispatcher disp = TileEntityRendererDispatcher.instance;
                BlockPos p = this.pos;
                if (disp != null && disp.worldObj != null && p != null) {
                    double maxDist = (double) PureFPSConfig.maxTileEntityRenderDistance;
                    double cfgMaxDistSq = maxDist * maxDist;
                    double teMaxSq = this.getMaxRenderDistanceSquared();
                    double dx = (double) p.getX() + 0.5D - disp.entityX;
                    double dy = (double) p.getY() + 0.5D - disp.entityY;
                    double dz = (double) p.getZ() + 0.5D - disp.entityZ;
                    double distSq = dx * dx + dy * dy + dz * dz;
                    if (distSq > cfgMaxDistSq) {
                        PureFPSConfig.frameTileEntitiesAccumulator++;
                        return false;
                    }
                    if (distSq >= teMaxSq) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * @author PureFPS
     * @reason Cache O(1) permanent des AABB (même si tileEntityFrustumCulling/DistanceCulling == false) :
     *         supprime ~30 Ko/frame d'allocations AxisAlignedBB/BlockPos et la pause GC associée
     */
    @Overwrite(remap = false)
    public AxisAlignedBB getRenderBoundingBox() {
        BlockPos p = this.getPos();
        Block type = this.getBlockType();

        if (PureFPSConfig.enabled && p != null && type != null) {
            int x = p.getX();
            int y = p.getY();
            int z = p.getZ();
            AxisAlignedBB prev = this.purefps$cachedRenderBB;
            if (prev != null
                    && x == this.purefps$cachedBBX
                    && y == this.purefps$cachedBBY
                    && z == this.purefps$cachedBBZ
                    && type == this.purefps$cachedBBBlock
                    && this.worldObj == this.purefps$cachedBBWorld) {
                if (this.purefps$cachedBBVanillaFixed
                        || this.purefps$cachedBBTerrainRev == SmartChunkUpdateScheduler.getTerrainMutationRevision()) {
                    return prev;
                }
            }

            AxisAlignedBB cached = null;
            if (type == Blocks.beacon) {
                cached = TileEntity.INFINITE_EXTENT_AABB;
            } else if (type == Blocks.chest || type == Blocks.trapped_chest) {
                // Couvre déjà les coffres doubles dans les 4 directions (±X, ±Z), identique à Forge
                cached = new AxisAlignedBB(x - 1, y, z - 1, x + 2, y + 2, z + 2);
            } else if (type == Blocks.standing_banner || type == Blocks.wall_banner) {
                cached = new AxisAlignedBB(x, y - 1, z, x + 1, y + 2, z + 1);
            } else if (type == Blocks.enchanting_table
                    || type == Blocks.skull
                    || type == Blocks.standing_sign
                    || type == Blocks.wall_sign
                    || type == Blocks.ender_chest
                    || type == Blocks.mob_spawner
                    || type == Blocks.end_portal) {
                cached = new AxisAlignedBB(x, y, z, x + 1, y + 1, z + 1);
            }
            if (cached != null) {
                this.purefps$cachedBBX = x;
                this.purefps$cachedBBY = y;
                this.purefps$cachedBBZ = z;
                this.purefps$cachedBBBlock = type;
                this.purefps$cachedBBWorld = this.worldObj;
                this.purefps$cachedBBVanillaFixed = true;
                this.purefps$cachedRenderBB = cached;
                return cached;
            }

            // Fallback Forge exact pour les autres blocs (y compris moddés), mis en cache par révision terrain
            if (!((Object) this instanceof TileEntityPiston) && this.worldObj != null) {
                AxisAlignedBB cbb = TileEntity.INFINITE_EXTENT_AABB;
                try {
                    AxisAlignedBB col = type.getCollisionBoundingBox(this.worldObj, p, this.worldObj.getBlockState(p));
                    if (col != null) {
                        cbb = col;
                    }
                } catch (Exception e) {
                    cbb = new AxisAlignedBB(x - 1, y, z - 1, x + 1, y + 1, z + 1);
                }
                this.purefps$cachedBBX = x;
                this.purefps$cachedBBY = y;
                this.purefps$cachedBBZ = z;
                this.purefps$cachedBBBlock = type;
                this.purefps$cachedBBWorld = this.worldObj;
                this.purefps$cachedBBVanillaFixed = false;
                this.purefps$cachedBBTerrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
                this.purefps$cachedRenderBB = cbb;
                return cbb;
            }
        }

        // Fallback Forge 100 % exact lorsque PureFPS est désactivé ou pour les pistons mobiles
        AxisAlignedBB bb = TileEntity.INFINITE_EXTENT_AABB;
        if (type == Blocks.enchanting_table && p != null) {
            bb = new AxisAlignedBB(p, p.add(1, 1, 1));
        } else if ((type == Blocks.chest || type == Blocks.trapped_chest) && p != null) {
            bb = new AxisAlignedBB(p.add(-1, 0, -1), p.add(2, 2, 2));
        } else if (type != null && type != Blocks.beacon && p != null && this.worldObj != null) {
            AxisAlignedBB cbb;
            try {
                cbb = type.getCollisionBoundingBox(this.worldObj, p, this.worldObj.getBlockState(p));
            } catch (Exception e) {
                cbb = new AxisAlignedBB(p.add(-1, 0, -1), p.add(1, 1, 1));
            }
            if (cbb != null) {
                bb = cbb;
            }
        }
        return bb;
    }
}
