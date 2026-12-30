package de.jexcellence.multiverse.folia;

import com.google.gson.JsonObject;
import de.jexcellence.multiverse.folia.ServerReflection.Call;
import de.jexcellence.multiverse.folia.ServerReflection.Create;
import de.jexcellence.multiverse.folia.ServerReflection.Read;
import de.jexcellence.multiverse.spi.RuntimeWorldLoader;
import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.generator.ChunkGenerator;
import org.bukkit.generator.WorldInfo;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;

import static de.jexcellence.multiverse.folia.ServerReflection.call;
import static de.jexcellence.multiverse.folia.ServerReflection.create;
import static de.jexcellence.multiverse.folia.ServerReflection.read;
import static de.jexcellence.multiverse.folia.ServerReflection.type;

/**
 * Builds and registers a world the way Paper 26.3's {@code CraftServer#createWorld} does, for Folia,
 * which throws there although the server core below can still do it.
 *
 * <p>Every server member is bound in the constructor, so a server that lacks one refuses before
 * anything is created or migrated.
 *
 * <p>One step differs: the search for a new world's spawn loads chunks and would block the global
 * region. The world registers with a provisional spawn instead and {@link #findSpawn} runs the
 * server's own search afterwards, off the tick threads. Until that is done the world counts as not
 * initialized, so a stop in between or a failed search leaves it to be searched when it next opens.
 */
final class FoliaNmsWorldFactory {

    private final Class<?> tServer = type("net.minecraft.server.MinecraftServer");
    private final Class<?> tCraftServer = type("org.bukkit.craftbukkit.CraftServer");
    private final Class<?> tLevel = type("net.minecraft.server.level.ServerLevel");
    private final Class<?> tLevelData = type("net.minecraft.world.level.storage.ServerLevelData");
    private final Class<?> tLoadListener = type("net.minecraft.server.level.progress.LevelLoadListener");
    private final Class<?> tResourceKey = type("net.minecraft.resources.ResourceKey");
    private final Class<?> tRegistries = type("net.minecraft.core.registries.Registries");
    private final Class<?> tRegistryAccess = type("net.minecraft.core.RegistryAccess");
    private final Class<?> tRegistryLookup = type("net.minecraft.core.HolderLookup$Provider");
    private final Class<?> tStorage = type("net.minecraft.world.level.storage.LevelStorageSource");
    private final Class<?> tStorageAccess =
            type("net.minecraft.world.level.storage.LevelStorageSource$LevelStorageAccess");
    private final Class<?> tSavedData = type("net.minecraft.world.level.saveddata.SavedData");
    private final Class<?> tSavedDataType = type("net.minecraft.world.level.saveddata.SavedDataType");
    private final Class<?> tSavedDataStorage = type("net.minecraft.world.level.storage.SavedDataStorage");
    private final Class<?> tDataFixer = type("com.mojang.datafixers.DataFixer");
    private final Class<?> tStem = type("net.minecraft.world.level.dimension.LevelStem");
    private final Class<?> tGenSettings = type("net.minecraft.world.level.levelgen.WorldGenSettings");
    private final Class<?> tDimensions = type("net.minecraft.world.level.levelgen.WorldDimensions");
    private final Class<?> tOptions = type("net.minecraft.world.level.levelgen.WorldOptions");
    private final Class<?> tDimensionSpec =
            type("net.minecraft.server.dedicated.DedicatedServerProperties$WorldDimensionData");
    private final Class<?> tWorldData = type("net.minecraft.world.level.storage.WorldData");
    private final Class<?> tLoader = type("io.papermc.paper.world.PaperWorldLoader");
    private final Class<?> tLoadedData = type("io.papermc.paper.world.PaperWorldLoader$LoadedWorldData");
    private final Class<?> tLevelOverrides = type("io.papermc.paper.world.saveddata.PaperLevelOverrides");
    private final Class<?> tLevelResource = type("net.minecraft.world.level.storage.LevelResource");

    private final Call getServer = call(tCraftServer, "getServer");
    private final Call getGenerator = call(tCraftServer, "getGenerator", String.class);
    private final Call getBiomeProvider = call(tCraftServer, "getBiomeProvider", String.class);
    private final Read bukkitWorlds = read(tCraftServer, "worlds");

