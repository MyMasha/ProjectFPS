package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.EntityModelBatcher;
import dev.purefps.core.MixinBridges;
import dev.purefps.core.SmartChunkUpdateScheduler;
import dev.purefps.core.WorldLookupCaches;
import dev.purefps.module.MashFlags;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.particle.EntityFX;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.scoreboard.Team;
import net.minecraft.util.BlockPos;
import net.minecraft.util.IChatComponent;
import net.minecraft.util.MathHelper;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * 1. Cache d'occlusion 3D clé par (caméra, entité, tick, terrainRev) + cache DisplayName.
 * 2. Cache O(1) du {@link Render} associé à l'entité (élimine les HashMap.get(Class) dans RenderManager).
 * 3. ZÉRO hook sur Entity.moveEntity (100 % physique Vanilla pure pour EntityPlayerSP, zéro rollback anti-cheat).
 * 4. @Overwrite zéro-allocation sur getBrightnessForRender / getBrightness avec fast-path Fullbright
 *    étendu à TOUTES les entités + cache courte durée (2-4 ticks même bloc / même terrainRev) quand Fullbright est OFF.
 */
@Mixin(Entity.class)
public abstract class MixinEntity implements MixinBridges.EntityCullCache, MixinBridges.DisplayNameCache, EntityModelBatcher.EntityRenderCache {

    @Shadow
    public World worldObj;

    @Shadow
    public double posX;

    @Shadow
    public double posY;

    @Shadow
    public double posZ;

    @Shadow
    public double prevPosX;

    @Shadow
    public double prevPosY;

    @Shadow
    public double prevPosZ;

    @Shadow
    public double lastTickPosX;

    @Shadow
    public double lastTickPosY;

    @Shadow
    public double lastTickPosZ;

    @Shadow
    public int ticksExisted;

    @Shadow
    public abstract float getEyeHeight();

    @Shadow
    public abstract int getEntityId();

    @Shadow
    public abstract IChatComponent getDisplayName();

    @Shadow
    public abstract String getCustomNameTag();

    @Unique
    private int purefps$displayNameRev = Integer.MIN_VALUE;

    @Unique
    private String purefps$displayNameCustom = null;

    @Unique
    private Team purefps$displayNameTeam = null;

    @Unique
    private String purefps$cachedDisplayName = null;

    @Unique
    private int purefps$lastCullCheckTick = -999;

    @Unique
    private long purefps$lastCullCamPos = Long.MIN_VALUE;

    @Unique
    private long purefps$lastCullEntPos = Long.MIN_VALUE;

    @Unique
    private int purefps$lastCullTerrainRev = Integer.MIN_VALUE;

    @Unique
    private boolean purefps$cachedOccluded = false;

    @Unique
    private World purefps$combinedLightWorld = null;

    @Unique
    private int purefps$combinedLightTick = -999;

    @Unique
    private long purefps$combinedLightPos = Long.MIN_VALUE;

    @Unique
    private int purefps$combinedLightTerrainRev = Integer.MIN_VALUE;

    @Unique
    private int purefps$cachedCombinedLight = 0;

    @Unique
    private World purefps$brightnessWorld = null;

    @Unique
    private int purefps$brightnessTick = -999;

    @Unique
    private long purefps$brightnessPos = Long.MIN_VALUE;

    @Unique
    private int purefps$brightnessTerrainRev = Integer.MIN_VALUE;

    @Unique
    private int purefps$brightnessSkySub = Integer.MIN_VALUE;

    @Unique
    private float purefps$cachedBrightness = 0.0F;

    @Unique
    private RenderManager purefps$cachedRenderManager = null;

    @Unique
    private int purefps$cachedRenderMapGen = Integer.MIN_VALUE;

    @Unique
    private Render<?> purefps$cachedRenderer = null;

    @Override
    public Render<?> purefps$getCachedRenderer(RenderManager manager, int renderMapGen) {
        if (this.purefps$cachedRenderManager == manager && this.purefps$cachedRenderMapGen == renderMapGen) {
            return this.purefps$cachedRenderer;
        }
        return null;
    }

    @Override
    public void purefps$setCachedRenderer(RenderManager manager, int renderMapGen, Render<?> renderer) {
        this.purefps$cachedRenderManager = manager;
        this.purefps$cachedRenderMapGen = renderMapGen;
        this.purefps$cachedRenderer = renderer;
    }

