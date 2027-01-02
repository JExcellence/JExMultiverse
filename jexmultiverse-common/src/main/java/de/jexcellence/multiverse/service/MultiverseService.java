package de.jexcellence.multiverse.service;

import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.jexplatform.scheduler.PlatformScheduler;
import de.jexcellence.jexplatform.server.ServerDetector;
import de.jexcellence.jexplatform.server.ServerType;
import de.jexcellence.multiverse.api.MVWorldSnapshot;
import de.jexcellence.multiverse.api.MVWorldType;
import de.jexcellence.multiverse.api.MultiverseProvider;
import de.jexcellence.multiverse.api.PlotBounds;
import de.jexcellence.multiverse.api.PlotCoord;
import de.jexcellence.multiverse.api.PlotOwnership;
import de.jexcellence.multiverse.api.BuildLockInteractionMode;
import de.jexcellence.multiverse.api.event.MVGlobalSpawnChangedEvent;
import de.jexcellence.multiverse.api.event.MVSpawnChangedEvent;
import de.jexcellence.multiverse.api.event.MVWorldCloneEvent;
import de.jexcellence.multiverse.api.event.MVWorldClonedEvent;
import de.jexcellence.multiverse.api.event.MVWorldCreateEvent;
import de.jexcellence.multiverse.api.event.MVWorldCreatedEvent;
import de.jexcellence.multiverse.api.event.MVWorldDeleteEvent;
import de.jexcellence.multiverse.api.event.MVWorldDeletedEvent;
import de.jexcellence.multiverse.api.event.MVWorldResetCompletedEvent;
import de.jexcellence.multiverse.api.event.MVWorldResetEvent;
import de.jexcellence.multiverse.api.event.MVWorldUpdatedEvent;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.database.repository.MVWorldRepository;
import de.jexcellence.multiverse.event.EventDispatch;
import de.jexcellence.multiverse.factory.BukkitYmlWriter;
import de.jexcellence.multiverse.factory.WorldFactory;
import de.jexcellence.multiverse.generator.GeneratorRegistry;
import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.nbt.LevelDatBuilder;
import de.jexcellence.multiverse.spi.RuntimeWorldLoader;
import de.jexcellence.multiverse.spi.RuntimeWorldLoaderResolver;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;

/**
 * Unified multiverse service implementing both internal operations and the
 * public {@link MultiverseProvider} API. Delegates world lifecycle to
 * {@link WorldFactory} and persistence to {@link MVWorldRepository}.
 *
 * <p>This class is edition-aware: the injected {@link MultiverseEdition}
 * controls world limits and available generation types.
 *
 * @author JExcellence
 * @since 3.0.0
 */
public class MultiverseService implements MultiverseProvider {

    private final MultiverseEdition edition;
    private final MVWorldRepository repository;
    private final WorldFactory worldFactory;
    private final JExLogger logger;
    private final JavaPlugin plugin;
    private final PlatformScheduler scheduler;

    /** Per-session build-mode toggle, shared by the command + the protection listener. */
    private final BuildModeService buildMode = new BuildModeService();

    /** Late-bound: PlotService is wired after both services are constructed. */
    private @Nullable PlotService plotService;

    /** Late-bound like the plot service, which it needs. */
    private @Nullable PlotGridSurvey gridSurvey;

    /**
     * Set once the runtime loader has logged a failure for the current
     * session. Subsequent per-world failures are demoted to {@code debug}
     * to keep the log clean - the operator already knows runtime load
     * doesn't work on this server build.
     */
    private volatile boolean runtimeLoadFailureLogged;

    /**
     * Completes once the persisted worlds have been loaded at boot. The provider is
     * registered before that load finishes, so API calls that create, clone or delete
     * worlds wait on it; otherwise a sister plugin's {@code ensureWorld} races the boot
     * load and tries to create a world that is about to be loaded from its row.
     */
    private final CompletableFuture<Void> ready = new CompletableFuture<>();

    public MultiverseService(@NotNull MultiverseEdition edition,
                             @NotNull MVWorldRepository repository,
                             @NotNull WorldFactory worldFactory,
                             @NotNull JExLogger logger,
                             @NotNull JavaPlugin plugin,
                             @NotNull PlatformScheduler scheduler) {
        this.edition = edition;
        this.repository = repository;
        this.worldFactory = worldFactory;
        this.logger = logger;
        this.plugin = plugin;
        this.scheduler = scheduler;
    }

    /**
     * Marks the boot-time world load as finished and releases API calls waiting on it.
     * Idempotent.
     */
    public void markReady() {
        ready.complete(null);
    }

    // ── Edition queries ─────────────────────────────────────────────────────────

    /**
     * Returns whether the current edition is premium.
     */
    public boolean isPremium() {
        return edition.isPremium();
    }

    /**
     * Returns the maximum number of worlds allowed, or {@code -1} for unlimited.
     */
    public int getMaxWorlds() {
        return edition.maxWorlds();
    }

    /**
     * Returns the world types available in the current edition.
     */
    public @NotNull List<MVWorldType> getAvailableWorldTypes() {
        return edition.availableTypes();
    }

    /**
     * Checks whether a world type is available in the current edition.
     */
    public boolean isWorldTypeAvailable(@NotNull MVWorldType type) {
        return edition.availableTypes().contains(type);
    }

    /**
     * Checks whether a world type can actually be created on the running platform,
     * independently of the edition.
     *
     * <p>Folia patches {@code CraftServer#createWorld} to throw, so worlds are built
     * through the NMS runtime loader instead. That loader has no generator plumbing
     * and always declares the void generator, which means a {@link MVWorldType#PLOT}
     * world created there would generate as void. Such requests are refused rather
     * than silently degraded.
     *
     * @param type the world generation type
     * @return {@code true} if the type can be created on this platform
     */
    public boolean isTypeSupportedOnPlatform(@NotNull MVWorldType type) {
        return type != MVWorldType.PLOT
                || !(ServerDetector.detect() instanceof ServerType.Folia);
    }

    // ── World CRUD ──────────────────────────────────────────────────────────────

    /**
     * Creates a new managed world. The Bukkit world is created on the main thread,
     * then persisted asynchronously.
     *
     * @param name        the world name
     * @param environment the world environment
     * @param type        the world generation type
     * @return a future containing the created world, or empty on failure
     */
    public @NotNull CompletableFuture<Optional<MVWorld>> createWorld(@NotNull String name,
                                                                     World.@NotNull Environment environment,
                                                                     @NotNull MVWorldType type) {
        return createWorld(name, environment, type, null, null, null);
    }

    /**
     * Creates a managed world with per-world plot size and road width overrides.
     * Delegates to the full overload with {@code schematicName = null}.
     *
     * @param name              world identifier
     * @param environment       world environment
     * @param type              generation type
     * @param plotSizeOverride  per-world plot size (PLOT only), or {@code null}
     * @param roadWidthOverride per-world road width (PLOT only), or {@code null}
     * @return a future containing the created world, or empty on failure
     */
    public @NotNull CompletableFuture<Optional<MVWorld>> createWorld(@NotNull String name,
                                                                     World.@NotNull Environment environment,
                                                                     @NotNull MVWorldType type,
                                                                     @Nullable Integer plotSizeOverride,
                                                                     @Nullable Integer roadWidthOverride) {
        return createWorld(name, environment, type, plotSizeOverride, roadWidthOverride, null);
    }

    /**
     * Creates a managed world with per-world plot generation overrides + an
     * optional schematic. The override values are persisted on the entity so
     * subsequent server starts re-create the same generator.
     *
     * @param name              world identifier
     * @param environment       world environment
     * @param type              generation type
     * @param plotSizeOverride  per-world plot size (PLOT only), or {@code null}
     * @param roadWidthOverride per-world road width (PLOT only), or {@code null}
     * @param schematicName     per-world schematic file name without {@code .nbt}
     *                          extension (PLOT only), or {@code null}
     */
    public @NotNull CompletableFuture<Optional<MVWorld>> createWorld(@NotNull String name,
                                                                     World.@NotNull Environment environment,
                                                                     @NotNull MVWorldType type,
                                                                     @Nullable Integer plotSizeOverride,
                                                                     @Nullable Integer roadWidthOverride,
                                                                     @Nullable String schematicName) {
        return createOrOpenWorld(name, environment, type, plotSizeOverride, roadWidthOverride, schematicName, false);
    }

