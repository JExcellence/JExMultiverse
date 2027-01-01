package de.jexcellence.multiverse.database.repository;

import jakarta.persistence.EntityManager;
import org.hibernate.Session;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

/**
 * Has H2 write what is committed to the disk at once. It does so up to a second later otherwise, and a server that is
 * killed in that second gets rows back whose world files are already deleted.
 */
final class DiskFlush {

    private DiskFlush() {
    }

    /**
     * Call after the transaction whose changes have to be on the disk. Other databases have them there already. When H2
     * refuses, as it does for a user without admin rights, its own writing is waited for.
     *
     * @param transactions runs work in a transaction of its own
     * @throws RuntimeException when the database no longer answers, so that nobody can say what it has kept
     */
    static void afterCommit(@NotNull Consumer<Consumer<EntityManager>> transactions) {
        try {
            transactions.accept(DiskFlush::flush);
        } catch (RuntimeException refused) {
            LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(2));
            transactions.accept(em -> em.createNativeQuery("select 1", Integer.class).getSingleResult());
        }
    }

    private static void flush(@NotNull EntityManager em) {
        em.unwrap(Session.class).doWork(connection -> {
            if ("H2".equals(connection.getMetaData().getDatabaseProductName())) {
                try (var statement = connection.createStatement()) {
                    statement.execute("CHECKPOINT SYNC");
                }
            }
        });
    }
}