    @Override
    public int purefps$getCachedOcclusionState(int currentTick, long packedCamPos, long packedEntPos) {
        if (this.purefps$lastCullCheckTick < 0) {
            return -1;
        }
        int age = currentTick - this.purefps$lastCullCheckTick;
        if (age < 0) {
            return -1;
        }
        if (this.purefps$lastCullTerrainRev != SmartChunkUpdateScheduler.getTerrainMutationRevision()) {
            return -1;
        }
        if (packedCamPos != this.purefps$lastCullCamPos || packedEntPos != this.purefps$lastCullEntPos) {
            return -1;
        }
        if (age == 0) {
            return this.purefps$cachedOccluded ? 1 : 0;
        }
        // Entité en mouvement : TTL strict (0 latence au contournement d'angle)
        boolean entityStationary = (this.posX == this.prevPosX
                && this.posY == this.prevPosY
                && this.posZ == this.prevPosZ
                && this.posX == this.lastTickPosX
                && this.posY == this.lastTickPosY
                && this.posZ == this.lastTickPosZ);
        if (!entityStationary) {
            if (this.purefps$cachedOccluded) {
                return -1;
            }
            return (age < 2) ? 0 : -1;
        }
        // Entité et caméra strictement stationnaires (cellule inchangée + terrainRev inchangé) :
        // TTL étalé par (entityId & 15) sur 8-16 ticks -> au plus 1/16e revalidé par tick, zéro tempête DDA
        int maxTtl = this.purefps$cachedOccluded ? 12 : 16;
        if (age < maxTtl && (((currentTick + (this.getEntityId() & 15)) & 15) != 0)) {
            return this.purefps$cachedOccluded ? 1 : 0;
        }
        return -1;
    }

    @Override
    public boolean purefps$getLastKnownOccluded() {
        return this.purefps$lastCullCheckTick >= 0
                && this.purefps$cachedOccluded
                && this.purefps$lastCullTerrainRev == SmartChunkUpdateScheduler.getTerrainMutationRevision();
    }

    @Override
    public void purefps$setCulledResult(int currentTick, long packedCamPos, long packedEntPos, boolean occluded) {
        this.purefps$lastCullCheckTick = currentTick;
        this.purefps$lastCullCamPos = packedCamPos;
        this.purefps$lastCullEntPos = packedEntPos;
        this.purefps$lastCullTerrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
        this.purefps$cachedOccluded = occluded;
    }

    @Override
    public String purefps$getCachedFormattedDisplayName(int scoreboardRev, int currentTick) {
        if ((Object) this instanceof EntityArmorStand) {
            String custom = this.getCustomNameTag();
            return custom != null ? custom : "";
        }
        if (currentTick < 20) {
            IChatComponent comp = this.getDisplayName();
            String fresh = comp != null ? comp.getFormattedText() : "";
            return fresh != null ? fresh : "";
        }
        String customName = this.getCustomNameTag();
        Team team = ((Object) this instanceof EntityLivingBase) ? ((EntityLivingBase) (Object) this).getTeam() : null;
        if (this.purefps$cachedDisplayName != null
                && this.purefps$displayNameRev == scoreboardRev
                && this.purefps$displayNameTeam == team
                && (customName == this.purefps$displayNameCustom
                    || (customName != null && customName.equals(this.purefps$displayNameCustom)))) {
            return this.purefps$cachedDisplayName;
        }
        IChatComponent comp = this.getDisplayName();
        String formatted = comp != null ? comp.getFormattedText() : "";
        if (formatted == null) {
            formatted = "";
        }
        this.purefps$displayNameRev = scoreboardRev;
        this.purefps$displayNameCustom = customName;
        this.purefps$displayNameTeam = team;
        this.purefps$cachedDisplayName = formatted;
        return formatted;
    }

