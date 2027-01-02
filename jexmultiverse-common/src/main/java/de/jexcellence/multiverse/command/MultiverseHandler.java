package de.jexcellence.multiverse.command;

import com.raindropcentral.commands.v2.CommandContext;
import com.raindropcentral.commands.v2.CommandHandler;
import java.util.logging.Level;
import java.util.Locale;
import org.bukkit.command.CommandSender;
import de.jexcellence.multiverse.view.MultiverseCards;
import de.jexcellence.jexplatform.gui.chat.ChatPanel;
import de.jexcellence.jexplatform.schematic.PlacedSchematic;
import de.jexcellence.jexplatform.schematic.edit.CircleShape;
import de.jexcellence.jexplatform.schematic.edit.SchematicEditor;
import de.jexcellence.jexplatform.schematic.edit.Selection;
import de.jexcellence.jexplatform.schematic.edit.SelectionBorderService;
import de.jexcellence.jexplatform.schematic.edit.SelectionService;
import de.jexcellence.jexplatform.utility.workload.WorkloadExecutor;
import de.jexcellence.jextranslate.R18nManager;
import de.jexcellence.multiverse.api.MVWorldType;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.factory.WorldFactory;
import de.jexcellence.multiverse.service.MultiverseService;
import de.jexcellence.multiverse.service.SchematicService;
import de.jexcellence.multiverse.view.MultiverseEditorView;
import de.jexcellence.multiverse.view.MultiverseListView;
import me.devnatan.inventoryframework.ViewFrame;
import de.jexcellence.jexplatform.scheduler.PlatformScheduler;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.util.BlockVector;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * JExCommand 2.0 handler collection for {@code /multiverse}.
 *
 * <p>Supports seven paths:
 * <ul>
 *   <li>{@code /multiverse}                           - show help</li>
 *   <li>{@code /multiverse create <name> [env] [type]} - create a world</li>
 *   <li>{@code /multiverse delete <world>}             - delete a world</li>
 *   <li>{@code /multiverse edit <world>}               - open editor GUI</li>
 *   <li>{@code /multiverse teleport <world>}           - teleport to world</li>
 *   <li>{@code /multiverse load <world>}               - load from database</li>
 *   <li>{@code /multiverse list}                       - list all worlds</li>
 *   <li>{@code /multiverse help}                       - usage printout</li>
 * </ul>
 *
 * @author JExcellence
 * @since 3.0.0
 */
public final class MultiverseHandler {

    private static final String KEY_WORLD_NAME  = "world_name";
    private static final String KEY_ENVIRONMENT = "environment";
    private static final String KEY_SCHEMATIC   = "schematic";
    private static final String KEY_WORLD       = "world";
    private static final String KEY_COUNT       = "count";
    private static final String KEY_MATERIAL    = "material";
    private static final String KEY_RADIUS      = "radius";
    private static final String MSG_BAD_MATERIAL = "multiverse.edit.bad_material";
    private static final String KEY_ALIAS       = "alias";
    private static final String LIST_PANEL      = ChatPanels.ROOT + "world.list.";
    private static final String HELP_PANEL      = ChatPanels.ROOT + "world.help.";
    private static final List<String> HELP_COMMANDS = List.of(
            "create", "import", "delete", "edit", "teleport", "load", "unload", "reset", "clone", "list");

    /** Literal a resetting admin must type out; a flag is too easy to fire by accident. */
    private static final String CONFIRM_LITERAL = "confirm";

    private static final String MSG_EDIT_WORKING      = "multiverse.edit.working";
    private static final String MSG_EDIT_NO_CLIPBOARD = "multiverse.edit.no_clipboard";

    private final MultiverseService service;
    private final WorldFactory worldFactory;
    private final ViewFrame viewFrame;
    private final JavaPlugin plugin;
    private final SelectionService selections;
    private final SchematicEditor editor;
    private final WorkloadExecutor workloadExecutor;
    private final SelectionBorderService selectionBorder;

    /**
     * The region-selection tooling the edit commands share.
     *
     * @param selections       per-player selections
     * @param editor           schematic copy and paste
     * @param workloadExecutor spreads block edits across ticks
     * @param selectionBorder  draws the selection outline
     */
    public record SelectionTools(@NotNull SelectionService selections,
                                 @NotNull SchematicEditor editor,
                                 @NotNull WorkloadExecutor workloadExecutor,
                                 @NotNull SelectionBorderService selectionBorder) {
    }

    public MultiverseHandler(@NotNull MultiverseService service,
                             @NotNull WorldFactory worldFactory,
                             @NotNull ViewFrame viewFrame,
                             @NotNull JavaPlugin plugin,
                             @NotNull SelectionTools tools) {
        this.service = service;
        this.worldFactory = worldFactory;
        this.viewFrame = viewFrame;
        this.plugin = plugin;
        this.selections = tools.selections();
        this.editor = tools.editor();
        this.workloadExecutor = tools.workloadExecutor();
        this.selectionBorder = tools.selectionBorder();
    }

