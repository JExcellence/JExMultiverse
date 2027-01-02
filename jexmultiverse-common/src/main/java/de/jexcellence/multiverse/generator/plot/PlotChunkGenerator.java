package de.jexcellence.multiverse.generator.plot;

import de.jexcellence.multiverse.service.SchematicService;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import org.bukkit.block.data.Directional;
import org.bukkit.generator.BlockPopulator;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Random;

/**
 * Chunk generator for plot worlds. Creates flat terrain divided into plots
 * separated by roads and optional border walls. Walls run along the plot
 * edges only, so road crossings stay open; with {@link PlotDecor} the floor
 * gets a tile grid, the roads get lights and every plot corner a lamp post.
 *
 * @author JExcellence
 * @since 3.0.0
 */
public class PlotChunkGenerator extends ChunkGenerator {

    private final int plotSize;
    private final int roadWidth;
    private final int plotHeight;
    private final int wallHeight;
    private final Material roadMaterial;
    private final Material wallMaterial;
    private final List<PlotLayer> layers;
    private final PlotDecor decor;
    private final int totalInterval;
    private final int floorY;
    private final SchematicService schematics;
    private final String schematicName;
    private volatile @Nullable PlotChunkGenerator replacement;

    /**
     * The grid measurements of a plot world, in blocks.
     *
     * @param plotSize   edge length of one plot
     * @param roadWidth  width of the road between plots
     * @param plotHeight surface height of the plots
     * @param wallHeight height of the border wall
     */
    public record Dimensions(int plotSize, int roadWidth, int plotHeight, int wallHeight) {
    }

    public PlotChunkGenerator(int plotSize, int roadWidth, int plotHeight,
                              @NotNull Material roadMaterial, @NotNull Material wallMaterial,
                              @NotNull List<PlotLayer> layers) {
        this(new Dimensions(plotSize, roadWidth, plotHeight, 1), roadMaterial, wallMaterial, layers, null, null);
    }

    public PlotChunkGenerator(@NotNull Dimensions dimensions,
                              @NotNull Material roadMaterial, @NotNull Material wallMaterial,
                              @NotNull List<PlotLayer> layers,
                              @Nullable SchematicService schematics,
                              @Nullable String schematicName) {
        this(dimensions, roadMaterial, wallMaterial, layers, PlotDecor.NONE, schematics, schematicName);
    }

    /**
     * Creates a generator with decoration.
     *
     * @param dimensions    the grid measurements
     * @param roadMaterial  the road surface
     * @param wallMaterial  the wall of unclaimed plots
     * @param layers        the plot terrain layers
     * @param decor         the floor grid, road lights and corner posts
     * @param schematics    the schematic loader, or null without a plot schematic
     * @param schematicName the schematic pasted into every plot, or null
     */
    public PlotChunkGenerator(@NotNull Dimensions dimensions,
                              @NotNull Material roadMaterial, @NotNull Material wallMaterial,
                              @NotNull List<PlotLayer> layers, @NotNull PlotDecor decor,
                              @Nullable SchematicService schematics,
                              @Nullable String schematicName) {
        this.plotSize = dimensions.plotSize();
        this.roadWidth = dimensions.roadWidth();
        this.plotHeight = dimensions.plotHeight();
        this.wallHeight = dimensions.wallHeight();
        this.roadMaterial = roadMaterial;
        this.wallMaterial = wallMaterial;
        this.layers = layers;
        this.decor = decor;
        this.totalInterval = this.plotSize + this.roadWidth;
        this.floorY = Math.min(plotHeight, layers.stream().mapToInt(PlotLayer::maxY).max().orElse(plotHeight));
        this.schematics = schematics;
        this.schematicName = schematicName;
    }

    /** Lets another generator make all further chunks. The server keeps the generator a world was opened with. */
    public void replaceWith(@NotNull PlotChunkGenerator other) {
        replacement = other;
    }