    /**
     * Like {@link #createWorld}, but with {@code takeOver} it opens an unmanaged world folder of that name instead of
     * refusing it.
     */
    private @NotNull CompletableFuture<Optional<MVWorld>> createOrOpenWorld(@NotNull String name,
                                                                            World.@NotNull Environment environment,
                                                                            @NotNull MVWorldType type,
                                                                            @Nullable Integer plotSizeOverride,
                                                                            @Nullable Integer roadWidthOverride,
                                                                            @Nullable String schematicName,
                                                                            boolean takeOver) {
        if (isAtWorldLimit()) {
            logger.warn("World limit reached ({}/{}), cannot create '{}'",
                    getWorldCount(), getMaxWorlds(), name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        if (!isWorldTypeAvailable(type)) {
            logger.warn("World type '{}' not available in current edition", type);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        if (worldFactory.getCachedWorld(name).isPresent()) {
            logger.warn("World '{}' already exists", name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        if (worldFactory.getKnownWorld(name).isEmpty() && !worldFactory.isNameAllowed(name)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        // Overrides only apply to PLOT worlds; clear them otherwise so the
        // entity faithfully represents how the world was generated. Non-PLOT
        // worlds (hub/spawn builds) paste the schematic once at spawn after
        // creation, instead of per-plot via the generator. A PLOT world always
        // stores its grid, so a later change of config.yml cannot move its plots. Numbers
        // that config.yml holds for this very world win, as they do at every start.
        final boolean isPlot = type == MVWorldType.PLOT;
        final var defaults = worldFactory.plotConfig();
        final var own = defaults.worldGrids().get(name);
        final var grid = own != null ? own : new PlotGrid(
                Objects.requireNonNullElse(plotSizeOverride, defaults.plotSize()),
                Objects.requireNonNullElse(roadWidthOverride, defaults.roadWidth()));
        if (isPlot && own != null && worldFactory.getKnownWorld(name).isEmpty()
                && ((plotSizeOverride != null && plotSizeOverride != own.plotSize())
                || (roadWidthOverride != null && roadWidthOverride != own.roadWidth()))) {
            logger.warn("World '{}' is not created with plot size {} and road width {}: plot-world.worlds in config.yml "
                            + "holds {} and {} for it", name, plotSizeOverride, roadWidthOverride, own.plotSize(), own.roadWidth());
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (isPlot && own != null) {
            logger.info("World '{}' uses plot size {} and road width {} from plot-world.worlds in config.yml",
                    name, own.plotSize(), own.roadWidth());
        }
        final CreationSpec spec = new CreationSpec(name, environment, type,
                isPlot ? grid.plotSize() : null,
                isPlot ? grid.roadWidth() : null,
                isPlot ? schematicName : null,
                isPlot ? null : schematicName);

        // Fired before anything is written to disk or the database, and marshalled to
        // the main thread when the caller is not on it. This is public API returning a
        // future, so another plugin may call it from its own async work - JExOneblock
        // does, from a ForkJoinPool worker, which is how this was found.
        return EventDispatch.fireCancellable(new MVWorldCreateEvent(name, environment, type),
                        scheduler)
                .thenCompose(cancelled -> {
                    if (Boolean.TRUE.equals(cancelled)) {
                        logger.debug("Creation of world '{}' cancelled by a listener", name);
                        return CompletableFuture.completedFuture(Optional.<MVWorld>empty());
                    }
                    return startCreation(spec, takeOver);
                });
    }

    /**
     * Parameters for a single world-creation request, with PLOT overrides
     * already resolved against {@code type} ({@code null} for non-PLOT worlds).
     */
    private record CreationSpec(@NotNull String name,
                                World.@NotNull Environment environment,
                                @NotNull MVWorldType type,
                                @Nullable Integer effectivePlotSize,
                                @Nullable Integer effectiveRoadWidth,
                                @Nullable String effectiveSchematic,
                                @Nullable String pasteSchematic) {

        private @NotNull CreationSpec withoutGrid() {
            return new CreationSpec(name, environment, type, null, null, effectiveSchematic, pasteSchematic);
        }
    }

    /**
     * Begins the actual creation, once no listener has objected.
     *
     * @param spec     what to build
     * @param takeOver whether a world folder without a row may be opened
     * @return a future completing with the created world
     */
    private @NotNull CompletableFuture<Optional<MVWorld>> startCreation(
            @NotNull final CreationSpec spec, final boolean takeOver) {
        // On Folia, Bukkit.createWorld throws UOE - route through the NMS-based
        // ensureViaNms path (same code path used by ensureWorld).
        if (ServerDetector.detect() instanceof ServerType.Folia) {
            return createViaFolia(spec);
        }

        var future = new CompletableFuture<Optional<MVWorld>>();
        openStoredOrCreate(spec, takeOver, future);
        return future.exceptionally(ex -> {
            logger.error("Failed to create world '{}'", spec.name(), ex);
            return Optional.empty();
        });
    }

    /**
     * Folia world creation via the NMS factory. PLOT overrides aren't yet
     * plumbed through the NMS factory; they're dropped here with a warning and
     * the world is created with the type's default generator.
     */
    private @NotNull CompletableFuture<Optional<MVWorld>> createViaFolia(@NotNull CreationSpec spec) {
        // PLOT is rejected inside ensureViaNms - see the guard there. Schematics are
        // silently unsupported on this path, so warn rather than pretend they applied.
        if (spec.effectiveSchematic() != null) {
            logger.warn("[worlds] schematic '{}' is not supported on the Folia creation path - creating '{}' without it",
                    spec.effectiveSchematic(), spec.name());
        }
        return ensureViaNms(spec.name(), spec.environment(), spec.type()).thenCompose(snapOpt -> {
            if (snapOpt.isEmpty()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            // Re-hydrate from cache (ensureViaNms persists via adoptLoadedWorld)
            return CompletableFuture.completedFuture(worldFactory.getCachedWorld(spec.name()));
        });
    }

    /**
     * Opens the world as its row describes it when there is one, for example because it was unloaded or did not
     * load at startup. Only a world without a row is new.
     */
    private void openStoredOrCreate(@NotNull CreationSpec spec, boolean takeOver,
                                    @NotNull CompletableFuture<Optional<MVWorld>> future) {
        repository.findByIdentifierAsync(spec.name()).thenAccept(row -> scheduler.runSync(() -> {
            if (row.isEmpty()) {
                openNew(spec, takeOver, future);
                return;
            }
            openRow(row.get()).whenComplete((opened, failure) -> {
                if (failure != null) {
                    future.completeExceptionally(failure);
                } else {
                    future.complete(opened.map(world -> row.get()));
                }
            });
        })).exceptionally(ex -> {
            future.completeExceptionally(ex);
            return null;
        });
    }

    /**
     * Opens a managed world that is not loaded, as its row describes it.
     *
     * @param identifier the world name
     * @return a future completing on the main / global region thread with the world, or empty when it did not open
     */
    public @NotNull CompletableFuture<Optional<World>> openStoredWorld(@NotNull String identifier) {
        var result = new CompletableFuture<Optional<World>>();
        repository.findByIdentifierAsync(identifier).thenAccept(row -> scheduler.runSync(() -> row
                .map(this::openRow)
                .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()))
                .whenComplete((opened, failure) -> {
                    if (failure != null) {
                        result.completeExceptionally(failure);
                    } else {
                        result.complete(opened);
                    }
                }))).exceptionally(ex -> {
                    result.completeExceptionally(ex);
                    return null;
                });
        return result;
    }

    /**
     * Opens a world without a row. A folder that is already there holds another world's land: it is refused, or taken
     * over with the grid its own chunks show. Call on the main / global region thread.
     */
    private void openNew(@NotNull CreationSpec spec, boolean takeOver,
                         @NotNull CompletableFuture<Optional<MVWorld>> future) {
        try {
            if (!worldFactory.isOnDisk(spec.name())) {
                worldFactory.retireLeftovers(spec.name());
                openAndPersist(spec, future);
                return;
            }
            if (!takeOver) {
                logger.warn("World '{}' is not created because {} already holds a world. Use '/mv import {}' to open it, "
                        + "or move the folder away", spec.name(), worldFactory.resolveWorldFolder(spec.name()), spec.name());
                future.complete(Optional.empty());
                return;
            }
            worldFactory.retireLeftovers(spec.name());
            openAndPersist(hasOwnGrid(spec.name()) ? spec : spec.withoutGrid(), future);
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
        }
    }

    /** Whether config.yml holds the grid of this very world. */
    private boolean hasOwnGrid(@NotNull String name) {
        return worldFactory.plotConfig().worldGrids().containsKey(name);
    }

    /** Reads the grid of a plot world that was taken over from its chunks. Other worlds are left alone. */
    private @NotNull CompletableFuture<Void> surveyGrid(@NotNull MVWorld world) {
        boolean known = world.getPlotSizeOverride() != null && world.getRoadWidthOverride() != null;
        return gridSurvey == null || world.getType() != MVWorldType.PLOT || known
                ? CompletableFuture.completedFuture(null) : gridSurvey.storeMissingGrid(world);
    }

    /**
     * Builds the Bukkit world, pastes the optional spawn schematic, then adopts or persists the row.
     * Must run on the main / global region thread.
     */
    private void openAndPersist(@NotNull CreationSpec spec,
                                @NotNull CompletableFuture<Optional<MVWorld>> future) {
        var opened = worldFactory.createBukkitWorld(spec.name(), spec.environment(), spec.type(),
                spec.effectivePlotSize(), spec.effectiveRoadWidth(), spec.effectiveSchematic());
        if (opened == null) {
            future.complete(Optional.empty());
            return;
        }
        var spawn = worldFactory.getDefaultSpawnForType(opened, spec.type());
        if (spec.pasteSchematic() != null && !spec.pasteSchematic().isBlank()) {
            pasteSchematicAtSpawn(opened, spawn, spec.pasteSchematic());
        }
        persistCreated(spec, spawn, future);
    }

    /**
     * Stores a freshly opened world. The row may already exist (e.g. the server's main world persisted
     * on a prior run, not yet in the in-memory cache). Adopt it instead of inserting a duplicate, which
     * would violate the world_name unique constraint.
     */
    private void persistCreated(@NotNull CreationSpec spec, @NotNull Location spawn,
                                @NotNull CompletableFuture<Optional<MVWorld>> future) {
        repository.findByIdentifierAsync(spec.name())
                .thenAccept(existing -> adoptOrPersistWorld(spec, spawn, existing, future))
                .exceptionally(ex -> {
                    logger.error("Failed to look up world '{}' before persist", spec.name(), ex);
                    future.complete(Optional.empty());
                    return null;
                });
    }

    /**
     * Adopts an already-persisted row when present, otherwise builds and saves
     * a new {@link MVWorld}. Completes {@code future} with the resulting world.
     */
    private void adoptOrPersistWorld(@NotNull CreationSpec spec,
                                     @NotNull Location spawn,
                                     @NotNull Optional<MVWorld> existing,
                                     @NotNull CompletableFuture<Optional<MVWorld>> future) {
        if (existing.isPresent()) {
            var adopted = existing.get();
            worldFactory.cacheWorld(adopted);
            logger.info("World '{}' already persisted - adopted existing row", spec.name());
            future.complete(Optional.of(adopted));
            return;
        }
        var mvWorld = MVWorld.builder()
                .identifier(spec.name())
                .type(spec.type())
                .environment(spec.environment())
                .spawnLocation(spawn)
                .globalizedSpawn(false)
                .pvpEnabled(true)
                .plotSizeOverride(spec.effectivePlotSize())
                .roadWidthOverride(spec.effectiveRoadWidth())
                .schematicName(spec.type() == MVWorldType.PLOT ? spec.effectiveSchematic() : spec.pasteSchematic())
                .build();
        repository.saveWorld(mvWorld).thenCompose(saved -> {
            worldFactory.cacheWorld(saved);
            return surveyGrid(saved).thenRun(() -> {
                logger.info("Created and persisted world '{}'", spec.name());
                EventDispatch.fire(new MVWorldCreatedEvent(saved.toSnapshot()), scheduler);
                future.complete(Optional.of(saved));
            });
        }).exceptionally(ex -> {
            logger.error("Failed to persist world '{}'", spec.name(), ex);
            future.complete(Optional.empty());
            return null;
        });
    }

    /**
     * Pastes a one-shot schematic at the spawn of a freshly created non-PLOT
     * world (hub/spawn builds). Must run on the main thread - it is called from
     * inside the world-creation scheduler task. A missing schematic is logged
     * and skipped; the world is still created, just empty.
     *
     * <p>Note: {@code .schem}/{@code .schematic} files require WorldEdit or FAWE
     * to load. Without them only Bukkit-native {@code .nbt} structures resolve.
     */
    private void pasteSchematicAtSpawn(@NotNull World world,
                                       @NotNull Location spawn,
                                       @NotNull String schematicName) {
        var schematics = worldFactory.schematics();
        var loaded = schematics.load(schematicName);
        if (loaded.isEmpty()) {
            logger.warn("[worlds] schematic '{}' not found in {} - created '{}' without a build (.schem needs WorldEdit/FAWE; only .nbt loads otherwise)",
                    schematicName, schematics.directory().getAbsolutePath(), world.getName());
            return;
        }
        int x = spawn.getBlockX();
        int y = spawn.getBlockY();
        int z = spawn.getBlockZ();
        loaded.get().place(world, x, y, z);
        logger.info("[worlds] pasted schematic '{}' at {}/{}/{} in '{}'",
                schematicName, x, y, z, world.getName());
    }

    /**
     * Deletes a managed world: unloads from Bukkit, removes from database, and
     * deletes files from disk. A world the server does not unload keeps everything.
     *
     * @param identifier the world name
     * @return a future containing {@code true} if deletion succeeded
     */
    @Override
    public @NotNull CompletableFuture<Boolean> deleteWorld(@NotNull String identifier) {
        return ready.thenCompose(v -> deleteWorldNow(identifier));
    }

    private @NotNull CompletableFuture<Boolean> deleteWorldNow(@NotNull String identifier) {
        // ORDER MATTERS: nothing is removed before the server has unloaded the world, because
        // it can refuse: always for the main world, and when players or a plugin hold it.
        //   1. Unload the Bukkit world on the main thread and rename its folder. A server
        //      that stops here finds the row at the next start and names the folder back.
        //   2. Delete the plot rows and the MVWorld row in one transaction. When that
        //      fails, the world is opened again as it was.
        //   3. THEN walk the renamed folder and delete the files.
        // Snapshot up front: by the time the post-event fires the row is gone, and a
        // listener still wants to know what was deleted. Also the last point at which
        // a listener can veto, before plots cascade.
        final var snapshot = worldFactory.getKnownWorld(identifier).map(MVWorld::toSnapshot).orElse(null);
        if (snapshot == null) {
            return startDeletion(identifier, null);
        }
        return EventDispatch.fireCancellable(new MVWorldDeleteEvent(snapshot), scheduler)
                .thenCompose(cancelled -> {
                    if (Boolean.TRUE.equals(cancelled)) {
                        logger.debug("Deletion of world '{}' cancelled by a listener", identifier);
                        return CompletableFuture.completedFuture(false);
                    }
                    return startDeletion(identifier, snapshot);
                });
    }

    /**
     * Performs the deletion, once no listener has objected.
     *
     * @param identifier the world name
     * @param snapshot   what the world looked like, for the post-event; {@code null}
     *                   when the world was not in the cache to begin with
     * @return a future containing {@code true} if deletion succeeded
     */
    private @NotNull CompletableFuture<Boolean> startDeletion(
            @NotNull final String identifier,
            @Nullable final MVWorldSnapshot snapshot) {
        final boolean wasOpen = worldFactory.isWorldLoaded(identifier);
        return unloadForRemoval(identifier)
                .thenCompose(folder -> folder.isEmpty()
                        ? CompletableFuture.completedFuture(false)
                        : deleteUnloaded(identifier, snapshot, folder.get()))
                .exceptionallyCompose(ex -> {
                    logger.error("Failed to delete world '{}': {}", identifier, rootMessage(ex));
                    return wasOpen ? reopen(identifier) : CompletableFuture.completedFuture(false);
                });
    }

    private @NotNull CompletableFuture<Boolean> deleteUnloaded(@NotNull String identifier,
                                                               @Nullable MVWorldSnapshot snapshot,
                                                               @NotNull Path folder) {
        return worldFactory.moveAsideForDeletion(folder)
                .thenCompose(v -> repository.deleteWithPlots(identifier))
                .exceptionallyCompose(ex -> worldFactory.putBackDeleted(folder)
                        .thenCompose(v -> CompletableFuture.failedFuture(ex)))
                .thenCompose(plots -> {
                    if (plotService != null) {
                        plotService.forgetPlotsInWorld(identifier);
                    }
                    worldFactory.invalidateCache(identifier);
                    return worldFactory.deleteWorldFiles(identifier, folder);
                })
                .thenApply(filesDeleted -> {
                    if (Boolean.TRUE.equals(filesDeleted)) {
                        logger.info("Deleted world '{}' (db + bukkit + files)", identifier);
                        if (snapshot != null) {
                            EventDispatch.fire(new MVWorldDeletedEvent(snapshot), scheduler);
                        }
                    }
                    return Boolean.TRUE.equals(filesDeleted);
                });
    }

    /**
     * Resolves and checks the world's folder and unloads the world, on the main / global
     * region thread. The folder is resolved before the unload, while the loaded world can
     * still report exactly where it lives. Saves, because a failed deletion opens the world again.
     *
     * <p>Unload events are not fired: deleting and resetting are announced, and can be
     * vetoed, through their own events.
     *
     * @param identifier the world identifier
     * @return a future with the folder to delete, or empty when the folder is not the world's or the
     *         world would not unload
     */
    private @NotNull CompletableFuture<Optional<Path>> unloadForRemoval(@NotNull String identifier) {
        var result = new CompletableFuture<Optional<Path>>();
        scheduler.runSync(() -> {
            try {
                var folder = worldFactory.resolveWorldFolder(identifier);
                if (!worldFactory.mayDelete(identifier, folder)) {
                    result.complete(Optional.empty());
                    return;
                }
                if (worldFactory.unloadWorld(identifier, true, false)) {
                    result.complete(Optional.of(folder));
                    return;
                }
                logger.warn("The server did not unload '{}' - nothing was deleted, its plots and settings are kept",
                        identifier);
                result.complete(Optional.empty());
            } catch (RuntimeException e) {
                result.completeExceptionally(e);
            }
        });
        return result;
    }

    /** Opens a world again that was unloaded for a removal that failed. Completes with {@code false}. */
    private @NotNull CompletableFuture<Boolean> reopen(@NotNull String identifier) {
        var done = new CompletableFuture<Boolean>();
        scheduler.runSync(() -> worldFactory.getKnownWorld(identifier)
                .map(worldFactory::loadWorld)
                .orElseGet(() -> CompletableFuture.completedFuture(Optional.empty()))
                .whenComplete((opened, failure) -> done.complete(false)));
        return done;
    }

    /**
     * Hook for cascade-deleting plot rows when a world is reset. Wired up
     * post-construction by {@link #attachPlotService(PlotService)}; called
     * after the world is unloaded.
     */
    private @NotNull CompletableFuture<Integer> cascadeDeletePlots(@NotNull String worldIdentifier) {
        if (plotService == null) return CompletableFuture.completedFuture(0);
        return plotService.deletePlotsInWorld(worldIdentifier);
    }

    // ── Reset ───────────────────────────────────────────────────────────────────

    /**
     * Regenerates a managed world in place, keeping its identity.
     *
     * <p>The database row survives with all of its settings, so the world keeps its
     * identifier, spawn, PvP flag, enter permission and generation overrides. Only
     * the terrain is destroyed. That is the whole point of reset as distinct from
     * delete-then-create, and consumers of {@code MVWorldResetCompletedEvent} rely
     * on it.
     *
     * <p>For a {@code PLOT} world the plot rows are purged too, since every claim
     * would otherwise point at terrain that no longer exists.
     *
     * <p>Passing {@code newSeed} is currently advisory: the world is recreated
     * through the same generator path as the original, and Bukkit assigns a fresh
     * seed whenever the level data is gone. The flag is carried on the events so
     * consumers can distinguish intent.
     *
     * @param identifier the managed world identifier
     * @param newSeed    whether the caller intends a fresh seed
     * @return a future completing with {@code true} if the world was regenerated
     */
    @Override
    public @NotNull CompletableFuture<Boolean> resetWorld(@NotNull String identifier, boolean newSeed) {
        var cached = worldFactory.getCachedWorld(identifier);
        if (cached.isEmpty()) {
            logger.warn("Cannot reset '{}': not a managed world", identifier);
            return CompletableFuture.completedFuture(false);
        }
        final var mvWorld = cached.get();

        return EventDispatch.fireCancellable(
                        new MVWorldResetEvent(mvWorld.toSnapshot(), newSeed), scheduler)
                .thenCompose(cancelled -> {
                    if (Boolean.TRUE.equals(cancelled)) {
                        logger.debug("Reset of world '{}' cancelled by a listener", identifier);
                        return CompletableFuture.completedFuture(false);
                    }
                    return startReset(mvWorld, identifier, newSeed);
                });
    }

    /**
     * Performs the reset, once no listener has objected.
     */
    private @NotNull CompletableFuture<Boolean> startReset(@NotNull final MVWorld mvWorld,
                                                           @NotNull final String identifier,
                                                           final boolean newSeed) {
        logger.info("Resetting world '{}' (newSeed={})", identifier, newSeed);
        return unloadForRemoval(identifier)
                .thenCompose(folder -> folder.isEmpty()
                        ? CompletableFuture.completedFuture(false)
                        : worldFactory.moveAside(folder.get())
                                .thenCompose(v -> purgeOrPutBack(identifier, folder.get()))
                                .thenCompose(plotsPurged -> regenerate(mvWorld, newSeed, plotsPurged)))
                .exceptionallyCompose(ex -> {
                    logger.error("Failed to reset world '{}': {}", identifier, rootMessage(ex));
                    return reopen(identifier);
                });
    }

    /**
     * Deletes the plots of a reset world. When that fails, its old folder comes back: now, or at the next start when
     * it cannot be moved now.
     */
    private @NotNull CompletableFuture<Integer> purgeOrPutBack(@NotNull String identifier, @NotNull Path folder) {
        return cascadeDeletePlots(identifier).exceptionallyCompose(ex -> worldFactory.markResetFailed(folder)
                .thenCompose(v -> worldFactory.putBack(folder))
                .thenCompose(v -> CompletableFuture.failedFuture(ex)));
    }

    /**
     * Finishes the resets that a stopped server broke off: their worlds have no folder, but the old one still lies
     * aside. Worlds whose deletion was broken off come back. Also removes old folders that were left over. Call once the plots are known.
     */
    public @NotNull CompletableFuture<Void> finishResets() {
        var done = new CompletableFuture<Void>();
        scheduler.runSync(() -> CompletableFuture.allOf(worldFactory.getKnownWorlds().stream()
                .map(world -> worldFactory.isResetUnfinished(world.getIdentifier())
                        || worldFactory.isDeletionUnfinished(world.getIdentifier())
                        ? openRow(world)
                        : worldFactory.deleteAside(world.getIdentifier()))
                .toArray(CompletableFuture[]::new)).whenComplete((v, failure) -> done.complete(null)));
        return done;
    }

    private @NotNull CompletableFuture<Optional<World>> takeBackReset(@NotNull MVWorld row) {
        logger.warn("The reset of world '{}' had failed - its old folder comes back", row.getIdentifier());
        return openAfter(worldFactory.putBack(worldFactory.resolveWorldFolder(row.getIdentifier())), row);
    }

    private @NotNull CompletableFuture<Optional<World>> takeBackDeletion(@NotNull MVWorld row) {
        logger.warn("The server stopped before world '{}' was deleted - it comes back with its plots. Delete it again "
                + "if it should go", row.getIdentifier());
        return openAfter(worldFactory.putBackDeleted(worldFactory.resolveWorldFolder(row.getIdentifier())), row);
    }

    private @NotNull CompletableFuture<Optional<World>> openAfter(@NotNull CompletableFuture<Void> folderIsBack,
                                                                  @NotNull MVWorld row) {
        var opened = new CompletableFuture<Optional<World>>();
        folderIsBack
                .thenRun(() -> scheduler.runSync(() -> worldFactory.loadWorld(row).whenComplete((world, failure) ->
                        opened.complete(failure == null ? world : Optional.empty()))))
                .exceptionally(ex -> {
                    logger.error("The old folder of world '{}' cannot be moved back: {}", row.getIdentifier(),
                            rootMessage(ex));
                    opened.complete(Optional.empty());
                    return null;
                });
        return opened;
    }

    private @NotNull CompletableFuture<Boolean> finishReset(@NotNull MVWorld world) {
        logger.info("The server stopped while world '{}' was reset - finishing the reset", world.getIdentifier());
        return cascadeDeletePlots(world.getIdentifier())
                .thenCompose(plotsPurged -> regenerate(world, false, plotsPurged))
                .exceptionally(ex -> {
                    logger.error("Failed to finish the reset of world '{}': {}", world.getIdentifier(), rootMessage(ex));
                    return false;
                });
    }

    /**
     * Opens a stored world. A reset that was broken off is finished first, one that failed is taken back, and so is a
     * deletion that was broken off. Call on the main / global region thread.
     */
    private @NotNull CompletableFuture<Optional<World>> openRow(@NotNull MVWorld row) {
        if (worldFactory.isDeletionUnfinished(row.getIdentifier())) {
            return takeBackDeletion(row);
        }
        if (worldFactory.isResetFailed(row.getIdentifier())) {
            return takeBackReset(row);
        }
        return worldFactory.isResetUnfinished(row.getIdentifier())
                ? finishReset(row).thenApply(done -> worldFactory.getBukkitWorld(row.getIdentifier()))
                : worldFactory.loadWorld(row);
    }

    /**
     * Recreates the Bukkit world for a reset and re-caches the surviving row.
     *
     * @param mvWorld     the surviving database row
     * @param newSeed     whether the caller intended a fresh seed
     * @param plotsPurged how many plot claims the reset removed
     * @return a future completing with {@code true} if the world came back
     */
    private @NotNull CompletableFuture<Boolean> regenerate(@NotNull MVWorld mvWorld,
                                                           boolean newSeed,
                                                           int plotsPurged) {
        var done = new CompletableFuture<Boolean>();
        scheduler.runSync(() -> {
            try {
                regenerateNow(mvWorld, newSeed, plotsPurged).whenComplete((back, failure) -> {
                    if (failure != null) {
                        done.completeExceptionally(failure);
                    } else {
                        done.complete(back);
                    }
                });
            } catch (RuntimeException e) {
                done.completeExceptionally(e);
            }
        });
        return done;
    }

    /** Call on the main / global region thread. */
    private @NotNull CompletableFuture<Boolean> regenerateNow(@NotNull MVWorld mvWorld, boolean newSeed,
                                                              int plotsPurged) {
        var world = worldFactory.createBukkitWorld(
                mvWorld.getIdentifier(), mvWorld.getEnvironment(), mvWorld.getType(),
                mvWorld.getPlotSizeOverride(), mvWorld.getRoadWidthOverride(),
                mvWorld.getSchematicName());
        if (world == null) {
            logger.error("Reset of '{}' wiped the world but failed to recreate it",
                    mvWorld.getIdentifier());
            return CompletableFuture.completedFuture(false);
        }
        worldFactory.cacheWorld(mvWorld);
        storeGridInUse(mvWorld);
        // The row survived the reset, so its gamerules, time, weather and
        // difficulty have to be reapplied to the freshly generated world.
        worldFactory.applyWorldSettings(world, mvWorld);
        var spawn = mvWorld.getSpawnLocation();
        if (spawn != null) {
            world.setSpawnLocation(spawn.getBlockX(), spawn.getBlockY(), spawn.getBlockZ());
        }
        logger.info("Reset world '{}' ({} plot(s) purged)", mvWorld.getIdentifier(), plotsPurged);
        Bukkit.getPluginManager().callEvent(
                new MVWorldResetCompletedEvent(mvWorld.toSnapshot(), newSeed, plotsPurged));
        return worldFactory.deleteAside(mvWorld.getIdentifier()).handle((v, failure) -> true);
    }

    /** A plot world without its own grid was just made with the one of config.yml, so that is its own now. */
    private void storeGridInUse(@NotNull MVWorld world) {
        if (world.getType() != MVWorldType.PLOT
                || (world.getPlotSizeOverride() != null && world.getRoadWidthOverride() != null)) {
            return;
        }
        var grid = new PlotGrid(worldFactory.effectivePlotSize(world), worldFactory.effectiveRoadWidth(world));
        worldFactory.useGrid(world, grid);
        repository.storePlotGrid(world.getIdentifier(), grid).exceptionally(ex -> {
            logger.error("Failed to store the grid of world '{}'", world.getIdentifier(), ex);
            return null;
        });
    }

    // ── Clone ───────────────────────────────────────────────────────────────────

    /**
     * Copies a managed world, terrain and settings, under a new identifier.
     *
     * <p>The clone inherits type, environment, spawn and generation overrides. It does
     * not inherit the global-spawn flag, because only one world may hold it, and it
     * does not inherit plot claims - a cloned {@code PLOT} world starts unclaimed.
     *
     * <p>The source may be unloaded, which is the recommended state for template worlds:
     * its row is read from the database and its folder is copied as it is on disk. A
     * loaded source is never copied while the server can still write to it; it is
     * unloaded with a save first and loaded again once the copy is done.
     *
     * @param source the world to copy
     * @param target the new identifier
     * @return a future completing with the clone's snapshot, or empty on failure
     */
    @Override
    public @NotNull CompletableFuture<Optional<MVWorldSnapshot>> cloneWorld(@NotNull String source,
                                                                            @NotNull String target) {
        return ready.thenCompose(v -> findWorldRow(source))
                .thenCompose(row -> {
                    if (row.isEmpty()) {
                        logger.warn("Cannot clone '{}': not a managed world", source);
                        return CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty());
                    }
                    return validateCloneTarget(row.get(), source, target);
                });
    }

    /**
     * Returns a world's row from the cache, or from the database when the world is not
     * loaded. Database hits are deliberately not cached: the cache holds loaded worlds.
     *
     * @param identifier the world identifier
     * @return a future with the row, or empty if there is none
     */
    private @NotNull CompletableFuture<Optional<MVWorld>> findWorldRow(@NotNull String identifier) {
        var cached = worldFactory.getCachedWorld(identifier);
        if (cached.isPresent()) {
            return CompletableFuture.completedFuture(cached);
        }
        return repository.findByIdentifierAsync(identifier);
    }

    /**
     * Refuses a clone onto an existing world or past the world limit, then asks
     * listeners before starting it.
     */
    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> validateCloneTarget(
            @NotNull MVWorld sourceWorld,
            @NotNull String source,
            @NotNull String target) {
        if (!worldFactory.isNameAllowed(target)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        var ownGrid = worldFactory.plotConfig().worldGrids().get(target);
        if (sourceWorld.getType() == MVWorldType.PLOT && ownGrid != null && !ownGrid.equals(new PlotGrid(
                worldFactory.effectivePlotSize(sourceWorld), worldFactory.effectiveRoadWidth(sourceWorld)))) {
            logger.warn("Cannot clone '{}' to '{}': plot-world.worlds.{} in config.yml holds other numbers than the copy "
                    + "would have", source, target, target);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return worldExists(target).thenCompose(exists -> {
            if (Boolean.TRUE.equals(exists) || Bukkit.getWorld(target) != null) {
                logger.warn("Cannot clone to '{}': a world with that name already exists", target);
                return CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty());
            }
            if (isAtWorldLimit()) {
                logger.warn("Cannot clone '{}': world limit reached ({}/{})",
                        source, getWorldCount(), getMaxWorlds());
                return CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty());
            }
            return EventDispatch.fireCancellable(
                            new MVWorldCloneEvent(sourceWorld.toSnapshot(), target), scheduler)
                    .thenCompose(cancelled -> {
                        if (Boolean.TRUE.equals(cancelled)) {
                            logger.debug("Clone of world '{}' cancelled by a listener", source);
                            return CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty());
                        }
                        return startClone(sourceWorld, source, target);
                    });
        });
    }

    /**
     * Where a clone copies from and to, and whether the source has to be loaded again
     * after the copy.
     */
    private record ClonePlan(@NotNull Path sourceFolder, @NotNull Path targetFolder, boolean reloadSource) {}

    /**
     * Performs the clone, once no listener has objected.
     */
    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> startClone(
            @NotNull final MVWorld sourceWorld,
            @NotNull final String source,
            @NotNull final String target) {
        var plan = new CompletableFuture<Optional<ClonePlan>>();
        scheduler.runSync(() -> {
            try {
                plan.complete(prepareClone(source, target));
            } catch (RuntimeException e) {
                plan.completeExceptionally(e);
            }
        });
        return plan
                .thenCompose(prepared -> prepared.isEmpty()
                        ? CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty())
                        : copyAndPersist(sourceWorld, target, prepared.get()))
                .exceptionally(ex -> {
                    logger.error("Failed to clone '{}' to '{}': {}", source, target, rootMessage(ex));
                    return Optional.empty();
                });
    }

    /**
     * Resolves both folders and takes a loaded source offline, on the main / global
     * region thread.
     *
     * <p>{@code World#save()} only schedules the writes on 26.x - the data files are
     * written later by the dimension IO worker - so copying right after it races the
     * save and can copy half-written files or lock them on Windows. Unloading with a save
     * closes the level instead, after which the folder is quiet.
     *
     * @param source the world to copy
     * @param target the clone's identifier
     * @return the plan, or empty when the source cannot be taken offline
     */
    private @NotNull Optional<ClonePlan> prepareClone(@NotNull String source, @NotNull String target) {
        worldFactory.retireLeftovers(target);
        var sourceFolder = worldFactory.resolveWorldFolder(source);
        var targetFolder = worldFactory.resolveWorldFolder(target);
        var live = Bukkit.getWorld(source);
        if (live == null) {
            return Optional.of(new ClonePlan(sourceFolder, targetFolder, false));
        }
        var players = live.getPlayers().size();
        if (players > 0) {
            logger.warn("Cannot clone '{}' while {} player(s) are in it - move them out or unload it first",
                    source, players);
            return Optional.empty();
        }
        if (!worldFactory.unloadWorld(source, true, false)) {
            logger.warn("Cannot clone '{}': the world would not unload for the copy", source);
            return Optional.empty();
        }
        return Optional.of(new ClonePlan(sourceFolder, targetFolder, true));
    }

    /**
     * Copies the folder, brings a temporarily unloaded source back, then persists and
     * loads the clone.
     */
    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> copyAndPersist(@NotNull MVWorld sourceWorld,
                                                                                 @NotNull String target,
                                                                                 @NotNull ClonePlan plan) {
        return worldFactory.copyWorldFiles(plan.sourceFolder(), plan.targetFolder())
                .handle((copied, ex) -> ex == null && Boolean.TRUE.equals(copied))
                .thenCompose(copied -> reloadCloneSource(sourceWorld, plan).thenApply(v -> copied))
                .thenCompose(copied -> Boolean.TRUE.equals(copied)
                        ? persistClone(sourceWorld, target, plan.targetFolder())
                        : CompletableFuture.completedFuture(Optional.<MVWorldSnapshot>empty()));
    }

    /**
     * Loads the source again if {@link #prepareClone(String, String)} unloaded it.
     */
    private @NotNull CompletableFuture<Void> reloadCloneSource(@NotNull MVWorld sourceWorld,
                                                               @NotNull ClonePlan plan) {
        if (!plan.reloadSource()) {
            return CompletableFuture.completedFuture(null);
        }
        var done = new CompletableFuture<Void>();
        scheduler.runSync(() -> {
            try {
                if (worldFactory.loadWorld(sourceWorld).join().isEmpty()) {
                    logger.warn("Clone source '{}' was unloaded for the copy and would not load again",
                            sourceWorld.getIdentifier());
                }
            } finally {
                done.complete(null);
            }
        });
        return done;
    }

    /**
     * Persists and loads a freshly copied world folder.
     *
     * @param sourceWorld    the world that was copied
     * @param target         the clone's identifier
     * @param expectedFolder the folder the files were copied into
     * @return a future completing with the clone's snapshot, or empty on failure
     */
    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> persistClone(@NotNull MVWorld sourceWorld,
                                                                               @NotNull String target,
                                                                               @NotNull Path expectedFolder) {
        var clone = MVWorld.builder()
                .identifier(target)
                .type(sourceWorld.getType())
                .environment(sourceWorld.getEnvironment())
                .spawnLocation(sourceWorld.getSpawnLocation())
                .globalizedSpawn(false)
                .pvpEnabled(sourceWorld.isPvpEnabled())
                .plotSizeOverride(sourceWorld.getPlotSizeOverride())
                .roadWidthOverride(sourceWorld.getRoadWidthOverride())
                .schematicName(sourceWorld.getSchematicName())
                .buildLocked(sourceWorld.isBuildLocked())
                .build();
        clone.setBuildLockInteractionMode(sourceWorld.getBuildLockInteractionMode());
        clone.setEnterPermission(sourceWorld.getEnterPermission());

        return repository.saveWorld(clone).thenCompose(persisted -> {
            var loaded = new CompletableFuture<Boolean>();
            scheduler.runSync(() -> loaded.complete(loadClone(sourceWorld, persisted, expectedFolder)));
            return loaded.thenCompose(ok -> {
                if (Boolean.TRUE.equals(ok)) {
                    return CompletableFuture.completedFuture(Optional.of(persisted.toSnapshot()));
                }
                return startDeletion(target, null).thenApply(cleaned -> Optional.<MVWorldSnapshot>empty());
            });
        });
    }

    /**
     * Loads the persisted clone from its copied folder and checks that the server really
     * opened that folder. Runs on the main / global region thread.
     *
     * @return {@code true} if the clone is loaded
     */
    private boolean loadClone(@NotNull MVWorld sourceWorld, @NotNull MVWorld persisted, @NotNull Path expectedFolder) {
        var target = persisted.getIdentifier();
        var world = worldFactory.loadWorld(persisted).join().orElse(null);
        if (world == null) {
            logger.error("Cloned files for '{}' but the world would not load - removing the copy", target);
            return false;
        }
        var actualFolder = world.getWorldPath().toAbsolutePath().normalize();
        if (!actualFolder.equals(expectedFolder)) {
            logger.error("Clone '{}' was loaded from {} but the files were copied to {}; the copy is unused",
                    target, actualFolder, expectedFolder);
        }
        logger.info("Cloned world '{}' to '{}'", sourceWorld.getIdentifier(), target);
        Bukkit.getPluginManager().callEvent(
                new MVWorldClonedEvent(sourceWorld.toSnapshot(), persisted.toSnapshot()));
        return true;
    }

    // ── Unload ──────────────────────────────────────────────────────────────────

    /**
     * Unloads a managed world without deleting it.
     *
     * <p>Players in the world are moved to the default world's spawn. The world folder
     * and database row both survive, so {@code /mv load} brings it back.
     *
     * @param identifier the managed world identifier
     * @param save       whether to save chunks before unloading
     * @return a future completing with {@code true} if the world was unloaded
     */
    @Override
    public @NotNull CompletableFuture<Boolean> unloadWorld(@NotNull String identifier, boolean save) {
        var result = new CompletableFuture<Boolean>();
        scheduler.runSync(() -> result.complete(worldFactory.unloadWorld(identifier, save)));
        return result;
    }

    /**
     * Retrieves a world from the cache or database.
     *
     * @param identifier the world name
     * @return a future containing the world, or empty if not found
     */
    public @NotNull CompletableFuture<Optional<MVWorld>> getWorldEntity(@NotNull String identifier) {
        var cached = worldFactory.getCachedWorld(identifier);
        if (cached.isPresent()) {
            return CompletableFuture.completedFuture(cached);
        }
        return repository.findByIdentifierAsync(identifier).thenApply(opt -> {
            opt.ifPresent(worldFactory::cacheWorld);
            return opt;
        });
    }

    /**
     * Returns all managed worlds, also those that are not open.
     */
    public @NotNull Collection<MVWorld> getAllWorldEntities() {
        return worldFactory.getKnownWorlds();
    }

    /**
     * Updates a world entity in the database and refreshes the cache.
     *
     * @param changes the world to update
     * @return a future containing the updated world
     */
    public @NotNull CompletableFuture<MVWorld> updateWorld(@NotNull MVWorld changes) {
        // Re-fetch a fresh entity by identifier and copy persisted fields onto
        // it, so we never hand Hibernate a stale/detached instance whose
        // session was closed (which can manifest as
        // "LogicalConnectionManagedImpl is closed" during transaction work).
        return repository.findByIdentifierAsync(changes.getIdentifier())
                .thenCompose(opt -> {
                    var target = opt.orElse(changes);
                    // spawnLocation is NOT NULL in the schema. Only overwrite
                    // when the editor actually carried a fresh value, otherwise
                    // keep whatever Hibernate just loaded - preserves DB state
                    // and prevents not-null constraint violations.
                    if (changes.getSpawnLocation() != null) {
                        target.setSpawnLocation(changes.getSpawnLocation());
                    }
                    target.setGlobalizedSpawn(changes.isGlobalizedSpawn());
                    target.setPvpEnabled(changes.isPvpEnabled());
                    target.setEnterPermission(changes.getEnterPermission());
                    // Build-lock state was missing here, so the editor's lock and
                    // interaction-mode toggles were silently discarded on save: the
                    // fresh entity kept its old values and was then re-cached over
                    // the edited one.
                    target.setBuildLocked(changes.isBuildLocked());
                    target.setBuildLockInteractionMode(changes.getBuildLockInteractionMode());
                    // Per-world runtime settings. Same reasoning as the build-lock
                    // fields above: anything the editor can change has to be copied
                    // here or it silently reverts on save.
                    target.setGameRules(changes.getGameRules());
                    target.setFixedTime(changes.getFixedTime());
                    target.setWeatherLocked(changes.isWeatherLocked());
                    target.setWeatherType(changes.getWeatherType());
                    target.setDifficulty(changes.getDifficulty());
                    target.setKeepSpawnLoaded(changes.isKeepSpawnLoaded());
                    return repository.saveWorld(target);
                })
                .thenApply(saved -> {
                    worldFactory.cacheWorld(saved);
                    logger.debug("Updated world '{}'", saved.getIdentifier());
                    EventDispatch.fire(new MVWorldUpdatedEvent(saved.toSnapshot()), scheduler);
                    return saved;
                });
    }

    // ── Spawn management ────────────────────────────────────────────────────────

    /**
     * Sets the spawn location for a specific world.
     *
     * @param identifier the world name
     * @param location   the new spawn location
     * @return a future containing {@code true} if the spawn was set
     */
    @Override
    public @NotNull CompletableFuture<Boolean> setSpawn(@NotNull String identifier,
                                                         @NotNull Location location) {
        return getWorldEntity(identifier).thenCompose(opt -> {
            if (opt.isEmpty()) return CompletableFuture.completedFuture(false);
            var world = opt.get();
            world.setSpawnLocation(location);
            return repository.saveWorld(world).thenApply(saved -> {
                worldFactory.cacheWorld(saved);
                EventDispatch.fire(new MVSpawnChangedEvent(saved.toSnapshot(), location), scheduler);
                return true;
            });
        });
    }

    /**
     * Designates a world as the global spawn. Clears the global-spawn flag from
     * all other worlds.
     *
     * @param identifier the world name
     * @return a future containing {@code true} if the global spawn was set
     */
    public @NotNull CompletableFuture<Boolean> setGlobalSpawn(@NotNull String identifier) {
        return getWorldEntity(identifier).thenCompose(opt -> {
            if (opt.isEmpty()) return CompletableFuture.completedFuture(false);
            var world = opt.get();
            // Capture the outgoing holder before clearGlobalSpawnExcept wipes the
            // flag; afterwards there is no way to tell which world had it.
            final String previous = worldFactory.getAllCachedWorlds().stream()
                    .filter(MVWorld::isGlobalizedSpawn)
                    .map(MVWorld::getIdentifier)
                    .filter(name -> !name.equals(identifier))
                    .findFirst()
                    .orElse(null);
            return repository.clearGlobalSpawnExcept(identifier).thenCompose(v -> {
                world.setGlobalizedSpawn(true);
                return repository.saveWorld(world).thenApply(saved -> {
                    worldFactory.cacheWorld(saved);
                    worldFactory.refreshCache();
                    EventDispatch.fire(
                            new MVGlobalSpawnChangedEvent(saved.toSnapshot(), previous), scheduler);
                    return true;
                });
            });
        });
    }

    /**
     * Finds the world designated as the global spawn.
     *
     * @return a future containing the global spawn world, or empty
     */
    public @NotNull CompletableFuture<Optional<MVWorld>> getGlobalSpawnWorldEntity() {
        return repository.findByGlobalSpawnAsync();
    }

    /**
     * Synchronous, cache-only check of whether a Bukkit world is build-locked.
     * Safe to call from the hot path of block / interaction event handlers -
     * unmanaged worlds (not in the cache) are never locked.
     *
     * @param world the Bukkit world
     * @return {@code true} if the world is a managed, build-locked world
     */
    public boolean isBuildLocked(@NotNull World world) {
        return worldFactory.getCachedWorld(world.getName())
                .map(MVWorld::isBuildLocked)
                .orElse(false);
    }

    /**
     * Returns the cached interaction profile for a build-locked world.
     *
     * @param world the Bukkit world
     * @return the configured interaction mode, defaulting to {@link BuildLockInteractionMode#SAFE}
     */
    public @NotNull BuildLockInteractionMode buildLockInteractionMode(@NotNull World world) {
        return worldFactory.getCachedWorld(world.getName())
                .map(MVWorld::getBuildLockInteractionMode)
                .orElse(BuildLockInteractionMode.SAFE);
    }

    /** The shared build-mode toggle (register as a listener; reuse in commands). */
    public @NotNull BuildModeService buildMode() {
        return buildMode;
    }

    /**
     * Sets the build-lock flag on a managed world and refreshes the cache.
     *
     * @param identifier the world name
     * @param locked     {@code true} to lock the world to build mode / operators
     * @return a future containing {@code true} if the world exists and was updated
     */
    public @NotNull CompletableFuture<Boolean> setBuildLocked(@NotNull String identifier,
                                                              boolean locked) {
        return getWorldEntity(identifier).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return CompletableFuture.completedFuture(false);
            }
            var world = opt.get();
            world.setBuildLocked(locked);
            return repository.saveWorld(world).thenApply(saved -> {
                worldFactory.cacheWorld(saved);
                return true;
            });
        });
    }

