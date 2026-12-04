package de.jexcellence.multiverse.service;

import de.jexcellence.multiverse.api.PlotCoord;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlotClaimGuardTest {

    private static final PlotCoord CELL = new PlotCoord("plots", 1, 2);
    private static final UUID OWNER = UUID.randomUUID();

    private final PlotClaimGuard guard = new PlotClaimGuard();

    @Test
    void secondClaimOfACellInProgressIsRefused() {
        assertTrue(guard.reserveCell(CELL, coord -> false));
        assertFalse(guard.reserveCell(CELL, coord -> false));
        guard.releaseCell(CELL);
        assertTrue(guard.reserveCell(CELL, coord -> false));
    }

    @Test
    void claimedCellIsNeverReserved() {
        assertFalse(guard.reserveCell(CELL, coord -> true));
        assertFalse(guard.isReserved(CELL));
    }

    @Test
    void claimsInProgressCountTowardTheOwnerLimit() {
        assertTrue(guard.reserveOwnerSlot(OWNER, () -> 0, 2));
        assertTrue(guard.reserveOwnerSlot(OWNER, () -> 0, 2));
        assertFalse(guard.reserveOwnerSlot(OWNER, () -> 0, 2));
        guard.releaseOwnerSlot(OWNER);
        assertTrue(guard.reserveOwnerSlot(OWNER, () -> 0, 2));
    }

    @Test
    void ownedPlotsAndPendingClaimsAddUp() {
        assertTrue(guard.reserveOwnerSlot(OWNER, () -> 1, 2));
        assertFalse(guard.reserveOwnerSlot(OWNER, () -> 1, 2));
    }
}
