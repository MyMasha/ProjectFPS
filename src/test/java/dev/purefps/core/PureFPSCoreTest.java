package dev.purefps.core;

import dev.purefps.client.CpsTracker;
import dev.purefps.config.PureFPSConfig;
import dev.purefps.config.PureFPSProfile;
import net.minecraft.util.BlockPos;
import net.minecraft.util.EnumFacing;
import org.junit.Test;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.BitSet;
import java.util.Locale;
import java.util.Random;
import java.util.Set;

import static org.junit.Assert.*;

public class PureFPSCoreTest {

    @Test
    public void testPrimitiveQuadSorterDescendingOrder() {
        int quadCount = 64;
        int vertexIntSize = 7;
        int quadIntStride = vertexIntSize * 4;
        ByteBuffer bb = ByteBuffer.allocateDirect(quadCount * quadIntStride * 4).order(ByteOrder.nativeOrder());
        IntBuffer ib = bb.asIntBuffer();
        FloatBuffer fb = bb.asFloatBuffer();

        for (int i = 0; i < quadCount; i++) {
            int base = i * quadIntStride;
            for (int v = 0; v < 4; v++) {
                int vBase = base + v * vertexIntSize;
                fb.put(vBase, 0.0f);
                fb.put(vBase + 1, 0.0f);
                fb.put(vBase + 2, (float) i);
                ib.put(vBase + 3, 1000 + i);
            }
        }

        PrimitiveQuadSorter.sortQuads(ib, fb, quadCount * 4, vertexIntSize, 0.0f, 0.0f, 0.0f);

        for (int i = 0; i < quadCount; i++) {
            int expectedZ = (quadCount - 1) - i;
            int base = i * quadIntStride;
            assertEquals((float) expectedZ, fb.get(base + 2), 1e-5f);
            assertEquals(1000 + expectedZ, ib.get(base + 3));
        }
    }