    /**
     * Sets the build-lock interaction profile on a managed world and refreshes the cache.
     *
     * @param identifier the world name
     * @param mode the interaction profile
     * @return a future containing {@code true} if the world exists and was updated
     */
    public @NotNull CompletableFuture<Boolean> setBuildLockInteractionMode(
            @NotNull String identifier, @NotNull BuildLockInteractionMode mode) {
        return getWorldEntity(identifier).thenCompose(opt -> {
            if (opt.isEmpty()) {
                return CompletableFuture.completedFuture(false);
            }
            var world = opt.get();
            world.setBuildLockInteractionMode(mode);
            return repository.saveWorld(world).thenApply(saved -> {
                worldFactory.cacheWorld(saved);
                return true;
            });
        });
    }

    /**
     * Resolves the spawn location for a player. Priority:
     * <ol>
     *   <li>Global spawn world's spawn location</li>
     *   <li>Current world's multiverse spawn</li>
     *   <li>Default world spawn</li>
     * </ol>
     *
     * @param player the player
     * @return a future containing the resolved spawn location, or {@code null}
     */
    public @NotNull CompletableFuture<@Nullable Location> getSpawnLocation(@NotNull Player player) {
        return getGlobalSpawnWorldEntity().thenApply(opt -> {
            // Priority 1 - global spawn from any world flagged isGlobalizedSpawn.
            if (opt.isPresent()) {
                var loc = liveSpawnLocation(opt.get());
                if (loc != null) return loc;
            }

            // Priority 2 - current world's JExMultiverse-set spawn.
            var cached = worldFactory.getCachedWorld(player.getWorld().getName());
            if (cached.isPresent()) {
                var loc = liveSpawnLocation(cached.get());
                if (loc != null) return loc;
            }

            // Final fallback - Bukkit default world spawn (only when no MV
            // configuration applies). Returns null if even that's missing so
            // the caller can show a clear "no spawn configured" message.
            var bukkitWorlds = Bukkit.getWorlds();
            return bukkitWorlds.isEmpty() ? null : bukkitWorlds.getFirst().getSpawnLocation();
        });
    }

