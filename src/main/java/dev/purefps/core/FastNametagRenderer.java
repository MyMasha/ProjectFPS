package dev.purefps.core;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.module.MashFlags;
import net.minecraft.client.gui.FontRenderer;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.entity.RenderManager;
import net.minecraft.entity.Entity;
import net.minecraft.entity.item.EntityArmorStand;
import net.minecraft.entity.player.EntityPlayer;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GLContext;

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
    private static final int BG_MAX_QUADS_PER_FLUSH = 256;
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
    private static final class LabelEntry {
        String text;
        float ox;
        float oy;
        float oz;
        float viewY;
        float viewX;
        int halfWidth;
        int yOffset;
        boolean sneaking;
        FontRenderer font;
    }

    private static final int INITIAL_QUEUE_CAPACITY = 160;
    private static LabelEntry[] labelQueue = allocateLabelPool(INITIAL_QUEUE_CAPACITY);
    private static int labelQueueCount = 0;
    private static boolean batchActive = false;
    private static final BillboardBasis BASIS = new BillboardBasis();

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
    }

    public static boolean isBatchActive() {
        return batchActive;
    }

    public static void clearBatch() {
        batchActive = false;
        clearQueuedLabels();
    }

    private static void clearQueuedLabels() {
        for (int i = 0; i < labelQueueCount; i++) {
            LabelEntry e = labelQueue[i];
            e.text = null;
            e.font = null;
        }
        labelQueueCount = 0;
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
        double distSq = entity.getDistanceSqToEntity(renderManager.livingPlayer);
        if (!Double.isFinite(distSq) || distSq > (double) maxDistance * (double) maxDistance) {
            return;
        }
        if (isLobbyNpcTagCulled(entity, distSq)) {
            return;
        }

        float ox = (float) x;
        float oy = (float) y + entity.height + 0.5F;
        float oz = (float) z;
        float viewY = renderManager.playerViewY;
        float viewX = renderManager.playerViewX;
        int yOffset = "deadmau5".equals(str) ? -10 : 0;
        int halfWidth = fontRenderer.getStringWidth(str) >> 1;

        if (batchActive) {
            LabelEntry entry = acquireLabelEntry();
            entry.text = str;
            entry.ox = ox;
            entry.oy = oy;
            entry.oz = oz;
            entry.viewY = viewY;
            entry.viewX = viewX;
            entry.halfWidth = halfWidth;
            entry.yOffset = yOffset;
            entry.sneaking = sneaking;
            entry.font = fontRenderer;
            return;
        }

        // Chemin direct (sans hook externe RenderGlobal) : VBO fonds + FastFontBatcher sans Tessellator client-array
        LabelEntry entry = labelQueue[0];
        entry.text = str;
        entry.ox = ox;
        entry.oy = oy;
        entry.oz = oz;
        entry.viewY = viewY;
        entry.viewX = viewX;
        entry.halfWidth = halfWidth;
        entry.yOffset = yOffset;
        entry.sneaking = sneaking;
        entry.font = fontRenderer;
        try {
            flushRange(0, 1);
        } finally {
            entry.text = null;
            entry.font = null;
        }
    }

    public static void flushBatch() {
        int count = labelQueueCount;
        batchActive = false;
        if (count <= 0) {
            labelQueueCount = 0;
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
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz);
                        int hw = e.halfWidth;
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
                        float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                        float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                        float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                        float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                        int textColor = e.sneaking ? 0x20FFFFFF : -1;
                        FastFontBatcher.setCpuTransform(lx, ly, lz, 1.0F);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-e.halfWidth), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -e.halfWidth, e.yOffset, textColor);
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
                    float sneakYOff = e.sneaking ? 9.374999F : 0.0F;
                    float lx = BASIS.projectX(e.ox, e.oy, e.oz);
                    float ly = BASIS.projectY(e.ox, e.oy, e.oz) + sneakYOff;
                    float lz = BASIS.projectZ(e.ox, e.oy, e.oz) + TEXT_Z_OFFSET;
                    int textColor = e.sneaking ? 0x20FFFFFF : -1;
                    GlStateManager.pushMatrix();
                    try {
                        GlStateManager.translate(lx, ly, lz);
                        if (drawShadow) {
                            fr.drawStringWithShadow(e.text, (float) (-e.halfWidth), (float) e.yOffset, textColor);
                        } else {
                            fr.drawString(e.text, -e.halfWidth, e.yOffset, textColor);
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
