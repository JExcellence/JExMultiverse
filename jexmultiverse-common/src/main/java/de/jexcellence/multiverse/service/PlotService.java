package de.jexcellence.multiverse.service;

import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.multiverse.api.PlotBounds;
import de.jexcellence.multiverse.api.PlotCoord;
import de.jexcellence.multiverse.database.entity.MemberRole;
import de.jexcellence.multiverse.database.entity.Plot;
import de.jexcellence.multiverse.database.entity.PlotMember;
import de.jexcellence.multiverse.database.entity.StoredPlotFlag;
import de.jexcellence.multiverse.database.repository.PlotFlagRepository;
import de.jexcellence.multiverse.database.repository.PlotMemberRepository;
import de.jexcellence.multiverse.database.repository.PlotRepository;
import de.jexcellence.multiverse.factory.WorldFactory;
import de.jexcellence.jexplatform.scheduler.PlatformScheduler;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;

/**
 * Plot management service. Handles claim, unclaim, member management, and
 * cached lookups for the protection listener.
 *
 * <p>All claimed plots and their members are loaded into memory at startup
 * via {@link #loadAll()} so the listener can do synchronous ownership /
 * trust checks on every block event without waiting on the DB. Mutations
 * write through to the cache and the database atomically.
 *
 * @author JExcellence
 * @since 3.2.0
 */
public class PlotService {

    private static final String BYPASS_PERM = "jexplots.bypass.protect";

    private final MultiverseService multiverseService;
    private final WorldFactory worldFactory;
    private final PlotRepository plots;
    private final PlotMemberRepository members;
    private final PlotFlagRepository flags;
    private final JExLogger logger;
    private final JavaPlugin plugin;

    /** Plot cache keyed by ({@code worldName}, {@code gridX}, {@code gridZ}). */
    private final ConcurrentMap<PlotCoord, Plot> byCoord = new ConcurrentHashMap<>();
    /** Plot cache keyed by entity id. */
    private final ConcurrentMap<Long, Plot> byId = new ConcurrentHashMap<>();
    /** Plots owned per uuid. */
    private final ConcurrentMap<UUID, Set<Long>> byOwner = new ConcurrentHashMap<>();
    /** Members per plot id. */
    private final ConcurrentMap<Long, Map<UUID, MemberRole>> membersByPlot = new ConcurrentHashMap<>();
    /** Flag overrides per plot id (key → string value). Default flags aren't stored here. */
    private final ConcurrentMap<Long, Map<String, Boolean>> flagsByPlot = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Map<String, Boolean>> worldFlagDefaults = new ConcurrentHashMap<>();
    private final PlotClaimGuard claimGuard = new PlotClaimGuard();

    public PlotService(@NotNull MultiverseService multiverseService,
                       @NotNull WorldFactory worldFactory,
                       @NotNull PlotRepository plots,
                       @NotNull PlotMemberRepository members,
                       @NotNull PlotFlagRepository flags,
                       @NotNull JExLogger logger,
                       @NotNull JavaPlugin plugin) {
        this.multiverseService = multiverseService;
        this.worldFactory = worldFactory;
        this.plots = plots;
        this.members = members;
        this.flags = flags;
        this.logger = logger;
        this.plugin = plugin;
    }

    // ── Cache load ──────────────────────────────────────────────────────────────

    /**
     * Loads every plot + member from the DB into the in-memory cache. Call
     * once during plugin enable, after the world cache is populated.
     */
    public @NotNull CompletableFuture<Void> loadAll() {
        return plots.findAllAsync().thenCompose(allPlots -> {
            byCoord.clear();
            byId.clear();
            byOwner.clear();
            for (var plot : allPlots) {
                cachePlot(plot);
            }
            return members.findAllAsync().thenCompose(allMembers -> {
                membersByPlot.clear();
                for (var m : allMembers) {
                    membersByPlot.computeIfAbsent(m.getPlotId(),
                                    k -> new ConcurrentHashMap<>())
                            .put(m.getMemberUuid(), m.getRole());
                }
                return flags.findAllAsync().thenAccept(allFlags -> {
                    flagsByPlot.clear();
                    for (var f : allFlags) {
                        flagsByPlot.computeIfAbsent(f.getPlotId(), k -> new ConcurrentHashMap<>())
                                .put(f.getFlagKey(), "true".equalsIgnoreCase(f.getFlagValue()));
                    }
                    logger.info("Plot cache loaded - {} plots, {} member entries, {} flag overrides",
                            allPlots.size(), allMembers.size(), allFlags.size());
                });
            });
        }).exceptionally(ex -> {
            logger.error("Failed to load plot cache", ex);
            return null;
        });
    }

    /**
     * Saves a cached plot and copies the new row version back onto it. The update merges and bumps the version but
     * returns a separate copy; without the copy-back every later save of the same cached plot (merge, then unmerge,
     * or merging a group whose plots were saved before) failed and left cache and database apart.
     */
    private @NotNull CompletableFuture<Plot> savePlot(@NotNull Plot plot) {
        return plots.updateAsync(plot).thenApply(saved -> {
            plot.applyPersistedVersion(saved.getVersion());
            return plot;
        });
    }

