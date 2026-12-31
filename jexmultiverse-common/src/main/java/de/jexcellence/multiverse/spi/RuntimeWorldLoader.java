package de.jexcellence.multiverse.spi;

import io.papermc.paper.math.Position;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Opens worlds at runtime on servers whose {@link WorldCreator#createWorld()} throws, which is Folia.
 *
 * <p>The implementation lives in the {@code jexmultiverse-folia-nms} module and is found through
 * {@link java.util.ServiceLoader}.
 *
 * @author JExcellence
 * @since 3.5.0
 */
public interface RuntimeWorldLoader {

    /**
     * Spawn of a new world until the search for a safe one is done, and after a failed search. The
     * search itself often ends at 0, 64, 0 or 8, 64, 8, so this has to be another place.
     */
    Position PROVISIONAL_SPAWN = Position.block(15, 64, 15);

    /**
     * Creates the world, or opens it when its files exist, the way Paper's
     * {@link WorldCreator#createWorld()} does. Must be called on the global region thread.
     *
     * @param creator    name, environment, generator and spawn of the world
     * @param background runs the part that waits for chunks, off the tick threads
     * @return a future with the registered world, on any thread; it completes exceptionally when the
     *         world could not be opened, and the server does not know the world then
     */
    @NotNull CompletableFuture<World> loadWorld(@NotNull WorldCreator creator, @NotNull Executor background);

    /**
     * The folder the server takes a world of an older version over from, and deletes afterwards. It is
     * not always below {@link org.bukkit.Bukkit#getWorldContainer()}.
     *
     * @param name the world name
     * @return the folder, whether it exists or not
     */
    @NotNull Path legacyFolder(@NotNull String name);

    /**
     * Returns a backendId.
     *
     * @return a short identifier for logging - e.g. {@code "folia-nms"}
     */
    @NotNull String backendId();
}