    private final Read storageSource = read(tServer, "storageSource");
    private final Call registryAccess = call(tServer, "registryAccess");
    private final Call getWorldData = call(tServer, "getWorldData");
    private final Call getFixerUpper = call(tServer, "getFixerUpper");
    private final Call addLevel = call(tServer, "addLevel", tLevel);
    private final Call removeLevel = call(tServer, "removeLevel", tLevel);
    private final Call initWorld = call(tServer, "initWorld", tLevel, WorldCreator.class);
    private final Call prepareLevel = call(tServer, "prepareLevel", tLevel);
    private final Call setInitialSpawn = call(tServer, "setInitialSpawn",
            tLevel, tLevelData, boolean.class, boolean.class, tLoadListener);

    private final Read dimensionRegistry = read(tRegistries, "DIMENSION");
    private final Read stemRegistry = read(tRegistries, "LEVEL_STEM");
    private final Call lookupRegistry = call(tRegistryAccess, "lookupOrThrow", tResourceKey);
    private final Call registryValue = call(type("net.minecraft.core.Registry"), "getValue", tResourceKey);
    private final Call holderValue = call(type("net.minecraft.core.Holder"), "value");
    private final Call toResourceKey = call(type("org.bukkit.craftbukkit.util.CraftNamespacedKey"),
            "toResourceKey", tResourceKey, NamespacedKey.class);

    private final Call migrateApiWorld = call(type("io.papermc.paper.world.migration.WorldFolderMigration"),
            "migrateApiWorld", tStorageAccess, tRegistryLookup, String.class, tResourceKey, tResourceKey);
    private final Call loadWorldData = call(tLoader, "loadWorldData", tServer, tResourceKey, String.class);
    private final Call loadedName = call(tLoadedData, "bukkitName");
    private final Call loadedUuid = call(tLoadedData, "uuid");
    private final Call loadedOverrides = call(tLoadedData, "levelOverrides");
    private final Call setHardcore = call(tLevelOverrides, "setHardcore", boolean.class);

    private final Read genSettingsType = read(tGenSettings, "TYPE");
    private final Create newGenSettings = create(tGenSettings, tOptions, tDimensions);
    private final Call genOptions = call(tGenSettings, "options");
    private final Call genDimensions = call(tGenSettings, "dimensions");
    private final Create newOptions = create(tOptions, long.class, boolean.class, boolean.class);
    private final Call optionsSeed = call(tOptions, "seed");
    private final Call bonusChest = call(tOptions, "generateBonusChest");
    private final Create newDimensionSpec = create(tDimensionSpec, JsonObject.class, String.class);
    private final Call buildDimensions = call(tDimensionSpec, "create", tRegistryLookup);
    private final Call stemOf = call(tDimensions, "get", tResourceKey);
    private final Call stemType = call(tStem, "type");
    private final Call stemGenerator = call(tStem, "generator");

    private final Call readSavedData = call(tStorage, "readExistingSavedData",
            tStorageAccess, tResourceKey, tRegistryLookup, tSavedDataType);
    private final Call dataResult = call(type("com.mojang.serialization.DataResult"), "result");
    private final Call dimensionPath = call(tStorageAccess, "getDimensionPath", tResourceKey);
    private final Read dataFolder = read(tLevelResource, "DATA");
    private final Call resourceId = call(tLevelResource, "id");
    private final Create newSavedDataStorage = create(tSavedDataStorage, Path.class, tDataFixer, tRegistryLookup);
    private final Call storeSavedData = call(tSavedDataStorage, "set", tSavedDataType, tSavedData);

    private final Call enabledFeatures = call(tWorldData, "enabledFeatures");
    private final Call isDebugWorld = call(tWorldData, "isDebugWorld");
    private final Call obfuscateSeed = call(type("net.minecraft.world.level.biome.BiomeManager"),
            "obfuscateSeed", long.class);
    private final Call backgroundExecutor = call(type("net.minecraft.util.Util"), "backgroundExecutor");
    private final Create newWorldInfo = create(type("org.bukkit.craftbukkit.generator.CraftWorldInfo"),
            String.class, NamespacedKey.class, long.class, type("net.minecraft.world.flag.FeatureFlagSet"),
            World.Environment.class, type("net.minecraft.world.level.dimension.DimensionType"),
            type("net.minecraft.world.level.chunk.ChunkGenerator"), tRegistryAccess, UUID.class);

    private final Create newPhantomSpawner = create(type("net.minecraft.world.level.levelgen.PhantomSpawner"));
    private final Create newPatrolSpawner = create(type("net.minecraft.world.level.levelgen.PatrolSpawner"));
    private final Create newCatSpawner = create(type("net.minecraft.world.entity.npc.CatSpawner"));
    private final Create newVillageSiege = create(type("net.minecraft.world.entity.ai.village.VillageSiege"));
    private final Create newTraderSpawner = create(
            type("net.minecraft.world.entity.npc.wanderingtrader.WanderingTraderSpawner"), tSavedDataStorage);

