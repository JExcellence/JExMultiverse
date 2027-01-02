package de.jexcellence.multiverse.database;

import org.h2.store.fs.FileUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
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
        settings.setProperty("h2.url", "jdbc:h2:file:" + killed + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        settings.setProperty("h2.username", "sa");
        settings.setProperty("h2.password", "");

        LeftoverTransactions.clear(settings);

        assertEquals("SAFE", mode(killed));
    }

    /** What is on the disk while a transaction is open is what a kill at that moment leaves. */
    private Path fileOfAServerKilledWhileWriting() throws Exception {
        String running = "memFS:" + folder.getFileName();
        Path killed = folder.resolve("killed");
        try (Connection writer = open(running); Connection other = open(running)) {
            writer.createStatement().execute("create table world (name varchar(64), mode enum ('OPEN', 'SAFE'))");
            writer.createStatement().execute("insert into world values ('hub', 'SAFE')");
            writer.setAutoCommit(false);
            writer.createStatement().execute("insert into world values ('unfinished', 'OPEN')");
            other.createStatement().execute("checkpoint sync");
            try (InputStream disk = FileUtils.newInputStream(running + ".mv.db")) {
                Files.write(folder.resolve("killed.mv.db"), disk.readAllBytes());
            }
        }
        return killed;
    }

    private static String mode(Path file) throws SQLException {
        try (Connection connection = open("file:" + file);
             var rows = connection.createStatement().executeQuery("select mode from world")) {
            rows.next();
            return rows.getString(1);
        }
    }

    private static Connection open(String file) throws SQLException {
        return DriverManager.getConnection("jdbc:h2:" + file + ";MODE=MySQL", "sa", "");
    }
}
