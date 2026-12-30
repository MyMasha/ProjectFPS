package dev.purefps.core;

import net.minecraft.client.renderer.chunk.SetVisibility;
import net.minecraft.util.EnumFacing;

import java.util.BitSet;
import java.util.EnumSet;
import java.util.Set;

/**
 * Flood-fill BFS ultra-rapide sur un ring-buffer int[4096] en ThreadLocal.
 * 1. Remplace la LinkedList<Integer> + IntegerCache + EnumFacing.values().clone() de VisGraph vanilla.
 * 2. Calcule directement SetVisibility depuis le bitmask long[64] opaqueBits d'IslandCoreCuller
 *    (élimine le double scan des 4 096 blocs et l'allocation VisGraph + BitSet par section).
 */
public final class FastVisGraphBFS {

    private static final int DX = 1;
    private static final int DZ = 16;
    private static final int DY = 256;

    private static final int[] BOUNDARY_INDICES = buildBoundaryIndices();

    private static final int BIT_DOWN = 1 << EnumFacing.DOWN.ordinal();
    private static final int BIT_UP = 1 << EnumFacing.UP.ordinal();
    private static final int BIT_NORTH = 1 << EnumFacing.NORTH.ordinal();
    private static final int BIT_SOUTH = 1 << EnumFacing.SOUTH.ordinal();
    private static final int BIT_WEST = 1 << EnumFacing.WEST.ordinal();
    private static final int BIT_EAST = 1 << EnumFacing.EAST.ordinal();
    private static final int ALL_FACES_MASK = 0x3F;
    private static final Set<EnumFacing> ALL_FACINGS_SHARED = EnumSet.allOf(EnumFacing.class);

    private static final class Scratch {
        final int[] queue = new int[4096];
        final long[] visited = new long[64];
        final EnumSet<EnumFacing> faces = EnumSet.noneOf(EnumFacing.class);
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private FastVisGraphBFS() {
    }

