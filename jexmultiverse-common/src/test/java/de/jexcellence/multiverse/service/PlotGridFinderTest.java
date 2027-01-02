package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.service.PlotGridFinder.Ground;
import de.jexcellence.multiverse.service.PlotGridFinder.GroundMap;
import de.jexcellence.multiverse.service.PlotGridFinder.Merges;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

class PlotGridFinderTest {

    private static final PlotGrid BUILT_IN = new PlotGrid(16, 5);
    private static final PlotGrid YARD = new PlotGrid(79, 5);
    private static final Merges NONE = (gridX, gridZ, east) -> false;

    @Test
    void gridOfTheChunksWinsOverOtherNumbersInTheConfig() {
        assertEquals(Optional.of(YARD), new PlotGridFinder(seenTo(160, ground(YARD)), NONE).find(BUILT_IN));
        assertEquals(Optional.of(BUILT_IN), new PlotGridFinder(seenTo(64, ground(BUILT_IN)), NONE).find(YARD));
    }

    @Test
    void mergedPlotsAtTheOriginDoNotHideTheGrid() {
        Merges merges = (gridX, gridZ, east) -> gridX == 0 && gridZ == 0;
        GroundMap merged = (x, z) -> (x >= 16 && x < 21 && z >= 0 && z < 16) || (z >= 16 && z < 21 && x >= 0 && x < 16)
                ? Ground.PLOT : ground(BUILT_IN).at(x, z);

        assertEquals(Optional.of(BUILT_IN), new PlotGridFinder(seenTo(128, merged), merges).find(BUILT_IN));
    }

    @Test
    void worldWithChunksOfTwoGridsIsNotCertain() {
        GroundMap mixed = (x, z) -> (Math.abs(x) < 64 && Math.abs(z) < 64 ? ground(BUILT_IN) : ground(YARD)).at(x, z);

        assertEquals(Optional.empty(), new PlotGridFinder(seenTo(320, mixed), NONE).find(YARD));
        assertEquals(Optional.empty(), new PlotGridFinder(seenTo(320, mixed), NONE).find(BUILT_IN));
    }

    @Test
    void tooFewChunksAreNotCertain() {
        assertEquals(Optional.empty(), new PlotGridFinder(seenTo(16, ground(YARD)), NONE).find(YARD));
    }

    @Test
    void floorOfRoadBlocksOnAPlotIsNotTakenForARoad() {
        GroundMap floored = (x, z) -> x >= 4 && x < 9 && z >= 2 && z < 12 ? Ground.ROAD : ground(YARD).at(x, z);

        assertEquals(Optional.of(YARD), new PlotGridFinder(seenTo(160, floored), NONE).find(BUILT_IN));
    }

    private static GroundMap ground(PlotGrid grid) {
        return (x, z) -> Math.floorMod(x, grid.interval()) >= grid.plotSize()
                || Math.floorMod(z, grid.interval()) >= grid.plotSize() ? Ground.ROAD : Ground.PLOT;
    }

    private static GroundMap seenTo(int reach, GroundMap ground) {
        return (x, z) -> x < -reach || x >= reach || z < -reach || z >= reach ? Ground.UNSEEN : ground.at(x, z);
    }
}
