package de.jexcellence.multiverse.util;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;

/** Runs block work on the thread that owns the blocks: at once on Paper, in the owning region on Folia. */
public final class RegionWork {

    private RegionWork() {
    }

    /** Like {@link #onArea} for a single block. */
    public static @NotNull CompletableFuture<Void> at(@NotNull Location location, @NotNull Runnable task) {
        return onArea(location.getWorld(), location.getBlockX(), location.getBlockZ(),
                location.getBlockX(), location.getBlockZ(), task);
    }

    /**
     * Runs the task where every block of the area may be changed. When the current thread owns the
     * area, as Paper's main thread always does, the task has run when this returns. Otherwise the
     * chunks are loaded first and the task runs in their region; loaded neighbouring chunks always
     * share one.
     *
     * @return a future that completes after the task, exceptionally when it failed
     */
    public static @NotNull CompletableFuture<Void> onArea(@NotNull World world, int minX, int minZ,
                                                          int maxX, int maxZ, @NotNull Runnable task) {
        int minChunkX = minX >> 4;
        int minChunkZ = minZ >> 4;
        int maxChunkX = maxX >> 4;
        int maxChunkZ = maxZ >> 4;
        var done = new CompletableFuture<Void>();
        Runnable owned = () -> {
            try {
                task.run();
                done.complete(null);
            } catch (Exception | Error e) {
                done.completeExceptionally(e);
            }
        };
        if (Bukkit.isOwnedByCurrentRegion(world, minChunkX, minChunkZ, maxChunkX, maxChunkZ)) {
            owned.run();
            return done;
        }
        world.getChunksAtAsync(minChunkX, minChunkZ, maxChunkX, maxChunkZ, true, () -> {
            if (Bukkit.isOwnedByCurrentRegion(world, minChunkX, minChunkZ, maxChunkX, maxChunkZ)) {
                owned.run();
            } else {
                done.completeExceptionally(new IllegalStateException("chunks " + minChunkX + "," + minChunkZ
                        + " to " + maxChunkX + "," + maxChunkZ + " of '" + world.getName()
                        + "' do not belong to one region"));
            }
        });
        return done;
    }
}
