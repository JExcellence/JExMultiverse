package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CrossingHubTest {

    private static final CrossingHub EVERY_OTHER = new CrossingHub(2, Material.VAULT, Material.BLACK_TERRACOTTA,
            Material.SOUL_LANTERN, Material.POLISHED_ANDESITE);

    @Test
    void everyOtherCrossingCarriesAHubInACheckerboard() {
        assertTrue(EVERY_OTHER.at(0, 0));
        assertFalse(EVERY_OTHER.at(1, 0));
        assertFalse(EVERY_OTHER.at(0, -1));
        assertTrue(EVERY_OTHER.at(1, 1));
        assertTrue(EVERY_OTHER.at(-1, 1));
    }

    @Test
    void withoutAStationThereAreNoHubs() {
        assertFalse(CrossingHub.NONE.at(0, 0));
        assertFalse(new CrossingHub(2, null, Material.BLACK_TERRACOTTA, null, null).at(0, 0));
    }
}
