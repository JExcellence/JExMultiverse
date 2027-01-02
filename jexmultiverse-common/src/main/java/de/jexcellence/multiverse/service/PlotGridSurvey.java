package de.jexcellence.multiverse.service;

import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.multiverse.api.MVWorldType;
import de.jexcellence.multiverse.config.PlotWorldConfig;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.database.repository.MVWorldRepository;
import de.jexcellence.multiverse.factory.WorldFactory;
import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.service.PlotGridFinder.Ground;
import org.bukkit.Bukkit;
import org.bukkit.ChunkSnapshot;
import org.bukkit.Material;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gives plot worlds of older versions their own grid. They followed {@code plot-size} and {@code road-width} of
 * config.yml, which may no longer be what they were made with, so the grid is read from their chunks. When that is
 * not certain the world keeps following config.yml, and the log says how the owner sets the grid.
 */
public final class PlotGridSurvey {

    private static final int REACH_CHUNKS = PlotGridFinder.REACH >> 4;

    /** Claims whose walls are looked at before a grid other than the one in use is taken. */
    private static final int CHECKED_CLAIMS = 50;

    private final WorldFactory worldFactory;
    private final PlotService plots;
    private final MVWorldRepository repository;
    private final JExLogger logger;

    public PlotGridSurvey(@NotNull WorldFactory worldFactory, @NotNull PlotService plots,
                          @NotNull MVWorldRepository repository, @NotNull JExLogger logger) {
        this.worldFactory = worldFactory;
        this.plots = plots;
        this.repository = repository;
        this.logger = logger;
    }

    /** Which materials tell a road from a plot, and at which height. */
    private record Marks(int y, @NotNull Set<Material> road, @NotNull Set<Material> plot) {

        static @NotNull Optional<Marks> of(@NotNull PlotWorldConfig config) {
            for (var layer : config.layers()) {
                int y = Math.max(layer.minY(), 1);
                var road = y < config.plotHeight() ? Set.of(Material.STONE) : config.roadSurfaces();
                if (y <= Math.min(layer.maxY(), config.plotHeight()) && !road.contains(layer.material())) {
                    var plot = EnumSet.of(layer.material());
                    if (config.decor().floorGrid() != null) {
                        plot.add(config.decor().floorGrid());
                    }
                    plot.removeAll(road);
                    return Optional.of(new Marks(y, road, plot));
                }
            }
            return Optional.empty();
        }

        @NotNull Ground at(@NotNull ChunkSnapshot chunk, int x, int z) {
            var material = chunk.getBlockType(x & 15, y, z & 15);
            if (road.contains(material)) {
                return Ground.ROAD;
            }
            return plot.contains(material) ? Ground.PLOT : Ground.OTHER;
        }
    }

    private record ChunkPlace(int x, int z) {
    }

    /** Surveys every open plot world without its own grid. Call before players can claim plots. */
    public @NotNull CompletableFuture<Void> storeMissingGrids() {
        var surveys = worldFactory.getAllCachedWorlds().stream()
                .filter(world -> world.getType() == MVWorldType.PLOT
                        && (world.getPlotSizeOverride() == null || world.getRoadWidthOverride() == null))
                .map(this::storeMissingGrid)
                .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(surveys);
    }

    /** Surveys one open plot world without its own grid. Never fails. */
    @NotNull CompletableFuture<Void> storeMissingGrid(@NotNull MVWorld world) {
        return survey(world).exceptionally(ex -> {
            logger.error("Failed to work out the plot grid of world '{}'", world.getIdentifier(), ex);
            return null;
        });
    }

    private @NotNull CompletableFuture<Void> survey(@NotNull MVWorld world) {
        var live = Bukkit.getWorld(world.getIdentifier());
        if (live == null) {
            return CompletableFuture.completedFuture(null);
        }
        var inUse = new PlotGrid(worldFactory.effectivePlotSize(world), worldFactory.effectiveRoadWidth(world));
        return read(live, world, inUse)
                .thenCompose(grid -> grid.isEmpty() || grid.get().equals(inUse)
                        ? CompletableFuture.completedFuture(grid)
                        : claimsMatch(live, grid.get()).thenApply(match -> match ? grid : Optional.<PlotGrid>empty()))
                .thenCompose(grid -> grid.isPresent() ? store(world, grid.get()) : keepFollowing(world, inUse));
    }

    private @NotNull CompletableFuture<Void> store(@NotNull MVWorld world, @NotNull PlotGrid grid) {
        return repository.storePlotGrid(world.getIdentifier(), grid).thenRun(() -> {
            worldFactory.useGrid(world, grid);
            logger.info("World '{}' keeps plot size {} and road width {}, as read from its chunks",
                    world.getIdentifier(), grid.plotSize(), grid.roadWidth());
        });
    }

    private @NotNull CompletableFuture<Void> keepFollowing(@NotNull MVWorld world, @NotNull PlotGrid inUse) {
        logger.warn("World '{}' still follows config.yml with plot size {} and road width {}, because its chunks do not "
                        + "show its own numbers for certain. Set them under plot-world.worlds.{}.plot-size and "
                        + ".road-width, then no change of the general numbers moves its plots",
                world.getIdentifier(), inUse.plotSize(), inUse.roadWidth(), world.getIdentifier());
        return CompletableFuture.completedFuture(null);
    }

