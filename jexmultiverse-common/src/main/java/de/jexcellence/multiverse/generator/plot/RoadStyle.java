package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.function.Consumer;

/**
 * The surface of the roads between plots: a hazard-striped row along every plot edge that changes its blocks when
 * the plot is claimed, a curb next to it on roads at least seven blocks wide, and a dashed centre line. Every part is
 * off when its material is missing, so a world without the road section keeps its plain road.
 *
 * @param edge        the edge row of a free plot, or null for the plain road
 * @param claimedEdge the edge row of a claimed plot, or null to keep the free stripe
 * @param curb        the row next to the edge row, or null
 * @param centreLine  the dashes of the centre line, or null
 * @param dashLength  blocks of one dash; the gap after it is as long
 * @param hub         the hubs on the road crossings
 *
 * @author JExcellence
 * @since 3.9.0
 */
public record RoadStyle(@Nullable Stripe edge, @Nullable Stripe claimedEdge, @Nullable Material curb,
                        @Nullable Material centreLine, int dashLength, @NotNull CrossingHub hub) {

    /** The plain road. */
    public static final RoadStyle NONE = new RoadStyle(null, null, null, null, 0);

    /**
     * Creates a road style without crossing hubs.
     *
     * @param edge        the edge row of a free plot, or null for the plain road
     * @param claimedEdge the edge row of a claimed plot, or null to keep the free stripe
     * @param curb        the row next to the edge row, or null
     * @param centreLine  the dashes of the centre line, or null
     * @param dashLength  blocks of one dash; the gap after it is as long
     */
    public RoadStyle(@Nullable Stripe edge, @Nullable Stripe claimedEdge, @Nullable Material curb,
                     @Nullable Material centreLine, int dashLength) {
        this(edge, claimedEdge, curb, centreLine, dashLength, CrossingHub.NONE);
    }

    private static final int CURB_MIN_WIDTH = 7;
    private static final int STRIPE_PERIOD = 4;
    private static final int STRIPE_WIDTH = 2;
    private static final int DEFAULT_DASH = 3;

    /**
     * Two blocks laid in diagonal stripes, two blocks wide each.
     *
     * @param first  the first block, for example yellow
     * @param second the second block, for example black
     */
    public record Stripe(@NotNull Material first, @NotNull Material second) {

        /**
         * The block of the stripe at a world position.
         *
         * @param worldX the block x
         * @param worldZ the block z
         * @return the first or the second block
         */
        public @NotNull Material at(int worldX, int worldZ) {
            return Math.floorMod(worldX + worldZ, STRIPE_PERIOD) < STRIPE_WIDTH ? first : second;
        }
    }

    /**
     * The styled surface of a road cell on a straight road, between two plot edges.
     *
     * @param across    the cell's place across the road, 0 at one plot edge and {@code roadWidth - 1} at the other
     * @param roadWidth the road width
     * @param along     the world coordinate along the road, for the dashes
     * @param worldX    the block x, for the stripes
     * @param worldZ    the block z, for the stripes
     * @return the block, or null for the plain road material
     */
    public @Nullable Material straight(int across, int roadWidth, int along, int worldX, int worldZ) {
        if (across == 0 || across == roadWidth - 1) {
            return edge == null ? null : edge.at(worldX, worldZ);
        }
        if (curb != null && roadWidth >= CURB_MIN_WIDTH && (across == 1 || across == roadWidth - 2)) {
            return curb;
        }
        boolean dash = dashLength > 0 && Math.floorMod(along, dashLength * 2) < dashLength;
        return centreLine != null && dash && across == roadWidth / 2 ? centreLine : null;
    }

    /**
     * The stripe of a plot's edge row.
     *
     * @param claimed whether the plot is claimed
     * @return the stripe, or null without an edge row
     */
    public @Nullable Stripe edgeFor(boolean claimed) {
        return claimed && claimedEdge != null ? claimedEdge : edge;
    }

    /**
     * Reads the road keys of the {@code decor} section.
     *
     * @param section  the decor section
     * @param warnings receives one line per material name that is no block; that part stays off
     * @return the road style
     */
    public static @NotNull RoadStyle load(@NotNull ConfigurationSection section, @NotNull Consumer<String> warnings) {
        return new RoadStyle(
                stripe(section, "edge-stripe", warnings),
                stripe(section, "edge-stripe-claimed", warnings),
                PlotDecor.material(section, "road-curb-material", warnings),
                PlotDecor.material(section, "road-centre-line-material", warnings),
                Math.max(1, section.getInt("road-centre-line-dash", DEFAULT_DASH)),
                CrossingHub.load(section, warnings));
    }

    private static @Nullable Stripe stripe(@NotNull ConfigurationSection section, @NotNull String key,
                                           @NotNull Consumer<String> warnings) {
        var first = PlotDecor.material(section, key + "-first", warnings);
        var second = PlotDecor.material(section, key + "-second", warnings);
        return first == null || second == null ? null : new Stripe(first, second);
    }
}
