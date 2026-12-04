package com.librarymanagement.database.repositories;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The SQLite-specific parts of backing up and restoring: writing a consistent snapshot of the live database and
 * checking that a file really is a usable library database. Files are moved around by the service.
 */
public class BackupRepository {

    /** Tables every library database has. A file without them is not one of ours. */
    public static final List<String> REQUIRED_TABLES = List.of("roles", "users", "students", "books", "book_copies",
            "transactions", "transaction_items", "audit_logs", "system_settings", "schema_migrations");

    /**
     * What a check of a database file found.
     * {@code problem} is a message a librarian can read; it is empty when {@code ok}.
     */
    public record Inspection(boolean ok, String problem, int schemaVersion) {
        static Inspection bad(String problem) {
            return new Inspection(false, problem, 0);
        }
    }

    /**
     * Writes a consistent copy of the live database to {@code target} (which must not exist yet). It runs while the
     * application keeps working, and the copy contains everything that was committed when it started.
     * The connection must be in auto-commit mode: VACUUM cannot run inside a transaction.
     */
    public void snapshot(Connection c, Path target) throws SQLException {
        String path = target.toAbsolutePath().toString().replace("'", "''");
        try (Statement st = c.createStatement()) {
            st.execute("VACUUM INTO '" + path + "'");
        }
    }

    /**
     * Moves everything still in the write-ahead log into the main database file, so the file alone holds all data.
     * Fails (and changes nothing) when another connection prevents it.
     */
    public void checkpoint(Connection c) throws SQLException {
        try (Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
            if (rs.next() && rs.getInt(1) != 0) {
                throw new SQLException("The database is busy and could not be checkpointed.");
            }
        }
    }

    /**
     * Checks that the file is an intact library database this version of the application can open.
     * The file is opened normally, so pass a private copy (or a file you just created), never the live database.
     *
     * @param newestKnownVersion the newest migration this application contains
     */
    public Inspection inspect(Path file, int newestKnownVersion) {
        if (!Files.isRegularFile(file)) return Inspection.bad("The file could not be found.");
        try {
            if (Files.size(file) == 0) return Inspection.bad("The file is empty.");
        } catch (java.io.IOException e) {
            return Inspection.bad("The file could not be read.");
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath())) {
            String integrity = singleString(c, "PRAGMA integrity_check");
            if (!"ok".equalsIgnoreCase(integrity)) {
                return Inspection.bad("The file is damaged (it failed the database integrity check).");
            }
            Set<String> tables = new HashSet<>();
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'table'")) {
                while (rs.next()) tables.add(rs.getString(1).toLowerCase(java.util.Locale.ROOT));
            }
            for (String required : REQUIRED_TABLES) {
                if (!tables.contains(required)) {
                    return Inspection.bad("This file is not a Library Management System backup (it is missing data it should have).");
                }
            }
            int version;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_migrations")) {
                version = rs.next() ? rs.getInt(1) : 0;
            }
            if (version > newestKnownVersion) {
                return Inspection.bad("This backup was made by a newer version of the application. Update the application first.");
            }
            int admins;
            try (Statement st = c.createStatement();
                 ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM users u JOIN roles r ON r.id = u.role_id "
                         + "WHERE r.name = 'ADMINISTRATOR' AND u.is_active = 1")) {
                admins = rs.next() ? rs.getInt(1) : 0;
            }
            if (admins == 0) {
                return Inspection.bad("This backup has no active administrator account, so nobody could sign in after restoring it.");
            }
            return new Inspection(true, "", version);
        } catch (SQLException e) {
            return Inspection.bad("This file is not a valid database.");
        }
    }

    private static String singleString(Connection c, String sql) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getString(1) : "";
        }
    }
}
