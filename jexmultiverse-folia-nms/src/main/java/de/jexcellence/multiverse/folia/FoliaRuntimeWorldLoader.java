package de.jexcellence.multiverse.folia;

import de.jexcellence.multiverse.spi.RuntimeWorldLoader;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.logging.Level;
import java.util.logging.Logger;

import static de.jexcellence.multiverse.folia.ServerReflection.call;
import static de.jexcellence.multiverse.folia.ServerReflection.read;
import static de.jexcellence.multiverse.folia.ServerReflection.type;

/** Opens worlds on Folia through {@link FoliaNmsWorldFactory}. */
public final class FoliaRuntimeWorldLoader implements RuntimeWorldLoader {

    private static final Logger LOGGER = Logger.getLogger(FoliaRuntimeWorldLoader.class.getName());

    @Override
    public @NotNull String backendId() {
        return "folia-nms";
    }

    /** Asks the same storage in the same way as the server's {@code LegacyCraftBukkitWorldMigration}. */
    @Override
    public @NotNull Path legacyFolder(@NotNull String name) {
        final Object server = call(type("org.bukkit.craftbukkit.CraftServer"), "getServer").on(Bukkit.getServer());
        final Object access = read(type("net.minecraft.server.MinecraftServer"), "storageSource").of(server);
        final Class<?> storage = type("net.minecraft.world.level.storage.LevelStorageSource");
        final Object source = call(type(storage.getName() + "$LevelStorageAccess"), "parent").on(access);
        return (Path) call(storage, "getLevelPath", String.class).on(source, name);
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
                                    + "', it is searched again when the world next opens");
                        }
                        return registered.world();
                    });
        } catch (final Exception | LinkageError ex) {
            return CompletableFuture.failedFuture(ex);
        }
    }
}
