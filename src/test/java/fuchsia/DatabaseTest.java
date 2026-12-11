package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Checks the tables built by the db/migration files and every rule in them,
 * against a real PostgreSQL.
 */
class DatabaseTest {

    // Postgres error codes for each kind of broken rule
    private static final String NOT_NULL = "23502";
    private static final String FOREIGN_KEY = "23503";
    private static final String UNIQUE = "23505";
    private static final String CHECK = "23514";

    @BeforeEach
    void emptyTables() throws SQLException {
        TestDatabase.clear();
    }

    // ---------- helpers ----------

    private List<String> columnsOf(String table) throws SQLException {
        return TestDatabase.query("SELECT column_name FROM information_schema.columns "
                + "WHERE table_schema = 'public' AND table_name = ? ORDER BY ordinal_position", table)
                .stream().map(row -> (String) row.get(0)).toList();
    }

    /** Adds a valid document and returns the id the database gave it. */
    private UUID insertDocument(String filename) throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                        + "VALUES (?, ?, 5, 'abc', 'text/plain') RETURNING id",
                filename, "hello".getBytes()).get(0).get(0);
    }

    private void insertEntry(UUID documentId) throws SQLException {
        TestDatabase.update("INSERT INTO qa_entries (document_id, question, answer, fingerprint) "
                + "VALUES (?, 'What are your hours?', '9 to 5', ?)", documentId,
                new QaPair("What are your hours?", "9 to 5").fingerprint());
    }

    /** The statement must be refused by the database with this error code. */
    private void assertRejected(String errorCode, String sql, Object... params) {
        SQLException e = assertThrows(SQLException.class, () -> TestDatabase.update(sql, params));
        assertEquals(errorCode, e.getSQLState(), e.getMessage());
    }

    // ---------- the tables themselves ----------

    @Test
    void migration_createsBothTablesWithTheExpectedColumns() throws SQLException {
        assertEquals(List.of("id", "filename", "source_type", "content", "size_bytes", "sha256",
                "content_type", "scan_status", "uploaded_at"), columnsOf("documents"));
        assertEquals(List.of("id", "document_id", "question", "answer",
                "process_status", "created_at", "fingerprint"), columnsOf("qa_entries")); // product_id dropped in V2
    }

    @Test
    void everyColumnIsRequired() throws SQLException {
        List<List<Object>> optional = TestDatabase
                .query("SELECT table_name, column_name FROM information_schema.columns "
                        + "WHERE table_name IN ('documents', 'qa_entries') AND is_nullable = 'YES'");
        assertTrue(optional.isEmpty(), "these columns allow empty values: " + optional);
    }

    @Test
    void migration_isSafeToRunAgain() throws SQLException {
        assertDoesNotThrow(() -> Database.migrate(TestDatabase.dataSource()));

        assertEquals(List.of(List.of("1", true), List.of("2", true), List.of("3", true)), TestDatabase.query(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank"));
    }

    @Test
    void pgvectorExtension_isAvailableForTheThirdTable() throws SQLException {
        assertFalse(TestDatabase.query("SELECT 1 FROM pg_available_extensions WHERE name = 'vector'").isEmpty());
    }

    // ---------- documents ----------

    @Test
    void document_getsAnIdAndDefaults() throws SQLException {
        UUID first = insertDocument("a.txt");
        UUID second = insertDocument("b.txt");

        assertNotEquals(first, second);
        assertTrue(first.toString().compareTo(second.toString()) < 0, "uuidv7 ids should sort by creation time");
        assertEquals(List.of("upload", "unscanned", true), TestDatabase.query(
                "SELECT source_type, scan_status, uploaded_at IS NOT NULL FROM documents WHERE id = ?", first).get(0));
    }

    @Test
    void duplicateFilename_isRejected() throws SQLException {
        insertDocument("a.txt");
        assertRejected(UNIQUE, "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                + "VALUES ('a.txt', ?, 5, 'abc', 'text/plain')", "other".getBytes());
    }

    @Test
    void emptyFile_isRejected() {
        assertRejected(CHECK, "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                + "VALUES ('empty.txt', ?, 0, 'abc', 'text/plain')", new byte[0]);
    }

    @Test
    void missingContent_isRejected() {
        assertRejected(NOT_NULL, "INSERT INTO documents (filename, size_bytes, sha256, content_type) "
                + "VALUES ('a.txt', 5, 'abc', 'text/plain')");
    }

    @Test
    void unknownScanStatusOrSourceType_isRejected() throws SQLException {
        insertDocument("a.txt");
        assertRejected(CHECK, "UPDATE documents SET scan_status = 'scaned'");
        assertRejected(CHECK, "UPDATE documents SET source_type = 'fax'");
    }

    // ---------- qa_entries ----------

    @Test
    void entry_getsAnIdAndStartsUnprocessed() throws SQLException {
        insertEntry(insertDocument("a.txt"));

        assertEquals(List.of("unprocessed", true), TestDatabase.query(
                "SELECT process_status, created_at IS NOT NULL FROM qa_entries").get(0));
    }

    @Test
    void entryForADocumentThatDoesNotExist_isRejected() {
        assertRejected(FOREIGN_KEY, "INSERT INTO qa_entries (document_id, question, answer, fingerprint) "
                + "VALUES (?, 'q', 'a', 'f')", UUID.randomUUID());
    }

    @Test
    void blankQuestionOrAnswer_isRejected() throws SQLException {
        UUID documentId = insertDocument("a.txt");
        String sql = "INSERT INTO qa_entries (document_id, question, answer, fingerprint) VALUES (?, ?, ?, 'f')";

        assertRejected(CHECK, sql, documentId, "", "9 to 5");
        assertRejected(CHECK, sql, documentId, "   ", "9 to 5");
        assertRejected(CHECK, sql, documentId, "What are your hours?", "\n\t ");
    }

    @Test
    void unknownProcessStatus_isRejected() throws SQLException {
        insertEntry(insertDocument("a.txt"));
        assertRejected(CHECK, "UPDATE qa_entries SET process_status = 'maybe'");
    }

    @Test
    void deletingADocument_deletesItsEntries() throws SQLException {
        UUID documentId = insertDocument("a.txt");
        insertEntry(documentId);
        TestDatabase.update("INSERT INTO qa_entries (document_id, question, answer, fingerprint) VALUES (?, ?, ?, ?)",
                documentId, "Do you ship to Canada?", "Yes", new QaPair("Do you ship to Canada?", "Yes").fingerprint());

        TestDatabase.update("DELETE FROM documents WHERE id = ?", documentId);

        assertEquals(0L, TestDatabase.query("SELECT count(*) FROM qa_entries").get(0).get(0));
    }

    @Test
    void missingFingerprint_isRejected() throws SQLException {
        UUID documentId = insertDocument("a.txt");
        assertRejected(NOT_NULL, "INSERT INTO qa_entries (document_id, question, answer) VALUES (?, 'q', 'a')",
                documentId);
    }

    @Test
    void samePairFromADifferentEmail_isRejected() throws SQLException {
        insertEntry(insertDocument("a.txt"));
        UUID otherEmail = insertDocument("b.txt");

        // Different spacing and capitals, same normalized pair -> same fingerprint ->
        // refused
        assertRejected(UNIQUE,
                "INSERT INTO qa_entries (document_id, question, answer, fingerprint) VALUES (?, ?, ?, ?)",
                otherEmail, "  WHAT are your hours? ", "9 to 5",
                new QaPair("  WHAT are your hours? ", "9 to 5").fingerprint());
    }

    @Test
    void deletingADocument_freesItsFingerprints_forAReupload() throws SQLException {
        UUID rejected = insertDocument("a.txt");
        insertEntry(rejected);
        TestDatabase.update("DELETE FROM documents WHERE id = ?", rejected); // reject = delete the whole document

        UUID reupload = insertDocument("a_reupload.txt");
        assertDoesNotThrow(() -> insertEntry(reupload));
    }
}