    /** Returns the path to handler map for registration. */
    public @NotNull Map<String, CommandHandler> handlerMap() {
        return Map.ofEntries(
                Map.entry("multiverse",                this::onRoot),
                Map.entry("multiverse.create",         this::onCreate),
                Map.entry("multiverse.import",         this::onImport),
                Map.entry("multiverse.delete",         this::onDelete),
                Map.entry("multiverse.edit",           this::onEdit),
                Map.entry("multiverse.teleport",       this::onTeleport),
                Map.entry("multiverse.load",           this::onLoad),
                Map.entry("multiverse.unload",         this::onUnload),
                Map.entry("multiverse.reset",          this::onReset),
                Map.entry("multiverse.clone",          this::onClone),
                Map.entry("multiverse.list",           this::onList),
                Map.entry("multiverse.help",           this::onHelp),
                Map.entry("multiverse.applyschematic", this::onApplySchematic),
                Map.entry("multiverse.paste",          this::onPaste),
                Map.entry("multiverse.wand",           this::onWand),
                Map.entry("multiverse.pos1",           this::onPos1),
                Map.entry("multiverse.pos2",           this::onPos2),
                Map.entry("multiverse.selection",      this::onSelectionToggle),
                Map.entry("multiverse.set",            this::onSet),
                Map.entry("multiverse.circle",         this::onCircle),
                Map.entry("multiverse.copy",           this::onCopy),
                Map.entry("multiverse.cut",            this::onCut),
                Map.entry("multiverse.save",           this::onSave),
                Map.entry("multiverse.rotate",         this::onRotate),
                Map.entry("multiverse.flip",           this::onFlip),
                Map.entry("multiverse.undo",           this::onUndo),
                Map.entry("multiverse.lock",           this::onLock),
                Map.entry("multiverse.unlock",         this::onUnlock),
                Map.entry("multiverse.build",          this::onBuild)
        );
    }

    private void onRoot(@NotNull CommandContext ctx) {
        onHelp(ctx);
    }

    private void onLock(@NotNull CommandContext ctx) {
        setBuildLock(ctx, true);
    }

    private void onUnlock(@NotNull CommandContext ctx) {
        setBuildLock(ctx, false);
    }

    /**
     * Locks / unlocks the target world (defaults to the sender's current world).
     * A locked world blocks every player action except for operators and players
     * in build mode ({@code /mv build}).
     */
    private void setBuildLock(@NotNull CommandContext ctx, boolean locked) {
        var sender = ctx.sender();
        MVWorld world = ctx.get(KEY_WORLD, MVWorld.class).orElse(null);
        if (world == null) {
            var player = ctx.asPlayer().orElse(null);
            if (player == null) {
                r18n().msg("multiverse.lock_needs_world").prefix().send(sender);
                return;
            }
            world = worldFactory.getCachedWorld(player.getWorld().getName()).orElse(null);
            if (world == null) {
                r18n().msg("multiverse.lock_not_managed").prefix()
                        .with(KEY_WORLD_NAME, player.getWorld().getName()).send(sender);
                return;
            }
        }
        final String name = world.getIdentifier();
        if (world.isBuildLocked() == locked) {
            r18n().msg(locked ? "multiverse.lock_already" : "multiverse.unlock_already").prefix()
                    .with(KEY_WORLD_NAME, name).send(sender);
            return;
        }
        service.setBuildLocked(name, locked).thenAccept(ok -> PlatformScheduler.of(plugin).runSync(() ->
                r18n().msg(lockResultKey(locked, Boolean.TRUE.equals(ok))).prefix()
                        .with(KEY_WORLD_NAME, name).send(sender)));
    }

    private static @NotNull String lockResultKey(boolean locked, boolean ok) {
        if (!ok) {
            return "multiverse.lock_failed";
        }
        return locked ? "multiverse.lock_success" : "multiverse.unlock_success";
    }

    private void onBuild(@NotNull CommandContext ctx) {
        var player = ctx.asPlayer().orElse(null);
        if (player == null) {
            r18n().msg("multiverse.lock_needs_world").prefix().send(ctx.sender());
            return;
        }
        boolean enabled = service.buildMode().toggle(player);
        r18n().msg(enabled ? "multiverse.build_enabled" : "multiverse.build_disabled").prefix().send(player);
    }

    private void onCreate(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var name = ctx.require("name", String.class);
        var environment = ctx.get(KEY_ENVIRONMENT, World.Environment.class).orElse(World.Environment.NORMAL);
        var worldType = ctx.get("type", MVWorldType.class).orElse(MVWorldType.DEFAULT);
        var plotSize = ctx.get("plot_size", Long.class).map(Long::intValue).orElse(null);
        var roadWidth = ctx.get("road_width", Long.class).map(Long::intValue).orElse(null);
        var schematic = ctx.get(KEY_SCHEMATIC, String.class).orElse(null);

        if (!service.isWorldTypeAvailable(worldType)) {
            r18n().msg("multiverse.type_not_available").prefix()
                    .with("type", MultiverseCards.enumWord(ChatPanels.viewer(sender), "type-", worldType))
                    .send(sender);
            return;
        }

        if (service.isAtWorldLimit()) {
            r18n().msg("multiverse.world_limit_reached").prefix()
                    .with("max", String.valueOf(service.getMaxWorlds()))
                    .send(sender);
            return;
        }

        if (worldFactory.getCachedWorld(name).isPresent()
                || Bukkit.getWorld(name) != null) {
            r18n().msg("multiverse.world_already_exists").prefix()
                    .with(KEY_WORLD_NAME, name)
                    .send(sender);
            return;
        }

        r18n().msg("multiverse.creating_world").prefix()
                .with(KEY_WORLD_NAME, name)
                .send(sender);

        service.createWorld(name, environment, worldType, plotSize, roadWidth, schematic).thenAccept(opt -> {
            PlatformScheduler.of(plugin).runSync(() -> {
                if (opt.isPresent()) {
                    r18n().msg("multiverse.create_success").prefix()
                            .with(KEY_WORLD_NAME, name)
                            .with(KEY_ENVIRONMENT, MultiverseCards.enumWord(ChatPanels.viewer(sender), "env-",
                                    opt.get().getEnvironment()))
                            .with("type", MultiverseCards.enumWord(ChatPanels.viewer(sender), "type-",
                                    opt.get().getType()))
                            .send(sender);
                } else {
                    r18n().msg(failureKey(name, "multiverse.create_failed")).prefix()
                            .with(KEY_WORLD_NAME, name)
                            .send(sender);
                }
            });
        }).exceptionally(ex -> {
            PlatformScheduler.of(plugin).runSync(() ->
                    r18n().msg("multiverse.create_failed").prefix()
                            .with(KEY_WORLD_NAME, name)
                            .send(sender));
            return null;
        });
    }