    private @NotNull CompletableFuture<Optional<PlotGrid>> read(@NotNull World live, @NotNull MVWorld world,
                                                                @NotNull PlotGrid inUse) {
        var marks = Marks.of(worldFactory.plotConfig());
        if (marks.isEmpty()) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var places = new ArrayList<ChunkPlace>();
        for (int along = -REACH_CHUNKS; along < REACH_CHUNKS; along++) {
            places.add(new ChunkPlace(along, 0));
            places.add(new ChunkPlace(0, along));
        }
        return chunks(live, places).thenApply(chunks -> new PlotGridFinder(
                (x, z) -> {
                    var chunk = chunks.get(new ChunkPlace(x >> 4, z >> 4));
                    return chunk == null ? Ground.UNSEEN : marks.get().at(chunk, x, z);
                },
                (gridX, gridZ, east) -> isJoined(live.getName(), gridX, gridZ, east ? 1 : 0))
                .find(inUse).filter(grid -> agrees(world, grid)));
    }

    private static boolean agrees(@NotNull MVWorld world, @NotNull PlotGrid grid) {
        return (world.getPlotSizeOverride() == null || world.getPlotSizeOverride() == grid.plotSize())
                && (world.getRoadWidthOverride() == null || world.getRoadWidthOverride() == grid.roadWidth());
    }

    private boolean isJoined(@NotNull String world, int gridX, int gridZ, int east) {
        var group = plots.getPlot(world, gridX, gridZ).map(Plot::getMergedGroupIdString);
        return group.isPresent() && group.equals(
                plots.getPlot(world, gridX + east, gridZ + 1 - east).map(Plot::getMergedGroupIdString));
    }

    /**
     * Whether the claims were made on this grid: each has its claimed wall there. Claims of a world whose
     * config.yml was changed long ago have it elsewhere, and must not move back.
     */
    private @NotNull CompletableFuture<Boolean> claimsMatch(@NotNull World live, @NotNull PlotGrid grid) {
        var config = worldFactory.plotConfig();
        var claims = plots.getAllPlots().stream().filter(plot -> plot.getWorldName().equals(live.getName()))
                .limit(CHECKED_CLAIMS).toList();
        if (claims.stream().anyMatch(plot -> plots.effectiveClaimedWall(plot) == config.wallMaterialUnclaimed())
                || (config.wallHeight() < 1 && !claims.isEmpty())) {
            return CompletableFuture.completedFuture(false);
        }
        var places = claims.stream().flatMap(plot -> wallSamples(plot, grid).stream())
                .map(sample -> new ChunkPlace(sample[0] >> 4, sample[1] >> 4)).distinct().toList();
        return chunks(live, places).thenApply(chunks -> claims.stream().allMatch(plot ->
                wallSamples(plot, grid).stream().allMatch(sample -> {
                    var chunk = chunks.get(new ChunkPlace(sample[0] >> 4, sample[1] >> 4));
                    return chunk != null && chunk.getBlockType(sample[0] & 15, config.plotHeight() + 1,
                            sample[1] & 15) == plots.effectiveClaimedWall(plot);
                })));
    }

    /** The middle of each wall of a plot that does not face a plot it is merged with. */
    private @NotNull List<int[]> wallSamples(@NotNull Plot plot, @NotNull PlotGrid grid) {
        int x = plot.getGridX() * grid.interval();
        int z = plot.getGridZ() * grid.interval();
        int middle = grid.plotSize() / 2;
        var world = plot.getWorldName();
        var samples = new ArrayList<int[]>();
        if (!isJoined(world, plot.getGridX() - 1, plot.getGridZ(), 1)) {
            samples.add(new int[]{x - 1, z + middle});
        }
        if (!isJoined(world, plot.getGridX(), plot.getGridZ(), 1)) {
            samples.add(new int[]{x + grid.plotSize(), z + middle});
        }
        if (!isJoined(world, plot.getGridX(), plot.getGridZ() - 1, 0)) {
            samples.add(new int[]{x + middle, z - 1});
        }
        if (!isJoined(world, plot.getGridX(), plot.getGridZ(), 0)) {
            samples.add(new int[]{x + middle, z + grid.plotSize()});
        }
        return samples;
    }

    /** Snapshots of the given chunks as far as they exist. Makes no new chunk. */
    private static @NotNull CompletableFuture<Map<ChunkPlace, ChunkSnapshot>> chunks(
            @NotNull World live, @NotNull List<ChunkPlace> places) {
        var found = new ConcurrentHashMap<ChunkPlace, ChunkSnapshot>();
        return CompletableFuture.allOf(places.stream()
                .map(place -> live.getChunkAtAsync(place.x(), place.z(), false).thenAccept(chunk -> {
                    if (chunk != null) {
                        found.put(place, chunk.getChunkSnapshot(false, false, false));
                    }
                }))
                .toArray(CompletableFuture[]::new)).thenApply(v -> found);
    }
}
