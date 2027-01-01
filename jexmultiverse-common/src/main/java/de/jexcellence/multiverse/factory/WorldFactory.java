package de.jexcellence.multiverse.factory;

import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.jexplatform.scheduler.PlatformScheduler;
import de.jexcellence.jexplatform.server.ServerDetector;
import de.jexcellence.jexplatform.server.ServerType;
import de.jexcellence.multiverse.api.MVWorldType;
import de.jexcellence.multiverse.config.PlotWorldConfig;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.api.event.MVWorldLoadEvent;
import de.jexcellence.multiverse.api.event.MVWorldLoadedEvent;
import de.jexcellence.multiverse.api.event.MVWorldUnloadEvent;
import de.jexcellence.multiverse.api.event.MVWorldUnloadedEvent;
import de.jexcellence.multiverse.database.repository.MVWorldRepository;
import de.jexcellence.multiverse.event.EventDispatch;
import de.jexcellence.multiverse.generator.plot.PlotChunkGenerator;
import de.jexcellence.multiverse.generator.plot.PlotGrid;
import de.jexcellence.multiverse.generator.void_world.VoidChunkGenerator;
import de.jexcellence.multiverse.service.SchematicService;
import de.jexcellence.multiverse.spi.RuntimeWorldLoader;
import de.jexcellence.multiverse.spi.RuntimeWorldLoaderResolver;
import io.papermc.paper.math.Position;
import org.bukkit.Bukkit;
import org.bukkit.Difficulty;
import org.bukkit.GameRule;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitOption;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Factory responsible for creating, loading, caching, unloading, and deleting
 * Bukkit worlds managed by JExMultiverse.
 *
 * <p>Uses constructor injection - no static singleton.
 *
 * @author JExcellence
 * @since 3.0.0
 */
public class WorldFactory {

    private final JavaPlugin plugin;
    private final MVWorldRepository repository;
    private final JExLogger logger;
    private final PlatformScheduler scheduler;

    /** Folia neither creates nor unloads worlds through the Bukkit API. */
    private final boolean folia = ServerDetector.detect() instanceof ServerType.Folia;

    private final ChunkGenerator voidGenerator;
    private final PlotWorldConfig plotConfig;
    private final SchematicService schematics;

    private final Map<String, MVWorld> worldCache = new ConcurrentHashMap<>();

    /** Managed worlds that are not open: unloaded ones and those that did not open. Never in the cache as well. */
    private final Map<String, MVWorld> closedWorlds = new ConcurrentHashMap<>();

    /**
     * Files never carried into a cloned world. {@code uid.dat} would duplicate the
     * source world's UUID and make the server refuse to load one of the pair;
     * {@code session.lock} is held by the running server and is recreated on load. The
     * remaining entries are per-dimension runtime state that the server writes in the
     * background and that a fresh world has to start without.
     */
    private static final Set<String> SKIPPED_ON_COPY = Set.of(
            "uid.dat", "session.lock", "chunk_tickets.dat", "raids.dat", "raids_end.dat",
            "wandering_trader.dat", "scheduled_events.dat", "paper-world.yml");

    /**
     * Top-level entries of a world folder that carry terrain or world data. Anything else
     * (backups, temp files, plugin leftovers) stays behind when a world is cloned.
     */
    private static final Set<String> COPIED_TOP_LEVEL = Set.of(
            "region", "entities", "poi", "data", "DIM-1", "DIM1", "level.dat");

    /** Paper 26.x stores the world UUID here instead of {@code uid.dat}. */
    private static final Path PAPER_METADATA = Path.of("data", "paper", "metadata.dat");

    /** Spawn of a new VOID or PLOT world; these have no terrain to search for one. */
    private static final Position GENERATED_SPAWN = Position.fine(0.5, 65, 0.5);

    private static final String LEVEL_DAT = "level.dat";

    /** Folders of a world that hold its chunks. */
    private static final Set<String> CHUNK_FOLDERS = Set.of("region", "entities", "poi");

    /** Files with chunks; data packs have folders of the same names with other files. */
    private static final Pattern CHUNK_FILE = Pattern.compile("(?i).+\\.mc[ac]");

    /** All that older versions left in the folder of a world they failed to create on Folia. */
    private static final Set<String> LEFTOVER_FILES = Set.of(LEVEL_DAT, "session.lock", "uid.dat");

    /** Folders inside a world folder of an older version, and the environment whose chunks they hold. */
    private static final Map<Path, World.Environment> DIMENSION_FOLDERS = Map.of(
            Path.of(""), World.Environment.NORMAL,
            Path.of("DIM-1"), World.Environment.NETHER,
            Path.of("DIM1"), World.Environment.THE_END,
            Path.of("dimensions", "minecraft", "overworld"), World.Environment.NORMAL,
            Path.of("dimensions", "minecraft", "the_nether"), World.Environment.NETHER,
            Path.of("dimensions", "minecraft", "the_end"), World.Environment.THE_END);

    /** Generator entry that older versions wrote to bukkit.yml for every world on Folia. */
    private static final String VOID_ENTRY = "JExMultiverse:void";

    /** Note in the folder of a world whose reset failed, see {@link #markResetFailed}. */
    private static final String RESET_FAILED = "reset-failed";

    /** Endings of a world's folder while the world is reset, when that is done, and while it is deleted. */
    private static final String RESET_ASIDE = ".reset-aside";
    private static final String RESET_DONE = ".reset-done";
    private static final String DELETE_ASIDE = ".delete-aside";
    private static final List<String> ASIDE_ENDINGS = List.of(DELETE_ASIDE, RESET_ASIDE, RESET_DONE);

