package de.jexcellence.multiverse.database;

import org.h2.Driver;
import org.h2.api.ErrorCode;
import org.jetbrains.annotations.NotNull;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Locale;
import java.util.Properties;

/**
 * Clears what a killed server left in the H2 file before the database is used.
 *
 * <p>A kill can leave an unfinished transaction in the file. H2 takes it back while it opens the file, but until the file
 * is closed again every enum column of the tables in that transaction answers with its number instead of its name, and no
 * world can be read. H2 2.4.240 to 2.6.260 do that.
 */
public final class LeftoverTransactions {

    private static final String H2 = "jdbc:h2:";

    private LeftoverTransactions() {
    }

    /**
     * Opens the H2 file once and closes it again, so that the next opening finds no unfinished transaction. Does nothing
     * for other databases, for H2 in memory and for an H2 server. The driver is used directly because
     * {@link java.sql.DriverManager} does not see one that only this plugin loads.
     *
     * @param settings the settings the database is opened with afterwards
     * @throws SQLException when the file cannot be opened
     */
    public static void clear(@NotNull Properties settings) throws SQLException {
        String url = settings.getProperty("h2.url", "").trim();
        if (!"H2".equalsIgnoreCase(settings.getProperty("database.type")) || !isFile(url)) {
            return;
        }
        try (Connection connection = new Driver().connect(url, login(settings))) {
            shutDown(connection);
        }
    }

    /** Leaves out what is not set, because the address may hold the login and H2 refuses to get it twice. */
    private static Properties login(Properties settings) {
        Properties login = new Properties();
        String user = settings.getProperty("h2.username");
        String password = settings.getProperty("h2.password");
        if (user != null) {
            login.setProperty("user", user);
        }
        if (password != null) {
            login.setProperty("password", password);
        }
        return login;
    }

    /**
     * Closes the file also when a {@code DB_CLOSE_DELAY} would keep it open after the last connection. Only an H2 admin
     * may do that; for everybody else closing the connection has to do.
     */
    private static void shutDown(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        } catch (SQLException refused) {
            if (refused.getErrorCode() != ErrorCode.ADMIN_RIGHTS_REQUIRED) {
                throw refused;
            }
        }
    }

    private static boolean isFile(String url) {
        String address = url.toLowerCase(Locale.ROOT);
        return address.startsWith(H2)
                && !address.startsWith("mem:", H2.length())
                && !address.startsWith("tcp:", H2.length())
                && !address.startsWith("ssl:", H2.length());
    }
}