    private final Create newLevel = create(tLevel,
            tServer, Executor.class, tStorageAccess, tGenSettings, tResourceKey, tStem, boolean.class, long.class,
            List.class, boolean.class, tResourceKey, World.Environment.class, ChunkGenerator.class,
            BiomeProvider.class, tSavedDataStorage, tLoadedData);
    private final Call setSpawnSettings = call(tLevel, "setSpawnSettings", boolean.class);
    private final Call getWorld = call(tLevel, "getWorld");
    private final Read levelData = read(tLevel, "serverLevelData");
    private final Read levelGenSettings = read(tLevel, "worldGenSettings");
    private final Read loadListener = read(tLevel, "levelLoadListener");
    private final Call isInitialized = call(tLevelData, "isInitialized");
    private final Call setInitialized = call(tLevelData, "setInitialized", boolean.class);
    private final Call getRespawnData = call(tLevelData, "getRespawnData");
    private final Call setSpawn = call(tLevelData, "setSpawn",
            type("net.minecraft.world.level.storage.LevelData$RespawnData"));

    private final Object craftServer = Bukkit.getServer();
    private final Object server = getServer.on(craftServer);
    private final Object registries = registryAccess.on(server);
    private final Object storage = storageSource.of(server);

    /** A registered world; {@code needsSpawn} says whether {@link #findSpawn} still has to run. */
    record Registered(@NotNull Object level, @NotNull World world, boolean needsSpawn) {
    }

    /** Where a world lives in the server's registries. */
    private record Identity(@NotNull String name, @NotNull Object stemKey, @NotNull Object dimensionKey) {
    }

    /**
     * Creates or opens the world and registers it. Runs on the global region thread. When it throws,
     * the server does not know the world.
     */
    @NotNull Registered register(@NotNull WorldCreator creator) {
        final Identity identity = identify(creator);
        requireUnused(creator);
        migrateApiWorld.on(null, storage, registries, identity.name(), identity.stemKey(), identity.dimensionKey());

        Object level = null;
        try {
            level = buildLevel(creator, identity);
            if (!bukkitWorlds().containsKey(worldsKey(creator))) {
                throw new NmsWorldLoadException("the server refused '" + creator.name()
                        + "' because another loaded world has the same UUID");
            }
            addLevel.on(server, level);
            final boolean needsSpawn = creator.forcedSpawnPosition() == null
                    && !(boolean) isInitialized.on(levelData.of(level));
            initWorld.on(server, level, needsSpawn ? withProvisionalSpawn(creator) : creator);
            if (needsSpawn) {
                setInitialized.on(levelData.of(level), false);
            }
            setSpawnSettings.on(level, true);
            prepareLevel.on(server, level);
            return new Registered(level, (World) getWorld.on(level), needsSpawn);
        } catch (final RuntimeException | LinkageError ex) {
            forget(creator, level);
            throw ex;
        }
    }

    /**
     * Runs the server's spawn search for a new world. Loads chunks and waits for them, so it must run
     * off the tick threads. When it throws, the world has its provisional spawn again.
     */
    void findSpawn(@NotNull Object level) {
        final Object options = genOptions.on(levelGenSettings.of(level));
        final Object data = levelData.of(level);
        final Object provisional = getRespawnData.on(data);
        try {
            setInitialSpawn.on(null, level, data, bonusChest.on(options),
                    isDebugWorld.on(getWorldData.on(server)), loadListener.of(level));
            setInitialized.on(data, true);
        } catch (final RuntimeException ex) {
            setSpawn.on(data, provisional);
            throw ex;
        }
    }

    private @NotNull Identity identify(@NotNull WorldCreator creator) {
        final Object stemKey = read(tStem, switch (creator.environment()) {
            case NORMAL -> "OVERWORLD";
            case NETHER -> "NETHER";
            case THE_END -> "END";
            case CUSTOM -> throw new NmsWorldLoadException("environment CUSTOM cannot be created at runtime");
        }).of(null);
        return new Identity(creator.name(), stemKey,
                toResourceKey.on(null, dimensionRegistry.of(null), creator.key()));
    }

    private static void requireUnused(@NotNull WorldCreator creator) {
        if (Bukkit.getWorld(creator.name()) != null || Bukkit.getWorld(creator.key()) != null) {
            throw new NmsWorldLoadException("a world with the name '" + creator.name() + "' or the key '"
                    + creator.key() + "' is already loaded");
        }
    }

