package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.generator.plot.PlotGrid;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Works out the grid of a plot world from its ground. Roads show it, because players cannot change them. Only a grid
 * that explains all ground seen around the origin counts, and only when no other one does.
 */
final class PlotGridFinder {

    /** How far from the origin the ground is looked at, along both axes. */
    static final int REACH = 320;

    /** Width of the band of ground along each axis: one chunk. */
    static final int BAND = 16;

    /** Share of road cells that may show plot ground, and of plot cells that may show road ground. */
    private static final double ROAD_TOLERANCE = 0.01;
    private static final double PLOT_TOLERANCE = 0.05;

    /** What a column of blocks looks like. */
    enum Ground { UNSEEN, ROAD, PLOT, OTHER }

    /** The ground of a world by block coordinates. */
    @FunctionalInterface
    interface GroundMap {
        @NotNull Ground at(int x, int z);
    }

    /** Whether the plot at a grid cell is merged with its neighbour to the east or to the south. */
    @FunctionalInterface
    interface Merges {
        boolean joined(int gridX, int gridZ, boolean east);
    }

    private final GroundMap ground;
    private final Merges merges;

    PlotGridFinder(@NotNull GroundMap ground, @NotNull Merges merges) {
        this.ground = ground;
        this.merges = merges;
    }

    /** The grid, or empty when the ground does not show exactly one. {@code guess} is tried as well. */
    @NotNull Optional<PlotGrid> find(@NotNull PlotGrid guess) {
        var candidates = new HashSet<PlotGrid>();
        candidates.add(guess);
        measure(candidates, x -> line(x, true));
        measure(candidates, z -> line(z, false));
        candidates.removeIf(grid -> !explainsGround(grid));
        return candidates.size() == 1 ? Optional.of(candidates.iterator().next()) : Optional.empty();
    }

    /** A line across the band: road only when every column of it is road. */
    private @NotNull Ground line(int position, boolean alongX) {
        var line = Ground.ROAD;
        for (int across = 0; across < BAND; across++) {
            var cell = alongX ? ground.at(position, across) : ground.at(across, position);
            if (cell == Ground.UNSEEN) {
                return Ground.UNSEEN;
            }
            line = cell == Ground.ROAD ? line : Ground.OTHER;
        }
        return line;
    }

    private static void measure(@NotNull Set<PlotGrid> found, @NotNull IntFunction<Ground> line) {
        int start = 0;
        while (start < REACH && line.apply(start) == Ground.OTHER) {
            start++;
        }
        if (start == 0 || start == REACH || line.apply(start) == Ground.UNSEEN) {
            return;
        }
        int plotSize = start;
        roadLength(line, start, 1).ifPresent(width -> found.add(new PlotGrid(plotSize, width)));
        roadLength(line, -1, -1).ifPresent(width -> found.add(new PlotGrid(plotSize, width)));
    }

    private static @NotNull OptionalInt roadLength(@NotNull IntFunction<Ground> line, int start, int step) {
        int length = 0;
        while (length < REACH && line.apply(start + length * step) == Ground.ROAD) {
            length++;
        }
        boolean endSeen = line.apply(start + length * step) == Ground.OTHER;
        return length > 0 && endSeen ? OptionalInt.of(length) : OptionalInt.empty();
    }

    private boolean explainsGround(@NotNull PlotGrid grid) {
        if (!isFullPeriodSeen(grid, true) && !isFullPeriodSeen(grid, false)) {
            return false;
        }
        var count = new Count();
        for (int along = -REACH; along < REACH; along++) {
            boolean onPlot = Math.floorMod(along, grid.interval()) < grid.plotSize();
            if (onPlot && (line(along, true) == Ground.ROAD || line(along, false) == Ground.ROAD)) {
                return false;
            }
            for (int across = 0; across < BAND; across++) {
                count.add(grid, along, across);
                count.add(grid, across, along);
            }
        }
        return count.road > 0 && count.plot > 0 && count.plotOnRoad <= ROAD_TOLERANCE * count.road
                && count.roadOnPlot <= PLOT_TOLERANCE * count.plot;
    }

    /** One whole road with plot ground behind it, on both sides of the plot at the origin. */
    private boolean isFullPeriodSeen(@NotNull PlotGrid grid, boolean alongX) {
        for (int position = -grid.roadWidth() - 1; position <= grid.interval(); position++) {
            if (line(position, alongX) == Ground.UNSEEN) {
                return false;
            }
        }
        return true;
    }

    private final class Count {
        private int road;
        private int plot;
        private int plotOnRoad;
        private int roadOnPlot;

        private void add(@NotNull PlotGrid grid, int x, int z) {
            var seen = ground.at(x, z);
            if (seen == Ground.UNSEEN) {
                return;
            }
            boolean roadX = Math.floorMod(x, grid.interval()) >= grid.plotSize();
            boolean roadZ = Math.floorMod(z, grid.interval()) >= grid.plotSize();
            if (!roadX && !roadZ) {
                plot++;
                roadOnPlot += seen == Ground.ROAD ? 1 : 0;
            } else if ((roadX && roadZ) || !merges.joined(Math.floorDiv(x, grid.interval()),
                    Math.floorDiv(z, grid.interval()), roadX)) {
                road++;
                plotOnRoad += seen == Ground.PLOT ? 1 : 0;
            }
        }
    }
}
