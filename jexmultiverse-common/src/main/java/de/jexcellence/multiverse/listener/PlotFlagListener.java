package de.jexcellence.multiverse.listener;

import de.jexcellence.multiverse.service.PlotFlag;
import de.jexcellence.multiverse.service.PlotService;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Vehicle;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.event.vehicle.VehicleDestroyEvent;
import org.bukkit.tag.DamageTypeTags;
import org.jetbrains.annotations.NotNull;

/**
 * Enforces non-PvP plot flags. PvP itself is gated in
 * {@link PlotProtectionListener} alongside the build/interact protections.
 *
 * <ul>
 *   <li>{@link PlotFlag#MOB_SPAWNING} → blocks {@link CreatureSpawnEvent} for
 *       hostile mobs (creatures inheriting {@link org.bukkit.entity.Monster})
 *       inside plots that disabled the flag. Players, ambient, and animals
 *       are unaffected.</li>
 *   <li>{@link PlotFlag#EXPLOSION} → strips roads, borders and blocks inside no-explosion plots
 *       from the affected lists of {@link EntityExplodeEvent} and
 *       {@link BlockExplodeEvent}. Other plots / unclaimed plots in the
 *       same explosion still take damage.</li>
 *   <li>{@link PlotFlag#FIRE_SPREAD} → cancels {@link BlockSpreadEvent} when
 *       the source is fire and the target is in a no-fire plot. Also blocks
 *       {@link BlockBurnEvent} so blocks adjacent to fire don't disappear.</li>
 * </ul>
 *
 * @author JExcellence
 * @since 3.2.0
 */
public class PlotFlagListener implements Listener {

    private final PlotService plots;

    public PlotFlagListener(@NotNull PlotService plots) {
        this.plots = plots;
    }

    // ── Mob spawning ────────────────────────────────────────────────────────────

