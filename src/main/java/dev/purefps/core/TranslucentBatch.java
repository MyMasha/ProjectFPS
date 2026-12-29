package dev.purefps.core;

import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GL40;
import org.lwjgl.opengl.GL43;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

/**
 * Dessine toutes les sections transparentes (vitres, glace, eau) en un seul appel au lieu d'un par section.
 * <p>
 * Chaque section garde son propre VBO et son index trié, qui restent la référence. Leur contenu est copié par la
 * carte graphique dans deux tampons communs, seulement quand il change. L'ordre des commandes est celui de la
 * liste reçue (du plus loin au plus près), donc le mélange des couleurs est identique au dessin section par section.
 * <p>
 * La position de chaque section passe par un attribut d'instance (baseInstance). Les tampons se remplissent de
 * façon linéaire ; une fois pleins, ils sont agrandis ou vidés, puis les sections visibles y sont recopiées.
 */
final class TranslucentBatch {

    /** Emplacement d'une section dans les tampons communs. */
    static final class Slot {
        int generation = -1;
        int instance;
        int firstVertex;
        int vertexCapacity;
        int vertexVersion;
        int indexVersion;
        int posX;
        int posY;
        int posZ;
    }

    /** Emplacement de l'attribut : 7 n'est partagé avec aucun attribut classique (sommet, couleur, textures). */
    static final int OFFSET_ATTRIB = 7;

    static final int CMD_INTS = 5;
    static final int MAX_VERTICES = 1 << 20;
    static final int MAX_INSTANCES = 4096;
    /** Au-delà, l'origine est déplacée pour garder des coordonnées précises. */
    static final double MAX_ANCHOR_DISTANCE = 256.0D;
    private static final int INITIAL_VERTICES = 1 << 16;
    private static final int VERTEX_ALIGN = 64;
    private static final int VERTEX_BYTES = RegionLayerArena.VERTEX_STRIDE_BYTES;
    /** 6 index de 2 octets pour 4 sommets. */
    private static final int INDEX_BYTES_PER_VERTEX = 3;
    private static final int OFFSET_BYTES = 12;

    private static int support; // 0 = inconnu, 1 = oui, -1 = non
    private static int vbo = -1;
    private static int ebo = -1;
    private static int offsetVbo = -1;
    private static int vao = -1;
    private static int capacity;
    private static int usedVertices;
    private static int usedInstances;
    private static int generation;
    private static boolean anchored;
    private static int anchorX;
    private static int anchorZ;

    private static final FloatBuffer OFFSET = BufferUtils.createFloatBuffer(3);
    private static ByteBuffer commands = newCommandBuffer(256);
    private static int[] current = new int[256 * CMD_INTS];
    private static int[] uploaded = new int[256 * CMD_INTS];
    private static int uploadedCount;
    private static long uploadedOffset = -1L;
    /** Tampon, génération, région et époque de l'anneau au moment de l'envoi. */
    private static final int[] uploadedToken = {-1, -1, -1, -1};

    private TranslucentBatch() {
    }

    static boolean isSupported() {
        if (support == 0) {
            ContextCapabilities caps = GLContext.getCapabilities();
            support = caps != null && caps.OpenGL43 ? 1 : -1;
        }
        return support > 0;
    }

    static void markFailed(Throwable cause) {
        support = -1;
        MashLog.warnOnce("Dessin groupé des blocs transparents", cause);
        destroy();
    }

    static int alignVertices(int vertices) {
        return (vertices + VERTEX_ALIGN - 1) & -VERTEX_ALIGN;
    }

    /** Capacité à utiliser quand les tampons sont pleins, ou -1 si les sections visibles n'y tiendront jamais. */
    static int nextCapacity(int currentCapacity, int visibleVertices) {
        if (visibleVertices > MAX_VERTICES) {
            return -1;
        }
        int next = Math.max(INITIAL_VERTICES, Math.min(MAX_VERTICES, currentCapacity << 1));
        while (next < visibleVertices) {
            next <<= 1;
        }
        return next;
    }

    static void writeCommand(int[] out, int index, int vertexCount, int firstVertex, int instance) {
        int o = index * CMD_INTS;
        out[o] = (vertexCount >>> 2) * 6;
        out[o + 1] = 1;
        out[o + 2] = (firstVertex >>> 2) * 6;
        out[o + 3] = firstVertex;
        out[o + 4] = instance;
    }

