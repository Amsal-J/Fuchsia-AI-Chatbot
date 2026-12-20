package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.sql.SQLException;
import java.util.Collections;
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

    /** A pgvector value like "[0.5,0.5,...]" with this many numbers. */
    private static String vectorOf(int dimensions) {
        return "[" + String.join(",", Collections.nCopies(dimensions, "0.5")) + "]";
    }

    /** Adds an embedding row. The vector goes in as text and Postgres converts it with ::vector. */
    private void insertEmbedding(String fingerprint, String vector) throws SQLException {
        TestDatabase.update("INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "VALUES (?, 'What are your hours?', '9 to 5', ?::vector, ?)",
                fingerprint, vector, "test-model");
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
                        + "WHERE table_name IN ('documents', 'qa_entries', 'qa_embeddings', 'embedding_usage', 'answer_usage') AND is_nullable = 'YES'");
        assertTrue(optional.isEmpty(), "these columns allow empty values: " + optional);
    }

    @Test
    void migration_isSafeToRunAgain() throws SQLException {
        assertDoesNotThrow(() -> Database.migrate(TestDatabase.dataSource()));

        assertEquals(List.of(List.of("1", true), List.of("2", true), List.of("3", true), List.of("4", true), List.of("5", true), List.of("6", true)), TestDatabase.query(
                "SELECT version, success FROM flyway_schema_history WHERE version IS NOT NULL ORDER BY installed_rank"));
    }

    @Test
    void pgvectorExtension_isEnabledByTheMigration() throws SQLException {
        assertFalse(TestDatabase.query("SELECT 1 FROM pg_extension WHERE extname = 'vector'").isEmpty());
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

    // ---------- qa_embeddings ----------

    @Test
    void migration_createsTheEmbeddingsTable() throws SQLException {
        assertEquals(List.of("id", "fingerprint", "question", "answer", "embedding", "model", "created_at"),
                columnsOf("qa_embeddings"));
    }

    @Test
    void embeddingColumn_matchesTheDimensionsInShared() throws SQLException {
        // If someone changes EMBEDDING_DIMENSIONS without a new migration (or the reverse), this fails
        assertEquals("vector(" + Shared.EMBEDDING_DIMENSIONS + ")", TestDatabase.query(
                "SELECT format_type(atttypid, atttypmod) FROM pg_attribute "
                        + "WHERE attrelid = 'qa_embeddings'::regclass AND attname = 'embedding'").get(0).get(0));
    }

    @Test
    void embedding_isStoredWithItsDefaults() throws SQLException {
        insertEmbedding("f1", vectorOf(Shared.EMBEDDING_DIMENSIONS));

        assertEquals(List.of(Shared.EMBEDDING_DIMENSIONS, "test-model", true), TestDatabase.query(
                "SELECT vector_dims(embedding), model, created_at IS NOT NULL FROM qa_embeddings").get(0));
    }

    @Test
    void wrongSizeVector_isRejected() {
        // A vector from a different model (or a bug) must never sit next to the 1536 ones
        for (int size : new int[] { 3, Shared.EMBEDDING_DIMENSIONS + 1 }) {
            SQLException e = assertThrows(SQLException.class, () -> insertEmbedding("f-" + size, vectorOf(size)));
            assertTrue(e.getMessage().contains("dimensions"), e.getMessage());
        }
    }

    @Test
    void duplicateEmbeddingFingerprint_isRejected() throws SQLException {
        insertEmbedding("same", vectorOf(Shared.EMBEDDING_DIMENSIONS));
        SQLException e = assertThrows(SQLException.class,
                () -> insertEmbedding("same", vectorOf(Shared.EMBEDDING_DIMENSIONS)));
        assertEquals(UNIQUE, e.getSQLState(), e.getMessage());
    }

    @Test
    void blankEmbeddingQuestionOrAnswer_isRejected() {
        String sql = "INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "VALUES ('f', ?, ?, ?::vector, 'm')";
        String vector = vectorOf(Shared.EMBEDDING_DIMENSIONS);

        assertRejected(CHECK, sql, "   ", "9 to 5", vector);
        assertRejected(CHECK, sql, "What are your hours?", "\n\t ", vector);
    }

    @Test
    void missingEmbeddingOrModel_isRejected() {
        assertRejected(NOT_NULL, "INSERT INTO qa_embeddings (fingerprint, question, answer, model) "
                + "VALUES ('f', 'q', 'a', 'm')");
        assertRejected(NOT_NULL, "INSERT INTO qa_embeddings (fingerprint, question, answer, embedding) "
                + "VALUES ('f', 'q', 'a', ?::vector)", vectorOf(Shared.EMBEDDING_DIMENSIONS));
    }

    @Test
    void deletingADocument_keepsWhatWasAlreadyEmbedded() throws SQLException {
        // The standalone design: rejecting an email never removes what the chatbot has learned
        UUID documentId = insertDocument("a.txt");
        insertEntry(documentId);
        insertEmbedding(new QaPair("What are your hours?", "9 to 5").fingerprint(),
                vectorOf(Shared.EMBEDDING_DIMENSIONS));

        TestDatabase.update("DELETE FROM documents WHERE id = ?", documentId);

        assertEquals(0L, TestDatabase.query("SELECT count(*) FROM qa_entries").get(0).get(0));
        assertEquals(1L, TestDatabase.query("SELECT count(*) FROM qa_embeddings").get(0).get(0));
    }

    // ---------- embedding_usage ----------

    @Test
    void migration_createsTheUsageTable() throws SQLException {
        assertEquals(List.of("id", "tokens", "entries", "model", "created_at"), columnsOf("embedding_usage"));
    }

    @Test
    void negativeTokens_areRejected() {
        assertRejected(CHECK, "INSERT INTO embedding_usage (tokens, entries, model) VALUES (-1, 1, 'm')");
    }

    @Test
    void usageForZeroEntries_isRejected() {
        assertRejected(CHECK, "INSERT INTO embedding_usage (tokens, entries, model) VALUES (10, 0, 'm')");
    }

    // ---------- answer_usage ----------

    @Test
    void migration_createsTheAnswerUsageTable_withoutTheQuestion() throws SQLException {
        // No question or reply column: what customers ask is never stored
        assertEquals(List.of("id", "tokens", "model", "created_at"), columnsOf("answer_usage"));
    }

    @Test
    void negativeAnswerTokens_areRejected_butZeroIsFine() throws SQLException {
        assertRejected(CHECK, "INSERT INTO answer_usage (tokens, model) VALUES (-1, 'm')");
        assertEquals(1, TestDatabase.update("INSERT INTO answer_usage (tokens, model) VALUES (0, 'm')"));
    }

    @Test
    void answerUsage_needsTokensAndAModel() {
        assertRejected(NOT_NULL, "INSERT INTO answer_usage (model) VALUES ('m')");
        assertRejected(NOT_NULL, "INSERT INTO answer_usage (tokens) VALUES (10)");
    }
}