package de.jexcellence.multiverse.listener;

import de.jexcellence.jextranslate.R18nManager;
import de.jexcellence.multiverse.service.MultiverseService;
import de.jexcellence.multiverse.service.PlotFlag;
import de.jexcellence.multiverse.service.PlotService;
import de.jexcellence.multiverse.database.entity.Plot;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.AbstractVillager;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.ChestBoat;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Hanging;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Tameable;
import org.bukkit.entity.Vehicle;
import org.bukkit.entity.minecart.RideableMinecart;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleDamageEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gates block, entity and interaction events in PLOT worlds against plot ownership +
 * the trusted/denied member lists. All checks are synchronous reads against
 * {@link PlotService}'s in-memory cache.
 *
 * <p>Non-PLOT worlds and locations on roads are passed through untouched.
 *
 * @author JExcellence
 * @since 3.2.0
 */
public class PlotProtectionListener implements Listener {

    /** Minimum gap between protection-denied warnings sent to the same player. */
    private static final long WARN_COOLDOWN_MS = 1000L;

    /**
     * Per-player timestamp of the last denial warning.
     *
     * <p>Replaces Bukkit metadata, which keyed a {@code List<MetadataValue>} per
     * plugin per player and was never cleaned up. Entries are dropped on quit.
     */
    private final Map<UUID, Long> lastWarn = new ConcurrentHashMap<>();

    private final PlotService plots;
    private final MultiverseService mv;

    public PlotProtectionListener(@NotNull PlotService plots, @NotNull MultiverseService mv) {
        this.plots = plots;
        this.mv = mv;
    }

    // ── Block place / break ─────────────────────────────────────────────────────

    /** Cancels block placement by players who lack build rights on the plot. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockPlace(@NotNull BlockPlaceEvent event) {
        if (denyBuild(event.getPlayer(), event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** Cancels block breaking by players who lack build rights on the plot. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockBreak(@NotNull BlockBreakEvent event) {
        if (denyBuild(event.getPlayer(), event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** Cancels bucket fills by players who lack build rights on the plot. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBucketFill(@NotNull PlayerBucketFillEvent event) {
        if (denyBuild(event.getPlayer(), event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    /** Cancels bucket empties by players who lack build rights on the plot. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBucketEmpty(@NotNull PlayerBucketEmptyEvent event) {
        if (denyBuild(event.getPlayer(), event.getBlock().getLocation())) {
            event.setCancelled(true);
        }
    }

    // ── Interact (containers, redstone, doors, etc.) ────────────────────────────

    /** Cancels block interactions by players who lack build rights on the plot. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteract(@NotNull PlayerInteractEvent event) {
        var block = event.getClickedBlock();
        if (block == null) return;
        if (denyBuild(event.getPlayer(), block.getLocation())) {
            event.setCancelled(true);
        }
    }

    // ── Entities ────────────────────────────────────────────────────────────────

    /** Cancels hits on protected entities by players who lack build rights where the entity is. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onEntityDamage(@NotNull EntityDamageByEntityEvent event) {
        var attacker = playerBehind(event.getDamager());
        if (!isSelfDefence(attacker, event.getEntity())) {
            denyOnEntity(event, attacker, event.getEntity());
        }
    }

    /** Cancels hits on boats and minecarts by players who lack build rights where the vehicle is. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onVehicleDamage(@NotNull VehicleDamageEvent event) {
        denyOnEntity(event, playerBehind(event.getAttacker()), event.getVehicle());
    }

    /** Cancels the removal of item frames, paintings and leads by players who lack build rights there. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onHangingBreak(@NotNull HangingBreakByEntityEvent event) {
        denyOnEntity(event, playerBehind(event.getRemover()), event.getEntity());
    }

    /**
     * Cancels the use of protected entities by players who lack build rights there. Trading stays open to all,
     * and so does getting into boats, minecarts and onto wild mounts where no plot is claimed.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onInteractEntity(@NotNull PlayerInteractEntityEvent event) {
        var entity = event.getRightClicked();
        if (!(entity instanceof AbstractVillager) && !(entity instanceof ArmorStand)
                && !isMounting(event.getPlayer(), event.getHand(), entity)) {
            denyOnEntity(event, event.getPlayer(), entity);
        }
    }

    /** Cancels pulling protected entities with a fishing rod by players who lack build rights where the entity is. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onFish(@NotNull PlayerFishEvent event) {
        if (event.getState() == PlayerFishEvent.State.CAUGHT_ENTITY && event.getCaught() != null) {
            denyOnEntity(event, event.getPlayer(), event.getCaught());
        }
    }

    /** Cancels equipment changes of armour stands by players who lack build rights there. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onArmorStand(@NotNull PlayerArmorStandManipulateEvent event) {
        denyOnEntity(event, event.getPlayer(), event.getRightClicked());
    }

    private void denyOnEntity(@NotNull Cancellable event, @Nullable Player player, @NotNull Entity entity) {
        if (player != null && isProtected(entity, player) && denyBuild(player, placeOf(entity))) {
            event.setCancelled(true);
        }
    }

    /** Hitting an animal that is after the player, where no plot is claimed. */
    private boolean isSelfDefence(@Nullable Player player, @NotNull Entity entity) {
        return player != null && entity instanceof Mob mob && player.equals(mob.getTarget())
                && plots.getPlotAt(entity.getLocation()).isEmpty();
    }