    /** Prépare l'origine. À appeler avant {@link #place}. */
    static void updateAnchor(double viewX, double viewZ) {
        if (!anchored || Math.abs(viewX - anchorX) > MAX_ANCHOR_DISTANCE || Math.abs(viewZ - anchorZ) > MAX_ANCHOR_DISTANCE) {
            anchorX = ((int) Math.floor(viewX)) & ~127;
            anchorZ = ((int) Math.floor(viewZ)) & ~127;
            anchored = true;
            reset();
        }
    }

    static float originX(double viewX) {
        return (float) ((double) anchorX - viewX);
    }

    static float originZ(double viewZ) {
        return (float) ((double) anchorZ - viewZ);
    }

    /** Vide les tampons : chaque section visible y sera recopiée à sa prochaine utilisation. */
    private static void reset() {
        generation++;
        usedVertices = 0;
        usedInstances = 0;
    }

    /**
     * Vérifie que toutes les sections visibles tiennent, en agrandissant ou en vidant les tampons si besoin.
     *
     * @param missingVertices  sommets (arrondis) à placer pour les sections absentes des tampons
     * @param missingInstances nombre de sections absentes
     * @param visibleVertices  sommets (arrondis) de toutes les sections visibles
     * @return faux s'il faut utiliser le dessin section par section
     */
    static boolean reserve(int missingVertices, int missingInstances, int visibleVertices, int visibleCount) {
        if (visibleCount > MAX_INSTANCES) {
            return false;
        }
        if (vao > 0 && usedVertices + missingVertices <= capacity && usedInstances + missingInstances <= MAX_INSTANCES) {
            return true;
        }
        int next = vao > 0 && usedVertices + missingVertices <= capacity
                ? capacity
                : nextCapacity(vao > 0 ? capacity : 0, visibleVertices);
        if (next < 0) {
            return false;
        }
        if (vao <= 0 || next != capacity) {
            allocate(next);
        }
        reset();
        return true;
    }

    static boolean isPlaced(Slot slot, int vertexCount) {
        return slot != null && slot.generation == generation && slot.vertexCapacity >= vertexCount;
    }