    private @NotNull Object buildLevel(@NotNull WorldCreator creator, @NotNull Identity identity) {
        final Object loaded = loadWorldData.on(null, server, identity.dimensionKey(), identity.name());
        final Object genSettings = readOrCreateGenSettings(creator, identity, loaded);
        final Object options = genOptions.on(genSettings);
        final Object dimensions = genDimensions.on(genSettings);
        final long seed = (long) optionsSeed.on(options);
        final Object stem = resolveStem(dimensions, identity);

        final ChunkGenerator generator = creator.generator() != null
                ? creator.generator()
                : (ChunkGenerator) getGenerator.on(craftServer, identity.name());
        final BiomeProvider biomes = resolveBiomes(creator, generator, stem, loaded, seed);

        final Object savedData = newSavedDataStorage.with(
                ((Path) dimensionPath.on(storage, identity.dimensionKey()))
                        .resolve((String) resourceId.on(dataFolder.of(null))),
                getFixerUpper.on(server), registries);
        storeSavedData.on(savedData, genSettingsType.of(null), newGenSettings.with(options, dimensions));

        return newLevel.with(server, backgroundExecutor.on(null), storage, genSettings, identity.dimensionKey(),
                stem, isDebugWorld.on(getWorldData.on(server)), obfuscateSeed.on(null, seed),
                creator.environment() == World.Environment.NORMAL ? customSpawners(savedData) : List.of(),
                true, identity.stemKey(), creator.environment(), generator, biomes, savedData, loaded);
    }

    /** Seed and dimensions from the world's own files, or new ones from the creator for a new world. */
    private @NotNull Object readOrCreateGenSettings(@NotNull WorldCreator creator, @NotNull Identity identity,
                                                    @NotNull Object loaded) {
        final Object existing = ((Optional<?>) dataResult.on(readSavedData.on(null, storage,
                identity.dimensionKey(), registries, genSettingsType.of(null)))).orElse(null);
        if (existing != null) {
            return existing;
        }
        final Object spec = newDimensionSpec.with(new JsonObject(),
                creator.type().name().toLowerCase(Locale.ROOT));
        setHardcore.on(loadedOverrides.on(loaded), creator.hardcore());
        return newGenSettings.with(
                newOptions.with(creator.seed(), creator.generateStructures(), creator.bonusChest()),
                buildDimensions.on(spec, registries));
    }

    private @NotNull Object resolveStem(@NotNull Object dimensions, @NotNull Identity identity) {
        final Object own = ((Optional<?>) stemOf.on(dimensions, identity.stemKey())).orElse(null);
        final Object stem = own != null
                ? own
                : registryValue.on(lookupRegistry.on(registries, stemRegistry.of(null)), identity.stemKey());
        if (stem == null) {
            throw new NmsWorldLoadException("no level stem " + identity.stemKey() + " for '" + identity.name() + "'");
        }
        return stem;
    }

    private @Nullable BiomeProvider resolveBiomes(@NotNull WorldCreator creator, @Nullable ChunkGenerator generator,
                                                  @NotNull Object stem, @NotNull Object loaded, long seed) {
        final BiomeProvider configured = creator.biomeProvider() != null
                ? creator.biomeProvider()
                : (BiomeProvider) getBiomeProvider.on(craftServer, creator.name());
        if (configured != null || generator == null) {
            return configured;
        }
        return generator.getDefaultBiomeProvider((WorldInfo) newWorldInfo.with(
                loadedName.on(loaded), creator.key(), seed, enabledFeatures.on(getWorldData.on(server)),
                creator.environment(), holderValue.on(stemType.on(stem)), stemGenerator.on(stem), registries,
                loadedUuid.on(loaded)));
    }

    private @NotNull List<Object> customSpawners(@NotNull Object savedData) {
        return List.of(newPhantomSpawner.with(), newPatrolSpawner.with(), newCatSpawner.with(),
                newVillageSiege.with(), newTraderSpawner.with(savedData));
    }

    private static @NotNull WorldCreator withProvisionalSpawn(@NotNull WorldCreator creator) {
        return new WorldCreator(creator.name())
                .forcedSpawnPosition(RuntimeWorldLoader.PROVISIONAL_SPAWN, 0, 0);
    }

    private void forget(@NotNull WorldCreator creator, @Nullable Object level) {
        bukkitWorlds().remove(worldsKey(creator));
        if (level != null) {
            removeLevel.on(server, level);
        }
    }

    @SuppressWarnings("unchecked")
    private @NotNull Map<String, World> bukkitWorlds() {
        return (Map<String, World>) bukkitWorlds.of(craftServer);
    }

    private static @NotNull String worldsKey(@NotNull WorldCreator creator) {
        return creator.name().toLowerCase(Locale.ROOT);
    }
}
