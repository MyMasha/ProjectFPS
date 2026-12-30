package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLivingBase;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraftforge.client.MinecraftForgeClient;
import net.minecraftforge.client.event.RenderLivingEvent;
import net.minecraftforge.common.MinecraftForge;
import net.minecraftforge.fml.common.eventhandler.EventBus;
import net.minecraftforge.fml.common.eventhandler.ListenerList;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.UUID;

/**
 * Rendu ultra-rapide 1-passe et batchable des hologrammes / pseudos :
 * - Remplace les Tessellator.draw() client-array par un batcher VBO/VAO + QuadIndexBuffer partagé (package-private,
 *   réutilisé par TntTimerRenderer).
 * - Supporte le batching différé (beginBatch() / flushBatch()) pour regrouper ~135 ArmorStands / pseudos
 *   en 1 seule transformation billboard caméra, 1 seul draw VBO pour les fonds et 1 seule passe FastFontBatcher.
 * - Sans hook externe RenderGlobal, le chemin direct par label utilise déjà le VBO fonds + FastFontBatcher.beginOuterBatch().
 */
public final class FastNametagRenderer {

    static final float NAMETAG_SCALE = 0.02666667F;
    // Dans le repère billboard (V * M = diag(+s, -s, -s)), un décalage Z négatif rapproche le texte de la caméra devant le fond.
    static final float TEXT_Z_OFFSET = -0.04F;
    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0D);
    private static final boolean IS_LITTLE_ENDIAN = (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);

    // =========================================================================
    // Batcher VBO/VAO partagé pour les quads de fond 3D sans texture (16 o/sommet)
    // =========================================================================
    private static final int BG_VERTEX_STRIDE_BYTES = 16; // XYZ (12) + RGBA (4)
    private static final int BG_VERTS_PER_QUAD = 4;
    private static final int BG_MAX_QUADS_PER_FLUSH = 1024;
    private static final int BG_MAX_VERTS_PER_FLUSH = BG_MAX_QUADS_PER_FLUSH * BG_VERTS_PER_QUAD;
    private static final int BG_BUFFER_CAPACITY_BYTES = BG_MAX_VERTS_PER_FLUSH * BG_VERTEX_STRIDE_BYTES;
    private static final int BG_RING_REGION_BYTES = BG_BUFFER_CAPACITY_BYTES * 4;

    private static final PersistentRingBuffer BG_RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, BG_RING_REGION_BYTES, BG_VERTEX_STRIDE_BYTES);
    private static ByteBuffer bgVertexBuffer = null;
    private static int bgVaoId = -1;
    private static int bgVaoRingGeneration = -1;
    private static int bgVaoEboId = -1;
    private static int bgCapsState = 0; // 0=inconnu, 1=GL32+VAO+Ring, 2=VBO+EBO legacy, -1=client arrays
    private static boolean bgVboFailed = false;
    private static int bgBatchedVerts = 0;

    // =========================================================================
    // File d'attente différée zéro-allocation des nametags
    // =========================================================================
    static final class LabelEntry {
        Entity entity;
        int entityId;
        String text;
        float ox;
        float oy;
        float oz;
        double worldAnchorX;
        double worldAnchorY;
        double worldAnchorZ;
        boolean staticCandidate;
        float viewY;
        float viewX;
        int halfWidth;
        int yOffset;
        boolean sneaking;
        FontRenderer font;
        RenderManager renderManager;
    }

    private static final int INITIAL_QUEUE_CAPACITY = 256;
    private static LabelEntry[] labelQueue = allocateLabelPool(INITIAL_QUEUE_CAPACITY);
    private static int labelQueueCount = 0;
    private static boolean batchActive = false;
    private static final BillboardBasis BASIS = new BillboardBasis();

    // Détection zéro-allocation des listeners Forge RenderLivingEvent (Pre/Post/Specials)
    // Mise en cache UNE SEULE FOIS par frame dans beginBatch() (0 lookup ListenerList par entité)
    private static int forgeBusId = -2;
    private static ListenerList forgeLivingPreList = null;
    private static ListenerList forgeLivingPostList = null;
    private static ListenerList forgeSpecialsPreList = null;
    private static ListenerList forgeSpecialsPostList = null;

    private static boolean cachedFrameFlagsValid = false;
    private static boolean cachedHasLivingListeners = true;
    private static boolean cachedHasSpecialsListeners = true;
    private static boolean cachedHasAnyLivingOrSpecialsListeners = true;
    private static Minecraft cachedFrameMc = null;
    private static EntityPlayer cachedFramePlayer = null;
    private static boolean cachedFramePlayerIsSpectator = false;
    private static RenderManager cachedFrameRenderManager = null;
    private static FontRenderer cachedFrameFontRenderer = null;
    private static int cachedFrameRdChunks = 16;

    private FastNametagRenderer() {
    }

    private static LabelEntry[] allocateLabelPool(int cap) {
        LabelEntry[] arr = new LabelEntry[cap];
        for (int i = 0; i < cap; i++) {
            arr[i] = new LabelEntry();
        }
        return arr;
    }

    private static LabelEntry acquireLabelEntry() {
        if (labelQueueCount >= labelQueue.length) {
            int oldLen = labelQueue.length;
            LabelEntry[] grown = new LabelEntry[oldLen << 1];
            System.arraycopy(labelQueue, 0, grown, 0, oldLen);
            for (int i = oldLen; i < grown.length; i++) {
                grown[i] = new LabelEntry();
            }
            labelQueue = grown;
        }
        return labelQueue[labelQueueCount++];
    }

    /**
     * Base orthonormée exacte pour projeter des positions monde relatives dans la matrice billboard unique
     * (glRotate(-viewY, Y) * glRotate(viewX, X) * glScale(-s, -s, s)).
     */
    static final class BillboardBasis {
        float viewY;
        float viewX;
        float scale;
        float invScale;
        float rUnitX;
        float rUnitY;
        float rUnitZ;
        float dUnitX;
        float dUnitY;
        float dUnitZ;
        float nUnitX;
        float nUnitY;
        float nUnitZ;

        void update(float viewYDeg, float viewXDeg, float billboardScale) {
            float safeY = Float.isFinite(viewYDeg) ? viewYDeg : 0.0F;
            float safeX = Float.isFinite(viewXDeg) ? viewXDeg : 0.0F;
            float safeScale = (Float.isFinite(billboardScale) && billboardScale > 1.0e-6F) ? billboardScale : NAMETAG_SCALE;
            this.viewY = safeY;
            this.viewX = safeX;
            this.scale = safeScale;
            this.invScale = 1.0F / safeScale;

            float yawRad = -safeY * DEG_TO_RAD;
            float pitchRad = safeX * DEG_TO_RAD;
            float cy = (float) Math.cos(yawRad);
            float sy = (float) Math.sin(yawRad);
            float cx = (float) Math.cos(pitchRad);
            float sx = (float) Math.sin(pitchRad);

            this.rUnitX = -cy;
            this.rUnitY = 0.0F;
            this.rUnitZ = sy;

            this.dUnitX = -sx * sy;
            this.dUnitY = -cx;
            this.dUnitZ = -sx * cy;

            this.nUnitX = cx * sy;
            this.nUnitY = -sx;
            this.nUnitZ = cx * cy;
        }

        float projectX(float ox, float oy, float oz) {
            return (ox * rUnitX + oy * rUnitY + oz * rUnitZ) * invScale;
        }

        float projectY(float ox, float oy, float oz) {
            return (ox * dUnitX + oy * dUnitY + oz * dUnitZ) * invScale;
        }

        float projectZ(float ox, float oy, float oz) {
            return (ox * nUnitX + oy * nUnitY + oz * nUnitZ) * invScale;
        }
    }

    public static void beginBatch() {
        batchActive = true;
        clearQueuedLabels();
        boolean livingListeners = computeHasForgeLivingListeners();
        boolean specialsListeners = computeHasForgeSpecialsListeners();
        cachedHasLivingListeners = livingListeners;
        cachedHasSpecialsListeners = specialsListeners;
        cachedHasAnyLivingOrSpecialsListeners = livingListeners || specialsListeners;

        Minecraft mc = Minecraft.getMinecraft();
        cachedFrameMc = mc;
        EntityPlayer player = (mc != null) ? mc.thePlayer : null;
        cachedFramePlayer = player;
        cachedFramePlayerIsSpectator = (player != null && player.isSpectator());
        RenderManager rm = (mc != null) ? mc.getRenderManager() : null;
        cachedFrameRenderManager = rm;
        FontRenderer fr = (rm != null) ? rm.getFontRenderer() : null;
        if (fr == null && mc != null) {
            fr = mc.fontRendererObj;
        }
        cachedFrameFontRenderer = fr;
        cachedFrameRdChunks = (mc != null && mc.gameSettings != null) ? mc.gameSettings.renderDistanceChunks : 16;
        cachedFrameFlagsValid = true;

        if (PureFPSConfig.enabled && MinecraftForgeClient.getRenderPass() == 0) {
            EntityModelBatcher.beginEntityPass(mc, rm);
        }
        NametagBillboardEngine.beginFrame();
    }

    public static boolean isBatchActive() {
        return batchActive;
    }

    private static void clearFrameCache() {
        cachedFrameFlagsValid = false;
        cachedFrameMc = null;
        cachedFramePlayer = null;
        cachedFramePlayerIsSpectator = false;
        cachedFrameRenderManager = null;
        cachedFrameFontRenderer = null;
    }

    public static void clearBatch() {
        batchActive = false;
        EntityModelBatcher.abortEntityPass();
        clearFrameCache();
        clearQueuedLabels();
        Minecraft mc = Minecraft.getMinecraft();
        if (mc == null || mc.theWorld == null) {
            NametagBillboardEngine.onWorldUnloadOrChange();
        }
    }

    private static void clearQueuedLabels() {
        for (int i = 0; i < labelQueueCount; i++) {
            LabelEntry e = labelQueue[i];
            e.entity = null;
            e.text = null;
            e.font = null;
            e.renderManager = null;
        }
        labelQueueCount = 0;
    }

    /**
     * Calcule la portée effective d'affichage d'un nametag :
     * - Conserve la portée sneaking vanilla (32 blocs) pour respecter le gameplay PvP.
     * - Lorsque {@code PureFPSConfig.nametagDistanceCulling == false}, lève la limite Vanilla 64 blocs
     *   pour couvrir 100 % de la Render Distance (y compris diagonale RD=16 = ~362 blocs).
     */
    public static int resolveEffectiveNametagRange(int requestedMaxDistance, boolean sneaking) {
        if (sneaking) {
            return requestedMaxDistance > 0 ? Math.min(requestedMaxDistance, 32) : 32;
        }
        if (PureFPSConfig.enabled && !PureFPSConfig.nametagDistanceCulling) {
            int rdChunks;
            if (cachedFrameFlagsValid) {
                rdChunks = cachedFrameRdChunks;
            } else {
                Minecraft mc = Minecraft.getMinecraft();
                rdChunks = (mc != null && mc.gameSettings != null) ? mc.gameSettings.renderDistanceChunks : 16;
            }
            // * 24 couvre 100 % du carré RD (diagonale = RD * 16 * sqrt(2) ≈ RD * 22.63)
            int rdRange = Math.max(64, rdChunks * 24);
            return Math.max(requestedMaxDistance, rdRange);
        }
        return requestedMaxDistance;
    }

    /**
     * Retourne true si une entité portant un nametag (joueur ou entité à nom affiché) se trouve
     * dans la portée étendue RD lorsque {@code !PureFPSConfig.nametagDistanceCulling},
     * évitant le rejet prématuré Vanilla à 64 blocs dans {@code Render.shouldRender}.
     */
    public static boolean isWithinExtendedNametagRange(Entity entity, double camX, double camY, double camZ) {
        if (entity == null || !PureFPSConfig.enabled || PureFPSConfig.nametagDistanceCulling) {
            return false;
        }
        boolean hasTag = (entity instanceof EntityPlayer)
                || (entity.hasCustomName() && entity.getAlwaysRenderNameTag());
        if (!hasTag) {
            return false;
        }
        int range = resolveEffectiveNametagRange(64, entity.isSneaking());
        double dx = entity.posX - camX;
        double dy = entity.posY - camY;
        double dz = entity.posZ - camZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        return Double.isFinite(distSq) && distSq <= (double) range * (double) range;
    }

    private static int resolveForgeBusId() {
        int id = forgeBusId;
        if (id != -2) {
            return id;
        }
        try {
            Field f = EventBus.class.getDeclaredField("busID");
            f.setAccessible(true);
            id = f.getInt(MinecraftForge.EVENT_BUS);
        } catch (Throwable ignored) {
            id = -1;
        }
        forgeBusId = id;
        return id;
    }

    private static boolean computeHasForgeLivingListeners() {
        int busId = resolveForgeBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList lPre = forgeLivingPreList;
            if (lPre == null) {
                lPre = new RenderLivingEvent.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                forgeLivingPreList = lPre;
            }
            if (lPre.getListeners(busId).length > 0) return true;

            ListenerList lPost = forgeLivingPostList;
            if (lPost == null) {
                lPost = new RenderLivingEvent.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                forgeLivingPostList = lPost;
            }
            return lPost.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static boolean computeHasForgeSpecialsListeners() {
        int busId = resolveForgeBusId();
        if (busId < 0) {
            return true;
        }
        try {
            ListenerList sPre = forgeSpecialsPreList;
            if (sPre == null) {
                sPre = new RenderLivingEvent.Specials.Pre<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                forgeSpecialsPreList = sPre;
            }
            if (sPre.getListeners(busId).length > 0) return true;

            ListenerList sPost = forgeSpecialsPostList;
            if (sPost == null) {
                sPost = new RenderLivingEvent.Specials.Post<EntityLivingBase>(null, null, 0.0D, 0.0D, 0.0D).getListenerList();
                forgeSpecialsPostList = sPost;
            }
            return sPost.getListeners(busId).length > 0;
        } catch (Throwable ignored) {
            return true;
        }
    }

    public static boolean hasCachedForgeLivingListeners() {
        return cachedFrameFlagsValid ? cachedHasLivingListeners : computeHasForgeLivingListeners();
    }

    public static boolean hasCachedForgeSpecialsListeners() {
        return cachedFrameFlagsValid ? cachedHasSpecialsListeners : computeHasForgeSpecialsListeners();
    }

    public static boolean hasCachedForgeRenderLivingOrSpecialsListeners() {
        return cachedFrameFlagsValid
                ? cachedHasAnyLivingOrSpecialsListeners
                : (computeHasForgeLivingListeners() || computeHasForgeSpecialsListeners());
    }

    /**
     * Voie rapide O(1) pour les EntityArmorStand invisibles sans équipement ni passager/véhicule/flammes
     * (appelée directement depuis MixinRenderGlobal.renderEntities sans passer par RenderManager/ArmorStandRenderer).
     * Exploite le cache 2-bits ArmorStandStateCache et les flags ListenerList mis en cache 1x/frame dans beginBatch().
     * Retourne true uniquement si l'ArmorStand a été intégralement pris en charge (hologramme soumis ou marqueur vide).
     */
    public static boolean tryFastRenderInvisibleArmorStand(
            EntityArmorStand stand,
            double camX,
            double camY,
            double camZ,
            float partialTicks
    ) {
        if (!PureFPSConfig.enabled || !PureFPSConfig.fastArmorStands || stand == null) {
            return false;
        }
        int cachedKind = -1;
        if (stand instanceof EntityModelBatcher.ArmorStandStateCache) {
            cachedKind = ((EntityModelBatcher.ArmorStandStateCache) stand).purefps$getArmorStandKind();
            if (cachedKind != EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER
                    && cachedKind != EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM) {
                return false;
            }
            if (stand.riddenByEntity != null
                    || stand.ridingEntity != null
                    || stand.isBurning()) {
                return false;
            }
        } else {
            if (!stand.isInvisible()
                    || stand.riddenByEntity != null
                    || stand.ridingEntity != null
                    || stand.isBurning()) {
                return false;
            }
            if (stand.getHeldItem() != null
                    || stand.getCurrentArmor(0) != null
                    || stand.getCurrentArmor(1) != null
                    || stand.getCurrentArmor(2) != null
                    || stand.getCurrentArmor(3) != null) {
                return false;
            }
        }

        Minecraft mc;
        EntityPlayer player;
        boolean isSpectator;
        RenderManager rm;
        boolean hasListeners;
        if (cachedFrameFlagsValid) {
            mc = cachedFrameMc;
            player = cachedFramePlayer;
            isSpectator = cachedFramePlayerIsSpectator;
            rm = cachedFrameRenderManager;
            hasListeners = cachedHasAnyLivingOrSpecialsListeners;
        } else {
            mc = Minecraft.getMinecraft();
            player = (mc != null) ? mc.thePlayer : null;
            isSpectator = (player != null && player.isSpectator());
            rm = (mc != null) ? mc.getRenderManager() : null;
            hasListeners = computeHasForgeLivingListeners() || computeHasForgeSpecialsListeners();
        }
        if (mc == null || rm == null) {
            return false;
        }
        // En mode Spectateur, les ArmorStands invisibles restent visibles en transparence : laisser le chemin normal
        if (player != null && (isSpectator
                || (stand.getClass() != EntityArmorStand.class && !stand.isInvisibleToPlayer(player)))) {
            return false;
        }
        if (rm.isDebugBoundingBox() || MashFlags.hitboxEnabled || hasListeners) {
            return false;
        }

        if (cachedKind == EntityModelBatcher.ArmorStandStateCache.KIND_EMPTY_MARKER) {
            // Marqueur invisible vide (0 équipement, alwaysRenderNameTag == false) : entièrement traité en O(1)
            return true;
        }

        boolean hasVisibleName = (cachedKind == EntityModelBatcher.ArmorStandStateCache.KIND_TEXT_HOLOGRAM)
                ? stand.hasCustomName()
                : (stand.getAlwaysRenderNameTag() && stand.hasCustomName());
        String customName = null;
        if (hasVisibleName) {
            if (stand.getTeam() == null) {
                customName = stand.getCustomNameTag();
            } else if (stand instanceof MixinBridges.DisplayNameCache) {
                customName = ((MixinBridges.DisplayNameCache) stand).purefps$getCachedFormattedDisplayName(
                        FastScoreboardRenderer.getRevisionForTest(),
                        stand.ticksExisted
                );
            } else {
                customName = stand.getDisplayName().getFormattedText();
            }
        }
        if (!hasVisibleName || customName == null || customName.isEmpty()) {
            // Marqueur invisible vide (0 équipement, 0 nom visible) : entièrement traité en O(1)
            return true;
        }

        if (!(PureFPSConfig.fastNametags || PureFPSConfig.transparentNametags)) {
            return false;
        }
        FontRenderer fr = cachedFrameFlagsValid ? cachedFrameFontRenderer : null;
        if (fr == null) {
            fr = rm.getFontRenderer();
            if (fr == null) {
                fr = mc.fontRendererObj;
            }
            if (cachedFrameFlagsValid) {
                cachedFrameFontRenderer = fr;
            }
        }
        if (fr == null) {
            return false;
        }

        boolean zeroTick = (stand.ticksExisted == 0);
        double wx = zeroTick
                ? stand.posX
                : stand.lastTickPosX + (stand.posX - stand.lastTickPosX) * (double) partialTicks;
        double wy = zeroTick
                ? stand.posY
                : stand.lastTickPosY + (stand.posY - stand.lastTickPosY) * (double) partialTicks;
        double wz = zeroTick
                ? stand.posZ
                : stand.lastTickPosZ + (stand.posZ - stand.lastTickPosZ) * (double) partialTicks;
        if (!Double.isFinite(wx) || !Double.isFinite(wy) || !Double.isFinite(wz)
                || !Double.isFinite(rm.viewerPosX) || !Double.isFinite(rm.viewerPosY) || !Double.isFinite(rm.viewerPosZ)) {
            return true;
        }

        double cdx = wx - camX;
        double cdy = wy - camY;
        double cdz = wz - camZ;
        double camDistSq = cdx * cdx + cdy * cdy + cdz * cdz;
        if (PureFPSConfig.nametagDistanceCulling && PureFPSConfig.maxNametagDistance > 0) {
            double maxD = (double) PureFPSConfig.maxNametagDistance;
            if (camDistSq > maxD * maxD) {
                return true;
            }
        }
        if (isLobbyNpcTagCulled(stand, camDistSq)) {
            return true;
        }

        boolean sneaking = stand.isSneaking();
        int effectiveMaxDist = resolveEffectiveNametagRange(sneaking ? 32 : 64, sneaking);
        double playerDistSq = (rm.livingPlayer != null) ? stand.getDistanceSqToEntity(rm.livingPlayer) : camDistSq;
        if (!Double.isFinite(playerDistSq) || playerDistSq > (double) effectiveMaxDist * (double) effectiveMaxDist) {
            return true;
        }

        double childAdj = stand.isChild() ? ((double) stand.height * 0.5D) : 0.0D;
        double anchorWorldY = wy - childAdj + (double) stand.height + 0.5D;

        // Culling géométrique strict du frustum (hors écran ignoré, 100 % dans l'écran affiché)
        if (!stand.ignoreFrustumCheck && !OcclusionCuller.isParticleInFrustum(wx, anchorWorldY, wz, 6.0F)) {
            return true;
        }

        float ox = (float) (wx - rm.viewerPosX);
        float oy = (float) (anchorWorldY - rm.viewerPosY);
        float oz = (float) (wz - rm.viewerPosZ);
        boolean isStatic = stand.ticksExisted > 20
                && stand.posX == stand.prevPosX && stand.posY == stand.prevPosY && stand.posZ == stand.prevPosZ
                && stand.posX == stand.lastTickPosX && stand.posY == stand.lastTickPosY && stand.posZ == stand.lastTickPosZ
                && stand.motionX == 0.0D && stand.motionY == 0.0D && stand.motionZ == 0.0D;

        submitPreparedLabel(stand, customName, ox, oy, oz, wx, anchorWorldY, wz, isStatic, rm, fr, sneaking);
        return true;
    }

    /**
     * Retourne true si l'étiquette d'un hologramme (ArmorStand) ou d'un PNJ de lobby (UUID v2)
     * dépasse la portée configurée par le module hyp_hide_lobby_npcs_tags.
     */
    public static boolean isLobbyNpcTagCulled(Entity entity, double distSq) {
        if (!PureFPSConfig.enabled || !MashFlags.hideLobbyNpcTagsEnabled || entity == null) {
            return false;
        }
        float maxDistSq = MashFlags.hideLobbyNpcTagsMaxDistSq;
        if (!Float.isFinite(maxDistSq) || maxDistSq < 0.0F
                || !Double.isFinite(distSq) || distSq <= (double) maxDistSq) {
            return false;
        }
        if (entity instanceof EntityArmorStand) {
            return entity.isInvisible() || entity.getAlwaysRenderNameTag();
        }
        if (entity instanceof EntityPlayer) {
            UUID id = entity.getUniqueID();
            return id != null && id.version() == 2;
        }
        return false;
    }

    public static void renderSinglePassLabel(
            Entity entity,
            String str,
            double x,
            double y,
            double z,
            int maxDistance,
            RenderManager renderManager,
            FontRenderer fontRenderer
    ) {
        renderSinglePassLabel(
                entity, str, x, y, z, maxDistance, renderManager, fontRenderer,
                entity != null && entity.isSneaking()
        );
    }

    public static void renderSinglePassLabel(
            Entity entity,
            String str,
            double x,
            double y,
            double z,
            int maxDistance,
            RenderManager renderManager,
            FontRenderer fontRenderer,
            boolean sneaking
    ) {
        if (entity == null || str == null || str.isEmpty() || fontRenderer == null
                || renderManager == null || renderManager.livingPlayer == null
                || maxDistance <= 0
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return;
        }
        int effectiveMaxDist = resolveEffectiveNametagRange(maxDistance, sneaking);
        double distSq = entity.getDistanceSqToEntity(renderManager.livingPlayer);
        if (!Double.isFinite(distSq) || distSq > (double) effectiveMaxDist * (double) effectiveMaxDist) {
            return;
        }
        if (isLobbyNpcTagCulled(entity, distSq)) {
            return;
        }

        float ox = (float) x;
        float oy = (float) y + entity.height + 0.5F;
        float oz = (float) z;

        boolean isStatic = false;
        double wx = 0.0D;
        double wy = 0.0D;
        double wz = 0.0D;
        if (entity instanceof EntityArmorStand
                && entity.isInvisible()
                && entity.ticksExisted > 20
                && entity.riddenByEntity == null && entity.ridingEntity == null
                && entity.posX == entity.prevPosX && entity.posY == entity.prevPosY && entity.posZ == entity.prevPosZ
                && entity.posX == entity.lastTickPosX && entity.posY == entity.lastTickPosY && entity.posZ == entity.lastTickPosZ
                && entity.motionX == 0.0D && entity.motionY == 0.0D && entity.motionZ == 0.0D
                && Double.isFinite(renderManager.viewerPosX)
                && Double.isFinite(renderManager.viewerPosY)
                && Double.isFinite(renderManager.viewerPosZ)) {
            double expectedRelX = entity.posX - renderManager.viewerPosX;
            double expectedRelZ = entity.posZ - renderManager.viewerPosZ;
            if (Math.abs(x - expectedRelX) < 1.0E-3D && Math.abs(z - expectedRelZ) < 1.0E-3D) {
                double expectedRelY = entity.posY - renderManager.viewerPosY;
                double childAdj = ((EntityArmorStand) entity).isChild() ? ((double) entity.height * 0.5D) : 0.0D;
                if (Math.abs(y - expectedRelY) < 1.0E-3D) {
                    wx = entity.posX;
                    wy = entity.posY + (double) entity.height + 0.5D;
                    wz = entity.posZ;
                    isStatic = true;
                } else if (childAdj != 0.0D && Math.abs(y - (expectedRelY - childAdj)) < 1.0E-3D) {
                    wx = entity.posX;
                    wy = entity.posY - childAdj + (double) entity.height + 0.5D;
                    wz = entity.posZ;
                    isStatic = true;
                }
            }
        }

        submitPreparedLabel(entity, str, ox, oy, oz, wx, wy, wz, isStatic, renderManager, fontRenderer, sneaking);
    }

    private static void submitPreparedLabel(
            Entity entity,
            String str,
            float ox,
            float oy,
            float oz,
            double worldAnchorX,
            double worldAnchorY,
            double worldAnchorZ,
            boolean staticCandidate,
            RenderManager renderManager,
            FontRenderer fontRenderer,
            boolean sneaking
    ) {
        float viewY = renderManager.playerViewY;
        float viewX = renderManager.playerViewX;
        int yOffset = (str.length() == 8 && "deadmau5".equals(str)) ? -10 : 0;

        if (batchActive) {
            LabelEntry entry = acquireLabelEntry();
            entry.entity = entity;
            entry.entityId = entity.getEntityId();
            entry.text = str;
            entry.ox = ox;
            entry.oy = oy;
            entry.oz = oz;
            entry.worldAnchorX = worldAnchorX;
            entry.worldAnchorY = worldAnchorY;
            entry.worldAnchorZ = worldAnchorZ;
            entry.staticCandidate = staticCandidate;
            entry.viewY = viewY;
            entry.viewX = viewX;
            entry.halfWidth = -1; // Calculé paresseusement 1 seule fois sur miss ParsedLabelCache / fallback
            entry.yOffset = yOffset;
            entry.sneaking = sneaking;
            entry.font = fontRenderer;
            entry.renderManager = renderManager;
            return;
        }

        // Chemin direct (hors RenderGlobal.renderEntities) : VBO fonds + FastFontBatcher sans Tessellator client-array
        LabelEntry entry = labelQueue[0];
        entry.entity = entity;
        entry.entityId = entity.getEntityId();
        entry.text = str;
        entry.ox = ox;
        entry.oy = oy;
        entry.oz = oz;
        entry.worldAnchorX = worldAnchorX;
        entry.worldAnchorY = worldAnchorY;
        entry.worldAnchorZ = worldAnchorZ;
        entry.staticCandidate = false;
        entry.viewY = viewY;
        entry.viewX = viewX;
        entry.halfWidth = fontRenderer.getStringWidth(str) >> 1;
        entry.yOffset = yOffset;
        entry.sneaking = sneaking;
        entry.font = fontRenderer;
        entry.renderManager = renderManager;
        try {
            flushRangeFallback(0, 1);
        } finally {
            entry.entity = null;
            entry.text = null;
            entry.font = null;
            entry.renderManager = null;
        }
    }

    public static void flushBatch() {
        // Filet de sécurité : vide la passe multi-entités si aucune TileEntity n'a déjà déclenché StaticSkullVbo.beginBatch()
        EntityModelBatcher.endEntityPassWithLightmapGuard();

        int count = labelQueueCount;
        batchActive = false;
        if (count <= 0) {
            labelQueueCount = 0;
            clearFrameCache();
            return;
        }
        try {
            int start = 0;
            while (start < count) {
                LabelEntry first = labelQueue[start];
                int end = start + 1;
                while (end < count) {
                    LabelEntry next = labelQueue[end];
                    if (next.font != first.font || next.viewY != first.viewY || next.viewX != first.viewX) {
                        break;
                    }
                    end++;
                }
                flushRange(start, end);
                start = end;
            }
        } finally {
            clearQueuedLabels();
            clearFrameCache();
        }
    }

    private static void flushRange(int start, int end) {
        if (start >= end) {
            return;
        }
        LabelEntry first = labelQueue[start];
        FontRenderer fr = first.font;
        if (fr == null) {
            return;
        }
        float viewY = Float.isFinite(first.viewY) ? first.viewY : 0.0F;
        float viewX = Float.isFinite(first.viewX) ? first.viewX : 0.0F;

        RenderManager rm = first.renderManager;
        if (rm != null
                && Double.isFinite(rm.viewerPosX)
                && Double.isFinite(rm.viewerPosY)
                && Double.isFinite(rm.viewerPosZ)
                && NametagBillboardEngine.flushEntries(
                        labelQueue, start, end, viewY, viewX, fr,
                        rm.viewerPosX, rm.viewerPosY, rm.viewerPosZ)) {
            return;
        }
        flushRangeFallback(start, end);
    }

    static void flushFallbackIndices(
            LabelEntry[] queue, int[] indices, int indexCount, float viewY, float viewX, FontRenderer fr
    ) {
        if (indexCount <= 0 || fr == null) {
            return;
        }
        boolean drawBg = !PureFPSConfig.transparentNametags;
        boolean drawShadow = MashFlags.nametagTextShadow;
        boolean useCpuTransform = PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer;

        BASIS.update(viewY, viewX, NAMETAG_SCALE);
        FastFontBatcher.flushIfPending();

        GlStateManager.pushMatrix();
        try {
            GlStateManager.rotate(-viewY, 0.0F, 1.0F, 0.0F);
            GlStateManager.rotate(viewX, 1.0F, 0.0F, 0.0F);
            GlStateManager.scale(-NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE);
            GlStateManager.disableLighting();
            GlStateManager.enableAlpha();
            GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
            GlStateManager.enableDepth();

            if (drawBg) {
                GlStateManager.depthMask(false);
                GlStateManager.disableTexture2D();
                try {
                    for (int k = 0; k < indexCount; k++) {
                        LabelEntry e = queue[indices[k]];
                        int hw = ensureEntryHalfWidth(e, fr);
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz);
                        int yOff = e.yOffset;
                        appendBgQuad(lx - hw - 1.0F, ly - 1.0F + yOff, lx + hw + 1.0F, ly + 8.0F + yOff, lz, 0, 0, 0, 63);
                    }
                    flushBgBatch();
                } finally {
                    GlStateManager.enableTexture2D();
                }
            }

            GlStateManager.enableDepth();
            GlStateManager.depthMask(!drawShadow);
            if (useCpuTransform) {
                FastFontBatcher.beginOuterBatch();
                try {
                    for (int k = 0; k < indexCount; k++) {
                        LabelEntry e = queue[indices[k]];
                        int hw = ensureEntryHalfWidth(e, fr);
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                        int textColor = e.sneaking ? 0x20FFFFFF : -1;
                        FastFontBatcher.setCpuTransform(lx, ly, lz, 1.0F);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-hw), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -hw, e.yOffset, textColor);
                        }
                    }
                } finally {
                    FastFontBatcher.clearCpuTransform();
                    FastFontBatcher.endOuterBatch();
                    FastFontBatcher.flushIfPending();
                }
            } else {
                for (int k = 0; k < indexCount; k++) {
                    LabelEntry e = queue[indices[k]];
                    int hw = ensureEntryHalfWidth(e, fr);
                    float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                    float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                    float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                    float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                    int textColor = e.sneaking ? 0x20FFFFFF : -1;
                    GlStateManager.pushMatrix();
                    try {
                        GlStateManager.translate(lx, ly, lz);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-hw), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -hw, e.yOffset, textColor);
                        }
                        FastFontBatcher.flushIfPending();
                    } finally {
                        GlStateManager.popMatrix();
                    }
                }
            }
        } finally {
            FastFontBatcher.clearCpuTransform();
            FastFontBatcher.flushIfPending();
            GlStateCache.unbindVertexArray();
            bgBatchedVerts = 0;
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.enableTexture2D();
            GlStateManager.enableLighting();
            GlStateManager.disableBlend();
            GlStateManager.resetColor();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    private static int ensureEntryHalfWidth(LabelEntry e, FontRenderer fr) {
        if (e.halfWidth < 0) {
            e.halfWidth = fr.getStringWidth(e.text) >> 1;
        }
        return e.halfWidth;
    }

    private static void flushRangeFallback(int start, int end) {
        if (start >= end) {
            return;
        }
        LabelEntry first = labelQueue[start];
        FontRenderer fr = first.font;
        if (fr == null) {
            return;
        }
        float viewY = Float.isFinite(first.viewY) ? first.viewY : 0.0F;
        float viewX = Float.isFinite(first.viewX) ? first.viewX : 0.0F;
        boolean drawBg = !PureFPSConfig.transparentNametags;
        boolean drawShadow = MashFlags.nametagTextShadow;
        boolean useCpuTransform = PureFPSConfig.enabled && PureFPSConfig.fastFontRenderer;

        BASIS.update(viewY, viewX, NAMETAG_SCALE);

        // Barrière défensive : vider tout texte 2D/3D en attente avant d'empiler la matrice billboard
        FastFontBatcher.flushIfPending();

        GlStateManager.pushMatrix();
        try {
            GlStateManager.rotate(-viewY, 0.0F, 1.0F, 0.0F);
            GlStateManager.rotate(viewX, 1.0F, 0.0F, 0.0F);
            GlStateManager.scale(-NAMETAG_SCALE, -NAMETAG_SCALE, NAMETAG_SCALE);
            GlStateManager.disableLighting();
            GlStateManager.enableAlpha();
            GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
            GlStateManager.enableBlend();
            GlStateManager.tryBlendFuncSeparate(770, 771, 1, 771);
            GlStateManager.enableDepth();

            // Passe 1 : tous les fonds sombres en 1 seul draw VBO/VAO (0 Tessellator.draw client-array)
            if (drawBg) {
                GlStateManager.depthMask(false);
                GlStateManager.disableTexture2D();
                try {
                    for (int i = start; i < end; i++) {
                        LabelEntry e = labelQueue[i];
                        int hw = ensureEntryHalfWidth(e, fr);
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz);
                        int yOff = e.yOffset;
                        appendBgQuad(lx - hw - 1.0F, ly - 1.0F + yOff, lx + hw + 1.0F, ly + 8.0F + yOff, lz, 0, 0, 0, 63);
                    }
                    flushBgBatch();
                } finally {
                    GlStateManager.enableTexture2D();
                }
            }

            // Passe 2 : tout le texte groupé via FastFontBatcher (1 seul draw ASCII pour tous les labels)
            // Avec ombre activée, depthMask(false) évite tout Z-fighting 3D entre passe ombre et avant-plan
            GlStateManager.enableDepth();
            GlStateManager.depthMask(!drawShadow);
            if (useCpuTransform) {
                FastFontBatcher.beginOuterBatch();
                try {
                    for (int i = start; i < end; i++) {
                        LabelEntry e = labelQueue[i];
                        int hw = ensureEntryHalfWidth(e, fr);
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                        int textColor = e.sneaking ? 0x20FFFFFF : -1;
                        FastFontBatcher.setCpuTransform(lx, ly, lz, 1.0F);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-hw), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -hw, e.yOffset, textColor);
                        }
                    }
                } finally {
                    FastFontBatcher.clearCpuTransform();
                    FastFontBatcher.endOuterBatch();
                    FastFontBatcher.flushIfPending();
                }
            } else {
                for (int i = start; i < end; i++) {
                    LabelEntry e = labelQueue[i];
                    int hw = ensureEntryHalfWidth(e, fr);
                    float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                    float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                    float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                    float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                    int textColor = e.sneaking ? 0x20FFFFFF : -1;
                    GlStateManager.pushMatrix();
                    try {
                        GlStateManager.translate(lx, ly, lz);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-hw), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -hw, e.yOffset, textColor);
                        }
                        FastFontBatcher.flushIfPending();
                    } finally {
                        GlStateManager.popMatrix();
                    }
                }
            }
        } finally {
            FastFontBatcher.clearCpuTransform();
            FastFontBatcher.flushIfPending();
            GlStateCache.unbindVertexArray();
            bgBatchedVerts = 0;
            GlStateManager.enableDepth();
            GlStateManager.depthMask(true);
            GlStateManager.enableTexture2D();
            GlStateManager.enableLighting();
            GlStateManager.disableBlend();
            GlStateManager.resetColor();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.popMatrix();
        }
    }

    // =========================================================================
    // API package-private du batcher de fonds VBO/VAO (partagée avec TntTimerRenderer)
    // =========================================================================

    private static ByteBuffer ensureBgBuffer() {
        if (bgVertexBuffer == null) {
            bgVertexBuffer = ByteBuffer.allocateDirect(BG_BUFFER_CAPACITY_BYTES).order(ByteOrder.nativeOrder());
        }
        return bgVertexBuffer;
    }

    static void appendBgQuad(
            float x0, float y0, float x1, float y1, float z,
            int r, int g, int b, int a
    ) {
        if (bgBatchedVerts + BG_VERTS_PER_QUAD > BG_MAX_VERTS_PER_FLUSH) {
            flushBgBatch();
        }
        int ir = PureFPSMath.clampByte(r);
        int ig = PureFPSMath.clampByte(g);
        int ib = PureFPSMath.clampByte(b);
        int ia = PureFPSMath.clampByte(a);
        int rgba = IS_LITTLE_ENDIAN
                ? ((ia << 24) | (ib << 16) | (ig << 8) | ir)
                : ((ir << 24) | (ig << 16) | (ib << 8) | ia);

        ByteBuffer buf = ensureBgBuffer();
        int off = bgBatchedVerts * BG_VERTEX_STRIDE_BYTES;
        int quadBytes = BG_VERTS_PER_QUAD * BG_VERTEX_STRIDE_BYTES;
        if (off < 0 || off + quadBytes > buf.capacity()) {
            return;
        }
        if (bgBatchedVerts == 0 || buf.limit() < off + quadBytes) {
            buf.clear();
        }
        // Ordre QuadIndexBuffer {0,1,2, 2,3,0} : TL, BL, BR, TR
        putBgVertex(buf, off, x0, y0, z, rgba);
        putBgVertex(buf, off + 16, x0, y1, z, rgba);
        putBgVertex(buf, off + 32, x1, y1, z, rgba);
        putBgVertex(buf, off + 48, x1, y0, z, rgba);
        bgBatchedVerts += BG_VERTS_PER_QUAD;
    }

    private static void putBgVertex(ByteBuffer buf, int off, float x, float y, float z, int rgba) {
        buf.putFloat(off, x);
        buf.putFloat(off + 4, y);
        buf.putFloat(off + 8, z);
        buf.putInt(off + 12, rgba);
    }

    static void flushBgBatch() {
        int verts = bgBatchedVerts;
        if (verts <= 0) {
            return;
        }
        bgBatchedVerts = 0;
        ByteBuffer buf = ensureBgBuffer();
        int byteLen = verts * BG_VERTEX_STRIDE_BYTES;

        int mode = resolveBgCaps();
        try {
            if (mode == 1 && !bgVboFailed) {
                buf.position(0);
                buf.limit(byteLen);
                long byteOff = BG_RING.upload(buf, byteLen, false);
                if (byteOff < 0L) {
                    if (BG_RING.isFailed()) {
                        bgVboFailed = true;
                    }
                } else if (ensureBgVao(BG_RING.getBufferId(), BG_RING.getGeneration())) {
                    int baseVert = (int) (byteOff / BG_VERTEX_STRIDE_BYTES);
                    GlStateCache.bindVertexArray(bgVaoId);
                    GL32.glDrawElementsBaseVertex(GL11.GL_TRIANGLES, (verts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L, baseVert);
                    return;
                }
            }
            if ((mode == 1 || mode == 2) && !bgVboFailed && drawBgLegacyVbo(buf, verts, byteLen)) {
                return;
            }
            drawBgClientArrays(buf, verts, byteLen);
        } finally {
            GlStateCache.unbindVertexArray();
            buf.clear();
        }
    }

    private static int resolveBgCaps() {
        if (bgCapsState != 0) {
            return bgCapsState;
        }
        if (bgVboFailed || !OpenGlHelper.vboSupported || !QuadIndexBuffer.isSupported()) {
            bgCapsState = -1;
            return bgCapsState;
        }
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            bgCapsState = (caps != null && caps.OpenGL30 && caps.OpenGL32) ? 1 : 2;
        } catch (Exception | LinkageError ignored) {
            bgCapsState = -1;
        }
        return bgCapsState;
    }

    private static boolean ensureBgVao(int vboId, int generation) {
        if (bgVboFailed || vboId <= 0) {
            return false;
        }
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(BG_MAX_VERTS_PER_FLUSH);
        if (eboId <= 0) {
            return false;
        }
        if (bgVaoId > 0 && bgVaoRingGeneration == generation && bgVaoEboId == eboId) {
            return true;
        }
        GlStateCache.unbindVertexArray();
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        boolean ok = false;
        try {
            if (bgVaoId <= 0) {
                bgVaoId = GL30.glGenVertexArrays();
            }
            if (bgVaoId <= 0) {
                return false;
            }
            GlStateCache.bindVertexArray(bgVaoId);
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, BG_VERTEX_STRIDE_BYTES, 0L);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, BG_VERTEX_STRIDE_BYTES, 12L);
            bgVaoRingGeneration = generation;
            bgVaoEboId = eboId;
            ok = true;
            return true;
        } finally {
            if (!ok) {
                GlStateCache.unbindVertexArray();
            }
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static boolean drawBgLegacyVbo(ByteBuffer buf, int verts, int byteLen) {
        GlStateCache.unbindVertexArray();
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(verts);
        if (eboId <= 0) {
            return false;
        }
        buf.position(0);
        buf.limit(byteLen);
        long byteOff = BG_RING.upload(buf, byteLen, true);
        if (byteOff < 0L) {
            if (BG_RING.isFailed()) {
                bgVboFailed = true;
            }
            return false;
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        try {
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
            try {
                GL11.glVertexPointer(3, GL11.GL_FLOAT, BG_VERTEX_STRIDE_BYTES, byteOff);
                GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, BG_VERTEX_STRIDE_BYTES, byteOff + 12L);
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                try {
                    GL11.glDrawElements(GL11.GL_TRIANGLES, (verts >> 2) * 6, GL11.GL_UNSIGNED_SHORT, 0L);
                } finally {
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                }
            } finally {
                GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
                GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        return true;
    }

    private static void drawBgClientArrays(ByteBuffer buf, int verts, int byteLen) {
        GlStateCache.unbindVertexArray();
        if (OpenGlHelper.vboSupported) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
        GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        try {
            buf.limit(byteLen);
            buf.position(0);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, BG_VERTEX_STRIDE_BYTES, buf);
            buf.position(12);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, BG_VERTEX_STRIDE_BYTES, buf);
            GL11.glDrawArrays(GL11.GL_QUADS, 0, verts);
        } finally {
            GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        }
    }

    public static void deleteBgResources() {
        clearBatch();
        NametagBillboardEngine.cleanup();
        bgBatchedVerts = 0;
        GlStateCache.onVaoDeleted(bgVaoId);
        bgVaoId = GlStateCache.deleteVaoSafe(bgVaoId);
        bgVaoRingGeneration = -1;
        bgVaoEboId = -1;
        BG_RING.destroy();
        bgVertexBuffer = null;
        bgCapsState = 0;
        bgVboFailed = false;
    }
}
