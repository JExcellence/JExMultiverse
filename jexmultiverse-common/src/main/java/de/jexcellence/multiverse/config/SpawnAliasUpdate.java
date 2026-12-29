package de.jexcellence.multiverse.config;

import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Adds the names {@code /hub}, {@code /lobby} and {@code /l} to a {@code commands/spawn.yml} saved by an older version.
 * JExCommand reads the file in the plugin folder, so new names in the jar alone never reach an existing server. Runs
 * once: a marker line keeps names an admin removes afterwards removed.
 */
public final class SpawnAliasUpdate {

    private static final String MARKER = "# spawn-aliases: 2";
    private static final String ALIASES = "aliases:";
    private static final List<String> NAMES = List.of("hub", "lobby", "l");

    private SpawnAliasUpdate() {
    }

    /**
     * Updates {@code file} and keeps the old one as {@code spawn.yml.pre-aliases.bak}.
     *
     * @param file the saved command file
     * @return whether the file was changed; {@code false} when it is missing, up to date or has no alias list
     */
    public static boolean apply(@NotNull Path file) throws IOException {
        if (!Files.exists(file)) {
            return false;
        }
        String text = Files.readString(file, StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>(text.lines().toList());
        int aliases = lines.indexOf(ALIASES);
        if (text.contains(MARKER) || aliases < 0) {
            return false;
        }
        List<String> missing = NAMES.stream().map(name -> "  - " + name).filter(line -> !lines.contains(line)).toList();
        lines.addAll(aliases + 1, missing);
        lines.addFirst(MARKER);
        Files.copy(file, file.resolveSibling(file.getFileName() + ".pre-aliases.bak"));
        Files.write(file, lines, StandardCharsets.UTF_8);
        return true;
    }
}
