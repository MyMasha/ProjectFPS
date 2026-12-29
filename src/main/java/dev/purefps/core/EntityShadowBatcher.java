package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.entity.Render;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.client.renderer.texture.TextureManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityLiving;
import net.minecraft.util.BlockPos;
import net.minecraft.util.MathHelper;
import net.minecraft.util.ResourceLocation;
import net.minecraft.world.World;
import net.minecraft.world.chunk.Chunk;
import net.minecraft.world.chunk.IChunkProvider;
import net.minecraft.world.chunk.storage.ExtendedBlockStorage;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Batcher VBO streaming persistant GL_TRIANGLES + VAO GL30 + QuadIndexBuffer pour les ombres d'entités :
 * - Regroupe jusqu'à 160 ombres les plus proches de la caméra par frame (distance <= 24 blocs, anti-popping)
 *   en UN SEUL bindTexture(shadow.png) et UN SEUL glDrawElementsBaseVertex (format 24B : XYZ + UV + RGBA).
 * - Lecture directe Chunk + ExtendedBlockStorage sans allocation BlockPos (fallback WorldLookupCaches si le
 *   bloc au-dessus n'est pas de l'air).
 * - Teste block.isFullCube() && block.getRenderType() != -1 afin que verre/glace reçoivent les ombres.
 */
public final class EntityShadowBatcher {

    public static final int VERTEX_STRIDE_BYTES = 24;
    private static final int VERTS_PER_QUAD = 4;
    private static final int MAX_SHADOWS_PER_FRAME = 160;
    private static final double MAX_SHADOW_DIST_SQ = 576.0D; // 24 * 24

    private static final int MAX_SHADOW_QUADS = 2048;
    private static final int MAX_SHADOW_VERTS = MAX_SHADOW_QUADS * VERTS_PER_QUAD;
    private static final int CPU_BUF_BYTES = MAX_SHADOW_VERTS * VERTEX_STRIDE_BYTES;

    private static final int RING_CAPACITY_VERTS = 16384; // 384 Ko/région x 3 = 1,125 Mo
    private static final int RING_CAPACITY_BYTES = RING_CAPACITY_VERTS * VERTEX_STRIDE_BYTES;

    private static final ResourceLocation SHADOW_TEXTURES = new ResourceLocation("textures/misc/shadow.png");
    private static final boolean IS_LITTLE_ENDIAN = (ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN);

    private static final ByteBuffer CPU_BUF = ByteBuffer.allocateDirect(CPU_BUF_BYTES).order(ByteOrder.nativeOrder());
    private static final PersistentRingBuffer RING =
            new PersistentRingBuffer(GL15.GL_ARRAY_BUFFER, RING_CAPACITY_BYTES, VERTEX_STRIDE_BYTES);

