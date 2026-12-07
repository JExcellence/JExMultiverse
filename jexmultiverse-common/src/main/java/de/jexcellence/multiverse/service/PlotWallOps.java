package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.config.PlotWorldConfig;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.generator.plot.WallShapes;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

import java.util.Set;

/**
 * Block-update geometry for the 4 outer-edge walls of a single plot.
 *
 * <p>Used at claim / unclaim / {@code /plot border} time to swap the
 * perimeter wall material. Edge cells that face a merged-group neighbour are
 * skipped - those walls are intentionally absent so the merged group reads
 * as one continuous space.
 *
 * @author JExcellence
 * @since 3.2.0
 */
public final class PlotWallOps {

    private PlotWallOps() {}

    /**
     * Resolves whether an adjacent grid cell belongs to the same merged group:
     * {@code ids} holds the merged-group plot ids and {@code lookup} maps a
     * {@code {gridX, gridZ}} pair to the {@link Plot} occupying that cell.
     */
    public record MergeNeighbours(@NotNull Set<Long> ids,
                                  @NotNull java.util.function.Function<int[], Plot> lookup) {}

    /**
     * Repaints the entire perimeter wall of {@code plot} with {@code material}.
     * The four edges of the plot are walked at {@code y = plotHeight + 1 ..
     * plotHeight + wallHeight}, on the road column right outside each edge and only along the edge, so the road
     * corners stay free for corner posts. Edge cells whose adjacent grid cell belongs to {@code merge} are skipped.
     */
    public static void applyWalls(@NotNull World world,
                                   @NotNull Plot plot,
                                   int plotSize, int roadWidth,
                                   @NotNull PlotWorldConfig config,
                                   @NotNull Material material,
                                   @NotNull MergeNeighbours merge) {
        int wallHeight = config.wallHeight();
        if (wallHeight <= 0) return;
        int plotHeight = config.plotHeight();
        int interval = plotSize + roadWidth;
        int x0 = plot.getGridX() * interval;
        int z0 = plot.getGridZ() * interval;

        var style = new WallStyle(plotHeight, wallHeight, material, config.decor().hasCornerPosts());
        if (!neighbourMerged(merge, plot.getGridX(), plot.getGridZ() - 1)) {
            stripeX(world, x0, x0 + plotSize - 1, z0 - 1, style);
        }
        if (!neighbourMerged(merge, plot.getGridX(), plot.getGridZ() + 1)) {
            stripeX(world, x0, x0 + plotSize - 1, z0 + plotSize, style);
        }
        if (!neighbourMerged(merge, plot.getGridX() - 1, plot.getGridZ())) {
            stripeZ(world, x0 - 1, z0, z0 + plotSize - 1, style);
        }
        if (!neighbourMerged(merge, plot.getGridX() + 1, plot.getGridZ())) {
            stripeZ(world, x0 + plotSize, z0, z0 + plotSize - 1, style);
        }
    }

    /**
     * How a wall line is drawn: its height, material and whether its ends join the corner posts.
     */
    private record WallStyle(int plotHeight, int wallHeight, @NotNull Material material, boolean postsAtEnds) {

        @NotNull BlockData at(int index, int last, boolean alongX) {
            return WallShapes.lineAt(material, alongX, index, last, postsAtEnds);
        }
    }

    private static boolean neighbourMerged(@NotNull MergeNeighbours merge, int gridX, int gridZ) {
        var neighbour = merge.lookup().apply(new int[]{gridX, gridZ});
        return neighbour != null && merge.ids().contains(neighbour.getId());
    }

    private static void stripeX(@NotNull World world, int minX, int maxX, int z, @NotNull WallStyle style) {
        for (int x = minX; x <= maxX; x++) {
            var shape = style.at(x - minX, maxX - minX, true);
            for (int dy = 1; dy <= style.wallHeight(); dy++) {
                world.getBlockAt(x, style.plotHeight() + dy, z).setBlockData(shape, false);
            }
        }
    }

    private static void stripeZ(@NotNull World world, int x, int minZ, int maxZ, @NotNull WallStyle style) {
        for (int z = minZ; z <= maxZ; z++) {
            var shape = style.at(z - minZ, maxZ - minZ, false);
            for (int dy = 1; dy <= style.wallHeight(); dy++) {
                world.getBlockAt(x, style.plotHeight() + dy, z).setBlockData(shape, false);
            }
        }
    }
}
