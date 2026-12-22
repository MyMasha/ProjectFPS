package dev.purefps.core;

import net.minecraft.client.renderer.OpenGlHelper;
import org.lwjgl.opengl.ARBBufferStorage;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL32;
import org.lwjgl.opengl.GL44;
import org.lwjgl.opengl.GLContext;
import org.lwjgl.opengl.GLSync;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayDeque;
import java.util.Arrays;

/**
 * Ring buffer GPU persistant et cohérent triple-bufférisé (OpenGL 4.4 / GL_ARB_buffer_storage) :
 * - Mappe UNE SEULE FOIS au démarrage (ou lors d'un très rare agrandissement) avec
 *   GL_MAP_WRITE_BIT | GL_MAP_PERSISTENT_BIT | GL_MAP_COHERENT_BIT.
 * - Zéro glMapBufferRange / glUnmapBuffer par flush : élimine le drain synchrone _mesa_glthread_finish()
 *   sous Mesa3D Zink avec mesa_glthread=true.
 * - Synchronisation par fence GL32 uniquement lors du wrap entre les 3 régions (jamais à chaque flush).
 * - Fallback automatique propre vers GL15.glBufferSubData (marshalé async par mesa_glthread)
 *   si GL44/GL_ARB_buffer_storage ou OpenGL 3.2 est indisponible.
 */
public final class PersistentRingBuffer {

    public static final int REGION_COUNT = 3;
    private static final int PERSISTENT_MAP_FLAGS =
            GL30.GL_MAP_WRITE_BIT | GL44.GL_MAP_PERSISTENT_BIT | GL44.GL_MAP_COHERENT_BIT;
    private static final long FENCE_WAIT_SLICE_NS = 10_000_000L; // 10 ms
    private static final int MAX_FENCE_WAIT_SLICES = 100; // 1 s max
    private static final int MAX_RETIRED_BUFFERS = 4;

    private static final class RetiredBuffer {
        final int bufferId;
        final GLSync fence;

        RetiredBuffer(int bufferId, GLSync fence) {
            this.bufferId = bufferId;
            this.fence = fence;
        }
    }

    private final int target;
    private final int initialRegionBytes;
    private final int alignmentBytes;
    private final ArrayDeque<RetiredBuffer> retiredBuffers = new ArrayDeque<RetiredBuffer>(MAX_RETIRED_BUFFERS);
    private final GLSync[] regionFences = new GLSync[REGION_COUNT];
    private final int[] regionEpochs = new int[REGION_COUNT];

    private boolean capsChecked = false;
    private boolean canUsePersistent = false;
    private boolean persistentActive = false;
    private boolean failed = false;

    private int bufferId = -1;
    private int generation = 0;
    private int regionBytes;
    private int regionIndex = 0;
    private int regionWriteOffset = 0;
    private ByteBuffer mappedBuffer = null;

    public PersistentRingBuffer(int target, int initialRegionBytes, int alignmentBytes) {
        this.target = target;
        this.alignmentBytes = Math.max(1, alignmentBytes);
        int aligned = alignUp(Math.max(this.alignmentBytes, initialRegionBytes), this.alignmentBytes);
        if (aligned <= 0) {
            aligned = this.alignmentBytes;
        }
        this.initialRegionBytes = aligned;
        this.regionBytes = aligned;
    }

    public int getBufferId() {
        return this.bufferId;
    }

    public int getGeneration() {
        return this.generation;
    }

    public int getRegionBytes() {
        return this.regionBytes;
    }

    public int getRegionIndex() {
        return this.regionIndex;
    }

    public int getRegionEpoch(int index) {
        if (index < 0 || index >= REGION_COUNT) {
            return -1;
        }
        return this.regionEpochs[index];
    }

    public boolean isPersistent() {
        return this.persistentActive;
    }

    public boolean isFailed() {
        return this.failed;
    }