    private static void allocate(int vertices) {
        destroyBuffers();
        GlStateCache.unbindVertexArray();
        vbo = OpenGlHelper.glGenBuffers();
        ebo = OpenGlHelper.glGenBuffers();
        offsetVbo = OpenGlHelper.glGenBuffers();
        vao = GL30.glGenVertexArrays();
        GlStateCache.bindVertexArray(vao);
        try {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, offsetVbo);
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) MAX_INSTANCES * OFFSET_BYTES, GL15.GL_DYNAMIC_DRAW);
            GL20.glVertexAttribPointer(OFFSET_ATTRIB, 3, GL11.GL_FLOAT, false, OFFSET_BYTES, 0L);
            GL33.glVertexAttribDivisor(OFFSET_ATTRIB, 1);
            GL20.glEnableVertexAttribArray(OFFSET_ATTRIB);

            GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, ebo);
            GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, (long) vertices * INDEX_BYTES_PER_VERTEX, GL15.GL_STATIC_DRAW);

            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferData(OpenGlHelper.GL_ARRAY_BUFFER, (long) vertices * VERTEX_BYTES, GL15.GL_STATIC_DRAW);
            ChunkRegionManager.enableBlockClientStates();
            ChunkRegionManager.setupBlockArrayPointers();
        } finally {
            GlStateCache.unbindVertexArray();
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, 0);
        }
        capacity = vertices;
    }

    /** Place la section dans les tampons communs, ou met à jour ce qui a changé. */
    static void place(Slot slot, int srcVbo, int srcEbo, int vertexCount, int vertexVersion, int indexVersion,
                      int posX, int posY, int posZ) {
        boolean fresh = !isPlaced(slot, vertexCount);
        if (fresh) {
            // Une section qui a grossi garde son numéro d'instance, seul son emplacement change.
            if (slot.generation != generation) {
                slot.instance = usedInstances++;
            }
            slot.generation = generation;
            slot.firstVertex = usedVertices;
            slot.vertexCapacity = alignVertices(vertexCount);
            usedVertices += slot.vertexCapacity;
        }
        if (fresh || slot.vertexVersion != vertexVersion) {
            copy(srcVbo, vbo, (long) slot.firstVertex * VERTEX_BYTES, (long) vertexCount * VERTEX_BYTES);
            slot.vertexVersion = vertexVersion;
        }
        if (fresh || slot.indexVersion != indexVersion) {
            copy(srcEbo, ebo, (long) slot.firstVertex * INDEX_BYTES_PER_VERTEX, (long) vertexCount * INDEX_BYTES_PER_VERTEX);
            slot.indexVersion = indexVersion;
        }
        if (fresh || slot.posX != posX || slot.posY != posY || slot.posZ != posZ) {
            OFFSET.clear();
            OFFSET.put((float) (posX - anchorX)).put((float) posY).put((float) (posZ - anchorZ)).flip();
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, offsetVbo);
            GL15.glBufferSubData(GL31.GL_COPY_WRITE_BUFFER, (long) slot.instance * OFFSET_BYTES, OFFSET);
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
            slot.posX = posX;
            slot.posY = posY;
            slot.posZ = posZ;
        }
    }

    private static void copy(int src, int dst, long dstOffset, long bytes) {
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, src);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, dst);
        GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0L, dstOffset, bytes);
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
        GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
    }

    static void setCommand(int index, Slot slot, int vertexCount) {
        int needed = (index + 1) * CMD_INTS;
        if (current.length < needed) {
            current = java.util.Arrays.copyOf(current, needed * 2);
        }
        writeCommand(current, index, vertexCount, slot.firstVertex, slot.instance);
    }

    /**
     * Dessine les commandes. Le shader du terrain doit être actif et son origine réglée.
     *
     * @return faux si les commandes n'ont pas pu être envoyées : rien n'est dessiné
     */
    static boolean draw(int count) {
        int ints = count * CMD_INTS;
        if (!ChunkRegionManager.isIndirectOffsetValid(uploadedToken) || !sameAsUploaded(ints)) {
            if (commands.capacity() < ints * 4) {
                commands = newCommandBuffer(count * 2);
            }
            commands.clear();
            commands.asIntBuffer().put(current, 0, ints);
            commands.limit(ints * 4);
            uploadedOffset = ChunkRegionManager.uploadIndirectCommandsToRing(commands, count);
            if (uploadedOffset < 0L) {
                uploadedCount = 0;
                return false;
            }
            ChunkRegionManager.captureIndirectToken(uploadedToken);
            if (uploaded.length < ints) {
                uploaded = new int[current.length];
            }
            System.arraycopy(current, 0, uploaded, 0, ints);
            uploadedCount = ints;
        }
        GlStateCache.bindVertexArray(vao);
        try {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, uploadedToken[0]);
            GL43.glMultiDrawElementsIndirect(GL11.GL_TRIANGLES, GL11.GL_UNSIGNED_SHORT, uploadedOffset, count, 0);
        } finally {
            GL15.glBindBuffer(GL40.GL_DRAW_INDIRECT_BUFFER, 0);
            GlStateCache.unbindVertexArray();
            // Les autres dessins du même shader lisent la valeur courante de l'attribut : elle doit rester nulle.
            GL20.glVertexAttrib3f(OFFSET_ATTRIB, 0.0F, 0.0F, 0.0F);
        }
        return true;
    }

    private static boolean sameAsUploaded(int ints) {
        if (uploadedCount != ints) {
            return false;
        }
        for (int i = 0; i < ints; i++) {
            if (current[i] != uploaded[i]) {
                return false;
            }
        }
        return true;
    }

    private static ByteBuffer newCommandBuffer(int count) {
        return ByteBuffer.allocateDirect(count * CMD_INTS * 4).order(ByteOrder.nativeOrder());
    }

    private static void destroyBuffers() {
        vao = GlStateCache.deleteVaoSafe(vao);
        vbo = GlStateCache.deleteBufferSafe(vbo);
        ebo = GlStateCache.deleteBufferSafe(ebo);
        offsetVbo = GlStateCache.deleteBufferSafe(offsetVbo);
        capacity = 0;
    }

    static void destroy() {
        destroyBuffers();
        anchored = false;
        uploadedCount = 0;
        reset();
    }
}