    private boolean isMounting(@NotNull Player player, @NotNull EquipmentSlot hand, @NotNull Entity entity) {
        var item = player.getInventory().getItem(hand).getType();
        if (player.isSneaking() || item == Material.LEAD || item == Material.NAME_TAG || item == Material.SHEARS
                || (entity instanceof ChestBoat && !entity.isEmpty())
                || plots.getPlotAt(entity.getLocation()).isPresent()) {
            return false;
        }
        boolean wildMount = entity instanceof Vehicle && entity instanceof Mob
                && !(entity instanceof Tameable mount && mount.isTamed());
        return entity instanceof Boat || entity instanceof RideableMinecart || wildMount;
    }

    /** Monsters stay fair game, other plugins' displays and hitboxes stay usable, and pets obey their owner. */
    private static boolean isProtected(@NotNull Entity entity, @NotNull Player player) {
        if (entity instanceof Tameable pet && player.getUniqueId().equals(pet.getOwnerUniqueId())) {
            return false;
        }
        return isProperty(entity);
    }

    /** Frames, armour stands, vehicles and peaceful mobs: what belongs to a place and not to a fight. */
    static boolean isProperty(@NotNull Entity entity) {
        return entity instanceof Hanging || entity instanceof ArmorStand || entity instanceof Vehicle
                || (entity instanceof Mob && !(entity instanceof Enemy));
    }

    /** A frame on the outside of a plot hangs over the road, but belongs to the block that holds it. */
    private static @NotNull Location placeOf(@NotNull Entity entity) {
        return entity instanceof Hanging hanging
                ? entity.getLocation().getBlock().getRelative(hanging.getAttachedFace()).getLocation()
                : entity.getLocation();
    }

    // ── PvP ─────────────────────────────────────────────────────────────────────

