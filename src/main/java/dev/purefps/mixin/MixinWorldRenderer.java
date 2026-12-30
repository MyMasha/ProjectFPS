package dev.purefps.mixin;

import dev.purefps.config.PureFPSConfig;
import dev.purefps.core.ChunkRegionManager;
import dev.purefps.core.PrimitiveQuadSorter;
import dev.purefps.core.QuadIndexBuffer;
import net.minecraft.client.renderer.WorldRenderer;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.client.renderer.vertex.VertexFormat;
import org.lwjgl.opengl.GL11;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;

/**
 * 1. Tri de sommets translucides 100 % zéro-allocation sur ThreadLocal.
 * 2. Cuisson en place du facteur anti-couture (1.000001f) directement sur les threads ChunkRenderWorker
 *    à la fin de finishDrawing(), supprimant toute copie CPU sur le thread OpenGL principal !
 */
@Mixin(WorldRenderer.class)
public class MixinWorldRenderer {

    @Shadow
    private ByteBuffer byteBuffer;

    @Shadow
    private IntBuffer rawIntBuffer;

    @Shadow
    private FloatBuffer rawFloatBuffer;

    @Shadow
    private int vertexCount;

    @Shadow
    private double xOffset;

    @Shadow
    private double yOffset;

    @Shadow
    private double zOffset;

    @Shadow
    private VertexFormat vertexFormat;

    @Shadow
    private int drawMode;

    @Inject(method = "setVertexState", at = @At("RETURN"))
    private void purefps$internBlockVertexFormat(WorldRenderer.State state, CallbackInfo ci) {
        if (this.vertexFormat != DefaultVertexFormats.BLOCK && DefaultVertexFormats.BLOCK.equals(this.vertexFormat)) {
            this.vertexFormat = DefaultVertexFormats.BLOCK;
        }
    }

    @Inject(method = "sortVertexData", at = @At("HEAD"), cancellable = true)
    private void purefps$fastSortVertexData(float x, float y, float z, CallbackInfo ci) {
        if (PureFPSConfig.enabled && PureFPSConfig.fastWorldVertexSort) {
            if (this.vertexCount <= 0) {
                ci.cancel();
                return;
            }
            if (this.rawIntBuffer == null || this.rawFloatBuffer == null || this.vertexFormat == null) {
                return;
            }
            int intSize = this.vertexFormat.getIntegerSize();
            if (intSize <= 0) {
                return;
            }
            float camX = (float) ((double) x + this.xOffset);
            float camY = (float) ((double) y + this.yOffset);
            float camZ = (float) ((double) z + this.zOffset);
            boolean isBlockFormat = (this.vertexFormat == DefaultVertexFormats.BLOCK);
            if (!isBlockFormat && DefaultVertexFormats.BLOCK.equals(this.vertexFormat)) {
                this.vertexFormat = DefaultVertexFormats.BLOCK;
                isBlockFormat = true;
            }
            if (isBlockFormat
                    && this.drawMode == GL11.GL_QUADS
                    && PureFPSConfig.regionMultiDraw
                    && ChunkRegionManager.isTranslucentIndexSortReadyForWorkers()
                    && this.vertexCount >= 4
                    && (this.vertexCount & 3) == 0
                    && (this.vertexCount >>> 2) <= QuadIndexBuffer.MAX_USHORT_QUADS
                    && ChunkRegionManager.sortTranslucentToPendingIndices(
                            (WorldRenderer) (Object) this,
                            this.rawFloatBuffer,
                            this.vertexCount,
                            intSize,
                            camX,
                            camY,
                            camZ
                    )) {
                ci.cancel();
                return;
            }
            ChunkRegionManager.clearPendingTranslucentIndices((WorldRenderer) (Object) this);
            PrimitiveQuadSorter.sortQuads(
                    this.rawIntBuffer,
                    this.rawFloatBuffer,
                    this.vertexCount,
                    intSize,
                    camX,
                    camY,
                    camZ
            );
            ci.cancel();
        }
    }
}