    /**
     * Registers an EXISTING world folder into the registry: loads it (applying the given
     * environment + type/generator) and persists an {@link MVWorld} row via
     * {@link MultiverseService#ensureWorld}. This is the missing counterpart to {@code create} for
     * folders that already exist on disk (or are already loaded in Bukkit) but were never registered
     * with us - the case where {@code create} says "already exists" yet {@code list}/{@code load}
     * cannot see the world. It never generates a fresh world; use {@code /mv create} for that.
     */
    private void onImport(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var name = ctx.require("name", String.class);
        var environment = ctx.get(KEY_ENVIRONMENT, World.Environment.class).orElse(World.Environment.NORMAL);
        var worldType = ctx.get("type", MVWorldType.class).orElse(MVWorldType.DEFAULT);

        if (worldFactory.getCachedWorld(name).isPresent()) {
            r18n().msg("multiverse.import_already_managed").prefix().with(KEY_WORLD_NAME, name).send(sender);
            return;
        }
        if (Bukkit.getWorld(name) == null && !worldOnDisk(name)) {
            r18n().msg("multiverse.import_folder_not_found").prefix().with(KEY_WORLD_NAME, name).send(sender);
            return;
        }

        r18n().msg("multiverse.import_importing").prefix().with(KEY_WORLD_NAME, name).send(sender);

        service.ensureWorld(name, environment, worldType).thenAccept(opt ->
                PlatformScheduler.of(plugin).runSync(() -> {
                    if (opt.isPresent()) {
                        r18n().msg("multiverse.import_success").prefix()
                                .with(KEY_WORLD_NAME, name)
                                .with(KEY_ENVIRONMENT, MultiverseCards.enumWord(ChatPanels.viewer(sender), "env-",
                                        World.Environment.valueOf(opt.get().environment())))
                                .with("type", MultiverseCards.enumWord(ChatPanels.viewer(sender), "type-",
                                        opt.get().type()))
                                .send(sender);
                    } else {
                        r18n().msg(failureKey(name, "multiverse.import_failed")).prefix().with(KEY_WORLD_NAME, name).send(sender);
                    }
                })).exceptionally(ex -> {
                    PlatformScheduler.of(plugin).runSync(() ->
                            r18n().msg("multiverse.import_failed").prefix().with(KEY_WORLD_NAME, name).send(sender));
                    return null;
                });
    }

    /**
     * Whether a world folder exists on disk: a legacy folder with its own {@code level.dat}, or a 26.x dimension
     * folder under {@code <level>/dimensions/minecraft}, which keeps its terrain in {@code region} and has no
     * {@code level.dat}. Folia also takes over a legacy folder from the place it kept worlds before 26.x.
     */
    private boolean worldOnDisk(@NotNull String name) {
        if (worldFactory.opensInBackground() && worldFactory.hasLevelData(name)) {
            return true;
        }
        var folder = worldFactory.resolveWorldFolder(name);
        return Files.isRegularFile(folder.resolve("level.dat")) || Files.isDirectory(folder.resolve("region"));
    }

    private void onUnload(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);
        var identifier = world.getIdentifier();
        var save = ctx.get("save", Boolean.class).orElse(Boolean.TRUE);

        if (!worldFactory.isWorldLoaded(identifier)) {
            r18n().msg("multiverse.unload.not_loaded").prefix()
                    .with(KEY_WORLD_NAME, identifier)
                    .send(sender);
            return;
        }

        if (refusedOnFolia(sender, identifier)) {
            return;
        }

