package dev.purefps.core;

import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.chunk.RenderChunk;
import net.minecraft.util.BlockPos;
import net.minecraft.util.IChatComponent;
import net.minecraft.world.World;

import java.nio.ByteBuffer;

/**
 * Regroupe les interfaces duck injectées sur les classes Minecraft 1.8.9 via SpongePowered Mixin 0.7.11
 * pour fournir des accès directs O(1) zéro-réflexion et zéro-allocation entre le cœur PureFPS et les Mixins.
 */
public final class MixinBridges {

    private MixinBridges() {
    }

    /**
     * Cache d'état d'occlusion 3D par entité injecté sur net.minecraft.entity.Entity.
     */
    public interface EntityCullCache {
        int purefps$getCachedOcclusionState(int currentTick, long packedCamPos, long packedEntPos);

        boolean purefps$getLastKnownOccluded();

        void purefps$setCulledResult(int currentTick, long packedCamPos, long packedEntPos, boolean occluded);
    }

    /**
     * Accès direct à Frustum.isBoxInFrustum(minX, minY, minZ, maxX, maxY, maxZ) sans allouer d'AxisAlignedBB.
     */
    public interface FastFrustumAccess {
        boolean purefps$isSphereOrBoxInFrustum(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
    }

    /**
     * Stocke l'indice d'animation séquentiel (0..127) directement sur TextureAtlasSprite pour un test bitmask O(1).
     */
    public interface AnimatedSpriteAccess {
        int purefps$getAnimIndex();

        void purefps$setAnimIndex(int index);
    }

    /**
     * Permet la mutation en place des bornes d'une AxisAlignedBB privée (particules client EntityFX,
     * boîtes de balayage temporaires) pour supprimer 100 % des allocations AxisAlignedBB par tick.
     */
    public interface FastMutableAABB {
        void purefps$setBounds(double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
    }

    /**
     * Stocke le bitmask 128 bits des textures animées réellement présentes dans un CompiledChunk.
     */
    public interface CompiledChunkAnimAccess {
        long purefps$getAnimMask0();

        long purefps$getAnimMask1();

        void purefps$setAnimMasks(long mask0, long mask1);
    }

    /**
     * Accesseur direct zéro-réflexion pour RenderGlobal$ContainerLocalRenderInformation.renderChunk.
     */
    public interface RenderInfoAccess {
        RenderChunk purefps$getRenderChunk();
    }

    /**
     * Interface d'accès au cache de lumière combinée (TTL 10 ticks) sur chaque TileEntity,
     * éliminant les lookups world.getCombinedLight(pos, 0) à chaque frame sur les coffres, pancartes et crânes.
     */
    public interface TileEntityLightCache {
        int purefps$getCachedCombinedLight(World world, BlockPos pos);
    }

    /**
     * Accès O(1) aux 4 lignes formatées mises en cache sur chaque TileEntitySign :
     * Évite d'exécuter 4x GuiUtilRenderComponents.splitText() + getFormattedText() + getStringWidth()
     * sur chaque panneau à chaque frame.
     */
    public interface SignTextCacheAccess {
        String purefps$getCachedLine(int index, IChatComponent rawComponent, FontRenderer fontRenderer);

        int purefps$getCachedHalfWidth(int index);

        void purefps$invalidateSignCache();
    }

    /**
     * Interface d'accès direct O(1) injectée sur net.minecraft.client.renderer.vertex.VertexBuffer :
     * Expose le nombre de sommets, l'ID VBO paresseux, le créneau d'arène régionale GPU (Tier-1 Indirect 4v/quad
     * ou Tier-2 MultiDraw 6v/quad), les sous-plages 6-directions (Wave 4.1) et l'EBO uint16 TRANSLUCENT.
     */
    public interface FastVertexBuffer {
        int purefps$getVertexCount();

        void purefps$setVertexCount(int vertexCount);

        int purefps$getGlBufferId();

        void purefps$bindOwnerChunk(RenderChunk ownerChunk, int layerOrdinal);

        int purefps$getLayerOrdinal();

        RegionLayerArena purefps$getArena();

        int purefps$getArenaFirstVertex();

        int purefps$getArenaAllocVertices();

        void purefps$setArenaSlot(RegionLayerArena arena, int firstVertex, int allocVertices);

        void purefps$releaseArenaSlot();

        boolean purefps$isTriangleBuffer();

        boolean purefps$isIndexedArenaChunk();

        void purefps$setIndexedArenaChunk(boolean indexed);

        int purefps$getCustomIndexBufferId();

        void purefps$uploadCustomIndexBuffer(ByteBuffer sortedUshortIndices, int quadCount);

        void purefps$setFaceRanges(int[] starts, int[] counts);

        int[] purefps$getFaceStarts();

        int[] purefps$getFaceCounts();
    }

    /**
     * Accès direct O(1) à ViewFrustum.getRenderChunk(BlockPos) sans allouer de BlockPos.
     */
    public interface SealedCavityAccess {
        /** Renvoie vrai une seule fois si la section cachait une cavité fermée, puis oublie l'information. */
        boolean purefps$takeSealedCavity();
    }

    public interface FastViewFrustumAccess {
        net.minecraft.client.renderer.chunk.RenderChunk purefps$getRenderChunk(int blockX, int blockY, int blockZ);
    }

    /**
     * Cache du nom d'affichage formaté d'une entité indexé par révision scoreboard et tick courant.
     */
    public interface DisplayNameCache {
        String purefps$getCachedFormattedDisplayName(int scoreboardRev, int currentTick);
    }

    /**
     * Cache du texte formaté (getFormattedText()) d'une ChatLine.
     */
    public interface ChatLineCache {
        String purefps$getCachedFormattedText();
    }

    /**
     * Stocke l'état translucide pré-trié attaché à un RenderChunk / VertexBuffer.
     */
    public interface TranslucentStateHolder {
        Object purefps$getTranslucentState();

        void purefps$setTranslucentState(Object state);
    }
}
