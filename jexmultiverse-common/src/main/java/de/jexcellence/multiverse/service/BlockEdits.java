package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.util.RegionWork;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.data.BlockData;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Block changes collected per chunk, so that {@link #apply} can write each chunk on the thread that
 * owns it. Later changes of the same block win. Physics are skipped.
 */
public final class BlockEdits {

    private record Edit(int x, int y, int z, @NotNull BlockData data) {
    }

    private record ChunkKey(int x, int z) {
    }

    private final Map<ChunkKey, List<Edit>> byChunk = new LinkedHashMap<>();

    void set(int x, int y, int z, @NotNull Material material) {
        set(x, y, z, material.createBlockData());
    }

    void set(int x, int y, int z, @NotNull BlockData data) {
        byChunk.computeIfAbsent(new ChunkKey(x >> 4, z >> 4), key -> new ArrayList<>())
                .add(new Edit(x, y, z, data));
    }

    /**
     * Writes the blocks. On Paper's main thread they are all placed when this returns.
     *
     * @return a future that completes when every chunk is written, exceptionally when one failed
     */
    @NotNull CompletableFuture<Void> apply(@NotNull World world) {
        return CompletableFuture.allOf(byChunk.entrySet().stream()
                .map(chunk -> RegionWork.onArea(world, chunk.getKey().x() << 4, chunk.getKey().z() << 4,
                        chunk.getKey().x() << 4, chunk.getKey().z() << 4,
                        () -> write(world, chunk.getValue())))
                .toArray(CompletableFuture[]::new));
    }

    private static void write(@NotNull World world, @NotNull List<Edit> edits) {
        for (var edit : edits) {
            world.getBlockAt(edit.x(), edit.y(), edit.z()).setBlockData(edit.data(), false);
        }
    }
}