    // Tampon zéro-allocation des MAX_SHADOWS_PER_FRAME ombres les plus proches de la caméra
    private static final double[] SLOT_INTERP_X = new double[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_INTERP_Y = new double[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_INTERP_Z = new double[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_X = new double[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_Y = new double[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_Z = new double[MAX_SHADOWS_PER_FRAME];
    private static final float[] SLOT_ALPHA = new float[MAX_SHADOWS_PER_FRAME];
    private static final float[] SLOT_SIZE = new float[MAX_SHADOWS_PER_FRAME];
    private static final double[] SLOT_DIST_SQ = new double[MAX_SHADOWS_PER_FRAME];

    private static boolean batching = false;
    private static int queuedShadowCount = 0;
    private static int farthestSlotIndex = -1;
    private static double farthestDistSq = -1.0D;
    private static int queuedVerts = 0;
    private static int writeByteOffset = 0;
    private static World activeWorld = null;
    private static TextureManager activeTextureManager = null;

    private static boolean capsChecked = false;
    private static boolean vboSupported = false;
    private static boolean vaoSupported = false;
    private static boolean gl32Supported = false;
    private static boolean indexedSupported = false;
    private static boolean glFailed = false;

    private static int ringVaoId = -1;
    private static int vaoRingGeneration = -1;
    private static int vaoEboId = -1;

    private EntityShadowBatcher() {
    }

    private static void ensureCaps() {
        if (capsChecked) {
            return;
        }
        capsChecked = true;
        try {
            ContextCapabilities caps = GLContext.getCapabilities();
            vboSupported = caps != null && caps.OpenGL15;
            vaoSupported = caps != null && caps.OpenGL30;
            gl32Supported = caps != null && caps.OpenGL32;
            indexedSupported = vboSupported && QuadIndexBuffer.isSupported();
        } catch (Exception | LinkageError ignored) {
            vboSupported = false;
            vaoSupported = false;
            gl32Supported = false;
            indexedSupported = false;
        }
    }

    public static void beginFrame() {
        if (!PureFPSConfig.enabled || glFailed) {
            batching = false;
            return;
        }
        batching = true;
        queuedShadowCount = 0;
        farthestSlotIndex = -1;
        farthestDistSq = -1.0D;
        queuedVerts = 0;
        writeByteOffset = 0;
        activeWorld = null;
        activeTextureManager = null;
        CPU_BUF.clear();
    }

    public static boolean isBatching() {
        return batching;
    }

    public static boolean submitShadow(
            Render<?> renderer,
            Entity entity,
            double x,
            double y,
            double z,
            float shadowAlpha,
            float partialTicks,
            float shadowSize
    ) {
        if (!batching || !PureFPSConfig.enabled || glFailed) {
            return false;
        }
        if (renderer == null || entity == null) {
            return false;
        }
        if (!Float.isFinite(shadowSize) || shadowSize <= 0.0F
                || !Float.isFinite(shadowAlpha) || shadowAlpha <= 0.0F) {
            return true;
        }
        RenderManager rm = renderer.getRenderManager();
        if (rm == null || rm.worldObj == null || rm.renderEngine == null) {
            return false;
        }

        double dx = entity.posX - rm.viewerPosX;
        double dy = entity.posY - rm.viewerPosY;
        double dz = entity.posZ - rm.viewerPosZ;
        double distSq = dx * dx + dy * dy + dz * dz;
        if (!Double.isFinite(distSq) || distSq > MAX_SHADOW_DIST_SQ) {
            return true;
        }

        float effectiveSize = shadowSize;
        if (entity instanceof EntityLiving) {
            EntityLiving living = (EntityLiving) entity;
            effectiveSize *= living.getRenderSizeModifier();
            if (living.isChild()) {
                effectiveSize *= 0.5F;
            }
        }
        if (!Float.isFinite(effectiveSize) || effectiveSize <= 0.0F) {
            return true;
        }

        double interpX = entity.lastTickPosX + (entity.posX - entity.lastTickPosX) * (double) partialTicks;
        double interpY = entity.lastTickPosY + (entity.posY - entity.lastTickPosY) * (double) partialTicks;
        double interpZ = entity.lastTickPosZ + (entity.posZ - entity.lastTickPosZ) * (double) partialTicks;
        if (!Double.isFinite(interpX) || !Double.isFinite(interpY) || !Double.isFinite(interpZ)
                || !Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z)) {
            return true;
        }

        int minBY = MathHelper.floor_double(interpY - (double) effectiveSize);
        int maxBY = MathHelper.floor_double(interpY);
        if (minBY < 1) {
            minBY = 1;
        }
        if (maxBY > 256) {
            maxBY = 256;
        }
        if (minBY > maxBY) {
            return true;
        }

        if (activeWorld != null && activeWorld != rm.worldObj) {
            emitQueuedShadows();
            flushQueuedVertices();
            if (glFailed) {
                return false;
            }
        }
        activeWorld = rm.worldObj;
        activeTextureManager = rm.renderEngine;

        int slot;
        if (queuedShadowCount < MAX_SHADOWS_PER_FRAME) {
            slot = queuedShadowCount++;
            if (farthestSlotIndex < 0 || distSq > farthestDistSq) {
                farthestSlotIndex = slot;
                farthestDistSq = distSq;
            }
        } else {
            if (distSq >= farthestDistSq) {
                return true;
            }
            slot = farthestSlotIndex;
        }

        SLOT_INTERP_X[slot] = interpX;
        SLOT_INTERP_Y[slot] = interpY;
        SLOT_INTERP_Z[slot] = interpZ;
        SLOT_X[slot] = x;
        SLOT_Y[slot] = y;
        SLOT_Z[slot] = z;
        SLOT_ALPHA[slot] = shadowAlpha;
        SLOT_SIZE[slot] = effectiveSize;
        SLOT_DIST_SQ[slot] = distSq;

        if (queuedShadowCount == MAX_SHADOWS_PER_FRAME && slot == farthestSlotIndex) {
            int maxIdx = 0;
            double maxDist = SLOT_DIST_SQ[0];
            for (int i = 1; i < MAX_SHADOWS_PER_FRAME; i++) {
                double d = SLOT_DIST_SQ[i];
                if (d > maxDist) {
                    maxDist = d;
                    maxIdx = i;
                }
            }
            farthestSlotIndex = maxIdx;
            farthestDistSq = maxDist;
        }
        return true;
    }

    private static void emitQueuedShadows() {
        int count = queuedShadowCount;
        queuedShadowCount = 0;
        farthestSlotIndex = -1;
        farthestDistSq = -1.0D;

        World world = activeWorld;
        if (count <= 0 || world == null || glFailed) {
            return;
        }

        IChunkProvider chunkProvider = world.getChunkProvider();
        boolean hasNoSky = world.provider != null && world.provider.getHasNoSky();
        float[] lightTable = world.provider != null ? world.provider.getLightBrightnessTable() : null;
        int skylightSubtracted = world.getSkylightSubtracted();

        int lastCX = Integer.MIN_VALUE;
        int lastCZ = Integer.MIN_VALUE;
        ExtendedBlockStorage[] storageArrays = null;

        for (int s = 0; s < count; s++) {
            double interpX = SLOT_INTERP_X[s];
            double interpY = SLOT_INTERP_Y[s];
            double interpZ = SLOT_INTERP_Z[s];
            double x = SLOT_X[s];
            double y = SLOT_Y[s];
            double z = SLOT_Z[s];
            float shadowAlpha = SLOT_ALPHA[s];
            float effectiveSize = SLOT_SIZE[s];

            int minBX = MathHelper.floor_double(interpX - (double) effectiveSize);
            int maxBX = MathHelper.floor_double(interpX + (double) effectiveSize);
            int minBY = MathHelper.floor_double(interpY - (double) effectiveSize);
            int maxBY = MathHelper.floor_double(interpY);
            int minBZ = MathHelper.floor_double(interpZ - (double) effectiveSize);
            int maxBZ = MathHelper.floor_double(interpZ + (double) effectiveSize);

            if (minBY < 1) {
                minBY = 1;
            }
            if (maxBY > 256) {
                maxBY = 256;
            }
            if (minBY > maxBY || minBX > maxBX || minBZ > maxBZ) {
                continue;
            }

            double xOff = x - interpX;
            double yOff = y - interpY;
            double zOff = z - interpZ;

            for (int bz = minBZ; bz <= maxBZ; bz++) {
                int cz = bz >> 4;
                int lz = bz & 15;
                for (int bx = minBX; bx <= maxBX; bx++) {
                    int cx = bx >> 4;
                    if (cx != lastCX || cz != lastCZ) {
                        lastCX = cx;
                        lastCZ = cz;
                        storageArrays = null;
                        if (chunkProvider == null || chunkProvider.chunkExists(cx, cz)) {
                            Chunk chunk = world.getChunkFromChunkCoords(cx, cz);
                            if (chunk != null && chunk.isLoaded()) {
                                storageArrays = chunk.getBlockStorageArray();
                            }
                        }
                    }
                    if (storageArrays == null) {
                        continue;
                    }
                    int lx = bx & 15;
                    int colIdx = (lz << 4) | lx;

                    for (int by = minBY; by <= maxBY; by++) {
                        int belowY = by - 1;
                        ExtendedBlockStorage ebsBelow = storageArrays[belowY >> 4];
                        if (ebsBelow == null || ebsBelow.isEmpty()) {
                            continue;
                        }
                        char[] dataBelow = ebsBelow.getData();
                        if (dataBelow == null) {
                            continue;
                        }
                        char rawBelow = dataBelow[((belowY & 15) << 8) | colIdx];
                        if (rawBelow == 0) {
                            continue;
                        }
                        Block block = resolveBlockFromRawState(rawBelow);
                        if (block == null || block.getRenderType() == -1 || !block.isFullCube()) {
                            continue;
                        }

                        int light;
                        float brightness;
                        boolean usedFastLight = false;
                        if (by < 256) {
                            ExtendedBlockStorage ebsAbove = storageArrays[by >> 4];
                            if (ebsAbove == null || ebsAbove.isEmpty()) {
                                int sky = hasNoSky ? 0 : (15 - skylightSubtracted);
                                light = sky < 0 ? 0 : (sky > 15 ? 15 : sky);
                                usedFastLight = true;
                            } else {
                                char[] dataAbove = ebsAbove.getData();
                                int localAboveY = by & 15;
                                if (dataAbove != null && dataAbove[(localAboveY << 8) | colIdx] == 0) {
                                    int sky = (hasNoSky || ebsAbove.getSkylightArray() == null)
                                            ? 0
                                            : (ebsAbove.getExtSkylightValue(lx, localAboveY, lz) - skylightSubtracted);
                                    int blk = (ebsAbove.getBlocklightArray() == null)
                                            ? 0
                                            : ebsAbove.getExtBlocklightValue(lx, localAboveY, lz);
                                    light = sky > blk ? sky : blk;
                                    if (light < 0) {
                                        light = 0;
                                    } else if (light > 15) {
                                        light = 15;
                                    }
                                    usedFastLight = true;
                                } else {
                                    light = 0;
                                }
                            }
                        } else {
                            light = 0;
                        }

                        if (usedFastLight) {
                            if (light <= 3) {
                                continue;
                            }
                            if (lightTable != null && light < lightTable.length) {
                                brightness = lightTable[light];
                            } else {
                                brightness = world.getLightBrightness(WorldLookupCaches.acquirePos(bx, by, bz));
                            }
                        } else {
                            BlockPos pos = WorldLookupCaches.acquirePos(bx, by, bz);
                            light = world.getLightFromNeighbors(pos);
                            if (light <= 3) {
                                continue;
                            }
                            brightness = world.getLightBrightness(pos);
                        }

                        double alpha = ((double) shadowAlpha - (y - ((double) by + yOff)) / 2.0D) * 0.5D * (double) brightness;
                        if (alpha < 0.0D) {
                            continue;
                        }
                        if (alpha > 1.0D) {
                            alpha = 1.0D;
                        }
                        int alphaByte = PureFPSMath.clampByte((float) alpha * 255.0F);
                        if (alphaByte <= 0) {
                            continue;
                        }

                        if (queuedVerts + VERTS_PER_QUAD > MAX_SHADOW_VERTS) {
                            flushQueuedVertices();
                            if (glFailed) {
                                return;
                            }
                        }

                        double minX = (double) bx + block.getBlockBoundsMinX() + xOff;
                        double maxX = (double) bx + block.getBlockBoundsMaxX() + xOff;
                        double posY = (double) by + block.getBlockBoundsMinY() + yOff + 0.015625D;
                        double minZ = (double) bz + block.getBlockBoundsMinZ() + zOff;
                        double maxZ = (double) bz + block.getBlockBoundsMaxZ() + zOff;

                        float u0 = (float) ((x - minX) / 2.0D / (double) effectiveSize + 0.5D);
                        float u1 = (float) ((x - maxX) / 2.0D / (double) effectiveSize + 0.5D);
                        float v0 = (float) ((z - minZ) / 2.0D / (double) effectiveSize + 0.5D);
                        float v1 = (float) ((z - maxZ) / 2.0D / (double) effectiveSize + 0.5D);

                        int rgba = IS_LITTLE_ENDIAN
                                ? ((alphaByte << 24) | 0x00FFFFFF)
                                : (0xFFFFFF00 | alphaByte);

                        putShadowQuad(
                                (float) minX, (float) maxX, (float) posY, (float) minZ, (float) maxZ,
                                u0, u1, v0, v1, rgba
                        );
                    }
                }
            }
        }
    }

    private static Block resolveBlockFromRawState(char rawState) {
        int blockId = (rawState >>> 4) & 4095;
        Block block = Block.getBlockById(blockId);
        if (block == null && Block.BLOCK_STATE_IDS != null) {
            IBlockState state = (IBlockState) Block.BLOCK_STATE_IDS.getByValue(rawState);
            block = (state != null) ? state.getBlock() : null;
        }
        return block;
    }

    private static void putShadowQuad(
            float minX, float maxX, float posY, float minZ, float maxZ,
            float u0, float u1, float v0, float v1, int rgba
    ) {
        int off = writeByteOffset;
        int quadBytes = VERTS_PER_QUAD * VERTEX_STRIDE_BYTES;
        if (off < 0 || off + quadBytes > CPU_BUF.capacity()) {
            return;
        }
        if (off == 0 || CPU_BUF.limit() < off + quadBytes) {
            CPU_BUF.clear();
        }
        // Ordre CCW {0, 1, 2, 2, 3, 0} identique à Render.renderShadowBlock et QuadIndexBuffer
        putVertex(off,      minX, posY, minZ, u0, v0, rgba);
        putVertex(off + 24, minX, posY, maxZ, u0, v1, rgba);
        putVertex(off + 48, maxX, posY, maxZ, u1, v1, rgba);
        putVertex(off + 72, maxX, posY, minZ, u1, v0, rgba);
        writeByteOffset = off + quadBytes;
        queuedVerts += VERTS_PER_QUAD;
    }

    private static void putVertex(int off, float x, float y, float z, float u, float v, int rgba) {
        CPU_BUF.putFloat(off, x);
        CPU_BUF.putFloat(off + 4, y);
        CPU_BUF.putFloat(off + 8, z);
        CPU_BUF.putFloat(off + 12, u);
        CPU_BUF.putFloat(off + 16, v);
        CPU_BUF.putInt(off + 20, rgba);
    }

    public static void flush() {
        try {
            emitQueuedShadows();
            flushQueuedVertices();
        } finally {
            batching = false;
            queuedShadowCount = 0;
            farthestSlotIndex = -1;
            farthestDistSq = -1.0D;
            activeWorld = null;
            activeTextureManager = null;
        }
    }

    private static void flushQueuedVertices() {
        int verts = queuedVerts & ~3;
        int byteLen = verts * VERTEX_STRIDE_BYTES;
        queuedVerts = 0;
        writeByteOffset = 0;

        if (verts <= 0 || glFailed) {
            CPU_BUF.clear();
            return;
        }
        TextureManager texMgr = activeTextureManager;
        if (texMgr == null) {
            CPU_BUF.clear();
            return;
        }

        ensureCaps();
        boolean useRingVao = vaoSupported && gl32Supported && indexedSupported;
        boolean useLegacyVbo = !useRingVao && vboSupported && indexedSupported;

        CPU_BUF.position(0);
        CPU_BUF.limit(byteLen);

        GlStateManager.enableTexture2D();
        texMgr.bindTexture(SHADOW_TEXTURES);
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA);
        GlStateManager.depthMask(false);
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.003921569F);
        GlStateManager.enablePolygonOffset();
        GlStateManager.doPolygonOffset(-1.0F, -10.0F);
        GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);

        try {
            if (useRingVao) {
                int eboId = QuadIndexBuffer.ensureIndexBufferReady(MAX_SHADOW_VERTS);
                if (eboId > 0) {
                    long byteOff = RING.upload(CPU_BUF, byteLen, false);
                    if (byteOff >= 0L && syncRingVao(RING.getBufferId(), RING.getGeneration(), eboId)) {
                        int firstVert = (int) (byteOff / VERTEX_STRIDE_BYTES);
                        int indexCount = QuadIndexBuffer.quadVertexCountToIndexCount(verts);
                        GlStateCache.bindVertexArray(ringVaoId);
                        GL32.glDrawElementsBaseVertex(
                                GL11.GL_TRIANGLES, indexCount, GL11.GL_UNSIGNED_SHORT, 0L, firstVert
                        );
                        return;
                    }
                    if (RING.isFailed()) {
                        glFailed = true;
                        return;
                    }
                } else {
                    indexedSupported = false;
                }
            }

            if (useLegacyVbo) {
                drawLegacyVbo(verts, byteLen);
                return;
            }

            drawClientArrays(verts, byteLen);
        } finally {
            GlStateCache.unbindVertexArray();
            GlStateManager.resetColor();
            GlStateManager.color(1.0F, 1.0F, 1.0F, 1.0F);
            GlStateManager.doPolygonOffset(0.0F, 0.0F);
            GlStateManager.disablePolygonOffset();
            GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
            GlStateManager.disableBlend();
            GlStateManager.depthMask(true);
            CPU_BUF.clear();
        }
    }

    private static void setClientStates(boolean enable) {
        if (enable) {
            GL11.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GL11.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glEnableClientState(GL11.GL_COLOR_ARRAY);
        } else {
            GL11.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GL11.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
            GL11.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        }
    }

    private static boolean syncRingVao(int vboId, int generation, int eboId) {
        if (!vaoSupported || !gl32Supported || vboId <= 0 || eboId <= 0) {
            return false;
        }
        if (ringVaoId > 0 && vaoRingGeneration == generation && vaoEboId == eboId) {
            return true;
        }
        boolean vaoBound = false;
        boolean arrayBound = false;
        try {
            if (ringVaoId <= 0) {
                ringVaoId = GL30.glGenVertexArrays();
                if (ringVaoId <= 0) {
                    return false;
                }
            }
            OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
            GlStateCache.bindVertexArray(ringVaoId);
            vaoBound = true;
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vboId);
            arrayBound = true;
            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
            setClientStates(true);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 0L);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, 12L);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, 20L);
            vaoRingGeneration = generation;
            vaoEboId = eboId;
            return true;
        } catch (RuntimeException | Error t) {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
                vaoBound = false;
            }
            GlStateCache.onVaoDeleted(ringVaoId);
            ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
            vaoRingGeneration = -1;
            vaoEboId = -1;
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            return false;
        } finally {
            if (vaoBound) {
                try {
                    GlStateCache.unbindVertexArray();
                } catch (Exception | LinkageError ignored) {
                }
            }
            if (arrayBound) {
                try {
                    OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
                } catch (Exception | LinkageError ignored) {
                }
            }
        }
    }

    private static void drawLegacyVbo(int verts, int byteLen) {
        GlStateCache.unbindVertexArray();
        int eboId = QuadIndexBuffer.ensureIndexBufferReady(verts);
        if (eboId <= 0) {
            drawClientArrays(verts, byteLen);
            return;
        }
        long byteOff = RING.upload(CPU_BUF, byteLen, true);
        if (byteOff < 0L) {
            if (RING.isFailed()) {
                glFailed = true;
            }
            drawClientArrays(verts, byteLen);
            return;
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        try {
            setClientStates(true);
            try {
                GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff);
                GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, byteOff + 12L);
                GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, byteOff + 20L);
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, eboId);
                try {
                    GL11.glDrawElements(
                            GL11.GL_TRIANGLES,
                            QuadIndexBuffer.quadVertexCountToIndexCount(verts),
                            GL11.GL_UNSIGNED_SHORT,
                            0L
                    );
                } finally {
                    GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, 0);
                }
            } finally {
                setClientStates(false);
            }
        } finally {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
    }

    private static void drawClientArrays(int verts, int byteLen) {
        GlStateCache.unbindVertexArray();
        if (vboSupported) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        OpenGlHelper.setClientActiveTexture(OpenGlHelper.defaultTexUnit);
        setClientStates(true);
        try {
            CPU_BUF.limit(byteLen);
            CPU_BUF.position(0);
            GL11.glVertexPointer(3, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, CPU_BUF);
            CPU_BUF.position(12);
            GL11.glTexCoordPointer(2, GL11.GL_FLOAT, VERTEX_STRIDE_BYTES, CPU_BUF);
            CPU_BUF.position(20);
            GL11.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, VERTEX_STRIDE_BYTES, CPU_BUF);
            GL11.glDrawArrays(GL11.GL_QUADS, 0, verts);
        } finally {
            setClientStates(false);
        }
    }

    public static void reset() {
        batching = false;
        queuedShadowCount = 0;
        farthestSlotIndex = -1;
        farthestDistSq = -1.0D;
        queuedVerts = 0;
        writeByteOffset = 0;
        activeWorld = null;
        activeTextureManager = null;
        CPU_BUF.clear();
    }

    public static void cleanup() {
        reset();
        GlStateCache.onVaoDeleted(ringVaoId);
        ringVaoId = GlStateCache.deleteVaoSafe(ringVaoId);
        vaoRingGeneration = -1;
        vaoEboId = -1;
        RING.destroy();
        capsChecked = false;
        vboSupported = false;
        vaoSupported = false;
        gl32Supported = false;
        indexedSupported = false;
        glFailed = false;
    }
}