    @Test
    public void testFastVisGraphBFS() {
        BitSet emptyChunk = new BitSet(4096);
        Set<EnumFacing> faces = FastVisGraphBFS.floodFill(emptyChunk, 0);
        assertEquals(6, faces.size());

        BitSet walledChunk = new BitSet(4096);
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                int idx = 8 | (y << 8) | (z << 4);
                walledChunk.set(idx, true);
            }
        }
        Set<EnumFacing> westSideFaces = FastVisGraphBFS.floodFill(walledChunk, 0);
        assertTrue(westSideFaces.contains(EnumFacing.WEST));
        assertTrue(westSideFaces.contains(EnumFacing.UP));
        assertTrue(westSideFaces.contains(EnumFacing.DOWN));
        assertTrue(westSideFaces.contains(EnumFacing.NORTH));
        assertTrue(westSideFaces.contains(EnumFacing.SOUTH));
        assertFalse("EAST face must be occluded by solid wall at x=8", westSideFaces.contains(EnumFacing.EAST));
    }

    @Test
    public void testFastFontFormatLookupWidthCacheAndDinnerbone() {
        String alphabet = "0123456789abcdefklmnor";
        for (char c = 0; c < 256; c++) {
            int expected = alphabet.indexOf(String.valueOf(c).toLowerCase(Locale.ENGLISH).charAt(0));
            assertEquals("Mismatch for char code " + (int) c, expected, FastFontCaches.lookupFormatIndex(c));
        }

        FastFontCaches.WidthCache cache = new FastFontCaches.WidthCache();
        assertEquals(-1, cache.get("ScoreboardLine1"));
        cache.put("ScoreboardLine1", 84);
        cache.put("§aFPS: 1250", 62);
        assertEquals(84, cache.get("ScoreboardLine1"));
        assertEquals(62, cache.get("§aFPS: 1250"));
        cache.clear();
        assertEquals(-1, cache.get("ScoreboardLine1"));

        assertNull(FastFontCaches.resolveDinnerboneToken(null));
        assertEquals("", FastFontCaches.resolveDinnerboneToken(""));
        assertEquals("", FastFontCaches.resolveDinnerboneToken("§b[MVP§c+§b] Technoblade"));
        assertEquals("", FastFontCaches.resolveDinnerboneToken("§e§lCLIQUEZ POUR JOUER"));
        assertEquals("", FastFontCaches.resolveDinnerboneToken("DinnerboneExtra"));
        assertEquals("", FastFontCaches.resolveDinnerboneToken("Grumm2"));
        assertEquals("Dinnerbone", FastFontCaches.resolveDinnerboneToken("Dinnerbone"));
        assertEquals("Dinnerbone", FastFontCaches.resolveDinnerboneToken("§a§lDinnerbone§r"));
        assertEquals("Grumm", FastFontCaches.resolveDinnerboneToken("Grumm"));
        assertEquals("Grumm", FastFontCaches.resolveDinnerboneToken("§6Gr§eumm§r"));
    }

    @Test
    public void testProfilesFpsBalancedQualityAndCustomDetection() {
        PureFPSConfig.applyProfile(PureFPSProfile.FPS, false);
        assertEquals(PureFPSProfile.FPS, PureFPSConfig.activeProfile);
        assertEquals(48, PureFPSConfig.maxEntityRenderDistance);
        assertEquals(250, PureFPSConfig.maxParticlesPerLayer);
        assertTrue(PureFPSConfig.skipClientSkylightUpdates);
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.FPS, PureFPSConfig.activeProfile);

        PureFPSConfig.applyProfile(PureFPSProfile.QUALITY, false);
        assertEquals(PureFPSProfile.QUALITY, PureFPSConfig.activeProfile);
        assertFalse(PureFPSConfig.entityOcclusionCulling);
        assertFalse(PureFPSConfig.fastDroppedItems);
        assertEquals(4000, PureFPSConfig.maxParticlesPerLayer);
        assertTrue("Lossless skull cache stays enabled in QUALITY", PureFPSConfig.fastSkullRendering);
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.QUALITY, PureFPSConfig.activeProfile);

        // Modification manuelle -> bascule automatiquement sur CUSTOM
        PureFPSConfig.maxParticlesPerLayer = 500;
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.CUSTOM, PureFPSConfig.activeProfile);

        // Retour au profil par défaut BALANCED
        PureFPSConfig.applyProfile(PureFPSProfile.BALANCED, false);
        assertEquals(PureFPSProfile.BALANCED, PureFPSConfig.activeProfile);
        assertEquals(64, PureFPSConfig.maxEntityRenderDistance);
        assertEquals(1000, PureFPSConfig.maxParticlesPerLayer);
        assertTrue(PureFPSConfig.regionMultiDraw);
        assertTrue(PureFPSConfig.asyncSkinUploadPacing);
        assertTrue(PureFPSConfig.fastScoreboard);
    }

    @Test
    public void testFreeRangeAllocatorCoalescingAndTailTrim() {
        assertEquals(0, FreeRangeAllocator.alignVertices(0));
        assertEquals(64, FreeRangeAllocator.alignVertices(1));
        assertEquals(64, FreeRangeAllocator.alignVertices(64));
        assertEquals(128, FreeRangeAllocator.alignVertices(65));

        FreeRangeAllocator alloc = new FreeRangeAllocator();
        int a = alloc.allocate(64);   // [0..64)
        int b = alloc.allocate(128);  // [64..192)
        int c = alloc.allocate(64);   // [192..256)
        int d = alloc.allocate(64);   // [256..320)
        assertEquals(0, a);
        assertEquals(64, b);
        assertEquals(192, c);
        assertEquals(256, d);
        assertEquals(320, alloc.getHighWaterMark());
        assertEquals(4, alloc.getLiveAllocations());

        // Libération de B puis C -> fusion gauche/droite en [64..256)
        alloc.free(b, 128);
        assertEquals(1, alloc.getFreeBlockCount());
        alloc.free(c, 64);
        assertEquals(1, alloc.getFreeBlockCount());

        // Réallocation partielle first-fit de 64 sommets -> prend [64..128), laisse [128..256) libre
        int e = alloc.allocate(64);
        assertEquals(64, e);
        assertEquals(1, alloc.getFreeBlockCount());

        // Libération de D (fin de tampon [256..320)) -> fusionne avec [128..256) et réduit highWaterMark à 128 !
        alloc.free(d, 64);
        assertEquals(128, alloc.getHighWaterMark());
        assertEquals(0, alloc.getFreeBlockCount());

        // Libération des deux derniers blocs -> retour à 0
        alloc.free(e, 64);
        alloc.free(a, 64);
        assertEquals(0, alloc.getLiveAllocations());
        assertEquals(0, alloc.getHighWaterMark());
        assertEquals(0, alloc.getFreeBlockCount());
    }

    @Test
    public void testRegionKeyPackingAndVertexTransform() {
        long kPos0 = ChunkRegionManager.packRegionLayerKey(16, 32, 0);
        long kPos0SameRegion = ChunkRegionManager.packRegionLayerKey(112, 112, 0);
        long kNextRegionX = ChunkRegionManager.packRegionLayerKey(128, 32, 0);
        long kPos1 = ChunkRegionManager.packRegionLayerKey(16, 32, 1);
        long kNeg = ChunkRegionManager.packRegionLayerKey(-16, -32, 0);

        assertEquals(kPos0, kPos0SameRegion);
        assertNotEquals(kPos0, kNextRegionX);
        assertNotEquals(kPos0, kPos1);
        assertNotEquals(kPos0, kNeg);

        int vertexCount = 4;
        ByteBuffer src = ByteBuffer.allocateDirect(vertexCount * 28).order(ByteOrder.nativeOrder());
        ByteBuffer dst = ByteBuffer.allocateDirect(vertexCount * 28).order(ByteOrder.nativeOrder());
        IntBuffer srcInts = src.asIntBuffer();

        for (int v = 0; v < vertexCount; v++) {
            int base = v * 7;
            srcInts.put(base, Float.floatToRawIntBits(16.0f));
            srcInts.put(base + 1, Float.floatToRawIntBits(8.0f));
            srcInts.put(base + 2, Float.floatToRawIntBits(0.0f));
            srcInts.put(base + 3, 0xFFAA5511);
            srcInts.put(base + 4, Float.floatToRawIntBits(0.5f));
            srcInts.put(base + 5, Float.floatToRawIntBits(0.25f));
            srcInts.put(base + 6, 0x00F000F0);
        }

        ChunkRegionManager.transformBlockVertices(src, vertexCount, 128.0f, 64.0f, 240.0f, dst);
        assertEquals(vertexCount * 28, dst.limit());

        IntBuffer dstInts = dst.asIntBuffer();
        float expectedX = (16.0f - 8.0f) * 1.000001f + 8.0f + 128.0f;
        float expectedY = (8.0f - 8.0f) * 1.000001f + 8.0f + 64.0f;
        float expectedZ = (0.0f - 8.0f) * 1.000001f + 8.0f + 240.0f;

        for (int v = 0; v < vertexCount; v++) {
            int base = v * 7;
            assertEquals(expectedX, Float.intBitsToFloat(dstInts.get(base)), 1e-5f);
            assertEquals(expectedY, Float.intBitsToFloat(dstInts.get(base + 1)), 1e-5f);
            assertEquals(expectedZ, Float.intBitsToFloat(dstInts.get(base + 2)), 1e-5f);
            assertEquals(0xFFAA5511, dstInts.get(base + 3));
            assertEquals(0.5f, Float.intBitsToFloat(dstInts.get(base + 4)), 1e-6f);
            assertEquals(0.25f, Float.intBitsToFloat(dstInts.get(base + 5)), 1e-6f);
            assertEquals(0x00F000F0, dstInts.get(base + 6));
        }

        // Test de non-régression : réutilisation du même tampon dst (limit réduit à 4*28=112)
        // pour un second upload plus grand (32 sommets = 896 octets) sans IndexOutOfBoundsException !
        int largerCount = 32;
        ByteBuffer srcLarge = ByteBuffer.allocateDirect(largerCount * 28).order(ByteOrder.nativeOrder());
        ByteBuffer sharedStaging = ByteBuffer.allocateDirect(4096).order(ByteOrder.nativeOrder());
        ChunkRegionManager.transformBlockVertices(src, vertexCount, 0.0f, 0.0f, 0.0f, sharedStaging);
        assertEquals(vertexCount * 28, sharedStaging.limit());

        for (int v = 0; v < largerCount; v++) {
            int off = v * 28;
            srcLarge.putFloat(off, 4.0f);
            srcLarge.putFloat(off + 4, 8.0f);
            srcLarge.putFloat(off + 8, 12.0f);
            srcLarge.putInt(off + 12, 0xFF112233);
            srcLarge.putFloat(off + 16, 0.75f);
            srcLarge.putFloat(off + 20, 0.125f);
            srcLarge.putInt(off + 24, 0x00E000E0);
        }
        srcLarge.limit(largerCount * 28);

        ChunkRegionManager.transformBlockVertices(srcLarge, largerCount, 16.0f, 32.0f, 48.0f, sharedStaging);
        assertEquals(0, sharedStaging.position());
        assertEquals(largerCount * 28, sharedStaging.limit());
        assertEquals((4.0f - 8.0f) * 1.000001f + 8.0f + 16.0f, sharedStaging.getFloat((largerCount - 1) * 28), 1e-5f);
        assertEquals(0xFF112233, sharedStaging.getInt((largerCount - 1) * 28 + 12));
        assertEquals(0x00E000E0, sharedStaging.getInt((largerCount - 1) * 28 + 24));
    }

    @Test
    public void testGpuUploadBudgetCapsAndReset() {
        GpuUploadBudget.resetFrame();
        assertTrue(GpuUploadBudget.tryAcquireSkinUpload(true));
        assertFalse("In-world skin upload must cap at 1/frame", GpuUploadBudget.tryAcquireSkinUpload(true));

        GpuUploadBudget.resetFrame();
        for (int i = 0; i < 4; i++) {
            assertTrue(GpuUploadBudget.tryAcquireSkinUpload(false));
        }
        assertFalse("Menu skin upload must cap at 4/frame", GpuUploadBudget.tryAcquireSkinUpload(false));

        for (int i = 0; i < 16; i++) {
            assertTrue(GpuUploadBudget.tryAcquireRaymarch());
        }
        assertFalse("Raymarch budget must cap at 16/frame", GpuUploadBudget.tryAcquireRaymarch());

        GpuUploadBudget.resetFrame();
        assertTrue(GpuUploadBudget.tryAcquireSkinUpload(true));
        assertTrue(GpuUploadBudget.tryAcquireRaymarch());
    }

    @Test
    public void testBlockPosPoolAndLightmapStateCache() {
        BlockPos origin = new BlockPos(100, 64, -200);
        BlockPos[] generated = new BlockPos[16];
        for (int i = 0; i < 16; i++) {
            EnumFacing f = WorldLookupCaches.FACINGS[i % 6];
            generated[i] = WorldLookupCaches.offset(origin, f);
        }
        for (int i = 0; i < 16; i++) {
            EnumFacing f = WorldLookupCaches.FACINGS[i % 6];
            assertEquals(100 + f.getFrontOffsetX(), generated[i].getX());
            assertEquals(64 + f.getFrontOffsetY(), generated[i].getY());
            assertEquals(-200 + f.getFrontOffsetZ(), generated[i].getZ());
        }

        BlockPos direct = WorldLookupCaches.acquirePos(-42, 70, 999);
        assertEquals(-42, direct.getX());
        assertEquals(70, direct.getY());
        assertEquals(999, direct.getZ());

        GlStateCache.invalidateLightmap();
        assertFalse(GlStateCache.checkAndUpdateLightmap(240.0f, 240.0f));
        assertTrue(GlStateCache.checkAndUpdateLightmap(240.0f, 240.0f));
        assertFalse(GlStateCache.checkAndUpdateLightmap(120.0f, 240.0f));
        GlStateCache.invalidateLightmap();
        assertFalse(GlStateCache.checkAndUpdateLightmap(120.0f, 240.0f));
    }

    @Test
    public void testBiomeKeyPackingUniqueness() {
        long k1 = FastBiomeColors.packKey(-512, 0, 1024, FastBiomeColors.MODE_GRASS);
        long k2 = FastBiomeColors.packKey(-512, 0, 1024, FastBiomeColors.MODE_FOLIAGE);
        long k3 = FastBiomeColors.packKey(-511, 0, 1024, FastBiomeColors.MODE_GRASS);
        long k4 = FastBiomeColors.packKey(-512, 85, 1024, FastBiomeColors.MODE_GRASS);
        assertNotEquals(k1, k2);
        assertNotEquals(k1, k3);
        assertNotEquals(k1, k4);
    }

    @Test
    public void testFrustumPVertexEquivalenceWithEightCorners() {
        Random rng = new Random(0x5EED300L);
        for (int trial = 0; trial < 500; trial++) {
            double x0 = (rng.nextDouble() - 0.5D) * 200.0D;
            double y0 = (rng.nextDouble() - 0.5D) * 200.0D;
            double z0 = (rng.nextDouble() - 0.5D) * 200.0D;
            double minX = x0;
            double minY = y0;
            double minZ = z0;
            double maxX = x0 + 0.1D + rng.nextDouble() * 16.0D;
            double maxY = y0 + 0.1D + rng.nextDouble() * 16.0D;
            double maxZ = z0 + 0.1D + rng.nextDouble() * 16.0D;

            double[][] planes = new double[6][4];
            for (int p = 0; p < 6; p++) {
                planes[p][0] = (rng.nextDouble() - 0.5D) * 4.0D;
                planes[p][1] = (rng.nextDouble() - 0.5D) * 4.0D;
                planes[p][2] = (rng.nextDouble() - 0.5D) * 4.0D;
                planes[p][3] = (rng.nextDouble() - 0.5D) * 300.0D;
            }

            boolean vanillaRef = eightCornerFrustumReference(minX, minY, minZ, maxX, maxY, maxZ, planes);
            boolean pVertex = FboBlitHelper.isBoxInFrustumPVertex(
                    minX, minY, minZ, maxX, maxY, maxZ,
                    planes[0][0], planes[0][1], planes[0][2], planes[0][3],
                    planes[1][0], planes[1][1], planes[1][2], planes[1][3],
                    planes[2][0], planes[2][1], planes[2][2], planes[2][3],
                    planes[3][0], planes[3][1], planes[3][2], planes[3][3],
                    planes[4][0], planes[4][1], planes[4][2], planes[4][3],
                    planes[5][0], planes[5][1], planes[5][2], planes[5][3]
            );
            assertEquals("Mismatch at trial " + trial, vanillaRef, pVertex);
        }
    }

    private static boolean eightCornerFrustumReference(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ,
            double[][] f
    ) {
        for (int i = 0; i < 6; i++) {
            double px = f[i][0];
            double py = f[i][1];
            double pz = f[i][2];
            double pw = f[i][3];
            if (px * minX + py * minY + pz * minZ + pw <= 0.0D
                    && px * maxX + py * minY + pz * minZ + pw <= 0.0D
                    && px * minX + py * maxY + pz * minZ + pw <= 0.0D
                    && px * maxX + py * maxY + pz * minZ + pw <= 0.0D
                    && px * minX + py * minY + pz * maxZ + pw <= 0.0D
                    && px * maxX + py * minY + pz * maxZ + pw <= 0.0D
                    && px * minX + py * maxY + pz * maxZ + pw <= 0.0D
                    && px * maxX + py * maxY + pz * maxZ + pw <= 0.0D) {
                return false;
            }
        }
        return true;
    }

    @Test
    public void testCpsTrackerSlidingWindowAndRingWrap() {
        CpsTracker.reset();
        assertEquals(0, CpsTracker.getLeftCps(5000L));
        assertEquals(0, CpsTracker.getRightCps(5000L));

        CpsTracker.recordLeftClick(4000L);  // pile à 1000ms -> expiré à t=5000 (ts <= cutoff)
        CpsTracker.recordLeftClick(4001L);  // actif
        CpsTracker.recordLeftClick(4500L);  // actif
        CpsTracker.recordLeftClick(5000L);  // actif
        CpsTracker.recordRightClick(4800L); // actif
        assertEquals(3, CpsTracker.getLeftCps(5000L));
        assertEquals(1, CpsTracker.getRightCps(5000L));
        assertEquals(0, CpsTracker.getLeftCps(6001L));

        // Saturation et tour complet de l'anneau (> 128 clics)
        CpsTracker.reset();
        for (int i = 0; i < 150; i++) {
            CpsTracker.recordLeftClick(10_000L + i * 5L);
        }
        long latest = 10_000L + 149L * 5L; // 10_745L -> tous dans la dernière seconde, plafonné à 128
        assertEquals(128, CpsTracker.getLeftCps(latest));
        CpsTracker.reset();
    }

    @Test
    public void testPureClientV3ConfigDefaults() {
        PureFPSConfig.applyProfile(PureFPSProfile.BALANCED, false);
        assertTrue(PureFPSConfig.disableGlErrorChecks);
        assertTrue(PureFPSConfig.hardwareRegionVao);
        assertTrue(PureFPSConfig.lazyTerrainSetup);
        assertTrue(PureFPSConfig.limitDistantGlint);
        assertTrue(PureFPSConfig.fastItemRender);
        assertTrue(PureFPSConfig.skipVoidFogLoop);
        assertTrue(PureFPSConfig.fastFboBlit);
        assertTrue(PureFPSConfig.fastFrustumPVertex);
        assertTrue(PureFPSConfig.fastNametags);
        assertTrue(PureFPSConfig.hudEnabled);
        assertTrue(PureFPSConfig.smoothClientFont);
        assertTrue(PureFPSConfig.toggleSprint);
        assertTrue(PureFPSConfig.zoomEnabled);
        assertTrue(PureFPSConfig.fullbright);
    }

    @Test
    public void testSmoothFontAtlasBakingAndWhiteRgbFringeFix() {
        dev.purefps.client.ui.SmoothFontRenderer font = dev.purefps.client.ui.SmoothFontRenderer.body();
        java.awt.image.BufferedImage img = font.bakeAtlasImage();
        assertEquals(1024, img.getWidth());
        assertEquals(1024, img.getHeight());
        assertEquals(0x00FFFFFF, img.getRGB(0, 0) & 0x00FFFFFF);
        assertEquals(0x00FFFFFF, img.getRGB(16, 16) & 0x00FFFFFF);
        float w = font.getStringWidth("Équilibré \u2022 500 FPS");
        assertTrue("Expected positive string width, got " + w, w > 40.0f);
        assertTrue(font.getHeight() > 6.0f);
    }

    @Test
    public void testQuadIndexBufferUshortAndUintConversion() {
        assertEquals(0, QuadIndexBuffer.quadVertexCountToIndexCount(0));
        assertEquals(6, QuadIndexBuffer.quadVertexCountToIndexCount(4));
        assertEquals(98304, QuadIndexBuffer.quadVertexCountToIndexCount(65536));

        java.nio.ShortBuffer sb = ByteBuffer.allocateDirect(QuadIndexBuffer.MAX_USHORT_QUADS * 6 * 2)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer();
        QuadIndexBuffer.fillUshortIndices(sb, QuadIndexBuffer.MAX_USHORT_QUADS);
        assertEquals(0, sb.position());
        assertEquals(QuadIndexBuffer.MAX_USHORT_QUADS * 6, sb.limit());

        // Premier quad : {0, 1, 2, 2, 3, 0}
        assertEquals(0, sb.get(0) & 0xFFFF);
        assertEquals(1, sb.get(1) & 0xFFFF);
        assertEquals(2, sb.get(2) & 0xFFFF);
        assertEquals(2, sb.get(3) & 0xFFFF);
        assertEquals(3, sb.get(4) & 0xFFFF);
        assertEquals(0, sb.get(5) & 0xFFFF);

        // Dernier quad USHORT (quad 16383 -> sommets non signés 65532..65535)
        int lastOff = (QuadIndexBuffer.MAX_USHORT_QUADS - 1) * 6;
        assertEquals(65532, sb.get(lastOff) & 0xFFFF);
        assertEquals(65533, sb.get(lastOff + 1) & 0xFFFF);
        assertEquals(65534, sb.get(lastOff + 2) & 0xFFFF);
        assertEquals(65534, sb.get(lastOff + 3) & 0xFFFF);
        assertEquals(65535, sb.get(lastOff + 4) & 0xFFFF);
        assertEquals(65532, sb.get(lastOff + 5) & 0xFFFF);

        // Tampon UINT (> 65536 sommets)
        int quadCountUint = 20000;
        IntBuffer ib = ByteBuffer.allocateDirect(quadCountUint * 6 * 4)
                .order(ByteOrder.nativeOrder())
                .asIntBuffer();
        QuadIndexBuffer.fillUintIndices(ib, quadCountUint);
        int lastUintOff = (quadCountUint - 1) * 6;
        int expectedBase = (quadCountUint - 1) * 4;
        assertEquals(expectedBase, ib.get(lastUintOff));
        assertEquals(expectedBase + 1, ib.get(lastUintOff + 1));
        assertEquals(expectedBase + 2, ib.get(lastUintOff + 2));
        assertEquals(expectedBase + 2, ib.get(lastUintOff + 3));
        assertEquals(expectedBase + 3, ib.get(lastUintOff + 4));
        assertEquals(expectedBase, ib.get(lastUintOff + 5));
    }

    @Test
    public void testStaticAntiSeamMatrixAndChunkStaging() {
        FloatBuffer fb = ByteBuffer.allocateDirect(16 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        ChunkRegionManager.fillStaticAntiSeamMatrix(fb);
        assertEquals(0, fb.position());
        assertEquals(16, fb.limit());

        float s = ChunkRegionManager.ANTI_SEAM_SCALE;
        // En OpenGL : translate(-8,-8,-8) * scale(s,s,s) * translate(8,8,8) applique à un point X :
        // X' = (X + 8) * s - 8  (car OpenGL post-multiplie : M = T(-8) * S(s) * T(8) -> t = 8*s - 8)
        float expectedT = 8.0F * s - 8.0F;
        assertEquals(s, fb.get(0), 1e-7f);
        assertEquals(s, fb.get(5), 1e-7f);
        assertEquals(s, fb.get(10), 1e-7f);
        assertEquals(expectedT, fb.get(12), 1e-7f);
        assertEquals(expectedT, fb.get(13), 1e-7f);
        assertEquals(expectedT, fb.get(14), 1e-7f);
        assertEquals(1.0F, fb.get(15), 1e-7f);

        ByteBuffer rawVerts = ByteBuffer.allocateDirect(4 * 28).order(ByteOrder.nativeOrder());
        for (int v = 0; v < 4; v++) {
            int off = v * 28;
            rawVerts.putFloat(off, 8.0F);
            rawVerts.putFloat(off + 4, 16.0F);
            rawVerts.putFloat(off + 8, 0.0F);
            rawVerts.putInt(off + 12, 0xFFFFFFFF);
            rawVerts.putFloat(off + 16, 0.25F);
            rawVerts.putFloat(off + 20, 0.75F);
            rawVerts.putInt(off + 24, 0x00F000F0);
        }
        ByteBuffer staged = ChunkRegionManager.prepareChunkAntiSeamBuffer(rawVerts, 4);
        assertEquals(4 * 28, staged.limit());
        assertEquals(8.0F, staged.getFloat(0), 1e-6f);
        assertEquals((16.0F - 8.0F) * s + 8.0F, staged.getFloat(4), 1e-5f);
        assertEquals((0.0F - 8.0F) * s + 8.0F, staged.getFloat(8), 1e-5f);
    }

    @Test
    public void testFastArmorCacheVanillaTable() {
        String[] expectedNames = {"leather", "chainmail", "iron", "gold", "diamond"};
        for (int ord = 0; ord < expectedNames.length; ord++) {
            String n = expectedNames[ord];
            assertEquals(
                    "minecraft:textures/models/armor/" + n + "_layer_1.png",
                    FastArmorCache.lookupByOrdinalForTest(ord, false, false).toString()
            );
            assertEquals(
                    "minecraft:textures/models/armor/" + n + "_layer_1_overlay.png",
                    FastArmorCache.lookupByOrdinalForTest(ord, false, true).toString()
            );
            assertEquals(
                    "minecraft:textures/models/armor/" + n + "_layer_2.png",
                    FastArmorCache.lookupByOrdinalForTest(ord, true, false).toString()
            );
            assertEquals(
                    "minecraft:textures/models/armor/" + n + "_layer_2_overlay.png",
                    FastArmorCache.lookupByOrdinalForTest(ord, true, true).toString()
            );
        }
        assertNull(FastArmorCache.lookupByOrdinalForTest(-1, false, false));
        assertNull(FastArmorCache.lookupByOrdinalForTest(5, false, false));
    }

    @Test
    public void testNewEntityItemFramePlayerAndSignProfileFlags() {
        PureFPSConfig.applyProfile(PureFPSProfile.FPS, false);
        assertTrue(PureFPSConfig.fastBakedItemModels);
        assertTrue(PureFPSConfig.fastItemFrames);
        assertEquals(36, PureFPSConfig.maxItemFrameDistance);
        assertTrue(PureFPSConfig.fastPlayerRendering);
        assertTrue(PureFPSConfig.fastSignText);
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.FPS, PureFPSConfig.activeProfile);

        PureFPSConfig.maxItemFrameDistance = 64;
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.CUSTOM, PureFPSConfig.activeProfile);

        PureFPSConfig.applyProfile(PureFPSProfile.QUALITY, false);
        assertTrue(PureFPSConfig.fastBakedItemModels);
        assertTrue(PureFPSConfig.fastItemFrames);
        assertEquals(96, PureFPSConfig.maxItemFrameDistance);
        assertFalse(PureFPSConfig.fastPlayerRendering);
        assertFalse(PureFPSConfig.fastSignText);
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.QUALITY, PureFPSConfig.activeProfile);

        PureFPSConfig.applyProfile(PureFPSProfile.BALANCED, false);
        assertEquals(48, PureFPSConfig.maxItemFrameDistance);
        assertTrue(PureFPSConfig.fastPlayerRendering);
        assertTrue(PureFPSConfig.fastSignText);
        PureFPSConfig.refreshProfileAfterManualEdit();
        assertEquals(PureFPSProfile.BALANCED, PureFPSConfig.activeProfile);
    }

    @Test
    public void testSeamlessLaunchTransitionHandoffAndEmergenceFade() throws Exception {
        File tmpMc = new File(System.getProperty("java.io.tmpdir"), "purefps_seamless_test_" + System.nanoTime());
        File cfgDir = new File(tmpMc, "config");
        assertTrue(cfgDir.mkdirs());
        File handoff = new File(cfgDir, ".purefps_handoff");
        File ready = new File(cfgDir, ".purefps_menu_ready");

        try {
            // 1. Jeton expiré (> 120s) -> ignoré et supprimé proprement
            assertTrue(handoff.createNewFile());
            long now = 1_000_000_000L;
            assertTrue(handoff.setLastModified(now - 300_000L));
            SeamlessLaunchTransition.resetForTest();
            assertFalse(SeamlessLaunchTransition.evaluateHandoffActivation(false, tmpMc, now));
            assertFalse(handoff.exists());

            // 2. Jeton frais -> active la transition sans couture
            assertTrue(handoff.createNewFile());
            long freshNow = System.currentTimeMillis();
            SeamlessLaunchTransition.resetForTest();
            assertTrue(SeamlessLaunchTransition.evaluateHandoffActivation(false, tmpMc, freshNow));
            assertTrue(SeamlessLaunchTransition.isActive());

            // Frame 1 : écran 100 % noir (255), pas encore de signal au Launcher
            assertEquals(255, SeamlessLaunchTransition.computeMenuCurtainAlphaAt(tmpMc, freshNow));
            assertFalse(ready.exists());

            // Frame 2 : signal .purefps_menu_ready écrit + .purefps_handoff consommé + début du fondu (255)
            assertEquals(255, SeamlessLaunchTransition.computeMenuCurtainAlphaAt(tmpMc, freshNow + 16L));
            assertTrue(ready.isFile());
            assertFalse(handoff.exists());

            // Milieu de l'émergence (~325 ms sur 650 ms -> ease-out cubique ~ (0.5)^3 * 255 = 32)
            int midAlpha = SeamlessLaunchTransition.computeMenuCurtainAlphaAt(tmpMc, freshNow + 16L + 325L);
            assertTrue(midAlpha > 20 && midAlpha < 50);

            // Fin de l'émergence (>= 650 ms) -> alpha = 0 et court-circuit définitif
            assertEquals(0, SeamlessLaunchTransition.computeMenuCurtainAlphaAt(tmpMc, freshNow + 16L + 700L));
            assertEquals(0, SeamlessLaunchTransition.computeMenuCurtainAlphaAt(tmpMc, freshNow + 16L + 2000L));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            new File(cfgDir, SeamlessLaunchTransition.DISPLAY_READY_FILE_NAME).delete();
            //noinspection ResultOfMethodCallIgnored
            ready.delete();
            //noinspection ResultOfMethodCallIgnored
            handoff.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDir.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpMc.delete();
            SeamlessLaunchTransition.resetForTest();
        }
    }

    @Test
    public void testBlackHoleEmergenceTimelineAndSplashSuppression() throws Exception {
        File tmpMc = new File(System.getProperty("java.io.tmpdir"), "purefps_bh_splash_test_" + System.nanoTime());
        File cfgDir = new File(tmpMc, "config");
        File splash = new File(cfgDir, "splash.properties");
        try {
            // 1. Configuration automatique du thread dédié Forge SplashProgress en fond noir #000000 (100 FPS sans freeze)
            SeamlessLaunchTransition.ensureForgeSplashConfiguredDark(tmpMc);
            assertTrue(splash.isFile());
            java.util.Properties props = new java.util.Properties();
            try (java.io.FileInputStream fis = new java.io.FileInputStream(splash)) {
                props.load(fis);
            }
            assertEquals("false", props.getProperty("enabled"));
            assertEquals("0x000000", props.getProperty("background"));

            // 2. Émergence fluide depuis #000000 pur (0.0 -> 1.0 sur 2150 ms à 240 FPS dans GuiPureMainMenu)
            BlackHoleEmergenceRenderer.resetForBoot();
            float s0 = BlackHoleEmergenceRenderer.computeEmergenceProgress(0.0F, -1L);
            float mStart = BlackHoleEmergenceRenderer.computeEmergenceProgress(0.0F, 0L);
            float mEarly = BlackHoleEmergenceRenderer.computeEmergenceProgress(0.0F, 500L);
            float mMid = BlackHoleEmergenceRenderer.computeEmergenceProgress(0.0F, 1550L);
            float mEnd = BlackHoleEmergenceRenderer.computeEmergenceProgress(0.0F, 2200L);

            assertEquals(0.0F, s0, 1e-5F);
            assertEquals(0.0F, mStart, 1e-5F);
            assertTrue(mEarly > 0.10F && mEarly < 0.35F);
            assertTrue(mMid > 0.75F && mMid < 1.0F);
            assertEquals(1.0F, mEnd, 1e-5F);
            assertFalse(BlackHoleEmergenceRenderer.isBootEmergenceComplete());

            assertEquals(0.0F, BlackHoleEmergenceRenderer.computeCameraUiAlpha(0.50F), 1e-5F);
            float uiMid = BlackHoleEmergenceRenderer.computeCameraUiAlpha(mMid);
            assertTrue(uiMid > 0.35F && uiMid < 1.0F);
            assertEquals(1.0F, BlackHoleEmergenceRenderer.computeCameraUiAlpha(mEnd), 1e-5F);
        } finally {
            //noinspection ResultOfMethodCallIgnored
            splash.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDir.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpMc.delete();
            BlackHoleEmergenceRenderer.resetForBoot();
        }
    }

    @Test
    public void testMashModules200CountAndSettingsRoundTrip() {
        File tmpMc = new File(System.getProperty("java.io.tmpdir"), "mashclient_mods_test_" + System.nanoTime());
        File cfgDir = new File(tmpMc, "config");
        File modsJson = new File(cfgDir, "mashclient_modules.json");
        try {
            dev.purefps.module.MashModules.init(tmpMc);
            java.util.List<dev.purefps.module.MashModule> all = dev.purefps.module.MashModules.getAll();
            java.util.List<dev.purefps.module.MashModule> huds = dev.purefps.module.MashModules.getHudModules();

            assertEquals("MashClient must expose exactly 168 modules (66 HUD + 102 real non-HUD)", 168, all.size());
            assertEquals("MashClient must expose 66 draggable HUD widgets", 66, huds.size());
            assertEquals("MashClient must expose 102 real non-HUD modules", 102, all.size() - huds.size());

            // Vérification des sous-paramètres clés demandés (Curseur, FOV PvP de base, Molette Zoom)
            assertNotNull(dev.purefps.module.MashModules.MOD_CROSSHAIR.findSetting("shape"));
            assertNotNull(dev.purefps.module.MashModules.MOD_CROSSHAIR.findSetting("gap"));
            dev.purefps.module.MashSetting.NumberSetting baseFov =
                    (dev.purefps.module.MashSetting.NumberSetting) dev.purefps.module.MashModules.MOD_PVP_FOV.findSetting("base_fov");
            dev.purefps.module.MashSetting.BooleanSetting scrollZoom =
                    (dev.purefps.module.MashSetting.BooleanSetting) dev.purefps.module.MashModules.MOD_ZOOM.findSetting("scroll_zoom");
            assertNotNull(baseFov);
            assertNotNull(scrollZoom);

            dev.purefps.module.MashModule fpsHud = dev.purefps.module.MashModules.getById("hud_fps");
            assertNotNull(fpsHud);
            fpsHud.setHudPos(242.5F, 118.0F);
            baseFov.set(103.0F);
            scrollZoom.set(false);
            dev.purefps.module.MashModules.MOD_CROSSHAIR.setEnabled(true);

            dev.purefps.module.MashModules.saveNow();
            assertTrue(modsJson.isFile());

            // Mutation temporaire en mémoire puis rechargement depuis mashclient_modules.json
            fpsHud.setHudPos(10.0F, 10.0F);
            baseFov.set(70.0F);
            scrollZoom.set(true);
            dev.purefps.module.MashModules.MOD_CROSSHAIR.setEnabled(false);

            dev.purefps.module.MashModules.loadNow();
            assertEquals(242.5F, fpsHud.getHudX(), 0.01F);
            assertEquals(118.0F, fpsHud.getHudY(), 0.01F);
            assertEquals(103.0F, baseFov.get(), 0.01F);
            assertFalse(scrollZoom.get());
            assertTrue(dev.purefps.module.MashModules.MOD_CROSSHAIR.isEnabled());
        } finally {
            //noinspection ResultOfMethodCallIgnored
            modsJson.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDir.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpMc.delete();
        }
    }

    @Test
    public void testHudSnapEngineMagneticGlueAndAxisLock() {
        java.util.List<dev.purefps.module.HudSnapEngine.Box> others = java.util.Collections.singletonList(
                new dev.purefps.module.HudSnapEngine.Box("hud_fps", 100.0F, 80.0F, 70.0F, 20.0F)
        );

        // 1. Collage direct bord-à-bord (le bord gauche à x=172.5 se colle exactement au bord droit x=170.0 de hud_fps)
        dev.purefps.module.HudSnapEngine.SnapResult glueSnap = dev.purefps.module.HudSnapEngine.computeSnap(
                "hud_cps",
                171.2F,
                81.5F,
                64.0F,
                20.0F,
                150.0F,
                60.0F,
                false,
                960.0F,
                540.0F,
                others,
                dev.purefps.module.HudSnapEngine.DEFAULT_SNAP_RADIUS
        );
        assertEquals(170.0F, glueSnap.x, 0.01F);
        assertEquals(80.0F, glueSnap.y, 0.01F);
        assertTrue(glueSnap.hasVerticalGuide);
        assertTrue(glueSnap.hasHorizontalGuide);

        // 2. Alignement sur l'axe central de l'écran (960 / 2 = 480 -> x = 480 - 40 = 440)
        dev.purefps.module.HudSnapEngine.SnapResult centerSnap = dev.purefps.module.HudSnapEngine.computeSnap(
                "hud_ping",
                442.0F,
                200.0F,
                80.0F,
                20.0F,
                300.0F,
                200.0F,
                false,
                960.0F,
                540.0F,
                others,
                dev.purefps.module.HudSnapEngine.DEFAULT_SNAP_RADIUS
        );
        assertEquals(440.0F, centerSnap.x, 0.01F);
        assertTrue(centerSnap.hasVerticalGuide);
        assertEquals(480.0F, centerSnap.verticalLineX, 0.01F);

        // 3. Verrouillage d'axe strict avec Shift maintenu (déplacement horizontal pur -> Y figé à dragOriginY)
        dev.purefps.module.HudSnapEngine.SnapResult shiftAxis = dev.purefps.module.HudSnapEngine.computeSnap(
                "hud_coords",
                310.0F,
                148.0F,
                90.0F,
                22.0F,
                220.0F,
                135.0F,
                true,
                960.0F,
                540.0F,
                others,
                dev.purefps.module.HudSnapEngine.DEFAULT_SNAP_RADIUS
        );
        assertEquals(135.0F, shiftAxis.y, 0.01F);
        assertTrue(shiftAxis.hasHorizontalGuide);
    }

    @Test
    public void testBilingualEnglishModuleSearchAndDesktopFonts() throws Exception {
        java.io.File tempDir = java.nio.file.Files.createTempDirectory("mashclient_en_test").toFile();
        tempDir.deleteOnExit();
        dev.purefps.module.MashModules.init(tempDir);

        java.util.List<dev.purefps.module.MashModule> all = dev.purefps.module.MashModules.getAll();
        assertEquals(168, all.size());
        assertEquals(168, dev.purefps.module.MashEnglishCatalog.getAllEntries().size());
        for (dev.purefps.module.MashModule mod : all) {
            dev.purefps.module.MashEnglishCatalog.Entry entry = dev.purefps.module.MashEnglishCatalog.lookup(mod.getId());
            assertNotNull("Catalogue anglais manquant pour " + mod.getId(), entry);
            assertFalse("Nom anglais vide pour " + mod.getId(), mod.getEnglishName().trim().isEmpty());
        }

        String[][] expectedTopMatches = {
                {"Armor Status", "hud_armor"},
                {"armour status", "hud_armor"},
                {"FPS Counter", "hud_fps"},
                {"Custom Crosshair", "pvp_crosshair"},
                {"croshair", "pvp_crosshair"},
                {"No Hurt Cam", "pvp_no_hurtcam"},
                {"hurtcam", "pvp_no_hurtcam"},
                {"hurt cam", "pvp_no_hurtcam"},
                {"Time Changer", "vis_time_changer"},
                {"timechanger", "vis_time_changer"},
                {"Toggle Sprint", "pvp_toggle_sprint"},
                {"togglesprint", "pvp_toggle_sprint"},
                {"Freelook", "pvp_freelook"},
                {"perspective mod", "pvp_freelook"},
                {"Block Outline", "vis_block_overlay"},
                {"Item Physics", "vis_item_physics"},
                {"UHC Overlay", "hyp_uhc_overlay"},
                {"AutoGG", "hyp_autogg"},
                {"auto gg", "hyp_autogg"},
                {"Entity Culling", "eng_entity_culling"},
                {"Keystrokes", "hud_keystrokes"},
                {"Potion Effects", "hud_potions"},
                {"Coordinates", "hud_coords"},
                {"Zoom", "pvp_zoom"},
                {"FOV Changer", "pvp_fov"},
                {"Custom Mouse Pointer", "vis_custom_pointer"},
                {"custom cursor", "vis_custom_pointer"},
                {"musi", "hud_music"},
                {"Music", "hud_music"},
                {"spotify", "hud_music"},
                {"lyrics", "hud_music"}
        };

        for (String[] pair : expectedTopMatches) {
            String query = pair[0];
            String expectedId = pair[1];
            java.util.List<dev.purefps.module.MashModule> results = dev.purefps.module.MashModules.filter(
                    dev.purefps.module.MashCategory.ALL,
                    false,
                    false,
                    query
            );
            assertFalse("Aucun résultat pour la requête anglaise '" + query + "'", results.isEmpty());
            assertEquals("Mauvais premier résultat pour '" + query + "'", expectedId, results.get(0).getId());
        }

        // Vérification du bake headless des nouvelles polices UI Desktop (incluant ▶ et ♥)
        assertNotNull(dev.purefps.client.ui.SmoothFontRenderer.uiHero().bakeAtlasImage());
        assertNotNull(dev.purefps.client.ui.SmoothFontRenderer.uiCardTitle().bakeAtlasImage());
        assertTrue(dev.purefps.client.ui.SmoothFontRenderer.uiCardTitle().getStringWidth("\u25B6 REJOINDRE HYPIXEL") > 40.0F);
        assertTrue(dev.purefps.client.ui.SmoothFontRenderer.uiBody().getStringWidth("10.0 \u2665") > 15.0F);
    }

    @Test
    public void testMashAudioAndLogoAssets42() throws Exception {
        byte[] emergencePcm = dev.purefps.client.audio.MashAudioEngine.synthBlackHoleEmergence();
        assertNotNull(emergencePcm);
        assertTrue("PCM émergence Trou Noir trop court", emergencePcm.length > 400_000);
        assertEquals("Alignement stéréo 16-bit attendu (4 octets/frame)", 0, emergencePcm.length % 4);

        boolean hasSignal = false;
        for (int i = 0; i < emergencePcm.length; i += 64) {
            if (emergencePcm[i] != 0 || emergencePcm[i + 1] != 0) {
                hasSignal = true;
                break;
            }
        }
        assertTrue("Signal PCM muet", hasSignal);

        java.awt.image.BufferedImage mark = javax.imageio.ImageIO.read(
                PureFPSCoreTest.class.getResourceAsStream("/assets/purefps/textures/gui/mash_mark.png")
        );
        assertNotNull("mash_mark.png introuvable", mark);
        assertEquals(128, mark.getWidth());
        assertEquals(128, mark.getHeight());

        java.awt.image.BufferedImage icon16 = javax.imageio.ImageIO.read(
                PureFPSCoreTest.class.getResourceAsStream("/assets/purefps/textures/gui/mash_icon_16.png")
        );
        assertNotNull("mash_icon_16.png introuvable", icon16);
        assertEquals(16, icon16.getWidth());
        assertEquals(16, icon16.getHeight());

        java.awt.image.BufferedImage icon32 = javax.imageio.ImageIO.read(
                PureFPSCoreTest.class.getResourceAsStream("/assets/purefps/textures/gui/mash_icon_32.png")
        );
        assertNotNull("mash_icon_32.png introuvable", icon32);
        assertEquals(32, icon32.getWidth());
        assertEquals(32, icon32.getHeight());

        java.io.File tempDir = java.nio.file.Files.createTempDirectory("purefps-v42-test").toFile();
        tempDir.deleteOnExit();
        dev.purefps.module.MashModules.init(tempDir);
        for (dev.purefps.module.MashModule mod : dev.purefps.module.MashModules.getAll()) {
            String combined = mod.getName() + " " + mod.getDescription();
            assertFalse("Terme Singularity résiduel sur " + mod.getId(), combined.contains("Singularity"));
            assertFalse("Glyphe dingbat risquant un carré blanc sur " + mod.getId(),
                    combined.indexOf('\u25B6') >= 0 || combined.indexOf('\u2665') >= 0 || combined.indexOf('\u2605') >= 0);
        }
    }

    @Test
    public void testIslandCoreCullerFullyBuriedAndSealedCaveUnloading() {
        IslandCoreCuller.Context ctx = IslandCoreCuller.currentContext();
        try {
            long[] opaque = new long[64];
            long[] outwardOpen = new long[64];
            java.util.Arrays.fill(opaque, -1L);

            // 1. Section 100% enfouie au coeur d'une île BedWars -> 100% déchargée (fullyBuried = true)
            IslandCoreCuller.analyzeBitsets(opaque, outwardOpen, false, false, ctx);
            assertTrue("Fully buried island core must unload 100% of geometry", ctx.fullyBuried);
            assertTrue(ctx.active);

            // 2. Île avec surface supérieure à l'air libre (ly=15 non-opaque) + grotte interne scellée (7..9, 7..9, 7..9)
            for (int lz = 0; lz < 16; lz++) {
                for (int lx = 0; lx < 16; lx++) {
                    int airTop = IslandCoreCuller.packLocal(lx, 15, lz);
                    opaque[airTop >>> 6] &= ~(1L << (airTop & 63));
                    outwardOpen[airTop >>> 6] |= (1L << (airTop & 63));
                }
            }
            for (int ly = 7; ly <= 9; ly++) {
                for (int lz = 7; lz <= 9; lz++) {
                    for (int lx = 7; lx <= 9; lx++) {
                        int caveIdx = IslandCoreCuller.packLocal(lx, ly, lz);
                        opaque[caveIdx >>> 6] &= ~(1L << (caveIdx & 63));
                    }
                }
            }

            ctx.baseX = 0;
            ctx.baseY = 64;
            ctx.baseZ = 0;
            IslandCoreCuller.analyzeBitsets(opaque, outwardOpen, false, false, ctx);
            assertFalse(ctx.fullyBuried);
            assertTrue(ctx.active);

            assertTrue("Top surface crust must remain visible", ctx.isBlockVisibleFromExterior(8, 14, 8));
            assertTrue("Top UP face must remain visible", IslandCoreCuller.isFaceVisible(8, 78, 8, EnumFacing.UP));
            assertFalse("Top crust DOWN face into solid core must be culled", IslandCoreCuller.isFaceVisible(8, 78, 8, EnumFacing.DOWN));

            assertFalse("Deep core block must be unloaded", ctx.isBlockVisibleFromExterior(8, 10, 8));
            assertFalse("Sealed cave floor must be unloaded", ctx.isBlockVisibleFromExterior(8, 6, 8));
            assertFalse("Sealed cave UP face must be culled", IslandCoreCuller.isFaceVisible(8, 70, 8, EnumFacing.UP));
        } finally {
            IslandCoreCuller.clearCurrentThread();
        }
    }

    @Test
    public void testSmartChunkUpdateSchedulerBakeOncePlayerRadiusAndDynamicExplosionUnfreeze() {
        SmartChunkUpdateScheduler.clear();
        PureFPSProfile prevProfile = PureFPSConfig.activeProfile;
        try {
            long now = System.currentTimeMillis();

            // 1. Deux joueurs en (0, 0) et (-10, 8) : seule la grille 3x3 autour de chaque joueur est active
            SmartChunkUpdateScheduler.setActivePlayersForTest(new int[]{0, -10}, new int[]{0, 8}, 2);
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(0, 4, 0, now));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(1, 4, -1, now));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(-9, 5, 9, now));
            assertFalse("Chunk à 2 chunks du joueur sans explosion doit être gelé",
                    SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(2, 4, 0, now));
            assertFalse("Chunk distant (20, 4, 20) doit être strictement gelé",
                    SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(20, 4, 20, now));

            // 2. Modification serveur de bloc à distance (ex: pont ou lit cassé à (320, 64, 320)) -> dégel 0 ms + voisins
            SmartChunkUpdateScheduler.markDynamicBlockChange(320, 64, 320, true);
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(20, 4, 20, now));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(21, 4, 20, now));
            assertFalse("Re-gel automatique après expiration du TTL de modification",
                    SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(20, 4, 20, now + 20_000L));

            // 3. Fireball / TNT en vol (markDestructiveEntityActivity) + Explosion S27 à 600 blocs
            SmartChunkUpdateScheduler.markDestructiveEntityActivity(480.5D, 72.0D, -160.5D);
            assertTrue("Fireball/TNT distante doit dégeler son chunk et ses voisins",
                    SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(30, 4, -11, now));

            java.util.List<net.minecraft.util.BlockPos> crater = java.util.Arrays.asList(
                    new net.minecraft.util.BlockPos(640, 65, 640),
                    new net.minecraft.util.BlockPos(657, 65, 640)
            );
            SmartChunkUpdateScheduler.markExplosion(640.0D, 65.0D, 640.0D, 4.0F, crater);
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(40, 4, 40, now));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(41, 4, 40, now));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(42, 4, 40, now));

            // 4. Grâce de couture initiale à la réception réseau d'une colonne S21/S26, puis gel définitif
            SmartChunkUpdateScheduler.markChunkColumnLoaded(-25, 35);
            long graceNow = System.currentTimeMillis();
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(-25, 3, 35, graceNow));
            assertTrue(SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(-24, 3, 35, graceNow));
            assertFalse("Une fois la couture initiale terminée, la colonne distante est gelée",
                    SmartChunkUpdateScheduler.shouldRebuildCompiledSubchunk(-25, 3, 35, graceNow + 5_000L));

            // 5. Filtrage notifyLightSet : gel intégral hors joueur ±1 (sauf explosion/modif), cooldown en zone active
            PureFPSConfig.applyProfile(PureFPSProfile.BALANCED, false);
            assertFalse("Aucune recompilation lumineuse sur un chunk distant gelé",
                    SmartChunkUpdateScheduler.shouldAllowLightRebuild(800, 64, 800, now));
            assertTrue("Explosion distante autorise la mise à jour lumineuse du cratère",
                    SmartChunkUpdateScheduler.shouldAllowLightRebuild(640, 65, 640, now));
            assertTrue("Premier recalcul lumineux autorisé dans le chunk du joueur (0, 0)",
                    SmartChunkUpdateScheduler.shouldAllowLightRebuild(8, 64, 8, now));
            assertFalse("Cooldown anti-spam lumineux dans le chunk du joueur",
                    SmartChunkUpdateScheduler.shouldAllowLightRebuild(8, 64, 8, now + 400L));

            PureFPSConfig.applyProfile(PureFPSProfile.FPS, false);
            assertFalse("Profil FPS coupe le recalcul lumineux passif même proche si aucun bloc n'est modifié",
                    SmartChunkUpdateScheduler.shouldAllowLightRebuild(8, 64, 8, now + 5_000L));
        } finally {
            PureFPSConfig.applyProfile(
                    prevProfile != null && prevProfile != PureFPSProfile.CUSTOM ? prevProfile : PureFPSProfile.BALANCED,
                    false
            );
            SmartChunkUpdateScheduler.clear();
        }
    }

    @Test
    public void testTntTimerBedWarsAndVanillaCountdownAndColors() {
        // Vanilla 80 ticks = 4.00s
        assertEquals(4.00F, TntTimerRenderer.computeRemainingSeconds(80, 0, 0.0F, 0, false), 1e-4F);
        assertEquals(2.00F, TntTimerRenderer.computeRemainingSeconds(40, 40, 0.0F, 0, false), 1e-4F);
        assertEquals("4.00s", TntTimerRenderer.formatSeconds(4.00F));
        assertEquals("0.05s", TntTimerRenderer.formatSeconds(0.05F));

        // Hypixel BedWars 52 ticks (serveur envoie fuse=80 au spawn puis explose à 52 ticks = 2.60s)
        assertEquals(2.60F, TntTimerRenderer.computeRemainingSeconds(80, 0, 0.0F, 0, true), 1e-4F);
        assertEquals(0.00F, TntTimerRenderer.computeRemainingSeconds(28, 52, 0.0F, 0, true), 1e-4F);
        assertEquals(2.60F, TntTimerRenderer.resolveMaxFuseSeconds(80, 0, 0, true), 1e-4F);
        assertEquals(4.00F, TntTimerRenderer.resolveMaxFuseSeconds(80, 0, 1, true), 1e-4F);

        // Dégradé de couleur dynamique
        assertEquals(0xFF34D399, TntTimerRenderer.computeFuseColor(3.50F, 4.00F, true));
        assertEquals(0xFFFBBF24, TntTimerRenderer.computeFuseColor(2.00F, 4.00F, true));
        assertEquals(0xFFFB923C, TntTimerRenderer.computeFuseColor(1.00F, 4.00F, true));
        assertEquals(0xFFF87171, TntTimerRenderer.computeFuseColor(0.30F, 4.00F, true));
        assertEquals(0xFFF4F6FA, TntTimerRenderer.computeFuseColor(0.30F, 4.00F, false));
    }

    @Test
    public void testBlackHoleMenuAmbientSoundAndCleanCopywriting44() throws Exception {
        byte[] loopPcm = dev.purefps.client.audio.MashAudioEngine.synthBlackHoleAmbientLoop();
        assertNotNull(loopPcm);
        assertEquals(44100 * 6 * 4, loopPcm.length);

        boolean nonZero = false;
        for (int i = 0; i < loopPcm.length; i += 128) {
            if (loopPcm[i] != 0 || loopPcm[i + 1] != 0) {
                nonZero = true;
                break;
            }
        }
        assertTrue("Boucle ambiante trou noir muette", nonZero);

        java.io.File tempDir = java.nio.file.Files.createTempDirectory("purefps-v44-copy").toFile();
        tempDir.deleteOnExit();
        PureFPSConfig.blackHoleMenuSound = true;
        dev.purefps.module.MashModules.init(tempDir);

        dev.purefps.module.MashModule mainMenuMod = dev.purefps.module.MashModules.getById("wld_custom_main_menu");
        assertNotNull(mainMenuMod);
        dev.purefps.module.MashSetting.BooleanSetting bhSoundSet =
                (dev.purefps.module.MashSetting.BooleanSetting) mainMenuMod.findSetting("black_hole_sound");
        assertNotNull(bhSoundSet);
        assertTrue(bhSoundSet.get());
        bhSoundSet.set(false);
        assertFalse(PureFPSConfig.blackHoleMenuSound);
        bhSoundSet.set(true);
        assertTrue(PureFPSConfig.blackHoleMenuSound);

        dev.purefps.module.MashModule tntMod = dev.purefps.module.MashModules.getById("vis_tnt_timer");
        assertNotNull(tntMod);
        assertNotNull(tntMod.findSetting("color_code"));
        assertNotNull(tntMod.findSetting("fuse_mode"));

        for (dev.purefps.module.MashModule mod : dev.purefps.module.MashModules.getAll()) {
            String combined = mod.getName() + " " + mod.getDescription();
            assertFalse("Point d'exclamation résiduel sur " + mod.getId(), combined.contains("!"));
            assertFalse("Suffixe ' Pro' artificiel résiduel sur " + mod.getId(), mod.getName().endsWith(" Pro"));
            assertFalse("Jargon IA 'Obsidienne'/'Cinétique' sur " + mod.getId(),
                    combined.contains("Obsidienne") || combined.contains("Cinétique"));
        }
    }

    @Test
    public void testMenuCursorRendererSdfAndNativeCursorDefault() throws Exception {
        java.io.File tempDir = java.nio.file.Files.createTempDirectory("purefps-v444-cursor").toFile();
        tempDir.deleteOnExit();
        PureFPSConfig.enabled = true;
        dev.purefps.module.MashModules.init(tempDir);

        assertNull("Ancien module vis_menu_cursor ne doit plus écraser le curseur OS natif",
                dev.purefps.module.MashModules.getById("vis_menu_cursor"));
        dev.purefps.module.MashModule cursorMod = dev.purefps.module.MashModules.getById("vis_custom_pointer");
        assertNotNull("vis_custom_pointer doit être enregistré", cursorMod);
        assertFalse("vis_custom_pointer doit être désactivé par défaut pour préserver le curseur Windows natif",
                cursorMod.isEnabled());
        assertFalse(dev.purefps.module.MashFlags.menuCursorEnabled);
        assertFalse(MenuCursorRenderer.isCustomPointerModuleActive());

        // Activation manuelle optionnelle par l'utilisateur
        cursorMod.setEnabled(true);
        assertTrue(dev.purefps.module.MashFlags.menuCursorEnabled);
        assertTrue(MenuCursorRenderer.isCustomPointerModuleActive());
        cursorMod.setEnabled(false);
        assertFalse(MenuCursorRenderer.isCustomPointerModuleActive());
        assertEquals(0, dev.purefps.module.MashFlags.menuCursorStyle);

        for (int style = 0; style <= 2; style++) {
            assertTrue("Intérieur flèche style " + style + " doit avoir SDF < 0",
                    MenuCursorRenderer.evaluateCursorSdf(3.0F, 9.0F, style) < -0.5F);
            assertTrue("Coin éloigné style " + style + " doit avoir SDF > 15",
                    MenuCursorRenderer.evaluateCursorSdf(35.0F, 35.0F, style) > 15.0F);

            byte[] rgba = MenuCursorRenderer.rasterizeSupersampledCursorRgba(style, 0xFFFFFFFF, 0xFF0A0D14, true);
            assertEquals(64 * 64 * 4, rgba.length);

            int insideIdx = ((8 + 9) * 64 + (8 + 3)) * 4;
            assertEquals(255, rgba[insideIdx] & 0xFF);
            assertEquals(255, rgba[insideIdx + 1] & 0xFF);
            assertEquals(255, rgba[insideIdx + 2] & 0xFF);
            assertEquals(255, rgba[insideIdx + 3] & 0xFF);

            int cornerIdx = (63 * 64 + 63) * 4;
            assertEquals(0, rgba[cornerIdx + 3] & 0xFF);
        }

        // Style 3 (Croix centrée sur 32, 32)
        assertTrue(MenuCursorRenderer.evaluateCursorSdf(0.0F, 0.0F, 3) < -0.8F);
        byte[] crossRgba = MenuCursorRenderer.rasterizeSupersampledCursorRgba(3, 0xFFFFFFFF, 0xFF0A0D14, true);
        int centerIdx = (32 * 64 + 32) * 4;
        assertEquals(255, crossRgba[centerIdx + 3] & 0xFF);
        assertEquals(0, crossRgba[(63 * 64 + 63) * 4 + 3] & 0xFF);
    }

    @Test
    public void testDwmSafeBorderlessBoundsPreventsLegacyExclusiveFlip() {
        // 1. Moniteur unique 1920x1080 -> {0, 0, 1920, 1081} (empêche EqualRect Legacy Flip + masque la barre des tâches)
        assertArrayEquals(
                new int[]{0, 0, 1920, 1081},
                BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, 0, 0, 1920, 1080)
        );

        // 2. Double écran côte-à-côte (second moniteur à droite ou à gauche, aucun en bas) -> {0, 0, 1920, 1081}, 0 débordement latéral
        assertArrayEquals(
                new int[]{0, 0, 1920, 1081},
                BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, 0, 0, 3840, 1080)
        );
        assertArrayEquals(
                new int[]{0, 0, 2560, 1441},
                BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(2560, 1440, -1920, 0, 4480, 1440)
        );

        // 3. Second moniteur en bas (virtBottom > deskH, aucun en haut virtY == 0) -> étend en haut {0, -1, 1920, 1081}, bas exact à 1080 !
        int[] stackedBottom = BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, 0, 0, 1920, 2160);
        assertArrayEquals(new int[]{0, -1, 1920, 1081}, stackedBottom);
        assertEquals("Aucun pixel ne doit déborder sur le moniteur du bas", 1080, stackedBottom[1] + stackedBottom[3]);

        // 4. Moniteurs en haut ET en bas, aucun à droite -> étend à droite {0, 0, 1921, 1080}
        assertArrayEquals(
                new int[]{0, 0, 1921, 1080},
                BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, 0, -1080, 1920, 3240)
        );

        // 5. Moniteurs en haut, en bas ET à droite, aucun à gauche -> étend à gauche {-1, 0, 1921, 1080}
        int[] openLeft = BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, 0, -1080, 3840, 3240);
        assertArrayEquals(new int[]{-1, 0, 1921, 1080}, openLeft);
        assertEquals("Aucun pixel ne doit déborder sur le moniteur de droite", 1920, openLeft[0] + openLeft[2]);

        // Vérification globale : ne retourne JAMAIS le rectangle exact (0, 0, deskW, deskH) et couvre toujours [0..deskW, 0..deskH]
        int[][] layouts = {
                {0, 0, 1920, 1080},
                {0, 0, 3840, 1080},
                {-1920, 0, 3840, 1080},
                {0, 0, 1920, 2160},
                {0, -1080, 1920, 3240},
                {0, -1080, 3840, 3240},
                {-1920, -1080, 5760, 3240}
        };
        for (int[] v : layouts) {
            int[] b = BorderlessWindowHelper.resolveDwmSafeBorderlessBounds(1920, 1080, v[0], v[1], v[2], v[3]);
            int left = b[0];
            int top = b[1];
            int right = b[0] + b[2];
            int bottom = b[1] + b[3];
            assertFalse("EqualRect (0,0,1920,1080) déclencherait Legacy Flip",
                    left == 0 && top == 0 && right == 1920 && bottom == 1080);
            assertTrue("Doit couvrir tout le moniteur pour masquer la barre des tâches",
                    left <= 0 && top <= 0 && right >= 1920 && bottom >= 1080);
        }
    }

    @Test
    public void testLowLatencyAudioPipeline445() throws Exception {
        // 1. Profil OpenAL Soft WASAPI stable (4x512 = ~42 ms à 48 kHz, zéro underrun Bluetooth/USB/Voicemeeter)
        String ini = dev.purefps.client.audio.LowLatencyAudioConfigurator.buildAlsoftIniContent();
        assertTrue(ini.contains("[general]"));
        assertTrue(ini.contains("drivers = mmdevapi,dsound"));
        assertTrue(ini.contains("periods = 4"));
        assertTrue(ini.contains("period_size = 512"));
        assertTrue(ini.contains("sources = 256"));
        assertEquals(64, dev.purefps.client.audio.LowLatencyAudioConfigurator.TARGET_NORMAL_CHANNELS);
        assertEquals(8, dev.purefps.client.audio.LowLatencyAudioConfigurator.TARGET_STREAMING_CHANNELS);

        File tmpMcDir = java.nio.file.Files.createTempDirectory("purefps-audio-test").toFile();
        try {
            File generated = dev.purefps.client.audio.LowLatencyAudioConfigurator.ensureConfigFile(tmpMcDir);
            assertNotNull(generated);
            assertTrue(generated.isFile());
            String onDisk = new String(java.nio.file.Files.readAllBytes(generated.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals(ini, onDisk);
        } finally {
            new File(new File(tmpMcDir, "config"), dev.purefps.client.audio.LowLatencyAudioConfigurator.ALSOFT_INI_FILENAME).delete();
            new File(tmpMcDir, "config").delete();
            tmpMcDir.delete();
        }

        // 2. Limiteur anti-saturation par tick (évite que 20 explosions simultanées retardent CommandThread)
        dev.purefps.client.audio.LowLatencyAudioConfigurator.resetLimiterState();
        for (int i = 0; i < 4; i++) {
            assertTrue(dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnTick(100, "minecraft:random.explode", 4));
        }
        assertFalse("La 5e explosion sur le même tick doit être filtrée",
                dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnTick(100, "minecraft:random.explode", 4));
        assertTrue("Les autres sons sur le même tick ne doivent jamais être retardés ni bloqués",
                dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnTick(100, "minecraft:random.successful_hit", 4));
        assertTrue("Le tick suivant réinitialise immédiatement le compteur",
                dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnTick(101, "minecraft:random.explode", 4));

        // 3. Modules audio (volume boss / portail / tonalité d'impact) + cycle de vie sans OpenAL natif chargé
        dev.purefps.module.MashModules.init(null);
        PureFPSConfig.enabled = true;
        float dragonScale = dev.purefps.client.audio.LowLatencyAudioConfigurator.computeModuleVolumeScale("minecraft:mob.enderdragon.growl");
        assertEquals(0.35F, dragonScale, 0.001F);

        dev.purefps.module.MashModule hitMod = dev.purefps.module.MashModules.getById("pvp_sound_hit_confirm");
        assertNotNull(hitMod);
        boolean prevHitEn = hitMod.isEnabled();
        dev.purefps.module.MashSetting.NumberSetting pitchSet =
                (dev.purefps.module.MashSetting.NumberSetting) hitMod.findSetting("pitch");
        float prevPitch = pitchSet.get();
        try {
            hitMod.setEnabled(true);
            pitchSet.set(1.25F);
            assertEquals(1.25F,
                    dev.purefps.client.audio.LowLatencyAudioConfigurator.computeModulePitchScale("minecraft:random.successful_hit"),
                    0.001F);
            assertEquals(1.0F,
                    dev.purefps.client.audio.LowLatencyAudioConfigurator.computeModulePitchScale("minecraft:step.stone"),
                    0.001F);
        } finally {
            pitchSet.set(prevPitch);
            hitMod.setEnabled(prevHitEn);
        }

        // 4. MashAudioEngine : purge/migration OpenAL tolérante hors contexte natif
        dev.purefps.client.audio.MashAudioEngine.ensurePrewarmed();
        dev.purefps.client.audio.MashAudioEngine.migrateToOpenALIfReady();
        dev.purefps.client.audio.MashAudioEngine.onOpenALUnloading();
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testAllMixinsCompatibleWithMixin0711Runtime() throws Exception {
        java.io.InputStream cfgStream = PureFPSCoreTest.class.getResourceAsStream("/mixins.purefps.json");
        assertNotNull("mixins.purefps.json must be present on classpath", cfgStream);
        String jsonText;
        try (java.util.Scanner sc = new java.util.Scanner(cfgStream, "UTF-8").useDelimiter("\\A")) {
            jsonText = sc.hasNext() ? sc.next() : "";
        }
        com.google.gson.JsonObject root = new com.google.gson.JsonParser().parse(jsonText).getAsJsonObject();
        java.util.List<String> mixinNames = new java.util.ArrayList<>();
        java.util.Set<String> seenNames = new java.util.HashSet<>();
        for (String section : new String[]{"mixins", "client", "server"}) {
            if (root.has(section) && root.get(section).isJsonArray()) {
                for (com.google.gson.JsonElement el : root.getAsJsonArray(section)) {
                    String name = el.getAsString();
                    assertTrue("Duplicate Mixin entry in mixins.purefps.json: " + name, seenNames.add(name));
                    mixinNames.add(name);
                }
            }
        }
        assertTrue("Expected at least 55 Mixins registered", mixinNames.size() >= 55);

        // Vérifie qu'aucune classe Mixin compilée dans dev/purefps/mixin/ n'est orpheline (absente de mixins.purefps.json)
        java.net.URL mixinPkgUrl = PureFPSCoreTest.class.getResource("/dev/purefps/mixin/");
        if (mixinPkgUrl != null && "file".equals(mixinPkgUrl.getProtocol())) {
            File mixinDir = new File(mixinPkgUrl.toURI());
            File[] classFiles = mixinDir.listFiles();
            if (classFiles != null) {
                for (File cf : classFiles) {
                    String fn = cf.getName();
                    if (fn.endsWith(".class") && !fn.contains("$")) {
                        String simple = fn.substring(0, fn.length() - ".class".length());
                        assertTrue("Orphan Mixin class not listed in mixins.purefps.json: " + simple,
                                seenNames.contains(simple));
                    }
                }
            }
        }

        for (String mixinSimpleName : mixinNames) {
            String resPath = "/dev/purefps/mixin/" + mixinSimpleName + ".class";
            java.io.InputStream clsIn = PureFPSCoreTest.class.getResourceAsStream(resPath);
            assertNotNull("Compiled Mixin class missing: " + resPath, clsIn);
            org.spongepowered.asm.lib.tree.ClassNode cn = new org.spongepowered.asm.lib.tree.ClassNode();
            try {
                new org.spongepowered.asm.lib.ClassReader(clsIn).accept(cn, 0);
            } finally {
                clsIn.close();
            }

            if (cn.interfaces != null) {
                for (Object ifaceObj : cn.interfaces) {
                    String ifaceInternal = String.valueOf(ifaceObj);
                    if (ifaceInternal.startsWith("dev/purefps/")) {
                        java.io.InputStream ifaceIn = PureFPSCoreTest.class.getResourceAsStream("/" + ifaceInternal + ".class");
                        assertNotNull("Implemented Mixin duck interface missing: " + ifaceInternal, ifaceIn);
                        org.spongepowered.asm.lib.tree.ClassNode ifaceNode = new org.spongepowered.asm.lib.tree.ClassNode();
                        try {
                            new org.spongepowered.asm.lib.ClassReader(ifaceIn).accept(ifaceNode, 0);
                        } finally {
                            ifaceIn.close();
                        }
                        assertTrue("Duck interface must be public interface: " + ifaceInternal,
                                (ifaceNode.access & org.spongepowered.asm.lib.Opcodes.ACC_PUBLIC) != 0
                                        && (ifaceNode.access & org.spongepowered.asm.lib.Opcodes.ACC_INTERFACE) != 0);
                    }
                }
            }

            if (cn.methods == null) {
                continue;
            }
            for (Object mObj : cn.methods) {
                org.spongepowered.asm.lib.tree.MethodNode mn = (org.spongepowered.asm.lib.tree.MethodNode) mObj;
                if (mn.visibleAnnotations == null) {
                    continue;
                }
                for (Object annObj : mn.visibleAnnotations) {
                    org.spongepowered.asm.lib.tree.AnnotationNode an = (org.spongepowered.asm.lib.tree.AnnotationNode) annObj;
                    if ("Lorg/spongepowered/asm/mixin/injection/Redirect;".equals(an.desc) && an.values != null) {
                        boolean targetsNew = false;
                        for (int i = 0; i + 1 < an.values.size(); i += 2) {
                            if ("at".equals(String.valueOf(an.values.get(i)))) {
                                Object val = an.values.get(i + 1);
                                java.util.List<?> ats = (val instanceof java.util.List)
                                        ? (java.util.List<?>) val
                                        : java.util.Collections.singletonList(val);
                                for (Object atItem : ats) {
                                    if (atItem instanceof org.spongepowered.asm.lib.tree.AnnotationNode) {
                                        org.spongepowered.asm.lib.tree.AnnotationNode atNode =
                                                (org.spongepowered.asm.lib.tree.AnnotationNode) atItem;
                                        if (atNode.values != null) {
                                            for (int j = 0; j + 1 < atNode.values.size(); j += 2) {
                                                if ("value".equals(String.valueOf(atNode.values.get(j)))
                                                        && "NEW".equals(String.valueOf(atNode.values.get(j + 1)))) {
                                                    targetsNew = true;
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (targetsNew && mn.instructions != null) {
                            for (org.spongepowered.asm.lib.tree.AbstractInsnNode insn = mn.instructions.getFirst();
                                    insn != null;
                                    insn = insn.getNext()) {
                                if (insn.getOpcode() == org.spongepowered.asm.lib.Opcodes.ACONST_NULL) {
                                    org.spongepowered.asm.lib.tree.AbstractInsnNode next = insn.getNext();
                                    while (next != null && next.getOpcode() < 0) {
                                        next = next.getNext();
                                    }
                                    if (next != null && next.getOpcode() == org.spongepowered.asm.lib.Opcodes.GOTO
                                            && next instanceof org.spongepowered.asm.lib.tree.JumpInsnNode) {
                                        next = ((org.spongepowered.asm.lib.tree.JumpInsnNode) next).label.getNext();
                                        while (next != null && next.getOpcode() < 0) {
                                            next = next.getNext();
                                        }
                                    }
                                    assertFalse(
                                            "Mixin 0.7.11 forbids @Redirect(NEW) returning null (throws NPE at runtime) in "
                                                    + mixinSimpleName + "::" + mn.name,
                                            next != null && next.getOpcode() == org.spongepowered.asm.lib.Opcodes.ARETURN
                                    );
                                }
                            }
                        }
                        continue;
                    }
                    if (!"Lorg/spongepowered/asm/mixin/injection/Inject;".equals(an.desc) || an.values == null) {
                        continue;
                    }
                    boolean targetsCtor = false;
                    java.util.List<String> atValues = new java.util.ArrayList<>();
                    for (int i = 0; i + 1 < an.values.size(); i += 2) {
                        String key = String.valueOf(an.values.get(i));
                        Object val = an.values.get(i + 1);
                        if ("method".equals(key) && val instanceof java.util.List) {
                            for (Object targetM : (java.util.List<?>) val) {
                                String tStr = String.valueOf(targetM);
                                if ("<init>".equals(tStr) || tStr.startsWith("<init>(")) {
                                    targetsCtor = true;
                                }
                            }
                        } else if ("at".equals(key)) {
                            java.util.List<?> ats = (val instanceof java.util.List)
                                    ? (java.util.List<?>) val
                                    : java.util.Collections.singletonList(val);
                            for (Object atItem : ats) {
                                if (atItem instanceof org.spongepowered.asm.lib.tree.AnnotationNode) {
                                    org.spongepowered.asm.lib.tree.AnnotationNode atNode =
                                            (org.spongepowered.asm.lib.tree.AnnotationNode) atItem;
                                    if (atNode.values != null) {
                                        for (int j = 0; j + 1 < atNode.values.size(); j += 2) {
                                            if ("value".equals(String.valueOf(atNode.values.get(j)))) {
                                                atValues.add(String.valueOf(atNode.values.get(j + 1)));
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (targetsCtor) {
                        assertFalse("Ctor @Inject missing @At in " + mixinSimpleName + "::" + mn.name, atValues.isEmpty());
                        for (String atVal : atValues) {
                            assertEquals(
                                    "Mixin 0.7.11 CallbackInjector forbids @At(\"" + atVal + "\") on <init> in "
                                            + mixinSimpleName + "::" + mn.name + " (must be RETURN)",
                                    "RETURN",
                                    atVal
                            );
                        }
                    }
                }
            }
        }
    }

    @Test
    public void testFastResourcePackReloadAudioFingerprinting() throws Exception {
        File tmpDir = new File(System.getProperty("java.io.tmpdir"), "purefps_rp_audio_" + System.nanoTime());
        assertTrue(tmpDir.mkdirs());
        File texOnlyZip = new File(tmpDir, "PvP16x.zip");
        File audioZip = new File(tmpDir, "CustomHitsound.zip");
        try {
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(texOnlyZip))) {
                zos.putNextEntry(new java.util.zip.ZipEntry("pack.mcmeta"));
                zos.write("{\"pack\":{\"pack_format\":1,\"description\":\"16x\"}}".getBytes("UTF-8"));
                zos.closeEntry();
                zos.putNextEntry(new java.util.zip.ZipEntry("assets/minecraft/textures/items/diamond_sword.png"));
                zos.write(new byte[]{1, 2, 3, 4});
                zos.closeEntry();
            }
            try (java.util.zip.ZipOutputStream zos = new java.util.zip.ZipOutputStream(new java.io.FileOutputStream(audioZip))) {
                zos.putNextEntry(new java.util.zip.ZipEntry("assets/minecraft/sounds/random/successful_hit.ogg"));
                zos.write(new byte[]{9, 8, 7, 6, 5});
                zos.closeEntry();
            }

            assertEquals("Texture-only zip must have 0 audio hash", 0L, FastResourcePackReload.computePackAudioHash(texOnlyZip, null));
            long audioHash1 = FastResourcePackReload.computePackAudioHash(audioZip, null);
            assertTrue("Pack with .ogg must produce non-zero audio hash", audioHash1 != 0L);

            FastResourcePackReload.resetState();
            FastResourcePackReload.setOpenAlLoaded(true);
            // Premier chargement : ne doit jamais sauter OpenAL
            assertFalse(FastResourcePackReload.shouldSkipSoundReload(null));
            // Second chargement avec la même signature audio : court-circuite le rechargement OpenAL !
            assertTrue(FastResourcePackReload.shouldSkipSoundReload(null));
        } finally {
            FastResourcePackReload.resetState();
            FastResourcePackReload.setOpenAlLoaded(false);
            //noinspection ResultOfMethodCallIgnored
            texOnlyZip.delete();
            //noinspection ResultOfMethodCallIgnored
            audioZip.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDir.delete();
        }
    }

    @Test
    public void testAsyncScreenshotFlipAndChatActions() {
        // Tampon 2x2 OpenGL (ligne 0 = bas de l'écran, ligne 1 = haut de l'écran)
        int[] raw = new int[]{
                0xFF0000FF, 0xFF00FF00, // bas : Bleu, Vert
                0xFFFF0000, 0xFFFFFFFF  // haut : Rouge, Blanc
        };
        java.awt.image.BufferedImage img = AsyncScreenshotManager.buildFlippedRgbImage(raw, 2, 2, 2, 2, true);
        assertEquals(2, img.getWidth());
        assertEquals(2, img.getHeight());
        // Après inversion verticale : la ligne y=0 de l'image doit être l'ancienne ligne du haut (Rouge, Blanc)
        assertEquals(0xFFFF0000, img.getRGB(0, 0) | 0xFF000000);
        assertEquals(0xFFFFFFFF, img.getRGB(1, 0) | 0xFF000000);
        assertEquals(0xFF0000FF, img.getRGB(0, 1) | 0xFF000000);

        File dummy = new File("/tmp/2026-11-15_12.00.00.png");
        String prevLang = PureFPSConfig.language;
        try {
            PureFPSConfig.language = "en";
            net.minecraft.util.IChatComponent chatEn = AsyncScreenshotManager.buildInteractiveChatMessage(dummy);
            String unformattedEn = chatEn.getUnformattedText();
            assertTrue(unformattedEn.contains("[Open]"));
            assertTrue(unformattedEn.contains("[Copy]"));

            PureFPSConfig.language = "fr";
            net.minecraft.util.IChatComponent chatFr = AsyncScreenshotManager.buildInteractiveChatMessage(dummy);
            String unformattedFr = chatFr.getUnformattedText();
            assertTrue(unformattedFr.contains("[Ouvrir]"));
            assertTrue(unformattedFr.contains("[Copier]"));
        } finally {
            PureFPSConfig.language = prevLang;
        }
    }

    @Test
    public void testResourcePackSubfolderDiscoveryAndSearch() throws Exception {
        File root = new File(System.getProperty("java.io.tmpdir"), "purefps_rp_tree_" + System.nanoTime());
        File subPvp = new File(root, "PvP 16x");
        File unzippedPack = new File(root, "UnzippedPack");
        assertTrue(subPvp.mkdirs());
        assertTrue(unzippedPack.mkdirs());
        File zipInSub = new File(subPvp, "BedWarsFault.zip");
        File mcmeta = new File(unzippedPack, "pack.mcmeta");
        try {
            assertTrue(zipInSub.createNewFile());
            assertTrue(mcmeta.createNewFile());

            java.io.FileFilter vanillaFilter = f ->
                    (f.isFile() && f.getName().endsWith(".zip"))
                            || (f.isDirectory() && new File(f, "pack.mcmeta").isFile());

            java.util.List<File> subs = dev.purefps.client.ui.ResourcePackBrowserHelper.listSubfolders(root);
            assertEquals("Only organizational folders without pack.mcmeta are subfolders", 1, subs.size());
            assertEquals("PvP 16x", subs.get(0).getName());

            File[] isolatedPacks = dev.purefps.client.ui.ResourcePackBrowserHelper.collectPackFilesRecursively(root, vanillaFilter, false);
            assertEquals("Must discover both unzipped pack in root and zip pack in subfolder", 2, isolatedPacks.length);

            File[] allPacks = dev.purefps.client.ui.ResourcePackBrowserHelper.collectPackFilesRecursively(root, vanillaFilter);
            boolean foundZip = false;
            boolean foundUnzipped = false;
            for (File f : allPacks) {
                if ("BedWarsFault.zip".equals(f.getName())) {
                    foundZip = true;
                } else if ("UnzippedPack".equals(f.getName())) {
                    foundUnzipped = true;
                }
            }
            assertTrue("Default scan must include zip pack in subfolder", foundZip);
            assertTrue("Default scan must include unzipped pack in root", foundUnzipped);

            assertTrue(dev.purefps.client.ui.ResourcePackBrowserHelper.matchesSearch(
                    "\u00a7bBedWars \u00a7f16x", "\u00a77Pack optimisé", zipInSub, "bedwars optimise"
            ));
            assertTrue(dev.purefps.client.ui.ResourcePackBrowserHelper.matchesSearch(
                    "Tightfault", "Revamp", zipInSub, "pvp 16x"
            ));
            assertFalse(dev.purefps.client.ui.ResourcePackBrowserHelper.matchesSearch(
                    "Tightfault", "Revamp", zipInSub, "skyblock"
            ));
        } finally {
            //noinspection ResultOfMethodCallIgnored
            zipInSub.delete();
            //noinspection ResultOfMethodCallIgnored
            mcmeta.delete();
            //noinspection ResultOfMethodCallIgnored
            subPvp.delete();
            //noinspection ResultOfMethodCallIgnored
            unzippedPack.delete();
            //noinspection ResultOfMethodCallIgnored
            root.delete();
        }
    }

    @Test
    public void testQuickServerBridgeAndVulkanHelper() throws Exception {
        File tmpMc = new File(System.getProperty("java.io.tmpdir"), "purefps_qs_" + System.nanoTime());
        File cfgDir = new File(tmpMc, "config");
        assertTrue(cfgDir.mkdirs());
        File qsFile = new File(cfgDir, QuickServerLaunchBridge.QUICK_SERVER_FILE_NAME);
        try {
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(qsFile)) {
                fos.write("minemen.club\nMinemen Club\n".getBytes("UTF-8"));
            }
            QuickServerLaunchBridge.resetForTest();
            QuickServerLaunchBridge.TargetServer srv =
                    QuickServerLaunchBridge.consumePendingServer(tmpMc, System.currentTimeMillis());
            assertNotNull(srv);
            assertEquals("Minemen Club", srv.name);
            assertEquals("minemen.club", srv.hostPort);
            assertFalse("Quick server token file must be deleted on consumption", qsFile.exists());
            assertNull("Must only consume once per session",
                    QuickServerLaunchBridge.consumePendingServer(tmpMc, System.currentTimeMillis()));

            String prev = System.getProperty(VulkanBackendHelper.BACKEND_PROP);
            String prevLang = PureFPSConfig.language;
            try {
                System.setProperty(VulkanBackendHelper.BACKEND_PROP, "vulkan");
                assertTrue(VulkanBackendHelper.isVulkanFlagSet());
                PureFPSConfig.language = "en";
                assertTrue(VulkanBackendHelper.getWindowTitle("4.5.7").contains("[Vulkan Beta]"));
                PureFPSConfig.language = "fr";
                assertTrue(VulkanBackendHelper.getWindowTitle("4.5.7").contains("[Vulkan Bêta]"));
            } finally {
                PureFPSConfig.language = prevLang;
                if (prev == null) {
                    System.clearProperty(VulkanBackendHelper.BACKEND_PROP);
                } else {
                    System.setProperty(VulkanBackendHelper.BACKEND_PROP, prev);
                }
            }
        } finally {
            QuickServerLaunchBridge.resetForTest();
            //noinspection ResultOfMethodCallIgnored
            qsFile.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDir.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpMc.delete();
        }
    }

    @Test
    public void testRegionalMultiDrawArenaBakedTranslationEquivalence() {
        int verts = 8;
        int stride = RegionLayerArena.VERTEX_STRIDE_BYTES;
        ByteBuffer rawWorker = ByteBuffer.allocateDirect(verts * stride).order(ByteOrder.nativeOrder());
        ByteBuffer rawDirect = ByteBuffer.allocateDirect(verts * stride).order(ByteOrder.nativeOrder());

        for (int v = 0; v < verts; v++) {
            int off = v * stride;
            float x = (v & 1) * 16.0F;
            float y = ((v >> 1) & 1) * 16.0F;
            float z = ((v >> 2) & 1) * 16.0F;
            rawWorker.putFloat(off, x);
            rawWorker.putFloat(off + 4, y);
            rawWorker.putFloat(off + 8, z);
            rawWorker.putLong(off + 12, 0x1122334455667788L + v);
            rawWorker.putLong(off + 20, 0x00F000F03F800000L + v);

            rawDirect.putFloat(off, x);
            rawDirect.putFloat(off + 4, y);
            rawDirect.putFloat(off + 8, z);
            rawDirect.putLong(off + 12, 0x1122334455667788L + v);
            rawDirect.putLong(off + 20, 0x00F000F03F800000L + v);
        }

        // Vérifie l'origine de région 128x128 pour coordonnées négatives (-16 -> -128, offset local +112)
        int negChunkX = -16;
        int negChunkZ = -272;
        assertEquals(-128, negChunkX & ~127);
        assertEquals(-384, negChunkZ & ~127);

        float localX = (float) (negChunkX - (negChunkX & ~127)); // +112
        float localY = 64.0F;
        float localZ = (float) (negChunkZ - (negChunkZ & ~127)); // +112

        ChunkRegionManager.bakeAntiSeamInPlace(rawWorker.asFloatBuffer(), rawWorker, verts);
        assertTrue(ChunkRegionManager.consumeWorkerBakedFlag(rawWorker));
        assertFalse(ChunkRegionManager.consumeWorkerBakedFlag(rawWorker));

        ByteBuffer outBaked = ByteBuffer.allocateDirect(verts * stride).order(ByteOrder.nativeOrder());
        ByteBuffer outDirect = ByteBuffer.allocateDirect(verts * stride).order(ByteOrder.nativeOrder());

        ChunkRegionManager.translateBakedVertices(rawWorker, verts, localX, localY, localZ, outBaked);
        ChunkRegionManager.transformBlockVertices(rawDirect, verts, localX, localY, localZ, outDirect);

        for (int v = 0; v < verts; v++) {
            int off = v * stride;
            assertEquals(outDirect.getFloat(off), outBaked.getFloat(off), 1.0e-4F);
            assertEquals(outDirect.getFloat(off + 4), outBaked.getFloat(off + 4), 1.0e-4F);
            assertEquals(outDirect.getFloat(off + 8), outBaked.getFloat(off + 8), 1.0e-4F);
            assertEquals(outDirect.getLong(off + 12), outBaked.getLong(off + 12));
            assertEquals(outDirect.getLong(off + 20), outBaked.getLong(off + 20));
        }

        long key = ChunkRegionManager.packRegionLayerKey(negChunkX, negChunkZ, 0);
        RegionLayerArena arena = new RegionLayerArena(key, 0, negChunkX & ~127, negChunkZ & ~127);
        for (int i = 0; i < 300; i++) {
            arena.addDrawCommand(i * 64, 48);
        }
        assertEquals(300, arena.batchSize);
        assertEquals(299 * 64, arena.batchFirst[299]);
        assertEquals(48, arena.batchCount[299]);
    }

    @Test
    public void testHypixelChatTabsAndAudioOutputDevice455() {
        boolean prevEnabled = PureFPSConfig.enabled;
        boolean prevChatTabs = dev.purefps.module.MashFlags.hypChatTabs;
        boolean prevAutoPrefix = dev.purefps.module.MashFlags.hypChatTabsAutoPrefix;
        boolean prevFilter = dev.purefps.module.MashFlags.hypChatTabsFilter;

        PureFPSConfig.enabled = true;
        dev.purefps.module.MashFlags.hypChatTabs = true;
        dev.purefps.module.MashFlags.hypChatTabsAutoPrefix = true;
        dev.purefps.module.MashFlags.hypChatTabsFilter = true;

        try {
            dev.purefps.client.ui.HypixelChatTabsHelper.setActiveChannel(dev.purefps.client.ui.HypixelChatTabsHelper.CHANNEL_ALL);
            assertEquals("gg", dev.purefps.client.ui.HypixelChatTabsHelper.transformOutgoingChatMessage("gg"));

            dev.purefps.client.ui.HypixelChatTabsHelper.setActiveChannel(dev.purefps.client.ui.HypixelChatTabsHelper.CHANNEL_PARTY);
            assertEquals("/pc rush mid", dev.purefps.client.ui.HypixelChatTabsHelper.transformOutgoingChatMessage("rush mid"));
            assertEquals("/l", dev.purefps.client.ui.HypixelChatTabsHelper.transformOutgoingChatMessage("/l"));
            assertTrue(dev.purefps.client.ui.HypixelChatTabsHelper.shouldDisplayChatLine("Party > [MVP+] Player: hello"));
            assertFalse(dev.purefps.client.ui.HypixelChatTabsHelper.shouldDisplayChatLine("[VIP] Random: buying sword"));

            dev.purefps.client.ui.HypixelChatTabsHelper.setActiveChannel(dev.purefps.client.ui.HypixelChatTabsHelper.CHANNEL_TEAM);
            assertTrue(dev.purefps.client.ui.HypixelChatTabsHelper.shouldDisplayChatLine("[TEAM] Player: inc bed"));
            assertFalse(dev.purefps.client.ui.HypixelChatTabsHelper.shouldDisplayChatLine("Party > Player: hi"));

            String iniWithDev = dev.purefps.client.audio.LowLatencyAudioConfigurator.buildAlsoftIniContent("OpenAL Soft on Speakers (Realtek)");
            assertTrue(iniWithDev.contains("device = OpenAL Soft on Speakers (Realtek)\n"));
            assertEquals("Speakers (Realtek)", dev.purefps.client.audio.LowLatencyAudioConfigurator.formatCleanDeviceName("OpenAL Soft on Speakers (Realtek)"));
        } finally {
            dev.purefps.client.ui.HypixelChatTabsHelper.setActiveChannel(dev.purefps.client.ui.HypixelChatTabsHelper.CHANNEL_ALL);
            dev.purefps.module.MashFlags.hypChatTabs = prevChatTabs;
            dev.purefps.module.MashFlags.hypChatTabsAutoPrefix = prevAutoPrefix;
            dev.purefps.module.MashFlags.hypChatTabsFilter = prevFilter;
            PureFPSConfig.enabled = prevEnabled;
        }
    }

    @Test
    public void testEnglishCatalogAndModules456() {
        String prevLang = PureFPSConfig.language;
        boolean prevEnabled = PureFPSConfig.enabled;
        boolean prevNick = dev.purefps.module.MashFlags.nickHiderEnabled;
        String prevRep = dev.purefps.module.MashFlags.nickReplacement;
        try {
            PureFPSConfig.enabled = true;
            PureFPSConfig.language = "en";
            dev.purefps.module.MashModules.ensureRegistered();
            for (dev.purefps.module.MashModule mod : dev.purefps.module.MashModules.getAll()) {
                assertNotNull(mod.getDisplayName());
                assertFalse("Module display name must not be empty: " + mod.getId(), mod.getDisplayName().isEmpty());
                assertNotNull(mod.getDescription());
                assertFalse("Module description must not be empty: " + mod.getId(), mod.getDescription().isEmpty());
                dev.purefps.module.MashEnglishCatalog.Entry entry = dev.purefps.module.MashEnglishCatalog.lookup(mod.getId());
                assertNotNull("Every module must have an English catalog entry: " + mod.getId(), entry);
                assertEquals(entry.englishDesc, mod.getDescription());
                for (dev.purefps.module.MashSetting s : mod.getSettings()) {
                    assertNotNull(s.getName());
                    assertFalse(s.getName().isEmpty());
                    assertNotNull(s.getDescription());
                }
            }

            // Test FastFontCaches.applyNickHider fast path
            dev.purefps.module.MashFlags.nickHiderEnabled = false;
            assertEquals("Hello World", FastFontCaches.applyNickHider("Hello World"));
        } finally {
            PureFPSConfig.language = prevLang;
            PureFPSConfig.enabled = prevEnabled;
            dev.purefps.module.MashFlags.nickHiderEnabled = prevNick;
            dev.purefps.module.MashFlags.nickReplacement = prevRep;
        }
    }

    @Test
    public void testPartyChatAliasCollisionFixAndNativeTriangleConversion457() {
        dev.purefps.command.PureFPSCommand cmd = new dev.purefps.command.PureFPSCommand();
        java.util.List<String> aliases = cmd.getCommandAliases();
        assertFalse("PureFPSCommand must never alias 'pc' (Hypixel Party Chat /pc)", aliases.contains("pc"));
        assertFalse("PureFPSCommand must never alias 'tc' (Hypixel Team Chat /tc)", aliases.contains("tc"));
        assertTrue(aliases.contains("mash"));
        assertTrue(aliases.contains("pureclient"));

        int quadCount = 2;
        int quadVerts = quadCount * 4;
        int triVerts = quadCount * 6;
        int stride = RegionLayerArena.VERTEX_STRIDE_BYTES;
        ByteBuffer src = ByteBuffer.allocateDirect(quadVerts * stride).order(ByteOrder.nativeOrder());
        ByteBuffer dst = ByteBuffer.allocateDirect(triVerts * stride).order(ByteOrder.nativeOrder());

        for (int v = 0; v < quadVerts; v++) {
            int off = v * stride;
            src.putFloat(off, (float) (v * 2));
            src.putFloat(off + 4, (float) (v * 3));
            src.putFloat(off + 8, (float) (v * 4));
            src.putLong(off + 12, 0xAABBCCDDEEFF0000L + v);
            src.putLong(off + 20, 0x1122334455660000L + v);
        }

        ChunkRegionManager.transformBlockQuadsToTriangles(src, quadVerts, 16.0f, 32.0f, 48.0f, dst);
        assertEquals(triVerts * stride, dst.limit());

        // Quad 0 vertices (0, 1, 2, 3) -> Triangle vertices (0, 1, 2, 2, 3, 0)
        int[] expectedMap = new int[]{0, 1, 2, 2, 3, 0, 4, 5, 6, 6, 7, 4};
        for (int t = 0; t < triVerts; t++) {
            int origV = expectedMap[t];
            int off = t * stride;
            assertEquals(0xAABBCCDDEEFF0000L + origV, dst.getLong(off + 12));
            assertEquals(0x1122334455660000L + origV, dst.getLong(off + 20));
        }

        // Verify prepareChunkTrianglesBuffer (used for TRANSLUCENT stained glass / water chunks)
        // expands 4-vertex quads into 6-vertex GL_TRIANGLES without mutating the source ByteBuffer
        ByteBuffer stagedTri = ChunkRegionManager.prepareChunkTrianglesBuffer(src, quadVerts);
        assertEquals(triVerts * stride, stagedTri.limit());
        assertEquals(quadVerts * stride, src.limit());
        for (int t = 0; t < triVerts; t++) {
            int origV = expectedMap[t];
            int off = t * stride;
            assertEquals(0xAABBCCDDEEFF0000L + origV, stagedTri.getLong(off + 12));
            assertEquals(0x1122334455660000L + origV, stagedTri.getLong(off + 20));
        }

        // Verify VulkanBackendHelper PE64 IAT mapping and KnownDLLs bypass string patcher
        byte[] samplePe = "head\0OPENGL32.dll\0mid\0opengl32.dll\0tail".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals(2, VulkanBackendHelper.patchOpenGlDllNameBytes(samplePe));
        assertEquals("head\0zinkgl32.dll\0mid\0zinkgl32.dll\0tail", new String(samplePe, java.nio.charset.StandardCharsets.US_ASCII));
        assertEquals("wglChoosePixelFormat", VulkanBackendHelper.mapLwjglImportToZinkExport("GDI32.dll", "ChoosePixelFormat"));
        assertEquals("wglDescribePixelFormat", VulkanBackendHelper.mapLwjglImportToZinkExport("GDI32.dll", "DescribePixelFormat"));
        assertEquals("wglSetPixelFormat", VulkanBackendHelper.mapLwjglImportToZinkExport("GDI32.dll", "SetPixelFormat"));
        assertEquals("wglSwapBuffers", VulkanBackendHelper.mapLwjglImportToZinkExport("GDI32.dll", "SwapBuffers"));
        assertNull(VulkanBackendHelper.mapLwjglImportToZinkExport("GDI32.dll", "GetStockObject"));
        assertEquals("wglCreateContext", VulkanBackendHelper.mapLwjglImportToZinkExport("OPENGL32.dll", "wglCreateContext"));
        assertEquals("wglMakeCurrent", VulkanBackendHelper.mapLwjglImportToZinkExport("zinkgl32.dll", "wglMakeCurrent"));
    }

    @Test
    public void testModernTlsTrustHelperBundledRootsAndInstallation459() throws Exception {
        java.util.List<java.security.cert.X509Certificate> certs = ModernTlsTrustHelper.loadBundledRootCertificates();
        assertNotNull(certs);
        assertEquals("Expected 4 modern root CAs in modern_roots.crt", 4, certs.size());

        boolean hasDigiCertG2 = false;
        boolean hasDigiCertG3 = false;
        boolean hasIsrgX1 = false;
        boolean hasMicrosoftRsa2017 = false;
        for (java.security.cert.X509Certificate cert : certs) {
            String dn = cert.getSubjectX500Principal().getName();
            if (dn.contains("DigiCert Global Root G2")) {
                hasDigiCertG2 = true;
            } else if (dn.contains("DigiCert Global Root G3")) {
                hasDigiCertG3 = true;
            } else if (dn.contains("ISRG Root X1")) {
                hasIsrgX1 = true;
            } else if (dn.contains("Microsoft RSA Root Certificate Authority 2017")) {
                hasMicrosoftRsa2017 = true;
            }
        }
        assertTrue("Missing DigiCert Global Root G2 (Azure / sessionserver.mojang.com)", hasDigiCertG2);
        assertTrue("Missing DigiCert Global Root G3", hasDigiCertG3);
        assertTrue("Missing ISRG Root X1 (Let's Encrypt)", hasIsrgX1);
        assertTrue("Missing Microsoft RSA Root Certificate Authority 2017", hasMicrosoftRsa2017);

        assertTrue("ModernTlsTrustHelper installation must succeed", ModernTlsTrustHelper.installModernRootTrustIfNeeded());
        assertTrue("ModernTlsTrustHelper must remain active on idempotent calls", ModernTlsTrustHelper.installModernRootTrustIfNeeded());
        assertTrue(ModernTlsTrustHelper.isActive());
    }

    @Test
    public void testClientHangWatchdogPinpointAndDumpFormat() {
        StackTraceElement[] sampleStack = new StackTraceElement[]{
                new StackTraceElement("java.lang.Object", "wait", "Object.java", -2),
                new StackTraceElement("sun.misc.Unsafe", "park", "Unsafe.java", -2),
                new StackTraceElement("net.minecraft.client.renderer.texture.TextureMap", "loadTextureAtlas", "TextureMap.java", 184),
                new StackTraceElement("net.minecraft.client.Minecraft", "startGame", "Minecraft.java", 512)
        };

        String pinpoint = ClientHangWatchdog.findPinpointFrame(sampleStack);
        assertEquals(
                "net.minecraft.client.renderer.texture.TextureMap.loadTextureAtlas(TextureMap.java:184)",
                pinpoint
        );

        String dump = ClientHangWatchdog.formatHangDump(
                "FML:init",
                12L,
                Thread.State.RUNNABLE,
                sampleStack,
                null,
                1024L,
                3072L
        );
        assertTrue(dump.contains("Phase: FML:init"));
        assertTrue(dump.contains("FrozenSeconds: 12"));
        assertTrue(dump.contains("ThreadState: RUNNABLE"));
        assertTrue(dump.contains("PinpointLocation: net.minecraft.client.renderer.texture.TextureMap.loadTextureAtlas(TextureMap.java:184)"));
        assertTrue(dump.contains("Memory: Used 1024 MB / Max 3072 MB"));
        assertTrue(dump.contains("--- Client Thread Stack ---"));
        assertTrue(dump.contains("at net.minecraft.client.Minecraft.startGame(Minecraft.java:512)"));
    }

    @Test
    public void testRealPingEstimatorVarIntAndLoopbackSlp() throws Exception {
        int[] samples = new int[]{0, 1, 47, 127, 128, 255, 16383, 16384, 25565, 2097151};
        for (int v : samples) {
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            RealPingEstimator.writeVarInt(baos, v);
            java.io.DataInputStream dis = new java.io.DataInputStream(
                    new java.io.ByteArrayInputStream(baos.toByteArray())
            );
            assertEquals("VarInt round-trip mismatch for " + v, v, RealPingEstimator.readVarInt(dis));
        }

        // Mock Minecraft 1.8.9 Server List Ping (Handshake -> Status -> Ping -> Pong) sur loopback
        final java.net.ServerSocket slpServer = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
        final int slpPort = slpServer.getLocalPort();
        Thread serverThread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    java.net.Socket s = slpServer.accept();
                    try {
                        java.io.DataInputStream in = new java.io.DataInputStream(s.getInputStream());
                        java.io.DataOutputStream out = new java.io.DataOutputStream(s.getOutputStream());

                        // 1. Handshake
                        int hsLen = RealPingEstimator.readVarInt(in);
                        byte[] hsBytes = new byte[hsLen];
                        in.readFully(hsBytes);

                        // 2. Status request
                        int reqLen = RealPingEstimator.readVarInt(in);
                        byte[] reqBytes = new byte[reqLen];
                        in.readFully(reqBytes);

                        // 3. Status response (ID 0x00 + JSON string)
                        byte[] jsonBytes = "{\"version\":{\"name\":\"1.8.9\",\"protocol\":47}}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                        java.io.ByteArrayOutputStream resp = new java.io.ByteArrayOutputStream();
                        RealPingEstimator.writeVarInt(resp, 0x00);
                        RealPingEstimator.writeVarInt(resp, jsonBytes.length);
                        resp.write(jsonBytes);
                        byte[] respArr = resp.toByteArray();
                        java.io.ByteArrayOutputStream respHdr = new java.io.ByteArrayOutputStream();
                        RealPingEstimator.writeVarInt(respHdr, respArr.length);
                        out.write(respHdr.toByteArray());
                        out.write(respArr);
                        out.flush();

                        // 4. Ping -> 18ms controlled delay -> Pong
                        int pingLen = RealPingEstimator.readVarInt(in);
                        int pingId = RealPingEstimator.readVarInt(in);
                        long pingPayload = in.readLong();
                        if (pingLen > 0 && pingId == 0x01) {
                            Thread.sleep(18L);
                            java.io.ByteArrayOutputStream pong = new java.io.ByteArrayOutputStream();
                            RealPingEstimator.writeVarInt(pong, 0x01);
                            for (int shift = 56; shift >= 0; shift -= 8) {
                                pong.write((int) ((pingPayload >>> shift) & 0xFFL));
                            }
                            byte[] pongArr = pong.toByteArray();
                            java.io.ByteArrayOutputStream pongHdr = new java.io.ByteArrayOutputStream();
                            RealPingEstimator.writeVarInt(pongHdr, pongArr.length);
                            out.write(pongHdr.toByteArray());
                            out.write(pongArr);
                            out.flush();
                        }
                    } finally {
                        s.close();
                    }
                } catch (Exception ignored) {
                } finally {
                    try {
                        slpServer.close();
                    } catch (Exception ignored) {
                    }
                }
            }
        }, "TestSlpMockServer");
        serverThread.setDaemon(true);
        serverThread.start();

        int measured = RealPingEstimator.measureServerPingMs("127.0.0.1", slpPort, 2000);
        serverThread.join(2000L);
        assertTrue("Expected SLP ping >= 10 ms on 18ms delayed loopback, got " + measured, measured >= 10 && measured < 5000);

        // Vérifie que tabPing > 1 est retourné intact (0 trafic réseau)
        assertEquals(42, RealPingEstimator.resolveEffectivePing(null, 42));
        assertEquals(-1, RealPingEstimator.resolveEffectivePing(null, 1));
    }

    @Test
    public void testWorkerRegionTrianglePrebakeEquivalence() {
        int stride = RegionLayerArena.VERTEX_STRIDE_BYTES;
        int quadVerts = 8;
        int triVerts = 12;
        ByteBuffer src = ByteBuffer.allocateDirect(quadVerts * stride).order(ByteOrder.nativeOrder());
        for (int v = 0; v < quadVerts; v++) {
            int off = v * stride;
            src.putFloat(off, (float) (v + 1));
            src.putFloat(off + 4, (float) (v * 2));
            src.putFloat(off + 8, (float) (v * 3));
            src.putLong(off + 12, 0xCAFE000000000000L + v);
            src.putLong(off + 20, 0xBEEF000000000000L + v);
        }
        src.position(0);
        src.limit(quadVerts * stride);

        int posX = 272; // originX = 256, localX = 16
        int posY = 64;  // localY = 64
        int posZ = -16; // originZ = -128, localZ = 112

        ByteBuffer workerBaked = ChunkRegionManager.bakeChunkToRegionTriangles(src, posX, posY, posZ);
        assertNotNull(workerBaked);
        assertEquals(triVerts * stride, workerBaked.limit());

        ByteBuffer directExpected = ByteBuffer.allocateDirect(triVerts * stride).order(ByteOrder.nativeOrder());
        ChunkRegionManager.transformBlockQuadsToTriangles(src, quadVerts, 16.0f, 64.0f, 112.0f, directExpected);

        for (int b = 0; b < triVerts * stride; b++) {
            assertEquals("Byte mismatch at offset " + b, directExpected.get(b), workerBaked.get(b));
        }

        ChunkRegionManager.releaseWorkerTriBuffer(workerBaked);
        ByteBuffer recycled = ChunkRegionManager.acquireWorkerTriBuffer(triVerts * stride);
        assertSame("Worker triangle buffer should be recycled from lock-free pool", workerBaked, recycled);
        ChunkRegionManager.releaseWorkerTriBuffer(recycled);
    }

    @Test
    public void testFastFontBatcherBufferLimitResetAcrossVariableLengths() {
        // Régression v4.5.14 + Vague 1.2 (4 sommets indexés par glyphe) :
        // une chaîne courte (2 glyphes -> 2*4*24=192) suivie d'une chaîne longue (64 glyphes -> 64*4*24=6144)
        // ne doit JAMAIS lever IndexOutOfBoundsException sur ByteBuffer.putFloat !
        FastFontBatcher.finishFlushReset();
        for (int i = 0; i < 2; i++) {
            FastFontBatcher.appendAsciiGlyph(7, i * 6.0F, 10.0F, 8, 16, 5.99F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
        }
        ByteBuffer shortSlice = FastFontBatcher.prepareFlushSliceForTest();
        assertEquals(2 * 4 * 24, shortSlice.limit());

        for (int i = 0; i < 64; i++) {
            FastFontBatcher.appendAsciiGlyph(7, i * 6.0F, 20.0F, 8, 16, 5.99F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
        }
        ByteBuffer longSlice = FastFontBatcher.prepareFlushSliceForTest();
        assertEquals(64 * 4 * 24, longSlice.limit());

        // Décorations §m/§n batchées (4 sommets par quad)
        FastFontBatcher.appendDecorationQuad(0.0F, 4.0F, 24.0F, 5.0F, 1.0F, 1.0F, 1.0F, 1.0F);
        assertTrue(FastFontBatcher.hasPendingDecorations());
        ByteBuffer decorSlice = FastFontBatcher.prepareDecorSliceForTest();
        assertEquals(4 * 24, decorSlice.limit());
        assertFalse(FastFontBatcher.hasPendingDecorations());

        // Ring VBO wrap-around
        FastFontBatcher.resetRingCursorForTest();
        assertEquals(0, FastFontBatcher.allocateRingSliceVertsForTest(16000));
        assertEquals(16000, FastFontBatcher.allocateRingSliceVertsForTest(4000));
        assertEquals(0, FastFontBatcher.allocateRingSliceVertsForTest(4000));

        FastFontBatcher.finishFlushReset();
        assertEquals(longSlice.capacity(), longSlice.limit());
        assertEquals(0, longSlice.position());
    }

    @Test
    public void testNativeBorderlessDefaultVsDwmSafeOptInAndCaseInsensitiveZinkPatch() {
        // Défaut : résolution native exacte (MPO / Hardware Independent Flip + Alt-Tab sans écran noir)
        assertArrayEquals(
                new int[]{0, 0, 1920, 1080},
                BorderlessWindowHelper.resolveBorderlessBounds(1920, 1080, false, 0, 0, 1920, 1080)
        );
        // Opt-in DWM-safe (+1 px pour anciens pilotes Win10)
        assertArrayEquals(
                new int[]{0, 0, 1920, 1081},
                BorderlessWindowHelper.resolveBorderlessBounds(1920, 1080, true, 0, 0, 1920, 1080)
        );

        // Patcher PE insensible à la casse ASCII ("OPENGL32.DLL\0" et "OpenGL32.dll\0")
        byte[] peData = "hdr\0OPENGL32.DLL\0mid\0OpenGL32.dll\0tail".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        assertEquals(2, VulkanBackendHelper.patchOpenGlDllNameBytes(peData));
        String patchedStr = new String(peData, java.nio.charset.StandardCharsets.US_ASCII);
        assertFalse(patchedStr.toLowerCase(Locale.ROOT).contains("opengl32.dll"));
        assertTrue(patchedStr.contains("zinkgl32.dll\0mid\0zinkgl32.dll\0"));
    }

    @Test
    public void testFastCameraMatricesAndIndirectDrawCommandsAndDeferredFree() {
        // 1. FastCameraMatrices : PROJECTION + MODELVIEW + VIEWPORT en pur Java
        FastCameraMatrices.setViewport(0, 0, 1920, 1080);
        FastCameraMatrices.beginCameraSetup(org.lwjgl.opengl.GL11.GL_PROJECTION);
        FastCameraMatrices.onLoadIdentity();
        FastCameraMatrices.onPerspective(70.0F, 1920.0F / 1080.0F, 0.05F, 256.0F);
        FastCameraMatrices.onMatrixMode(org.lwjgl.opengl.GL11.GL_MODELVIEW);
        FastCameraMatrices.onLoadIdentity();
        FastCameraMatrices.onTranslate(0.0F, 0.0F, -0.1F);
        FastCameraMatrices.onRotate(90.0F, 0.0F, 1.0F, 0.0F);
        FastCameraMatrices.endCameraSetup();
        assertTrue(FastCameraMatrices.isValid());
        float[] proj = FastCameraMatrices.getProjectionArrayForTest();
        float[] mv = FastCameraMatrices.getModelviewArrayForTest();
        assertEquals(-1.0F, proj[11], 1e-6F);
        assertEquals(0.0F, mv[0], 1e-5F);
        assertEquals(-1.0F, mv[2], 1e-5F);
        assertEquals(1.0F, mv[8], 1e-5F);
        assertEquals(-0.1F, mv[14], 1e-5F);

        // 2. Encodeur DrawElementsIndirectCommand (y compris découpage > 65 536 sommets)
        int[] firsts = new int[]{0, 1024};
        int[] counts = new int[]{400, 70000}; // 400 -> 600 indices ; 70000 -> 65536 (98304 idx) + 4464 (6696 idx)
        ByteBuffer cmdBuf = ByteBuffer.allocateDirect(8 * ChunkRegionManager.INDIRECT_CMD_BYTES).order(ByteOrder.nativeOrder());
        int emitted = ChunkRegionManager.encodeIndirectCommands(firsts, counts, 2, cmdBuf);
        assertEquals(3, emitted);
        // Cmd 0
        assertEquals(600, cmdBuf.getInt(0));
        assertEquals(1, cmdBuf.getInt(4));
        assertEquals(0, cmdBuf.getInt(8));
        assertEquals(0, cmdBuf.getInt(12));
        // Cmd 1
        assertEquals(98304, cmdBuf.getInt(20));
        assertEquals(1024, cmdBuf.getInt(32));
        // Cmd 2
        assertEquals(6696, cmdBuf.getInt(40));
        assertEquals(1024 + 65536, cmdBuf.getInt(52));

        // 3. Libération différée 3 frames dans RegionLayerArena
        ChunkRegionManager.clearDeferredFreesForTest();
        RegionLayerArena testArena = new RegionLayerArena(999L, 0, 0, 0, true);
        testArena.vboId = 42; // ID factice pour test sans contexte GL
        int slot = testArena.allocator.allocate(128);
        assertEquals(1, testArena.allocator.getLiveAllocations());
        ChunkRegionManager.scheduleDeferredFreeForTest(testArena, slot, 128, 10L);
        ChunkRegionManager.drainDeferredFrees(12L, 1000L);
        assertEquals("Ne doit pas libérer avant 3 frames", 1, testArena.allocator.getLiveAllocations());
        ChunkRegionManager.drainDeferredFrees(13L, 2000L);
        assertEquals("Doit libérer à frame+3", 0, testArena.allocator.getLiveAllocations());
        assertEquals(2000L, testArena.emptySinceMs);
        ChunkRegionManager.clearDeferredFreesForTest();
    }

    @Test
    public void testWave3OcclusionDda3DThinWallAndF5Offset() {
        // Mur d'exactement 1 bloc d'épaisseur à x=25, à 50 m entre caméra et cible
        OcclusionCuller.VoxelOpaquePredicate wallAtX25 = new OcclusionCuller.VoxelOpaquePredicate() {
            @Override
            public boolean isOpaqueFullCube(int bx, int by, int bz) {
                return bx == 25 && by >= 60 && by <= 70 && bz >= -10 && bz <= 10;
            }
        };
        assertTrue("Le DDA 3D ne doit jamais sauter un mur d'1 bloc à 50 m",
                OcclusionCuller.traceDda3D(0.5D, 65.5D, 0.5D, 50.5D, 65.5D, 0.5D, wallAtX25));
        // Rayon diagonal traversant x=25 à z=5
        assertTrue("Le DDA 3D diagonal doit toucher le mur d'1 bloc",
                OcclusionCuller.traceDda3D(0.5D, 65.5D, 0.5D, 50.5D, 66.0D, 10.5D, wallAtX25));
        // Offset caméra F5 au-dessus du mur (y=72) : la cible est visible depuis la caméra F5
        assertFalse("La caméra F5 au-dessus du mur doit voir la cible sans blocage",
                OcclusionCuller.traceDda3D(0.5D, 72.5D, 0.5D, 50.5D, 72.5D, 0.5D, wallAtX25));
        // Ouverture dans le mur (z=12) : non bloqué
        assertFalse("Un rayon passant hors du mur ne doit pas être bloqué",
                OcclusionCuller.traceDda3D(0.5D, 65.5D, 12.5D, 50.5D, 65.5D, 12.5D, wallAtX25));
    }

    @Test
    public void testWave3SmartAnimationsBitmaskNo16sExpiration() {
        SmartAnimations.resetForTest();
        // Simule 400 ticks (= 20 secondes > 16 s) avec un joueur immobile regardant un chunk contenant les bits 5 et 70
        long mask0 = 1L << 5;
        long mask1 = 1L << (70 - 64);
        for (int t = 0; t < 400; t++) {
            SmartAnimations.onFrameStart();
            SmartAnimations.recordVisibleMasks(mask0, mask1);
            SmartAnimations.beginTickForTest(false);
            assertTrue("Bit 5 doit rester animé au tick " + t, SmartAnimations.isBitActiveForTest(5));
            assertTrue("Bit 70 doit rester animé au tick " + t, SmartAnimations.isBitActiveForTest(70));
            assertFalse("Bit 9 non visible doit rester inactif", SmartAnimations.isBitActiveForTest(9));
            assertTrue(SmartAnimations.hasAnyAnimationThisTick());
        }
        // Le joueur détourne le regard (nouvelle frame sans masque visible)
        SmartAnimations.onFrameStart();
        SmartAnimations.beginTickForTest(false);
        assertFalse("Bit 5 doit s'arrêter dès qu'aucun chunk visible ne le contient", SmartAnimations.isBitActiveForTest(5));
        assertFalse("Bit 70 doit s'arrêter dès qu'aucun chunk visible ne le contient", SmartAnimations.isBitActiveForTest(70));
        assertFalse(SmartAnimations.hasAnyAnimationThisTick());
        SmartAnimations.resetForTest();
    }

    @Test
    public void testWave3IslandCoreBitParallelDilationMatchesScalar() {
        long[] src = new long[64];
        java.util.Random rng = new java.util.Random(42L);
        for (int i = 0; i < 64; i++) {
            src[i] = rng.nextLong() & rng.nextLong(); // ~25% bits actifs incluant toutes les bordures
        }
        // Force les 8 coins de la section 16x16x16
        int[] corners = new int[]{
                IslandCoreCuller.packLocal(0, 0, 0),
                IslandCoreCuller.packLocal(15, 0, 0),
                IslandCoreCuller.packLocal(0, 15, 0),
                IslandCoreCuller.packLocal(15, 15, 15),
                IslandCoreCuller.packLocal(0, 7, 15),
                IslandCoreCuller.packLocal(15, 8, 3)
        };
        for (int idx : corners) {
            src[idx >>> 6] |= (1L << (idx & 63));
        }

        long[] expected = new long[64];
        for (int idx = 0; idx < 4096; idx++) {
            if ((src[idx >>> 6] & (1L << (idx & 63))) != 0L) {
                expected[idx >>> 6] |= (1L << (idx & 63));
                int lx = idx & 15;
                int lz = (idx >>> 4) & 15;
                int ly = (idx >>> 8) & 15;
                if (lx > 0) expected[(idx - 1) >>> 6] |= (1L << ((idx - 1) & 63));
                if (lx < 15) expected[(idx + 1) >>> 6] |= (1L << ((idx + 1) & 63));
                if (lz > 0) expected[(idx - 16) >>> 6] |= (1L << ((idx - 16) & 63));
                if (lz < 15) expected[(idx + 16) >>> 6] |= (1L << ((idx + 16) & 63));
                if (ly > 0) expected[(idx - 256) >>> 6] |= (1L << ((idx - 256) & 63));
                if (ly < 15) expected[(idx + 256) >>> 6] |= (1L << ((idx + 256) & 63));
            }
        }

        long[] actual = new long[64];
        IslandCoreCuller.dilate6NeighborsBitParallel(src, actual);
        assertArrayEquals("La dilatation bit-parallèle 64 mots doit être bit-à-bit identique à la boucle 4 096", expected, actual);
    }

    @Test
    public void testWave3FastArrayQueueListAndItemQuadExpansion() {
        FastArrayQueueList<Integer> q = new FastArrayQueueList<Integer>(16);
        for (int i = 0; i < 10; i++) q.add(i);
        for (int i = 0; i < 5; i++) assertEquals(Integer.valueOf(i), q.poll());
        // Force wrap-around + croissance dynamique
        for (int i = 10; i < 40; i++) q.add(i);
        assertEquals(35, q.size());
        for (int i = 5; i < 40; i++) assertEquals(Integer.valueOf(i), q.poll());
        assertTrue(q.isEmpty());
        assertNull(q.poll());

        // Vérifie expandQuads28ToTriangles (0,1,2, 2,3,0)
        ByteBuffer quadBuf = ByteBuffer.allocateDirect(4 * 28).order(ByteOrder.nativeOrder());
        for (int v = 0; v < 4; v++) {
            quadBuf.putFloat(v * 28, (float) (v + 1));
            quadBuf.putInt(v * 28 + 24, 100 + v);
        }
        ByteBuffer triBuf = ByteBuffer.allocateDirect(6 * 28).order(ByteOrder.nativeOrder());
        FastItemModelCache.expandQuads28ToTriangles(quadBuf, 1, triBuf);
        assertEquals(6 * 28, triBuf.limit());
        int[] expectedOrder = new int[]{0, 1, 2, 2, 3, 0};
        for (int t = 0; t < 6; t++) {
            assertEquals((float) (expectedOrder[t] + 1), triBuf.getFloat(t * 28), 1e-6F);
            assertEquals(100 + expectedOrder[t], triBuf.getInt(t * 28 + 24));
        }
    }

    @Test
    public void testWave4SixDirectionFacePlanePartitioning() {
        // 7 quads : 1 par direction cardinale CCW (DOWN, UP, NORTH, SOUTH, WEST, EAST) + 1 diagonale (UNASSIGNED)
        int quadCount = 7;
        int quadVerts = quadCount * 4;
        int stride = RegionLayerArena.VERTEX_STRIDE_BYTES;
        ByteBuffer src = ByteBuffer.allocateDirect(quadVerts * stride).order(ByteOrder.nativeOrder());

        // Quad 0 : DOWN (-Y) -> v0=(0,0,1), v1=(0,0,0), v2=(1,0,0), v3=(1,0,1) => e1 x e2 = (0,-1,0)
        putTestQuad(src, 0, 0,0,1, 0,0,0, 1,0,0, 1,0,1, 100);
        // Quad 1 : UP (+Y) -> v0=(0,1,0), v1=(0,1,1), v2=(1,1,1), v3=(1,1,0) => e1 x e2 = (0,+1,0)
        putTestQuad(src, 1, 0,1,0, 0,1,1, 1,1,1, 1,1,0, 101);
        // Quad 2 : NORTH (-Z) -> v0=(1,1,0), v1=(1,0,0), v2=(0,0,0), v3=(0,1,0) => e1 x e2 = (0,0,-1)
        putTestQuad(src, 2, 1,1,0, 1,0,0, 0,0,0, 0,1,0, 102);
        // Quad 3 : SOUTH (+Z) -> v0=(0,1,1), v1=(0,0,1), v2=(1,0,1), v3=(1,1,1) => e1 x e2 = (0,0,+1)
        putTestQuad(src, 3, 0,1,1, 0,0,1, 1,0,1, 1,1,1, 103);
        // Quad 4 : WEST (-X) -> v0=(0,1,0), v1=(0,0,0), v2=(0,0,1), v3=(0,1,1) => e1 x e2 = (-1,0,0)
        putTestQuad(src, 4, 0,1,0, 0,0,0, 0,0,1, 0,1,1, 104);
        // Quad 5 : EAST (+X) -> v0=(1,1,1), v1=(1,0,1), v2=(1,0,0), v3=(1,1,0) => e1 x e2 = (+1,0,0)
        putTestQuad(src, 5, 1,1,1, 1,0,1, 1,0,0, 1,1,0, 105);
        // Quad 6 : DIAGONAL (croix herbe/fleur 45°) -> UNASSIGNED (bucket 6)
        putTestQuad(src, 6, 0,0,0, 1,0,1, 1,1,1, 0,1,0, 106);

        for (int b = 0; b < 7; b++) {
            assertEquals("Bucket direction mismatch for quad " + b, b, ChunkRegionManager.classifyQuadFace(src, b * 112));
        }

        ByteBuffer dstQuads = ByteBuffer.allocateDirect(quadVerts * stride).order(ByteOrder.nativeOrder());
        int[] qStarts = new int[7];
        int[] qCounts = new int[7];
        ChunkRegionManager.partitionAndTransformQuads(src, quadVerts, 16.0F, 64.0F, 32.0F, dstQuads, qStarts, qCounts);
        for (int b = 0; b < 7; b++) {
            assertEquals(b * 4, qStarts[b]);
            assertEquals(4, qCounts[b]);
            assertEquals(100 + b, dstQuads.getInt((b * 4) * stride + 24));
        }
        // Vérifie la translation régionale anti-couture (+16, +64, +32) sur quad 0 v0=(0,0,1)
        float antiSeam = ChunkRegionManager.ANTI_SEAM_SCALE;
        assertEquals(16.0F + 8.0F + (0.0F - 8.0F) * antiSeam, dstQuads.getFloat(0), 1e-4F);
        assertEquals(64.0F + 8.0F + (0.0F - 8.0F) * antiSeam, dstQuads.getFloat(4), 1e-4F);
        assertEquals(32.0F + 8.0F + (1.0F - 8.0F) * antiSeam, dstQuads.getFloat(8), 1e-4F);

        // Vérifie la fusion des plages de faces contiguës dans RegionLayerArena.addDrawCommand
        RegionLayerArena coalesceArena = new RegionLayerArena(777L, 0, 0, 0, true);
        coalesceArena.addDrawCommand(100, 16);
        coalesceArena.addDrawCommand(116, 24);
        coalesceArena.addDrawCommand(200, 12);
        assertEquals(2, coalesceArena.batchSize);
        assertEquals(100, coalesceArena.batchFirst[0]);
        assertEquals(40, coalesceArena.batchCount[0]);
        assertEquals(200, coalesceArena.batchFirst[1]);
        assertEquals(12, coalesceArena.batchCount[1]);

        ByteBuffer dstTris = ByteBuffer.allocateDirect(quadCount * 6 * stride).order(ByteOrder.nativeOrder());
        int[] tStarts = new int[7];
        int[] tCounts = new int[7];
        int totalTriVerts = ChunkRegionManager.partitionAndTransformQuadsToTriangles(src, quadVerts, 16.0F, 64.0F, 32.0F, dstTris, tStarts, tCounts);
        assertEquals(quadCount * 6, totalTriVerts);
        for (int b = 0; b < 7; b++) {
            assertEquals(b * 6, tStarts[b]);
            assertEquals(6, tCounts[b]);
            assertEquals(100 + b, dstTris.getInt((b * 6) * stride + 24));
        }
    }

    private static void putTestQuad(
            ByteBuffer buf, int quadIdx,
            float x0, float y0, float z0,
            float x1, float y1, float z1,
            float x2, float y2, float z2,
            float x3, float y3, float z3,
            int tag
    ) {
        int base = quadIdx * 112;
        float[] coords = new float[]{x0, y0, z0, x1, y1, z1, x2, y2, z2, x3, y3, z3};
        for (int v = 0; v < 4; v++) {
            int off = base + v * 28;
            buf.putFloat(off, coords[v * 3]);
            buf.putFloat(off + 4, coords[v * 3 + 1]);
            buf.putFloat(off + 8, coords[v * 3 + 2]);
            buf.putInt(off + 24, tag);
        }
    }

    @Test
    public void testWave4FastScoreboardRevisionAndClear() {
        int rev0 = FastScoreboardRenderer.getRevisionForTest();
        FastScoreboardRenderer.notifyScoreboardMutated();
        assertEquals(rev0 + 1, FastScoreboardRenderer.getRevisionForTest());
        // LUT RED_POINTS_LUT renvoie la même instance String sans allocation
        assertSame(FastScoreboardRenderer.formatRedPoints(15), FastScoreboardRenderer.formatRedPoints(15));
        assertEquals("\u00a7c0", FastScoreboardRenderer.formatRedPoints(0));
        assertEquals("\u00a7c99", FastScoreboardRenderer.formatRedPoints(99));
        FastScoreboardRenderer.clearCache();
        assertFalse("clearCache() doit libérer toutes les références cachées", FastScoreboardRenderer.hasCachedReferencesForTest());
    }

    @Test
    public void testWave4SmoothFontNoDoubleBake() {
        dev.purefps.client.ui.SmoothFontRenderer sf = dev.purefps.client.ui.SmoothFontRenderer.small();
        int before = sf.getBakeCountForTest();
        assertTrue(sf.getHeight() > 0.0F);
        assertTrue(sf.getStringWidth("PureFPS 600 FPS") > 0.0F);
        int afterFirst = sf.getBakeCountForTest();
        assertEquals("ensureMetrics() doit cuire l'atlas exactement 1 fois", before == 0 ? 1 : before, afterFirst);
        assertTrue("L'image d'atlas doit être conservée pour upload GPU sans double cuisson", sf.hasPendingAtlasImageForTest());
        // Deuxième appel getStringWidth ne doit pas recuire
        assertTrue(sf.getStringWidth("Vulkan Zink") > 0.0F);
        assertEquals(afterFirst, sf.getBakeCountForTest());
    }

    @Test
    public void testWave4TntTimerLutAndRegexFreeSearchNormalize() {
        assertSame("TntTimerRenderer.formatSeconds doit renvoyer l'entrée LUT statique",
                TntTimerRenderer.formatSeconds(2.60F), TntTimerRenderer.formatSeconds(2.60F));
        assertEquals("0.00s", TntTimerRenderer.formatSeconds(0.0F));
        assertEquals("2.60s", TntTimerRenderer.formatSeconds(2.60F));
        assertEquals("4.00s", TntTimerRenderer.formatSeconds(4.00F));

        // Normalisation sans Regex (accents + UK -> US)
        assertEquals("color armor center favorite optimize",
                dev.purefps.module.MashModule.normalizeSearch("Colour / Armour — Centréd, Favourite & Optimise!"));
        assertEquals("memoire coeur fenetre",
                dev.purefps.module.MashModule.normalizeSearch("Mémoire Cœur Fenêtre"));
    }

    @Test
    public void testEphemeralSessionBridgeValidationAndBurn() throws Exception {
        java.io.File tmpDir = java.nio.file.Files.createTempDirectory("purefps_tok_test").toFile();
        tmpDir.deleteOnExit();

        java.io.File validToken = new java.io.File(tmpDir, ".session_token_1234_abcd.tmp");
        java.nio.file.Files.write(validToken.toPath(), "eyJ_test_token_value".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(EphemeralSessionBridge.isAllowedTokenFile(validToken));
        String read = EphemeralSessionBridge.readAndBurnTokenFile(validToken);
        assertEquals("eyJ_test_token_value", read);
        assertFalse("Le fichier jeton éphémère doit être supprimé après lecture", validToken.exists());

        java.io.File wrongName = new java.io.File(tmpDir, "not_a_session_token.txt");
        java.nio.file.Files.write(wrongName.toPath(), "secret".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        wrongName.deleteOnExit();
        assertFalse(EphemeralSessionBridge.isAllowedTokenFile(wrongName));
        assertNull(EphemeralSessionBridge.readAndBurnTokenFile(wrongName));
        assertTrue("Un fichier non autorisé ne doit pas être détruit par readAndBurnTokenFile", wrongName.exists());

        java.io.File oversized = new java.io.File(tmpDir, ".session_token_oversized.tmp");
        byte[] big = new byte[20 * 1024];
        java.util.Arrays.fill(big, (byte) 'A');
        java.nio.file.Files.write(oversized.toPath(), big);
        assertNull(EphemeralSessionBridge.readAndBurnTokenFile(oversized));
        assertFalse("Un fichier jeton trop volumineux doit être brûlé", oversized.exists());
    }

    @Test
    public void testQuickServerLaunchBridgeSanitizationAndExpiry() throws Exception {
        assertTrue(QuickServerLaunchBridge.isValidServerHostPort("mc.hypixel.net"));
        assertTrue(QuickServerLaunchBridge.isValidServerHostPort("mc.hypixel.net:25565"));
        assertTrue(QuickServerLaunchBridge.isValidServerHostPort("minemen.club"));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort("-Xmx4G"));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort("mc.hypixel.net\r\n--accessToken"));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort("evil.example/path"));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort(".leading.dot"));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort(""));
        assertFalse(QuickServerLaunchBridge.isValidServerHostPort(null));

        java.io.File mcDir = java.nio.file.Files.createTempDirectory("purefps_qs_test").toFile();
        mcDir.deleteOnExit();
        java.io.File cfgDir = new java.io.File(mcDir, "config");
        assertTrue(cfgDir.mkdirs());
        java.io.File bridge = new java.io.File(cfgDir, QuickServerLaunchBridge.QUICK_SERVER_FILE_NAME);

        // 1. Cas valide avec nettoyage des caractères de contrôle dans le nom
        QuickServerLaunchBridge.resetForTest();
        java.nio.file.Files.write(bridge.toPath(), "mc.hypixel.net\nHypixel\u0007Network\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        QuickServerLaunchBridge.TargetServer ok = QuickServerLaunchBridge.consumePendingServer(mcDir, bridge.lastModified() + 500L);
        assertNotNull(ok);
        assertEquals("mc.hypixel.net", ok.hostPort);
        assertEquals("HypixelNetwork", ok.name);
        assertFalse(bridge.exists());

        // 2. Rejet du décalage horaire futur abusif (> 5s dans le futur)
        QuickServerLaunchBridge.resetForTest();
        java.nio.file.Files.write(bridge.toPath(), "mc.hypixel.net\nHypixel\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(QuickServerLaunchBridge.consumePendingServer(mcDir, bridge.lastModified() - 30_000L));
        assertFalse(bridge.exists());

        // 3. Rejet d'un hôte commençant par '-'
        QuickServerLaunchBridge.resetForTest();
        java.nio.file.Files.write(bridge.toPath(), "-Dmalicious=true\nBad\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertNull(QuickServerLaunchBridge.consumePendingServer(mcDir, bridge.lastModified() + 100L));
    }

    @Test
    public void testVulkanBackendHelperZinkDllAllowlistFailClosed() throws Exception {
        java.io.File nativesDir = java.nio.file.Files.createTempDirectory("purefps_zink_natives").toFile();
        nativesDir.deleteOnExit();
        java.io.File otherDir = java.nio.file.Files.createTempDirectory("purefps_zink_other").toFile();
        otherDir.deleteOnExit();

        java.io.File validZink = new java.io.File(nativesDir, "zinkgl32.dll");
        java.io.File validOpenGl = new java.io.File(nativesDir, "opengl32.dll");
        java.io.File wrongName = new java.io.File(nativesDir, "kernel32.dll");
        java.io.File wrongDir = new java.io.File(otherDir, "zinkgl32.dll");
        java.nio.file.Files.write(validZink.toPath(), new byte[]{0x4D, 0x5A});
        java.nio.file.Files.write(validOpenGl.toPath(), new byte[]{0x4D, 0x5A});
        java.nio.file.Files.write(wrongName.toPath(), new byte[]{0x4D, 0x5A});
        java.nio.file.Files.write(wrongDir.toPath(), new byte[]{0x4D, 0x5A});
        validZink.deleteOnExit();
        validOpenGl.deleteOnExit();
        wrongName.deleteOnExit();
        wrongDir.deleteOnExit();

        assertTrue(VulkanBackendHelper.isAllowedZinkDllFile(validZink, nativesDir.getAbsolutePath()));
        assertTrue(VulkanBackendHelper.isAllowedZinkDllFile(validOpenGl, nativesDir.getAbsolutePath()));
        assertFalse("Doit échouer en fail-closed si org.lwjgl.librarypath est vide",
                VulkanBackendHelper.isAllowedZinkDllFile(validZink, ""));
        assertFalse("Doit échouer en fail-closed si org.lwjgl.librarypath est null",
                VulkanBackendHelper.isAllowedZinkDllFile(validZink, null));
        assertFalse("Nom de DLL hors liste blanche doit être refusé",
                VulkanBackendHelper.isAllowedZinkDllFile(wrongName, nativesDir.getAbsolutePath()));
        assertFalse("DLL hors du dossier natifs LWJGL doit être refusée",
                VulkanBackendHelper.isAllowedZinkDllFile(wrongDir, nativesDir.getAbsolutePath()));
    }

    @Test
    public void testAutoGgHypixelHostFilterAndDelayScheduling() {
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("mc.hypixel.net"));
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("hypixel.net"));
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("stuck.hypixel.net:25565"));
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("MC.HYPIXEL.NET."));
        assertFalse(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("evilhypixel.net"));
        assertFalse(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("hypixel.net.evil.com"));
        assertFalse(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("minemen.club"));
        assertFalse(dev.purefps.client.ClientEventBridge.isHypixelServerAddress(""));
        assertFalse(dev.purefps.client.ClientEventBridge.isHypixelServerAddress(null));

        dev.purefps.client.ClientEventBridge.clearPendingAutoGg();
        dev.purefps.client.ClientEventBridge.scheduleAutoGg("Good Game", 1.2F, 10_000L);
        assertNull("AutoGG ne doit pas partir à 0 ms",
                dev.purefps.client.ClientEventBridge.pollDueAutoGgForTest(10_000L));
        assertNull("AutoGG ne doit pas partir avant delay_s",
                dev.purefps.client.ClientEventBridge.pollDueAutoGgForTest(11_199L));
        assertEquals("/ac Good Game",
                dev.purefps.client.ClientEventBridge.pollDueAutoGgForTest(11_200L));
        assertNull("La file AutoGG doit être vidée après envoi",
                dev.purefps.client.ClientEventBridge.pollDueAutoGgForTest(12_000L));
    }

    @Test
    public void testSmoothFontRendererCpuVertsLimitResetAcrossBatches() {
        dev.purefps.client.ui.SmoothFontRenderer font = dev.purefps.client.ui.SmoothFontRenderer.uiSmall();
        // Lot #1 court (ex: "MASH") qui laisse volontairement CPU_VERTS.limit() réduit à 4 * 96 octets
        int shortQuads = font.emitVboQuadsAndSimulateFlushForTest("MASH", true);
        assertEquals(4, shortQuads);
        // Lot #2 plus long (ex: "1.0.2  ·  1.8.9  ·  VULKAN BETA") : ne doit JAMAIS lever IndexOutOfBoundsException
        int longQuads = font.emitVboQuadsAndSimulateFlushForTest("1.0.2  \u00B7  1.8.9  \u00B7  VULKAN BETA", true);
        assertTrue("Le second lot plus long doit émettre tous ses glyphes", longQuads > 20);
        // Nettoyage propre
        assertEquals(2, font.emitVboQuadsAndSimulateFlushForTest("OK", false));
    }

    @Test
    public void testChunkRegionEncodeIndirectCommandsResetsLimitAcrossFrames() {
        ByteBuffer scratch = ByteBuffer.allocateDirect(64 * 20).order(ByteOrder.nativeOrder());
        int[] firstSmall = new int[]{0, 128};
        int[] countSmall = new int[]{128, 256};
        int emittedSmall = ChunkRegionManager.encodeIndirectCommands(firstSmall, countSmall, 2, scratch);
        assertEquals(2, emittedSmall);
        assertEquals(40, scratch.limit());

        // Frame suivante avec plus de chunks visibles sur le MÊME tampon scratch : ne doit jamais lever IndexOutOfBoundsException
        int[] firstBig = new int[12];
        int[] countBig = new int[12];
        for (int i = 0; i < 12; i++) {
            firstBig[i] = i * 512;
            countBig[i] = 512;
        }
        int emittedBig = ChunkRegionManager.encodeIndirectCommands(firstBig, countBig, 12, scratch);
        assertEquals(12, emittedBig);
        assertEquals(12 * 20, scratch.limit());
        assertEquals(0, scratch.position());
        assertEquals((512 >> 2) * 6, scratch.getInt(0));
        assertEquals(11 * 512, scratch.getInt(11 * 20 + 12));
    }

    @Test
    public void testEntityModelBatcherCpuBufLimitResetAcrossBatches() {
        // Lot #1 court (6 quads = 1 cube) laissant CPU_BUF.limit() réduit à 6 * 192 octets
        int vSmall = EntityModelBatcher.emitQuadsAndSimulateFlushForTest(6, true);
        assertEquals(36, vSmall);
        // Lot #2 plus grand (18 quads = coffre 3 cubes / joueur 12 cubes) : ne doit JAMAIS lever IndexOutOfBoundsException
        int vChest = EntityModelBatcher.emitQuadsAndSimulateFlushForTest(18, true);
        assertEquals(108, vChest);
        int vPlayer = EntityModelBatcher.emitQuadsAndSimulateFlushForTest(72, false);
        assertEquals(432, vPlayer);
    }

    @Test
    public void testPureFPSIoAtomicWriteBoundedReadAndBridgeFreshness() throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "purefps_io_test_" + System.nanoTime());
        File target = new File(new File(dir, "nested"), "sample.cfg");
        try {
            assertTrue(PureFPSIo.writeAtomicUtf8(target, "line1=ok\n"));
            assertTrue(target.isFile());
            String read1 = new String(java.nio.file.Files.readAllBytes(target.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals("line1=ok\n", read1);

            // Remplacement atomique
            assertTrue(PureFPSIo.writeAtomicUtf8(target, "line1=updated\n"));
            String read2 = new String(java.nio.file.Files.readAllBytes(target.toPath()), java.nio.charset.StandardCharsets.UTF_8);
            assertEquals("line1=updated\n", read2);

            // Aucun fichier .tmp orphelin
            File[] siblings = target.getParentFile().listFiles();
            assertNotNull(siblings);
            assertEquals(1, siblings.length);

            // Lecture bornée OK et rejet fail-closed si dépassement
            byte[] okBytes = PureFPSIo.readAllBytesBounded(new java.io.ByteArrayInputStream("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 5);
            assertEquals("hello", new String(okBytes, java.nio.charset.StandardCharsets.UTF_8));
            boolean threw = false;
            try {
                PureFPSIo.readAllBytesBounded(new java.io.ByteArrayInputStream("hello!".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 5);
            } catch (java.io.IOException expected) {
                threw = true;
            }
            assertTrue("readAllBytesBounded must fail closed when stream exceeds maxBytes", threw);

            // Fraîcheur de fichier pont Launcher <-> Mod
            long mtime = target.lastModified();
            assertTrue(PureFPSIo.isFreshBridgeFile(target, mtime + 5_000L, 5_000L, 60_000L, 4096L));
            assertFalse(PureFPSIo.isFreshBridgeFile(target, mtime + 90_000L, 5_000L, 60_000L, 4096L));
            assertFalse(PureFPSIo.isFreshBridgeFile(target, mtime - 10_000L, 5_000L, 60_000L, 4096L));
            assertFalse(PureFPSIo.isFreshBridgeFile(target, mtime + 1_000L, 5_000L, 60_000L, 4L));

            PureFPSIo.deleteQuietly(target);
            assertFalse(target.exists());
        } finally {
            PureFPSIo.deleteQuietly(target);
            PureFPSIo.deleteQuietly(target.getParentFile());
            PureFPSIo.deleteQuietly(dir);
        }
    }

    @Test
    public void testGlStateCacheMergedLightmapAndSafeDeletes() {
        GlStateCache.invalidateAll();
        GlStateCache.boundArrayBuffer = 42;
        GlStateCache.boundFramebuffer = 7;
        assertFalse(GlStateCache.checkAndUpdateLightmap(180.0F, 240.0F));
        assertTrue(GlStateCache.checkAndUpdateLightmap(180.0F, 240.0F));

        GlStateCache.onBufferDeleted(42);
        assertEquals(-1, GlStateCache.boundArrayBuffer);

        GlStateCache.invalidateAll();
        assertEquals(-1, GlStateCache.boundFramebuffer);
        assertFalse("invalidateAll must reset lightmap state", GlStateCache.checkAndUpdateLightmap(180.0F, 240.0F));

        // Destructions no-op sur identifiants invalides (sans contexte GL actif)
        assertEquals(-1, GlStateCache.deleteBufferSafe(-1));
        assertEquals(-1, GlStateCache.deleteBufferSafe(0));
        assertEquals(-1, GlStateCache.deleteVaoSafe(-1));
        assertEquals(-1, GlStateCache.deleteVaoSafe(0));
        assertEquals(0, GlStateCache.deleteProgramSafe(0));
    }

    @Test
    public void testRenderContextsAndWorldLookupCaches() {
        assertEquals(6, WorldLookupCaches.FACINGS.length);
        assertEquals(4, WorldLookupCaches.BLOCK_LAYERS.length);
        assertFalse(WorldLookupCaches.isOpaqueCube((char) 0));
        assertFalse(WorldLookupCaches.isOpaqueFullCube((char) 0));

        BlockPos base = new BlockPos(10, 20, 30);
        BlockPos stdOff = RenderContexts.offsetStandardPos(base, EnumFacing.UP);
        assertEquals(10, stdOff.getX());
        assertEquals(21, stdOff.getY());
        assertEquals(30, stdOff.getZ());

        BlockPos aoOff = RenderContexts.offsetAoPos(base, EnumFacing.EAST);
        assertEquals(11, aoOff.getX());
        assertEquals(20, aoOff.getY());
        assertEquals(30, aoOff.getZ());

        assertEquals(RenderContexts.AO_RING_SIZE, RenderContexts.getAoFaceRing().length);
        assertTrue(RenderContexts.getBoundsFlags().isEmpty());
        assertTrue(RenderContexts.getAoBoundsFlags().isEmpty());

        RenderContexts.clearLivingRefs();
        assertNull(RenderContexts.currentLivingEntity);
        assertEquals(-1.0D, RenderContexts.getViewerDistSqForLayer(null), 1e-6);
    }

    @Test
    public void testMixinBridgesAllDuckInterfacesPublic() {
        Class<?>[] bridges = MixinBridges.class.getDeclaredClasses();
        assertEquals("Expected all 14 Mixin duck interfaces consolidated in MixinBridges", 14, bridges.length);
        for (Class<?> iface : bridges) {
            assertTrue("Expected interface: " + iface.getName(), iface.isInterface());
            assertTrue("Expected public modifier: " + iface.getName(), java.lang.reflect.Modifier.isPublic(iface.getModifiers()));
            assertTrue("Expected at least one bridge method: " + iface.getName(), iface.getDeclaredMethods().length > 0);
        }
    }

    @Test
    public void testFastFontBatcherMultiTextureBucketsShadowBeforeFg() {
        FastFontBatcher.finishFlushReset();
        try {
            // Interleaved ASCII (tex 10) and Unicode (tex 20) in shadow pass + decoration
            FastFontBatcher.setShadowPass(true);
            FastFontBatcher.appendAsciiGlyph(10, 0.0F, 0.0F, 8, 16, 5.99F, 0.0F, 0.2F, 0.2F, 0.2F, 1.0F);
            FastFontBatcher.appendUnicodeGlyph(20, 6.0F, 0.0F, 0.0F, 0.0F, 0.0625F, 0.0625F, 4.0F, 0.0F, 0.2F, 0.2F, 0.2F, 1.0F);
            FastFontBatcher.appendAsciiGlyph(10, 12.0F, 0.0F, 16, 16, 5.99F, 0.0F, 0.2F, 0.2F, 0.2F, 1.0F);
            FastFontBatcher.appendDecorationQuad(0.0F, 7.0F, 18.0F, 8.0F, 0.2F, 0.2F, 0.2F, 1.0F);

            // Foreground pass with ASCII (tex 10), Unicode (tex 20) and a third Unicode page (tex 30) + decoration
            FastFontBatcher.setShadowPass(false);
            FastFontBatcher.appendUnicodeGlyph(30, 0.0F, 0.0F, 0.0F, 0.0F, 0.0625F, 0.0625F, 4.0F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
            FastFontBatcher.appendAsciiGlyph(10, 6.0F, 0.0F, 8, 16, 5.99F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
            FastFontBatcher.appendUnicodeGlyph(20, 12.0F, 0.0F, 0.0F, 0.0F, 0.0625F, 0.0625F, 4.0F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
            FastFontBatcher.appendAsciiGlyph(10, 18.0F, 0.0F, 24, 16, 5.99F, 0.0F, 1.0F, 1.0F, 1.0F, 1.0F);
            FastFontBatcher.appendDecorationQuad(0.0F, 7.0F, 24.0F, 8.0F, 1.0F, 1.0F, 1.0F, 1.0F);

            java.util.List<String> order = FastFontBatcher.drainFlushOrderForTest();
            assertEquals(
                    java.util.Arrays.asList(
                            "shadow:10:8",
                            "shadow:20:4",
                            "shadowDecor:4",
                            "fg:30:4",
                            "fg:10:8",
                            "fg:20:4",
                            "fgDecor:4"
                    ),
                    order
            );
            assertFalse(FastFontBatcher.hasPendingDecorations());
        } finally {
            FastFontBatcher.finishFlushReset();
        }
    }

    @Test
    public void testBorderlessWindowHelperUnfocusedGrace1500ms() {
        assertEquals(1_500_000_000L, BorderlessWindowHelper.UNFOCUSED_GRACE_NS);
        try {
            // Active or uncreated display never enters unfocused limiter
            BorderlessWindowHelper.updateCachedDisplayState(true, true);
            assertFalse(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));

            BorderlessWindowHelper.updateCachedDisplayState(false, false);
            assertFalse(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));

            // Immediately after losing focus -> still inside 1500 ms grace window
            BorderlessWindowHelper.updateCachedDisplayState(true, false);
            assertFalse(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));

            // Just before 1500 ms elapsed -> still inside grace window
            BorderlessWindowHelper.setFocusLostAtNsForTest(
                    System.nanoTime() - (BorderlessWindowHelper.UNFOCUSED_GRACE_NS - 50_000_000L)
            );
            assertFalse(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));

            // At / beyond 1500 ms elapsed -> grace window elapsed
            BorderlessWindowHelper.setFocusLostAtNsForTest(
                    System.nanoTime() - BorderlessWindowHelper.UNFOCUSED_GRACE_NS - 5_000_000L
            );
            assertTrue(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));

            // Regaining focus resets grace tracking
            BorderlessWindowHelper.updateCachedDisplayState(true, true);
            assertFalse(BorderlessWindowHelper.isUnfocusedGraceElapsed(BorderlessWindowHelper.UNFOCUSED_GRACE_NS));
        } finally {
            BorderlessWindowHelper.updateCachedDisplayState(false, true);
        }
    }

    private static class TestInvisibleAwareWither extends net.minecraft.entity.boss.EntityWither {
        boolean testInvisible;

        TestInvisibleAwareWither(net.minecraft.world.World worldIn) {
            super(worldIn);
        }

        @Override
        public boolean isInvisible() {
            return this.testInvisible;
        }
    }

    private static class TestTntPrimed extends net.minecraft.entity.item.EntityTNTPrimed {
        TestTntPrimed(net.minecraft.world.World worldIn) {
            super(worldIn);
        }

        @Override
        public boolean isInvisible() {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T allocateInstanceForTest(Class<T> type) throws Exception {
        java.lang.reflect.Field f = sun.misc.Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        sun.misc.Unsafe unsafe = (sun.misc.Unsafe) f.get(null);
        return (T) unsafe.allocateInstance(type);
    }

    @Test
    public void testSmartChunkUpdateSchedulerDestructiveEntityTrackingAndWitherVisibility() throws Exception {
        SmartChunkUpdateScheduler.clear();
        try {
            net.minecraft.client.multiplayer.WorldClient world =
                    allocateInstanceForTest(net.minecraft.client.multiplayer.WorldClient.class);
            net.minecraft.client.multiplayer.WorldClient otherWorld =
                    allocateInstanceForTest(net.minecraft.client.multiplayer.WorldClient.class);

            net.minecraft.entity.passive.EntityPig ignoredPig =
                    allocateInstanceForTest(net.minecraft.entity.passive.EntityPig.class);
            ignoredPig.worldObj = world;
            TestTntPrimed tnt = allocateInstanceForTest(TestTntPrimed.class);
            tnt.setEntityId(1);
            tnt.worldObj = world;
            tnt.posX = 160.5D;
            tnt.posY = 64.0D;
            tnt.posZ = 160.5D;
            TestTntPrimed wrongWorldTnt = allocateInstanceForTest(TestTntPrimed.class);
            wrongWorldTnt.setEntityId(2);
            wrongWorldTnt.worldObj = otherWorld;
            TestInvisibleAwareWither wither = allocateInstanceForTest(TestInvisibleAwareWither.class);
            wither.setEntityId(3);
            wither.worldObj = world;
            wither.posX = 320.5D;
            wither.posY = 80.0D;
            wither.posZ = -159.5D;
            wither.testInvisible = true;

            // Non-destructive ignored, duplicates deduplicated, invisible EntityWither still registered
            SmartChunkUpdateScheduler.onEntityAdded(null);
            SmartChunkUpdateScheduler.onEntityAdded(ignoredPig);
            SmartChunkUpdateScheduler.onEntityAdded(tnt);
            SmartChunkUpdateScheduler.onEntityAdded(tnt);
            SmartChunkUpdateScheduler.onEntityAdded(wrongWorldTnt);
            SmartChunkUpdateScheduler.onEntityAdded(wither);
            assertEquals(3, SmartChunkUpdateScheduler.getTrackedDestructiveEntityCountForTest());
            assertTrue(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(tnt));
            assertTrue(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(wither));
            assertFalse(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(ignoredPig));

            // Snapshot while wither is invisible: wrong-world pruned, tnt marks (10,4,10), invisible wither does NOT mark (20,5,-10)
            long now = System.currentTimeMillis();
            SmartChunkUpdateScheduler.snapshotWorldPlayersAndProjectilesForTest(world, now);
            assertEquals(2, SmartChunkUpdateScheduler.getTrackedDestructiveEntityCountForTest());
            assertFalse(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(wrongWorldTnt));
            assertTrue(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(wither));
            assertTrue(SmartChunkUpdateScheduler.isUrgentSubchunk(10, 4, 10, now));
            assertFalse(SmartChunkUpdateScheduler.isUrgentSubchunk(20, 5, -10, now));

            // Wither transitions invisible -> visible: now marks (20,5,-10) and neighbors urgent
            wither.testInvisible = false;
            SmartChunkUpdateScheduler.snapshotWorldPlayersAndProjectilesForTest(world, now);
            assertTrue(SmartChunkUpdateScheduler.isUrgentSubchunk(20, 5, -10, now));
            assertTrue(SmartChunkUpdateScheduler.isUrgentSubchunk(21, 5, -10, now));

            // Explicit removal + dead pruning
            SmartChunkUpdateScheduler.onEntityRemoved(tnt);
            assertEquals(1, SmartChunkUpdateScheduler.getTrackedDestructiveEntityCountForTest());
            assertFalse(SmartChunkUpdateScheduler.containsTrackedDestructiveEntityForTest(tnt));
            wither.isDead = true;
            SmartChunkUpdateScheduler.snapshotWorldPlayersAndProjectilesForTest(world, now);
            assertEquals(0, SmartChunkUpdateScheduler.getTrackedDestructiveEntityCountForTest());
        } finally {
            SmartChunkUpdateScheduler.clear();
        }
    }

    private static class TestSkyBiome extends net.minecraft.world.biome.BiomeGenBase {
        int baseColor = 0x112233;

        TestSkyBiome(int id) {
            super(id);
        }

        @Override
        public int getSkyColorByTemp(float currentTemperature) {
            return baseColor;
        }
    }

    private static class TestSkyWorld extends net.minecraft.client.multiplayer.WorldClient {
        TestSkyBiome biome;
        int biomeLookups = 0;

        TestSkyWorld() {
            super(null, null, 0, null, null);
        }

        @Override
        public net.minecraft.world.biome.BiomeGenBase getBiomeGenForCoords(BlockPos pos) {
            biomeLookups++;
            int xMod = (pos.getX() & 1) * 0x05;
            int zMod = (pos.getZ() & 1) * 0x10;
            biome.baseColor = (0x200000 | (zMod << 8) | xMod);
            return biome;
        }
    }

    @Test
    public void testSkyColorCacheHitWhenZDiffersFromYAndInvalidation() throws Exception {
        java.lang.reflect.Field mcField = null;
        for (java.lang.reflect.Field f : net.minecraft.client.Minecraft.class.getDeclaredFields()) {
            if (java.lang.reflect.Modifier.isStatic(f.getModifiers())
                    && f.getType() == net.minecraft.client.Minecraft.class) {
                mcField = f;
                break;
            }
        }
        assertNotNull("Expected static Minecraft singleton field", mcField);
        mcField.setAccessible(true);
        Object prevMc = mcField.get(null);
        int[] prevBlendRanges = net.minecraftforge.common.ForgeModContainer.blendRanges;

        java.io.PrintStream prevOut = System.out;
        java.io.PrintStream prevErr = System.err;
        try {
            if (!net.minecraft.init.Bootstrap.isRegistered()) {
                java.lang.reflect.Field fReg = net.minecraft.init.Bootstrap.class.getDeclaredField("alreadyRegistered");
                fReg.setAccessible(true);
                fReg.setBoolean(null, true);
                net.minecraft.block.Block.registerBlocks();
            }
            net.minecraft.client.Minecraft fakeMc = allocateInstanceForTest(net.minecraft.client.Minecraft.class);
            net.minecraft.client.settings.GameSettings fakeSettings =
                    allocateInstanceForTest(net.minecraft.client.settings.GameSettings.class);
            fakeSettings.fancyGraphics = true;
            fakeSettings.renderDistanceChunks = 1;
            fakeMc.gameSettings = fakeSettings;
            mcField.set(null, fakeMc);
            net.minecraftforge.common.ForgeModContainer.blendRanges = new int[]{0, 1, 2};

            TestSkyBiome fakeBiome = allocateInstanceForTest(TestSkyBiome.class);
            TestSkyWorld fakeWorld = allocateInstanceForTest(TestSkyWorld.class);
            fakeWorld.biome = fakeBiome;

            SkyColorCache.invalidate();
            // z (20) != y (32) : premier appel remplit le cache (3x3 = 9 lookups)
            int c1 = SkyColorCache.getSkyBlendColour(fakeWorld, new BlockPos(10, 32, 20));
            assertEquals(9, fakeWorld.biomeLookups);

            // Même (x, z) avec z != y : cache hit garanti (0 nouveau lookup)
            int c2 = SkyColorCache.getSkyBlendColour(fakeWorld, new BlockPos(10, 32, 20));
            assertEquals(c1, c2);
            assertEquals(9, fakeWorld.biomeLookups);

            // Changement de y uniquement (reste <= 64 pour éviter temperatureNoise sur instance Unsafe) : toujours cache hit
            int c3 = SkyColorCache.getSkyBlendColour(fakeWorld, new BlockPos(10, 48, 20));
            assertEquals(c1, c3);
            assertEquals(9, fakeWorld.biomeLookups);

            // Changement de z : invalidation + recalcul (18 lookups cumulés)
            int c4 = SkyColorCache.getSkyBlendColour(fakeWorld, new BlockPos(10, 32, 21));
            assertEquals(18, fakeWorld.biomeLookups);
            assertNotEquals(c1, c4);

            // invalidate() force un recalcul même à coordonnées identiques (27 lookups cumulés)
            SkyColorCache.invalidate();
            int c5 = SkyColorCache.getSkyBlendColour(fakeWorld, new BlockPos(10, 32, 21));
            assertEquals(c4, c5);
            assertEquals(27, fakeWorld.biomeLookups);
        } finally {
            SkyColorCache.invalidate();
            net.minecraftforge.common.ForgeModContainer.blendRanges = prevBlendRanges;
            mcField.set(null, prevMc);
            System.setOut(prevOut);
            System.setErr(prevErr);
        }
    }

    @Test
    public void testRegionLayerArenaGrowthBoundsAndSigned128RegionKeyPacking() {
        // Croissance doublante jusqu'à 262144, puis pas linéaire borné strictement < 524288 sommets / < 29360128 octets
        assertEquals(65536, RegionLayerArena.computeGrownCapacity(32768, 40000));
        assertEquals(262144, RegionLayerArena.computeGrownCapacity(131072, 200000));
        assertEquals(262144, RegionLayerArena.computeGrownCapacity(262144, 262144));

        int step1 = RegionLayerArena.computeGrownCapacity(262144, 262145);
        assertEquals(262144 + 131072, step1);
        assertTrue(step1 < 524288);
        assertTrue((long) step1 * RegionLayerArena.VERTEX_STRIDE_BYTES < 29360128L);

        int step2 = RegionLayerArena.computeGrownCapacity(step1, step1 + 1);
        assertEquals(RegionLayerArena.MAX_SOFT_CAPACITY_VERTICES, step2);
        assertTrue(step2 < 524288);
        assertTrue((long) step2 * RegionLayerArena.VERTEX_STRIDE_BYTES < 29360128L);

        // Dépassement exceptionnel au-delà du plafond doux : pas serré de 32768 (pas de doublement à 1048576)
        int overflow = RegionLayerArena.computeGrownCapacity(step2, 524289);
        assertTrue(overflow >= 524289 && overflow <= 524289 + 32768);
        assertTrue(overflow < 1048576);

        // Clés de région signées 128x128 : alignement et absence de collision sur coordonnées négatives
        long r00 = ChunkRegionManager.packRegionKeyForTest(0, 0);
        assertEquals(r00, ChunkRegionManager.packRegionKeyForTest(127, 127));
        assertNotEquals(r00, ChunkRegionManager.packRegionKeyForTest(128, 0));
        assertNotEquals(r00, ChunkRegionManager.packRegionKeyForTest(0, 128));

        long rNeg = ChunkRegionManager.packRegionKeyForTest(-1, -1);
        assertEquals(rNeg, ChunkRegionManager.packRegionKeyForTest(-128, -128));
        assertNotEquals(rNeg, r00);
        assertNotEquals(rNeg, ChunkRegionManager.packRegionKeyForTest(-129, -1));
        assertNotEquals(rNeg, ChunkRegionManager.packRegionKeyForTest(-1, -129));
        assertNotEquals(ChunkRegionManager.packRegionKeyForTest(-1, 0), ChunkRegionManager.packRegionKeyForTest(0, -1));

        java.util.HashSet<Long> seen = new java.util.HashSet<Long>();
        for (int rx = -16; rx <= 16; rx++) {
            for (int rz = -16; rz <= 16; rz++) {
                long kMin = ChunkRegionManager.packRegionKeyForTest(rx * 128, rz * 128);
                long kMax = ChunkRegionManager.packRegionKeyForTest(rx * 128 + 127, rz * 128 + 127);
                assertEquals(kMin, kMax);
                assertTrue("Region key collision for (" + rx + "," + rz + ")", seen.add(kMin));
            }
        }
        assertEquals(33 * 33, seen.size());
    }

    @Test
    public void testPureFPSConfigInitIdempotent() throws Exception {
        java.lang.reflect.Field fInit = PureFPSConfig.class.getDeclaredField("initialized");
        java.lang.reflect.Field fConfigFile = PureFPSConfig.class.getDeclaredField("configFile");
        java.lang.reflect.Field fLastMod = PureFPSConfig.class.getDeclaredField("loadedFileLastModified");
        fInit.setAccessible(true);
        fConfigFile.setAccessible(true);
        fLastMod.setAccessible(true);

        boolean prevInit = fInit.getBoolean(null);
        File prevConfigFile = (File) fConfigFile.get(null);
        long prevLastMod = fLastMod.getLong(null);
        int prevMaxParticles = PureFPSConfig.maxParticlesPerLayer;

        File tmpDirA = java.nio.file.Files.createTempDirectory("purefps-cfg-a-").toFile();
        File tmpDirB = java.nio.file.Files.createTempDirectory("purefps-cfg-b-").toFile();
        File cfgDirA = new File(tmpDirA, "config");
        File cfgFileA = new File(cfgDirA, "purefps.properties");
        File cfgDirB = new File(tmpDirB, "config");
        File cfgFileB = new File(cfgDirB, "purefps.properties");

        try {
            fInit.setBoolean(null, false);
            fConfigFile.set(null, null);
            fLastMod.setLong(null, 0L);

            PureFPSConfig.init(tmpDirA);
            assertTrue("config/purefps.properties should be created on first init", cfgFileA.isFile());
            assertTrue(fInit.getBoolean(null));
            long sizeAfterFirstInit = cfgFileA.length();
            long mtimeAfterFirstInit = cfgFileA.lastModified();

            // Modifie l'état mémoire sans sauvegarder puis rappelle init(tmpDirA) : doit être no-op
            int sentinelParticles = 777;
            PureFPSConfig.maxParticlesPerLayer = sentinelParticles;
            PureFPSConfig.init(tmpDirA);
            assertEquals("Second init on same dir must be idempotent (no reload)",
                    sentinelParticles, PureFPSConfig.maxParticlesPerLayer);
            assertEquals(sizeAfterFirstInit, cfgFileA.length());
            assertEquals(mtimeAfterFirstInit, cfgFileA.lastModified());

            // Un init vers un autre répertoire doit réinitialiser vers ce nouveau fichier
            PureFPSConfig.init(tmpDirB);
            assertTrue(cfgFileB.isFile());
            assertEquals(cfgFileB.getCanonicalPath(), ((File) fConfigFile.get(null)).getCanonicalPath());
        } finally {
            PureFPSConfig.maxParticlesPerLayer = prevMaxParticles;
            fInit.setBoolean(null, prevInit);
            fConfigFile.set(null, prevConfigFile);
            fLastMod.setLong(null, prevLastMod);
            //noinspection ResultOfMethodCallIgnored
            cfgFileA.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDirA.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDirA.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgFileB.delete();
            //noinspection ResultOfMethodCallIgnored
            cfgDirB.delete();
            //noinspection ResultOfMethodCallIgnored
            tmpDirB.delete();
        }
    }

    @Test
    public void testGlStateCacheLazyVaoAndLightmapTristate() {
        boolean prevEnabled = PureFPSConfig.enabled;
        try {
            PureFPSConfig.enabled = true;
            GlStateCache.invalidateAll();

            // État initial inconnu (tristate = -1)
            assertEquals(-1, GlStateCache.boundVao);
            assertFalse(GlStateCache.isLightmapEnabled());
            assertFalse(GlStateCache.isLightmapKnownDisabled());
            assertFalse(GlStateCache.isLightmapMatrixReady());

            // Transitions tristate lightmap & flag matrice
            GlStateCache.setLightmapEnabled(true);
            assertTrue(GlStateCache.isLightmapEnabled());
            assertFalse(GlStateCache.isLightmapKnownDisabled());

            GlStateCache.setLightmapEnabled(false);
            assertFalse(GlStateCache.isLightmapEnabled());
            assertTrue(GlStateCache.isLightmapKnownDisabled());

            GlStateCache.setLightmapMatrixReady(true);
            assertTrue(GlStateCache.isLightmapMatrixReady());
            GlStateCache.setLightmapMatrixReady(false);
            assertFalse(GlStateCache.isLightmapMatrixReady());

            // onVaoDeleted : ignore ids != boundVao et <= 0, remet à 0 quand id correspond
            GlStateCache.boundVao = 17;
            GlStateCache.onVaoDeleted(99);
            assertEquals(17, GlStateCache.boundVao);
            GlStateCache.onVaoDeleted(0);
            assertEquals(17, GlStateCache.boundVao);
            GlStateCache.onVaoDeleted(-5);
            assertEquals(17, GlStateCache.boundVao);
            GlStateCache.onVaoDeleted(17);
            assertEquals(0, GlStateCache.boundVao);

            // unbindVertexArray quand boundVao == 0 est un no-op (sans contexte GL)
            GlStateCache.unbindVertexArray();
            assertEquals(0, GlStateCache.boundVao);

            // bindVertexArray(-1) et bindVertexArray(identique) sont des no-op
            GlStateCache.boundVao = 7;
            GlStateCache.bindVertexArray(-1);
            assertEquals(7, GlStateCache.boundVao);
            GlStateCache.bindVertexArray(7);
            assertEquals(7, GlStateCache.boundVao);

            // onPopAttrib invalide VAO, lightmap (retour à inconnu) et matrice lightmap
            GlStateCache.boundVao = 23;
            GlStateCache.setLightmapEnabled(true);
            GlStateCache.setLightmapMatrixReady(true);
            GlStateCache.onPopAttrib();
            assertEquals(-1, GlStateCache.boundVao);
            assertFalse(GlStateCache.isLightmapEnabled());
            assertFalse(GlStateCache.isLightmapKnownDisabled());
            assertFalse(GlStateCache.isLightmapMatrixReady());

            // invalidateAll invalide également l'ensemble
            GlStateCache.boundVao = 29;
            GlStateCache.setLightmapEnabled(false);
            GlStateCache.setLightmapMatrixReady(true);
            GlStateCache.invalidateAll();
            assertEquals(-1, GlStateCache.boundVao);
            assertFalse(GlStateCache.isLightmapEnabled());
            assertFalse(GlStateCache.isLightmapKnownDisabled());
            assertFalse(GlStateCache.isLightmapMatrixReady());
        } finally {
            GlStateCache.invalidateAll();
            PureFPSConfig.enabled = prevEnabled;
        }
    }

    @Test
    public void testStaticSkullVboGeometryCounts() {
        assertEquals(24, StaticSkullVbo.getVertexCountForTest(false));
        assertEquals(48, StaticSkullVbo.getVertexCountForTest(true));

        ByteBuffer geom = StaticSkullVbo.buildGeometryForTest();
        assertEquals(0, geom.position());
        assertEquals(72 * StaticSkullVbo.VERTEX_STRIDE, geom.limit());
        for (int v = 0; v < 72; v++) {
            int off = v * StaticSkullVbo.VERTEX_STRIDE;
            float nx = geom.getFloat(off + 20);
            float ny = geom.getFloat(off + 24);
            float nz = geom.getFloat(off + 28);
            float normLen = (float) Math.sqrt(nx * nx + ny * ny + nz * nz);
            assertEquals("Unit normal expected at vertex " + v, 1.0F, normLen, 1e-5F);
        }
    }

    private static class TestDataWatcherMixin extends dev.purefps.mixin.MixinDataWatcher {
    }

    private static class CountingReadWriteLock implements java.util.concurrent.locks.ReadWriteLock {
        final java.util.concurrent.locks.ReentrantReadWriteLock delegate = new java.util.concurrent.locks.ReentrantReadWriteLock();
        final java.util.concurrent.atomic.AtomicInteger readLockCount = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.locks.Lock readSpy = new java.util.concurrent.locks.Lock() {
            @Override public void lock() { readLockCount.incrementAndGet(); delegate.readLock().lock(); }
            @Override public void lockInterruptibly() throws InterruptedException { readLockCount.incrementAndGet(); delegate.readLock().lockInterruptibly(); }
            @Override public boolean tryLock() { readLockCount.incrementAndGet(); return delegate.readLock().tryLock(); }
            @Override public boolean tryLock(long time, java.util.concurrent.TimeUnit unit) throws InterruptedException { readLockCount.incrementAndGet(); return delegate.readLock().tryLock(time, unit); }
            @Override public void unlock() { delegate.readLock().unlock(); }
            @Override public java.util.concurrent.locks.Condition newCondition() { return delegate.readLock().newCondition(); }
        };
        @Override public java.util.concurrent.locks.Lock readLock() { return readSpy; }
        @Override public java.util.concurrent.locks.Lock writeLock() { return delegate.writeLock(); }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void testDataWatcherLockFreeSlotsAndFallback() throws Exception {
        Class<?> mixinClass = dev.purefps.mixin.MixinDataWatcher.class;
        TestDataWatcherMixin dw = new TestDataWatcherMixin();
        java.util.Map<Integer, net.minecraft.entity.DataWatcher.WatchableObject> backingMap = new java.util.HashMap<>();
        CountingReadWriteLock lock = new CountingReadWriteLock();

        java.lang.reflect.Field fWatched = mixinClass.getDeclaredField("watchedObjects");
        java.lang.reflect.Field fLock = mixinClass.getDeclaredField("lock");
        fWatched.setAccessible(true);
        fLock.setAccessible(true);
        fWatched.set(dw, backingMap);
        fLock.set(dw, lock);

        java.lang.reflect.Method mPut = mixinClass.getDeclaredMethod(
                "purefps$mirrorWatchablePut", java.util.Map.class, Object.class, Object.class);
        java.lang.reflect.Method mGetWatched = mixinClass.getDeclaredMethod("getWatchedObject", int.class);
        java.lang.reflect.Method mRedirectGet = mixinClass.getDeclaredMethod(
                "purefps$mirrorWatchableGet", java.util.Map.class, Object.class);
        mPut.setAccessible(true);
        mGetWatched.setAccessible(true);
        mRedirectGet.setAccessible(true);

        // Vérifie via bytecode ASM que MixinDataWatcher redirige bien addObject ET addObjectByDataType
        try (java.io.InputStream in = PureFPSCoreTest.class.getResourceAsStream("/dev/purefps/mixin/MixinDataWatcher.class")) {
            assertNotNull("MixinDataWatcher.class must be on classpath", in);
            org.objectweb.asm.ClassReader cr = new org.objectweb.asm.ClassReader(in);
            org.objectweb.asm.tree.ClassNode cn = new org.objectweb.asm.tree.ClassNode();
            cr.accept(cn, 0);
            java.util.Set<String> redirectedMethods = new java.util.HashSet<>();
            for (org.objectweb.asm.tree.MethodNode mn : cn.methods) {
                if (!"purefps$mirrorWatchablePut".equals(mn.name) || mn.visibleAnnotations == null) {
                    continue;
                }
                for (org.objectweb.asm.tree.AnnotationNode an : mn.visibleAnnotations) {
                    if ("Lorg/spongepowered/asm/mixin/injection/Redirect;".equals(an.desc) && an.values != null) {
                        for (int i = 0; i + 1 < an.values.size(); i += 2) {
                            if ("method".equals(an.values.get(i)) && an.values.get(i + 1) instanceof java.util.List) {
                                for (Object m : (java.util.List<?>) an.values.get(i + 1)) {
                                    redirectedMethods.add(String.valueOf(m));
                                }
                            }
                        }
                    }
                }
            }
            assertTrue("Expected @Redirect on addObject", redirectedMethods.contains("addObject"));
            assertTrue("Expected @Redirect on addObjectByDataType", redirectedMethods.contains("addObjectByDataType"));
        }

        // Insertion sur tous les slots 0..31 -> lecture O(1) SANS readLock()
        for (int id = 0; id < 32; id++) {
            net.minecraft.entity.DataWatcher.WatchableObject obj =
                    new net.minecraft.entity.DataWatcher.WatchableObject(2, id, Integer.valueOf(100 + id));
            mPut.invoke(dw, backingMap, Integer.valueOf(id), obj);
        }
        assertEquals(32, backingMap.size());
        lock.readLockCount.set(0);
        for (int id = 0; id < 32; id++) {
            net.minecraft.entity.DataWatcher.WatchableObject got =
                    (net.minecraft.entity.DataWatcher.WatchableObject) mGetWatched.invoke(dw, id);
            assertNotNull("Expected watchable object at slot " + id, got);
            assertEquals(Integer.valueOf(100 + id), got.getObject());
            net.minecraft.entity.DataWatcher.WatchableObject viaRedirect =
                    (net.minecraft.entity.DataWatcher.WatchableObject) mRedirectGet.invoke(dw, backingMap, Integer.valueOf(id));
            assertSame(got, viaRedirect);
        }
        assertEquals("Slots 0..31 must be read lock-free", 0, lock.readLockCount.get());

        // Fallback pour slot > 31 (ex: id=32) : utilise le readLock et retourne l'objet
        net.minecraft.entity.DataWatcher.WatchableObject obj32 =
                new net.minecraft.entity.DataWatcher.WatchableObject(2, 32, Integer.valueOf(932));
        mPut.invoke(dw, backingMap, Integer.valueOf(32), obj32);
        lock.readLockCount.set(0);
        assertSame(obj32, mGetWatched.invoke(dw, 32));
        assertEquals(1, lock.readLockCount.get());
        assertSame(obj32, mRedirectGet.invoke(dw, backingMap, Integer.valueOf(32)));

        // Fallback pour id négatif et slot non présent -> readLock + retour null sans exception
        lock.readLockCount.set(0);
        assertNull(mGetWatched.invoke(dw, -1));
        assertEquals(1, lock.readLockCount.get());

        mPut.invoke(dw, backingMap, Integer.valueOf(15), null);
        lock.readLockCount.set(0);
        assertNull(mGetWatched.invoke(dw, 15));
        assertEquals(1, lock.readLockCount.get());
        assertNull(mRedirectGet.invoke(dw, backingMap, Integer.valueOf(15)));

        // Auto-réparation : objet ajouté directement dans backingMap hors mirror -> récupéré sous readLock puis mis en cache
        net.minecraft.entity.DataWatcher.WatchableObject healed =
                new net.minecraft.entity.DataWatcher.WatchableObject(2, 15, Integer.valueOf(777));
        backingMap.put(Integer.valueOf(15), healed);
        lock.readLockCount.set(0);
        assertSame(healed, mGetWatched.invoke(dw, 15));
        assertEquals(1, lock.readLockCount.get());
        lock.readLockCount.set(0);
        assertSame(healed, mGetWatched.invoke(dw, 15));
        assertEquals("Self-healed slot must subsequently read lock-free", 0, lock.readLockCount.get());

        // Auto-réparation via purefps$mirrorWatchableGet également
        net.minecraft.entity.DataWatcher.WatchableObject healed2 =
                new net.minecraft.entity.DataWatcher.WatchableObject(2, 16, Integer.valueOf(888));
        mPut.invoke(dw, backingMap, Integer.valueOf(16), null);
        backingMap.put(Integer.valueOf(16), healed2);
        assertSame(healed2, mRedirectGet.invoke(dw, backingMap, Integer.valueOf(16)));
        lock.readLockCount.set(0);
        assertSame(healed2, mGetWatched.invoke(dw, 16));
        assertEquals(0, lock.readLockCount.get());
    }

    @Test
    public void testUiThemePaletteNormalizationAndConfigPersistenceRoundTrip() throws Exception {
        dev.purefps.client.ui.UiThemePalette[] expectedThemes = {
                dev.purefps.client.ui.UiThemePalette.CARBON,
                dev.purefps.client.ui.UiThemePalette.OBSIDIAN_GOLD,
                dev.purefps.client.ui.UiThemePalette.NORD_SLATE,
                dev.purefps.client.ui.UiThemePalette.CRIMSON_NOIR,
                dev.purefps.client.ui.UiThemePalette.EMERALD_MATTE,
                dev.purefps.client.ui.UiThemePalette.ARCTIC_LIGHT
        };
        String[] expectedIds = {
                "carbon", "obsidian_gold", "nord_slate", "crimson_noir", "emerald_matte", "arctic_light"
        };

        assertEquals("Expected exactly 6 UI themes", 6, dev.purefps.client.ui.UiThemePalette.ALL.length);
        java.util.Set<String> seenNames = new java.util.HashSet<String>();
        for (int i = 0; i < expectedThemes.length; i++) {
            dev.purefps.client.ui.UiThemePalette pal = dev.purefps.client.ui.UiThemePalette.ALL[i];
            assertSame(expectedThemes[i], pal);
            assertEquals(expectedIds[i], pal.id);
            assertSame(pal, dev.purefps.client.ui.UiThemePalette.byId(expectedIds[i]));
            assertEquals("arctic_light".equals(expectedIds[i]), pal.light);
            assertTrue("Display name must be unique: " + pal.displayName, seenNames.add(pal.displayName));
            assertFalse(pal.displayName.trim().isEmpty());
            assertTrue(pal.shaderTintR >= 0.0F && pal.shaderTintR <= 1.0F);
            assertTrue(pal.shaderTintG >= 0.0F && pal.shaderTintG <= 1.0F);
            assertTrue(pal.shaderTintB >= 0.0F && pal.shaderTintB <= 1.0F);
        }

        // Normalisation des alias, casse et valeurs invalides
        assertEquals("carbon", PureFPSConfig.normalizeUiTheme(null));
        assertEquals("carbon", PureFPSConfig.normalizeUiTheme(""));
        assertEquals("carbon", PureFPSConfig.normalizeUiTheme("unknown_theme"));
        assertEquals("carbon", PureFPSConfig.normalizeUiTheme(" CARBON "));
        assertEquals("obsidian_gold", PureFPSConfig.normalizeUiTheme("OBSIDIAN-GOLD"));
        assertEquals("obsidian_gold", PureFPSConfig.normalizeUiTheme("gold"));
        assertEquals("nord_slate", PureFPSConfig.normalizeUiTheme("Nord-Slate"));
        assertEquals("nord_slate", PureFPSConfig.normalizeUiTheme("nord"));
        assertEquals("crimson_noir", PureFPSConfig.normalizeUiTheme("CRIMSON-NOIR"));
        assertEquals("crimson_noir", PureFPSConfig.normalizeUiTheme("crimson"));
        assertEquals("emerald_matte", PureFPSConfig.normalizeUiTheme("emerald-matte"));
        assertEquals("emerald_matte", PureFPSConfig.normalizeUiTheme("emerald"));
        assertEquals("arctic_light", PureFPSConfig.normalizeUiTheme("ARCTIC-LIGHT"));
        assertEquals("arctic_light", PureFPSConfig.normalizeUiTheme("arctic"));
        assertEquals("arctic_light", PureFPSConfig.normalizeUiTheme("light"));

        java.lang.reflect.Field fInit = PureFPSConfig.class.getDeclaredField("initialized");
        java.lang.reflect.Field fConfigFile = PureFPSConfig.class.getDeclaredField("configFile");
        java.lang.reflect.Field fLastMod = PureFPSConfig.class.getDeclaredField("loadedFileLastModified");
        fInit.setAccessible(true);
        fConfigFile.setAccessible(true);
        fLastMod.setAccessible(true);

        boolean prevInit = fInit.getBoolean(null);
        File prevConfigFile = (File) fConfigFile.get(null);
        long prevLastMod = fLastMod.getLong(null);
        String prevTheme = PureFPSConfig.uiTheme;

        File tmpDir = java.nio.file.Files.createTempDirectory("purefps-theme-test-").toFile();
        File cfgDir = new File(tmpDir, "config");
        File cfgFile = new File(cfgDir, "purefps.properties");
        try {
            fInit.setBoolean(null, false);
            fConfigFile.set(null, null);
            fLastMod.setLong(null, 0L);

            PureFPSConfig.uiTheme = "carbon";
            PureFPSConfig.init(tmpDir);
            assertSame(dev.purefps.client.ui.UiThemePalette.CARBON, dev.purefps.client.ui.UiThemePalette.current());

            // Cycle complet nextTheme() sur les 6 thèmes puis retour à CARBON
            for (int i = 1; i <= expectedThemes.length; i++) {
                dev.purefps.client.ui.UiThemePalette next = dev.purefps.client.ui.UiThemePalette.nextTheme();
                assertSame(expectedThemes[i % expectedThemes.length], next);
                assertEquals(next.id, PureFPSConfig.uiTheme);
                assertFalse("Theme change must invalidate HudCache", HudCache.isContentValidForTest());
            }

            // Round-trip disque pour un thème sombre et le thème clair
            for (String targetTheme : new String[]{"nord_slate", "arctic_light"}) {
                PureFPSConfig.uiTheme = targetTheme;
                PureFPSConfig.save();
                assertTrue(cfgFile.isFile());
                String propsText = new String(
                        java.nio.file.Files.readAllBytes(cfgFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8
                );
                assertTrue("purefps.properties must persist uiTheme=" + targetTheme,
                        propsText.contains("uiTheme=" + targetTheme));

                PureFPSConfig.uiTheme = "carbon";
                PureFPSConfig.load();
                assertEquals(targetTheme, PureFPSConfig.uiTheme);
                assertSame(dev.purefps.client.ui.UiThemePalette.byId(targetTheme),
                        dev.purefps.client.ui.UiThemePalette.current());
            }
        } finally {
            PureFPSConfig.uiTheme = prevTheme;
            PureFPSConfig.consumeDirty();
            fInit.setBoolean(null, prevInit);
            fConfigFile.set(null, prevConfigFile);
            fLastMod.setLong(null, prevLastMod);
            PureFPSIo.deleteQuietly(cfgFile);
            PureFPSIo.deleteQuietly(cfgDir);
            PureFPSIo.deleteQuietly(tmpDir);
        }
    }

    /** Valeur suivant « clé=» dans gradle.properties. */
    private static String gradleProperty(String key) throws Exception {
        java.util.Properties props = new java.util.Properties();
        try (java.io.InputStream in = new java.io.FileInputStream("gradle.properties")) {
            props.load(in);
        }
        return props.getProperty(key);
    }

    @Test
    public void testFrameCostLineAddsUp() {
        // 1000 images en 1 s : tick 0,1 ms, monde 0,4 ms, HUD 0,1 ms, affichage 0,2 ms, donc reste 0,2 ms.
        String line = FrameCost.format(1_000_000_000L, 1000,
                new long[]{100_000_000L, 400_000_000L, 100_000_000L, 200_000_000L}, 300_000L, false);
        assertTrue(line, line.contains("1.00 ms | GPU 0.30 ms | monde 0.40 + HUD 0.10 + tick 0.10 + affichage 0.20 + reste 0.20"));
        assertTrue(FrameCost.format(1L, 0, new long[4], -1L, true).contains("GPU ?"));
    }

    @Test
    public void testWorldCostLineAddsUp() {
        long[] sums = new long[9];
        sums[FrameCost.WORLD] = 400_000L;
        sums[FrameCost.TERRAIN] = 100_000L;
        sums[FrameCost.GLASS] = 50_000L;
        sums[FrameCost.ENTITIES] = 80_000L;
        sums[FrameCost.SKY] = 20_000L;
        sums[FrameCost.VISIBILITY] = 30_000L;
        String line = FrameCost.formatWorld(1, sums, false);
        assertTrue(line, line.endsWith("terrain 0.100 + vitres/eau 0.050 + entités 0.080 + ciel 0.020 + visibilité 0.030 + reste 0.120"));
    }

    @Test
    public void testTranslucentBatchCommandsAndCapacity() {
        int[] out = new int[10];
        TranslucentBatch.writeCommand(out, 1, 12, 128, 7);
        // 3 faces = 18 index ; le premier index suit les sommets (6 index pour 4 sommets).
        assertArrayEquals(new int[]{0, 0, 0, 0, 0, 18, 1, 192, 128, 7}, out);

        assertEquals(64, TranslucentBatch.alignVertices(4));
        assertEquals(64, TranslucentBatch.alignVertices(64));
        assertEquals(128, TranslucentBatch.alignVertices(65));

        assertEquals(65536, TranslucentBatch.nextCapacity(0, 100));
        assertEquals(131072, TranslucentBatch.nextCapacity(65536, 100));
        assertEquals(524288, TranslucentBatch.nextCapacity(65536, 300_000));
        assertEquals(TranslucentBatch.MAX_VERTICES, TranslucentBatch.nextCapacity(TranslucentBatch.MAX_VERTICES, 100));
        assertEquals(-1, TranslucentBatch.nextCapacity(65536, TranslucentBatch.MAX_VERTICES + 1));
    }

    @Test
    public void testHudCacheRefreshAndAlpha() {
        assertFalse(HudCache.isExpired(1_000L, 1_000L));
        assertFalse(HudCache.isExpired(HudCache.refreshNs - 1L, 0L));
        assertTrue(HudCache.isExpired(HudCache.refreshNs, 0L));
        assertTrue("Horloge revenue en arrière", HudCache.isExpired(0L, 5L));

        HudCache.markDirty();
        assertFalse(HudCache.isContentValidForTest());

        // Un texte lissé à 50 % sur un fond opaque doit laisser le fond opaque : 0,5 + 1 x (1 - 0,5) = 1.
        assertEquals(1, HudCache.alphaSource(771));
        assertEquals(771, HudCache.alphaDest(771));
        // Un reflet additif ne change pas l'opacité ; un dessin sans mélange la remplace.
        assertEquals(0, HudCache.alphaSource(1));
        assertEquals(1, HudCache.alphaDest(1));
        assertEquals(0, HudCache.alphaDest(0));
    }

    @Test
    public void testSlowRendererDetection() {
        assertTrue(VulkanBackendHelper.isSlowRenderer("Intel(R) UHD Graphics 630"));
        assertTrue(VulkanBackendHelper.isSlowRenderer("GDI Generic"));
        assertTrue(VulkanBackendHelper.isSlowRenderer("zink Vulkan 1.3(llvmpipe)"));
        assertFalse(VulkanBackendHelper.isSlowRenderer("NVIDIA GeForce RTX 3060/PCIe/SSE2"));
        assertFalse(VulkanBackendHelper.isSlowRenderer("Intel(R) Arc(TM) A770 Graphics"));
    }

    @Test
    public void testDisplayedVersionMatchesTheBuild() throws Exception {
        assertEquals(gradleProperty("version"), dev.purefps.PureFPSMod.VERSION);
    }

    @Test
    public void testSealedCavityIsFlaggedForRebuildWhenCameraEnters() {
        IslandCoreCuller.Context ctx = IslandCoreCuller.currentContext();
        try {
            long[] opaque = new long[64];
            java.util.Arrays.fill(opaque, -1L);
            ctx.reset();
            IslandCoreCuller.analyzeBitsets(opaque, new long[64], false, false, ctx);
            assertFalse("Roche pleine : rien à reconstruire", ctx.hasSealedCavity);

            int cave = IslandCoreCuller.packLocal(8, 8, 8);
            opaque[cave >>> 6] &= ~(1L << (cave & 63));
            ctx.reset();
            IslandCoreCuller.analyzeBitsets(opaque, new long[64], false, false, ctx);
            assertTrue(ctx.fullyBuried);
            assertTrue("Grotte enfouie", ctx.hasSealedCavity);
        } finally {
            IslandCoreCuller.clearCurrentThread();
        }
    }

    @Test
    public void testMashModulesSyncDecouplingFreelookModeAndZeroPlacebos() {
        dev.purefps.module.MashModules.ensureRegistered();
        String prevSnapshot = dev.purefps.module.MashModules.serializeToJsonString();
        PureFPSProfile prevProfile = PureFPSConfig.activeProfile;
        boolean prevEntDist = PureFPSConfig.entityDistanceCulling;
        boolean prevEntOcc = PureFPSConfig.entityOcclusionCulling;
        boolean prevNoHurtCam = PureFPSConfig.noHurtCam;
        boolean prevToggleSprint = PureFPSConfig.toggleSprint;
        int prevMaxParticles = PureFPSConfig.maxParticlesPerLayer;

        try {
            // 1. eng_entity_culling OFF reste OFF même après modification d'un réglage d'un autre module
            dev.purefps.module.MashModule entCull = dev.purefps.module.MashModules.getById("eng_entity_culling");
            dev.purefps.module.MashModule partMod = dev.purefps.module.MashModules.getById("eng_particle_engine");
            assertNotNull(entCull);
            assertNotNull(partMod);

            entCull.setEnabled(false);
            assertFalse(entCull.isEnabled());
            assertFalse(PureFPSConfig.entityDistanceCulling);
            assertFalse(PureFPSConfig.entityOcclusionCulling);

            dev.purefps.module.MashSetting.NumberSetting maxPart =
                    (dev.purefps.module.MashSetting.NumberSetting) partMod.findSetting("max_particles");
            assertNotNull(maxPart);
            maxPart.set(maxPart.get() >= 1000.0F ? 800.0F : 1200.0F);

            assertFalse("eng_entity_culling must stay OFF after mutating another module's setting",
                    entCull.isEnabled());
            assertFalse("entityDistanceCulling must stay false", PureFPSConfig.entityDistanceCulling);
            assertFalse("entityOcclusionCulling must not re-enable while eng_entity_culling is OFF",
                    PureFPSConfig.entityOcclusionCulling);
            dev.purefps.module.MashModules.syncFromPureConfig();
            assertFalse("eng_entity_culling must stay OFF after syncFromPureConfig()", entCull.isEnabled());

            // 2. pvp_no_hurtcam (shake_pct = 50%) et pvp_toggle_sprint (sprint_on=false, sneak_on=true)
            // ne doivent PAS être auto-désactivés par syncFromPureConfig()
            dev.purefps.module.MashModule hurtCam = dev.purefps.module.MashModules.MOD_NO_HURTCAM;
            dev.purefps.module.MashSetting.NumberSetting shakePct =
                    (dev.purefps.module.MashSetting.NumberSetting) hurtCam.findSetting("shake_pct");
            assertNotNull(shakePct);
            hurtCam.setEnabled(true);
            shakePct.set(50.0F);
            assertFalse("noHurtCam legacy boolean is false when shake_pct=50%", PureFPSConfig.noHurtCam);
            assertTrue(dev.purefps.module.MashFlags.hurtCamCustom);
            assertEquals(0.50F, dev.purefps.module.MashFlags.hurtCamIntensity, 1e-4F);

            dev.purefps.module.MashModule toggleSprint = dev.purefps.module.MashModules.MOD_TOGGLE_SPRINT;
            dev.purefps.module.MashSetting.BooleanSetting sprintOn =
                    (dev.purefps.module.MashSetting.BooleanSetting) toggleSprint.findSetting("sprint_on");
            dev.purefps.module.MashSetting.BooleanSetting sneakOn =
                    (dev.purefps.module.MashSetting.BooleanSetting) toggleSprint.findSetting("sneak_on");
            assertNotNull(sprintOn);
            assertNotNull(sneakOn);
            toggleSprint.setEnabled(true);
            sprintOn.set(false);
            sneakOn.set(true);
            assertFalse("toggleSprint legacy boolean is false when sprint_on=false", PureFPSConfig.toggleSprint);
            assertFalse(dev.purefps.module.MashFlags.toggleSprintEnabled);
            assertTrue(dev.purefps.module.MashFlags.toggleSneakEnabled);

            dev.purefps.module.MashModules.syncFromPureConfig();
            assertTrue("pvp_no_hurtcam (shake_pct=50%) must NOT be auto-disabled by syncFromPureConfig()",
                    hurtCam.isEnabled());
            assertTrue(dev.purefps.module.MashFlags.hurtCamCustom);
            assertEquals(0.50F, dev.purefps.module.MashFlags.hurtCamIntensity, 1e-4F);
            assertTrue("pvp_toggle_sprint (sneak-only) must NOT be auto-disabled by syncFromPureConfig()",
                    toggleSprint.isEnabled());
            assertTrue(dev.purefps.module.MashFlags.toggleSneakEnabled);
            assertFalse(dev.purefps.module.MashFlags.toggleSprintEnabled);

            // 3. pvp_freelook possède le réglage mode (Hold / Toggle) et MashFlags.freelookToggleMode suit
            dev.purefps.module.MashModule freelook = dev.purefps.module.MashModules.MOD_FREELOOK;
            assertNotNull(freelook);
            dev.purefps.module.MashSetting modeRaw = freelook.findSetting("mode");
            assertTrue("pvp_freelook must expose ModeSetting 'mode'",
                    modeRaw instanceof dev.purefps.module.MashSetting.ModeSetting);
            dev.purefps.module.MashSetting.ModeSetting freelookMode =
                    (dev.purefps.module.MashSetting.ModeSetting) modeRaw;
            assertEquals(2, freelookMode.getOptions().length);
            freelookMode.setIndex(0);
            assertFalse("Hold mode (index 0) must set freelookToggleMode=false",
                    dev.purefps.module.MashFlags.freelookToggleMode);
            freelookMode.setIndex(1);
            assertTrue("Toggle mode (index 1) must set freelookToggleMode=true",
                    dev.purefps.module.MashFlags.freelookToggleMode);
            freelookMode.setIndex(0);
            assertFalse(dev.purefps.module.MashFlags.freelookToggleMode);

            // 4. Modules ComfortModules câblés (wld_waypoints_local, wld_disconnect_confirm) présents,
            // et aucun des 38 anciens modules placebo dans MashModules.getAll()
            assertNotNull("wld_waypoints_local must be registered (wired in ComfortModules)",
                    dev.purefps.module.MashModules.getById("wld_waypoints_local"));
            dev.purefps.module.MashModule discConfirm = dev.purefps.module.MashModules.getById("wld_disconnect_confirm");
            assertNotNull("wld_disconnect_confirm must be registered (wired in ComfortModules)", discConfirm);
            assertNotNull("wld_disconnect_confirm must expose pvp_only setting", discConfirm.findSetting("pvp_only"));

            String[] removedPlacebos = {
                    "pvp_shield_sword_pos", "pvp_rod_tracer_vis", "pvp_potion_glint_col", "pvp_tall_grass_clear",
                    "pvp_team_marker", "pvp_respawn_fast_ui", "pvp_hotbar_lock", "pvp_low_shield_fire_ext",
                    "vis_motion_blur", "vis_menu_blur", "vis_scrollable_tooltips", "vis_clear_glass",
                    "vis_hurt_flash_sky", "vis_void_tint", "vis_glint_particles", "vis_saturation_color",
                    "vis_hotbar_style", "vis_xp_bar_clean", "vis_beacon_beam", "vis_falling_blocks",
                    "hyp_autotip_reminder", "hyp_bedwars_team_color", "hyp_skywars_perk_timer", "hyp_bridge_goal_alert",
                    "hyp_chat_copy", "hyp_friend_highlight", "hyp_party_chat_badge", "hyp_bed_destroy_alert",
                    "hyp_sumo_border_warn", "hyp_quick_play_menu", "hyp_kill_counter", "hyp_winstreak_tracker",
                    "hyp_chat_search", "hyp_anti_portal_trap_ui",
                    "wld_lighting_debug", "wld_horse_stats", "wld_book_page_num", "wld_sign_search"
            };
            assertEquals(38, removedPlacebos.length);

            java.util.Set<String> allIds = new java.util.HashSet<String>();
            for (dev.purefps.module.MashModule mod : dev.purefps.module.MashModules.getAll()) {
                assertTrue("Duplicate module ID: " + mod.getId(), allIds.add(mod.getId()));
            }
            assertEquals(168, allIds.size());
            assertEquals(66, dev.purefps.module.MashModules.getHudModules().size());
            for (String placeboId : removedPlacebos) {
                assertNull("Removed placebo module must not be registered: " + placeboId,
                        dev.purefps.module.MashModules.getById(placeboId));
                assertFalse("Removed placebo module must not appear in getAll(): " + placeboId,
                        allIds.contains(placeboId));
            }
        } finally {
            dev.purefps.module.MashModules.deserializeFromJsonStringForTest(prevSnapshot);
            PureFPSConfig.entityDistanceCulling = prevEntDist;
            PureFPSConfig.entityOcclusionCulling = prevEntOcc;
            PureFPSConfig.noHurtCam = prevNoHurtCam;
            PureFPSConfig.toggleSprint = prevToggleSprint;
            PureFPSConfig.maxParticlesPerLayer = prevMaxParticles;
            PureFPSConfig.activeProfile = prevProfile;
            PureFPSConfig.consumeDirty();
        }
    }

    @Test
    public void testLauncherUiHtmlMashCatalogParity168() throws Exception {
        File uiHtml = new File("launcher/src/ui.html");
        if (!uiHtml.isFile()) {
            return;
        }
        String html = new String(
                java.nio.file.Files.readAllBytes(uiHtml.toPath()),
                java.nio.charset.StandardCharsets.UTF_8
        );
        int marker = html.indexOf("const MASH_CATALOG =");
        assertTrue("MASH_CATALOG declaration missing in launcher/src/ui.html", marker >= 0);
        int objStart = html.indexOf('{', marker);
        assertTrue("MASH_CATALOG JSON object start missing", objStart > marker);

        int depth = 0;
        boolean inStr = false;
        boolean escaped = false;
        int objEnd = -1;
        for (int i = objStart; i < html.length(); i++) {
            char c = html.charAt(i);
            if (inStr) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inStr = false;
                }
            } else {
                if (c == '"') {
                    inStr = true;
                } else if (c == '{') {
                    depth++;
                } else if (c == '}') {
                    depth--;
                    if (depth == 0) {
                        objEnd = i;
                        break;
                    }
                }
            }
        }
        assertTrue("MASH_CATALOG JSON object end missing", objEnd > objStart);

        com.google.gson.JsonObject catalog = new com.google.gson.JsonParser()
                .parse(html.substring(objStart, objEnd + 1))
                .getAsJsonObject();
        com.google.gson.JsonArray uiMods = catalog.getAsJsonArray("modules");
        assertNotNull("MASH_CATALOG.modules array missing", uiMods);

        java.util.Set<String> uiIds = new java.util.LinkedHashSet<String>();
        for (int i = 0; i < uiMods.size(); i++) {
            String id = uiMods.get(i).getAsJsonObject().get("id").getAsString();
            assertTrue("Duplicate module ID in launcher MASH_CATALOG: " + id, uiIds.add(id));
        }

        dev.purefps.module.MashModules.ensureRegistered();
        java.util.Set<String> javaIds = new java.util.LinkedHashSet<String>();
        for (dev.purefps.module.MashModule mod : dev.purefps.module.MashModules.getAll()) {
            assertTrue("Duplicate module ID in Java MashModules: " + mod.getId(), javaIds.add(mod.getId()));
        }

        assertEquals("Java MashModules must expose 168 IDs", 168, javaIds.size());
        assertEquals("Launcher MASH_CATALOG must expose 168 IDs", 168, uiIds.size());

        java.util.Set<String> missingInUi = new java.util.LinkedHashSet<String>(javaIds);
        missingInUi.removeAll(uiIds);
        java.util.Set<String> extraInUi = new java.util.LinkedHashSet<String>(uiIds);
        extraInUi.removeAll(javaIds);
        assertTrue("Modules missing from launcher/src/ui.html MASH_CATALOG: " + missingInUi, missingInUi.isEmpty());
        assertTrue("Stale/extra modules in launcher/src/ui.html MASH_CATALOG: " + extraInUi, extraInUi.isEmpty());
    }

    @Test
    public void testChunkRegionComputeVisibleFaceMaskJumpMargin205() {
        assertEquals(2.05D, ChunkRegionManager.FACE_CULL_MARGIN, 1e-9D);

        final int minX = 0;
        final int minY = 64;
        final int minZ = 0;
        final int upBit = 1 << ChunkRegionManager.FACE_UP;
        final int downBit = 1 << ChunkRegionManager.FACE_DOWN;
        final int unassignedBit = 1 << ChunkRegionManager.FACE_UNASSIGNED;

        // En saut : pieds à y=63.2 sous minY=64, yeux camY=64.82 au-dessus d'un bloc à y=64 -> FACE_UP visible
        int maskJumpingAboveMin = ChunkRegionManager.computeVisibleFaceMask(8.0D, 64.82D, 8.0D, minX, minY, minZ);
        assertTrue("FACE_UP must stay visible when camY is above block during jump", (maskJumpingAboveMin & upBit) != 0);
        assertTrue("FACE_UNASSIGNED must always be visible", (maskJumpingAboveMin & unassignedBit) != 0);

        // Sous minY=64 mais dans la marge conservatrice 2.05D (ex: saut / débordement modèle 3D JSON, camY=62.00 > 61.95)
        int maskWithinMargin = ChunkRegionManager.computeVisibleFaceMask(8.0D, 62.00D, 8.0D, minX, minY, minZ);
        assertTrue("FACE_UP must remain visible within the 2.05D margin below minY", (maskWithinMargin & upBit) != 0);
        assertTrue((maskWithinMargin & downBit) != 0);

        // Nettement sous minY - 2.05D (camY=61.90 < 61.95) -> FACE_UP peut être cullé en sécurité
        int maskBelowMargin = ChunkRegionManager.computeVisibleFaceMask(8.0D, 61.90D, 8.0D, minX, minY, minZ);
        assertEquals("FACE_UP must be culled below minY - 2.05D", 0, maskBelowMargin & upBit);
        assertTrue((maskBelowMargin & downBit) != 0);
        assertTrue((maskBelowMargin & unassignedBit) != 0);

        // Marge supérieure 2.05D au-dessus de minY+16=80 : visible à 82.00, cullé à 82.10
        int maskTopWithinMargin = ChunkRegionManager.computeVisibleFaceMask(8.0D, 82.00D, 8.0D, minX, minY, minZ);
        assertTrue("FACE_DOWN must remain visible within 2.05D above minY+16", (maskTopWithinMargin & downBit) != 0);
        int maskTopBeyondMargin = ChunkRegionManager.computeVisibleFaceMask(8.0D, 82.10D, 8.0D, minX, minY, minZ);
        assertEquals("FACE_DOWN must be culled above minY+16 + 2.05D", 0, maskTopBeyondMargin & downBit);
        assertTrue((maskTopBeyondMargin & upBit) != 0);

        // Fail-open si NaN / Infinity
        assertEquals(0x7F, ChunkRegionManager.computeVisibleFaceMask(Double.NaN, 64.0D, 0.0D, minX, minY, minZ));
    }

    private static class SolidCountingWorld extends net.minecraft.client.multiplayer.WorldClient {
        int blockLookups = 0;
        net.minecraft.block.state.IBlockState solidState;

        SolidCountingWorld() {
            super(null, null, 0, null, null);
        }

        @Override
        public boolean isBlockLoaded(BlockPos pos, boolean allowEmpty) {
            return true;
        }

        @Override
        public net.minecraft.block.state.IBlockState getBlockState(BlockPos pos) {
            this.blockLookups++;
            return this.solidState;
        }
    }

    @Test
    public void testOcclusionCullerFlatGroundNonSelfOcclusionAndMinDistanceGuard() throws Exception {
        // 1. Sol plat (by <= 63 opaque) : regard descendant (dy < 0) depuis camY=65.62 vers pieds cible y=64.05
        OcclusionCuller.VoxelOpaquePredicate flatFloor = new OcclusionCuller.VoxelOpaquePredicate() {
            @Override
            public boolean isOpaqueFullCube(int bx, int by, int bz) {
                return by <= 63;
            }
        };
        assertFalse("Flat floor ray with dy < 0 above ground must never self-occlude",
                OcclusionCuller.traceDda3D(0.5D, 65.62D, 0.5D, 25.5D, 64.05D, 0.5D, flatFloor));

        // 2. Caméra exactement sur frontière entière (startY = 64.0D, bloc opaque sous le bord (0, 63, 0))
        // avec dy < 0 vers l'air libre au-delà du rebord -> START_BOUNDARY_EPSILON empêche toute auto-occlusion
        OcclusionCuller.VoxelOpaquePredicate ledgeUnderCamera = new OcclusionCuller.VoxelOpaquePredicate() {
            @Override
            public boolean isOpaqueFullCube(int bx, int by, int bz) {
                return bx == 0 && by == 63 && bz == 0;
            }
        };
        assertFalse("Camera on exact integer boundary with dy < 0 must not self-occlude on starting face",
                OcclusionCuller.traceDda3D(0.5D, 64.0D, 0.5D, 15.5D, 63.2D, 0.5D, ledgeUnderCamera));
        assertFalse("Camera on exact integer corner (0.0, 64.0, 0.0) with dy < 0 must not self-occlude",
                OcclusionCuller.traceDda3D(0.0D, 64.0D, 0.0D, 14.5D, 63.1D, 14.5D, ledgeUnderCamera));

        // 3. Garde distance minimale (<= 10.0 blocs jamais occulté dans isEntityOccluded, même derrière un mur 100% solide)
        if (!net.minecraft.init.Bootstrap.isRegistered()) {
            java.lang.reflect.Field fReg = net.minecraft.init.Bootstrap.class.getDeclaredField("alreadyRegistered");
            fReg.setAccessible(true);
            fReg.setBoolean(null, true);
            net.minecraft.block.Block.registerBlocks();
        }
        SolidCountingWorld solidWorld = allocateInstanceForTest(SolidCountingWorld.class);
        assertFalse(solidWorld.isRemote);
        solidWorld.solidState = net.minecraft.init.Blocks.stone.getDefaultState();

        net.minecraft.entity.passive.EntityPig target = allocateInstanceForTest(net.minecraft.entity.passive.EntityPig.class);
        target.height = 1.8F;
        target.posX = 10.0D;
        target.posY = 64.0D;
        target.posZ = 0.0D;
        target.lastTickPosX = target.posX;
        target.lastTickPosY = target.posY;
        target.lastTickPosZ = target.posZ;
        target.prevPosX = target.posX;
        target.prevPosY = target.posY;
        target.prevPosZ = target.posZ;
        target.setEntityBoundingBox(new net.minecraft.util.AxisAlignedBB(9.7D, 64.0D, -0.3D, 10.3D, 65.8D, 0.3D));

        // Exactement à 10.0 blocs (distSq == 100.0 <= MIN_OCCLUSION_DIST_SQ) -> jamais occulté, 0 lookup monde
        assertFalse("Entity within 10.0 blocks must never be occluded",
                OcclusionCuller.isEntityOccluded(solidWorld, 0.0D, 64.9D, 0.0D, target));
        assertEquals("Min distance guard must short-circuit before scanning voxels", 0, solidWorld.blockLookups);

        // À 15.0 blocs (> 10.0) derrière un monde 100% pierre opaque -> occulté
        target.posX = 15.0D;
        target.lastTickPosX = 15.0D;
        target.prevPosX = 15.0D;
        target.setEntityBoundingBox(new net.minecraft.util.AxisAlignedBB(14.7D, 64.0D, -0.3D, 15.3D, 65.8D, 0.3D));
        assertTrue("Entity beyond 10.0 blocks behind solid wall must be occluded",
                OcclusionCuller.isEntityOccluded(solidWorld, 0.0D, 64.9D, 0.0D, target));
        assertTrue(solidWorld.blockLookups > 0);
    }

    private static short readLeSample16(byte[] pcm, int frameIdx, int channel) {
        int o = frameIdx * 4 + channel * 2;
        return (short) ((pcm[o] & 0xFF) | ((pcm[o + 1] & 0xFF) << 8));
    }

    private static void assertCleanPcmContract(String label, byte[] pcm, boolean checkZeroStartEnd) {
        assertNotNull(label + " PCM must not be null", pcm);
        assertTrue(label + " PCM must not be empty", pcm.length >= 16);
        assertEquals(label + " PCM must be 16-bit stereo aligned (4 bytes/frame)", 0, pcm.length % 4);
        int frames = pcm.length / 4;
        long sumL = 0L;
        long sumR = 0L;
        int peak = 0;
        for (int i = 0; i < frames; i++) {
            int l = readLeSample16(pcm, i, 0);
            int r = readLeSample16(pcm, i, 1);
            sumL += l;
            sumR += r;
            int absL = Math.abs(l);
            int absR = Math.abs(r);
            if (absL > peak) peak = absL;
            if (absR > peak) peak = absR;
        }
        assertTrue(label + " must not be silent (peak=" + peak + ")", peak > 100);
        assertTrue(label + " must not hard-clip (peak=" + peak + ")", peak < 32000);
        double dcL = Math.abs((double) sumL / (double) frames);
        double dcR = Math.abs((double) sumR / (double) frames);
        assertTrue(label + " left DC offset too high: " + dcL, dcL < 256.0D);
        assertTrue(label + " right DC offset too high: " + dcR, dcR < 256.0D);

        if (checkZeroStartEnd) {
            assertTrue(label + " must start cleanly near zero (L)", Math.abs(readLeSample16(pcm, 0, 0)) <= 2);
            assertTrue(label + " must start cleanly near zero (R)", Math.abs(readLeSample16(pcm, 0, 1)) <= 2);
            assertTrue(label + " must end cleanly at zero (L)", Math.abs(readLeSample16(pcm, frames - 1, 0)) <= 2);
            assertTrue(label + " must end cleanly at zero (R)", Math.abs(readLeSample16(pcm, frames - 1, 1)) <= 2);
        }
    }

    @Test
    public void testMashAudioEngineDspContracts() throws Exception {
        // 1. Boucle ambiante : durée exacte 6.00 s (44100 * 6 * 4), continuité de bouclage sans clic, DC ~ 0
        byte[] ambient = dev.purefps.client.audio.MashAudioEngine.synthBlackHoleAmbientLoop();
        assertEquals("Ambient loop must be exactly 6.00 s stereo 16-bit PCM", 44100 * 6 * 4, ambient.length);
        assertCleanPcmContract("ambientLoop", ambient, false);
        int ambFrames = ambient.length / 4;
        int wrapDeltaL = Math.abs(readLeSample16(ambient, 0, 0) - readLeSample16(ambient, ambFrames - 1, 0));
        int wrapDeltaR = Math.abs(readLeSample16(ambient, 0, 1) - readLeSample16(ambient, ambFrames - 1, 1));
        assertTrue("Ambient loop seam L must be click-free (delta=" + wrapDeltaL + ")", wrapDeltaL <= 128);
        assertTrue("Ambient loop seam R must be click-free (delta=" + wrapDeltaR + ")", wrapDeltaR <= 128);

        // 2. Émergence Trou Noir : > 400 KB, attaque douce depuis 0, fade-out exact à 0, DC ~ 0
        byte[] emergence = dev.purefps.client.audio.MashAudioEngine.synthBlackHoleEmergence();
        assertTrue("Emergence PCM must exceed 400 KB, got " + emergence.length, emergence.length > 400_000);
        assertCleanPcmContract("emergence", emergence, true);

        // 3. Tous les clips UI one-shot : début/fin propres à 0 sans clic DC
        String[] noArgSynths = {"synthHover", "synthClick", "synthMenuOpen", "synthMenuClose", "synthJoin"};
        for (String name : noArgSynths) {
            java.lang.reflect.Method m = dev.purefps.client.audio.MashAudioEngine.class.getDeclaredMethod(name);
            m.setAccessible(true);
            byte[] pcm = (byte[]) m.invoke(null);
            assertCleanPcmContract(name, pcm, true);
        }
        java.lang.reflect.Method mToggle = dev.purefps.client.audio.MashAudioEngine.class
                .getDeclaredMethod("synthToggle", boolean.class);
        mToggle.setAccessible(true);
        assertCleanPcmContract("synthToggle(true)", (byte[]) mToggle.invoke(null, Boolean.TRUE), true);
        assertCleanPcmContract("synthToggle(false)", (byte[]) mToggle.invoke(null, Boolean.FALSE), true);

        // 4. clampVolume sécurité NaN / Infini
        assertEquals(0.0F, dev.purefps.client.audio.MashAudioEngine.clampVolume(Float.NaN), 1e-6F);
        assertEquals(0.0F, dev.purefps.client.audio.MashAudioEngine.clampVolume(-1.0F), 1e-6F);
        assertEquals(0.0F, dev.purefps.client.audio.MashAudioEngine.clampVolume(Float.NEGATIVE_INFINITY), 1e-6F);
        assertEquals(0.45F, dev.purefps.client.audio.MashAudioEngine.clampVolume(0.45F), 1e-6F);
        assertEquals(1.0F, dev.purefps.client.audio.MashAudioEngine.clampVolume(2.5F), 1e-6F);
        assertEquals(1.0F, dev.purefps.client.audio.MashAudioEngine.clampVolume(Float.POSITIVE_INFINITY), 1e-6F);
    }

    @Test
    public void testModulesChangedByTheLauncherAreReloadedAndCorruptFilesKept() throws Exception {
        File dir = java.nio.file.Files.createTempDirectory("mash_live_reload").toFile();
        dev.purefps.module.MashModules.init(dir);
        File json = new File(new File(dir, "config"), "mashclient_modules.json");
        dev.purefps.module.MashModules.saveNow();
        dev.purefps.module.MashModule crosshair = dev.purefps.module.MashModules.MOD_CROSSHAIR;
        boolean before = crosshair.isEnabled();
        String saved = new String(java.nio.file.Files.readAllBytes(json.toPath()), java.nio.charset.StandardCharsets.UTF_8);

        crosshair.setEnabled(!before);
        dev.purefps.module.MashModules.saveNow();
        java.nio.file.Files.write(json.toPath(), saved.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(json.setLastModified(json.lastModified() + 5000L));
        dev.purefps.module.MashModules.reloadIfChangedOnDisk();
        assertEquals(before, crosshair.isEnabled());

        java.nio.file.Files.write(json.toPath(), "{ cassé".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(json.setLastModified(json.lastModified() + 10000L));
        dev.purefps.module.MashModules.reloadIfChangedOnDisk();
        assertTrue(new File(json.getPath() + ".corrupt.bak").isFile());
        assertEquals("Un fichier illisible ne change pas les réglages en mémoire", before, crosshair.isEnabled());
    }

    @Test
    public void testGlobalHudScaleBoundsEffectiveScaleFontAtlasAndNonDestructiveResolutionMapping() {
        dev.purefps.module.MashModules.ensureRegistered();
        float prevGlobalScale = PureFPSConfig.globalHudScale;
        dev.purefps.module.MashModule fpsMod = dev.purefps.module.MashModules.getById("hud_fps");
        dev.purefps.module.MashModule armorMod = dev.purefps.module.MashModules.getById("hud_armor");
        assertNotNull(fpsMod);
        assertNotNull(armorMod);

        float prevFpsScale = fpsMod.getScale();
        float prevFpsX = fpsMod.getHudX();
        float prevFpsY = fpsMod.getHudY();
        float prevArmorX = armorMod.getHudX();
        float prevArmorY = armorMod.getHudY();
        try {
            // 1. Bornes globalHudScale [0.50 .. 2.00] + NaN/Inf + presets + reset
            PureFPSConfig.setGlobalHudScale(0.10F);
            assertEquals(0.50F, PureFPSConfig.globalHudScale, 1e-4F);
            PureFPSConfig.setGlobalHudScale(5.50F);
            assertEquals(2.00F, PureFPSConfig.globalHudScale, 1e-4F);
            PureFPSConfig.setGlobalHudScale(Float.NaN);
            assertEquals(1.00F, PureFPSConfig.globalHudScale, 1e-4F);
            PureFPSConfig.setGlobalHudScale(Float.POSITIVE_INFINITY);
            assertEquals(1.00F, PureFPSConfig.globalHudScale, 1e-4F);

            float[] presets = {0.75F, 1.00F, 1.25F, 1.50F};
            for (float p : presets) {
                PureFPSConfig.setGlobalHudScale(p);
                assertEquals(p, PureFPSConfig.globalHudScale, 1e-4F);
            }

            // 2. getEffectiveHudScale() = clamp(local * global, 0.35, 3.0) + hitboxes alignées
            fpsMod.setBaseHudSize(80.0F, 18.0F);
            fpsMod.hudScale.set(1.50F);
            PureFPSConfig.setGlobalHudScale(1.50F);
            assertEquals(2.25F, fpsMod.getEffectiveHudScale(), 1e-4F);
            assertEquals(80.0F * 2.25F, fpsMod.getScaledHudW(), 1e-3F);
            assertEquals(18.0F * 2.25F, fpsMod.getScaledHudH(), 1e-3F);
            assertEquals(fpsMod.getScaledHudW(), fpsMod.getScaledHudWidth(), 1e-4F);
            assertEquals(fpsMod.getScaledHudH(), fpsMod.getScaledHudHeight(), 1e-4F);

            // Plafond supérieur 3.0F (2.0 * 2.0 = 4.0 -> clamp 3.0)
            fpsMod.hudScale.set(2.00F);
            PureFPSConfig.setGlobalHudScale(2.00F);
            assertEquals(3.00F, fpsMod.getEffectiveHudScale(), 1e-4F);
            // Plancher inférieur 0.35F (0.5 * 0.5 = 0.25 -> clamp 0.35)
            fpsMod.hudScale.set(0.50F);
            PureFPSConfig.setGlobalHudScale(0.50F);
            assertEquals(0.35F, fpsMod.getEffectiveHudScale(), 1e-4F);

            // Reset globalHudScale -> 1.0F + invalide HudCache
            HudCache.markDirty();
            dev.purefps.module.MashModules.resetGlobalHudScale();
            assertEquals(1.00F, PureFPSConfig.globalHudScale, 1e-4F);
            assertFalse("resetGlobalHudScale doit invalider HudCache", HudCache.isContentValidForTest());

            // 3. Projection multi-résolutions non-destructive (480x270 guiScale=4, 640x360 guiScale=3, 1920x1080 guiScale=1)
            fpsMod.hudScale.set(1.00F);
            fpsMod.setHudPos(242.5F, 118.0F);
            armorMod.setHudPos(492.0F, 468.0F);
            armorMod.setBaseHudSize(86.0F, 22.0F);

            // En 960x540 (référence guiScale=2) -> positions exactes
            assertEquals(242.5F, fpsMod.resolveScreenX(960.0F, 80.0F), 0.05F);
            assertEquals(118.0F, fpsMod.resolveScreenY(540.0F, 18.0F), 0.05F);
            assertEquals(492.0F, armorMod.resolveScreenX(960.0F, 86.0F), 0.05F);
            assertEquals(468.0F, armorMod.resolveScreenY(540.0F, 22.0F), 0.05F);

            // En 480x270 (1080p guiScale=Auto/4) -> réparti proportionnellement et JAMAIS empilé dans le coin bas-droit !
            float armorX480 = armorMod.resolveScreenX(480.0F, 86.0F);
            float armorY270 = armorMod.resolveScreenY(270.0F, 22.0F);
            assertTrue("armorX en 480p doit rester proche du centre (~246), obtenu " + armorX480,
                    armorX480 > 200.0F && armorX480 < 280.0F);
            assertTrue("armorY en 270p doit rester dans l'écran sans écraser hudX/hudY",
                    armorY270 >= 1.0F && armorY270 + 22.0F <= 270.0F);

            // En 1920x1080 (guiScale=1) -> distribué sur tout l'écran (pas coincé dans le quart supérieur gauche)
            assertEquals(984.0F, armorMod.resolveScreenX(1920.0F, 86.0F), 0.5F);
            assertEquals(936.0F, armorMod.resolveScreenY(1080.0F, 22.0F), 0.5F);

            // Même après setRenderedHudPos / projection à 2.0x sur petit écran, hudX / hudY restent INTACTS !
            PureFPSConfig.setGlobalHudScale(2.00F);
            float clampedX = armorMod.resolveScreenX(480.0F, armorMod.getScaledHudW());
            float clampedY = armorMod.resolveScreenY(270.0F, armorMod.getScaledHudH());
            armorMod.setRenderedHudPos(clampedX, clampedY);
            assertEquals("hudX canonique ne doit jamais être écrasé par le clamping", 492.0F, armorMod.getHudX(), 0.01F);
            assertEquals("hudY canonique ne doit jamais être écrasé par le clamping", 468.0F, armorMod.getHudY(), 0.01F);

            // 4. Sélection dynamique d'atlas SmoothFontRenderer + cohérence métrique
            dev.purefps.client.ui.SmoothFontRenderer fSmall =
                    dev.purefps.client.ui.SmoothFontRenderer.selectHudAtlas(1.0F, 2.0F);
            dev.purefps.client.ui.SmoothFontRenderer fBody =
                    dev.purefps.client.ui.SmoothFontRenderer.selectHudAtlas(1.5F, 2.0F);
            dev.purefps.client.ui.SmoothFontRenderer fSub =
                    dev.purefps.client.ui.SmoothFontRenderer.selectHudAtlas(2.0F, 2.0F);
            assertSame(dev.purefps.client.ui.SmoothFontRenderer.small(), fSmall);
            assertSame(dev.purefps.client.ui.SmoothFontRenderer.body(), fBody);
            assertSame(dev.purefps.client.ui.SmoothFontRenderer.subtitle(), fSub);
            float smallH = fSmall.getHeight();
            assertEquals(smallH, fBody.getHeight() * fBody.getHudMetricScaleRelativeToSmall(), 0.05F);
            assertEquals(smallH, fSub.getHeight() * fSub.getHudMetricScaleRelativeToSmall(), 0.05F);
        } finally {
            PureFPSConfig.globalHudScale = prevGlobalScale;
            PureFPSConfig.consumeDirty();
            fpsMod.hudScale.set(prevFpsScale);
            fpsMod.setHudPosSilent(prevFpsX, prevFpsY);
            armorMod.setHudPosSilent(prevArmorX, prevArmorY);
        }
    }

    @Test
    public void testHudSnapEngineResolveHudOverlapsAtHighScaleAndEdgeGluePreservation() {
        // 1. 5 widgets empilés en colonne gauche agrandis à 2.0x sur 960x540 -> 0 chevauchement + dans l'écran
        java.util.List<dev.purefps.module.HudSnapEngine.Box> scaled2x = java.util.Arrays.asList(
                new dev.purefps.module.HudSnapEngine.Box("hud_watermark", 8.0F, 8.0F, 216.0F, 36.0F),
                new dev.purefps.module.HudSnapEngine.Box("hud_fps", 8.0F, 30.0F, 156.0F, 36.0F),
                new dev.purefps.module.HudSnapEngine.Box("hud_cps", 8.0F, 52.0F, 172.0F, 36.0F),
                new dev.purefps.module.HudSnapEngine.Box("hud_ping", 8.0F, 74.0F, 156.0F, 36.0F),
                new dev.purefps.module.HudSnapEngine.Box("hud_sprint", 8.0F, 96.0F, 196.0F, 36.0F)
        );
        java.util.List<dev.purefps.module.HudSnapEngine.Box> resolved =
                dev.purefps.module.HudSnapEngine.resolveHudOverlaps(scaled2x, 960.0F, 540.0F);
        assertEquals(scaled2x.size(), resolved.size());
        for (int i = 0; i < resolved.size(); i++) {
            dev.purefps.module.HudSnapEngine.Box a = resolved.get(i);
            assertTrue("Box " + a.id + " hors borne gauche/haut", a.x >= 1.0F && a.y >= 1.0F);
            assertTrue("Box " + a.id + " hors borne droite/bas", a.x + a.w <= 960.0F && a.y + a.h <= 540.0F);
            for (int j = i + 1; j < resolved.size(); j++) {
                dev.purefps.module.HudSnapEngine.Box b = resolved.get(j);
                assertFalse("Chevauchement résiduel entre " + a.id + " et " + b.id,
                        dev.purefps.module.HudSnapEngine.boxesOverlap(a.x, a.y, a.w, a.h, b.x, b.y, b.w, b.h));
            }
        }
        // Déterminisme strict : un second appel produit exactement les mêmes coordonnées
        java.util.List<dev.purefps.module.HudSnapEngine.Box> resolved2 =
                dev.purefps.module.HudSnapEngine.resolveHudOverlaps(scaled2x, 960.0F, 540.0F);
        for (int i = 0; i < resolved.size(); i++) {
            assertEquals(resolved.get(i).x, resolved2.get(i).x, 1e-4F);
            assertEquals(resolved.get(i).y, resolved2.get(i).y, 1e-4F);
        }

        // 2. Petit écran 480x270 à 1.5x avec colonne verticale saturée -> déborde proprement en seconde colonne sans chevauchement
        java.util.List<dev.purefps.module.HudSnapEngine.Box> tightScreen = new java.util.ArrayList<dev.purefps.module.HudSnapEngine.Box>();
        for (int i = 0; i < 8; i++) {
            tightScreen.add(new dev.purefps.module.HudSnapEngine.Box("w_" + i, 4.0F, 4.0F + i * 20.0F, 120.0F, 34.0F));
        }
        java.util.List<dev.purefps.module.HudSnapEngine.Box> tightResolved =
                dev.purefps.module.HudSnapEngine.resolveHudOverlaps(tightScreen, 480.0F, 270.0F);
        for (int i = 0; i < tightResolved.size(); i++) {
            dev.purefps.module.HudSnapEngine.Box a = tightResolved.get(i);
            assertTrue(a.x >= 1.0F && a.y >= 1.0F && a.x + a.w <= 480.0F && a.y + a.h <= 270.0F);
            for (int j = i + 1; j < tightResolved.size(); j++) {
                dev.purefps.module.HudSnapEngine.Box b = tightResolved.get(j);
                assertFalse("Chevauchement sur petit écran entre " + a.id + " et " + b.id,
                        dev.purefps.module.HudSnapEngine.boxesOverlap(a.x, a.y, a.w, a.h, b.x, b.y, b.w, b.h));
            }
        }

        // 3. Widget épinglé (drag en cours) reste strictement immobile pendant que le voisin s'écarte
        java.util.List<dev.purefps.module.HudSnapEngine.Box> pinnedCase = java.util.Arrays.asList(
                new dev.purefps.module.HudSnapEngine.Box("hud_fps", 100.0F, 100.0F, 80.0F, 24.0F),
                new dev.purefps.module.HudSnapEngine.Box("hud_dragged", 110.0F, 105.0F, 80.0F, 24.0F)
        );
        java.util.List<dev.purefps.module.HudSnapEngine.Box> pinnedResolved =
                dev.purefps.module.HudSnapEngine.resolveHudOverlaps(pinnedCase, 960.0F, 540.0F, "hud_dragged");
        assertEquals(110.0F, pinnedResolved.get(1).x, 1e-4F);
        assertEquals(105.0F, pinnedResolved.get(1).y, 1e-4F);
        assertFalse(dev.purefps.module.HudSnapEngine.boxesOverlap(
                pinnedResolved.get(0).x, pinnedResolved.get(0).y, pinnedResolved.get(0).w, pinnedResolved.get(0).h,
                pinnedResolved.get(1).x, pinnedResolved.get(1).y, pinnedResolved.get(1).w, pinnedResolved.get(1).h
        ));

        // 4. Widgets volontairement collés bord-à-bord (0px gap) ne sont PAS déplacés
        java.util.List<dev.purefps.module.HudSnapEngine.Box> edgeGlued = java.util.Arrays.asList(
                new dev.purefps.module.HudSnapEngine.Box("a", 100.0F, 80.0F, 70.0F, 20.0F),
                new dev.purefps.module.HudSnapEngine.Box("b", 170.0F, 80.0F, 64.0F, 20.0F)
        );
        java.util.List<dev.purefps.module.HudSnapEngine.Box> gluedResolved =
                dev.purefps.module.HudSnapEngine.resolveHudOverlaps(edgeGlued, 960.0F, 540.0F);
        assertEquals(100.0F, gluedResolved.get(0).x, 1e-4F);
        assertEquals(170.0F, gluedResolved.get(1).x, 1e-4F);
    }

    @Test
    public void testGlobalHudStyleSyncOverrideApplyAllLegacyRadiusMigrationAndConfigPersistence() throws Exception {
        dev.purefps.module.MashModules.ensureRegistered();
        String prevModSnapshot = dev.purefps.module.MashModules.serializeToJsonString();

        java.lang.reflect.Field fInit = PureFPSConfig.class.getDeclaredField("initialized");
        java.lang.reflect.Field fConfigFile = PureFPSConfig.class.getDeclaredField("configFile");
        java.lang.reflect.Field fLastMod = PureFPSConfig.class.getDeclaredField("loadedFileLastModified");
        java.lang.reflect.Field fModFile = dev.purefps.module.MashModules.class.getDeclaredField("modulesFile");
        fInit.setAccessible(true);
        fConfigFile.setAccessible(true);
        fLastMod.setAccessible(true);
        fModFile.setAccessible(true);

        boolean prevInit = fInit.getBoolean(null);
        File prevConfigFile = (File) fConfigFile.get(null);
        long prevLastMod = fLastMod.getLong(null);
        File prevModFile = (File) fModFile.get(null);

        float prevScale = PureFPSConfig.globalHudScale;
        boolean prevAntiOverlap = PureFPSConfig.hudAntiOverlap;
        boolean prevStyleEn = PureFPSConfig.globalHudStyleEnabled;
        boolean prevBg = PureFPSConfig.globalHudBg;
        int prevBgAlpha = PureFPSConfig.globalHudBgAlpha;
        int prevBgCol = PureFPSConfig.globalHudBgColor;
        boolean prevBorder = PureFPSConfig.globalHudBorder;
        int prevBorderCol = PureFPSConfig.globalHudBorderColor;
        float prevBorderW = PureFPSConfig.globalHudBorderWidth;
        float prevRadius = PureFPSConfig.globalHudRadius;
        boolean prevShadow = PureFPSConfig.globalHudShadow;
        int prevTextCol = PureFPSConfig.globalHudTextColor;
        int prevAccentCol = PureFPSConfig.globalHudAccentColor;
        String prevTier = PureFPSConfig.adaptivePerformanceTier;

        File tmpDir = java.nio.file.Files.createTempDirectory("purefps-ghud-test-").toFile();
        File cfgDir = new File(tmpDir, "config");
        File propsFile = new File(cfgDir, "purefps.properties");
        File modsFile = new File(cfgDir, "mashclient_modules.json");

        try {
            fInit.setBoolean(null, false);
            fConfigFile.set(null, null);
            fLastMod.setLong(null, 0L);
            PureFPSConfig.init(tmpDir);
            dev.purefps.module.MashModules.init(tmpDir);

            // 1. Vérifier que les 66 widgets HUD exposent hud_use_global (true) & hud_border_width (1.0px) & hud_radius (4.0px)
            java.util.List<dev.purefps.module.MashModule> huds = dev.purefps.module.MashModules.getHudModules();
            assertEquals(66, huds.size());
            for (dev.purefps.module.MashModule h : huds) {
                assertNotNull("hud_use_global manquant sur " + h.getId(), h.hudUseGlobal);
                assertTrue("hud_use_global doit être true par défaut sur " + h.getId(), h.hudUseGlobal.get());
                assertNotNull("hud_border_width manquant sur " + h.getId(), h.hudBorderWidth);
                assertEquals(1.0F, h.hudBorderWidth.get(), 1e-4F);
                assertEquals(4.0F, h.hudCornerRadius.get(), 1e-4F);
            }

            // 2. Migration JSON legacy 5.5 -> 4.0 vs choix explicite 5.5 conservé (zéro hack sentinelle runtime)
            dev.purefps.module.MashModule fpsMod = dev.purefps.module.MashModules.getById("hud_fps");
            dev.purefps.module.MashModule cpsMod = dev.purefps.module.MashModules.getById("hud_cps");
            assertNotNull(fpsMod);
            assertNotNull(cpsMod);
            com.google.gson.JsonObject legacyJson = new com.google.gson.JsonParser()
                    .parse("{\"enabled\":true,\"x\":10,\"y\":10,\"settings\":{\"hud_radius\":5.5}}")
                    .getAsJsonObject();
            fpsMod.fromJson(legacyJson);
            assertEquals("Un fichier legacy sans hud_use_global doit migrer 5.5 -> 4.0", 4.0F, fpsMod.hudCornerRadius.get(), 1e-4F);
            com.google.gson.JsonObject modernJson = new com.google.gson.JsonParser()
                    .parse("{\"enabled\":true,\"x\":10,\"y\":10,\"settings\":{\"hud_use_global\":false,\"hud_radius\":5.5}}")
                    .getAsJsonObject();
            fpsMod.fromJson(modernJson);
            assertEquals("Un choix moderne explicite 5.5px doit être conservé", 5.5F, fpsMod.hudCornerRadius.get(), 1e-4F);

            // 3. Global Style ON + hud_use_global=true applique le global ; hud_use_global=false garde l'individuel
            dev.purefps.client.ui.UiThemePalette theme = dev.purefps.client.ui.UiThemePalette.CARBON;
            PureFPSConfig.globalHudStyleEnabled = true;
            PureFPSConfig.globalHudBg = true;
            PureFPSConfig.globalHudBgAlpha = 45;
            PureFPSConfig.globalHudBgColor = 0xCC112233;
            PureFPSConfig.globalHudBorder = true;
            PureFPSConfig.globalHudBorderColor = 0xFF33AAFF;
            PureFPSConfig.globalHudBorderWidth = 2.5F;
            PureFPSConfig.globalHudRadius = 8.5F;
            PureFPSConfig.globalHudShadow = false;
            PureFPSConfig.globalHudTextColor = 0xFFEEEEEE;
            PureFPSConfig.globalHudAccentColor = 0xFF22DD88;

            fpsMod.hudUseGlobal.set(false);
            fpsMod.hudBgOpacity.set(95.0F);
            fpsMod.hudCornerRadius.set(2.0F);
            fpsMod.hudBorderWidth.set(1.5F);
            fpsMod.hudTextShadow.set(true);
            fpsMod.hudTextColor.setArgb(0xFFFFAA00);

            cpsMod.hudUseGlobal.set(true);
            cpsMod.hudCornerRadius.set(1.0F);

            // cpsMod hérite 100 % du global
            assertTrue(dev.purefps.module.MashHudRenderer.isUsingGlobalStyle(cpsMod));
            assertEquals(45.0F, dev.purefps.module.MashHudRenderer.resolveHudBgOpacity(cpsMod), 1e-4F);
            assertEquals(0xCC112233, dev.purefps.module.MashHudRenderer.resolveHudBgBaseColor(cpsMod, theme));
            assertEquals(0xFF33AAFF, dev.purefps.module.MashHudRenderer.resolveHudBorderColor(cpsMod, theme, 1.0F));
            assertEquals(2.5F, dev.purefps.module.MashHudRenderer.resolveHudBorderWidth(cpsMod), 1e-4F);
            assertEquals(8.5F, dev.purefps.module.MashHudRenderer.resolveHudCornerRadius(cpsMod), 1e-4F);
            assertFalse(dev.purefps.module.MashHudRenderer.resolveHudTextShadow(cpsMod, theme));
            assertEquals(0xFFEEEEEE, dev.purefps.module.MashHudRenderer.resolveHudTextColor(cpsMod, theme, 0L, 0, 1.0F));
            assertEquals(0xFF22DD88, dev.purefps.module.MashHudRenderer.resolveHudAccentColor(cpsMod, theme, 0L, 1.0F));

            // Épaisseur physique bordure proportionnelle à borderWidth * effectiveScale
            dev.purefps.client.ui.NanoUiRenderer.setScaleFactor(2);
            assertEquals(2.5F, dev.purefps.module.MashHudRenderer.resolveHudBorderPhysPx(cpsMod, 1.0F), 1e-4F);
            assertEquals(5.0F, dev.purefps.module.MashHudRenderer.resolveHudBorderPhysPx(cpsMod, 2.0F), 1e-4F);

            // fpsMod en override individuel (hud_use_global=false)
            assertFalse(dev.purefps.module.MashHudRenderer.isUsingGlobalStyle(fpsMod));
            assertEquals(95.0F, dev.purefps.module.MashHudRenderer.resolveHudBgOpacity(fpsMod), 1e-4F);
            assertEquals(2.0F, dev.purefps.module.MashHudRenderer.resolveHudCornerRadius(fpsMod), 1e-4F);
            assertEquals(1.5F, dev.purefps.module.MashHudRenderer.resolveHudBorderWidth(fpsMod), 1e-4F);
            assertTrue(dev.purefps.module.MashHudRenderer.resolveHudTextShadow(fpsMod, theme));
            assertEquals(0xFFFFAA00, dev.purefps.module.MashHudRenderer.resolveHudTextColor(fpsMod, theme, 0L, 0, 1.0F));

            // 4. applyGlobalHudStyleToAll() synchronise les 66 widgets + invalide HudCache + sauve PureFPSConfig AVANT MashModules
            dev.purefps.module.MashModules.applyGlobalHudStyleToAll();
            assertTrue(PureFPSConfig.globalHudStyleEnabled);
            assertFalse("applyGlobalHudStyleToAll doit invalider HudCache", HudCache.isContentValidForTest());
            for (dev.purefps.module.MashModule h : huds) {
                assertTrue("hud_use_global doit repasser à true sur " + h.getId(), h.usesGlobalHudStyle());
                assertEquals(8.5F, h.hudCornerRadius.get(), 1e-4F);
                assertEquals(2.5F, h.hudBorderWidth.get(), 1e-4F);
            }
            assertTrue(propsFile.isFile());
            assertTrue(modsFile.isFile());
            assertTrue("purefps.properties ne doit pas être strictement plus récent (+500ms) que mashclient_modules.json",
                    propsFile.lastModified() <= modsFile.lastModified() + 10L);

            // 5. Persistance complète save/reload des 14 nouvelles clés dans purefps.properties
            PureFPSConfig.setGlobalHudScale(1.35F);
            PureFPSConfig.hudAntiOverlap = false;
            PureFPSConfig.setAdaptivePerformanceTier("low");
            PureFPSConfig.save();

            // Écraser en mémoire puis recharger depuis le disque
            PureFPSConfig.globalHudScale = 1.0F;
            PureFPSConfig.hudAntiOverlap = true;
            PureFPSConfig.globalHudStyleEnabled = false;
            PureFPSConfig.globalHudBg = false;
            PureFPSConfig.globalHudBgAlpha = 10;
            PureFPSConfig.globalHudBgColor = 0;
            PureFPSConfig.globalHudBorder = false;
            PureFPSConfig.globalHudBorderColor = 0;
            PureFPSConfig.globalHudBorderWidth = 0.5F;
            PureFPSConfig.globalHudRadius = 0.0F;
            PureFPSConfig.globalHudShadow = true;
            PureFPSConfig.globalHudTextColor = 0;
            PureFPSConfig.globalHudAccentColor = 0;
            PureFPSConfig.adaptivePerformanceTier = "high";

            PureFPSConfig.load();
            assertEquals(1.35F, PureFPSConfig.globalHudScale, 1e-4F);
            assertFalse(PureFPSConfig.hudAntiOverlap);
            assertTrue(PureFPSConfig.globalHudStyleEnabled);
            assertTrue(PureFPSConfig.globalHudBg);
            assertEquals(45, PureFPSConfig.globalHudBgAlpha);
            assertEquals(0xCC112233, PureFPSConfig.globalHudBgColor);
            assertTrue(PureFPSConfig.globalHudBorder);
            assertEquals(0xFF33AAFF, PureFPSConfig.globalHudBorderColor);
            assertEquals(2.5F, PureFPSConfig.globalHudBorderWidth, 1e-4F);
            assertEquals(8.5F, PureFPSConfig.globalHudRadius, 1e-4F);
            assertFalse(PureFPSConfig.globalHudShadow);
            assertEquals(0xFFEEEEEE, PureFPSConfig.globalHudTextColor);
            assertEquals(0xFF22DD88, PureFPSConfig.globalHudAccentColor);
            assertEquals("low", PureFPSConfig.adaptivePerformanceTier);
            assertEquals(AdaptivePerformanceTuner.HardwareTier.LOW, AdaptivePerformanceTuner.getEffectiveTier());
        } finally {
            dev.purefps.module.MashModules.deserializeFromJsonStringForTest(prevModSnapshot);
            PureFPSConfig.globalHudScale = prevScale;
            PureFPSConfig.hudAntiOverlap = prevAntiOverlap;
            PureFPSConfig.globalHudStyleEnabled = prevStyleEn;
            PureFPSConfig.globalHudBg = prevBg;
            PureFPSConfig.globalHudBgAlpha = prevBgAlpha;
            PureFPSConfig.globalHudBgColor = prevBgCol;
            PureFPSConfig.globalHudBorder = prevBorder;
            PureFPSConfig.globalHudBorderColor = prevBorderCol;
            PureFPSConfig.globalHudBorderWidth = prevBorderW;
            PureFPSConfig.globalHudRadius = prevRadius;
            PureFPSConfig.globalHudShadow = prevShadow;
            PureFPSConfig.globalHudTextColor = prevTextCol;
            PureFPSConfig.globalHudAccentColor = prevAccentCol;
            PureFPSConfig.adaptivePerformanceTier = prevTier;
            PureFPSConfig.sanitizeAll();
            PureFPSConfig.consumeDirty();
            fInit.setBoolean(null, prevInit);
            fConfigFile.set(null, prevConfigFile);
            fLastMod.setLong(null, prevLastMod);
            fModFile.set(null, prevModFile);
            PureFPSIo.deleteQuietly(propsFile);
            PureFPSIo.deleteQuietly(modsFile);
            PureFPSIo.deleteQuietly(cfgDir);
            PureFPSIo.deleteQuietly(tmpDir);
        }
    }

    @Test
    public void testAudioFixesSerializationByteBufferDoubleNullUnfocusedMuteAndMonotonicLimiter() throws Exception {
        // 1. INI OpenAL Soft 4x512 stable
        String ini = dev.purefps.client.audio.LowLatencyAudioConfigurator.buildAlsoftIniContent();
        assertTrue(ini.contains("periods = 4"));
        assertTrue(ini.contains("period_size = 512"));

        // 2. Sérialisation anti-chevauchement des reloads SoundManager
        dev.purefps.client.audio.LowLatencyAudioConfigurator.clearReloadInProgressIfIdle();
        assertFalse(dev.purefps.client.audio.LowLatencyAudioConfigurator.isReloadInProgress());
        try {
            assertFalse("Premier reload doit acquérir le verrou sans différer",
                    dev.purefps.client.audio.LowLatencyAudioConfigurator.tryDeferOverlappingReload(null));
            assertTrue(dev.purefps.client.audio.LowLatencyAudioConfigurator.isReloadInProgress());
            assertTrue("Un second reload concurrent doit être différé/coalescé",
                    dev.purefps.client.audio.LowLatencyAudioConfigurator.tryDeferOverlappingReload(null));
        } finally {
            dev.purefps.client.audio.LowLatencyAudioConfigurator.clearReloadInProgressIfIdle();
        }
        assertFalse(dev.purefps.client.audio.LowLatencyAudioConfigurator.isReloadInProgress());

        // 3. Parsing UTF-8 ByteBuffer double-null (\0\0) multi-périphériques (fix Bug Audio #2)
        java.lang.reflect.Method parseMethod = dev.purefps.client.audio.LowLatencyAudioConfigurator.class
                .getDeclaredMethod("readDoubleNullUtf8FromByteBuffer", ByteBuffer.class, java.util.List.class);
        parseMethod.setAccessible(true);
        byte[] multiDevicesBytes = "OpenAL Soft on Speakers (Realtek)\0OpenAL Soft on Casque USB (Édition)\0HDMI Audio\0\0"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8);
        ByteBuffer directBuf = ByteBuffer.allocateDirect(multiDevicesBytes.length);
        directBuf.put(multiDevicesBytes);
        directBuf.flip();
        java.util.List<String> parsedDevices = new java.util.ArrayList<String>();
        boolean sawDoubleNull = (Boolean) parseMethod.invoke(null, directBuf, parsedDevices);
        assertTrue("Doit détecter le terminateur double-null \\0\\0", sawDoubleNull);
        assertEquals(3, parsedDevices.size());
        assertEquals("OpenAL Soft on Speakers (Realtek)", parsedDevices.get(0));
        assertEquals("OpenAL Soft on Casque USB (Édition)", parsedDevices.get(1));
        assertEquals("HDMI Audio", parsedDevices.get(2));

        // 4. Mute hors-focus non-destructif (Bug Audio #7) : AL_GAIN uniquement, JAMAIS GameSettings/options.txt
        boolean prevEnabled = PureFPSConfig.enabled;
        boolean prevMuteFlag = dev.purefps.module.MashFlags.muteUnfocusedAudio;
        try {
            PureFPSConfig.enabled = true;
            dev.purefps.module.MashFlags.muteUnfocusedAudio = true;

            dev.purefps.module.MashHudRenderer.updateUnfocusedMute(false, 0.75F);
            assertTrue(dev.purefps.client.audio.LowLatencyAudioConfigurator.isUnfocusedMuted());
            assertTrue(dev.purefps.client.audio.MashAudioEngine.isUnfocusedMuted());

            dev.purefps.module.MashHudRenderer.updateUnfocusedMute(true, 0.75F);
            assertFalse(dev.purefps.client.audio.LowLatencyAudioConfigurator.isUnfocusedMuted());
            assertFalse(dev.purefps.client.audio.MashAudioEngine.isUnfocusedMuted());

            // API directe LowLatencyAudioConfigurator.setUnfocusedMuted
            dev.purefps.client.audio.LowLatencyAudioConfigurator.setUnfocusedMuted(true);
            assertTrue(dev.purefps.client.audio.LowLatencyAudioConfigurator.isUnfocusedMuted());
            dev.purefps.client.audio.LowLatencyAudioConfigurator.setUnfocusedMuted(false);
            assertFalse(dev.purefps.client.audio.LowLatencyAudioConfigurator.isUnfocusedMuted());
        } finally {
            dev.purefps.client.audio.LowLatencyAudioConfigurator.setUnfocusedMuted(false);
            dev.purefps.module.MashFlags.muteUnfocusedAudio = prevMuteFlag;
            PureFPSConfig.enabled = prevEnabled;
        }

        // 5. Limiteur monotone (fonctionne même quand playTime est gelé en pause)
        dev.purefps.client.audio.LowLatencyAudioConfigurator.resetLimiterState();
        long t0 = System.nanoTime();
        for (int i = 0; i < 3; i++) {
            assertTrue(dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnMonotonicWindow(t0, "minecraft:gui.button.press", 3));
        }
        assertFalse(dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnMonotonicWindow(t0 + 1_000_000L, "minecraft:gui.button.press", 3));
        assertTrue("La fenêtre monotone suivante (+60 ms) doit autoriser à nouveau les clics",
                dev.purefps.client.audio.LowLatencyAudioConfigurator.allowSoundOnMonotonicWindow(t0 + 60_000_000L, "minecraft:gui.button.press", 3));
    }

    @Test
    public void testAdaptivePerformanceTunerTiersCommandsAnd167ModulesIntegrity() {
        String prevTier = PureFPSConfig.adaptivePerformanceTier;
        float prevScale = PureFPSConfig.globalHudScale;
        boolean prevSync = PureFPSConfig.globalHudStyleEnabled;
        try {
            AdaptivePerformanceTuner.resetForTest();

            // 1. Classification matérielle pure LOW / MID / HIGH
            assertEquals(AdaptivePerformanceTuner.HardwareTier.LOW,
                    AdaptivePerformanceTuner.detectHardwareTier("Intel(R) UHD Graphics 630", "4.6.0", 8, 4_000_000_000L, false));
            assertEquals(AdaptivePerformanceTuner.HardwareTier.LOW,
                    AdaptivePerformanceTuner.detectHardwareTier("NVIDIA GeForce GTX 1060", "4.6.0", 4, 4_000_000_000L, false));
            assertEquals(AdaptivePerformanceTuner.HardwareTier.LOW,
                    AdaptivePerformanceTuner.detectHardwareTier("NVIDIA GeForce RTX 3060", "4.6.0", 12, 1_900_000_000L, false));
            assertEquals(AdaptivePerformanceTuner.HardwareTier.MID,
                    AdaptivePerformanceTuner.detectHardwareTier("NVIDIA GeForce GTX 1660", "4.6.0", 6, 3_800_000_000L, false));
            assertEquals(AdaptivePerformanceTuner.HardwareTier.HIGH,
                    AdaptivePerformanceTuner.detectHardwareTier("NVIDIA GeForce RTX 4070", "4.6.0", 16, 4_000_000_000L, false));

            // 2. Câblage PureFPSConfig.adaptivePerformanceTier -> AdaptivePerformanceTuner (auto / low / mid / high)
            PureFPSConfig.setAdaptivePerformanceTier("low");
            assertEquals("low", PureFPSConfig.adaptivePerformanceTier);
            assertEquals(AdaptivePerformanceTuner.HardwareTier.LOW, AdaptivePerformanceTuner.getEffectiveTier());
            assertTrue(AdaptivePerformanceTuner.shouldRecommendGpuFramePacer(AdaptivePerformanceTuner.HardwareTier.LOW, false));
            assertFalse(AdaptivePerformanceTuner.shouldRecommendGpuFramePacer(AdaptivePerformanceTuner.HardwareTier.LOW, true));

            PureFPSConfig.setAdaptivePerformanceTier("mid");
            assertEquals(AdaptivePerformanceTuner.HardwareTier.MID, AdaptivePerformanceTuner.getEffectiveTier());

            PureFPSConfig.setAdaptivePerformanceTier("high");
            assertEquals(AdaptivePerformanceTuner.HardwareTier.HIGH, AdaptivePerformanceTuner.getEffectiveTier());

            PureFPSConfig.setAdaptivePerformanceTier("invalid_value");
            assertEquals("auto", PureFPSConfig.adaptivePerformanceTier);
            assertEquals(AdaptivePerformanceTuner.PerformanceTierMode.AUTO, AdaptivePerformanceTuner.getModeOverride());

            // 3. Nouvelles sous-commandes PureFPSCommand : hudscale, hudsync, tier
            dev.purefps.command.PureFPSCommand cmd = new dev.purefps.command.PureFPSCommand();
            assertNotNull(cmd.getSubcommand("hudscale"));
            assertNotNull(cmd.getSubcommand("hudsync"));
            assertNotNull(cmd.getSubcommand("tier"));

            cmd.processCommand(null, new String[]{"hudscale", "1.45"});
            assertEquals(1.45F, PureFPSConfig.globalHudScale, 1e-4F);
            cmd.processCommand(null, new String[]{"hudscale", "reset"});
            assertEquals(1.00F, PureFPSConfig.globalHudScale, 1e-4F);

            cmd.processCommand(null, new String[]{"hudsync", "on"});
            assertTrue(PureFPSConfig.globalHudStyleEnabled);
            cmd.processCommand(null, new String[]{"hudsync", "off"});
            assertFalse(PureFPSConfig.globalHudStyleEnabled);

            cmd.processCommand(null, new String[]{"tier", "high"});
            assertEquals("high", PureFPSConfig.adaptivePerformanceTier);
            assertEquals(AdaptivePerformanceTuner.HardwareTier.HIGH, AdaptivePerformanceTuner.getEffectiveTier());
            cmd.processCommand(null, new String[]{"tier", "auto"});
            assertEquals("auto", PureFPSConfig.adaptivePerformanceTier);

            // 4. Intégrité stricte des 168 modules (66 HUD + 102 non-HUD, incluant pvp_freelook & hud_music) + traductions EN
            dev.purefps.module.MashModules.ensureRegistered();
            assertEquals(168, dev.purefps.module.MashModules.getAll().size());
            assertEquals(66, dev.purefps.module.MashModules.getHudModules().size());
            assertNotNull(dev.purefps.module.MashModules.getById("pvp_freelook"));
            assertEquals("Use Global Style", dev.purefps.module.MashEnglishCatalog.translateSettingName("hud_use_global", "Style global"));
            assertEquals("Border Width", dev.purefps.module.MashEnglishCatalog.translateSettingName("hud_border_width", "Épaisseur bordure"));
        } finally {
            PureFPSConfig.globalHudScale = prevScale;
            PureFPSConfig.globalHudStyleEnabled = prevSync;
            PureFPSConfig.setAdaptivePerformanceTier(prevTier);
            PureFPSConfig.consumeDirty();
            AdaptivePerformanceTuner.resetForTest();
            AdaptivePerformanceTuner.setModeOverride(PureFPSConfig.adaptivePerformanceTier);
        }
    }

    @Test
    public void testFreelookAllowedOnAllServersIncludingHypixel() {
        // La détection Hypixel reste intacte pour AutoGG et les onglets Chat Hypixel
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("mc.hypixel.net"));
        assertTrue(dev.purefps.client.ClientEventBridge.isHypixelServerAddress("hypixel.net"));

        // pvp_freelook reste présent, actif côté client et sans blocage par serveur (Hold et Toggle)
        dev.purefps.module.MashModules.ensureRegistered();
        assertNotNull(dev.purefps.module.MashModules.MOD_FREELOOK);
        assertEquals("pvp_freelook", dev.purefps.module.MashModules.MOD_FREELOOK.getId());

        // Mode Hold (toggleMode = false)
        assertTrue(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, true, false, false, true));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, true, false, true, false));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(false, true, false, false, true));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, false, false, false, true));

        // Mode Toggle (toggleMode = true)
        assertTrue(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, true, true, true, false));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, true, true, false, true));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(false, true, true, true, false));
        assertFalse(dev.purefps.client.ClientEventBridge.shouldActivateFreelook(true, false, true, true, false));
    }

    @Test
    public void testMusicHudBridgeParsingAndSyncedLyricLookup() throws Exception {
        String prevModSnapshot = dev.purefps.module.MashModules.serializeToJsonString();
        File tmpMc = java.nio.file.Files.createTempDirectory("mashclient_music_test_").toFile();
        File cacheDir = new File(tmpMc, dev.purefps.client.MusicHudBridge.CACHE_DIR_NAME);
        File nowPlayingFile = new File(cacheDir, dev.purefps.client.MusicHudBridge.CACHE_FILE_NAME);
        try {
            dev.purefps.client.MusicHudBridge.resetForTest();
            dev.purefps.module.MashModules.ensureRegistered();

            // 1. Enregistrement complet du 168e module hud_music + ses 4 réglages + recherche bilingue
            dev.purefps.module.MashModule musicMod = dev.purefps.module.MashModules.getById("hud_music");
            assertNotNull("hud_music doit être enregistré", musicMod);
            assertEquals(dev.purefps.module.MashCategory.HUD, musicMod.getCategory());
            assertTrue(musicMod.isHudWidget());
            assertFalse("hud_music doit être désactivé par défaut", musicMod.isDefaultEnabled());
            assertEquals(8.0F, musicMod.getDefaultHudX(), 0.01F);
            assertEquals(224.0F, musicMod.getDefaultHudY(), 0.01F);
            assertEquals("Musique", musicMod.getName());
            assertEquals("Music", musicMod.getEnglishName());

            dev.purefps.module.MashSetting.BooleanSetting showLyrics =
                    musicMod.getSetting("show_lyrics", dev.purefps.module.MashSetting.BooleanSetting.class);
            dev.purefps.module.MashSetting.BooleanSetting showProgress =
                    musicMod.getSetting("show_progress", dev.purefps.module.MashSetting.BooleanSetting.class);
            dev.purefps.module.MashSetting.BooleanSetting showArtist =
                    musicMod.getSetting("show_artist", dev.purefps.module.MashSetting.BooleanSetting.class);
            dev.purefps.module.MashSetting.BooleanSetting compactMode =
                    musicMod.getSetting("compact_mode", dev.purefps.module.MashSetting.BooleanSetting.class);
            assertNotNull(showLyrics);
            assertNotNull(showProgress);
            assertNotNull(showArtist);
            assertNotNull(compactMode);
            assertTrue(showLyrics.get());
            assertTrue(showProgress.get());
            assertTrue(showArtist.get());
            assertFalse(compactMode.get());

            assertEquals("Show Synced Lyrics",
                    dev.purefps.module.MashEnglishCatalog.translateSettingName("show_lyrics", showLyrics.getName()));
            assertEquals("Show Progress Bar",
                    dev.purefps.module.MashEnglishCatalog.translateSettingName("show_progress", showProgress.getName()));
            assertEquals("Show Artist",
                    dev.purefps.module.MashEnglishCatalog.translateSettingName("show_artist", showArtist.getName()));
            assertEquals("Compact Mode",
                    dev.purefps.module.MashEnglishCatalog.translateSettingName("compact_mode", compactMode.getName()));

            String[] queries = {"musi", "music", "musique", "spotify", "apple music", "lyrics", "paroles"};
            for (String q : queries) {
                java.util.List<dev.purefps.module.MashModule> hits = dev.purefps.module.MashModules.search(q);
                assertFalse("Aucun résultat pour '" + q + "'", hits.isEmpty());
                assertEquals("hud_music doit être en tête pour '" + q + "'", "hud_music", hits.get(0).getId());
            }

            // Flag O(1) MashFlags.hudMusic synchronisé avec l'activation du module
            musicMod.setEnabled(false);
            assertFalse(dev.purefps.module.MashFlags.hudMusic);
            musicMod.setEnabled(true);
            assertTrue(dev.purefps.module.MashFlags.hudMusic);
            musicMod.setEnabled(false);
            assertFalse(dev.purefps.module.MashFlags.hudMusic);

            // 2. Parsing JSON now_playing.json (y compris tri automatique si synced_lyrics non trié)
            long t0 = 1_735_570_000_000L;
            String json = "{"
                    + "\"enabled\": true,"
                    + "\"playing\": true,"
                    + "\"status\": \"playing\","
                    + "\"source\": \"spotify\","
                    + "\"source_label\": \"Spotify\","
                    + "\"title\": \"Blinding Lights\","
                    + "\"artist\": \"The Weeknd\","
                    + "\"album\": \"After Hours\","
                    + "\"position_ms\": 42500,"
                    + "\"duration_ms\": 198000,"
                    + "\"updated_at_ms\": " + t0 + ","
                    + "\"lyrics_status\": \"synced\","
                    + "\"synced_lyrics\": ["
                    + "  {\"time_ms\": 48000, \"text\": \"I said, ooh, I'm blinded by the lights\"},"
                    + "  {\"time_ms\": 12450, \"text\": \"I've been tryna call\"},"
                    + "  {\"time_ms\": 42500, \"text\": \"You can turn me on with just a touch, baby\"}"
                    + "],"
                    + "\"plain_lyrics\": \"I've been tryna call\\nI've been on my own\""
                    + "}";

            dev.purefps.client.MusicHudBridge.MusicSnapshot snap = dev.purefps.client.MusicHudBridge.parseJson(json);
            assertNotNull(snap);
            assertTrue(snap.hasTrack());
            assertTrue(snap.playing);
            assertEquals("spotify", snap.source);
            assertEquals("Spotify", snap.sourceLabel);
            assertEquals("Blinding Lights", snap.title);
            assertEquals("The Weeknd", snap.artist);
            assertEquals("After Hours", snap.album);
            assertEquals(42500L, snap.positionMs);
            assertEquals(198000L, snap.durationMs);
            assertEquals(t0, snap.updatedAtMs);
            assertEquals("I've been tryna call", snap.firstPlainLine);
            assertEquals(3, snap.lyricTimesMs.length);
            assertEquals(12450L, snap.lyricTimesMs[0]);
            assertEquals(42500L, snap.lyricTimesMs[1]);
            assertEquals(48000L, snap.lyricTimesMs[2]);

            // 3. Recherche binaire O(log N) des paroles synchronisées
            assertEquals(-1, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 0L));
            assertEquals(-1, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 12449L));
            assertEquals(0, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 12450L));
            assertEquals(0, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 42499L));
            assertEquals(1, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 42500L));
            assertEquals(1, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 47999L));
            assertEquals(2, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 48000L));
            assertEquals(2, dev.purefps.client.MusicHudBridge.findActiveLyricIndex(snap, 198000L));

            // 4. Interpolation de position & clamp à durationMs
            assertFalse(dev.purefps.client.MusicHudBridge.isExpired(snap, t0 + 10_000L));
            assertEquals(52500L, dev.purefps.client.MusicHudBridge.computeEffectivePositionMs(snap, t0 + 10_000L));
            assertEquals(198000L, dev.purefps.client.MusicHudBridge.computeEffectivePositionMs(snap, t0 + 500_000L));

            // Pause non expirée (<= 180s) vs expirée (> 180s)
            String pausedJson = json.replace("\"playing\": true", "\"playing\": false")
                    .replace("\"status\": \"playing\"", "\"status\": \"paused\"");
            dev.purefps.client.MusicHudBridge.MusicSnapshot pausedSnap = dev.purefps.client.MusicHudBridge.parseJson(pausedJson);
            assertNotNull(pausedSnap);
            assertTrue(pausedSnap.hasTrack());
            assertFalse(dev.purefps.client.MusicHudBridge.isExpired(pausedSnap, t0 + 60_000L));
            assertEquals(42500L, dev.purefps.client.MusicHudBridge.computeEffectivePositionMs(pausedSnap, t0 + 60_000L));
            assertTrue(dev.purefps.client.MusicHudBridge.isExpired(pausedSnap, t0 + 180_001L));
            assertEquals(-1L, dev.purefps.client.MusicHudBridge.computeEffectivePositionMs(pausedSnap, t0 + 180_001L));

            // Format mm:ss (cache 0..599s + au-delà)
            assertEquals("00:00", dev.purefps.client.MusicHudBridge.formatTimeMmSs(-100L));
            assertEquals("00:00", dev.purefps.client.MusicHudBridge.formatTimeMmSs(0L));
            assertEquals("00:42", dev.purefps.client.MusicHudBridge.formatTimeMmSs(42_500L));
            assertEquals("03:18", dev.purefps.client.MusicHudBridge.formatTimeMmSs(198_000L));
            assertEquals("10:05", dev.purefps.client.MusicHudBridge.formatTimeMmSs(605_000L));

            // 5. Polling zéro-lecture si fichier inchangé + rechargement si modifié + purge si supprimé
            assertTrue(cacheDir.mkdirs());
            assertTrue(PureFPSIo.writeAtomicUtf8(nowPlayingFile, json));
            assertTrue("Premier poll doit charger now_playing.json", dev.purefps.client.MusicHudBridge.pollFileNow(nowPlayingFile));
            assertNotNull(dev.purefps.client.MusicHudBridge.getSnapshot());
            assertEquals("Blinding Lights", dev.purefps.client.MusicHudBridge.getSnapshot().title);
            assertFalse("Second poll sans changement mtime/taille doit éviter toute relecture",
                    dev.purefps.client.MusicHudBridge.pollFileNow(nowPlayingFile));

            String appleJson = json.replace("\"spotify\"", "\"apple_music\"")
                    .replace("\"Spotify\"", "\"Apple Music\"")
                    .replace("\"Blinding Lights\"", "\"Starboy\"");
            assertTrue(PureFPSIo.writeAtomicUtf8(nowPlayingFile, appleJson));
            assertTrue("Poll après modification doit recharger", dev.purefps.client.MusicHudBridge.pollFileNow(nowPlayingFile));
            assertEquals("Starboy", dev.purefps.client.MusicHudBridge.getSnapshot().title);
            assertEquals("apple_music", dev.purefps.client.MusicHudBridge.getSnapshot().source);

            PureFPSIo.deleteQuietly(nowPlayingFile);
            assertTrue("Suppression du fichier doit purger le snapshot", dev.purefps.client.MusicHudBridge.pollFileNow(nowPlayingFile));
            assertNull(dev.purefps.client.MusicHudBridge.getSnapshot());
        } finally {
            dev.purefps.client.MusicHudBridge.resetForTest();
            dev.purefps.module.MashModules.deserializeFromJsonStringForTest(prevModSnapshot);
            PureFPSIo.deleteQuietly(nowPlayingFile);
            PureFPSIo.deleteQuietly(cacheDir);
            PureFPSIo.deleteQuietly(tmpMc);
        }
    }
}
