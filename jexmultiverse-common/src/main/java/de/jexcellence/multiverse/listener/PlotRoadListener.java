package de.jexcellence.multiverse.listener;

import com.destroystokyo.paper.event.block.BlockDestroyEvent;
import de.jexcellence.multiverse.service.PlotService;
import org.bukkit.block.Block;
import org.bukkit.event.Cancellable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockPistonEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.jetbrains.annotations.NotNull;

import java.util.List;

/**
 * Keeps roads and plot borders in place. {@code /plot border} makes its blocks out of nothing, so nothing may move
 * them or turn them into items. Explosions are handled in {@link PlotFlagListener}, players in
 * {@link PlotProtectionListener}.
 */
public class PlotRoadListener implements Listener {

    private final PlotService plots;

    public PlotRoadListener(@NotNull PlotService plots) {
        this.plots = plots;
    }

    /** Stops a piston that would push or break a road or border block, or push anything from a plot over the road. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPistonExtend(@NotNull BlockPistonExtendEvent event) {
        keepPiston(event, event.getBlocks());
    }

    /** Stops a sticky piston that would pull a road or border block, or anything between a plot and the road. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onPistonRetract(@NotNull BlockPistonRetractEvent event) {
        keepPiston(event, event.getBlocks());
    }

    private void keepPiston(@NotNull BlockPistonEvent event, @NotNull List<Block> blocks) {
        keep(event, blocks);
        if (blocks.stream().anyMatch(block -> plots.crossesRoadEdge(block, block.getRelative(event.getDirection())))) {
            event.setCancelled(true);
        }
    }

    /** Stops withers and endermen that would take a road or border block. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onEntityChangeBlock(@NotNull EntityChangeBlockEvent event) {
        if (event.getTo().isAir()) {
            keep(event, List.of(event.getBlock()));
        }
    }

    /** Stops liquids that would wash a border block away. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onLiquidFlow(@NotNull BlockFromToEvent event) {
        var target = event.getToBlock();
        if (!target.isEmpty() && !target.isLiquid()) {
            keep(event, List.of(target));
        }
    }

    /** Stops a border block from breaking off because nothing supports it. */
    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onBlockDestroy(@NotNull BlockDestroyEvent event) {
        keep(event, List.of(event.getBlock()));
    }

    private void keep(@NotNull Cancellable event, @NotNull List<Block> blocks) {
        if (blocks.stream().anyMatch(plots::isRoadStructure)) {
            event.setCancelled(true);
        }
    }
}
