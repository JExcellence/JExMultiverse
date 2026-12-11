package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * A hub in the middle of a road crossing: a paved 3x3 island with a station block on its centre, a pillar above it
 * and a light on top. Hubs stand on every {@code spacing}-th crossing in a checkerboard, so with spacing 2 every
 * other crossing has one. The station block is what a plugin hooks into, for example a sell station; this generator
 * only places it. Off when the station material is missing.
 *
 * @param spacing the checkerboard step, 1 puts a hub on every crossing
 * @param station the block players use, or null to turn hubs off
 * @param pillar  the pillar above the station, or null for none
 * @param light   the light on top of the pillar, or null for none
 * @param pad     the paving of the island, or null to keep the road
 *
 * @author JExcellence
 * @since 3.9.0
 */
public record CrossingHub(int spacing, @Nullable Material station, @Nullable Material pillar,
                          @Nullable Material light, @Nullable Material pad) {

    /** No hubs. */
    public static final CrossingHub NONE = new CrossingHub(0, null, null, null, null);

    /** Blocks of pillar between the station and the light. */
    public static final int PILLAR_HEIGHT = 2;

    private static final int DEFAULT_SPACING = 2;

    /**
     * Whether hubs are on.
     *
     * @return true with a station block
     */
    public boolean enabled() {
        return station != null && spacing > 0;
    }

    /**
     * Whether the crossing after a plot cell carries a hub.
     *
     * @param gridX the grid x of the plot cell west of the crossing
     * @param gridZ the grid z of the plot cell north of the crossing
     * @return true for every {@code spacing}-th crossing in a checkerboard
     */
    public boolean at(int gridX, int gridZ) {
        return enabled() && Math.floorMod(gridX + gridZ, spacing) == 0;
    }

    /**
     * Reads the hub keys of the {@code decor} section.
     *
     * @param section  the decor section
     * @param warnings receives one line per material name that is no block; that part stays off
     * @return the hub
     */
    public static @NotNull CrossingHub load(@NotNull ConfigurationSection section, @NotNull Consumer<String> warnings) {
        return new CrossingHub(
                Math.max(1, section.getInt("hub-spacing", DEFAULT_SPACING)),
                PlotDecor.material(section, "hub-station-material", warnings),
                PlotDecor.material(section, "hub-pillar-material", warnings),
                PlotDecor.material(section, "hub-light-material", warnings),
                PlotDecor.material(section, "hub-pad-material", warnings));
    }
}
