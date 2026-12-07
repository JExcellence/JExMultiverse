package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotDecorTest {

    private static final int PLOT_SIZE = 79;
    private static final PlotDecor YARD = new PlotDecor(Material.POLISHED_DEEPSLATE, 13, Material.OCHRE_FROGLIGHT, 13,
            Material.POLISHED_BLACKSTONE_WALL, Material.LANTERN);

    @Test
    void gridLinesFrameThePlotEveryThirteenBlocks() {
        for (int line : new int[]{0, 13, 26, 39, 52, 65, 78}) {
            assertTrue(YARD.isGridLine(line, PLOT_SIZE), "no line at " + line);
        }
        for (int open : new int[]{1, 12, 14, 40, 77}) {
            assertFalse(YARD.isGridLine(open, PLOT_SIZE), "line at " + open);
        }
    }

    @Test
    void farEdgeGetsALineWhenTheSizeIsNoMultipleOfTheSpacing() {
        assertTrue(YARD.isGridLine(49, 50));
    }

    @Test
    void roadLightsSitHalfwayBetweenGridLines() {
        for (int light : new int[]{6, 19, 32, 45, 58, 71}) {
            assertTrue(YARD.isRoadLight(light), "no light at " + light);
        }
        assertFalse(YARD.isRoadLight(0));
        assertFalse(YARD.isRoadLight(13));
    }

    @Test
    void noDecorationTurnsEveryPartOff() {
        assertFalse(PlotDecor.NONE.isGridLine(0, PLOT_SIZE));
        assertFalse(PlotDecor.NONE.isRoadLight(6));
        assertFalse(PlotDecor.NONE.hasCornerPosts());
    }

    @Test
    void missingSectionLoadsNoDecoration() {
        assertEquals(PlotDecor.NONE, PlotDecor.load(null, line -> { }));
    }

    @Test
    void misspelledMaterialIsReportedAndThatPartStaysOff() {
        var yaml = new YamlConfiguration();
        yaml.set("floor-grid-material", "POLISHED_DEEPSLATEE");
        yaml.set("road-light-material", "OCHRE_FROGLIGHT");
        List<String> warnings = new ArrayList<>();

        var decor = PlotDecor.load(yaml, warnings::add);

        assertNull(decor.floorGrid());
        assertEquals(Material.OCHRE_FROGLIGHT, decor.roadLight());
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("floor-grid-material"));
    }
}
