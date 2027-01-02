package de.jexcellence.multiverse.database;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LeftoverTransactionsTest {

    @TempDir
    Path folder;

    @Test
    void enumColumnsKeepTheirNamesAfterAKillInTheMiddleOfATransaction() throws Exception {
        Path killed = fileOfAServerKilledWhileWriting();
        Properties settings = new Properties();
        settings.setProperty("database.type", "H2");
        settings.setProperty("h2.url", url(killed));
        settings.setProperty("h2.username", "sa");
        settings.setProperty("h2.password", "");

        LeftoverTransactions.clear(settings);

        assertEquals("SAFE", mode(killed));
    }

    /** What is on the disk while a transaction is open is what a kill at that moment leaves. */
    private Path fileOfAServerKilledWhileWriting() throws Exception {
        Path running = folder.resolve("running");
        Path killed = folder.resolve("killed");
        try (Connection writer = open(running); Connection other = open(running)) {
            writer.createStatement().execute("create table world (name varchar(64), mode enum ('OPEN', 'SAFE'))");
            writer.createStatement().execute("insert into world values ('hub', 'SAFE')");
            writer.setAutoCommit(false);
            writer.createStatement().execute("insert into world values ('unfinished', 'OPEN')");
            other.createStatement().execute("checkpoint sync");
            Files.copy(folder.resolve("running.mv.db"), folder.resolve("killed.mv.db"));
        }
        return killed;
    }

    private static String mode(Path file) throws SQLException {
        try (Connection connection = open(file);
             var rows = connection.createStatement().executeQuery("select mode from world")) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static Connection open(Path file) throws SQLException {
        return DriverManager.getConnection(url(file), "sa", "");
    }

    private static String url(Path file) {
        return "jdbc:h2:file:" + file + ";MODE=MySQL";
    }
}
