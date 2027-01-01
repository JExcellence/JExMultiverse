package de.jexcellence.multiverse.service;

import de.jexcellence.jexplatform.logging.JExLogger;
import de.jexcellence.jexplatform.scheduler.BukkitScheduler;
import de.jexcellence.multiverse.database.entity.MVWorld;
import de.jexcellence.multiverse.database.repository.MVWorldRepository;
import de.jexcellence.multiverse.factory.WorldFactory;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WorldRemovalTest {

    private static final String NAME = "plots";
    private static final Path FOLDER = Path.of("plots");

    @Mock
    private MVWorldRepository repository;
    @Mock
    private WorldFactory worlds;
    @Mock
    private PlotService plots;
    @Mock
    private BukkitScheduler scheduler;
    @Mock
    private JExLogger logger;
    @Mock
    private JavaPlugin plugin;
    @Mock
    private MVWorld row;

    private MultiverseService service;

    @BeforeEach
    void openWorld() {
        doAnswer(call -> {
            call.<Runnable>getArgument(0).run();
            return null;
        }).when(scheduler).runSync(any(Runnable.class));
        when(worlds.getKnownWorld(NAME)).thenReturn(Optional.of(row));
        when(worlds.isWorldLoaded(NAME)).thenReturn(true);
        when(worlds.resolveWorldFolder(NAME)).thenReturn(FOLDER);
        when(worlds.mayDelete(NAME, FOLDER)).thenReturn(true);
        when(worlds.unloadWorld(eq(NAME), anyBoolean(), anyBoolean())).thenReturn(true);
        when(worlds.loadWorld(row)).thenReturn(CompletableFuture.completedFuture(Optional.empty()));
        when(worlds.moveAsideForDeletion(FOLDER)).thenReturn(CompletableFuture.completedFuture(null));
        when(worlds.putBackDeleted(FOLDER)).thenReturn(CompletableFuture.completedFuture(null));
        when(worlds.deleteWorldFiles(NAME, FOLDER)).thenReturn(CompletableFuture.completedFuture(true));
        when(repository.deleteWithPlots(NAME)).thenReturn(CompletableFuture.completedFuture(1));
        service = new MultiverseService(new MultiverseEdition.PremiumEdition(), repository, worlds, logger, plugin, scheduler);
        service.attachPlotService(plots);
        service.markReady();
    }

    @Test
    void worldGoesBeforeItsRowsAndItsRowsBeforeItsFiles() {
        assertTrue(service.deleteWorld(NAME).join());

        var order = inOrder(worlds, repository);
        order.verify(worlds).unloadWorld(eq(NAME), anyBoolean(), anyBoolean());
        order.verify(repository).deleteWithPlots(NAME);
        order.verify(worlds).deleteWorldFiles(NAME, FOLDER);
    }

    @Test
    void nothingIsDeletedWhenTheServerKeepsTheWorld() {
        when(worlds.unloadWorld(eq(NAME), anyBoolean(), anyBoolean())).thenReturn(false);

        assertFalse(service.deleteWorld(NAME).join());

        verify(repository, never()).deleteWithPlots(anyString());
        verify(worlds, never()).deleteWorldFiles(anyString(), any());
    }

    @Test
    void failedDatabaseKeepsFilesAndClaimsAndOpensTheWorldAgain() {
        when(repository.deleteWithPlots(NAME)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("db")));

        assertFalse(service.deleteWorld(NAME).join());

        var order = inOrder(worlds, repository);
        order.verify(worlds).moveAsideForDeletion(FOLDER);
        order.verify(repository).deleteWithPlots(NAME);
        order.verify(worlds).putBackDeleted(FOLDER);
        order.verify(worlds).loadWorld(row);
        verify(plots, never()).forgetPlotsInWorld(anyString());
        verify(worlds, never()).deleteWorldFiles(anyString(), any());
        verify(worlds).loadWorld(row);
    }

    @Test
    void folderThatIsNotTheWorldsStopsTheDeletionFirst() {
        when(worlds.mayDelete(NAME, FOLDER)).thenReturn(false);

        assertFalse(service.deleteWorld(NAME).join());

        verify(worlds, never()).unloadWorld(anyString(), anyBoolean(), anyBoolean());
        verify(repository, never()).deleteWithPlots(anyString());
    }
}