    /**
     * Resolves the live, teleportable spawn for an MVWorld:
     * the stored Location must be non-null AND its world must currently be
     * loaded in Bukkit (rebinding by name if the deserialized world reference
     * is stale). Returns {@code null} if either constraint fails so callers
     * can fall through to the next priority tier.
     */
    private @Nullable Location liveSpawnLocation(@NotNull MVWorld mv) {
        var stored = mv.getSpawnLocation();
        if (stored == null) return null;
        var world = stored.getWorld() != null ? stored.getWorld() : Bukkit.getWorld(mv.getIdentifier());
        if (world == null) return null;
        var loc = stored.clone();
        loc.setWorld(world);
        return loc;
    }

    // ── Query helpers ───────────────────────────────────────────────────────────

    /**
     * Checks whether a world with the given name exists in the cache or database.
     */
    public @NotNull CompletableFuture<Boolean> worldExists(@NotNull String identifier) {
        if (worldFactory.getCachedWorld(identifier).isPresent()) {
            return CompletableFuture.completedFuture(true);
        }
        return repository.findByIdentifierAsync(identifier).thenApply(Optional::isPresent);
    }

    /**
     * Checks whether the world limit has been reached for the current edition.
     */
    public boolean isAtWorldLimit() {
        int max = edition.maxWorlds();
        return max >= 0 && getWorldCount() >= max;
    }