    private void cachePlot(@NotNull Plot plot) {
        byId.put(plot.getId(), plot);
        byCoord.put(new PlotCoord(plot.getWorldName(), plot.getGridX(), plot.getGridZ()), plot);
        byOwner.computeIfAbsent(plot.getOwnerUuid(), k -> ConcurrentHashMap.newKeySet()).add(plot.getId());
    }

    private void uncachePlot(@NotNull Plot plot) {
        byId.remove(plot.getId());
        byCoord.remove(new PlotCoord(plot.getWorldName(), plot.getGridX(), plot.getGridZ()));
        var owned = byOwner.get(plot.getOwnerUuid());
        if (owned != null) owned.remove(plot.getId());
        membersByPlot.remove(plot.getId());
        flagsByPlot.remove(plot.getId());
    }

    // ── Flag accessors (listener-safe) ──────────────────────────────────────────

    /** Returns the effective boolean value of a flag - override if set, else default. */
    public boolean getFlag(@NotNull Plot plot, @NotNull PlotFlag flag) {
        var stored = flagsByPlot.get(plot.getId());
        if (stored != null) {
            var v = stored.get(flag.key());
            if (v != null) return v;
        }
        return defaultFlag(plot.getWorldName(), flag);
    }

    /**
     * Sets the default of a flag for the plots of one world, used where the owner never set the flag.
     *
     * @param worldName the plot world
     * @param flag      the flag
     * @param value     the world's default
     */
    public void setWorldFlagDefault(@NotNull String worldName, @NotNull PlotFlag flag, boolean value) {
        worldFlagDefaults.computeIfAbsent(worldName, ignored -> new ConcurrentHashMap<>()).put(flag.key(), value);
    }

    private boolean defaultFlag(@NotNull String worldName, @NotNull PlotFlag flag) {
        var defaults = worldFlagDefaults.get(worldName);
        var value = defaults == null ? null : defaults.get(flag.key());
        return value != null ? value : flag.defaultValue();
    }

    /** Returns whether a flag has an explicit override (vs. taking the default). */
    public boolean hasFlagOverride(@NotNull Plot plot, @NotNull PlotFlag flag) {
        var stored = flagsByPlot.get(plot.getId());
        return stored != null && stored.containsKey(flag.key());
    }

    /** Returns a snapshot of explicit flag overrides for a plot. */
    public @NotNull Map<String, Boolean> getFlagOverrides(@NotNull Plot plot) {
        return new HashMap<>(flagsByPlot.getOrDefault(plot.getId(), Collections.emptyMap()));
    }

    // ── Flag mutations ──────────────────────────────────────────────────────────

