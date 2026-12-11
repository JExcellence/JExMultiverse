package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class RoadStyleTest {

    private static final RoadStyle.Stripe FREE = new RoadStyle.Stripe(Material.YELLOW_TERRACOTTA,
            Material.BLACK_TERRACOTTA);
    private static final RoadStyle.Stripe CLAIMED = new RoadStyle.Stripe(Material.YELLOW_CONCRETE,
            Material.BLACK_CONCRETE);
    private static final RoadStyle ROAD = new RoadStyle(FREE, CLAIMED, Material.SMOOTH_STONE,
            Material.YELLOW_CONCRETE, 3);

    @Test
    void stripesRunDiagonallyTwoBlocksWide() {
        assertEquals(Material.YELLOW_TERRACOTTA, FREE.at(0, 0));
        assertEquals(Material.YELLOW_TERRACOTTA, FREE.at(1, 0));
        assertEquals(Material.BLACK_TERRACOTTA, FREE.at(2, 0));
        assertEquals(Material.BLACK_TERRACOTTA, FREE.at(1, 2));
        assertEquals(Material.YELLOW_TERRACOTTA, FREE.at(-4, 0));
    }

    @Test
    void bothPlotEdgesOfTheRoadGetTheStripe() {
        assertEquals(FREE.at(5, 9), ROAD.straight(0, 7, 9, 5, 9));
        assertEquals(FREE.at(11, 9), ROAD.straight(6, 7, 9, 11, 9));
    }

    @Test
    void aSevenWideRoadHasCurbsAndADashedCentreLine() {
        assertEquals(Material.SMOOTH_STONE, ROAD.straight(1, 7, 0, 0, 0));
        assertEquals(Material.SMOOTH_STONE, ROAD.straight(5, 7, 0, 0, 0));
        assertEquals(Material.YELLOW_CONCRETE, ROAD.straight(3, 7, 2, 0, 0));
        assertNull(ROAD.straight(3, 7, 3, 0, 0));
        assertNull(ROAD.straight(2, 7, 0, 0, 0));
    }

    @Test
    void aFiveWideRoadSkipsTheCurbButKeepsTheCentreLine() {
        assertNull(ROAD.straight(1, 5, 0, 0, 0));
        assertEquals(Material.YELLOW_CONCRETE, ROAD.straight(2, 5, 0, 0, 0));
    }

    @Test
    void aClaimedPlotUsesTheClaimedStripe() {
        assertEquals(CLAIMED, ROAD.edgeFor(true));
        assertEquals(FREE, ROAD.edgeFor(false));
        assertEquals(FREE, new RoadStyle(FREE, null, null, null, 3).edgeFor(true));
    }

    @Test
    void thePlainRoadStylesNothing() {
        assertNull(RoadStyle.NONE.straight(0, 5, 0, 0, 0));
        assertNull(RoadStyle.NONE.straight(2, 5, 0, 0, 0));
    }
}