    /**
     * Returns the number of managed worlds currently cached.
     */
    public int getWorldCount() {
        return worldFactory.getAllCachedWorlds().size();
    }

    // ── MultiverseProvider API ──────────────────────────────────────────────────

    @Override
    public @NotNull CompletableFuture<Optional<MVWorldSnapshot>> getWorld(@NotNull String identifier) {
        return getWorldEntity(identifier).thenApply(opt -> opt.map(MVWorld::toSnapshot));
    }

    @Override
    public @NotNull CompletableFuture<Optional<MVWorldSnapshot>> getGlobalSpawnWorld() {
        return getGlobalSpawnWorldEntity().thenApply(opt -> opt.map(MVWorld::toSnapshot));
    }

    @Override
    public @NotNull CompletableFuture<List<MVWorldSnapshot>> getAllWorlds() {
        return repository.findAllAsync().thenApply(worlds ->
                worlds.stream().map(MVWorld::toSnapshot).toList());
    }

    @Override
    public @NotNull CompletableFuture<Boolean> hasMultiverseSpawn(@NotNull String worldName) {
        return getWorldEntity(worldName).thenApply(opt ->
                opt.isPresent() && opt.get().getSpawnLocation() != null);
    }

    @Override
    public boolean isManaged(@NotNull String worldName) {
        return worldFactory.getCachedWorld(worldName).isPresent();
    }