    public long upload(ByteBuffer src, int byteLen, boolean keepTargetBound) {
        if (src == null || byteLen <= 0 || this.failed) {
            return -1L;
        }
        if (src.remaining() < byteLen) {
            return -1L;
        }
        int alignedLen = alignUp(byteLen, this.alignmentBytes);
        if (alignedLen <= 0) {
            return -1L;
        }

        pollRetiredBuffers(false);

        boolean targetBound = false;
        try {
            if (this.bufferId <= 0) {
                int startRegionBytes = Math.max(this.regionBytes, alignedLen);
                if (!allocateBuffer(startRegionBytes)) {
                    return -1L;
                }
                targetBound = true;
            } else if (alignedLen > this.regionBytes) {
                int newRegionBytes = computeGrownRegionBytes(this.regionBytes, alignedLen);
                if (newRegionBytes <= 0 || !growBuffer(newRegionBytes)) {
                    return -1L;
                }
                targetBound = true;
            }

            if (this.persistentActive && this.mappedBuffer != null) {
                long byteOffset = uploadPersistent(src, byteLen, alignedLen);
                if (byteOffset >= 0L) {
                    if (keepTargetBound && !targetBound) {
                        bindTarget(this.bufferId);
                        targetBound = true;
                    } else if (!keepTargetBound && targetBound) {
                        bindTarget(0);
                        targetBound = false;
                    }
                    return byteOffset;
                }
                // Si la copie persistante échoue de manière inattendue, bascule proprement en fallback subData
                retireCurrentBuffer();
                this.canUsePersistent = false;
                if (!allocateBuffer(Math.max(this.regionBytes, alignedLen))) {
                    return -1L;
                }
                targetBound = true;
            }

            if (!targetBound) {
                bindTarget(this.bufferId);
                targetBound = true;
            }
            long byteOffset = uploadSubData(src, byteLen, alignedLen);
            if (!keepTargetBound && targetBound) {
                bindTarget(0);
                targetBound = false;
            }
            return byteOffset;
        } catch (RuntimeException | Error t) {
            if (targetBound) {
                safeUnbindTarget();
            }
            if (t instanceof VirtualMachineError) {
                throw (VirtualMachineError) t;
            }
            this.failed = true;
            return -1L;
        }
    }

    private long uploadPersistent(ByteBuffer src, int byteLen, int alignedLen) {
        if (this.regionWriteOffset > this.regionBytes - alignedLen) {
            advanceRegionWithFence();
        }
        long byteOffset = (long) this.regionIndex * (long) this.regionBytes + (long) this.regionWriteOffset;
        if (byteOffset < 0L || byteOffset + (long) byteLen > (long) this.mappedBuffer.capacity()) {
            return -1L;
        }

        int savedPos = src.position();
        int savedLimit = src.limit();
        if (savedLimit - savedPos > byteLen) {
            src.limit(savedPos + byteLen);
        }
        try {
            this.mappedBuffer.limit(this.mappedBuffer.capacity());
            this.mappedBuffer.position((int) byteOffset);
            this.mappedBuffer.put(src);
        } finally {
            src.limit(savedLimit);
            src.position(savedPos);
        }

        this.regionWriteOffset += alignedLen;
        return byteOffset;
    }

    private long uploadSubData(ByteBuffer src, int byteLen, int alignedLen) {
        if (this.regionWriteOffset > this.regionBytes - alignedLen) {
            // Orphaning asynchrone uniquement au wrap (zéro glMapBufferRange / glUnmapBuffer)
            GL15.glBufferData(this.target, this.regionBytes, GL15.GL_STREAM_DRAW);
            this.regionWriteOffset = 0;
        }
        long byteOffset = (long) this.regionWriteOffset;
        int savedPos = src.position();
        int savedLimit = src.limit();
        if (savedLimit - savedPos > byteLen) {
            src.limit(savedPos + byteLen);
        }
        try {
            GL15.glBufferSubData(this.target, byteOffset, src);
        } finally {
            src.limit(savedLimit);
            src.position(savedPos);
        }
        this.regionWriteOffset += alignedLen;
        return byteOffset;
    }

    private void advanceRegionWithFence() {
        GLSync oldCurrentFence = this.regionFences[this.regionIndex];
        if (oldCurrentFence != null) {
            deleteFenceSafe(oldCurrentFence);
        }
        this.regionFences[this.regionIndex] = createFenceSafe();

        this.regionIndex = (this.regionIndex + 1) % REGION_COUNT;
        this.regionWriteOffset = 0;
        this.regionEpochs[this.regionIndex]++;

        GLSync nextFence = this.regionFences[this.regionIndex];
        if (nextFence != null) {
            this.regionFences[this.regionIndex] = null;
            waitFenceSafe(nextFence);
            deleteFenceSafe(nextFence);
        }
    }

