package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * Optional decoration of a plot world: a tile grid in the plot floor, lights set into the middle of the roads and a
 * lamp post on every plot corner. Every part is off when its material is missing, so worlds created before the
 * decoration existed generate exactly as before.
 *
 * @param floorGrid         material of the floor grid lines, or null for a plain floor
 * @param floorGridSpacing  blocks between two grid lines
 * @param roadLight         light block set into the middle of the road, or null for no road lights
 * @param roadLightSpacing  blocks between two road lights
 * @param cornerPost        post placed where two walls meet at a plot corner, or null for open corners
 * @param cornerLight       light on top of each corner post, or null for a bare post
 * @param road              the striped edge row, curb and centre line of the roads
 *
 * @author JExcellence
 * @since 3.8.0
 */
public record PlotDecor(
        @Nullable Material floorGrid,
        int floorGridSpacing,
        @Nullable Material roadLight,
        int roadLightSpacing,
        @Nullable Material cornerPost,
        @Nullable Material cornerLight,
        @NotNull RoadStyle road
) {

    /** No decoration: the plain floor, road and wall look. */
    public static final PlotDecor NONE = new PlotDecor(null, 0, null, 0, null, null);

    /**
     * Creates a decoration with the plain road.
     *
     * @param floorGrid        material of the floor grid lines, or null
     * @param floorGridSpacing blocks between two grid lines
     * @param roadLight        light block in the middle of the road, or null
     * @param roadLightSpacing blocks between two road lights
     * @param cornerPost       post on every plot corner, or null
     * @param cornerLight      light on top of each corner post, or null
     */
    public PlotDecor(@Nullable Material floorGrid, int floorGridSpacing, @Nullable Material roadLight,
                     int roadLightSpacing, @Nullable Material cornerPost, @Nullable Material cornerLight) {
        this(floorGrid, floorGridSpacing, roadLight, roadLightSpacing, cornerPost, cornerLight, RoadStyle.NONE);
    }

    private static final int DEFAULT_SPACING = 13;

    /**
     * Reads the {@code decor} section of the plot world config.
     *
     * @param section  the section, or null when the config has none
     * @param warnings receives one line per material name that is no block; that part stays off
     * @return the decoration, {@link #NONE} without a section
     */
    public static @NotNull PlotDecor load(@Nullable ConfigurationSection section,
                                          @NotNull Consumer<String> warnings) {
        if (section == null) {
            return NONE;
        }
        return new PlotDecor(
                material(section, "floor-grid-material", warnings),
                Math.max(0, section.getInt("floor-grid-spacing", DEFAULT_SPACING)),
                material(section, "road-light-material", warnings),
                Math.max(0, section.getInt("road-light-spacing", DEFAULT_SPACING)),
                material(section, "corner-post-material", warnings),
                material(section, "corner-light-material", warnings),
                RoadStyle.load(section, warnings));
    }

    /**
     * Whether a plot-local coordinate lies on a floor grid line. The plot's far edge always gets a line, so the grid
     * frames the plot even when the size is no multiple of the spacing.
     *
     * @param local    the coordinate inside the plot, 0 based
     * @param plotSize the plot edge length
     * @return whether a grid line runs there
     */
    public boolean isGridLine(int local, int plotSize) {
        return floorGrid != null && floorGridSpacing > 0
                && (local % floorGridSpacing == 0 || local == plotSize - 1);
    }

    /**
     * Whether a road light sits at a position along a plot edge: halfway between two floor grid lines.
     *
     * @param local the coordinate along the plot edge, 0 based
     * @return whether a light belongs there
     */
    public boolean isRoadLight(int local) {
        return roadLight != null && roadLightSpacing > 0 && local % roadLightSpacing == roadLightSpacing / 2;
    }

    /**
     * Whether corner posts are placed, which also lets the walls connect into the corners.
     *
     * @return whether a corner post material is set
     */
    public boolean hasCornerPosts() {
        return cornerPost != null;
    }

    static @Nullable Material material(@NotNull ConfigurationSection section, @NotNull String key,
                                               @NotNull Consumer<String> warnings) {
        var raw = section.getString(key);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        var material = Material.matchMaterial(raw.trim());
        if (material == null || !material.isBlock()) {
            warnings.accept("plot-world.decor." + key + ": '" + raw + "' is no block, that part stays off");
            return null;
        }
        return material;
    }
}