    /**
     * @author PureFPS
     * @reason Fast-path Fullbright universel (toutes entités) + cache courte durée (2-4 ticks même bloc)
     *         invalidé sur mutation terrain / éclair + lecture directe Chunk/ExtendedBlockStorage
     */
    @Overwrite
    public int getBrightnessForRender(float partialTicks) {
        World world = this.worldObj;
        if (world == null) {
            return 0;
        }
        if (PureFPSConfig.enabled && world.isRemote) {
            int lightning = world.getLastLightningBolt();
            // Fast-path Fullbright universel : joueurs, ArmorStands, items, XP, mobs et particules
            if ((MashFlags.fullbrightEnabled || PureFPSConfig.fullbright)
                    && MashFlags.fullbrightStrength >= 99.0F
                    && lightning == 0) {
                return 0x00F000F0;
            }
            int tick = this.ticksExisted;
            int terrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
            int bx = MathHelper.floor_double(this.posX);
            int by = MathHelper.floor_double(this.posY + (double) this.getEyeHeight());
            int bz = MathHelper.floor_double(this.posZ);
            long packed = ((long) (bx & 0x3FFFFFF) << 38) | ((long) (by & 0xFFF) << 26) | (long) (bz & 0x3FFFFFF);
            if (lightning == 0
                    && world == this.purefps$combinedLightWorld
                    && this.purefps$combinedLightTick >= 0
                    && terrainRev == this.purefps$combinedLightTerrainRev
                    && packed == this.purefps$combinedLightPos) {
                int age = tick - this.purefps$combinedLightTick;
                if (age == 0) {
                    return this.purefps$cachedCombinedLight;
                }
                if (age > 0) {
                    if (age < 4 && ((Object) this instanceof EntityFX)) {
                        return this.purefps$cachedCombinedLight;
                    }
                    if (age == 1) {
                        return this.purefps$cachedCombinedLight;
                    }
                    if (age < 4
                            && this.posX == this.prevPosX
                            && this.posY == this.prevPosY
                            && this.posZ == this.prevPosZ
                            && (((tick + (this.getEntityId() & 3)) & 3) != 0)) {
                        return this.purefps$cachedCombinedLight;
                    }
                }
            }
            int combined = purefps$readCombinedLightFast(world, bx, by, bz);
            this.purefps$combinedLightWorld = world;
            this.purefps$combinedLightTick = tick;
            this.purefps$combinedLightPos = packed;
            this.purefps$combinedLightTerrainRev = terrainRev;
            this.purefps$cachedCombinedLight = combined;
            return combined;
        }

        int bx = MathHelper.floor_double(this.posX);
        int by = MathHelper.floor_double(this.posY + (double) this.getEyeHeight());
        int bz = MathHelper.floor_double(this.posZ);
        BlockPos pos = new BlockPos(bx, by, bz);
        return world.isBlockLoaded(pos) ? world.getCombinedLight(pos, 0) : 0;
    }

    /**
     * @author PureFPS
     * @reason Lecture directe Chunk/ExtendedBlockStorage (1 lookup chunk au lieu de 3) + cache courte durée zéro-alloc
     */
    @Overwrite
    public float getBrightness(float partialTicks) {
        World world = this.worldObj;
        if (world == null) {
            return 0.0F;
        }
        int bx = MathHelper.floor_double(this.posX);
        int by = MathHelper.floor_double(this.posY + (double) this.getEyeHeight());
        int bz = MathHelper.floor_double(this.posZ);

        if (PureFPSConfig.enabled && world.isRemote) {
            int tick = this.ticksExisted;
            int terrainRev = SmartChunkUpdateScheduler.getTerrainMutationRevision();
            int skySub = world.getSkylightSubtracted();
            long packed = ((long) (bx & 0x3FFFFFF) << 38) | ((long) (by & 0xFFF) << 26) | (long) (bz & 0x3FFFFFF);
            int age = tick - this.purefps$brightnessTick;
            if (world.getLastLightningBolt() == 0
                    && world == this.purefps$brightnessWorld
                    && this.purefps$brightnessTick >= 0
                    && age >= 0 && age < 2
                    && packed == this.purefps$brightnessPos
                    && terrainRev == this.purefps$brightnessTerrainRev
                    && skySub == this.purefps$brightnessSkySub) {
                return this.purefps$cachedBrightness;
            }
            float brightness = purefps$readBrightnessFast(world, bx, by, bz);
            this.purefps$brightnessWorld = world;
            this.purefps$brightnessTick = tick;
            this.purefps$brightnessPos = packed;
            this.purefps$brightnessTerrainRev = terrainRev;
            this.purefps$brightnessSkySub = skySub;
            this.purefps$cachedBrightness = brightness;
            return brightness;
        }

        BlockPos pos = new BlockPos(bx, by, bz);
        return world.isBlockLoaded(pos) ? world.getLightBrightness(pos) : 0.0F;
    }

