package de.jexcellence.multiverse.config;

import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotWorldConfigTest {

    @TempDir
    Path folder;

    @Test
    void factoryYardSettingsAreRead() throws IOException {
        write("""
                plot-world:
                  plot-size: 79
                  road-width: 5
                  plot-height: 64
                  wall-height: 1
                  road-material: POLISHED_BLACKSTONE_BRICKS
                  wall-material-unclaimed: POLISHED_BLACKSTONE_WALL
                  wall-material-claimed: IRON_BARS
                  layers:
                    - { material: STONE, min-y: 1, max-y: 63 }
                    - { material: SMOOTH_STONE, min-y: 64, max-y: 64 }
                  decor:
                    floor-grid-material: POLISHED_DEEPSLATE
                    corner-post-material: POLISHED_BLACKSTONE_WALL
                """);
        List<String> warnings = new ArrayList<>();

        var config = PlotWorldConfig.load(folder.toFile(), warnings::add);

        assertEquals(79, config.plotSize());
        assertEquals(5, config.roadWidth());
        assertEquals(64, config.plotHeight());
        assertEquals(Material.POLISHED_BLACKSTONE_BRICKS, config.roadMaterial());
        assertEquals(Material.POLISHED_BLACKSTONE_WALL, config.wallMaterialUnclaimed());
        assertEquals(Material.IRON_BARS, config.wallMaterialClaimed());
        assertEquals(2, config.layers().size());
        assertEquals(Material.POLISHED_DEEPSLATE, config.decor().floorGrid());
        assertTrue(config.decor().hasCornerPosts());
        assertTrue(warnings.isEmpty(), warnings.toString());
    }

    @Test
    void misspelledRoadMaterialIsReportedAndFallsBack() throws IOException {
        write("""
                plot-world:
                  road-material: POLISHED_BLACKSTON_BRICKS
                """);
        List<String> warnings = new ArrayList<>();

        var config = PlotWorldConfig.load(folder.toFile(), warnings::add);

        assertEquals(Material.STONE_BRICKS, config.roadMaterial());
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("road-material"));
    }

    @Test
    void legacyWallMaterialIsTheUnclaimedDefault() throws IOException {
        write("""
                plot-world:
                  wall-material: COBBLESTONE_WALL
                """);

        var config = PlotWorldConfig.load(folder.toFile(), line -> { });

        assertEquals(Material.COBBLESTONE_WALL, config.wallMaterial());
        assertEquals(Material.COBBLESTONE_WALL, config.wallMaterialUnclaimed());
        assertEquals(0, config.schematicOffsetX());
        assertEquals(1, config.schematicOffsetY());
    }

    private void write(String yaml) throws IOException {
        Files.writeString(folder.resolve("config.yml"), yaml, StandardCharsets.UTF_8);
    }
}
