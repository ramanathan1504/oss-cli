package com.osscli.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CompactSparseStoreTest {

    @Test
    @DisplayName("a store left mostly empty by a migration is rewritten, and keeps its rows")
    void aSparseStoreIsRewritten(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("sparse.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE TABLE t (id INTEGER PRIMARY KEY, body BLOB);");
            for (int i = 0; i < 500; i++) {
                stmt.executeUpdate("INSERT INTO t (body) VALUES (randomblob(100000));");
            }
            stmt.executeUpdate("DELETE FROM t WHERE id % 5 != 0;");
            long before = Files.size(file);

            assertTrue(DatabaseManager.compactIfSparse(conn));

            assertTrue(Files.size(file) < before / 3, "was " + before + ", now " + Files.size(file));
            try (ResultSet rs = stmt.executeQuery("SELECT count(*), sum(length(body)) FROM t;")) {
                assertTrue(rs.next());
                assertEquals(100, rs.getInt(1));
                assertEquals(10_000_000L, rs.getLong(2));
            }
            assertFalse(DatabaseManager.compactIfSparse(conn), "nothing is left to reclaim");
        }
    }

    @Test
    @DisplayName("a small store is left alone however empty it is")
    void aSmallStoreIsLeftAlone(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("small.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE TABLE t (id INTEGER PRIMARY KEY, body BLOB);");
            for (int i = 0; i < 50; i++) {
                stmt.executeUpdate("INSERT INTO t (body) VALUES (randomblob(100000));");
            }
            stmt.executeUpdate("DELETE FROM t;");
            long before = Files.size(file);

            assertFalse(DatabaseManager.compactIfSparse(conn));

            assertEquals(before, Files.size(file));
        }
    }

    @Test
    @DisplayName("a store another connection is writing to is skipped, not failed")
    void aBusyStoreIsSkipped(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("busy.db");
        try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + file);
                Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE TABLE t (id INTEGER PRIMARY KEY, body BLOB);");
            for (int i = 0; i < 500; i++) {
                stmt.executeUpdate("INSERT INTO t (body) VALUES (randomblob(100000));");
            }
            stmt.executeUpdate("DELETE FROM t WHERE id % 5 != 0;");
            try (Connection other = DriverManager.getConnection("jdbc:sqlite:" + file);
                    Statement holding = other.createStatement()) {
                holding.execute("BEGIN IMMEDIATE;");

                assertFalse(DatabaseManager.compactIfSparse(conn));

                holding.execute("ROLLBACK;");
            }
            assertTrue(DatabaseManager.compactIfSparse(conn));
        }
    }
}
