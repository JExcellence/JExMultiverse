package de.jexcellence.multiverse.config;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An existing server gets the new spawn names once, next to its own changes. */
class SpawnAliasUpdateTest {

    private static final String SAVED = """
            # JExCommand 2.0 tree - /spawn
            name: spawn
            aliases:
              - pspawn
              - lobby
              - heim
            permission: "custom.spawn"
            senders: [player]
            """;

    @TempDir
    private Path folder;

    @Test
    void anOlderFileGetsTheMissingNamesAndKeepsItsOwnSettings() throws IOException {
        Path file = Files.writeString(folder.resolve("spawn.yml"), SAVED);

        assertTrue(SpawnAliasUpdate.apply(file));

        YamlConfiguration updated = YamlConfiguration.loadConfiguration(file.toFile());
        List<String> aliases = updated.getStringList("aliases");
        assertEquals(5, aliases.size());
        assertEquals(Set.of("pspawn", "lobby", "heim", "hub", "l"), Set.copyOf(aliases));
        assertEquals("custom.spawn", updated.getString("permission"));
        assertEquals(SAVED, Files.readString(folder.resolve("spawn.yml.pre-aliases.bak")));
    }

    @Test
    void aNameRemovedAfterwardsStaysRemoved() throws IOException {
        Path file = Files.writeString(folder.resolve("spawn.yml"), SAVED);
        SpawnAliasUpdate.apply(file);
        Files.writeString(file, Files.readString(file).replace("  - l\n", "").replace("  - l\r\n", ""));

        assertFalse(SpawnAliasUpdate.apply(file));

        assertFalse(YamlConfiguration.loadConfiguration(file.toFile()).getStringList("aliases").contains("l"));
    }
}