    private int currentInterval() {
        var replaced = replacement;
        return replaced == null ? totalInterval : replaced.totalInterval;
    }

    @Override
    public void generateSurface(@NotNull WorldInfo worldInfo, @NotNull Random random, int chunkX, int chunkZ, @NotNull ChunkData chunkData) {
        var replaced = replacement;
        if (replaced != null) {
            replaced.generateSurface(worldInfo, random, chunkX, chunkZ, chunkData);
            return;
        }
        int startX = chunkX << 4;
        int startZ = chunkZ << 4;

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                generateColumn(chunkData, x, z, startX + x, startZ + z);
            }
        }
    }

    private void generateColumn(@NotNull ChunkData chunkData, int x, int z, int worldX, int worldZ) {
        int modX = Math.floorMod(worldX, totalInterval);
        int modZ = Math.floorMod(worldZ, totalInterval);

        chunkData.setBlock(x, 0, z, Material.BEDROCK);

        if (modX >= plotSize || modZ >= plotSize) {
            generateRoadColumn(chunkData, new RoadCell(x, z, worldX, worldZ, modX, modZ));
        } else {
            generatePlotColumn(chunkData, x, z, modX, modZ);
        }
    }

    private record RoadCell(int x, int z, int worldX, int worldZ, int modX, int modZ) {
    }

    private void generateRoadColumn(@NotNull ChunkData chunkData, @NotNull RoadCell cell) {
        int x = cell.x();
        int z = cell.z();
        int modX = cell.modX();
        int modZ = cell.modZ();
        for (int y = 1; y < plotHeight; y++) {
            chunkData.setBlock(x, y, z, Material.STONE);
        }
        chunkData.setBlock(x, plotHeight, z, roadSurface(cell));
        placeHub(chunkData, cell);
        if (wallHeight <= 0) {
            return;
        }
        if (isWallLine(modX) && isWallLine(modZ)) {
            placeCornerPost(chunkData, x, z, modX, modZ);
        } else if (modX < plotSize && isWallLine(modZ)) {
            placeWall(chunkData, x, z, wallShape(true, modX));
        } else if (modZ < plotSize && isWallLine(modX)) {
            placeWall(chunkData, x, z, wallShape(false, modZ));
        }
    }

    private void placeHub(@NotNull ChunkData chunkData, @NotNull RoadCell cell) {
        var hub = decor.road().hub();
        int centre = plotSize + roadWidth / 2;
        int dx = cell.modX() - centre;
        int dz = cell.modZ() - centre;
        boolean onIsland = cell.modX() >= plotSize && cell.modZ() >= plotSize && Math.abs(dx) <= 1 && Math.abs(dz) <= 1;
        if (!onIsland || !hub.at(Math.floorDiv(cell.worldX(), totalInterval), Math.floorDiv(cell.worldZ(), totalInterval))) {
            return;
        }
        if (hub.pad() != null) {
            chunkData.setBlock(cell.x(), plotHeight, cell.z(), hub.pad());
        }
        if (dx != 0 || dz != 0) {
            return;
        }
        chunkData.setBlock(cell.x(), plotHeight + 1, cell.z(), facingSouth(hub.station()));
        int top = plotHeight + 1;
        if (hub.pillar() != null) {
            for (int dy = 1; dy <= CrossingHub.PILLAR_HEIGHT; dy++) {
                chunkData.setBlock(cell.x(), top + dy, cell.z(), hub.pillar());
            }
            top += CrossingHub.PILLAR_HEIGHT;
        }
        if (hub.light() != null) {
            chunkData.setBlock(cell.x(), top + 1, cell.z(), hub.light());
        }
    }

    private static @NotNull BlockData facingSouth(@NotNull Material material) {
        var data = material.createBlockData();
        if (data instanceof Directional directional && directional.getFaces().contains(BlockFace.SOUTH)) {
            directional.setFacing(BlockFace.SOUTH);
        }
        return data;
    }

    private @NotNull Material roadSurface(@NotNull RoadCell cell) {
        if (isRoadLight(cell.modX(), cell.modZ())) {
            return decor.roadLight();
        }
        var road = decor.road();
        boolean acrossX = cell.modX() >= plotSize;
        boolean acrossZ = cell.modZ() >= plotSize;
        Material styled;
        if (acrossX && acrossZ) {
            boolean corner = isWallLine(cell.modX()) && isWallLine(cell.modZ());
            styled = corner && road.edge() != null ? road.edge().at(cell.worldX(), cell.worldZ()) : null;
        } else if (acrossX) {
            styled = road.straight(cell.modX() - plotSize, roadWidth, cell.worldZ(), cell.worldX(), cell.worldZ());
        } else {
            styled = road.straight(cell.modZ() - plotSize, roadWidth, cell.worldX(), cell.worldX(), cell.worldZ());
        }
        return styled == null ? roadMaterial : styled;
    }

    private @NotNull BlockData wallShape(boolean alongX, int local) {
        return WallShapes.lineAt(wallMaterial, alongX, local, plotSize - 1, decor.hasCornerPosts());
    }

    private boolean isWallLine(int mod) {
        return mod == plotSize || mod == totalInterval - 1;
    }

    private boolean isRoadLight(int modX, int modZ) {
        int centre = plotSize + roadWidth / 2;
        if (modX == centre && modZ == centre) {
            return decor.roadLight() != null;
        }
        return (modZ == centre && modX < plotSize && decor.isRoadLight(modX))
                || (modX == centre && modZ < plotSize && decor.isRoadLight(modZ));
    }

    private void placeWall(@NotNull ChunkData chunkData, int x, int z, @NotNull BlockData shape) {
        for (int dy = 1; dy <= wallHeight; dy++) {
            chunkData.setBlock(x, plotHeight + dy, z, shape);
        }
    }

    private void placeCornerPost(@NotNull ChunkData chunkData, int x, int z, int modX, int modZ) {
        var post = decor.cornerPost();
        if (post == null) {
            return;
        }
        var faces = EnumSet.of(modX == plotSize ? BlockFace.WEST : BlockFace.EAST,
                modZ == plotSize ? BlockFace.NORTH : BlockFace.SOUTH);
        placeWall(chunkData, x, z, WallShapes.joined(post, faces));
        var light = decor.cornerLight();
        if (light != null) {
            chunkData.setBlock(x, plotHeight + wallHeight + 1, z, light);
        }
    }

    private void generatePlotColumn(@NotNull ChunkData chunkData, int x, int z, int modX, int modZ) {
        for (PlotLayer layer : layers) {
            for (int y = layer.minY(); y <= layer.maxY() && y <= plotHeight; y++) {
                chunkData.setBlock(x, y, z, layer.material());
            }
        }
        var grid = decor.floorGrid();
        if (grid != null && (decor.isGridLine(modX, plotSize) || decor.isGridLine(modZ, plotSize))) {
            chunkData.setBlock(x, floorY, z, grid);
        }
    }

    @Override
    public boolean shouldGenerateNoise() {
        return false;
    }

    @Override
    public boolean shouldGenerateSurface() {
        return false;
    }

    @Override
    public boolean shouldGenerateCaves() {
        return false;
    }

    @Override
    public boolean shouldGenerateDecorations() {
        return false;
    }

    @Override
    public boolean shouldGenerateMobs() {
        return false;
    }

    @Override
    public boolean shouldGenerateStructures() {
        return false;
    }

    @Override
    public @NotNull List<BlockPopulator> getDefaultPopulators(@NotNull World world) {
        List<BlockPopulator> populators = new ArrayList<>();
        populators.add(new PlotBlockPopulator(plotSize, roadWidth, plotHeight, wallMaterial));
        if (schematics != null && schematicName != null && !schematicName.isBlank()) {
            populators.add(new PlotSchematicPopulator(
                    schematics, schematicName, this::currentInterval, plotHeight));
        }
        return populators;
    }
}
