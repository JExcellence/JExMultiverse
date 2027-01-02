package de.jexcellence.multiverse;

import com.raindropcentral.commands.CommandFactory;
import com.raindropcentral.commands.v2.argument.ArgumentTypeRegistry;
import de.jexcellence.jehibernate.core.JEHibernate;
import de.jexcellence.jexplatform.JExPlatform;
import de.jexcellence.jexplatform.database.DatabaseSettings;
import de.jexcellence.jexplatform.gui.style.GensPanelOpener;
import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.jexplatform.logging.LogLevel;
import de.jexcellence.jexplatform.schematic.edit.SchematicEditor;
import de.jexcellence.jexplatform.schematic.edit.SelectionBorderService;
import de.jexcellence.jexplatform.schematic.edit.SelectionService;
import de.jexcellence.jexplatform.utility.workload.WorkloadExecutor;
import de.jexcellence.multiverse.api.MultiverseProvider;
import de.jexcellence.multiverse.api.event.MVWorldsReadyEvent;
import de.jexcellence.multiverse.config.SpawnAliasUpdate;
import de.jexcellence.multiverse.database.LeftoverTransactions;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.event.EventDispatch;
import de.jexcellence.multiverse.command.EnvironmentArgumentType;
import de.jexcellence.multiverse.command.MultiverseHandler;
import de.jexcellence.multiverse.command.PlotArgumentType;
import de.jexcellence.multiverse.command.PlotFlagArgumentType;
import de.jexcellence.multiverse.command.PlotHandler;
import de.jexcellence.multiverse.command.R18nCommandMessages;
import de.jexcellence.multiverse.command.SpawnHandler;
import de.jexcellence.multiverse.command.WallMaterialArgumentType;
import de.jexcellence.multiverse.command.WorldArgumentType;
import de.jexcellence.multiverse.config.TranslationKeyMerger;
import de.jexcellence.multiverse.database.repository.PlotFlagRepository;
import de.jexcellence.multiverse.database.repository.PlotMemberRepository;
import de.jexcellence.multiverse.database.repository.PlotRepository;
import de.jexcellence.multiverse.listener.PlotFlagListener;
import de.jexcellence.multiverse.listener.PlotProtectionListener;
import de.jexcellence.multiverse.listener.PlotRoadListener;
import de.jexcellence.multiverse.listener.WorldProtectionListener;
import de.jexcellence.multiverse.listener.SelectionWandListener;
import de.jexcellence.multiverse.service.PlotGridSurvey;
import de.jexcellence.multiverse.service.PlotService;
import de.jexcellence.multiverse.database.repository.MVWorldRepository;
import de.jexcellence.multiverse.factory.WorldFactory;
import de.jexcellence.multiverse.listener.SpawnListener;
import de.jexcellence.multiverse.service.MultiverseEdition;
import de.jexcellence.multiverse.service.MultiverseService;
import de.jexcellence.multiverse.view.MultiverseEditorView;
import de.jexcellence.multiverse.view.MultiverseGameRulesView;
import de.jexcellence.multiverse.view.MultiverseListView;
import de.jexcellence.multiverse.view.PlotMembersView;
import de.jexcellence.multiverse.view.PlotMenuView;
import me.devnatan.inventoryframework.ViewFrame;
import java.io.File;
import java.io.IOException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Properties;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;

/**
 * Core API entry point for JExMultiverse. Manages plugin lifecycle, database,
 * world management, and service registration across Free and Premium editions.
 *
 * <p>Each edition subclass provides {@link #metricsId()} and {@link #edition()}.
 * All wiring is handled here: JExPlatform for infrastructure, JEHibernate for the
 * data layer, and MultiverseService for the public API.
 *
 * @author JExcellence
 * @since 3.0.0
 */
public abstract class JExMultiverse {

    private final JavaPlugin plugin;
    private final String edition;

    private JExPlatform platform;
    private JEHibernate jeHibernate;
    private MultiverseService multiverseService;
    private WorldFactory worldFactory;
    private MVWorldRepository worldRepository;
    private PlotService plotService;
    private ViewFrame viewFrame;
    private JExLogger logger;
    private SelectionService selectionService;