    // ── Plot grid API ───────────────────────────────────────────────────────────

    /**
     * Returns whether the named world is a managed {@link MVWorldType#PLOT} world.
     *
     * <p>Cache lookup plus an enum comparison, with no allocation. Exists so hot-path
     * listeners can bail out before {@link #plotAt(Location)} allocates a
     * {@link PlotCoord} and an {@link Optional} - on most servers most movement
     * happens in worlds that are not plot worlds at all.
     *
     * @param worldName the Bukkit world name
     * @return {@code true} if the world is a managed PLOT world
     */
    public boolean isPlotWorld(@NotNull String worldName) {
        var cached = worldFactory.getCachedWorld(worldName);
        return cached.isPresent() && cached.get().getType() == MVWorldType.PLOT;
    }

    @Override
    public @NotNull Optional<PlotCoord> plotAt(@NotNull Location location) {
        var w = location.getWorld();
        if (w == null) return Optional.empty();
        var name = w.getName();
        var mvOpt = worldFactory.getCachedWorld(name);
        if (mvOpt.isEmpty() || mvOpt.get().getType() != MVWorldType.PLOT) return Optional.empty();

        var mv = mvOpt.get();
        int plotSize = worldFactory.effectivePlotSize(mv);
        int roadWidth = worldFactory.effectiveRoadWidth(mv);
        int interval = plotSize + roadWidth;
        int modX = Math.floorMod(location.getBlockX(), interval);
        int modZ = Math.floorMod(location.getBlockZ(), interval);
        if (modX >= plotSize || modZ >= plotSize) return Optional.empty();

        int gridX = Math.floorDiv(location.getBlockX(), interval);
        int gridZ = Math.floorDiv(location.getBlockZ(), interval);
        return Optional.of(new PlotCoord(name, gridX, gridZ));
    }

