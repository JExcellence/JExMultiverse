package de.jexcellence.multiverse.config;

import de.jexcellence.multiverse.generator.plot.PlotChunkGenerator;
import de.jexcellence.multiverse.generator.plot.PlotDecor;
import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.generator.plot.PlotLayer;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Plot-world generation parameters loaded from {@code config.yml}.
 *
 * <p>Falls back to sensible defaults for any missing key so a corrupted or
 * partially-edited file still produces a valid generator. A material name that
 * does not exist is reported and replaced by its default.
 *
 * @param dimensions      plot size, road width, plot surface height and wall height
 * @param roadMaterial    top-layer material of roads
 * @param walls           wall materials of unclaimed and claimed plots
 * @param layers          terrain layers within plots
 * @param schematicOffset paste offset of plot schematics
 * @param decor           floor grid, road lights and corner posts ({@code decor} section)
 * @param worldGrids      grids the owner set for single worlds by name ({@code worlds} section)
 *
 * @author JExcellence
 * @since 3.0.0
 */
public record PlotWorldConfig(
        @NotNull PlotChunkGenerator.Dimensions dimensions,
        @NotNull Material roadMaterial,
        @NotNull Walls walls,
        @NotNull List<PlotLayer> layers,
        @NotNull SchematicOffset schematicOffset,
        @NotNull PlotDecor decor,
        @NotNull Map<String, PlotGrid> worldGrids
) {

    /**
     * Wall materials.
     *
     * @param legacy    the pre-3.2 single wall material, fallback for {@code unclaimed}
     * @param unclaimed wall of unclaimed plots, written by the chunk generator
     * @param claimed   wall of claimed plots whose owner has not picked a border via {@code /plot border}
     */
    public record Walls(@NotNull Material legacy, @NotNull Material unclaimed, @NotNull Material claimed) {
    }

    /**
     * Offset of schematic pastes.
     *
     * @param x relative to the plot's NW corner
     * @param y relative to the plot surface height
     * @param z relative to the plot's NW corner
     */
    public record SchematicOffset(int x, int y, int z) {
    }

    private static final PlotWorldConfig DEFAULT = new PlotWorldConfig(
            new PlotChunkGenerator.Dimensions(16, 5, 64, 1),
            Material.STONE_BRICKS,
            new Walls(Material.STONE_BRICK_WALL, Material.STONE_BRICK_WALL, Material.MOSSY_STONE_BRICK_WALL),
            List.of(new PlotLayer(Material.DIRT, 1, 62), new PlotLayer(Material.GRASS_BLOCK, 63, 63)),
            new SchematicOffset(0, 1, 0),
            PlotDecor.NONE,
            Map.of());

    /**
     * Loads from {@code <dataFolder>/config.yml}. If the file is missing or the {@code plot-world} section is
     * absent, returns the built-in default.
     *
     * @param dataFolder the plugin data folder
     * @param warnings   receives one line per setting that could not be read
     * @return the plot world config
     */
    public static @NotNull PlotWorldConfig load(@NotNull File dataFolder, @NotNull Consumer<String> warnings) {
        var file = new File(dataFolder, "config.yml");
        if (!file.exists()) {
            return DEFAULT;
        }
        var section = YamlConfiguration.loadConfiguration(file).getConfigurationSection("plot-world");
        if (section == null) {
            return DEFAULT;
        }
        var reader = new MaterialReader(warnings);
        var dimensions = new PlotChunkGenerator.Dimensions(
                section.getInt("plot-size", DEFAULT.plotSize()),
                section.getInt("road-width", DEFAULT.roadWidth()),
                section.getInt("plot-height", DEFAULT.plotHeight()),
                section.getInt("wall-height", DEFAULT.wallHeight()));
        var legacyWall = reader.read(section, "wall-material", DEFAULT.walls.legacy());
        var walls = new Walls(legacyWall,
                reader.read(section, "wall-material-unclaimed", legacyWall),
                reader.read(section, "wall-material-claimed", DEFAULT.walls.claimed()));
        var offset = new SchematicOffset(
                section.getInt("schematic-offset-x", DEFAULT.schematicOffset.x()),
                section.getInt("schematic-offset-y", DEFAULT.schematicOffset.y()),
                section.getInt("schematic-offset-z", DEFAULT.schematicOffset.z()));
        return new PlotWorldConfig(dimensions, reader.read(section, "road-material", DEFAULT.roadMaterial),
                walls, layers(section, reader), offset,
                PlotDecor.load(section.getConfigurationSection("decor"), warnings),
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

    /** All materials the surface of a road can have. */
    public @NotNull Set<Material> roadSurfaces() {
        var road = decor.road();
        var surfaces = new HashSet<Material>(Arrays.asList(roadMaterial, decor.roadLight(), road.curb(),
                road.centreLine(), road.hub().pad()));
        for (var stripe : Arrays.asList(road.edge(), road.claimedEdge())) {
            if (stripe != null) {
                surfaces.add(stripe.first());
                surfaces.add(stripe.second());
            }
        }
        surfaces.remove(null);
        return surfaces;
    }

    /**
     * Edge length of each plot.
     *
     * @return edge length of each plot
     */
    public int plotSize() {
        return dimensions.plotSize();
    }

    /**
     * Width of the road between plots.
     *
     * @return width of the road between plots
     */
    public int roadWidth() {
        return dimensions.roadWidth();
    }

    /**
     * Y-coordinate of the plot surface.
     *
     * @return y-coordinate of the plot surface
     */
    public int plotHeight() {
        return dimensions.plotHeight();
    }

    /**
     * Wall height in blocks above the plot surface, 0 disables walls.
     *
     * @return wall height in blocks above the plot surface, 0 disables walls
     */
    public int wallHeight() {
        return dimensions.wallHeight();
    }

    /**
     * The pre-3.2 single wall material.
     *
     * @return the pre-3.2 single wall material
     */
    public @NotNull Material wallMaterial() {
        return walls.legacy();
    }

    /**
     * Wall material of unclaimed plots.
     *
     * @return wall material of unclaimed plots
     */
    public @NotNull Material wallMaterialUnclaimed() {
        return walls.unclaimed();
    }

    /**
     * Wall material of claimed plots without a custom border.
     *
     * @return wall material of claimed plots without a custom border
     */
    public @NotNull Material wallMaterialClaimed() {
        return walls.claimed();
    }

    /**
     * X offset of schematic pastes.
     *
     * @return X offset of schematic pastes
     */
    public int schematicOffsetX() {
        return schematicOffset.x();
    }

    /**
     * Y offset of schematic pastes.
     *
     * @return Y offset of schematic pastes
     */
    public int schematicOffsetY() {
        return schematicOffset.y();
    }

    /**
     * Z offset of schematic pastes.
     *
     * @return Z offset of schematic pastes
     */
    public int schematicOffsetZ() {
        return schematicOffset.z();
    }

    private static @NotNull List<PlotLayer> layers(@NotNull ConfigurationSection section,
                                                   @NotNull MaterialReader reader) {
        var raw = section.getList("layers");
        List<PlotLayer> layers = new ArrayList<>();
        if (raw != null) {
            for (var entry : raw) {
                if (entry instanceof Map<?, ?> map) {
                    int minY = asInt(map.get("min-y"), 0);
                    layers.add(new PlotLayer(reader.parse(asString(map.get("material")), "layers", Material.DIRT),
                            minY, asInt(map.get("max-y"), minY)));
                }
            }
        }
        return layers.isEmpty() ? DEFAULT.layers : List.copyOf(layers);
    }

    private static @Nullable String asString(@Nullable Object value) {
        return value == null ? null : value.toString();
    }

    private static int asInt(@Nullable Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * Reads material names and reports the ones that do not exist.
     *
     * @param warnings receives the report lines
     */
    private record MaterialReader(@NotNull Consumer<String> warnings) {

        @NotNull Material read(@NotNull ConfigurationSection section, @NotNull String key,
                               @NotNull Material fallback) {
            return parse(section.getString(key), key, fallback);
        }

        @NotNull Material parse(@Nullable String raw, @NotNull String key, @NotNull Material fallback) {
            if (raw == null || raw.isBlank()) {
                return fallback;
            }
            var material = Material.matchMaterial(raw.trim());
            if (material == null || !material.isBlock()) {
                warnings.accept("plot-world." + key + ": '" + raw + "' is no block, using " + fallback);
                return fallback;
            }
            return material;
        }
    }
}
