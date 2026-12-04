package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotBounds;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * The buildable square of a plot that is smaller than its grid cell. Plugins grow it step by step (AuraGens: 31 up
 * to 79 blocks); the area stays centred in the cell so the plot's walls and roads never move. No size, or a size at
 * least as large as the cell, means the whole cell.
 */
final class PlotBuildArea {

    private PlotBuildArea() {
    }

    /**
     * The bounds of the buildable area inside a cell.
     *
     * @param cell      the bounds of the whole cell
     * @param buildSize the side length of the area, or null for the whole cell
     * @return the area bounds
     */
    static @NotNull PlotBounds bounds(@NotNull PlotBounds cell, @Nullable Integer buildSize) {
        if (buildSize == null || buildSize >= cell.size()) {
            return cell;
        }
        int minX = cell.centerX() - buildSize / 2;
        int minZ = cell.centerZ() - buildSize / 2;
        return new PlotBounds(cell.world(), cell.gridX(), cell.gridZ(), minX, minZ,
                minX + buildSize - 1, minZ + buildSize - 1, cell.surfaceY());
    }

    /**
     * Whether a block column lies inside the buildable area.
     *
     * @param cell      the bounds of the whole cell
     * @param buildSize the side length of the area, or null for the whole cell
     * @param blockX    the block x
     * @param blockZ    the block z
     * @return whether building there is inside the area
     */
    static boolean contains(@NotNull PlotBounds cell, @Nullable Integer buildSize, int blockX, int blockZ) {
        var area = bounds(cell, buildSize);
        return blockX >= area.minX() && blockX <= area.maxX() && blockZ >= area.minZ() && blockZ <= area.maxZ();
    }
}
