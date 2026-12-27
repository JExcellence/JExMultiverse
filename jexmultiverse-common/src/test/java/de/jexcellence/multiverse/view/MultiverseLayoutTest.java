package de.jexcellence.multiverse.view;

import de.jexcellence.multiverse.service.PlotFlag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

class MultiverseLayoutTest {

    @Test
    void everyPlotFlagFitsOneRow() {
        assertEquals(PlotFlag.values().length, MultiverseLayout.splitRow(PlotFlag.values().length, 2).length);
    }

    @Test
    void aSplitRowFillsBothEdgesAndLeavesTheGapInTheMiddle() {
        assertArrayEquals(new int[]{18, 19, 20, 21, 23, 24, 25, 26}, MultiverseLayout.splitRow(8, 2));
        assertArrayEquals(new int[]{9, 10, 15, 16, 17}, MultiverseLayout.splitRow(5, 1));
        assertArrayEquals(new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8}, MultiverseLayout.splitRow(9, 0));
    }
}