    /** Names a new world can have: one folder, on every system, that is not the one around it. */
    private static final Pattern SAFE_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9_ .-]{0,62}[A-Za-z0-9_-]|[A-Za-z0-9_-]");

    private static final int DELETE_ATTEMPTS = 3;
    private static final long DELETE_RETRY_DELAY_MS = 1_000L;

    /** Gamerule names already reported as unknown, so each one is logged once per session. */
    private final Set<String> reportedUnknownRules = ConcurrentHashMap.newKeySet();

    public WorldFactory(@NotNull JavaPlugin plugin,
                        @NotNull MVWorldRepository repository,
                        @NotNull JExLogger logger,
                        @NotNull PlatformScheduler scheduler) {
        this.plugin = plugin;
        this.repository = repository;
        this.logger = logger;
        this.scheduler = scheduler;
        this.voidGenerator = new VoidChunkGenerator();
        this.plotConfig = PlotWorldConfig.load(plugin.getDataFolder(), problem -> logger.warn("Config: {}", problem));
        this.schematics = new SchematicService(plugin, logger, plotConfig);
        logger.info("Plot generator: plot={}, road={}, height={}, road={}, wall={}, layers={}",
                plotConfig.plotSize(), plotConfig.roadWidth(), plotConfig.plotHeight(),
                plotConfig.roadMaterial(), plotConfig.wallMaterial(), plotConfig.layers().size());
    }

    /** Returns the plot-world generation config currently in effect. */
    public @NotNull PlotWorldConfig plotConfig() {
        return plotConfig;
    }

    /** Returns the shared schematic loader/cache. */
    public @NotNull SchematicService schematics() {
        return schematics;
    }

    // ── World creation ──────────────────────────────────────────────────────────

    /**
     * Creates a Bukkit world with the given parameters and returns it.
     *
     * @param name        the world folder name
     * @param environment the world environment
     * @param type        the multiverse world type
     * @return a future with the created Bukkit world, or empty on failure
     */
    public @NotNull CompletableFuture<Optional<World>> createBukkitWorld(@NotNull String name,
                                              World.@NotNull Environment environment,
                                              @NotNull MVWorldType type) {
        return createBukkitWorld(name, environment, type, null, null, null);
    }

    /**
     * Creates a Bukkit world honoring per-world plot generation overrides.
     * Pass {@code null} for any override to fall back to the global config.
     *
     * <p>Call on the main / global region thread; the future completes there. On Paper it is
     * complete when this method returns.
     *
     * @param name              the world folder name
     * @param environment       the world environment
     * @param type              the multiverse world type
     * @param plotSizeOverride  per-world plot size (PLOT only), or {@code null}
     * @param roadWidthOverride per-world road width (PLOT only), or {@code null}
     * @param schematicName     per-world schematic name (PLOT only), or {@code null}
     * @return a future with the created Bukkit world, or empty on failure
     */
    public @NotNull CompletableFuture<Optional<World>> createBukkitWorld(@NotNull String name,
                                              World.@NotNull Environment environment,
                                              @NotNull MVWorldType type,
                                              @Nullable Integer plotSizeOverride,
                                              @Nullable Integer roadWidthOverride,
                                              @Nullable String schematicName) {
        return openBukkitWorld(new WorldSpec(name, environment, type,
                plotSizeOverride, roadWidthOverride, schematicName), false);
    }

    /**
     * What to open: the identifier plus everything that decides the generator.
     */
    private record WorldSpec(@NotNull String name,
                             World.@NotNull Environment environment,
                             @NotNull MVWorldType type,
                             @Nullable Integer plotSizeOverride,
                             @Nullable Integer roadWidthOverride,
                             @Nullable String schematicName) {}

    /**
     * Creates or opens a Bukkit world.
     *
     * @param spec          the world to open
     * @param allowExisting {@code true} when the folder is expected to exist already, as
     *                      for a persisted or freshly cloned world; {@code false} for a
     *                      brand-new world, where an existing legacy folder is refused
     * @return a future with the world, or empty on failure, see {@link #createWorld}
     */
    private @NotNull CompletableFuture<Optional<World>> openBukkitWorld(@NotNull WorldSpec spec,
                                                                        boolean allowExisting) {
        var name = spec.name();
        World existing = Bukkit.getWorld(name);
        if (existing != null) {
            logger.warn("World '{}' is already loaded in Bukkit (env={}); use import/adopt, not create.",
                    name, existing.getEnvironment());
            return CompletableFuture.completedFuture(Optional.of(existing));
        }
        if (!allowExisting && !folia && isFolderTaken(name)) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        return createWorld(spec, !allowExisting).handle((world, failure) -> {
            if (failure != null) {
                // Log the actual message + exception type so the operator sees WHY,
                // not just that it failed. Full stack still attached via the throwable arg.
                String msg = failure.getMessage() != null ? failure.getMessage() : "no message";
                logger.error("Failed to create Bukkit world '{}' ({}: {})",
                        name, failure.getClass().getSimpleName(), msg, failure);
                return Optional.empty();
            }
            if (world == null) {
                // Bukkit swallowed the failure (usually reserved name / io error);
                // surface it with the coordinates we asked for so the operator has a
                // starting point instead of a bare 'null'.
                logger.error("Bukkit returned null when creating world '{}' (env={}, type={}). "
                        + "Common causes: reserved name, disk io failure, generator mismatch.",
                        name, spec.environment(), spec.type());
                return Optional.empty();
            }
            applySpawnChunkRadius(world, false);
            logger.info("Created Bukkit world '{}' (env={}, type={}, plot-override={}/{}, schematic={})",
                    name, spec.environment(), spec.type(), spec.plotSizeOverride(), spec.roadWidthOverride(),
                    spec.schematicName());
            return Optional.of(world);
        });
    }

    /**
     * Whether a folder with a {@code level.dat} already uses the name of a new world. On Folia the
     * leftover of an older version does not count. Logs what to do instead.
     */
    public boolean isFolderTaken(@NotNull String name) {
        try {
            if (!hasLevelData(name) || (folia && isLeftover(name))) {
                return false;
            }
        } catch (RuntimeException e) {
            logger.error("World '{}' is not created because its folder on disk cannot be checked", name, e);
            return true;
        }
        logger.warn("World folder '{}' already exists on disk; use '/mv import {}' to adopt it "
                + "instead of creating a new one.", name, name);
        return true;
    }

    /**
     * Whether a new world can have this name. Names like {@code ..} or {@code a/b} would put it around or inside
     * other worlds, and deleting it would delete those too. Logs the refusal.
     */
    public boolean isNameAllowed(@NotNull String name) {
        if (SAFE_NAME.matcher(name).matches()
                && ASIDE_ENDINGS.stream().noneMatch(name.toLowerCase(Locale.ROOT)::endsWith)) {
            var other = getKnownWorlds().stream().map(MVWorld::getIdentifier)
                    .filter(known -> !known.equals(name) && keyOf(known).equals(keyOf(name))).findFirst();
            other.ifPresent(known -> logger.warn("'{}' cannot be the name of a world: the server keeps it in the same "
                    + "folder as '{}'", name, known));
            return other.isEmpty();
        }
        logger.warn("'{}' cannot be the name of a world. Use up to 64 letters, digits, spaces, '_', '-' and '.', "
                + "with no space or dot at the start or end", name);
        return false;
    }

    /**
     * Whether a folder on disk holds a world of this name, apart from the leftover of an older version on Folia.
     * Call on the main / global region thread.
     */
    public boolean isOnDisk(@NotNull String name) {
        return looksLikeWorldFolder(resolveWorldFolder(name)) || (hasLevelData(name) && !(folia && isLeftover(name)));
    }

    /** Whether a folder with a {@code level.dat} lies where the server looks for worlds of older versions. */
    public boolean hasLevelData(@NotNull String name) {
        return Files.isRegularFile(legacyFolder(name).resolve(LEVEL_DAT));
    }

    /**
     * Whether a managed world is neither open nor on disk. The server would answer that with a new, empty world. The
     * empty folder of a disk that is not mounted counts as missing. Call on the main / global region thread.
     */
    public boolean isFolderMissing(@NotNull String name) {
        return isNotOnDisk(name) && !isForeign(name);
    }

    private boolean isNotOnDisk(@NotNull String name) {
        return Bukkit.getWorld(name) == null && !looksLikeWorldFolder(resolveWorldFolder(name)) && !hasLevelData(name);
    }

    /**
     * The folder the server takes a world of an older version from. Folia is asked for it, as its
     * world container is the parent of the main world, which can lie deeper.
     */
    public static @NotNull Path legacyFolder(@NotNull String name) {
        if (!(ServerDetector.detect() instanceof ServerType.Folia)) {
            return Bukkit.getWorldContainer().toPath().resolve(name);
        }
        return RuntimeWorldLoaderResolver.resolve(null)
                .orElseThrow(() -> new IllegalStateException(
                        "no RuntimeWorldLoader on the classpath, the folia-nms module is missing"))
                .legacyFolder(name);
    }

    /**
     * The folders with chunks inside a world folder, relative to it; the world folder itself is the empty
     * path. A chunk folder in another case, which the server does not take over, is listed itself.
     */
    private static @NotNull Set<Path> dimensionFolders(@NotNull Path worldFolder) throws IOException {
        var found = new TreeSet<Path>();
        if (!Files.isDirectory(worldFolder)) {
            return found;
        }
        try (var files = Files.walk(worldFolder, FileVisitOption.FOLLOW_LINKS)) {
            for (var file : (Iterable<Path>) files::iterator) {
                var parent = worldFolder.relativize(file).getParent();
                if (parent == null || !CHUNK_FILE.matcher(file.getFileName().toString()).matches()) {
                    continue;
                }
                var chunkFolder = parent.getFileName().toString();
                if (CHUNK_FOLDERS.contains(chunkFolder.toLowerCase(Locale.ROOT)) && !Files.isDirectory(file)) {
                    found.add(CHUNK_FOLDERS.contains(chunkFolder)
                            ? Objects.requireNonNullElse(parent.getParent(), Path.of("")) : parent);
                }
            }
        }
        return found;
    }

    /**
     * Refuses a world folder of an older version that is or holds a link. The server would move its chunks
     * out and then fail, or drop a dead link. It copes with a linked chunk folder.
     */
    private static void requireNoLinks(@NotNull Path folder) throws IOException {
        try (var files = Files.walk(folder, FileVisitOption.FOLLOW_LINKS)) {
            var link = files.filter(file -> Files.isSymbolicLink(file)
                    && !(Files.isDirectory(file) && CHUNK_FOLDERS.contains(file.getFileName().toString()))).findFirst();
            if (link.isPresent()) {
                throw new IllegalStateException("world folder " + folder.toAbsolutePath().normalize()
                        + " cannot be taken over because " + link.get() + " is a link - nothing was changed");
            }
        }
    }

    /**
     * Refuses a world folder of an older version that holds chunks of another environment. The server
     * takes over the requested environment only and deletes the rest of the folder with all its chunks.
     */
    private static void requireChunksOf(@NotNull World.Environment environment, @NotNull String name)
            throws IOException {
        var folder = legacyFolder(name);
        if (!Files.isRegularFile(folder.resolve(LEVEL_DAT))
                && !Files.isRegularFile(folder.resolve(LEVEL_DAT + "_old"))) {
            return;
        }
        requireNoLinks(folder);
        var found = dimensionFolders(folder);
        if (found.isEmpty() || (found.size() == 1 && DIMENSION_FOLDERS.get(found.iterator().next()) == environment)) {
            return;
        }
        var described = found.stream()
                .map(path -> DIMENSION_FOLDERS.containsKey(path) ? DIMENSION_FOLDERS.get(path).name() : path.toString())
                .collect(Collectors.joining(", "));
        throw new IllegalStateException("world folder " + folder.toAbsolutePath().normalize()
                + " holds chunks of " + described + ", but was requested as " + environment + " - nothing was changed");
    }

    /**
     * Whether the world folder is what older versions left on Folia for every world they failed to
     * create: a bare {@code level.dat}, and the void entry in the bukkit.yml of the working directory.
     */
    private static boolean isLeftover(@NotNull String name) {
        var folder = legacyFolder(name);
        if (Files.isSymbolicLink(folder) || !Files.isRegularFile(folder.resolve(LEVEL_DAT))
                || !VOID_ENTRY.equals(YamlConfiguration.loadConfiguration(new File("bukkit.yml"))
                        .getString("worlds." + name + ".generator"))) {
            return false;
        }
        try (var entries = Files.list(folder)) {
            return entries.allMatch(entry -> LEFTOVER_FILES.contains(entry.getFileName().toString())
                    && Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Whether opening a world goes on after the call returned, as on Folia. The world is then listed
     * by the server before its spawn is known.
     */
    public boolean opensInBackground() {
        return folia;
    }

    /**
     * Has the server create the world: through the Bukkit API, on Folia through the
     * {@link RuntimeWorldLoader}. Completes on the main / global region thread, on Paper before it
     * returns.
     *
     * @param isNew whether no row describes the world yet
     */
    private @NotNull CompletableFuture<World> createWorld(@NotNull WorldSpec spec, boolean isNew) {
        try {
            var creator = new WorldCreator(spec.name()).environment(spec.environment());
            var generator = getGeneratorForType(spec.type(), spec.plotSizeOverride(),
                    spec.roadWidthOverride(), spec.schematicName());
            if (generator != null) {
                creator.generator(generator);
            }
            return folia ? createFoliaWorld(creator, spec.type(), isNew)
                    : CompletableFuture.completedFuture(creator.createWorld());
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private @NotNull CompletableFuture<World> createFoliaWorld(@NotNull WorldCreator creator,
                                                               @NotNull MVWorldType type,
                                                               boolean isNew) throws IOException {
        var loader = RuntimeWorldLoaderResolver.resolve(logger);
        if (loader.isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalStateException(
                    "no RuntimeWorldLoader on the classpath, the folia-nms module is missing"));
        }
        requireChunksOf(creator.environment(), creator.name());
        if (isNew) {
            moveLeftoverAside(creator.name());
        }
        if (type == MVWorldType.DEFAULT) {
            applyConfiguredGenerator(creator, isNew);
        } else {
            creator.forcedSpawnPosition(GENERATED_SPAWN, 0, 0);
        }
        var opened = new CompletableFuture<World>();
        loader.get().loadWorld(creator, scheduler::runAsync).whenComplete((world, failure) -> {
            Runnable finish = () -> {
                if (failure != null) {
                    opened.completeExceptionally(failure);
                } else {
                    opened.complete(world);
                }
            };
            if (Bukkit.isGlobalTickThread()) {
                finish.run();
            } else {
                scheduler.runSync(finish);
            }
        });
        return opened;
    }

    /**
     * Renames the leftover of an older version, whose seed and void terrain the server would take over.
     */
    private void moveLeftoverAside(@NotNull String name) throws IOException {
        if (!isLeftover(name)) {
            return;
        }
        var folder = legacyFolder(name);
        var target = folder.resolveSibling(folder.getFileName() + ".unused-" + System.currentTimeMillis());
        Files.move(folder, target);
        logger.info("Moved the leftover world folder {} of an older version to {}", folder, target);
    }

    /** The server's bukkit.yml, which {@code --bukkit-settings} can place elsewhere. */
    private static @NotNull File bukkitSettings() throws IOException {
        try {
            var file = Bukkit.getServer().getClass().getDeclaredMethod("getConfigFile");
            file.setAccessible(true);
            return (File) file.invoke(Bukkit.getServer());
        } catch (ReflectiveOperationException e) {
            throw new IOException("cannot tell where the server keeps its bukkit.yml", e);
        }
    }

    /**
     * Gives the world the generator that bukkit.yml names for it. The void entry that older versions
     * wrote for every world is removed instead when the world has neither a row nor files.
     */
    private void applyConfiguredGenerator(@NotNull WorldCreator creator, boolean isNew) throws IOException {
        var file = bukkitSettings();
        var config = YamlConfiguration.loadConfiguration(file);
        var key = "worlds." + creator.name() + ".generator";
        var generator = config.getString(key, "");
        if (generator.isEmpty()) {
            return;
        }
        if (isNew && VOID_ENTRY.equals(generator) && !hasLevelData(creator.name())
                && dimensionFolders(resolveWorldFolder(creator.key().getKey())).isEmpty()) {
            config.set(key, null);
            config.save(file);
            logger.info("Removed the unused void generator of world '{}' from bukkit.yml", creator.name());
            return;
        }
        creator.generator(generator);
    }

    /**
     * Returns the chunk generator for the given world type using global config.
     */
    public @Nullable ChunkGenerator getGeneratorForType(@NotNull MVWorldType type) {
        return getGeneratorForType(type, null, null, null);
    }

    /**
     * Returns a chunk generator for the given world type, applying optional
     * per-world plot overrides + schematic. For non-PLOT types the overrides
     * are ignored. Every world gets its own plot generator, see {@link #useGrid}.
     */
    public @Nullable ChunkGenerator getGeneratorForType(@NotNull MVWorldType type,
                                                         @Nullable Integer plotSizeOverride,
                                                         @Nullable Integer roadWidthOverride,
                                                         @Nullable String schematicName) {
        return switch (type) {
            case VOID -> voidGenerator;
            case PLOT -> {
                int ps = plotSizeOverride != null ? plotSizeOverride : plotConfig.plotSize();
                int rw = roadWidthOverride != null ? roadWidthOverride : plotConfig.roadWidth();
                yield new PlotChunkGenerator(
                        new PlotChunkGenerator.Dimensions(ps, rw, plotConfig.plotHeight(), plotConfig.wallHeight()),
                        plotConfig.roadMaterial(), plotConfig.wallMaterialUnclaimed(),
                        plotConfig.layers(), plotConfig.decor(),
                        schematics, schematicName);
            }
            case DEFAULT -> null;
        };
    }

    /**
     * Returns the effective plot size for the given MVWorld - its override if
     * set, else the global config value. Defined regardless of world type;
     * callers should already know the world is PLOT.
     */
    public int effectivePlotSize(@NotNull MVWorld mv) {
        return mv.getPlotSizeOverride() != null ? mv.getPlotSizeOverride() : plotConfig.plotSize();
    }

    /**
     * Returns the effective road width for the given MVWorld.
     */
    public int effectiveRoadWidth(@NotNull MVWorld mv) {
        return mv.getRoadWidthOverride() != null ? mv.getRoadWidthOverride() : plotConfig.roadWidth();
    }

    /**
     * Returns the default spawn location for a newly created world of the given type.
     *
     * @param world the Bukkit world
     * @param type  the multiverse world type
     * @return the spawn location
     */
    public @NotNull Location getDefaultSpawnForType(@NotNull World world, @NotNull MVWorldType type) {
        return switch (type) {
            case VOID -> new Location(world, 0.5, 65, 0.5, 0, 0);
            case PLOT -> new Location(world, 0.5, 65, 0.5, 0, 0);
            case DEFAULT -> world.getSpawnLocation();
        };
    }

    // ── World loading ───────────────────────────────────────────────────────────

    /**
     * Loads all worlds from the database into Bukkit and caches them.
     * After loading persisted worlds, scans for companion worlds that were
     * created at runtime and adopts them into JExMultiverse.
     *
     * @return a future that completes when all worlds are loaded and adopted
     */
    public @NotNull CompletableFuture<Void> loadAllWorlds() {
        return repository.findAllAsync().thenCompose(worlds -> CompletableFuture.allOf(worlds.stream()
                .map(this::storeOwnGrid).toArray(CompletableFuture[]::new)).thenApply(v -> worlds)).thenCompose(worlds -> {
            if (worlds.isEmpty()) {
                logger.info("No persisted worlds to load");
                return CompletableFuture.completedFuture(null);
            }
            // Each world creation runs on the appropriate platform thread (main on
            // Paper, global region on Folia) and signals its CompletableFuture when
            // done, so the caller can block until every world is actually in Bukkit
            // and cached. Otherwise services depending on the world cache
            // (PlotService, the protection listeners) start before the worlds exist.
            // Bukkit.getScheduler() throws UOE on Folia - PlatformScheduler.runSync
            // targets GlobalRegionScheduler there.
            logger.info("Loading {} world(s) from database...", worlds.size());
            var futures = new ArrayList<CompletableFuture<Void>>(worlds.size());
            for (var mvWorld : worlds) {
                var f = new CompletableFuture<Void>();
                scheduler.runSync(() -> loadWorld(mvWorld).whenComplete((world, failure) -> {
                    if (failure != null) {
                        logger.error("Failed to load world '{}'", mvWorld.getIdentifier(), failure);
                    }
                    f.complete(null);
                }));
                futures.add(f);
            }
            return CompletableFuture.allOf(futures.toArray(new CompletableFuture[0]))
                    .thenRun(() -> logger.info("{} of {} world(s) loaded and cached",
                            worlds.stream().filter(world -> isWorldLoaded(world.getIdentifier())).count(), worlds.size()));
        }).exceptionally(ex -> {
            logger.error("Failed to load worlds from database", ex);
            return null;
        });
    }

    /** Stores the grids that the owner set in config.yml for single worlds. They win over stored ones. */
    private @NotNull CompletableFuture<Void> storeOwnGrid(@NotNull MVWorld world) {
        var grid = plotConfig.worldGrids().get(world.getIdentifier());
        if (grid == null || world.getType() != MVWorldType.PLOT
                || grid.equals(new PlotGrid(effectivePlotSize(world), effectiveRoadWidth(world)))
                && world.getPlotSizeOverride() != null && world.getRoadWidthOverride() != null) {
            return CompletableFuture.completedFuture(null);
        }
        world.setPlotSizeOverride(grid.plotSize());
        world.setRoadWidthOverride(grid.roadWidth());
        logger.info("World '{}' gets plot size {} and road width {} from plot-world.worlds in config.yml",
                world.getIdentifier(), grid.plotSize(), grid.roadWidth());
        return repository.storePlotGrid(world.getIdentifier(), grid).exceptionally(ex -> {
            logger.error("Failed to store the grid of world '{}'", world.getIdentifier(), ex);
            return null;
        });
    }

    /** Gives an open plot world its grid, for its plots as well as for chunks made from now on. */
    public void useGrid(@NotNull MVWorld world, @NotNull PlotGrid grid) {
        world.setPlotSizeOverride(grid.plotSize());
        world.setRoadWidthOverride(grid.roadWidth());
        var live = Bukkit.getWorld(world.getIdentifier());
        if (live != null && live.getGenerator() instanceof PlotChunkGenerator old
                && getGeneratorForType(MVWorldType.PLOT, grid.plotSize(), grid.roadWidth(), world.getSchematicName())
                        instanceof PlotChunkGenerator current) {
            old.replaceWith(current);
        }
    }

    /**
     * Loads a single MVWorld into Bukkit. A world without its folder is not created again. Call on the
     * main / global region thread; the future completes there, on Paper before this returns.
     *
     * @param mvWorld the world entity to load
     * @return a future with the loaded Bukkit world, or empty on failure
     */
    public @NotNull CompletableFuture<Optional<World>> loadWorld(@NotNull MVWorld mvWorld) {
        try {
            return openManagedWorld(mvWorld);
        } catch (Exception e) {
            return CompletableFuture.failedFuture(e);
        }
    }

    private @NotNull CompletableFuture<Optional<World>> openManagedWorld(@NotNull MVWorld mvWorld) {
        var existing = Bukkit.getWorld(mvWorld.getIdentifier());
        if (existing != null) {
            cacheWorld(mvWorld);
            logger.debug("World '{}' already loaded in Bukkit", mvWorld.getIdentifier());
            EventDispatch.fire(new MVWorldLoadedEvent(mvWorld.toSnapshot()), scheduler);
            return CompletableFuture.completedFuture(Optional.of(existing));
        }

        closedWorlds.put(mvWorld.getIdentifier(), mvWorld);
        if (isResetUnfinished(mvWorld.getIdentifier()) || isDeletionUnfinished(mvWorld.getIdentifier())) {
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (isNotOnDisk(mvWorld.getIdentifier()) && !isFolderMissing(mvWorld.getIdentifier())) {
            logger.info("World '{}' belongs to another plugin, which opens it", mvWorld.getIdentifier());
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (isFolderMissing(mvWorld.getIdentifier())) {
            logger.error("World '{}' is not opened because its folder {} is missing. Nothing was created, its settings "
                            + "and plots are kept. Put the folder back and use '/mv load {}', or give the world up "
                            + "with '/mv delete {}'", mvWorld.getIdentifier(),
                    resolveWorldFolder(mvWorld.getIdentifier()), mvWorld.getIdentifier(), mvWorld.getIdentifier());
            return CompletableFuture.completedFuture(Optional.empty());
        }
        if (EventDispatch.fireSync(new MVWorldLoadEvent(mvWorld.toSnapshot()))) {
            logger.debug("Load of world '{}' cancelled by a listener", mvWorld.getIdentifier());
            return CompletableFuture.completedFuture(Optional.empty());
        }

        return openBukkitWorld(new WorldSpec(mvWorld.getIdentifier(), mvWorld.getEnvironment(),
                mvWorld.getType(), mvWorld.getPlotSizeOverride(), mvWorld.getRoadWidthOverride(),
                mvWorld.getSchematicName()), true).thenApply(opened -> {
                    if (opened.isPresent()) {
                        replaceProvisionalSpawn(mvWorld, opened.get());
                        cacheWorld(mvWorld);
                        applyWorldSettings(opened.get(), mvWorld);
                        logger.info("Loaded world '{}'", mvWorld.getIdentifier());
                        EventDispatch.fire(new MVWorldLoadedEvent(mvWorld.toSnapshot()), scheduler);
                    } else {
                        logger.warn("Failed to load world '{}'", mvWorld.getIdentifier());
                    }
                    return opened;
                });
    }

    /** Stores the spawn that a repeated search has found, when the row still holds the provisional one. */
    private void replaceProvisionalSpawn(@NotNull MVWorld mvWorld, @NotNull World world) {
        var found = world.getSpawnLocation();
        if (!folia || !isProvisional(mvWorld.getSpawnLocation()) || isProvisional(found)) {
            return;
        }
        mvWorld.setSpawnLocation(found);
        repository.saveWorld(mvWorld).exceptionally(ex -> {
            logger.error("Failed to store the spawn of world '{}'", mvWorld.getIdentifier(), ex);
            return null;
        });
    }

    private static boolean isProvisional(@Nullable Location spawn) {
        var provisional = RuntimeWorldLoader.PROVISIONAL_SPAWN;
        return spawn != null && spawn.getX() == provisional.x() && spawn.getY() == provisional.y()
                && spawn.getZ() == provisional.z();
    }

    // ── World unloading ─────────────────────────────────────────────────────────

    /**
     * Whether the world is loaded on a server that cannot unload it, which is Folia. Resetting,
     * deleting and cloning need the world offline, so they have to ask this before they change
     * anything. Logs the refusal.
     *
     * @param identifier the world name
     * @return {@code true} if the world stays loaded until the server stops
     */
    public boolean refusesUnload(@NotNull String identifier) {
        if (!folia || Bukkit.getWorld(identifier) == null) {
            return false;
        }
        logger.warn("Folia cannot unload worlds while the server runs - '{}' stays loaded, nothing was changed",
                identifier);
        return true;
    }

    /**
     * Unloads a world from Bukkit and removes it from the cache.
     *
     * @param identifier the world name
     * @param save       whether to save chunks before unloading
     * @return {@code true} if the world was unloaded
     */
    public boolean unloadWorld(@NotNull String identifier, boolean save) {
        return unloadWorld(identifier, save, true);
    }

    /**
     * Unloads a world, optionally without raising the unload events.
     *
     * <p>Deletion passes {@code fireEvents = false}. It is vetoed through
     * {@code MVWorldDeleteEvent} instead, and reported through {@code MVWorldDeletedEvent}.
     *
     * @param identifier the world identifier
     * @param save       whether to save chunks before unloading
     * @param fireEvents whether to raise the unload events
     * @return {@code true} if the world was unloaded or was not loaded to begin with
     */
    public boolean unloadWorld(@NotNull String identifier, boolean save, boolean fireEvents) {
        var world = Bukkit.getWorld(identifier);
        if (world == null) {
            markClosed(identifier);
            return true;
        }
        if (refusesUnload(identifier)) {
            return false;
        }

        // Snapshot before the cache entry is invalidated, so the post-event can still
        // describe what was unloaded. Null when the world has no managed row.
        var snapshot = getCachedWorld(identifier).map(MVWorld::toSnapshot).orElse(null);

        if (fireEvents && EventDispatch.fireSync(new MVWorldUnloadEvent(identifier, snapshot, save))) {
            logger.debug("Unload of world '{}' cancelled by a listener", identifier);
            return false;
        }

        if (!world.getPlayers().isEmpty()) {
            var refuge = refuge(world);
            world.getPlayers().forEach(player -> player.teleport(refuge));
        }

        var success = unloadBukkitWorld(world, save);
        if (success) {
            markClosed(identifier);
            logger.info("Unloaded world '{}'", identifier);
            if (fireEvents) {
                EventDispatch.fire(new MVWorldUnloadedEvent(identifier, snapshot, save), scheduler);
            }
        } else {
            logger.warn("Failed to unload world '{}'", identifier);
        }
        return success;
    }

    private void markClosed(@NotNull String identifier) {
        var row = worldCache.remove(identifier);
        if (row != null) {
            closedWorlds.put(identifier, row);
        }
    }

    /** Where players of a closing world go: the server's spawn, the default world only without one. */
    private @NotNull Location refuge(@NotNull World closing) {
        for (var candidate : worldCache.values()) {
            var spawn = candidate.isGlobalizedSpawn() ? candidate.getSpawnLocation() : null;
            var world = spawn == null ? null : Bukkit.getWorld(candidate.getIdentifier());
            if (world != null && !world.equals(closing)) {
                return new Location(world, spawn.getX(), spawn.getY(), spawn.getZ(), spawn.getYaw(), spawn.getPitch());
            }
        }
        return Bukkit.getWorlds().getFirst().getSpawnLocation();
    }

    /**
     * Unloads a world, treating a server that throws on the unload as
     * a failed unload instead of letting the exception escape the scheduler task, which
     * would leave the caller's future pending forever.
     *
     * @param world the world to unload
     * @param save  whether to save chunks first
     * @return {@code true} if the server unloaded the world
     */
    private boolean unloadBukkitWorld(@NotNull World world, boolean save) {
        try {
            return Bukkit.unloadWorld(world, save);
        } catch (Exception e) {
            logger.warn("Server refused to unload world '{}': {}", world.getName(), e.getMessage());
            return false;
        }
    }

    // ── Per-world runtime settings ──────────────────────────────────────────────

    /**
     * Applies a managed world's persisted runtime settings to the live Bukkit world.
     *
     * <p>Every setting is optional and skipped when unset, so a world that has never
     * been configured behaves exactly as before. Must run on the main thread.
     *
     * @param world   the live Bukkit world
     * @param mvWorld the managed row carrying the settings
     */
    public void applyWorldSettings(@NotNull World world, @NotNull MVWorld mvWorld) {
        applySpawnChunkRadius(world, mvWorld.isKeepSpawnLoaded());
        applyGameRules(world, mvWorld);
        applyDifficulty(world, mvWorld);
        applyTime(world, mvWorld);
        applyWeather(world, mvWorld);
    }

    /**
     * Sets {@code spawnChunkRadius} where the server still has it.
     *
     * <p>26.x removed spawn chunks together with the rule, so there is nothing to keep
     * resident and the call is a quiet no-op there.
     *
     * @param world     the live Bukkit world
     * @param keepSpawn {@code true} for the vanilla radius of 2, {@code false} for 0
     */
    private void applySpawnChunkRadius(@NotNull World world, boolean keepSpawn) {
        setRule(world, "spawnChunkRadius", keepSpawn ? "2" : "0");
    }

    /**
     * Sets a gamerule by any of its names, resolved through {@link GameRuleResolver}.
     *
     * <p>Avoids the deprecated {@code GameRule} constants. A rule the server does not
     * know is reported once per session at debug level, since the server build decides
     * which rules exist.
     *
     * @param world the live Bukkit world
     * @param name  the gamerule name, legacy camelCase or 26.x snake_case
     * @param value the value as a string
     */
    private void setRule(@NotNull World world, @NotNull String name, @NotNull String value) {
        var resolved = GameRuleResolver.resolve(name);
        if (resolved == null) {
            reportUnknownRule(name, world.getName());
            return;
        }
        if (!applyGameRule(world, resolved, value)) {
            logger.debug("Gamerule '{}' rejected value '{}' in world '{}'", name, value, world.getName());
        }
    }

    /**
     * Logs an unknown gamerule once per name and session at debug level.
     *
     * @param name      the gamerule name
     * @param worldName the world it was requested for
     */
    private void reportUnknownRule(@NotNull String name, @NotNull String worldName) {
        if (reportedUnknownRules.add(name.toLowerCase(Locale.ROOT))) {
            logger.debug("Gamerule '{}' does not exist on this server build - skipping (first seen in '{}')",
                    name, worldName);
        }
    }

    /**
     * Returns a gamerule's name as the server reports it, for example {@code advance_time}
     * on 26.x. Stored names from older builds keep resolving through
     * {@link #resolveGameRule(String)}.
     *
     * @param rule the gamerule
     * @return the gamerule name
     */
    public static @NotNull String gameRuleName(@NotNull GameRule<?> rule) {
        return GameRuleResolver.name(rule);
    }

    /**
     * Resolves a gamerule by its name, case-insensitively, accepting the legacy camelCase
     * names that 26.x renamed.
     *
     * @param name the gamerule name
     * @return the gamerule, or {@code null} if the server does not know it
     */
    public static @Nullable GameRule<?> resolveGameRule(@NotNull String name) {
        var resolved = GameRuleResolver.resolve(name);
        return resolved == null ? null : resolved.rule();
    }

    /**
     * Applies the managed gamerules, skipping any the server does not recognise or
     * whose value does not parse for the rule's type.
     *
     * @param world   the live Bukkit world
     * @param mvWorld the managed row
     */
    private void applyGameRules(@NotNull World world, @NotNull MVWorld mvWorld) {
        mvWorld.getGameRules().forEach((name, value) -> {
            var resolved = GameRuleResolver.resolve(name);
            if (resolved == null) {
                reportUnknownRule(name, mvWorld.getIdentifier());
                return;
            }
            if (!applyGameRule(world, resolved, value)) {
                logger.warn("Rejected gamerule value '{}={}' for world '{}'",
                        name, value, mvWorld.getIdentifier());
            }
        });
    }

    /**
     * Applies one gamerule, converting the stored string to the rule's value type.
     *
     * <p>Gamerules are either {@code Boolean} or {@code Integer}; anything else is
     * refused rather than guessed at. A boolean stored under a legacy name whose 26.x
     * replacement means the opposite is flipped.
     *
     * @param world    the live Bukkit world
     * @param resolved the resolved gamerule
     * @param value    the stored string value
     * @return {@code true} if the rule was applied
     */
    @SuppressWarnings("unchecked")
    private boolean applyGameRule(@NotNull World world, @NotNull GameRuleResolver.Resolved resolved,
                                  @NotNull String value) {
        var rule = resolved.rule();
        var type = rule.getType();
        if (type == Boolean.class) {
            boolean parsed = Boolean.parseBoolean(value.trim());
            return world.setGameRule((GameRule<Boolean>) rule, parsed != resolved.inverted());
        }
        if (type == Integer.class) {
            try {
                return world.setGameRule((GameRule<Integer>) rule, Integer.valueOf(value.trim()));
            } catch (NumberFormatException e) {
                return false;
            }
        }
        return false;
    }

    /**
     * Applies the per-world difficulty, if one is configured.
     *
     * @param world   the live Bukkit world
     * @param mvWorld the managed row
     */
    private void applyDifficulty(@NotNull World world, @NotNull MVWorld mvWorld) {
        var configured = mvWorld.getDifficulty();
        if (configured == null || configured.isBlank()) {
            return;
        }
        try {
            world.setDifficulty(Difficulty.valueOf(configured.trim().toUpperCase(Locale.ROOT)));
        } catch (IllegalArgumentException e) {
            logger.warn("Unknown difficulty '{}' for world '{}' - keeping server default",
                    configured, mvWorld.getIdentifier());
        }
    }

    /**
     * Pins the world's clock when a fixed time is configured.
     *
     * <p>Also disables {@code doDaylightCycle}, otherwise the time would drift away
     * from the pinned value between ticks of the holding task.
     *
     * @param world   the live Bukkit world
     * @param mvWorld the managed row
     */
    private void applyTime(@NotNull World world, @NotNull MVWorld mvWorld) {
        var fixed = mvWorld.getFixedTime();
        if (fixed == null) {
            return;
        }
        setRule(world, "doDaylightCycle", "false");
        world.setTime(fixed);
    }

    /**
     * Pins the world's weather when weather is locked.
     *
     * <p>Also disables {@code doWeatherCycle} so the pinned state holds without a
     * repeating task.
     *
     * @param world   the live Bukkit world
     * @param mvWorld the managed row
     */
    private void applyWeather(@NotNull World world, @NotNull MVWorld mvWorld) {
        if (!mvWorld.isWeatherLocked()) {
            return;
        }
        setRule(world, "doWeatherCycle", "false");
        var type = mvWorld.getWeatherType() == null
                ? "CLEAR"
                : mvWorld.getWeatherType().trim().toUpperCase(Locale.ROOT);
        switch (type) {
            case "RAIN" -> {
                world.setStorm(true);
                world.setThundering(false);
            }
            case "THUNDER" -> {
                world.setStorm(true);
                world.setThundering(true);
            }
            case "CLEAR" -> {
                world.setStorm(false);
                world.setThundering(false);
            }
            default -> logger.warn("Unknown weather type '{}' for world '{}' - leaving weather as-is",
                    type, mvWorld.getIdentifier());
        }
    }

    // ── World copy / deletion ───────────────────────────────────────────────────

    /**
     * Resolves the folder a world lives in, or will live in once it is created.
     *
     * <p>A loaded world reports its own folder. For a world that is not loaded the folder
     * is derived from the primary world's layout: its parent is {@code <level>/dimensions/minecraft}
     * on 26.x, where {@link WorldCreator} places every world keyed {@code minecraft:<name>},
     * and the world container on older builds. Deriving both the copy target and the delete
     * target from here is what keeps them identical to the folder the server loads. 26.x names
     * the folder after the world's key, which is lower case and has no spaces.
     *
     * <p>Call on the main / global region thread.
     *
     * @param name the world identifier
     * @return the absolute world folder
     */
    public @NotNull Path resolveWorldFolder(@NotNull String name) {
        var loaded = Bukkit.getWorld(name);
        if (loaded != null) {
            return loaded.getWorldPath().toAbsolutePath().normalize();
        }
        var worlds = Bukkit.getWorlds();
        Path parent = worlds.isEmpty()
                ? null
                : worlds.getFirst().getWorldPath().toAbsolutePath().normalize().getParent();
        if (parent == null) {
            parent = Bukkit.getWorldContainer().toPath().toAbsolutePath().normalize();
        }
        return parent.resolve(isKeyed(parent) ? keyOf(name) : name);
    }

    /** Whether the folder is the one where 26.x keeps its worlds, named after their keys. */
    private static boolean isKeyed(@NotNull Path parent) {
        return NamespacedKey.MINECRAFT.equals(String.valueOf(parent.getFileName())) && parent.getParent() != null
                && "dimensions".equals(String.valueOf(parent.getParent().getFileName()));
    }

    /** The key the server gives a world: lower case, without spaces, and its own ones for the main world's nether and end. */
    private static @NotNull String keyOf(@NotNull String name) {
        try {
            return new WorldCreator(name).key().getKey();
        } catch (IllegalArgumentException e) {
            return name;
        }
    }

    /**
     * Whether another plugin keeps the world under its own namespace, such as {@code lumen:island}. Only that plugin
     * can open it. Call on the main / global region thread.
     */
    private boolean isForeign(@NotNull String name) {
        var minecraft = Bukkit.getWorlds().getFirst().getWorldPath().toAbsolutePath().normalize().getParent();
        if (minecraft == null || !NamespacedKey.MINECRAFT.equals(String.valueOf(minecraft.getFileName()))) {
            return false;
        }
        try (var namespaces = Files.list(minecraft.getParent())) {
            return namespaces.filter(namespace -> !namespace.equals(minecraft))
                    .flatMap(namespace -> Stream.of(namespace.resolve(keyOf(name)),
                            namespace.resolve(keyOf(name).replaceFirst("^" + Pattern.quote(namespace.getFileName() + "_"), ""))))
                    .anyMatch(WorldFactory::looksLikeWorldFolder);
        } catch (IOException e) {
            logger.warn("Cannot list the worlds of other plugins: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Copies a world folder on disk into a new folder.
     *
     * <p>Only terrain and world data are copied: {@code region}, {@code entities},
     * {@code poi}, {@code data} and, on older builds, {@code level.dat} and the legacy
     * dimension folders. The world UUID ({@code uid.dat} or Paper's
     * {@code data/paper/metadata.dat}), {@code session.lock} and per-dimension runtime
     * files such as {@code chunk_tickets.dat} are skipped. A copy that fails halfway is
     * removed again, so the target never holds a half-written world.
     *
     * <p>Runs off the main thread. The source must not be loaded while it is copied,
     * because the server writes its data files in the background.
     *
     * @param source the world folder to copy
     * @param target the new world folder, which must not exist yet
     * @return a future completing with {@code true} if the copy succeeded
     */
    public @NotNull CompletableFuture<Boolean> copyWorldFiles(@NotNull Path source, @NotNull Path target) {
        return CompletableFuture.supplyAsync(() -> {
            if (!Files.isDirectory(source)) {
                logger.error("Cannot clone: world folder {} does not exist", source);
                return false;
            }
            if (Files.exists(target)) {
                logger.error("Cannot clone: target folder {} already exists", target);
                return false;
            }
            try {
                Files.walkFileTree(source, new WorldCopyVisitor(source, target));
                logger.info("Copied world folder {} to {}", source, target);
                return true;
            } catch (IOException e) {
                logger.error("Failed to copy world folder {} to {}: {}", source, target, e.getMessage());
                deleteTree(target);
                return false;
            }
        });
    }

    /**
     * Returns whether an entry of a world folder belongs in a clone.
     *
     * @param relative the entry's path relative to the world folder
     * @return {@code true} if the entry is copied
     */
    static boolean isCopiedOnClone(@NotNull Path relative) {
        if (relative.getNameCount() == 1 && !COPIED_TOP_LEVEL.contains(relative.toString())) {
            return false;
        }
        var name = relative.getFileName().toString();
        return !SKIPPED_ON_COPY.contains(name)
                && !name.endsWith(".tmp")
                && !name.endsWith("_old")
                && !relative.equals(PAPER_METADATA);
    }

    /**
     * Walks a world folder and copies the entries {@link #isCopiedOnClone(Path)} accepts.
     */
    private static final class WorldCopyVisitor extends SimpleFileVisitor<Path> {

        private final Path source;
        private final Path target;

        private WorldCopyVisitor(@NotNull Path source, @NotNull Path target) {
            this.source = source;
            this.target = target;
        }

        @Override
        public @NotNull FileVisitResult preVisitDirectory(@NotNull Path dir,
                                                          @NotNull BasicFileAttributes attrs) throws IOException {
            if (dir.equals(source)) {
                Files.createDirectories(target);
                return FileVisitResult.CONTINUE;
            }
            var relative = source.relativize(dir);
            if (!isCopiedOnClone(relative)) {
                return FileVisitResult.SKIP_SUBTREE;
            }
            Files.createDirectories(target.resolve(relative));
            return FileVisitResult.CONTINUE;
        }

        @Override
        public @NotNull FileVisitResult visitFile(@NotNull Path file,
                                                  @NotNull BasicFileAttributes attrs) throws IOException {
            var relative = source.relativize(file);
            if (isCopiedOnClone(relative)) {
                Files.copy(file, target.resolve(relative), StandardCopyOption.COPY_ATTRIBUTES);
            }
            return FileVisitResult.CONTINUE;
        }
    }

    /**
     * Deletes a world folder from disk.
     *
     * <p>The folder has to be named after the world and look like a world folder
     * ({@code region}, {@code data} or {@code level.dat} inside), otherwise nothing is
     * deleted. Windows can keep region files locked for a moment after an unload, so a
     * partial delete is retried a few times before it is reported.
     *
     * @param worldName the world identifier
     * @param folder    the resolved world folder, see {@link #resolveWorldFolder(String)}
     * @return a future completing with {@code true} once the folder is gone
     */
    public @NotNull CompletableFuture<Boolean> deleteWorldFiles(@NotNull String worldName, @NotNull Path folder) {
        var result = deleteFolder(worldName, folder);
        for (var ending : ASIDE_ENDINGS) {
            var aside = besides(folder, ending);
            if (Files.exists(aside)) {
                result = result.thenCombine(deleteAttempt(worldName, aside, 1), Boolean::logicalAnd);
            }
        }
        return result;
    }

    private @NotNull CompletableFuture<Boolean> deleteFolder(@NotNull String worldName, @NotNull Path folder) {
        if (!Files.exists(folder)) {
            logger.debug("World folder {} does not exist, nothing to delete", folder);
            return CompletableFuture.completedFuture(true);
        }
        if (isEmptyFolder(folder)) {
            logger.info("World folder {} is empty and stays, for example because a disk is mounted there", folder);
            return CompletableFuture.completedFuture(true);
        }
        if (!isOwnFolder(worldName, folder)) {
            return CompletableFuture.completedFuture(false);
        }
        return deleteAttempt(worldName, folder, 1);
    }

    /**
     * Whether the folder can go with the world: it is gone or empty, or it is the world's own folder. Logs the
     * refusal. Ask this before anything of the world is deleted.
     */
    public boolean mayDelete(@NotNull String worldName, @NotNull Path folder) {
        return !Files.exists(folder) || isEmptyFolder(folder) || isOwnFolder(worldName, folder);
    }

    private boolean isOwnFolder(@NotNull String worldName, @NotNull Path folder) {
        var fileName = folder.getFileName();
        if (fileName == null || !folder.equals(folder.normalize()) || !looksLikeWorldFolder(folder)
                || !(fileName.toString().equalsIgnoreCase(worldName)
                || fileName.toString().equals(worldName.toLowerCase(Locale.ROOT).replace(' ', '_')))) {
            logger.warn("Refusing to delete {} for world '{}': not a world folder of that name", folder, worldName);
            return false;
        }
        var other = getKnownWorlds().stream().map(MVWorld::getIdentifier)
                .filter(known -> !known.equals(worldName) && resolveWorldFolder(known).equals(folder)).findFirst()
                .orElseGet(() -> otherWorldIn(worldName, folder));
        if (other != null) {
            logger.warn("Refusing to delete {} for world '{}': it also belongs to world '{}'", folder, worldName, other);
        }
        return other == null;
    }

    /** Whether a managed world has this very folder as its own, as one with such a name from an older version can. */
    private boolean isManagedFolder(@NotNull Path folder) {
        return getKnownWorlds().stream().anyMatch(world -> resolveWorldFolder(world.getIdentifier()).equals(folder));
    }

    /**
     * Renames what a deleted world of this name left behind, before a new world takes the name. It would be taken for
     * the new world's own land otherwise. Call on the main / global region thread.
     *
     * @throws UncheckedIOException when a folder cannot be renamed; the new world must not be made then
     */
    public void retireLeftovers(@NotNull String name) {
        ASIDE_ENDINGS.forEach(ending -> retire(besides(resolveWorldFolder(name), ending), name));
    }

    private void retire(@NotNull Path leftover, @NotNull String name) {
        if (!Files.exists(leftover) || isManagedFolder(leftover)) {
            return;
        }
        var target = leftover.resolveSibling(leftover.getFileName() + ".unused-" + System.currentTimeMillis());
        try {
            Files.move(leftover, target);
        } catch (IOException e) {
            throw new UncheckedIOException("cannot rename " + leftover, e);
        }
        logger.warn("{} was left from an earlier world '{}'. It is now {} and can be deleted", leftover, name, target);
    }

    /** The name of another open world whose files lie in the folder, seen through links. */
    private static @Nullable String otherWorldIn(@NotNull String worldName, @NotNull Path folder) {
        var own = Bukkit.getWorld(worldName);
        var root = realPath(folder);
        return Bukkit.getWorlds().stream()
                .filter(world -> !world.equals(own) && realPath(world.getWorldPath()).startsWith(root))
                .map(World::getName).findFirst().orElse(null);
    }

    private static @NotNull Path realPath(@NotNull Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private static @NotNull Path besides(@NotNull Path folder, @NotNull String ending) {
        return folder.resolveSibling(folder.getFileName() + ending);
    }

    /** Where the old folder of a world waits while the world is reset. */
    private static @NotNull Path asideOf(@NotNull Path folder) {
        return besides(folder, RESET_ASIDE);
    }

    /**
     * Whether a reset was broken off: the world has no folder, and its old one lies aside. Call on the main /
     * global region thread.
     */
    public boolean isResetUnfinished(@NotNull String name) {
        return isNotOnDisk(name) && looksLikeWorldFolder(asideOf(resolveWorldFolder(name)));
    }

    /**
     * Whether a deletion was broken off before the row went: the world has no folder, and its own one lies aside.
     * Call on the main / global region thread.
     */
    public boolean isDeletionUnfinished(@NotNull String name) {
        return isNotOnDisk(name) && looksLikeWorldFolder(besides(resolveWorldFolder(name), DELETE_ASIDE));
    }

    /** Moves the folder of a reset world aside in one step, so that a stopped server never leaves half a world. */
    public @NotNull CompletableFuture<Void> moveAside(@NotNull Path folder) {
        return CompletableFuture.runAsync(() -> {
            if (Files.exists(asideOf(folder).resolve(RESET_FAILED))) {
                throw new IllegalStateException(asideOf(folder) + " still holds the world from before a failed reset. "
                        + "Move it away first");
            }
            if (!deleteTree(asideOf(folder))) {
                throw new IllegalStateException("cannot delete the old folder " + asideOf(folder));
            }
            deleteQuietly(folder.resolve(RESET_FAILED));
        }).thenCompose(v -> move(folder, asideOf(folder), 1));
    }

    /**
     * Moves the folder of a world aside before its row is deleted, so that a stopped server never leaves a folder that
     * a new world of that name would open. A folder that cannot be moved, such as a mounted disk, stays in place.
     */
    public @NotNull CompletableFuture<Void> moveAsideForDeletion(@NotNull Path folder) {
        var aside = besides(folder, DELETE_ASIDE);
        return CompletableFuture.supplyAsync(() -> looksLikeWorldFolder(folder) && deleteTree(aside))
                .thenCompose(ready -> ready ? move(folder, aside, 1) : CompletableFuture.completedFuture(null))
                .exceptionally(ex -> {
                    logger.info("World folder {} cannot be moved and is deleted where it is ({})", folder, ex.getMessage());
                    return null;
                });
    }

    /** Undoes {@link #moveAsideForDeletion}. */
    public @NotNull CompletableFuture<Void> putBackDeleted(@NotNull Path folder) {
        var aside = besides(folder, DELETE_ASIDE);
        return Files.exists(aside) ? move(aside, folder, 1) : CompletableFuture.completedFuture(null);
    }

    /** Undoes {@link #moveAside}. */
    public @NotNull CompletableFuture<Void> putBack(@NotNull Path folder) {
        return move(asideOf(folder), folder, 1).thenRun(() -> deleteQuietly(folder.resolve(RESET_FAILED)));
    }

    /**
     * Notes in the folder set aside that its world is not reset after all, so that the next start gives it back
     * instead of finishing the reset. Never fails: without the note the owner is told to move the folder.
     */
    public @NotNull CompletableFuture<Void> markResetFailed(@NotNull Path folder) {
        return CompletableFuture.runAsync(() -> {
            try {
                Files.writeString(asideOf(folder).resolve(RESET_FAILED), "");
            } catch (IOException e) {
                logger.error("The reset failed and {} cannot be marked ({}). If it is still there, rename it to {} before "
                                + "the next start, which would finish the reset otherwise", asideOf(folder),
                        e.getMessage(), folder);
            }
        });
    }

    /** Whether the old folder of a world lies aside after a failed reset. Call on the main / global region thread. */
    public boolean isResetFailed(@NotNull String name) {
        return isResetUnfinished(name)
                && Files.exists(asideOf(resolveWorldFolder(name)).resolve(RESET_FAILED));
    }

    /**
     * Deletes the old folder of a world whose reset is done. It gets another name first, so that one that cannot be
     * deleted is never taken for a reset that was broken off. Keeps the folder of a failed reset, and everything while
     * the new folder is not on disk. Call on the main / global region thread.
     */
    public @NotNull CompletableFuture<Boolean> deleteAside(@NotNull String name) {
        var folder = resolveWorldFolder(name);
        var aside = asideOf(folder);
        var done = besides(folder, RESET_DONE);
        if (looksLikeWorldFolder(folder)) {
            try {
                retire(besides(folder, DELETE_ASIDE), name);
            } catch (UncheckedIOException e) {
                logger.warn("World '{}': {}. Move it away by hand", name, e.getMessage());
            }
        }
        if (!looksLikeWorldFolder(folder) || isManagedFolder(aside) || isManagedFolder(done)
                || (!Files.exists(aside) && !Files.exists(done))) {
            return CompletableFuture.completedFuture(true);
        }
        if (Files.exists(aside.resolve(RESET_FAILED))) {
            logger.warn("{} holds world '{}' from before a failed reset and is kept. Move it away or delete it by hand",
                    aside, name);
            return CompletableFuture.completedFuture(true);
        }
        return CompletableFuture.supplyAsync(() -> deleteTree(done))
                .thenCompose(gone -> gone && Files.exists(aside) ? move(aside, done, 1)
                        : CompletableFuture.completedFuture(null))
                .thenCompose(v -> Files.exists(done) ? deleteAttempt(name, done, 1)
                        : CompletableFuture.completedFuture(true))
                .exceptionally(ex -> {
                    logger.warn("The old folder {} of world '{}' cannot be deleted: {}", aside, name, ex.getMessage());
                    return false;
                });
    }

    /** Windows can keep region files locked for a moment after an unload, so a move is tried again. */
    private @NotNull CompletableFuture<Void> move(@NotNull Path from, @NotNull Path to, int attempt) {
        return CompletableFuture.runAsync(() -> {
            try {
                Files.move(from, to);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }, executorFor(attempt)).exceptionallyCompose(ex -> attempt < DELETE_ATTEMPTS
                ? move(from, to, attempt + 1)
                : CompletableFuture.failedFuture(ex));
    }

    private static @NotNull Executor executorFor(int attempt) {
        return attempt == 1
                ? ForkJoinPool.commonPool()
                : CompletableFuture.delayedExecutor(DELETE_RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
    }

    /** Whether nothing but folders lies in the folder. */
    private static boolean isEmptyFolder(@NotNull Path folder) {
        try (var entries = Files.walk(folder)) {
            return entries.allMatch(entry -> Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS));
        } catch (IOException | UncheckedIOException e) {
            return false;
        }
    }

    /** An empty {@code region} or {@code data} folder, such as the place of a disk that is not mounted, is no world. */
    private static boolean looksLikeWorldFolder(@NotNull Path folder) {
        return hasEntries(folder.resolve("region")) || hasEntries(folder.resolve("data"))
                || Files.isRegularFile(folder.resolve("level.dat"));
    }

    private static boolean hasEntries(@NotNull Path folder) {
        try (var entries = Files.list(folder)) {
            return entries.findAny().isPresent();
        } catch (IOException e) {
            return Files.isDirectory(folder);
        }
    }

    private @NotNull CompletableFuture<Boolean> deleteAttempt(@NotNull String worldName,
                                                              @NotNull Path folder,
                                                              int attempt) {
        return CompletableFuture.supplyAsync(() -> deleteTree(folder), executorFor(attempt)).thenCompose(done -> {
            if (Boolean.TRUE.equals(done)) {
                logger.info("Deleted world folder {} of '{}'", folder, worldName);
                return CompletableFuture.completedFuture(true);
            }
            if (attempt >= DELETE_ATTEMPTS) {
                logger.warn("Could not fully delete world folder {} of '{}' after {} attempts",
                        folder, worldName, attempt);
                return CompletableFuture.completedFuture(false);
            }
            return deleteAttempt(worldName, folder, attempt + 1);
        });
    }

    /**
     * Deletes a directory tree, best effort.
     *
     * @param root the directory to delete
     * @return {@code true} if the directory no longer exists
     */
    private boolean deleteTree(@NotNull Path root) {
        if (!Files.exists(root)) {
            return true;
        }
        try (var walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(this::deleteQuietly);
        } catch (IOException | UncheckedIOException e) {
            logger.debug("Could not walk {} for deletion: {}", root, e.getMessage());
        }
        return !Files.exists(root);
    }

    private void deleteQuietly(@NotNull Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException e) {
            logger.debug("Could not delete {}: {}", path, e.getMessage());
        }
    }

    // ── Cache operations ────────────────────────────────────────────────────────

    /**
     * Returns a cached world by its identifier.
     *
     * @param identifier the world name
     * @return the cached world, or empty if not found
     */
    public @NotNull Optional<MVWorld> getCachedWorld(@NotNull String identifier) {
        return Optional.ofNullable(worldCache.get(identifier));
    }

    /** Takes up every managed world that another plugin has opened while this one was starting. */
    public void takeUpOpenWorlds() {
        Bukkit.getWorlds().forEach(this::worldOpened);
    }

    /** Takes up a managed world that another plugin has opened. */
    public void worldOpened(@NotNull World world) {
        var row = closedWorlds.get(world.getName());
        if (row != null) {
            cacheWorld(row);
        }
    }

    /** Returns a managed world by its identifier, whether it is open or not. */
    public @NotNull Optional<MVWorld> getKnownWorld(@NotNull String identifier) {
        return getCachedWorld(identifier).or(() -> Optional.ofNullable(closedWorlds.get(identifier)));
    }

    /** Returns all managed worlds, also those that are not open. */
    public @NotNull Collection<MVWorld> getKnownWorlds() {
        var known = new HashMap<>(closedWorlds);
        known.putAll(worldCache);
        return known.values();
    }

    /**
     * Adds or replaces a world in the cache. A world that is known as closed stays closed until it is open.
     *
     * @param world the world to cache
     */
    public void cacheWorld(@NotNull MVWorld world) {
        if (Bukkit.getWorld(world.getIdentifier()) == null
                && closedWorlds.replace(world.getIdentifier(), world) != null) {
            return;
        }
        closedWorlds.remove(world.getIdentifier());
        worldCache.put(world.getIdentifier(), world);
    }

    /**
     * Forgets a world that is no longer managed.
     *
     * @param identifier the world name
     */
    public void invalidateCache(@NotNull String identifier) {
        closedWorlds.remove(identifier);
        worldCache.remove(identifier);
    }

    /**
     * Clears the entire world cache.
     */
    public void clearCache() {
        worldCache.clear();
    }

    /**
     * Refreshes the cache from the database.
     *
     * @return a future that completes when the cache is refreshed
     */
    public @NotNull CompletableFuture<Void> refreshCache() {
        return repository.findAllAsync().thenAccept(worlds -> {
            worldCache.clear();
            worlds.forEach(this::cacheWorld);
            logger.info("Refreshed world cache ({} entries)", worlds.size());
        }).exceptionally(ex -> {
            logger.error("Failed to refresh world cache", ex);
            return null;
        });
    }

    /**
     * Returns an unmodifiable view of all cached worlds.
     *
     * @return all cached world entities
     */
    public @NotNull Collection<MVWorld> getAllCachedWorlds() {
        return Collections.unmodifiableCollection(worldCache.values());
    }

    // ── Query helpers ───────────────────────────────────────────────────────────

    /**
     * Checks whether a world with the given name is loaded in Bukkit.
     *
     * @param identifier the world name
     * @return {@code true} if the world is loaded
     */
    public boolean isWorldLoaded(@NotNull String identifier) {
        return Bukkit.getWorld(identifier) != null;
    }

    /**
     * Returns the Bukkit world for the given identifier.
     *
     * @param identifier the world name
     * @return the Bukkit world, or empty if not loaded
     */
    public @NotNull Optional<World> getBukkitWorld(@NotNull String identifier) {
        return Optional.ofNullable(Bukkit.getWorld(identifier));
    }

}