    protected JExMultiverse(@NotNull JavaPlugin plugin, @NotNull String edition) {
        this.plugin = plugin;
        this.edition = edition;
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────────

    /**
     * Called during server load phase. Builds the platform (synchronous components
     * become available immediately).
     */
    public void onLoad() {
        platform = JExPlatform.builder(plugin)
                .withLogLevel(LogLevel.INFO)
                .enableTranslations("en_US", "de_DE")
                .enableMetrics(metricsId())
                .build();

        logger = platform.logger();
        logger.info("Loading JExMultiverse {} Edition", edition);

        // Clean up stale uid.dat files from worlds declared in bukkit.yml
        // BEFORE Bukkit loads them. If a uid.dat from a previous run exists,
        // CraftServer will detect a UUID collision and refuse to load the world.
        // This must happen in onLoad() (before world loading) not onEnable().
        cleanupStaleUidFiles();
    }

    /**
     * Enables the multiverse plugin: initializes database, repositories, services,
     * views, and auto-discovers commands and listeners.
     */
    public void onEnable() {
        logger.info("Enabling JExMultiverse {} Edition...", edition);

        // Suppress world lifecycle events until step 5. Worlds are loaded and adopted
        // in step 2, before our listeners exist and before other plugins are
        // necessarily enabled, so those events would reach nobody. Reset explicitly
        // rather than relying on static init, so a plugin reload starts clean.
        EventDispatch.bootstrapStart();

        // Merge any new translation keys from the JAR into existing on-disk
        // YAML files BEFORE R18n loads. R18nManager only extracts when a
        // file is missing, so plugin upgrades that ship new keys never reach
        // disk otherwise - admins keep seeing "missing key" placeholders.
        TranslationKeyMerger.mergeAll(plugin,
                "translations/en_US.yml",
                "translations/de_DE.yml");

        // Capture the main-thread context classloader NOW.
        // JEDependency.initializeWithRemapping() sets the dependency classloader as the
        // context classloader of the main thread during onLoad(). ForkJoinPool worker
        // threads inherit the JVM default (system classloader) and cannot see injected
        // libraries. Propagating the captured loader fixes that.
        final ClassLoader dependencyClassLoader = Thread.currentThread().getContextClassLoader();

        // thenRunAsync (not thenRun) is critical here. initializeServices()
        // .join()s on world-load tasks that have to execute on the main
        // thread. If thenRun ran on the main thread (which happens whenever
        // platform.initialize() completes synchronously or completes on
        // main during plugin enable), .join() would deadlock waiting for
        // main-thread tasks the same blocked main thread is supposed to
        // run - and we'd never reach registerCommands(), so the entire
        // /mv + /plot tree would silently never register.
        platform.initialize()
                .thenRunAsync(() -> {
                    Thread.currentThread().setContextClassLoader(dependencyClassLoader);
                    logger.info("[init] step 1/5 - database");
                    initializeDatabase();
                    logger.info("[init] step 2/5 - services + world cache");
                    initializeServices();
                    logger.info("[init] step 3/5 - views");
                    registerViews();
                    logger.info("[init] step 4/5 - commands");
                    registerCommands();
                    logger.info("[init] step 5/5 - listeners");
                    registerListeners();
                    worldFactory.takeUpOpenWorlds();
                    announceWorldsReady();
                    logger.info("JExMultiverse {} Edition enabled", edition);
                })
                .exceptionally(ex -> {
                    logger.error("Failed to enable JExMultiverse ({}): {}", edition, ex.getMessage());
                    plugin.getServer().getPluginManager().disablePlugin(plugin);
                    return null;
                });
    }

    /**
     * Disables the multiverse plugin, unregistering services and releasing resources.
     */
    public void onDisable() {
        if (multiverseService != null) {
            Bukkit.getServicesManager().unregister(MultiverseProvider.class, multiverseService);
        }
        if (jeHibernate != null) jeHibernate.close();
        if (platform != null) platform.shutdown();
        logger.info("JExMultiverse {} Edition disabled", edition);
    }

    /**
     * Returns the bStats service ID for this edition.
     *
     * @return the metrics service ID, or {@code 0} if metrics are disabled
     */
    protected abstract int metricsId();

    /**
     * Returns the edition descriptor for this build.
     *
     * @return the multiverse edition
     */
    protected abstract MultiverseEdition edition();

    /**
     * Scans bukkit.yml for worlds with JExMultiverse generators and deletes
     * their uid.dat files if present. This prevents 'duplicate world' errors
     * when Bukkit loads worlds from bukkit.yml that were created via the
     * pending-restart path (skeleton + bukkit.yml entry written, but world
     * never loaded at runtime).
     *
     * <p>Also removes bukkit.yml entries for NETHER and THE_END worlds that
     * were incorrectly declared as top-level worlds. On Folia, these are
     * auto-created as companion worlds of the overworld and must NOT be
     * declared separately - doing so causes UUID collisions.
     *
     * <p>Must run in onLoad() BEFORE Bukkit's world-loading phase.
     */
    private void cleanupStaleUidFiles() {
        try {
            final File bukkitYml = new File("bukkit.yml");
            if (!bukkitYml.exists()) return;

            final YamlConfiguration config =
                    YamlConfiguration.loadConfiguration(bukkitYml);
            final var worldsSection = config.getConfigurationSection("worlds");
            if (worldsSection == null) return;

            boolean configDirty = false;
            for (final String worldName : new ArrayList<>(worldsSection.getKeys(false))) {
                final String generator = worldsSection.getString(worldName + ".generator");
                if (generator == null || !generator.startsWith("JExMultiverse:")) continue;

                if (worldName.endsWith("_nether") || worldName.endsWith("_the_end")) {
                    config.set("worlds." + worldName, null);
                    configDirty = true;
                    logger.info("[startup] Removed stale bukkit.yml entry for Folia companion world '{}'", worldName);
                } else {
                    deleteStaleUidDat(worldName);
                }
            }

            if (configDirty) {
                config.save(bukkitYml);
                logger.info("[startup] Saved bukkit.yml after removing stale companion world entries");
            }
        } catch (final Exception ex) {
            logger.warn("[startup] Failed to clean up stale uid.dat files: {}", ex.getMessage());
        }
    }

    private void deleteStaleUidDat(@NotNull String worldName) {
        final File uidDat = WorldFactory.legacyFolder(worldName).resolve("uid.dat").toFile();
        if (uidDat.exists()) {
            try {
                java.nio.file.Files.delete(uidDat.toPath());
                logger.debug("[startup] Deleted stale uid.dat for world '{}'", worldName);
            } catch (java.io.IOException ex) {
                logger.warn("[startup] Could not delete uid.dat for world '{}': {}", worldName, ex.getMessage());
            }
        }
    }

    // ── Initialization pipeline ─────────────────────────────────────────────────

    private void initializeDatabase() {
        // Copy default config files to the data folder if they don't already exist.
        // JExCommand reads the command files from the data folder once they exist there,
        // so a change to a bundled one needs an update step for existing servers.
        saveDefaultResource("database/hibernate.properties");
        saveDefaultResource("database/log4j.properties");
        saveDefaultResource("config.yml");
        // Translation files are extracted earlier (in onEnable, before
        // platform.initialize) by TranslationKeyMerger so R18n sees the
        // merged keys on first load.
        saveDefaultResource("commands/multiverse.yml");
        saveDefaultResource("commands/spawn.yml");
        updateSpawnAliases();
        saveDefaultResource("commands/plot.yml");

        Properties settings = DatabaseSettings.load(plugin.getDataFolder(), logger::warn);
        try {
            LeftoverTransactions.clear(settings);
        } catch (SQLException ex) {
            logger.warn("Could not look for unfinished writes in the database: {}", ex.getMessage());
        }
        jeHibernate = JEHibernate.builder()
                .configuration(config -> config.fromProperties(settings))
                .scanPackages("de.jexcellence.multiverse.database")
                .build();

        logger.info("Database initialized");
    }

    private void updateSpawnAliases() {
        try {
            if (SpawnAliasUpdate.apply(plugin.getDataFolder().toPath().resolve("commands").resolve("spawn.yml"))) {
                logger.info("Added /hub, /lobby and /l to commands/spawn.yml");
            }
        } catch (IOException ex) {
            logger.warn("Could not add /hub, /lobby and /l to commands/spawn.yml: {}", ex.getMessage());
        }
    }

    /**
     * Saves a resource from the JAR to the plugin data folder if it does not already exist.
     *
     * @param resourcePath the resource path relative to the JAR root (use forward slashes)
     */
    private void saveDefaultResource(@NotNull String resourcePath) {
        var target = new java.io.File(plugin.getDataFolder(), resourcePath.replace('/', java.io.File.separatorChar));
        if (!target.exists()) {
            plugin.saveResource(resourcePath, false);
        }
    }

    private void initializeServices() {
        var repos = jeHibernate.repositories();
        worldRepository = repos.get(MVWorldRepository.class);
        var plotRepository = repos.get(PlotRepository.class);
        var plotMemberRepository = repos.get(PlotMemberRepository.class);
        var plotFlagRepository = repos.get(PlotFlagRepository.class);

        worldFactory = new WorldFactory(plugin, worldRepository, logger, platform.scheduler());
        multiverseService = new MultiverseService(
                edition(), worldRepository, worldFactory, logger, plugin, platform.scheduler());
        plotService = new PlotService(multiverseService, worldFactory, plotRepository,
                plotMemberRepository, plotFlagRepository, logger, plugin);
        // Late-bind plot service into the multiverse service so the public
        // API can answer plotOwnership / canBuild / getPlotFlag.
        multiverseService.attachPlotService(plotService);
        var gridSurvey = new PlotGridSurvey(worldFactory, plotService, worldRepository, logger);
        multiverseService.attachGridSurvey(gridSurvey);

        Bukkit.getServicesManager().register(
                MultiverseProvider.class, multiverseService, plugin, ServicePriority.Normal);

        try {
            worldFactory.loadAllWorlds().join();
            // After loading all persisted worlds, scan for and adopt companion worlds
            // that were created at runtime but not yet tracked by JExMultiverse
            multiverseService.adoptCompanionWorldsOnStartup().join();
            plotService.loadAll().join();
            multiverseService.finishResets().join();
            gridSurvey.storeMissingGrids().join();
        } finally {
            multiverseService.markReady();
        }
        logger.info("Multiverse + plot services ready");
    }

    @SuppressWarnings("UnstableApiUsage")
    private void registerViews() {
        viewFrame = ViewFrame
                .create(plugin)
                .with(new MultiverseEditorView())
                .with(new MultiverseGameRulesView())
                .with(new MultiverseListView())
                .with(new PlotMenuView())
                .with(new PlotMembersView())
                .defaultConfig(config -> {
                    config.cancelOnClick();
                    config.cancelOnDrag();
                    config.cancelOnDrop();
                    config.cancelOnPickup();
                    config.interactionDelay(Duration.ofMillis(100));
                })
                .disableMetrics()
                .register();
        logger.info("ViewFrame registered");
    }

    private void registerCommands() {
        // WorldEdit-free region toolkit: per-player selections + a lag-free,
        // tick-budgeted editor sharing JExPlatform's WorkloadExecutor (2.5 ms/tick).
        selectionService = new SelectionService(plugin);
        var workloadExecutor = new WorkloadExecutor();
        platform.scheduler().runRepeating(workloadExecutor, 1L, 1L);
        var schematicEditor = new SchematicEditor(logger, workloadExecutor,
                worldFactory.schematics().platform());
        // Live particle wireframe of the pos1↔pos2 selection (toggle: /mv selection).
        var selectionBorder = new SelectionBorderService(
                selectionService, platform.scheduler());
        Bukkit.getPluginManager().registerEvents(selectionBorder, plugin);

        var factory = new CommandFactory(plugin, this);

        // Shared argument type registry - defaults + the plugin-specific types.
        var registry = ArgumentTypeRegistry.defaults()
                .register(WorldArgumentType.of(worldFactory))
                .register(EnvironmentArgumentType.create())
                .register(PlotArgumentType.of(plotService))
                .register(PlotFlagArgumentType.create())
                .register(WallMaterialArgumentType.create());

        // Shared i18n bridge - all framework & plugin keys route through R18nManager.
        var messages = new R18nCommandMessages();

        // Register each YAML tree against its handler map. The return value is
        // checked, because registerTree answers null when the tree fails to load and
        // logs the cause through JExCommand's own logger - which does not reliably
        // reach the console. /multiverse silently did not exist for a while because a
        // single unknown argument type failed the whole tree and nothing said so.
        reportTree("multiverse", factory.registerTree("commands/multiverse.yml",
                new MultiverseHandler(
                        multiverseService, worldFactory, viewFrame, plugin,
                        new MultiverseHandler.SelectionTools(
                                selectionService, schematicEditor, workloadExecutor, selectionBorder)).handlerMap(),
                messages, registry));
        reportTree("spawn", factory.registerTree("commands/spawn.yml",
                new SpawnHandler(
                        multiverseService, plugin).handlerMap(),
                messages, registry));
        reportTree("plot", factory.registerTree("commands/plot.yml",
                new PlotHandler(plotService, multiverseService, viewFrame, plugin).handlerMap(),
                messages, registry));
    }

    /**
     * Says whether a command tree actually registered.
     *
     * @param label the command name
     * @param tree  what {@code registerTree} returned; {@code null} means it failed
     */
    private void reportTree(@NotNull String label, @Nullable Object tree) {
        if (tree == null) {
            logger.error("/{} FAILED to register - the command will not exist. "
                    + "A JExCommand parse error above names the cause.", label);
            return;
        }
        logger.info("Registered /{}", label);
    }

    /**
     * Opens event dispatch and announces the managed world set.
     *
     * <p>Runs as the last step of enable. Everything before this point loaded worlds
     * with no listeners attached, so consumers get one {@code MVWorldsReadyEvent}
     * carrying the full set instead of a burst of per-world events nobody could have
     * received. Also lets consumers reconcile worlds that vanished while the server
     * was offline.
     */
    private void announceWorldsReady() {
        EventDispatch.bootstrapComplete();
        var snapshots = worldFactory.getAllCachedWorlds().stream()
                .map(MVWorld::toSnapshot)
                .toList();
        platform.scheduler().runSync(() ->
                Bukkit.getPluginManager().callEvent(new MVWorldsReadyEvent(snapshots)));
        logger.info("[init] announced {} managed world(s) to listeners", snapshots.size());
    }

    private void registerListeners() {
        var pm = Bukkit.getPluginManager();
        pm.registerEvents(new SpawnListener(worldFactory, logger), plugin);
        pm.registerEvents(new GensPanelOpener(), plugin);
        pm.registerEvents(new PlotProtectionListener(plotService, multiverseService), plugin);
        pm.registerEvents(new PlotFlagListener(plotService), plugin);
        pm.registerEvents(new PlotRoadListener(plotService), plugin);
        pm.registerEvents(new SelectionWandListener(selectionService), plugin);
        pm.registerEvents(multiverseService.buildMode(), plugin);
        pm.registerEvents(new WorldProtectionListener(
                multiverseService, multiverseService.buildMode()), plugin);
    }

    // ── Accessors ────────────────────────────────────────────────────────────────

    /** Returns the owning Bukkit plugin. */
    public @NotNull JavaPlugin getPlugin() { return plugin; }

    /** Returns the edition name (Free or Premium). */
    public @NotNull String getEdition() { return edition; }

    /** Returns the platform instance for scheduling, logging, and translations. */
    public @NotNull JExPlatform platform() { return platform; }

    /** Returns the multiverse service. */
    public @NotNull MultiverseService multiverseService() { return multiverseService; }

    /** Returns the world factory. */
    public @NotNull WorldFactory worldFactory() { return worldFactory; }

    /** Returns the world repository. */
    public @NotNull MVWorldRepository worldRepository() { return worldRepository; }

    /** Returns the platform logger. */
    public @NotNull JExLogger logger() { return logger; }

    /** Returns the view frame for opening GUI views. */
    public @NotNull ViewFrame viewFrame() { return viewFrame; }
}