        service.unloadWorld(identifier, save).thenAccept(ok ->
                PlatformScheduler.of(plugin).runSync(() ->
                        r18n().msg(Boolean.TRUE.equals(ok)
                                        ? "multiverse.unload.success"
                                        : "multiverse.unload.failed").prefix()
                                .with(KEY_WORLD_NAME, identifier)
                                .send(sender)));
    }

    /**
     * Regenerates a world's terrain and keeps its settings. Destroying every block on one mistyped
     * tab-complete is not acceptable, so the literal word {@code confirm} is required instead of a flag.
     */
    private void onReset(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);
        var identifier = world.getIdentifier();

        if (!CONFIRM_LITERAL.equalsIgnoreCase(ctx.get("confirm", String.class).orElse(""))) {
            r18n().msg("multiverse.reset.confirm_required").prefix()
                    .with(KEY_WORLD_NAME, identifier)
                    .send(sender);
            return;
        }

        if (refusedWhileClosed(sender, identifier) || refusedOnFolia(sender, identifier)) {
            return;
        }

        var newSeed = ctx.get("new_seed", Boolean.class).orElse(Boolean.FALSE);
        r18n().msg("multiverse.reset.started").prefix()
                .with(KEY_WORLD_NAME, identifier)
                .send(sender);

        service.resetWorld(identifier, newSeed).thenAccept(ok ->
                PlatformScheduler.of(plugin).runSync(() ->
                        r18n().msg(Boolean.TRUE.equals(ok)
                                        ? "multiverse.reset.completed"
                                        : "multiverse.reset.failed").prefix()
                                .with(KEY_WORLD_NAME, identifier)
                                .send(sender)));
    }

    private void onClone(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);
        var source = world.getIdentifier();
        var target = ctx.require("target", String.class);

        if (worldFactory.getCachedWorld(target).isPresent() || Bukkit.getWorld(target) != null) {
            r18n().msg("multiverse.clone.target_exists").prefix()
                    .with("target", target)
                    .send(sender);
            return;
        }

        if (refusedOnFolia(sender, source)) {
            return;
        }

        r18n().msg("multiverse.clone.started").prefix()
                .with("source", source)
                .with("target", target)
                .send(sender);

        service.cloneWorld(source, target).thenAccept(opt ->
                PlatformScheduler.of(plugin).runSync(() -> {
                    if (opt.isEmpty()) {
                        r18n().msg("multiverse.clone.failed").prefix()
                                .with("source", source)
                                .with("target", target)
                                .send(sender);
                        return;
                    }
                    r18n().msg("multiverse.clone.completed").prefix()
                            .with("source", source)
                            .with("target", target)
                            .send(sender);
                    if (world.getType() == MVWorldType.PLOT) {
                        r18n().msg("multiverse.clone.plots_not_copied").prefix()
                                .with("target", target)
                                .send(sender);
                    }
                }));
    }

    private void onDelete(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);

        if (refusedOnFolia(sender, world.getIdentifier())) {
            return;
        }

        r18n().msg("multiverse.deleting_world").prefix()
                .with(KEY_WORLD_NAME, world.getIdentifier())
                .send(sender);

        service.deleteWorld(world.getIdentifier()).thenAccept(success -> {
            PlatformScheduler.of(plugin).runSync(() -> {
                if (Boolean.TRUE.equals(success)) {
                    r18n().msg("multiverse.delete_success").prefix()
                            .with(KEY_WORLD_NAME, world.getIdentifier())
                            .send(sender);
                } else {
                    r18n().msg("multiverse.delete_failed").prefix()
                            .with(KEY_WORLD_NAME, world.getIdentifier())
                            .send(sender);
                }
            });
        }).exceptionally(ex -> {
            PlatformScheduler.of(plugin).runSync(() ->
                    r18n().msg("multiverse.delete_failed").prefix()
                            .with(KEY_WORLD_NAME, world.getIdentifier())
                            .send(sender));
            return null;
        });
    }

    /** Tells the sender why a loaded world cannot be unloaded, reset, cloned or deleted on Folia. */
    private boolean refusedOnFolia(@NotNull CommandSender sender, @NotNull String identifier) {
        if (!worldFactory.refusesUnload(identifier)) {
            return false;
        }
        r18n().msg("multiverse.folia_stays_loaded").prefix()
                .with(KEY_WORLD_NAME, identifier)
                .send(sender);
        return true;
    }

    /** The text that says what to do when a managed world did not open because its folder is gone. */
    private @NotNull String failureKey(@NotNull String identifier, @NotNull String otherwise) {
        return worldFactory.getKnownWorld(identifier).isPresent() && worldFactory.isFolderMissing(identifier)
                ? "multiverse.world_folder_missing" : otherwise;
    }

    /** Tells the sender that a world has to be loaded before it can be changed. */
    private boolean refusedWhileClosed(@NotNull CommandSender sender, @NotNull String identifier) {
        if (worldFactory.isWorldLoaded(identifier)) {
            return false;
        }
        r18n().msg("multiverse.world_not_loaded").prefix()
                .with(KEY_WORLD_NAME, identifier)
                .send(sender);
        return true;
    }

    private void onEdit(@NotNull CommandContext ctx) {
        var player = ctx.asPlayer().orElse(null);
        if (player == null) {
            return;
        }

        var world = ctx.require(KEY_WORLD, MVWorld.class);
        if (refusedWhileClosed(player, world.getIdentifier())) {
            return;
        }

        viewFrame.open(MultiverseEditorView.class, player, Map.of(
                "plugin", plugin,
                KEY_WORLD, world,
                "service", service,
                "factory", worldFactory
        ));
    }

    /**
     * Teleports to a world's spawn. The stored spawn may carry a null world (deserialized before the
     * world loaded), so it is rebound to the loaded world first.
     */
    private void onTeleport(@NotNull CommandContext ctx) {
        var player = ctx.asPlayer().orElse(null);
        if (player == null) {
            return;
        }

        var world = ctx.require(KEY_WORLD, MVWorld.class);
        var bukkitWorld = worldFactory.getBukkitWorld(world.getIdentifier());

        if (bukkitWorld.isEmpty()) {
            r18n().msg("multiverse.world_not_loaded").prefix()
                    .with(KEY_WORLD_NAME, world.getIdentifier())
                    .send(player);
            return;
        }

        final var target = liveSpawn(world.getSpawnLocation(), bukkitWorld.get());

        r18n().msg("multiverse.teleporting").prefix()
                .with(KEY_WORLD_NAME, world.getIdentifier())
                .send(player);

        PlatformScheduler.of(plugin).runSync(() -> {
            player.teleportAsync(target);
            r18n().msg("multiverse.teleported").prefix()
                    .with(KEY_WORLD_NAME, world.getIdentifier())
                    .send(player);
        });
    }

    /**
     * Resolves a teleportable spawn: the stored spawn rebound to {@code world}
     * (its deserialized world reference may be {@code null} if the world wasn't
     * loaded yet), or the world's own spawn when none is stored.
     */
    private static @NotNull Location liveSpawn(@Nullable Location stored, @NotNull World world) {
        if (stored == null) {
            return world.getSpawnLocation();
        }
        final Location loc = stored.clone();
        if (loc.getWorld() == null) {
            loc.setWorld(world);
        }
        return loc;
    }

    private void onLoad(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);

        if (worldFactory.isWorldLoaded(world.getIdentifier())) {
            r18n().msg("multiverse.already_loaded").prefix()
                    .with(KEY_WORLD_NAME, world.getIdentifier())
                    .send(sender);
            return;
        }

        r18n().msg("multiverse.loading_world").prefix()
                .with(KEY_WORLD_NAME, world.getIdentifier())
                .send(sender);

        service.openStoredWorld(world.getIdentifier()).whenComplete((loaded, failure) -> {
            if (failure != null) {
                plugin.getLogger().log(Level.SEVERE, failure,
                        () -> "Failed to load world '" + world.getIdentifier() + "'");
            }
            if (failure == null && loaded.isPresent()) {
                r18n().msg("multiverse.load_success").prefix()
                        .with(KEY_WORLD_NAME, world.getIdentifier())
                        .send(sender);
            } else {
                r18n().msg(failureKey(world.getIdentifier(), "multiverse.load_failed")).prefix()
                        .with(KEY_WORLD_NAME, world.getIdentifier())
                        .send(sender);
            }
        });
    }

    /**
     * Opens the world list GUI for players (also when empty) and prints the world list panel for the console.
     */
    private void onList(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var playerOpt = ctx.asPlayer();
        if (playerOpt.isPresent()) {
            try {
                viewFrame.open(MultiverseListView.class, playerOpt.get(), Map.of(
                        "plugin", plugin,
                        "service", service,
                        "factory", worldFactory
                ));
            } catch (Exception e) {
                plugin.getLogger().log(Level.SEVERE, "Failed to open multiverse list view", e);
                sendWorldList(sender);
            }
            return;
        }
        sendWorldList(sender);
    }

    private void sendWorldList(@NotNull CommandSender sender) {
        var worlds = worldFactory.getKnownWorlds();
        if (worlds.isEmpty()) {
            r18n().msg("multiverse.list_empty").prefix().send(sender);
            return;
        }
        var viewer = ChatPanels.viewer(sender);
        var max = service.getMaxWorlds() < 0
                ? MultiverseCards.text(viewer, MultiverseCards.COMMON + "word.unlimited")
                : String.valueOf(service.getMaxWorlds());
        var panel = ChatPanel.create()
                .header(ChatPanels.line(sender, LIST_PANEL + "header"))
                .context(ChatPanels.line(sender, r18n().msg(LIST_PANEL + "context")
                        .with(KEY_COUNT, worlds.size()).with("max", max)))
                .gap();
        for (var world : worlds) {
            var status = worldFactory.isWorldLoaded(world.getIdentifier()) ? "loaded" : "unloaded";
            panel.line(ChatPanels.line(sender, r18n().msg(LIST_PANEL + "entry")
                    .with(KEY_WORLD_NAME, MultiverseCards.escape(world.getIdentifier()))
                    .with("type", MultiverseCards.text(viewer, MultiverseCards.COMMON + "word.type-"
                            + world.getType().name().toLowerCase(Locale.ROOT)))
                    .with("status", MultiverseCards.text(viewer, MultiverseCards.COMMON + "word." + status))));
        }
        panel.send(sender);
    }

    /**
     * Pastes a world's schematic again. PLOT worlds tile it across the plot grid in loaded chunks; other
     * worlds get a single paste at the world spawn, matching the create-time behaviour.
     */
    private void onApplySchematic(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var world = ctx.require(KEY_WORLD, MVWorld.class);

        var name = ctx.get(KEY_SCHEMATIC, String.class).orElse(world.getSchematicName());
        if (name == null || name.isBlank()) {
            r18n().msg("multiverse.applyschematic_missing_name").prefix()
                    .with(KEY_WORLD_NAME, world.getIdentifier())
                    .send(sender);
            return;
        }

        var bukkit = Bukkit.getWorld(world.getIdentifier());
        if (bukkit == null) {
            r18n().msg("multiverse.world_not_loaded").prefix()
                    .with(KEY_WORLD_NAME, world.getIdentifier())
                    .send(sender);
            return;
        }

        var schematicService = worldFactory.schematics();
        var loaded = schematicService.load(name).orElse(null);
        if (loaded == null) {
            r18n().msg("multiverse.applyschematic_not_found").prefix()
                    .with(KEY_SCHEMATIC, name)
                    .send(sender);
            return;
        }

        r18n().msg("multiverse.paste_started").prefix()
                .with(KEY_SCHEMATIC, name)
                .send(sender);

        if (world.getType() == MVWorldType.PLOT) {
            int plotSize = worldFactory.effectivePlotSize(world);
            int roadWidth = worldFactory.effectiveRoadWidth(world);
            int plotHeight = worldFactory.plotConfig().plotHeight();

            var chunks = bukkit.getLoadedChunks();
            placeSchematicsInChunksAsync(chunks, schematicService, name, bukkit,
                    plotSize, roadWidth, plotHeight)
                    .thenAccept(placed -> r18n().msg("multiverse.applyschematic_done").prefix()
                            .with(KEY_WORLD_NAME, world.getIdentifier())
                            .with(KEY_SCHEMATIC, name)
                            .with(KEY_COUNT, String.valueOf(placed))
                            .with("chunks", String.valueOf(chunks.length))
                            .send(sender));
        } else {
            var spawn = bukkit.getSpawnLocation();
            loaded.placeAsync(bukkit, spawn.getBlockX(), spawn.getBlockY(), spawn.getBlockZ(), workloadExecutor)
                    .thenRun(() -> r18n().msg("multiverse.applyschematic_done_single").prefix()
                            .with(KEY_WORLD_NAME, world.getIdentifier())
                            .with(KEY_SCHEMATIC, name)
                            .with("x", String.valueOf(spawn.getBlockX()))
                            .with("y", String.valueOf(spawn.getBlockY()))
                            .with("z", String.valueOf(spawn.getBlockZ()))
                            .send(sender));
        }
    }

    private @NotNull CompletableFuture<Integer> placeSchematicsInChunksAsync(
            org.bukkit.Chunk @NotNull [] chunks,
            @NotNull SchematicService schematicService,
            @NotNull String name, @NotNull World bukkit,
            int plotSize, int roadWidth, int plotHeight) {
        int interval = plotSize + roadWidth;
        List<int[]> anchors = new ArrayList<>();
        for (var chunk : chunks) {
            int chunkMinX = chunk.getX() << 4;
            int chunkMinZ = chunk.getZ() << 4;
            int chunkMaxX = chunkMinX + 15;
            int chunkMaxZ = chunkMinZ + 15;
            for (int gridX = Math.floorDiv(chunkMinX, interval);
                 gridX <= Math.floorDiv(chunkMaxX, interval); gridX++) {
                for (int gridZ = Math.floorDiv(chunkMinZ, interval);
                     gridZ <= Math.floorDiv(chunkMaxZ, interval); gridZ++) {
                    int anchorX = gridX * interval;
                    int anchorZ = gridZ * interval;
                    if (anchorX >= chunkMinX && anchorX <= chunkMaxX
                            && anchorZ >= chunkMinZ && anchorZ <= chunkMaxZ) {
                        anchors.add(new int[]{gridX, gridZ});
                    }
                }
            }
        }
        CompletableFuture<Void> chain = CompletableFuture.completedFuture(null);
        int offsetX = schematicService.offsetX();
        int offsetY = schematicService.offsetY();
        int offsetZ = schematicService.offsetZ();
        for (int[] anchor : anchors) {
            chain = chain.thenCompose(v -> {
                PlacedSchematic schematic = schematicService.load(name).orElse(null);
                if (schematic == null) {
                    return CompletableFuture.completedFuture(null);
                }
                int totalInterval = plotSize + roadWidth;
                return schematic.placeAsync(bukkit,
                        anchor[0] * totalInterval + offsetX,
                        plotHeight + offsetY,
                        anchor[1] * totalInterval + offsetZ,
                        workloadExecutor);
            });
        }
        int total = anchors.size();
        return chain.thenApply(v -> total);
    }

    /**
     * Pastes a schematic where the player stands: centred horizontally on them, bottom layer at their feet.
     * Works in any world.
     */
    private void onPaste(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        if (!(sender instanceof Player player)) {
            r18n().msg("multiverse.paste_player_only").prefix().send(sender);
            return;
        }
        var name = ctx.get(KEY_SCHEMATIC, String.class).orElse(null);
        if (name == null) {
            onPasteClipboard(player);
            return;
        }
        var placed = worldFactory.schematics().load(name).orElse(null);
        if (placed == null) {
            r18n().msg("multiverse.applyschematic_not_found").prefix()
                    .with(KEY_SCHEMATIC, name)
                    .send(player);
            return;
        }
        var world = player.getWorld();
        var loc = player.getLocation().getBlock().getLocation();
        var size = placed.size();
        int originX = loc.getBlockX() - size.getBlockX() / 2;
        int originY = loc.getBlockY();
        int originZ = loc.getBlockZ() - size.getBlockZ() / 2;

        r18n().msg("multiverse.paste_started").prefix()
                .with(KEY_SCHEMATIC, name)
                .send(player);
        placed.placeAsync(world, originX, originY, originZ, workloadExecutor)
                .thenRun(() -> r18n().msg("multiverse.paste_done").prefix()
                        .with(KEY_SCHEMATIC, name)
                        .with(KEY_WORLD_NAME, world.getName())
                        .with("x", String.valueOf(loc.getBlockX()))
                        .with("y", String.valueOf(loc.getBlockY()))
                        .with("z", String.valueOf(loc.getBlockZ()))
                        .with("width", String.valueOf(size.getBlockX()))
                        .with("height", String.valueOf(size.getBlockY()))
                        .with("length", String.valueOf(size.getBlockZ()))
                        .send(player));

        boolean setSpawn = ctx.get("setspawn", String.class)
                .map(s -> s.equalsIgnoreCase("setspawn")).orElse(false);
        if (setSpawn) {
            service.setSpawn(world.getName(), loc);
            r18n().msg("multiverse.paste_spawn_set").prefix()
                    .with(KEY_WORLD_NAME, world.getName())
                    .send(player);
        }
    }

    private void onWand(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        player.getInventory().addItem(selections.wandItem());
        r18n().msg("multiverse.edit.wand_given").prefix().send(player);
    }

    private void onPos1(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var set = selections.setPos1(player, player.getLocation());
        sendCorner(player, "multiverse.edit.pos1_set", set);
    }

    private void onPos2(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var set = selections.setPos2(player, player.getLocation());
        sendCorner(player, "multiverse.edit.pos2_set", set);
    }

    /**
     * Fills the current selection with a single block ({@code /mv set <block>}). Regions above the editor's
     * snapshot limit skip the undo snapshot, and the player is warned before the fill starts.
     */
    private void onSet(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var selection = selectionOrWarn(player);
        if (selection == null) {
            return;
        }
        String raw = ctx.require("block", String.class);
        Material material = Material.matchMaterial(raw);
        if (material == null || !material.isBlock()) {
            r18n().msg(MSG_BAD_MATERIAL).prefix().with(KEY_MATERIAL, raw).send(player);
            return;
        }
        long count = selection.blockCount();
        r18n().msg(MSG_EDIT_WORKING).prefix()
                .with(KEY_COUNT, String.valueOf(count)).send(player);
        if (count > SchematicEditor.SNAPSHOT_MAX_VOLUME) {
            r18n().msg("multiverse.edit.undo_skipped").prefix()
                    .with(KEY_COUNT, String.valueOf(count)).send(player);
        }
        editor.fill(player.getUniqueId(), selection, material.createBlockData()).thenRun(() ->
                r18n().msg("multiverse.edit.set_done").prefix()
                        .with(KEY_COUNT, String.valueOf(count))
                        .with(KEY_MATERIAL, material.name()).send(player));
    }

    /**
     * Draws a horizontal circle around the block the player stands in ({@code /mv circle <radius> <block> [filled]
     * [height]}): the outline by default, the full disc with {@code filled}. {@code /mv undo} reverts it.
     */
    private void onCircle(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        long radius = ctx.require(KEY_RADIUS, Long.class);
        if (radius > CircleShape.MAX_RADIUS) {
            r18n().msg("multiverse.edit.circle_too_big").prefix()
                    .with("max", String.valueOf(CircleShape.MAX_RADIUS)).send(player);
            return;
        }
        String raw = ctx.require("block", String.class);
        Material material = Material.matchMaterial(raw);
        if (material == null || !material.isBlock()) {
            r18n().msg(MSG_BAD_MATERIAL).prefix().with(KEY_MATERIAL, raw).send(player);
            return;
        }
        boolean filled = ctx.get("filled", Boolean.class).orElse(false);
        int height = ctx.get("height", Long.class).map(Long::intValue).orElse(1);
        CircleShape shape = new CircleShape((int) radius, filled);
        Location feet = player.getLocation();
        BlockVector centre = new BlockVector(feet.getBlockX(), feet.getBlockY(), feet.getBlockZ());
        long planned = (long) shape.offsets().size() * Math.max(1, height);
        r18n().msg(MSG_EDIT_WORKING).prefix().with(KEY_COUNT, String.valueOf(planned)).send(player);
        editor.circle(player.getUniqueId(), player.getWorld(), centre, shape, height, material.createBlockData())
                .thenAccept(count -> r18n().msg("multiverse.edit.circle_done").prefix()
                        .with(KEY_COUNT, String.valueOf(count))
                        .with(KEY_RADIUS, String.valueOf(radius))
                        .with(KEY_MATERIAL, material.name())
                        .with("x", String.valueOf(centre.getBlockX()))
                        .with("y", String.valueOf(centre.getBlockY()))
                        .with("z", String.valueOf(centre.getBlockZ())).send(player));
    }

    /** Toggles the live particle outline of the player's pos1↔pos2 selection. */
    private void onSelectionToggle(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        if (selectionBorder.isShowing(player.getUniqueId())) {
            selectionBorder.toggle(player);
            r18n().msg("multiverse.edit.selection_hidden").prefix().send(player);
            return;
        }
        if (selectionOrWarn(player) == null) {
            return;
        }
        selectionBorder.toggle(player);
        r18n().msg("multiverse.edit.selection_shown").prefix().send(player);
    }

    private void onCopy(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var selection = selectionOrWarn(player);
        if (selection == null) {
            return;
        }
        final boolean includeAir = ctx.get("include_air", Boolean.class).orElse(Boolean.TRUE);
        r18n().msg(MSG_EDIT_WORKING).prefix()
                .with(KEY_COUNT, String.valueOf(selection.blockCount())).send(player);
        editor.copy(player.getUniqueId(), selection, feetAnchor(player), includeAir).thenAccept(count ->
                r18n().msg("multiverse.edit.copy_done").prefix()
                        .with(KEY_COUNT, String.valueOf(count)).send(player));
    }

    private void onCut(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var selection = selectionOrWarn(player);
        if (selection == null) {
            return;
        }
        final boolean includeAir = ctx.get("include_air", Boolean.class).orElse(Boolean.TRUE);
        r18n().msg(MSG_EDIT_WORKING).prefix()
                .with(KEY_COUNT, String.valueOf(selection.blockCount())).send(player);
        editor.cut(player.getUniqueId(), selection, feetAnchor(player), includeAir).thenAccept(count ->
                r18n().msg("multiverse.edit.cut_done").prefix()
                        .with(KEY_COUNT, String.valueOf(count)).send(player));
    }

    /** The player's feet block as the copy/cut anchor for relative paste. */
    private static @NotNull BlockVector feetAnchor(@NotNull Player player) {
        Location loc = player.getLocation();
        return new BlockVector(loc.getBlockX(), loc.getBlockY(), loc.getBlockZ());
    }

    private void onPasteClipboard(@NotNull Player player) {
        var clip = editor.clipboard(player.getUniqueId()).orElse(null);
        if (clip == null) {
            r18n().msg(MSG_EDIT_NO_CLIPBOARD).prefix().send(player);
            return;
        }
        if (clip.volume() > SchematicEditor.SNAPSHOT_MAX_VOLUME) {
            r18n().msg("multiverse.edit.undo_skipped").prefix()
                    .with(KEY_COUNT, String.valueOf(clip.volume())).send(player);
        }
        editor.paste(player, true, false).thenAccept(result -> result.ifPresent(r ->
                r18n().msg("multiverse.edit.paste_done").prefix()
                        .with("x", String.valueOf(r.x()))
                        .with("y", String.valueOf(r.y()))
                        .with("z", String.valueOf(r.z()))
                        .with("width", String.valueOf(r.width()))
                        .with("height", String.valueOf(r.height()))
                        .with("length", String.valueOf(r.length()))
                        .send(player)));
    }

    /**
     * Saves the selection as a schematic and reports progress every 10% (the callback fires per chunk
     * column and is throttled to decile boundaries), so a large save does not look frozen.
     */
    private void onSave(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        var selection = selectionOrWarn(player);
        if (selection == null) {
            return;
        }
        var name = ctx.require("name", String.class);
        final boolean includeAir = ctx.get("include_air", Boolean.class).orElse(Boolean.TRUE);
        r18n().msg(MSG_EDIT_WORKING).prefix()
                .with(KEY_COUNT, String.valueOf(selection.blockCount())).send(player);
        final int[] lastDecile = {0};
        editor.save(selection, name, includeAir, fraction -> {
            int decile = (int) (fraction * 10);
            if (decile > lastDecile[0] && decile < 10) {
                lastDecile[0] = decile;
                final int percent = decile * 10;
                r18n().msg("multiverse.edit.save_progress").prefix()
                        .with(KEY_SCHEMATIC, name)
                        .with("percent", String.valueOf(percent)).send(player);
            }
        }).whenComplete((count, error) -> {
            if (error != null) {
                plugin.getLogger().log(Level.SEVERE, error,
                        () -> "Failed to save schematic " + name);
                r18n().msg("multiverse.edit.save_failed").prefix()
                        .with(KEY_SCHEMATIC, name).send(player);
                return;
            }
            r18n().msg("multiverse.edit.save_done").prefix()
                    .with(KEY_SCHEMATIC, name)
                    .with(KEY_COUNT, String.valueOf(count)).send(player);
        });
    }

    private void onRotate(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        int turns = switch (ctx.require("degrees", String.class).trim()) {
            case "90" -> 1;
            case "180" -> 2;
            case "270" -> 3;
            default -> -1;
        };
        if (turns < 0) {
            r18n().msg("multiverse.edit.rotate_bad_arg").prefix().send(player);
            return;
        }
        if (!editor.rotate(player.getUniqueId(), turns)) {
            r18n().msg(MSG_EDIT_NO_CLIPBOARD).prefix().send(player);
            return;
        }
        r18n().msg("multiverse.edit.rotate_done").prefix()
                .with("degrees", String.valueOf(turns * 90)).send(player);
    }

    private void onFlip(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        String axis = ctx.get("axis", String.class).orElse("x").trim().toLowerCase(Locale.ROOT);
        boolean flipX = !axis.startsWith("z") && !axis.startsWith("n");
        if (!editor.flip(player.getUniqueId(), flipX)) {
            r18n().msg(MSG_EDIT_NO_CLIPBOARD).prefix().send(player);
            return;
        }
        r18n().msg("multiverse.edit.flip_done").prefix()
                .with("axis", flipX ? "X" : "Z").send(player);
    }

    private void onUndo(@NotNull CommandContext ctx) {
        if (!(ctx.sender() instanceof Player player)) {
            return;
        }
        editor.undo(player.getUniqueId()).thenAccept(restored -> {
            if (Boolean.TRUE.equals(restored)) {
                r18n().msg("multiverse.edit.undo_done").prefix().send(player);
            } else {
                r18n().msg("multiverse.edit.undo_empty").prefix().send(player);
            }
        });
    }

    private @Nullable Selection selectionOrWarn(@NotNull Player player) {
        var selection = selections.selection(player.getUniqueId()).orElse(null);
        if (selection == null) {
            r18n().msg("multiverse.edit.no_selection").prefix().send(player);
            return null;
        }
        if (!selection.world().equals(player.getWorld())) {
            r18n().msg("multiverse.edit.wrong_world").prefix().send(player);
            return null;
        }
        return selection;
    }

    private void sendCorner(@NotNull Player player, @NotNull String key, @NotNull Location at) {
        r18n().msg(key).prefix()
                .with("x", String.valueOf(at.getBlockX()))
                .with("y", String.valueOf(at.getBlockY()))
                .with("z", String.valueOf(at.getBlockZ()))
                .with(KEY_COUNT, selections.selection(player.getUniqueId())
                        .map(s -> String.valueOf(s.blockCount())).orElse("-"))
                .send(player);
    }

    private void onHelp(@NotNull CommandContext ctx) {
        var sender = ctx.sender();
        var panel = ChatPanel.create()
                .header(ChatPanels.line(sender, HELP_PANEL + "header"))
                .context(ChatPanels.line(sender, HELP_PANEL + "context"))
                .gap();
        for (var command : HELP_COMMANDS) {
            if (hasPerm(sender, "jexmultiverse.command." + command)) {
                panel.line(ChatPanels.line(sender, r18n().msg(HELP_PANEL + command).with(KEY_ALIAS, ctx.alias())));
            }
        }
        panel.send(sender);
    }

    private static boolean hasPerm(@NotNull CommandSender sender,
                                   @NotNull String node) {
        return sender.isOp() || sender.hasPermission(node);
    }

    private static R18nManager r18n() {
        return R18nManager.getInstance();
    }
}