    /**
     * Persists a flag override. Returns true on success.
     *
     * <p>For an existing override we delete the old row and create a new one
     * (rather than {@code updateAsync} on a detached entity) - fewer paths
     * for "session is closed" / stale-entity errors to surface.
     */
    public @NotNull CompletableFuture<Boolean> setFlag(@NotNull Plot plot,
                                                        @NotNull PlotFlag flag,
                                                        boolean value) {
        var key = flag.key();
        var raw = Boolean.toString(value);
        return flags.findByPlotAndKeyAsync(plot.getId(), key).thenCompose(existing -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            if (existing.isPresent()) {
                chain = chain.thenCompose(v -> flags.deleteAsync(existing.get().getId()).thenApply(x -> null));
            }
            return chain.thenCompose(v -> flags.createAsync(new StoredPlotFlag(plot.getId(), key, raw)));
        }).thenApply(saved -> {
            flagsByPlot.computeIfAbsent(plot.getId(), k -> new ConcurrentHashMap<>())
                    .put(key, value);
            return true;
        }).exceptionally(ex -> {
            logger.error("Failed to set flag {} on plot {}", flag.key(), plot.getId(), ex);
            return false;
        });
    }

    /** Removes a flag override (resets to default). Returns true on success. */
    public @NotNull CompletableFuture<Boolean> removeFlag(@NotNull Plot plot,
                                                          @NotNull PlotFlag flag) {
        return flags.findByPlotAndKeyAsync(plot.getId(), flag.key()).thenCompose(opt -> {
            if (opt.isEmpty()) return CompletableFuture.completedFuture(true);
            return flags.deleteAsync(opt.get().getId()).thenApply(v -> {
                var pf = flagsByPlot.get(plot.getId());
                if (pf != null) pf.remove(flag.key());
                return true;
            });
        }).exceptionally(ex -> {
            logger.error("Failed to remove flag {} on plot {}", flag.key(), plot.getId(), ex);
            return false;
        });
    }

    // ── Synchronous queries (listener-safe) ─────────────────────────────────────

    /** Returns the plot at the given location, or empty if location is on a road or unclaimed. */
    public @NotNull Optional<Plot> getPlotAt(@NotNull Location location) {
        return multiverseService.plotAt(location)
                .map(coord -> byCoord.get(coord));
    }

    /**
     * Returns whether the given location is in a managed PLOT world.
     *
     * <p>Allocation-free fast path for hot listeners; see
     * {@link MultiverseService#isPlotWorld(String)}.
     *
     * @param location the location to test
     * @return {@code true} if the location's world is a managed PLOT world
     */
    public boolean isPlotWorld(@NotNull Location location) {
        var world = location.getWorld();
        return world != null && multiverseService.isPlotWorld(world.getName());
    }

    /** Whether explosions must leave the blocks at the location alone: on roads, and on plots that do not allow them. */
    public boolean isSafeFromExplosions(@NotNull Location location) {
        return getPlotAt(location).map(plot -> !getFlag(plot, PlotFlag.EXPLOSION))
                .orElseGet(() -> multiverseService.isRoadOrBorder(location));
    }

    /**
     * Whether a block belongs to what this plugin lays on roads: the road itself and the plot borders on it. The
     * strip between merged plots, once it is plot ground, and everything above the borders do not belong to it.
     */
    public boolean isRoadStructure(@NotNull Block block) {
        var location = block.getLocation();
        var config = worldFactory.plotConfig();
        int top = config.plotHeight() + config.wallHeight();
        return isPlotWorld(location) && (block.getY() <= top
                || (block.getY() == top + 1 && block.getType() == config.decor().cornerLight()))
                && multiverseService.isRoadOrBorder(location) && !(isMergedStrip(location) && !config.roadSurfaces()
                        .contains(block.getWorld().getType(block.getX(), config.plotHeight(), block.getZ())));
    }

    /**
     * Whether exactly one of two neighbouring blocks is on or above a road. What moves from one to the other leaves its
     * plot, at any height. The strip between merged plots counts as plot.
     */
    public boolean crossesRoadEdge(@NotNull Block from, @NotNull Block to) {
        var start = from.getLocation();
        return isPlotWorld(start) && isOpenRoad(start) != isOpenRoad(to.getLocation());
    }

    private boolean isOpenRoad(@NotNull Location location) {
        return multiverseService.isRoadOrBorder(location) && !isMergedStrip(location);
    }

    private boolean isMergedStrip(@NotNull Location location) {
        int road = worldFactory.getCachedWorld(location.getWorld().getName())
                .map(worldFactory::effectiveRoadWidth).orElse(0);
        return joinsGroup(location, road, 0) || joinsGroup(location, 0, road);
    }

    private boolean joinsGroup(@NotNull Location location, int dx, int dz) {
        var before = getPlotAt(location.clone().subtract(dx, 0, dz)).map(Plot::getMergedGroupIdString);
        return before.isPresent()
                && before.equals(getPlotAt(location.clone().add(dx, 0, dz)).map(Plot::getMergedGroupIdString));
    }

    /**
     * Returns whether the player holds the plot-protection bypass permission.
     *
     * <p>Exposed so a caller resolving several plot checks in one event can look the
     * permission up once instead of paying for it inside each of
     * {@link #canBuild(Player, Plot)} and {@link #isDenied(Player, Plot)}.
     *
     * @param player the player
     * @return {@code true} if the player bypasses plot protection
     */
    public boolean hasProtectBypass(@NotNull Player player) {
        return player.hasPermission(BYPASS_PERM);
    }

    /**
     * Build check for a caller that has already resolved the bypass permission.
     *
     * @param player the player
     * @param plot   the plot
     * @param bypass the pre-resolved result of {@link #hasProtectBypass(Player)}
     * @return {@code true} if the player may build on the plot
     */
    public boolean canBuild(@NotNull Player player, @NotNull Plot plot, boolean bypass) {
        if (bypass) return true;
        if (plot.isOwner(player.getUniqueId())) return true;
        return roleOf(plot, player.getUniqueId()).orElse(null) == MemberRole.TRUSTED;
    }

    /**
     * Deny check for a caller that has already resolved the bypass permission.
     *
     * @param player the player
     * @param plot   the plot
     * @param bypass the pre-resolved result of {@link #hasProtectBypass(Player)}
     * @return {@code true} if the player is denied from the plot
     */
    public boolean isDenied(@NotNull Player player, @NotNull Plot plot, boolean bypass) {
        if (bypass) return false;
        if (plot.isOwner(player.getUniqueId())) return false;
        return roleOf(plot, player.getUniqueId()).orElse(null) == MemberRole.DENIED;
    }

    /**
     * Whether a location lies inside the plot's buildable area. Merged plots and plots without a build size are
     * buildable across the whole cell.
     */
    public boolean isInsideBuildArea(@NotNull Plot plot, @NotNull Location location) {
        if (plot.getBuildSize() == null || plot.getMergedGroupIdString() != null) {
            return true;
        }
        return multiverseService.plotBounds(plot.getWorldName(), plot.getGridX(), plot.getGridZ())
                .map(cell -> PlotBuildArea.contains(cell, plot.getBuildSize(), location.getBlockX(),
                        location.getBlockZ()))
                .orElse(true);
    }

    /** The buildable area of a plot, or the whole cell when the plot has no build size. */
    public @NotNull Optional<PlotBounds> buildBounds(@NotNull Plot plot) {
        return multiverseService.plotBounds(plot.getWorldName(), plot.getGridX(), plot.getGridZ())
                .map(cell -> PlotBuildArea.bounds(cell, plot.getBuildSize()));
    }

    /**
     * Sets the side length of the plot's buildable square, or null for the whole cell. Returns false for a size
     * below 1 or when saving fails.
     */
    public @NotNull CompletableFuture<Boolean> setBuildSize(@NotNull Plot plot, @Nullable Integer buildSize) {
        if (buildSize != null && buildSize < 1) {
            return CompletableFuture.completedFuture(false);
        }
        var previous = plot.getBuildSize();
        plot.setBuildSize(buildSize);
        return savePlot(plot).thenApply(saved -> true).exceptionally(ex -> {
            plot.setBuildSize(previous);
            logger.error("Failed to set the build size of plot {}", plot.getId(), ex);
            return false;
        });
    }

    /** Returns the plot at the given grid coordinates, or empty if unclaimed. */
    public @NotNull Optional<Plot> getPlot(@NotNull String worldName, int gridX, int gridZ) {
        return Optional.ofNullable(byCoord.get(new PlotCoord(worldName, gridX, gridZ)));
    }

    /** Returns the role of a player on a plot, if any. */
    public @NotNull Optional<MemberRole> roleOf(@NotNull Plot plot, @NotNull UUID player) {
        var pm = membersByPlot.get(plot.getId());
        if (pm == null) return Optional.empty();
        return Optional.ofNullable(pm.get(player));
    }

    /**
     * Returns whether a player can build on the plot - owner, trusted, or
     * holds the {@code jexplots.bypass.protect} permission.
     */
    public boolean canBuild(@NotNull Player player, @NotNull Plot plot) {
        return canBuild(player, plot, hasProtectBypass(player));
    }

    /** Returns whether a player is denied from a plot. */
    public boolean isDenied(@NotNull Player player, @NotNull Plot plot) {
        return isDenied(player, plot, hasProtectBypass(player));
    }

    /** Returns plots owned by a player. */
    public @NotNull List<Plot> getOwnedPlots(@NotNull UUID owner) {
        var ids = byOwner.get(owner);
        if (ids == null) return Collections.emptyList();
        var list = new ArrayList<Plot>(ids.size());
        for (var id : ids) {
            var p = byId.get(id);
            if (p != null) list.add(p);
        }
        list.sort((a, b) -> {
            var c = a.getWorldName().compareToIgnoreCase(b.getWorldName());
            if (c != 0) return c;
            c = Integer.compare(a.getGridX(), b.getGridX());
            return c != 0 ? c : Integer.compare(a.getGridZ(), b.getGridZ());
        });
        return list;
    }

    /** Returns the cached member map for a plot (uuid → role). Empty if no members. */
    public @NotNull Map<UUID, MemberRole> getMembers(@NotNull Plot plot) {
        return new HashMap<>(membersByPlot.getOrDefault(plot.getId(), Collections.emptyMap()));
    }

    /** Returns the maximum number of plots a player is allowed to claim. */
    public int getClaimLimit(@NotNull Player player) {
        if (player.hasPermission("jexplots.claim.unlimited")) return Integer.MAX_VALUE;
        // Read jexplots.claim.<n> with the highest n the player has
        int max = 1;
        for (var info : player.getEffectivePermissions()) {
            var perm = info.getPermission();
            if (info.getValue() && perm.startsWith("jexplots.claim.")) {
                try {
                    int n = Integer.parseInt(perm.substring("jexplots.claim.".length()));
                    if (n > max) max = n;
                } catch (NumberFormatException ignored) {
                    // Not a numeric permission suffix - skip
                }
            }
        }
        return max;
    }

    // ── Mutations (async write-through) ─────────────────────────────────────────

    /**
     * Claims a plot. Returns the new {@link Plot}, or empty if the cell is
     * already owned, the location isn't on a plot, or the player has reached
     * their claim limit.
     */
    public @NotNull CompletableFuture<Optional<Plot>> claim(@NotNull Player player,
                                                             @NotNull Location location) {
        var coord = multiverseService.plotAt(location).orElse(null);
        if (coord == null) return CompletableFuture.completedFuture(Optional.empty());
        var owner = player.getUniqueId();
        if (!claimGuard.reserveOwnerSlot(owner, () -> getOwnedPlots(owner).size(), getClaimLimit(player))) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return claimFor(owner, player.getName(), coord)
                .whenComplete((result, failure) -> claimGuard.releaseOwnerSlot(owner));
    }

    /**
     * Claims a plot cell for an owner chosen by another plugin, without the permission-based claim limit; the
     * calling plugin owns that rule. Returns empty if the cell is claimed, a claim of it is in progress, or the
     * claim fails.
     */
    public @NotNull CompletableFuture<Optional<Plot>> claimFor(@NotNull UUID owner,
                                                                @NotNull String ownerName,
                                                                @NotNull PlotCoord coord) {
        if (!claimGuard.reserveCell(coord, byCoord::containsKey)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var plot = Plot.builder()
                .worldName(coord.world())
                .gridX(coord.gridX())
                .gridZ(coord.gridZ())
                .ownerUuid(owner)
                .ownerName(ownerName)
                .claimedAt(Instant.now())
                .build();
        return plots.createAsync(plot).thenApply(saved -> {
            cachePlot(saved);
            applyClaimedWalls(saved);
            logger.info("Player {} claimed plot {}/{},{}", ownerName,
                    coord.world(), coord.gridX(), coord.gridZ());
            return Optional.of(saved);
        }).exceptionally(ex -> {
            logger.error("Failed to claim plot for {}", ownerName, ex);
            return Optional.<Plot>empty();
        }).whenComplete((result, failure) -> claimGuard.releaseCell(coord));
    }

    /**
     * Finds the unclaimed, unreserved cell closest to the grid origin of a plot world, searching ring by ring up
     * to {@code maxRing}. The cell is not reserved: a claim of it can still lose to a faster claim and then
     * returns empty, so callers search again.
     */
    public @NotNull Optional<PlotCoord> nextFreeCell(@NotNull String worldName, int maxRing) {
        return PlotRings.nearestFree(worldName, maxRing,
                coord -> byCoord.containsKey(coord) || claimGuard.isReserved(coord));
    }

    // ── Wall material helpers ───────────────────────────────────────────────────

    /** Returns the effective wall material for a claimed plot: override OR config default. */
    public @NotNull Material effectiveClaimedWall(@NotNull Plot plot) {
        var override = plot.getWallMaterialOverride();
        if (override != null) {
            var mat = Material.matchMaterial(override);
            if (mat != null) return mat;
        }
        return worldFactory.plotConfig().wallMaterialClaimed();
    }

    /** Schedules a perimeter-wall repaint with the plot's claimed material and the claimed edge stripe. */
    public void applyClaimedWalls(@NotNull Plot plot) {
        applyPerimeterWalls(plot, new PlotWallOps.WallPaint(effectiveClaimedWall(plot),
                worldFactory.plotConfig().decor().road().edgeFor(true)));
    }

    /** Schedules a perimeter-wall repaint with the global unclaimed material and the free edge stripe. */
    public void applyUnclaimedWalls(@NotNull Plot plot) {
        applyPerimeterWalls(plot, new PlotWallOps.WallPaint(worldFactory.plotConfig().wallMaterialUnclaimed(),
                worldFactory.plotConfig().decor().road().edgeFor(false)));
    }

    private void applyPerimeterWalls(@NotNull Plot plot, @NotNull PlotWallOps.WallPaint material) {
        var bukkit = Bukkit.getWorld(plot.getWorldName());
        var mvWorld = worldFactory.getCachedWorld(plot.getWorldName()).orElse(null);
        if (bukkit == null || mvWorld == null) return;
        int plotSize = worldFactory.effectivePlotSize(mvWorld);
        int roadWidth = worldFactory.effectiveRoadWidth(mvWorld);
        var config = worldFactory.plotConfig();
        var mergedIds = new HashSet<Long>();
        if (plot.getMergedGroupIdString() != null) {
            for (var p : getMergeGroup(plot)) {
                if (p.getId() != plot.getId()) mergedIds.add(p.getId());
            }
        }
        PlotWallOps.loadEdge(bukkit, plot, plotSize, roadWidth)
                .thenRun(() -> paint(bukkit, plot, edits ->
                        PlotWallOps.applyWalls(edits, plot, plotSize, roadWidth, config, material,
                                new PlotWallOps.MergeNeighbours(
                                        mergedIds,
                                        coords -> getPlot(plot.getWorldName(), coords[0], coords[1]).orElse(null)))))
                .exceptionally(failure -> {
                    logger.error("Walls of plot {} are not repainted", plot.getId(), failure);
                    return null;
                });
    }

    /** Places the blocks a plot change needs, on the next tick. */
    private void paint(@NotNull World world, @NotNull Plot plot, @NotNull Consumer<BlockEdits> change) {
        PlatformScheduler.of(plugin).runSync(() -> {
            var edits = new BlockEdits();
            change.accept(edits);
            edits.apply(world).exceptionally(ex -> {
                logger.error("Failed to place the blocks of plot {}", coordOf(plot), ex);
                return null;
            });
        });
    }

    /**
     * Updates the owner-customised border material and repaints perimeter walls.
     *
     * <p>Re-fetches the entity by coordinates before mutation so we never hand
     * Hibernate a detached instance whose session was closed (which can surface
     * as "LogicalConnectionManagedImpl is closed" during transaction work).
     */
    public @NotNull CompletableFuture<Boolean> setBorder(@NotNull Plot plot, @Nullable Material material) {
        var newOverride = material == null ? null : material.name();
        return plots.findByCoordsAsync(plot.getWorldName(), plot.getGridX(), plot.getGridZ())
                .thenCompose(opt -> {
                    var target = opt.orElse(plot);
                    target.setWallMaterialOverride(newOverride);
                    return plots.updateAsync(target);
                })
                .thenApply(saved -> {
                    cachePlot(saved);
                    applyClaimedWalls(saved);
                    return true;
                })
                .exceptionally(ex -> {
                    logger.error("Failed to set border for plot {}", plot.getId(), ex);
                    return false;
                });
    }

    /**
     * Unclaims a plot. Removes member + flag records, repaints the perimeter
     * walls in the unclaimed material, drops the plot from the cache.
     * Returns true on success.
     */
    public @NotNull CompletableFuture<Boolean> unclaim(@NotNull Plot plot) {
        return purgePlotRows(plot).thenApply(ok -> {
            if (Boolean.TRUE.equals(ok)) {
                // Snapshot the geometry before uncaching so wall ops still
                // know which cells to touch.
                applyUnclaimedWalls(plot);
                uncachePlot(plot);
            }
            return ok;
        });
    }

    /**
     * Deletes every DB row associated with a plot - members, flag overrides,
     * the plot itself - and removes the plot from the in-memory caches.
     * Does NOT touch the world (no wall repaint).
     *
     * <p>The core of {@link #unclaim(Plot)}, which adds the wall ops.
     */
    private @NotNull CompletableFuture<Boolean> purgePlotRows(@NotNull Plot plot) {
        return members.findByPlotAsync(plot.getId()).thenCompose(memberList -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (var m : memberList) {
                chain = chain.thenCompose(v -> members.deleteAsync(m.getId()).thenApply(x -> null));
            }
            return chain;
        }).thenCompose(v -> flags.query()
                .and("plotId", plot.getId())
                .listAsync()
        ).thenCompose(flagList -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            for (var f : flagList) {
                chain = chain.thenCompose(v -> flags.deleteAsync(f.getId()).thenApply(x -> null));
            }
            return chain;
        }).thenCompose(v -> plots.deleteAsync(plot.getId()))
          .thenApply(v -> true)
          .exceptionally(ex -> {
              logger.error("Failed to purge plot rows for id={}", plot.getId(), ex);
              return false;
          });
    }

    /**
     * Adds (or updates) a member with the given role. Returns true on success.
     */
    public @NotNull CompletableFuture<Boolean> setMember(@NotNull Plot plot,
                                                         @NotNull OfflinePlayer target,
                                                         @NotNull MemberRole role) {
        var uuid = target.getUniqueId();
        var name = target.getName() != null ? target.getName() : uuid.toString().substring(0, 8);
        return setMember(plot, uuid, name, role);
    }

    /**
     * Adds (or updates) a member by id and display name, for callers off the main thread that must not look up
     * an {@link OfflinePlayer}. Returns true on success.
     */
    public @NotNull CompletableFuture<Boolean> setMember(@NotNull Plot plot,
                                                         @NotNull UUID uuid,
                                                         @NotNull String name,
                                                         @NotNull MemberRole role) {
        // Same pattern as setFlag - delete-then-create instead of update on a
        // detached entity, avoiding a class of Hibernate session lifecycle
        // errors that surface as "LogicalConnectionManagedImpl is closed".
        return members.findByPlotAndMemberAsync(plot.getId(), uuid).thenCompose(existing -> {
            CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
            if (existing.isPresent()) {
                chain = chain.thenCompose(v -> members.deleteAsync(existing.get().getId()).thenApply(x -> null));
            }
            return chain.thenCompose(v -> members.createAsync(new PlotMember(plot.getId(), uuid, name, role)));
        }).thenApply(saved -> {
            membersByPlot.computeIfAbsent(plot.getId(), k -> new ConcurrentHashMap<>())
                    .put(uuid, role);
            return true;
        }).exceptionally(ex -> {
            logger.error("Failed to set member {} on plot {}", name, plot.getId(), ex);
            return false;
        });
    }

    /** Removes a player's role from the plot (whatever it was). Returns true on success. */
    public @NotNull CompletableFuture<Boolean> removeMember(@NotNull Plot plot, @NotNull UUID member) {
        return members.findByPlotAndMemberAsync(plot.getId(), member).thenCompose(opt -> {
            if (opt.isEmpty()) return CompletableFuture.completedFuture(true);
            return members.deleteAsync(opt.get().getId()).thenApply(v -> {
                var pm = membersByPlot.get(plot.getId());
                if (pm != null) pm.remove(member);
                return true;
            });
        }).exceptionally(ex -> {
            logger.error("Failed to remove member from plot {}", plot.getId(), ex);
            return false;
        });
    }

    /** Returns a snapshot of all cached plots (read-only). */
    public @NotNull Collection<Plot> getAllPlots() {
        return Collections.unmodifiableCollection(byId.values());
    }

    /**
     * Deletes every plot row of a given world, members and flags included. When it fails, nothing is deleted
     * and the plots stay known.
     */
    public @NotNull CompletableFuture<Integer> deletePlotsInWorld(@NotNull String worldName) {
        return plots.deleteInWorld(worldName).thenApply(purged -> {
            forgetPlotsInWorld(worldName);
            return purged;
        });
    }

    /** Drops the plots of a world whose rows are gone from the cache. */
    public void forgetPlotsInWorld(@NotNull String worldName) {
        byId.values().stream().filter(plot -> plot.getWorldName().equals(worldName)).toList()
                .forEach(this::uncachePlot);
    }

    // ── Merging ─────────────────────────────────────────────────────────────────

    /**
     * Returns the maximum merged-group size the player is allowed.
     * Reads {@code jexplots.merge.<n>} (highest matching) and
     * {@code jexplots.merge.unlimited}. Default is 1 (no merging).
     */
    public int getMergeLimit(@NotNull Player player) {
        if (player.hasPermission("jexplots.merge.unlimited")) return Integer.MAX_VALUE;
        int max = 1;
        for (var info : player.getEffectivePermissions()) {
            var perm = info.getPermission();
            if (info.getValue() && perm.startsWith("jexplots.merge.")) {
                try {
                    int n = Integer.parseInt(perm.substring("jexplots.merge.".length()));
                    if (n > max) max = n;
                } catch (NumberFormatException ignored) {
                    // Not a numeric permission suffix - skip
                }
            }
        }
        return max;
    }

    /** Returns all plots sharing the given plot's merge group, including itself. */
    public @NotNull List<Plot> getMergeGroup(@NotNull Plot plot) {
        var group = plot.getMergedGroupIdString();
        if (group == null) return List.of(plot);
        var list = new ArrayList<Plot>();
        for (var p : byId.values()) {
            if (group.equals(p.getMergedGroupIdString())) list.add(p);
        }
        return list;
    }

    /**
     * Returns the plot adjacent to {@code plot} in the given facing direction,
     * or empty if no plot is claimed in that cell.
     */
    public @NotNull Optional<Plot> getNeighbor(@NotNull Plot plot, @NotNull BlockFace facing) {
        return switch (facing) {
            case NORTH -> getPlot(plot.getWorldName(), plot.getGridX(), plot.getGridZ() - 1);
            case SOUTH -> getPlot(plot.getWorldName(), plot.getGridX(), plot.getGridZ() + 1);
            case EAST  -> getPlot(plot.getWorldName(), plot.getGridX() + 1, plot.getGridZ());
            case WEST  -> getPlot(plot.getWorldName(), plot.getGridX() - 1, plot.getGridZ());
            default -> Optional.empty();
        };
    }

    /**
     * Result of a merge attempt - either {@code OK} or one of the typed
     * failure reasons so the handler can render a specific error message.
     */
    public enum MergeResult { OK, NO_NEIGHBOR, DIFFERENT_OWNER, LIMIT_REACHED, NOT_ADJACENT, FAILED }

    /**
     * Merges {@code plot} with the plot adjacent in {@code facing}. Both plots
     * must be owned by {@code actor} (or actor must hold bypass) and the
     * combined merge group size must be within actor's permission cap.
     */
    public @NotNull CompletableFuture<MergeResult> merge(@NotNull Player actor,
                                                          @NotNull Plot plot,
                                                          @NotNull BlockFace facing) {
        var neighbor = getNeighbor(plot, facing).orElse(null);
        if (neighbor == null) return CompletableFuture.completedFuture(MergeResult.NO_NEIGHBOR);
        if (!PlotMergeOps.areAdjacent(plot, neighbor)) {
            return CompletableFuture.completedFuture(MergeResult.NOT_ADJACENT);
        }
        var bypass = actor.hasPermission(BYPASS_PERM);
        if (!bypass && (!plot.isOwner(actor.getUniqueId()) || !neighbor.isOwner(actor.getUniqueId()))) {
            return CompletableFuture.completedFuture(MergeResult.DIFFERENT_OWNER);
        }
        var groupA = getMergeGroup(plot);
        var groupB = getMergeGroup(neighbor);
        var alreadyMerged = plot.getMergedGroupIdString() != null
                && plot.getMergedGroupIdString().equals(neighbor.getMergedGroupIdString());
        var combined = alreadyMerged ? groupA.size() : groupA.size() + groupB.size();
        if (combined > getMergeLimit(actor)) {
            return CompletableFuture.completedFuture(MergeResult.LIMIT_REACHED);
        }

        var groupId = resolveMergeGroupId(plot, neighbor);
        var chain = buildMergeUpdateChain(groupA, groupB, groupId);

        return chain.thenApply(v -> {
            if (alreadyMerged) {
                applyMergeVisuals(plot, List.of(plot), List.of(neighbor));
            } else {
                applyMergeVisuals(plot, groupA, groupB);
            }
            logger.info("Player {} merged plots {} ↔ {}", actor.getName(),
                    coordOf(plot), coordOf(neighbor));
            return MergeResult.OK;
        }).exceptionally(ex -> {
            logger.error("Merge failed for {}", actor.getName(), ex);
            return MergeResult.FAILED;
        });
    }

    private @NotNull UUID resolveMergeGroupId(@NotNull Plot plot, @NotNull Plot neighbor) {
        if (plot.getMergedGroupIdString() != null) return plot.getMergedGroupId();
        if (neighbor.getMergedGroupIdString() != null) return neighbor.getMergedGroupId();
        return UUID.randomUUID();
    }

    private @NotNull CompletableFuture<Void> buildMergeUpdateChain(
            @NotNull List<Plot> groupA, @NotNull List<Plot> groupB, @NotNull UUID groupId) {
        var toUpdate = new ArrayList<Plot>();
        for (var p : groupA) {
            if (!groupId.toString().equals(p.getMergedGroupIdString())) toUpdate.add(p);
        }
        for (var p : groupB) {
            if (!groupId.toString().equals(p.getMergedGroupIdString())) toUpdate.add(p);
        }
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        for (var p : toUpdate) {
            p.setMergedGroupId(groupId);
            chain = chain.thenCompose(v -> savePlot(p).thenApply(x -> null));
        }
        return chain;
    }

    /** Opens every road between the two sides, as two rows of plots can meet along more than one. */
    private void applyMergeVisuals(@NotNull Plot plot, @NotNull List<Plot> groupA, @NotNull List<Plot> groupB) {
        var bukkitWorld = Bukkit.getWorld(plot.getWorldName());
        var mvWorld = worldFactory.getCachedWorld(plot.getWorldName()).orElse(null);
        if (bukkitWorld == null || mvWorld == null) return;
        int plotSize = worldFactory.effectivePlotSize(mvWorld);
        int roadWidth = worldFactory.effectiveRoadWidth(mvWorld);
        paint(bukkitWorld, plot, edits -> groupA.forEach(one -> groupB.forEach(other ->
                PlotMergeOps.applyMerge(edits, one, other, plotSize, roadWidth, worldFactory.plotConfig()))));
    }

    /**
     * Removes {@code plot} from its merge group. Restores the road slice +
     * walls between {@code plot} and each adjacent plot that was in the
     * same group. No-op if the plot wasn't merged.
     */
    public @NotNull CompletableFuture<Boolean> unmerge(@NotNull Plot plot) {
        var groupId = plot.getMergedGroupIdString();
        if (groupId == null) return CompletableFuture.completedFuture(true);

        var others = collectAdjacentGroupMembers(plot, groupId);

        plot.setMergedGroupId(null);
        return savePlot(plot).thenApply(v -> {
            clearSoloGroupIfNeeded(groupId);
            applyUnmergeVisuals(plot, others);
            return true;
        }).exceptionally(ex -> {
            logger.error("Unmerge failed for plot {}", plot.getId(), ex);
            return false;
        });
    }

    private @NotNull List<Plot> collectAdjacentGroupMembers(@NotNull Plot plot, @NotNull String groupId) {
        var others = new ArrayList<Plot>();
        for (var p : byId.values()) {
            if (p != plot && groupId.equals(p.getMergedGroupIdString())
                    && PlotMergeOps.areAdjacent(plot, p)) {
                others.add(p);
            }
        }
        return others;
    }

    private void clearSoloGroupIfNeeded(@NotNull String groupId) {
        var remaining = new ArrayList<Plot>();
        for (var p : byId.values()) {
            if (groupId.equals(p.getMergedGroupIdString())) remaining.add(p);
        }
        if (remaining.size() == 1) {
            var solo = remaining.get(0);
            solo.setMergedGroupId(null);
            savePlot(solo).exceptionally(ex -> {
                logger.error("Could not clear the merge group of plot {}", solo.getId(), ex);
                return null;
            });
        }
    }

    private void applyUnmergeVisuals(@NotNull Plot plot, @NotNull List<Plot> others) {
        var bukkitWorld = Bukkit.getWorld(plot.getWorldName());
        var mvWorld = worldFactory.getCachedWorld(plot.getWorldName()).orElse(null);
        if (bukkitWorld == null || mvWorld == null) return;
        int plotSize = worldFactory.effectivePlotSize(mvWorld);
        int roadWidth = worldFactory.effectiveRoadWidth(mvWorld);
        paint(bukkitWorld, plot, edits -> {
            for (var other : others) {
                PlotMergeOps.applyUnmerge(edits, plot, other,
                        plotSize, roadWidth, worldFactory.plotConfig(),
                        effectiveClaimedWall(other));
            }
        });
    }

    private static @NotNull String coordOf(@NotNull Plot p) {
        return p.getWorldName() + ":" + p.getGridX() + "," + p.getGridZ();
    }
}
