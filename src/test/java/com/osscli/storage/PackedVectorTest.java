/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements.  See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.osscli.storage;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.osscli.AppPaths;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * That a passage vector survives being packed, and that a store from before packing is still read.
 *
 * <p>Vectors were JSON text: 542 MB of it on one store, parsed in full by every search.
 */
class PackedVectorTest {

    @BeforeAll
    static void aStoreThatIsNotTheRealOne() throws Exception {
        String base = AppPaths.BASE_DIR.toString();
        assertTrue(
                base.contains("target") || base.contains("test"),
                "refusing to write test rows into " + base + " — set OSS_CLI_HOME");
        DatabaseManager.initializeSchema();
    }

    @Test
    @DisplayName("a vector comes back as it went in, to single precision")
    void roundTrip() {
        double[] vector = {0.25, -0.5, 0.0, 1.0, 0.123456789};
        double[] back = PackedVector.unpack(PackedVector.pack(vector));
        assertEquals(vector.length * 4, PackedVector.pack(vector).length);
        assertArrayEquals(vector, back, 1e-7);
        assertNull(PackedVector.pack(null));
        assertNull(PackedVector.unpack(null));
        assertEquals(0, PackedVector.unpack(new byte[0]).length);
    }

    @Test
    @DisplayName("a stored vector that is not whole floats is refused rather than misread")
    void aTruncatedRowIsNotAVector() {
        assertThrows(IllegalArgumentException.class, () -> PackedVector.unpack(new byte[] {1, 2, 3}));
    }

    @Test
    @DisplayName("a saved passage is stored packed and read back")
    void savedPassagesArePacked() throws Exception {
        String path = "/notes/packed-vector-test.md";
        SqliteStorage.savePersonalChatChunks(
                path, List.of("one passage"), List.of(new double[] {0.6, 0.8}), com.osscli.Defaults.EMBEDDING_MODEL);

        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT typeof(vector), length(vector) FROM personal_chat_chunk WHERE file_path = ?;")) {
            ps.setString(1, path);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("blob", rs.getString(1));
                assertEquals(8, rs.getInt(2));
            }
        }
        assertArrayEquals(new double[] {0.6, 0.8}, vectorOf(path), 1e-7);
        assertTrue(SqliteStorage.countVectorsByModel("personal_chat_chunk").values().stream()
                .anyMatch(n -> n > 0));
    }

    @Test
    @DisplayName("a row written as text before vectors were packed is still read")
    void textRowsAreStillRead() throws Exception {
        String path = "/notes/text-vector-test.md";
        try (Connection conn = DatabaseManager.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "INSERT OR REPLACE INTO personal_chat_chunk (file_path, chunk_index, content, vector, embedding_model, embedding_dim) VALUES (?, 0, 'old passage', '[0.6,0.8]', ?, 2);")) {
            ps.setString(1, path);
            ps.setString(2, com.osscli.Defaults.EMBEDDING_MODEL);
            ps.executeUpdate();
        }
        assertArrayEquals(new double[] {0.6, 0.8}, vectorOf(path), 1e-7);
    }

    @Test
    @DisplayName("the migration packs text rows in place and leaves what it cannot read")
    void theMigrationPacksWhatIsThere() throws Exception {
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM personal_chat_chunk WHERE file_path LIKE '/notes/migrate-%';");
            for (int i = 0; i < 5; i++) {
                stmt.executeUpdate(
                        "INSERT INTO personal_chat_chunk (file_path, chunk_index, content, vector, embedding_model, embedding_dim) "
                                + "VALUES ('/notes/migrate-" + i + ".md', 0, 'p', '[0.6,0.8]', 'm', 2);");
            }
            stmt.executeUpdate(
                    "INSERT INTO personal_chat_chunk (file_path, chunk_index, content, vector, embedding_model, embedding_dim) "
                            + "VALUES ('/notes/migrate-broken.md', 0, 'p', 'not a vector', 'm', 2);");

            DatabaseManager.packPassageVectors(conn);
            DatabaseManager.packPassageVectors(conn);

            try (ResultSet rs = stmt.executeQuery("SELECT typeof(vector), count(*) FROM personal_chat_chunk "
                    + "WHERE file_path LIKE '/notes/migrate-%' GROUP BY 1 ORDER BY 1;")) {
                assertTrue(rs.next());
                assertEquals("blob", rs.getString(1));
                assertEquals(5, rs.getInt(2));
                assertTrue(rs.next());
                assertEquals("text", rs.getString(1));
                assertEquals(1, rs.getInt(2), "a row that was never a vector is left alone");
            }
            stmt.executeUpdate("DELETE FROM personal_chat_chunk WHERE file_path LIKE '/notes/migrate-%';");
        }
    }

    private static double[] vectorOf(String path) throws Exception {
        return SqliteStorage.loadPersonalChatChunkVectors().stream()
                .filter(c -> c.filePath().equals(path))
                .findFirst()
                .orElseThrow()
                .vector();
    }

    @Test
    @DisplayName("sessions are read again from stored text, and only rows that disagree are written")
    void sessionsAreReadAgain() throws Exception {
        String sql = "INSERT OR REPLACE INTO personal_chat_memory (file_path, file_name, last_modified, content,"
                + " vector, embedding_model, embedding_dim, sessions, tool) VALUES (?, ?, 0, ?, '[]', 'm', 0, ?, ?);";
        try (Connection conn = DatabaseManager.getConnection();
                Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM personal_chat_memory WHERE file_path LIKE '/notes/reread-%';");
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                String[][] rows = {
                    {"none", "---\nclaude_session_id: aaaa-1111\n---\n", null, null},
                    {
                        "remark",
                        "---\nclaude_session_id: bbbb-2222 (review 1, follow-up 2)\n---\n",
                        "bbbb-2222 (review 1",
                        ""
                    },
                    {"right", "---\nsession: cccc-3333\ntool: codex\n---\n", "cccc-3333", "codex"},
                    {"plain", "---\ntitle: mine\n---\n", null, null}
                };
                for (String[] row : rows) {
                    ps.setString(1, "/notes/reread-" + row[0] + ".md");
                    ps.setString(2, "reread-" + row[0] + ".md");
                    ps.setString(3, row[1]);
                    ps.setString(4, row[2]);
                    ps.setString(5, row[3]);
                    ps.executeUpdate();
                }
            }

            DatabaseManager.rereadSessions(conn);
            int second = DatabaseManager.rereadSessions(conn);

            assertEquals(0, second, "a second pass finds nothing left to change");
            try (ResultSet rs = stmt.executeQuery("SELECT file_name, sessions, tool FROM personal_chat_memory "
                    + "WHERE file_path LIKE '/notes/reread-%' ORDER BY file_name;")) {
                assertTrue(rs.next());
                assertEquals("aaaa-1111|claude-code", rs.getString(2) + "|" + rs.getString(3));
                assertTrue(rs.next());
                assertEquals(null, rs.getString(2), "a note that names no session is left as it was");
                assertTrue(rs.next());
                assertEquals("bbbb-2222|claude-code", rs.getString(2) + "|" + rs.getString(3));
                assertTrue(rs.next());
                assertEquals("cccc-3333|codex", rs.getString(2) + "|" + rs.getString(3));
            }
            stmt.executeUpdate("DELETE FROM personal_chat_memory WHERE file_path LIKE '/notes/reread-%';");
        }
    }
}
