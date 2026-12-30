package de.jexcellence.multiverse.folia;

import de.jexcellence.multiverse.spi.RuntimeWorldLoader;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Opens worlds on Folia through {@link FoliaNmsWorldFactory}. */
public final class FoliaRuntimeWorldLoader implements RuntimeWorldLoader {

    private static final Logger LOGGER = Logger.getLogger(FoliaRuntimeWorldLoader.class.getName());

    @Override
    public @NotNull String backendId() {
        return "folia-nms";
    }

    @Override
    public @NotNull CompletableFuture<World> loadWorld(@NotNull WorldCreator creator, @NotNull Executor background) {
        try {
            final FoliaNmsWorldFactory factory = new FoliaNmsWorldFactory();
            final FoliaNmsWorldFactory.Registered registered = factory.register(creator);
            if (!registered.needsSpawn()) {
                return CompletableFuture.completedFuture(registered.world());
            }
            return CompletableFuture.runAsync(() -> factory.findSpawn(registered.level()), background)
                    .handle((done, failure) -> {
                        if (failure != null) {
                            LOGGER.log(Level.WARNING, failure, () -> "No spawn found for world '" + creator.name()
                                    + "', it keeps " + registered.world().getSpawnLocation());
                        }
                        return registered.world();
                    });
        } catch (final Exception | LinkageError ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }
}