    private boolean growBuffer(int newRegionBytes) {
        retireCurrentBuffer();
        return allocateBuffer(newRegionBytes);
    }

    private boolean allocateBuffer(int targetRegionBytes) {
        if (!this.capsChecked) {
            this.capsChecked = true;
            try {
                ContextCapabilities caps = GLContext.getCapabilities();
                this.canUsePersistent = caps != null
                        && caps.OpenGL30
                        && caps.OpenGL32
                        && (caps.OpenGL44 || caps.GL_ARB_buffer_storage);
            } catch (Exception | LinkageError ignored) {
                this.canUsePersistent = false;
            }
        }

        int newId = OpenGlHelper.glGenBuffers();
        if (newId <= 0) {
            this.failed = true;
            return false;
        }

        bindTarget(newId);

        if (this.canUsePersistent) {
            long totalBytesLong = (long) targetRegionBytes * (long) REGION_COUNT;
            if (totalBytesLong > 0L && totalBytesLong <= Integer.MAX_VALUE) {
                try {
                    ContextCapabilities caps = GLContext.getCapabilities();
                    if (caps != null && caps.OpenGL44) {
                        GL44.glBufferStorage(this.target, totalBytesLong, PERSISTENT_MAP_FLAGS);
                    } else {
                        ARBBufferStorage.glBufferStorage(this.target, totalBytesLong, PERSISTENT_MAP_FLAGS);
                    }
                    ByteBuffer mapped = GL30.glMapBufferRange(
                            this.target, 0L, totalBytesLong, PERSISTENT_MAP_FLAGS, null
                    );
                    if (mapped != null && mapped.capacity() >= (int) totalBytesLong) {
                        mapped.order(ByteOrder.nativeOrder());
                        this.bufferId = newId;
                        this.generation++;
                        this.regionBytes = targetRegionBytes;
                        this.regionIndex = 0;
                        this.regionWriteOffset = 0;
                        this.mappedBuffer = mapped;
                        this.persistentActive = true;
                        Arrays.fill(this.regionEpochs, 0);
                        clearRegionFences();
                        return true;
                    }
                } catch (Exception | LinkageError ignored) {
                    // Fallback ci-dessous vers glBufferSubData
                }
                // Si glBufferStorage a été créé mais le map a échoué, on recrée un buffer mutable propre
                safeUnbindTarget();
                GlStateCache.deleteBufferSafe(newId);
                this.canUsePersistent = false;
                newId = OpenGlHelper.glGenBuffers();
                if (newId <= 0) {
                    this.failed = true;
                    return false;
                }
                bindTarget(newId);
            } else {
                this.canUsePersistent = false;
            }
        }

        // Fallback propre : GL_STREAM_DRAW + glBufferSubData (100 % async sous mesa_glthread)
        GL15.glBufferData(this.target, targetRegionBytes, GL15.GL_STREAM_DRAW);
        this.bufferId = newId;
        this.generation++;
        this.regionBytes = targetRegionBytes;
        this.regionIndex = 0;
        this.regionWriteOffset = 0;
        this.mappedBuffer = null;
        this.persistentActive = false;
        Arrays.fill(this.regionEpochs, 0);
        clearRegionFences();
        return true;
    }

    private void retireCurrentBuffer() {
        int oldId = this.bufferId;
        boolean wasPersistent = this.persistentActive;
        this.bufferId = -1;
        this.mappedBuffer = null;
        this.persistentActive = false;
        this.regionIndex = 0;
        this.regionWriteOffset = 0;
        clearRegionFences();

        if (oldId <= 0) {
            return;
        }
        if (wasPersistent) {
            GLSync fence = createFenceSafe();
            if (fence != null) {
                while (this.retiredBuffers.size() >= MAX_RETIRED_BUFFERS) {
                    RetiredBuffer oldest = this.retiredBuffers.pollFirst();
                    if (oldest != null) {
                        waitFenceSafe(oldest.fence);
                        deleteFenceSafe(oldest.fence);
                        GlStateCache.deleteBufferSafe(oldest.bufferId);
                    }
                }
                this.retiredBuffers.addLast(new RetiredBuffer(oldId, fence));
                return;
            }
        }
        GlStateCache.deleteBufferSafe(oldId);
    }

