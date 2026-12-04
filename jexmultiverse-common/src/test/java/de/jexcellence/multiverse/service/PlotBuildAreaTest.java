package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotBounds;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotBuildAreaTest {

    private static final int CELL = 79;
    private static final PlotBounds CELL_AT_ORIGIN = new PlotBounds("plots", 0, 0, 0, 0, CELL - 1, CELL - 1, 64);

    @Test
    void noSizeOrFullSizeKeepsTheWholeCell() {
        assertSame(CELL_AT_ORIGIN, PlotBuildArea.bounds(CELL_AT_ORIGIN, null));
        assertSame(CELL_AT_ORIGIN, PlotBuildArea.bounds(CELL_AT_ORIGIN, CELL));
        assertSame(CELL_AT_ORIGIN, PlotBuildArea.bounds(CELL_AT_ORIGIN, 200));
    }

    @Test
    void startSizeIsCentredInTheCell() {
        var area = PlotBuildArea.bounds(CELL_AT_ORIGIN, 31);
        assertEquals(31, area.size());
        assertEquals(24, area.minX());
        assertEquals(54, area.maxX());
        assertEquals(area.minX() - CELL_AT_ORIGIN.minX(), CELL_AT_ORIGIN.maxX() - area.maxX());
        assertEquals(CELL_AT_ORIGIN.centerX(), area.centerX());
    }

    @Test
    void edgesOfTheAreaAreInsideAndTheRingAroundIsOutside() {
        assertTrue(PlotBuildArea.contains(CELL_AT_ORIGIN, 31, 24, 24));
        assertTrue(PlotBuildArea.contains(CELL_AT_ORIGIN, 31, 54, 54));
        assertFalse(PlotBuildArea.contains(CELL_AT_ORIGIN, 31, 23, 39));
        assertFalse(PlotBuildArea.contains(CELL_AT_ORIGIN, 31, 39, 55));
    }

    @Test
    void cellsAwayFromTheOriginUseTheirOwnCentre() {
        var cell = new PlotBounds("plots", -2, 3, -170, 255, -92, 333, 64);
        var area = PlotBuildArea.bounds(cell, 43);
        assertEquals(cell.centerX(), area.centerX());
        assertEquals(cell.centerZ(), area.centerZ());
        assertEquals(43, area.size());
    }
}
