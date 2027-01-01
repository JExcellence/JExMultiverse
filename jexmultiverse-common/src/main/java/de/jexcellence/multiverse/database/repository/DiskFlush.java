package de.jexcellence.multiverse.database.repository;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.jetbrains.annotations.NotNull;

/**
 * Has H2 write what is committed to the disk at once. It does so up to a second later otherwise, and a server that is
 * killed in that second gets rows back whose world files are already deleted.
 */
final class DiskFlush {

    private DiskFlush() {
    }

    /** Call after the transaction whose changes have to be on the disk. Other databases have them there already. */
    static void flush(@NotNull EntityManager em) {
        em.unwrap(Session.class).doWork(connection -> {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                try (var statement = connection.createStatement()) {
                    statement.execute("CHECKPOINT SYNC");
                }
            }
        });
    }
}