    private static int[] buildBoundaryIndices() {
        int[] indices = new int[1352];
        int k = 0;
        for (int x = 0; x < 16; x++) {
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    if (x == 0 || x == 15 || y == 0 || y == 15 || z == 0 || z == 15) {
                        indices[k++] = x | (z << 4) | (y << 8);
                    }
                }
            }
        }
        return indices;
    }

    /**
     * Calcule SetVisibility directement depuis le bitmask opaqueBits[64] déjà collecté par IslandCoreCuller.
     */
    public static SetVisibility computeVisibilityFromOpaqueBits(long[] opaqueBits, int opaqueCount) {
        if (opaqueBits == null || opaqueBits.length < 64 || opaqueCount < 256) {
            return IslandCoreCuller.allOpenVisibility();
        }
        if (opaqueCount >= 4096) {
            return IslandCoreCuller.allOpaqueVisibility();
        }

        Scratch sc = SCRATCH.get();
        long[] visited = sc.visited;
        System.arraycopy(opaqueBits, 0, visited, 0, 64);

        SetVisibility setVisibility = new SetVisibility();
        int[] queue = sc.queue;
        EnumSet<EnumFacing> faces = sc.faces;
        int[] boundary = BOUNDARY_INDICES;
        for (int startIdx : boundary) {
            if ((visited[startIdx >>> 6] & (1L << (startIdx & 63))) == 0L) {
                int faceMask = floodFillLongMask(visited, queue, startIdx);
                if (faceMask == ALL_FACES_MASK) {
                    faces.clear();
                    return IslandCoreCuller.allOpenVisibility();
                }
                // >= 2 bits actifs
                if ((faceMask & (faceMask - 1)) != 0) {
                    faces.clear();
                    for (int f = 0; f < 6; f++) {
                        if ((faceMask & (1 << f)) != 0) {
                            faces.add(WorldLookupCaches.FACINGS[f]);
                        }
                    }
                    setVisibility.setManyVisible(faces);
                }
            }
        }
        faces.clear();
        return setVisibility;
    }

    /**
     * Flood-fill caméra direct sur bitmask long[64] avec sortie anticipée immédiate dès que les 6 faces
     * sont atteintes (évite d'inonder les ~4 000 blocs d'air en vol en plein air).
     * Attention : le Set retourné lorsque les 6 faces sont atteintes est partagé et ne doit jamais être muté.
     */
    public static Set<EnumFacing> floodFillVisibleFaces(long[] opaqueBits, int startIndex) {
        if (opaqueBits == null || opaqueBits.length < 64 || startIndex < 0 || startIndex >= 4096) {
            return ALL_FACINGS_SHARED;
        }
        Scratch sc = SCRATCH.get();
        long[] visited = sc.visited;
        System.arraycopy(opaqueBits, 0, visited, 0, 64);
        int faceMask = floodFillLongMask(visited, sc.queue, startIndex);
        if (faceMask == ALL_FACES_MASK) {
            return ALL_FACINGS_SHARED;
        }
        EnumSet<EnumFacing> visibleFaces = EnumSet.noneOf(EnumFacing.class);
        for (int f = 0; f < 6; f++) {
            if ((faceMask & (1 << f)) != 0) {
                visibleFaces.add(WorldLookupCaches.FACINGS[f]);
            }
        }
        return visibleFaces;
    }

    private static int enqueueLongMask(long[] visited, int[] queue, int tail, int n) {
        int w = n >>> 6;
        long m = 1L << (n & 63);
        if ((visited[w] & m) == 0L) {
            visited[w] |= m;
            if (tail < queue.length) {
                queue[tail++] = n;
            }
        }
        return tail;
    }

    private static int floodFillLongMask(long[] visited, int[] queue, int startIndex) {
        int faceMask = 0;
        int head = 0;
        int tail = 0;

        visited[startIndex >>> 6] |= (1L << (startIndex & 63));
        queue[tail++] = startIndex;

        while (head < tail) {
            int idx = queue[head++];
            int x = idx & 15;
            int z = (idx >>> 4) & 15;
            int y = (idx >>> 8) & 15;

            if (x == 0) faceMask |= BIT_WEST;
            else tail = enqueueLongMask(visited, queue, tail, idx - DX);

            if (x == 15) faceMask |= BIT_EAST;
            else tail = enqueueLongMask(visited, queue, tail, idx + DX);

            if (y == 0) faceMask |= BIT_DOWN;
            else tail = enqueueLongMask(visited, queue, tail, idx - DY);

            if (y == 15) faceMask |= BIT_UP;
            else tail = enqueueLongMask(visited, queue, tail, idx + DY);

            if (z == 0) faceMask |= BIT_NORTH;
            else tail = enqueueLongMask(visited, queue, tail, idx - DZ);

            if (z == 15) faceMask |= BIT_SOUTH;
            else tail = enqueueLongMask(visited, queue, tail, idx + DZ);

            if (faceMask == ALL_FACES_MASK) {
                return ALL_FACES_MASK;
            }
        }

        return faceMask;
    }

    private static int enqueueBitSet(BitSet opaqueSet, int[] queue, int tail, int n) {
        if (!opaqueSet.get(n)) {
            opaqueSet.set(n, true);
            if (tail < queue.length) {
                queue[tail++] = n;
            }
        }
        return tail;
    }

    public static Set<EnumFacing> floodFill(BitSet opaqueSet, int startIndex) {
        if (opaqueSet == null || startIndex < 0 || startIndex >= 4096) {
            return EnumSet.noneOf(EnumFacing.class);
        }
        int[] queue = SCRATCH.get().queue;
        int head = 0;
        int tail = 0;
        int faceMask = 0;

        opaqueSet.set(startIndex, true);
        queue[tail++] = startIndex;

        while (head < tail) {
            int idx = queue[head++];
            int x = idx & 15;
            int z = (idx >>> 4) & 15;
            int y = (idx >>> 8) & 15;

            if (x == 0) faceMask |= BIT_WEST;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx - DX);

            if (x == 15) faceMask |= BIT_EAST;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx + DX);

            if (y == 0) faceMask |= BIT_DOWN;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx - DY);

            if (y == 15) faceMask |= BIT_UP;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx + DY);

            if (z == 0) faceMask |= BIT_NORTH;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx - DZ);

            if (z == 15) faceMask |= BIT_SOUTH;
            else tail = enqueueBitSet(opaqueSet, queue, tail, idx + DZ);

            if (faceMask == ALL_FACES_MASK) {
                // Marque le reste du BitSet comme visité afin que VisGraph.computeVisibility() ne relance
                // pas d'autres floodfills inutiles une fois les 6 faces mutuellement visibles.
                opaqueSet.set(0, 4096);
                return EnumSet.allOf(EnumFacing.class);
            }
        }

        EnumSet<EnumFacing> visibleFaces = EnumSet.noneOf(EnumFacing.class);
        for (int f = 0; f < 6; f++) {
            if ((faceMask & (1 << f)) != 0) {
                visibleFaces.add(WorldLookupCaches.FACINGS[f]);
            }
        }
        return visibleFaces;
    }
}