    @Override
    public @NotNull Optional<PlotBounds> plotBounds(@NotNull String worldIdentifier, int gridX, int gridZ) {
        var mvOpt = worldFactory.getCachedWorld(worldIdentifier);
        if (mvOpt.isEmpty() || mvOpt.get().getType() != MVWorldType.PLOT) return Optional.empty();

        var mv = mvOpt.get();
        int plotSize = worldFactory.effectivePlotSize(mv);
        int roadWidth = worldFactory.effectiveRoadWidth(mv);
        int interval = plotSize + roadWidth;
        int minX = gridX * interval;
        int minZ = gridZ * interval;
        int maxX = minX + plotSize - 1;
        int maxZ = minZ + plotSize - 1;
        return Optional.of(new PlotBounds(worldIdentifier, gridX, gridZ, minX, minZ, maxX, maxZ,
                worldFactory.plotConfig().plotHeight()));
    }

    /**
     * Wires the plot service after both services are constructed (breaking the
     * construction-time cycle since PlotService also takes MultiverseService).
     */
    public void attachPlotService(@NotNull PlotService plotService) {
        this.plotService = plotService;
    }

    /** Wires the survey that reads the grid of plot worlds which are taken over from disk. */
    public void attachGridSurvey(@NotNull PlotGridSurvey gridSurvey) {
        this.gridSurvey = gridSurvey;
    }

    /**
     * Detects and adopts companion worlds that were created at runtime but are not
     * yet tracked by JExMultiverse. This runs on server startup after loading all
     * persisted worlds from the database.
     * <p>
     * Companion worlds follow the naming pattern {@code <parent>_<custom_name>}.
     * For example, if the default world is "world", a companion world might be
     * "world_oneblock_overworld".
     * <p>
     * This method:
     * <ol>
     *   <li>Iterates through all loaded Bukkit worlds</li>
     *   <li>Checks if each world matches the companion naming pattern</li>
     *   <li>Verifies the parent world exists</li>
     *   <li>Adopts the companion world if it's not already cached</li>
     * </ol>
     *
     * @return a future that completes when all companion worlds are adopted
     */
    public @NotNull CompletableFuture<Void> adoptCompanionWorldsOnStartup() {
        // Adopt any loaded world that JExMultiverse doesn't yet have a row for.
        // This catches:
        //   * Bukkit auto-companions (<world>_nether, <world>_the_end) that the
        //     server boots automatically - we skip them so they're not treated
        //     as standalone managed worlds.
        //   * Worlds the operator created manually (e.g. via server.properties
        //     or a previous plugin install).
        //   * Worlds that were created at runtime on a prior session but whose
        //     MVWorld row failed to persist.

        logger.debug("[startup] Scanning for loaded worlds to adopt...");
        var adoptionFutures = new ArrayList<CompletableFuture<Void>>();
        for (var world : Bukkit.getWorlds()) {
            var worldName = world.getName();

            if (worldFactory.getCachedWorld(worldName).isEmpty()
                    && !worldName.endsWith("_nether") && !worldName.endsWith("_the_end")
                    && !worldName.endsWith("_end")) {
                logger.info("[startup] Adopting unmanaged loaded world '{}' into JExMultiverse", worldName);
                var adoptionFuture = adoptLoadedWorld(world, de.jexcellence.multiverse.api.MVWorldType.DEFAULT)
                        .thenAccept(snapshot -> {
                            if (snapshot.isPresent()) {
                                logger.info("[startup] Successfully adopted companion world '{}'", worldName);
                            } else {
                                logger.warn("[startup] Failed to adopt companion world '{}'", worldName);
                            }
                        })
                        .exceptionally(ex -> {
                            logger.error("[startup] Error adopting companion world '{}': {}",
                                    worldName, rootMessage(ex));
                            return null;
                        });
                adoptionFutures.add(adoptionFuture);
            }
        }

        if (adoptionFutures.isEmpty()) {
            logger.info("[startup] No companion worlds found to adopt");
            return CompletableFuture.completedFuture(null);
        }

        return CompletableFuture.allOf(adoptionFutures.toArray(new CompletableFuture[0]))
                .thenRun(() -> logger.info("[startup] Companion world adoption complete"));
    }

    @Override
    public @NotNull Optional<PlotOwnership> plotOwnership(@NotNull Location location) {
        if (plotService == null) return Optional.empty();
        return plotService.getPlotAt(location).map(p -> new PlotOwnership(
                p.getWorldName(), p.getGridX(), p.getGridZ(),
                p.getOwnerUuid(), p.getOwnerName(),
                p.getMergedGroupId(), p.getClaimedAt()));
    }

    @Override
    public boolean canBuild(@NotNull Player player, @NotNull Location location) {
        // plots not initialized - fail open
        if (plotService == null) return true;
        var plot = plotService.getPlotAt(location).orElse(null);
        if (plot == null) return true;
        return plotService.canBuild(player, plot);
    }

    @Override
    public @NotNull Optional<Boolean> getPlotFlag(@NotNull Location location, @NotNull String flagKey) {
        if (plotService == null) return Optional.empty();
        var plot = plotService.getPlotAt(location).orElse(null);
        if (plot == null) return Optional.empty();
        return PlotFlag.byKey(flagKey).map(flag -> plotService.getFlag(plot, flag));
    }

