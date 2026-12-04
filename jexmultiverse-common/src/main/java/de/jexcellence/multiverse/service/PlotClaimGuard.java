package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotCoord;
import org.jetbrains.annotations.NotNull;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;
import java.util.function.Predicate;

/**
 * Reservations for plot claims that are still being saved. A claim reserves its cell and, for limited claims, one
 * slot of its owner before the database insert, and releases both after the plot is cached. Two claims of the same
 * cell, or two claims that together pass an owner's limit, can therefore no longer both succeed.
 */
final class PlotClaimGuard {

    private final Set<PlotCoord> pendingCells = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> pendingByOwner = new HashMap<>();

    /**
     * Reserves a cell unless it is claimed or already reserved.
     *
     * @param coord   the cell
     * @param claimed whether the cell is claimed in the cache
     * @return whether the caller now holds the reservation
     */
    boolean reserveCell(@NotNull PlotCoord coord, @NotNull Predicate<PlotCoord> claimed) {
        return !claimed.test(coord) && pendingCells.add(coord);
    }

    /**
     * Releases a cell reservation; call after the plot is cached or the claim failed.
     *
     * @param coord the cell
     */
    void releaseCell(@NotNull PlotCoord coord) {
        pendingCells.remove(coord);
    }

    /**
     * Whether a claim of the cell is in progress.
     *
     * @param coord the cell
     * @return whether the cell is reserved
     */
    boolean isReserved(@NotNull PlotCoord coord) {
        return pendingCells.contains(coord);
    }

    /**
     * Reserves one claim slot of an owner if owned plots plus claims in progress stay below the limit.
     *
     * @param owner the owner
     * @param owned the owner's cached plot count
     * @param limit the owner's claim limit
     * @return whether the caller now holds a slot
     */
    synchronized boolean reserveOwnerSlot(@NotNull UUID owner, @NotNull IntSupplier owned, int limit) {
        int pending = pendingByOwner.getOrDefault(owner, 0);
        if (owned.getAsInt() + pending >= limit) {
            return false;
        }
        pendingByOwner.put(owner, pending + 1);
        return true;
    }

    /**
     * Releases one claim slot of an owner.
     *
     * @param owner the owner
     */
    synchronized void releaseOwnerSlot(@NotNull UUID owner) {
        pendingByOwner.computeIfPresent(owner, (key, pending) -> pending > 1 ? pending - 1 : null);
    }
}
