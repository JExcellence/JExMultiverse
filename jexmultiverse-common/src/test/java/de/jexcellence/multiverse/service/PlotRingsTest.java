package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotCoord;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotRingsTest {

    private static final String WORLD = "plots";

    @Test
    void emptyWorldStartsAtTheOrigin() {
        assertEquals(Optional.of(new PlotCoord(WORLD, 0, 0)), PlotRings.nearestFree(WORLD, 5, coord -> false));
    }

    @Test
    void everyCellOfTheFirstRingsIsFoundOnceBeforeTheNextRing() {
        Set<PlotCoord> taken = new HashSet<>();
        for (int expected = 0; expected < 25; expected++) {
            var free = PlotRings.nearestFree(WORLD, 2, taken::contains).orElseThrow();
            assertTrue(taken.add(free), "cell handed out twice: " + free);
            int ring = Math.max(Math.abs(free.gridX()), Math.abs(free.gridZ()));
            assertEquals(ringOf(expected), ring, "cell " + expected + " left its ring: " + free);
        }
        assertEquals(Optional.empty(), PlotRings.nearestFree(WORLD, 2, taken::contains));
    }

    @Test
    void searchStopsAtTheLastRing() {
        assertEquals(Optional.empty(), PlotRings.nearestFree(WORLD, 1, coord -> true));
    }

    private static int ringOf(int index) {
        if (index == 0) {
            return 0;
        }
        return index <= 8 ? 1 : 2;
    }
}
