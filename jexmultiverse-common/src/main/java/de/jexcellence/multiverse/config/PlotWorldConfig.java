package de.jexcellence.multiverse.config;

import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.generator.plot.PlotLayer;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Plot-world generation parameters loaded from {@code config.yml}.
 *
 * <p>Falls back to sensible defaults for any missing key so a corrupted or
 * partially-edited file still produces a valid generator.
 *
 * @param plotSize             edge length of each plot
 * @param roadWidth            width of road between plots
 * @param plotHeight           y-coordinate of the plot surface
 * @param wallHeight           wall height in blocks above the plot surface (0 disables)
 * @param roadMaterial         top-layer material of roads
 * @param wallMaterial         legacy default wall material (used as fallback for the
 *                             two specific variants below when the YAML uses the
 *                             pre-3.2 single-material schema)
 * @param wallMaterialUnclaimed wall material for unclaimed plots (chunk-gen default)
 * @param wallMaterialClaimed  wall material for claimed plots whose owner hasn't
 *                             picked a custom border via {@code /plot border}
 * @param layers               terrain layers within plots
 * @param schematicOffsetX     X offset for schematic pastes, relative to plot NW corner
 * @param schematicOffsetY     Y offset for schematic pastes, relative to plotHeight
 * @param schematicOffsetZ     Z offset for schematic pastes, relative to plot NW corner
 * @param worldGrids           grids the owner set for single worlds by name ({@code worlds} section)
 *
 * @author JExcellence
 * @since 3.0.0
 */
public record PlotWorldConfig(
        int plotSize,
        int roadWidth,
        int plotHeight,
        int wallHeight,
        @NotNull Material roadMaterial,
        @NotNull Material wallMaterial,
        @NotNull Material wallMaterialUnclaimed,
        @NotNull Material wallMaterialClaimed,
        @NotNull List<PlotLayer> layers,
        int schematicOffsetX,
        int schematicOffsetY,
        int schematicOffsetZ,
        @NotNull Map<String, PlotGrid> worldGrids
) {

    private static final PlotWorldConfig DEFAULT = new PlotWorldConfig(
            16, 5, 64, 1,
            Material.STONE_BRICKS,
            Material.STONE_BRICK_WALL,
            Material.STONE_BRICK_WALL,
            Material.MOSSY_STONE_BRICK_WALL,
            List.of(
                    new PlotLayer(Material.DIRT, 1, 62),
                    new PlotLayer(Material.GRASS_BLOCK, 63, 63)
            ),
            0, 1, 0,
            Map.of()
    );

    /**
     * Loads from {@code <dataFolder>/config.yml}. If the file is missing or
     * the {@code plot-world} section is absent, returns the built-in default.
     *
     * @param dataFolder the plugin data folder
     * @param warnings   receives one line per entry of {@code worlds} that could not be read
     */
    public static @NotNull PlotWorldConfig load(@NotNull File dataFolder, @NotNull Consumer<String> warnings) {
        var file = new File(dataFolder, "config.yml");
        if (!file.exists()) return DEFAULT;

        var yaml = YamlConfiguration.loadConfiguration(file);
        var section = yaml.getConfigurationSection("plot-world");
        if (section == null) return DEFAULT;

        var plotSize  = section.getInt("plot-size", DEFAULT.plotSize);
        var roadWidth = section.getInt("road-width", DEFAULT.roadWidth);
        var plotHeight = section.getInt("plot-height", DEFAULT.plotHeight);
        var wallHeight = section.getInt("wall-height", DEFAULT.wallHeight);
        var roadMat   = parseMaterial(section.getString("road-material"), DEFAULT.roadMaterial);
        // Backwards-compat: pre-3.2 configs only had `wall-material`; treat that as
        // the unclaimed default. The explicit *-unclaimed / *-claimed keys override.
        var legacyWall  = parseMaterial(section.getString("wall-material"), DEFAULT.wallMaterial);
        var unclaimedWall = parseMaterial(section.getString("wall-material-unclaimed"), legacyWall);
        var claimedWall = parseMaterial(section.getString("wall-material-claimed"), DEFAULT.wallMaterialClaimed);
        var offX      = section.getInt("schematic-offset-x", DEFAULT.schematicOffsetX);
        var offY      = section.getInt("schematic-offset-y", DEFAULT.schematicOffsetY);
        var offZ      = section.getInt("schematic-offset-z", DEFAULT.schematicOffsetZ);

        var rawLayers = section.getList("layers");
        List<PlotLayer> layers = new ArrayList<>();
        if (rawLayers != null) {
            for (var raw : rawLayers) {
                if (!(raw instanceof Map<?, ?> map)) continue;
                var mat   = parseMaterial(asString(map.get("material")), Material.DIRT);
                var minY  = asInt(map.get("min-y"), 0);
                var maxY  = asInt(map.get("max-y"), minY);
                layers.add(new PlotLayer(mat, minY, maxY));
            }
        }
        if (layers.isEmpty()) layers = DEFAULT.layers;

        return new PlotWorldConfig(plotSize, roadWidth, plotHeight, wallHeight,
                roadMat, legacyWall, unclaimedWall, claimedWall, layers,
                offX, offY, offZ,
                worldGrids(section.getConfigurationSection("worlds"), warnings));
    }

    private static @NotNull Map<String, PlotGrid> worldGrids(@Nullable ConfigurationSection worlds,
                                                             @NotNull Consumer<String> warnings) {
        if (worlds == null) {
            return Map.of();
        }
        var grids = new HashMap<String, PlotGrid>();
        for (var name : worlds.getKeys(false)) {
            var grid = new PlotGrid(worlds.getInt(name + ".plot-size"), worlds.getInt(name + ".road-width"));
            if (grid.plotSize() < 1 || grid.roadWidth() < 1) {
                warnings.accept("plot-world.worlds." + name + " needs plot-size and road-width, both at least 1");
            } else {
                grids.put(name, grid);
            }
        }
        return Map.copyOf(grids);
    }

    /** The materials the surface of a road can have. */
    public @NotNull Set<Material> roadSurfaces() {
        return Set.of(roadMaterial);
    }

    private static Material parseMaterial(String raw, Material fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        var mat = Material.matchMaterial(raw);
        return mat != null ? mat : fallback;
    }

    private static String asString(Object o) {
        return o == null ? null : o.toString();
    }

    private static int asInt(Object o, int fallback) {
        if (o instanceof Number n) return n.intValue();
        if (o instanceof String s) try { return Integer.parseInt(s.trim()); } catch (NumberFormatException ignored) { /* use fallback */ }
        return fallback;
    }
}
