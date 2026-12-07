package de.jexcellence.multiverse.generator.plot;

import org.bukkit.Material;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.MultipleFacing;
import org.bukkit.block.data.type.Wall;
import org.jetbrains.annotations.NotNull;

import java.util.EnumSet;
import java.util.Set;

/**
 * Connected shapes for plot walls. Blocks written by the generator or without physics keep their default shape, so
 * a wall line would show as loose posts; these shapes join walls, fences, panes and bars into one line.
 *
 * @author JExcellence
 * @since 3.8.0
 */
public final class WallShapes {

    private WallShapes() {
    }

    /**
     * One block of a straight wall line.
     *
     * @param material  the wall material
     * @param alongX    whether the line runs along the X axis, otherwise along Z
     * @param joinStart whether the block joins its neighbour at the west or north end
     * @param joinEnd   whether the block joins its neighbour at the east or south end
     * @return the shaped block
     */
    public static @NotNull BlockData segment(@NotNull Material material, boolean alongX,
                                             boolean joinStart, boolean joinEnd) {
        Set<BlockFace> faces = EnumSet.noneOf(BlockFace.class);
        if (joinStart) {
            faces.add(alongX ? BlockFace.WEST : BlockFace.NORTH);
        }
        if (joinEnd) {
            faces.add(alongX ? BlockFace.EAST : BlockFace.SOUTH);
        }
        return joined(material, faces);
    }

    /**
     * The block at a position of a wall line along one plot edge. Inner blocks join both neighbours; the two end
     * blocks join outwards only when a corner post stands there.
     *
     * @param material    the wall material
     * @param alongX      whether the line runs along the X axis, otherwise along Z
     * @param index       the position in the line, 0 based
     * @param last        the last position of the line
     * @param postsAtEnds whether corner posts stand past both ends
     * @return the shaped block
     */
    public static @NotNull BlockData lineAt(@NotNull Material material, boolean alongX, int index, int last,
                                            boolean postsAtEnds) {
        return segment(material, alongX, index > 0 || postsAtEnds, index < last || postsAtEnds);
    }

    /**
     * A block joined towards the given sides. Walls show their centre post unless they form a straight line;
     * materials that cannot connect are returned unshaped.
     *
     * @param material the material
     * @param faces    the horizontal sides to join
     * @return the shaped block
     */
    public static @NotNull BlockData joined(@NotNull Material material, @NotNull Set<BlockFace> faces) {
        var data = material.createBlockData();
        if (data instanceof Wall wall) {
            faces.forEach(face -> wall.setHeight(face, Wall.Height.LOW));
            wall.setUp(!isStraight(faces));
        } else if (data instanceof MultipleFacing facing) {
            faces.stream().filter(facing.getAllowedFaces()::contains).forEach(face -> facing.setFace(face, true));
        }
        return data;
    }

    private static boolean isStraight(@NotNull Set<BlockFace> faces) {
        return faces.size() == 2 && faces.contains(faces.iterator().next().getOppositeFace());
    }
}
