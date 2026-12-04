package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotCoord;
import org.jetbrains.annotations.NotNull;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * Finds free plot cells ring by ring around the grid origin, so new plots stay close to spawn and to each other.
 * Ring {@code r} is the square outline of cells whose larger coordinate distance from the origin is {@code r};
 * ring 0 is the origin cell alone.
 */
final class PlotRings {

    private PlotRings() {
    }

    /**
     * Returns the first cell that is not taken, searching rings 0 to {@code maxRing} inclusive.
     *
     * @param worldName the plot world
     * @param maxRing   the largest ring to search
     * @param taken     whether a cell is claimed or reserved
     * @return the free cell, or empty if every searched cell is taken
     */
    static @NotNull Optional<PlotCoord> nearestFree(@NotNull String worldName, int maxRing,
                                                    @NotNull Predicate<PlotCoord> taken) {
        for (int ring = 0; ring <= maxRing; ring++) {
            var free = freeOnRing(worldName, ring, taken);
            if (free.isPresent()) {
                return free;
            }
        }
        return Optional.empty();
    }

    private static @NotNull Optional<PlotCoord> freeOnRing(@NotNull String worldName, int ring,
                                                           @NotNull Predicate<PlotCoord> taken) {
        if (ring == 0) {
            return free(new PlotCoord(worldName, 0, 0), taken);
        }
        for (int step = -ring; step < ring; step++) {
            int offset = step;
            var found = free(new PlotCoord(worldName, offset, -ring), taken)
                    .or(() -> free(new PlotCoord(worldName, ring, offset), taken))
                    .or(() -> free(new PlotCoord(worldName, -offset, ring), taken))
                    .or(() -> free(new PlotCoord(worldName, -ring, -offset), taken));
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    private static @NotNull Optional<PlotCoord> free(@NotNull PlotCoord coord, @NotNull Predicate<PlotCoord> taken) {
        return taken.test(coord) ? Optional.empty() : Optional.of(coord);
    }
}
