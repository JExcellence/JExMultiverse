package de.jexcellence.multiverse.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotWallChunksTest {

    private static final int SIZE = 79;

    @Test
    void everyWallBlockLiesInALoadedChunk() {
        for (int origin : new int[]{0, 85, -85, -340}) {
            var chunks = PlotWallOps.edgeChunks(origin, -origin, SIZE);
            for (int i = 0; i < SIZE; i++) {
                assertTrue(chunks.contains(chunkAt(origin + i, -origin - 1)));
                assertTrue(chunks.contains(chunkAt(origin + i, -origin + SIZE)));
                assertTrue(chunks.contains(chunkAt(origin - 1, -origin + i)));
                assertTrue(chunks.contains(chunkAt(origin + SIZE, -origin + i)));
            }
        }
    }

    @Test
    void theMiddleOfThePlotIsLeftAlone() {
        assertFalse(PlotWallOps.edgeChunks(0, 0, SIZE).contains(chunkAt(SIZE / 2, SIZE / 2)));
    }

    private static PlotWallOps.ChunkCoord chunkAt(int x, int z) {
        return new PlotWallOps.ChunkCoord(Math.floorDiv(x, 16), Math.floorDiv(z, 16));
    }
}