    /**
     * Cancels PvP in plots where the {@link PlotFlag#PVP} flag is disabled.
     *
     * <p>For ranged attacks (bow, trident, thrown weapons, …) {@code getDamager()}
     * is the projectile itself, not the player who fired it, so the shooter is
     * resolved explicitly - otherwise any ranged attack silently skipped this
     * check entirely and bypassed plot PvP protection.
     */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPvp(@NotNull EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        Player attacker = attackerFrom(event.getDamager());
        if (attacker == null) return;
        var plot = plots.getPlotAt(victim.getLocation()).orElse(null);
        // road or unclaimed = vanilla rules apply
        if (plot == null) return;
        // PvP allowed when: both are owner/trusted (any PvP among friends), OR
        // the plot's `pvp` flag is enabled (anyone can fight here).
        if (plots.canBuild(attacker, plot) && plots.canBuild(victim, plot)) return;
        if (plots.getFlag(plot, PlotFlag.PVP)) return;
        event.setCancelled(true);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────

    /**
     * True if the player should be prevented from acting at the location.
     * Four cases (in priority order):
     * <ol>
     *   <li>Player holds {@code jexplots.bypass.protect} → allow (staff
     *       all-access).</li>
     *   <li>Location is on a CLAIMED plot and the player is neither owner
     *       nor trusted → deny with the owner's name.</li>
     *   <li>Location is on an UNCLAIMED plot in a PLOT world → deny
     *       unless the player holds {@code jexplots.bypass.roads} (the
     *       road bypass perm doubles as "I'm staff and can edit
     *       unclaimed terrain"). Otherwise plots could be vandalised
     *       before they're claimed.</li>
     *   <li>Location is on a ROAD / BORDER in a PLOT world → deny unless
     *       the player holds {@code jexplots.bypass.roads}. Roads are
     *       protected public infrastructure.</li>
     *   <li>Otherwise → allow.</li>
     * </ol>
     */
    private boolean denyBuild(@NotNull Player player, @NotNull Location location) {
        if (player.hasPermission("jexplots.bypass.protect")) return false;

        var plot = plots.getPlotAt(location).orElse(null);
        if (plot != null) {
            return denyOnClaimedPlot(player, plot, location);
        }

        // Not claimed. Either an unclaimed plot interior, or road/border.
        var inUnclaimedPlot = mv.plotAt(location).isPresent();
        if (inUnclaimedPlot) {
            if (player.hasPermission("jexplots.bypass.roads")) return false;
            warnDenied(player, "plot.protection.unclaimed_denied", Map.of());
            return true;
        }
        if (mv.isRoadOrBorder(location)) {
            if (player.hasPermission("jexplots.bypass.roads")) return false;
            warnDenied(player, "plot.protection.road_denied", Map.of());
            return true;
        }
        return false;
    }

    private boolean denyOnClaimedPlot(@NotNull Player player, @NotNull Plot plot, @NotNull Location location) {
        if (!plots.canBuild(player, plot)) {
            warnDenied(player, "plot.protection.denied", Map.of("owner_name", plot.getOwnerName()));
            return true;
        }
        if (!plots.isInsideBuildArea(plot, location)) {
            warnDenied(player, "plot.protection.outside_build_area", Map.of());
            return true;
        }
        return false;
    }

    /** Resolves the attacking player from a direct hit or a projectile's shooter. */
    private static @Nullable Player attackerFrom(@Nullable Entity damager) {
        if (damager instanceof Player player) {
            return player;
        }
        if (damager instanceof Projectile projectile && projectile.getShooter() instanceof Player shooter) {
            return shooter;
        }
        return null;
    }

    /** Like {@link #attackerFrom}, and also who lit the TNT, threw the lingering potion or owns the pet. */
    private static @Nullable Player playerBehind(@Nullable Entity damager) {
        var source = switch (damager) {
            case TNTPrimed tnt -> tnt.getSource();
            case AreaEffectCloud cloud -> cloud.getSource();
            case Tameable pet -> pet.getOwner();
            case null, default -> null;
        };
        return source instanceof Player player ? player : attackerFrom(damager);
    }

    private void warnDenied(@NotNull Player player, @NotNull String key,
                             @NotNull Map<String, Object> placeholders) {
        long now = System.currentTimeMillis();
        var last = lastWarn.get(player.getUniqueId());
        if (last != null && now - last < WARN_COOLDOWN_MS) return;
        lastWarn.put(player.getUniqueId(), now);
        var builder = R18nManager.getInstance().msg(key).prefix();
        placeholders.forEach((k, v) -> builder.with(k, String.valueOf(v)));
        builder.send(player);
    }

    /** Drops the rate-limit entry so the map cannot grow without bound. */
    @EventHandler
    public void onQuit(@NotNull PlayerQuitEvent event) {
        lastWarn.remove(event.getPlayer().getUniqueId());
    }
}