    @Unique
    private static int purefps$readCombinedLightFast(World world, int bx, int by, int bz) {
        if (world == null || world.provider == null) {
            return 0;
        }
        Chunk chunk = world.getChunkFromChunkCoords(bx >> 4, bz >> 4);
        if (chunk == null || chunk.isEmpty()) {
            return 0;
        }
        if (by < 0) {
            by = 0;
        }
        if (by >= 256) {
            int sky = world.provider.getHasNoSky() ? 0 : 15;
            return sky << 20;
        }
        ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
        int sectionY = by >> 4;
        ExtendedBlockStorage storage = (storages != null && sectionY >= 0 && sectionY < storages.length) ? storages[sectionY] : null;
        if (storage == null) {
            int sky = world.provider.getHasNoSky() ? 0 : (chunk.canSeeSky(WorldLookupCaches.acquirePos(bx, by, bz)) ? 15 : 0);
            return sky << 20;
        }
        int lx = bx & 15;
        int ly = by & 15;
        int lz = bz & 15;
        char[] data = storage.getData();
        int idx = (ly << 8) | (lz << 4) | lx;
        char raw = (data != null && idx < data.length) ? data[idx] : 0;
        if (raw != 0) {
            int blockId = (raw >>> 4) & 4095;
            Block block = Block.getBlockById(blockId);
            if (block == null && Block.BLOCK_STATE_IDS != null) {
                IBlockState state = (IBlockState) Block.BLOCK_STATE_IDS.getByValue(raw);
                block = (state != null) ? state.getBlock() : null;
            }
            if (block != null && block.getUseNeighborBrightness()) {
                return world.getCombinedLight(WorldLookupCaches.acquirePos(bx, by, bz), 0);
            }
        }
        int sky = world.provider.getHasNoSky() ? 0 : storage.getExtSkylightValue(lx, ly, lz);
        int blk = storage.getExtBlocklightValue(lx, ly, lz);
        return (sky << 20) | (blk << 4);
    }

    @Unique
    private static float purefps$readBrightnessFast(World world, int bx, int by, int bz) {
        if (world == null || world.provider == null) {
            return 0.0F;
        }
        float[] table = world.provider.getLightBrightnessTable();
        if (table == null || table.length < 16) {
            return 0.0F;
        }
        Chunk chunk = world.getChunkFromChunkCoords(bx >> 4, bz >> 4);
        if (chunk == null || chunk.isEmpty()) {
            return 0.0F;
        }
        if (by < 0) {
            by = 0;
        }
        if (by >= 256) {
            int sky = world.provider.getHasNoSky() ? 0 : Math.max(0, 15 - world.getSkylightSubtracted());
            return table[sky & 15];
        }
        ExtendedBlockStorage[] storages = chunk.getBlockStorageArray();
        int sectionY = by >> 4;
        ExtendedBlockStorage storage = (storages != null && sectionY >= 0 && sectionY < storages.length) ? storages[sectionY] : null;
        if (storage == null) {
            int sky = (world.provider.getHasNoSky() || !chunk.canSeeSky(WorldLookupCaches.acquirePos(bx, by, bz)))
                    ? 0
                    : Math.max(0, 15 - world.getSkylightSubtracted());
            return table[sky & 15];
        }
        int lx = bx & 15;
        int ly = by & 15;
        int lz = bz & 15;
        char[] data = storage.getData();
        int idx = (ly << 8) | (lz << 4) | lx;
        char raw = (data != null && idx < data.length) ? data[idx] : 0;
        if (raw == 0) {
            int sky = world.provider.getHasNoSky() ? 0 : storage.getExtSkylightValue(lx, ly, lz);
            int effSky = sky - world.getSkylightSubtracted();
            int blk = storage.getExtBlocklightValue(lx, ly, lz);
            int light = effSky > blk ? effSky : blk;
            if (light < 0) light = 0;
            if (light > 15) light = 15;
            return table[light];
        }
        return world.getLightBrightness(WorldLookupCaches.acquirePos(bx, by, bz));
    }
}