    @Override
    public @NotNull CompletableFuture<Optional<MVWorldSnapshot>> ensureWorld(@NotNull String name,
                                                                              World.@NotNull Environment environment,
                                                                              @NotNull MVWorldType type) {
        return ready.thenCompose(v -> ensureWorldNow(name, environment, type));
    }

    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> ensureWorldNow(@NotNull String name,
                                                                                  World.@NotNull Environment environment,
                                                                                  @NotNull MVWorldType type) {
        // Already managed → return the existing snapshot. We check both
        // the in-memory cache and Bukkit's world list so a world that
        // exists on disk but isn't yet registered with us (e.g. a
        // pre-Multiverse world the operator created via the server
        // config) still short-circuits the create path.
        var cached = worldFactory.getCachedWorld(name);
        if (cached.isPresent()) {
            return CompletableFuture.completedFuture(Optional.of(cached.get().toSnapshot()));
        }

        // Edition + limit checks BEFORE any disk/Bukkit work. These previously
        // only fired inside createWorld(...) which meant the Folia companion
        // path and ensureViaBukkitYml bypassed them entirely. We re-evaluate
        // here so every code path enforces the same rules.
        // Existing-but-not-cached worlds (Bukkit.getWorld != null) are still
        // adopted further down - they were created via some other path and
        // adopting them is not a "new" creation.
        if (Bukkit.getWorld(name) == null && !isWorldTypeAvailable(type)) {
            logger.warn("[worlds] world type '{}' not available in current edition - rejecting '{}'", type, name);
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (Bukkit.getWorld(name) == null && isAtWorldLimit()) {
            logger.warn("[worlds] world limit reached ({}/{}) - rejecting '{}'",
                    getWorldCount(), getMaxWorlds(), name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        // Detect platform for routing decisions
        var serverType = ServerDetector.detect();
        boolean isFolia = serverType instanceof ServerType.Folia;

        // If the world is already loaded in Bukkit but has no MVWorld row yet
        // (e.g. it was declared in bukkit.yml on a previous run via the
        // pending-restart path but the DB row was never written), adopt it now
        // so the row is persisted and the cache is populated. This covers both
        // Folia and Paper restarts where the world loaded from bukkit.yml but
        // ensureViaBukkitYml never reached adoptLoadedWorld.
        var liveWorld = Bukkit.getWorld(name);
        if (liveWorld != null) {
            logger.info("[worlds] '{}' is loaded in Bukkit but not in cache -- adopting into JExMultiverse", name);
            return adoptLoadedWorld(liveWorld, type);
        }

        // Platform-based routing:
        // - On Folia: NMS-based runtime world creation via RuntimeWorldLoader SPI
        //   (Bukkit.createWorld is patched to throw UOE; the loader bypasses
        //   that by going directly through MinecraftServer.addLevel).
        // - On Paper/Spigot: standard Bukkit.createWorld path.
        if (isFolia) {
            return ensureViaNms(name, environment, type);
        }
        return createOrOpenWorld(name, environment, type, null, null, null, true).thenApply(opt ->
                opt.map(MVWorld::toSnapshot));
    }

    /**
     * Folia path: invokes the {@link RuntimeWorldLoader} SPI which reconstructs
     * a {@code ServerLevel} via NMS reflection and registers it with the
     * underlying {@code MinecraftServer}. The level.dat skeleton is written
     * first so the storage layer has a valid world directory to read from.
     *
     * <p>On loader failure, returns {@link Optional#empty()} with a clear
     * error log. There is intentionally no bukkit.yml/restart fallback -
     * if Folia runtime world creation doesn't work, the operator needs to
     * see the failure, not silently end up in a half-broken pending-restart
     * state.
     */
    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> ensureViaNms(
            @NotNull String name,
            World.@NotNull Environment environment,
            @NotNull MVWorldType type) {
        // PLOT is refused rather than silently degraded: this path always declares
        // the void generator in bukkit.yml (there is no generator plumbing in the
        // NMS loader), so a PLOT world created here would generate as void with no
        // roads and no plots. Failing loudly beats handing back a broken world.
        if (type == MVWorldType.PLOT) {
            logger.error("[worlds] PLOT worlds cannot be created on Folia - the NMS runtime loader " +
                    "has no generator plumbing and would produce a void world. Refusing to create '{}'.", name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        // Same as on Paper: a managed world without its folder is not made again.
        if (worldFactory.getKnownWorld(name).isPresent() ? worldFactory.isFolderMissing(name)
                : !worldFactory.isNameAllowed(name)) {
            logger.error("[worlds] '{}' is not opened: its folder is missing or its name is not allowed", name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        final Optional<RuntimeWorldLoader> backend = RuntimeWorldLoaderResolver.resolve(logger);
        if (backend.isEmpty()) {
            logger.error("[worlds] no RuntimeWorldLoader available - cannot create '{}' on Folia. " +
                    "The folia-nms module must be on the classpath.", name);
            return CompletableFuture.completedFuture(Optional.empty());
        }

        // Step 1: write the on-disk skeleton so the NMS storage source can
        // open the directory. Idempotent - re-runs are safe.
        try {
            final File worldContainer = Bukkit.getWorldContainer();
            final File worldDir = new File(worldContainer, name);
            if (!worldDir.exists() || !new File(worldDir, "level.dat").exists()) {
                LevelDatBuilder.writeSkeleton(name, environment);
            } else {
                deleteStaleUidDat(worldDir);
            }
        } catch (final IOException ex) {
            logger.error("[worlds] failed to write skeleton for '{}': {}", name, ex.getMessage());
            return CompletableFuture.completedFuture(Optional.empty());
        }

        // Step 2: declare the generator in bukkit.yml so the override applies
        // when the loaded world's chunks are generated. This is config-only -
        // doesn't trigger any restart-required path.
        try {
            BukkitYmlWriter.declare(name, GeneratorRegistry.voidGeneratorRef(), logger);
        } catch (final IOException ex) {
            logger.warn("[worlds] bukkit.yml write failed for '{}' (non-fatal): {}", name, ex.getMessage());
        }

        // Step 3: hand off to the loader. Note: loadWorld() is responsible for
        // doing its OWN thread-hop to the global region; we must NOT block
        // here on the caller thread.
        final RuntimeWorldLoader loader = backend.get();
        final CompletableFuture<World> loadFuture;
        try {
            loadFuture = loader.loadWorld(name, environment);
        } catch (final IOException ex) {
            logger.error("[worlds] loader rejected '{}': {}", name, ex.getMessage());
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return loadFuture
                .thenCompose(world -> {
                    logger.info("[worlds] '{}' created at runtime via {} backend",
                            name, loader.backendId());
                    return adoptLoadedWorld(world, type);
                })
                .exceptionally(ex -> {
                    if (!runtimeLoadFailureLogged) {
                        runtimeLoadFailureLogged = true;
                        logger.error("[worlds] runtime load failed via {} backend: {} - world '{}' not created",
                                loader.backendId(), rootMessage(ex), name);
                    } else {
                        logger.debug("[worlds] runtime load failed for '{}': {}", name, rootMessage(ex));
                    }
                    return Optional.empty();
                });
    }

    /**
     * Removes a stale {@code uid.dat} from an existing world directory so the
     * NMS layer doesn't trip on a UUID collision with a previously-attempted
     * load. Non-fatal: the server may log a UUID warning but still loads.
     */
    private void deleteStaleUidDat(@NotNull File worldDir) {
        final File uidDat = new File(worldDir, "uid.dat");
        if (!uidDat.exists()) {
            return;
        }
        try {
            Files.delete(uidDat.toPath());
        } catch (final IOException ignored) {
            // Non-fatal: server may log a UUID collision warning but will still load
        }
    }

    private @NotNull CompletableFuture<Optional<MVWorldSnapshot>> adoptLoadedWorld(
            @NotNull World bukkitWorld,
            @NotNull MVWorldType type) {
        final String worldName = bukkitWorld.getName();

        // First check if this world already exists in the database
        return repository.findByIdentifierAsync(worldName).thenCompose(existing -> {
            if (existing.isPresent()) {
                // World already in database - cache it and return
                worldFactory.cacheWorld(existing.get());
                logger.info("[worlds] '{}' already persisted - reusing existing record", worldName);
                return CompletableFuture.completedFuture(Optional.of(existing.get().toSnapshot()));
            }

            // World not in database - create new record
            worldFactory.retireLeftovers(worldName);
            final var spawn = worldFactory.getDefaultSpawnForType(bukkitWorld, type);
            final var grid = type == MVWorldType.PLOT ? worldFactory.plotConfig().worldGrids().get(worldName) : null;
            final var mvWorld = MVWorld.builder()
                    .identifier(worldName)
                    .type(type)
                    .environment(bukkitWorld.getEnvironment())
                    .spawnLocation(spawn)
                    .globalizedSpawn(false)
                    .pvpEnabled(true)
                    .plotSizeOverride(grid != null ? grid.plotSize() : null)
                    .roadWidthOverride(grid != null ? grid.roadWidth() : null)
                    .build();

            final var future = new CompletableFuture<Optional<MVWorldSnapshot>>();
            repository.saveWorld(mvWorld).thenCompose(saved -> {
                worldFactory.cacheWorld(saved);
                return surveyGrid(saved).thenRun(() -> {
                    logger.info("[worlds] adopted runtime-loaded world '{}' into JExMultiverse", worldName);
                    // Convergence point: the Folia NMS path and startup adoption both land
                    // here, so this single fire covers every non-Paper creation route.
                    EventDispatch.fire(new MVWorldCreatedEvent(saved.toSnapshot()), scheduler);
                    future.complete(Optional.of(saved.toSnapshot()));
                });
            }).exceptionally(ex -> {
                // Persist failure is non-fatal here: the world IS loaded,
                // and a subsequent ensureWorld will see Bukkit.getWorld(name)
                // != null and short-circuit (caller path 1 in ensureWorld).
                logger.error("[worlds] runtime-loaded world '{}' but failed to persist: {}",
                        worldName, rootMessage(ex));
                future.complete(Optional.empty());
                return null;
            });
            return future;
        });
    }

    /**
     * Unwraps {@code CompletionException}/{@code ExecutionException} to
     * surface the underlying message in logs.
     */
    private static @NotNull String rootMessage(@NotNull Throwable t) {
        Throwable cur = t;
        while ((cur instanceof CompletionException
                || cur instanceof ExecutionException)
                && cur.getCause() != null) {
            cur = cur.getCause();
        }
        final String msg = cur.getMessage();
        return msg != null ? msg : cur.getClass().getSimpleName();
    }

    @Override
    public boolean isRoadOrBorder(@NotNull Location location) {
        var w = location.getWorld();
        if (w == null) return false;
        var mv = worldFactory.getCachedWorld(w.getName());
        if (mv.isEmpty() || mv.get().getType() != MVWorldType.PLOT) return false;
        return plotAt(location).isEmpty();
    }

    @Override
    public @NotNull CompletableFuture<Boolean> spawn(@NotNull Player player) {
        return getSpawnLocation(player).thenApply(location -> {
            if (location == null) return false;
            // Player teleport touches entity state - Folia requires the
            // player's region thread. runAtEntity collapses to main on
            // Paper. Bukkit.getScheduler() would throw UOE on Folia.
            scheduler.runAtEntity(player, () -> player.teleportAsync(location));
            return true;
        }).exceptionally(ex -> {
            logger.error("Failed to teleport player '{}' to spawn", player.getName(), ex);
            return false;
        });
    }
}