    /** Blocks hostile mob natural spawning in plots with {@link PlotFlag#MOB_SPAWNING} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onCreatureSpawn(@NotNull CreatureSpawnEvent event) {
        // Only gate hostile mobs - peaceful mobs and ambient critters stay vanilla.
        if (!isHostile(event.getEntity())) return;
        // Don't gate spawner / spawn-egg / breeding actions; those are
        // intentional player actions handled elsewhere by build protection.
        switch (event.getSpawnReason()) {
            case NATURAL, JOCKEY, RAID, REINFORCEMENTS, PATROL, SLIME_SPLIT,
                 NETHER_PORTAL, INFECTION, SILVERFISH_BLOCK, OCELOT_BABY -> { /* gate */ }
            default -> { return; }
        }
        var plot = plots.getPlotAt(event.getLocation()).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.MOB_SPAWNING)) {
            event.setCancelled(true);
        }
    }

    private static boolean isHostile(@NotNull LivingEntity entity) {
        if (entity instanceof org.bukkit.entity.Monster) return true;
        // Phantoms and slimes aren't `Monster` but should still be gated.
        return entity instanceof org.bukkit.entity.Phantom
                || entity instanceof org.bukkit.entity.Slime
                || entity instanceof org.bukkit.entity.Ghast
                || entity instanceof org.bukkit.entity.Hoglin
                || entity instanceof org.bukkit.entity.Shulker;
    }

    // ── Explosions ──────────────────────────────────────────────────────────────

    /** Strips roads, borders and blocks inside no-explosion plots from entity explosion block lists. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onEntityExplode(@NotNull EntityExplodeEvent event) {
        // One world check for the whole blast instead of one per block: a large
        // chain explosion can carry thousands of blocks.
        if (!plots.isPlotWorld(event.getLocation())) return;
        event.blockList().removeIf(block -> plots.isSafeFromExplosions(block.getLocation()));
    }

    /** Strips roads, borders and blocks inside no-explosion plots from block explosion block lists. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockExplode(@NotNull BlockExplodeEvent event) {
        if (!plots.isPlotWorld(event.getBlock().getLocation())) return;
        event.blockList().removeIf(block -> plots.isSafeFromExplosions(block.getLocation()));
    }

    /** Keeps explosions from breaking item frames and paintings where they must leave blocks alone. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHangingExplode(@NotNull HangingBreakEvent event) {
        if (event.getCause() == HangingBreakEvent.RemoveCause.EXPLOSION
                && plots.isSafeFromExplosions(event.getEntity().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** Keeps explosions from hurting frames, armour stands and peaceful mobs where they must leave blocks alone. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onExplosionDamage(@NotNull EntityDamageEvent event) {
        var explosion = event.getCause() == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION
                || event.getCause() == EntityDamageEvent.DamageCause.BLOCK_EXPLOSION;
        if (explosion && PlotProtectionListener.isProperty(event.getEntity())
                && plots.isSafeFromExplosions(event.getEntity().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** Keeps explosions from hurting vehicles where they must leave blocks alone, whoever or whatever lit them. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onVehicleExplosionDamage(@NotNull VehicleDamageEvent event) {
        event.setCancelled(isForbiddenExplosion(event.getDamageSource(), event.getVehicle()));
    }

    /** Like {@link #onVehicleExplosionDamage}, for vehicles that an explosion destroys at once. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onVehicleExplode(@NotNull VehicleDestroyEvent event) {
        event.setCancelled(isForbiddenExplosion(event.getDamageSource(), event.getVehicle()));
    }

    private boolean isForbiddenExplosion(@NotNull DamageSource source, @NotNull Vehicle vehicle) {
        return DamageTypeTags.IS_EXPLOSION.isTagged(source.getDamageType())
                && plots.isSafeFromExplosions(vehicle.getLocation());
    }

    // ── Fire spread / burn ──────────────────────────────────────────────────────

    /** Cancels fire spread into plots with {@link PlotFlag#FIRE_SPREAD} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockSpread(@NotNull BlockSpreadEvent event) {
        Block source = event.getSource();
        if (source.getType() != Material.FIRE) return;
        var plot = plots.getPlotAt(event.getBlock().getLocation()).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.FIRE_SPREAD)) {
            event.setCancelled(true);
        }
    }

    /** Cancels block burn in plots with {@link PlotFlag#FIRE_SPREAD} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockBurn(@NotNull BlockBurnEvent event) {
        var plot = plots.getPlotAt(event.getBlock().getLocation()).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.FIRE_SPREAD)) {
            event.setCancelled(true);
        }
    }

    // ── Keep inventory ──────────────────────────────────────────────────────────

    /**
     * Applies keep-inventory on death for plots with {@link PlotFlag#KEEP_INVENTORY} enabled.
     *
     * <p>Deliberately {@code NORMAL} without {@code ignoreCancelled}, unlike every
     * other handler here: {@link PlayerDeathEvent} is not {@code Cancellable}, so
     * {@code ignoreCancelled = true} would be meaningless. Do not "harmonise" this
     * with its siblings.
     */
    @EventHandler(priority = EventPriority.NORMAL)
    public void onPlayerDeath(@NotNull PlayerDeathEvent event) {
        var plot = plots.getPlotAt(event.getEntity().getLocation()).orElse(null);
        if (plot == null) return;
        if (plots.getFlag(plot, PlotFlag.KEEP_INVENTORY)) {
            event.setKeepInventory(true);
            event.getDrops().clear();
            event.setKeepLevel(true);
            event.setDroppedExp(0);
        }
    }

    // ── Liquid flow (water + lava) ──────────────────────────────────────────────

    /** Cancels liquid flow into plots with {@link PlotFlag#LIQUID_FLOW} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onLiquidFlow(@NotNull BlockFromToEvent event) {
        // BlockFromToEvent fires for every flowing fluid tick server-wide, so bail
        // out on the allocation-free world check before touching the plot grid.
        var target = event.getToBlock().getLocation();
        if (!plots.isPlotWorld(target)) return;

        var plot = plots.getPlotAt(target).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.LIQUID_FLOW)) {
            event.setCancelled(true);
        }
    }

    // ── Ice / snow form + melt ──────────────────────────────────────────────────

    /** Cancels ice/snow melt in plots with {@link PlotFlag#ICE_FORM_MELT} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onIceMelt(@NotNull BlockFadeEvent event) {
        var type = event.getBlock().getType();
        if (type != Material.ICE && type != Material.FROSTED_ICE && type != Material.SNOW
                && type != Material.SNOW_BLOCK) return;
        var plot = plots.getPlotAt(event.getBlock().getLocation()).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.ICE_FORM_MELT)) {
            event.setCancelled(true);
        }
    }

    /** Cancels ice/snow formation in plots with {@link PlotFlag#ICE_FORM_MELT} disabled. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onIceForm(@NotNull BlockFormEvent event) {
        var newType = event.getNewState().getType();
        if (newType != Material.ICE && newType != Material.SNOW
                && newType != Material.SNOW_BLOCK) return;
        var plot = plots.getPlotAt(event.getBlock().getLocation()).orElse(null);
        if (plot == null) return;
        if (!plots.getFlag(plot, PlotFlag.ICE_FORM_MELT)) {
            event.setCancelled(true);
        }
    }

    // ── Entry blocking ──────────────────────────────────────────────────────────
    //
    // Player movement fires every tick, so we only do the cross-plot lookup
    // when the block-x or block-z actually changes. Players who can't enter
    // are pushed back to their previous location.

    /** Pushes players back when they enter a plot with {@link PlotFlag#ENTRY} disabled or are denied. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPlayerMove(@NotNull PlayerMoveEvent event) {
        var to = event.getTo();
        var from = event.getFrom();
        if (to.getBlockX() == from.getBlockX() && to.getBlockZ() == from.getBlockZ()) return;

        // Cheapest possible guard first. On most servers the overwhelming majority of
        // movement happens outside plot worlds, and this exits before getPlotAt
        // allocates a PlotCoord and two Optionals.
        if (!plots.isPlotWorld(to)) return;

        var plot = plots.getPlotAt(to).orElse(null);
        if (plot == null) return;

        // Resolved once: canBuild and isDenied would otherwise each hit the
        // permission provider, giving two lookups per block-boundary crossing.
        var player = event.getPlayer();
        var bypass = plots.hasProtectBypass(player);
        if (plots.canBuild(player, plot, bypass)) return;
        if (plots.isDenied(player, plot, bypass)) {
            event.setTo(from);
            return;
        }
        if (!plots.getFlag(plot, PlotFlag.ENTRY)) {
            event.setTo(from);
        }
    }
}