    private void pollRetiredBuffers(boolean forceDeleteAll) {
        if (this.retiredBuffers.isEmpty()) {
            return;
        }
        while (!this.retiredBuffers.isEmpty()) {
            RetiredBuffer head = this.retiredBuffers.peekFirst();
            if (head == null) {
                this.retiredBuffers.pollFirst();
                continue;
            }
            if (!forceDeleteAll && head.fence != null) {
                int res = GL32.glClientWaitSync(head.fence, 0, 0L);
                if (res != GL32.GL_ALREADY_SIGNALED
                        && res != GL32.GL_CONDITION_SATISFIED
                        && res != GL32.GL_WAIT_FAILED) {
                    break;
                }
            }
            this.retiredBuffers.pollFirst();
            deleteFenceSafe(head.fence);
            GlStateCache.deleteBufferSafe(head.bufferId);
        }
    }

    private void clearRegionFences() {
        for (int i = 0; i < REGION_COUNT; i++) {
            GLSync fence = this.regionFences[i];
            if (fence != null) {
                this.regionFences[i] = null;
                deleteFenceSafe(fence);
            }
        }
    }

    private int computeGrownRegionBytes(int currentBytes, int requiredBytes) {
        long maxRegion = this.canUsePersistent ? (Integer.MAX_VALUE / REGION_COUNT) : Integer.MAX_VALUE;
        long doubled = (long) currentBytes << 1;
        long target = Math.max(doubled, (long) requiredBytes);
        int aligned = alignUp((int) Math.min(target, maxRegion), this.alignmentBytes);
        if (aligned < requiredBytes || (long) aligned > maxRegion) {
            // Si le triple-buffering dépasserait 2 Go, bascule en fallback simple
            if (this.canUsePersistent && requiredBytes <= Integer.MAX_VALUE) {
                this.canUsePersistent = false;
                return alignUp(requiredBytes, this.alignmentBytes);
            }
            return -1;
        }
        return aligned;
    }

    private void bindTarget(int id) {
        if (this.target == GL15.GL_ARRAY_BUFFER) {
            OpenGlHelper.glBindBuffer(OpenGlHelper.GL_ARRAY_BUFFER, id);
        } else {
            GL15.glBindBuffer(this.target, id);
        }
    }

    private void safeUnbindTarget() {
        try {
            bindTarget(0);
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static GLSync createFenceSafe() {
        try {
            return GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        } catch (Exception | LinkageError ignored) {
            return null;
        }
    }

    private static void waitFenceSafe(GLSync fence) {
        if (fence == null) {
            return;
        }
        try {
            // Poll rapide sans GL_SYNC_FLUSH_COMMANDS_BIT : évite un flush forcé sous Zink si la fence est déjà signalée
            int fastStatus = GL32.glClientWaitSync(fence, 0, 0L);
            if (fastStatus == GL32.GL_ALREADY_SIGNALED
                    || fastStatus == GL32.GL_CONDITION_SATISFIED
                    || fastStatus == GL32.GL_WAIT_FAILED) {
                return;
            }
            for (int i = 0; i < MAX_FENCE_WAIT_SLICES; i++) {
                int status = GL32.glClientWaitSync(fence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, FENCE_WAIT_SLICE_NS);
                if (status == GL32.GL_ALREADY_SIGNALED
                        || status == GL32.GL_CONDITION_SATISFIED
                        || status == GL32.GL_WAIT_FAILED) {
                    return;
                }
            }
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static void deleteFenceSafe(GLSync fence) {
        if (fence == null) {
            return;
        }
        try {
            GL32.glDeleteSync(fence);
        } catch (Exception | LinkageError ignored) {
        }
    }

    private static int alignUp(int value, int alignment) {
        if (value <= 0) {
            return 0;
        }
        if (alignment <= 1) {
            return value;
        }
        int rem = value % alignment;
        if (rem == 0) {
            return value;
        }
        long aligned = (long) value + (long) (alignment - rem);
        return aligned > Integer.MAX_VALUE ? -1 : (int) aligned;
    }

    public void destroy() {
        clearRegionFences();
        pollRetiredBuffers(true);
        this.mappedBuffer = null;
        this.persistentActive = false;
        this.bufferId = GlStateCache.deleteBufferSafe(this.bufferId);
        this.generation++;
        this.regionBytes = this.initialRegionBytes;
        this.regionIndex = 0;
        this.regionWriteOffset = 0;
        Arrays.fill(this.regionEpochs, 0);
        this.capsChecked = false;
        this.canUsePersistent = false;
        this.failed = false;
    }
}
