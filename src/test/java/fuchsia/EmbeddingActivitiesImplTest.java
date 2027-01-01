package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.failure.ApplicationFailure;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Workflow 3's activities against a real PostgreSQL, with a fake client standing in for the AI provider. */
class EmbeddingActivitiesImplTest {

    private static final QaPair HOURS = new QaPair("What are your hours?", "9 to 5");
    private static final QaPair SHIPPING = new QaPair("Do you ship to Canada?", "Yes, within 5 business days");
    private static final QaPair RETURNS = new QaPair("How do returns work?", "Within 30 days, $5 restocking fee");
    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-10T12:00:00Z");

    /** Every batch of texts the fake client was sent, one list per call. */
    private final List<List<String>> clientCalls = new ArrayList<>();
    /** What the fake client answers. By default: a correct vector for every text. */
    private Function<List<String>, List<float[]>> clientAnswers;
    private RuntimeException clientThrows;
    private long clientTokens = 25;

    private EmbeddingActivitiesImpl activities;
    private UUID documentId;

    @BeforeEach
    void setUp() throws SQLException {
        TestDatabase.clear();
        clientAnswers = texts -> texts.stream().map(EmbeddingActivitiesImplTest::vectorFor).toList();
        EmbeddingClient fakeClient = new EmbeddingClient() {
            @Override
            public EmbeddingResult embed(List<String> texts) {
                clientCalls.add(List.copyOf(texts));
                if (clientThrows != null) {
                    throw clientThrows;
                }
                return new EmbeddingResult(clientAnswers.apply(texts), clientTokens);
            }

            @Override
            public String model() {
                return "fake-model";
            }
        };
        activities = new EmbeddingActivitiesImpl(TestDatabase.dataSource(), fakeClient);
        documentId = insertDocument("a.eml");
    }

    // -------------- helpers --------------

    private static float[] filled(int size, float value) {
        float[] vector = new float[size];
        Arrays.fill(vector, value);
        return vector;
    }

    /** A full-size vector whose numbers say which pair it belongs to, so a mix-up would show. */
    private static float[] vectorFor(String text) {
        float marker = text.contains("hours") ? 0.5f : text.contains("ship") ? 0.25f : 0.125f;
        return filled(Shared.EMBEDDING_DIMENSIONS, marker);
    }

    private UUID insertDocument(String filename) throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                        + "VALUES (?, ?, 5, 'abc', 'message/rfc822') RETURNING id",
                filename, "hello".getBytes()).get(0).get(0);
    }

    /** Adds an entry created `minutesAfterStart` minutes after START, with the given fingerprint and status. */
    private UUID insertEntry(QaPair pair, String fingerprint, String status, int minutesAfterStart)
            throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO qa_entries (document_id, question, answer, fingerprint, process_status, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, ?) RETURNING id",
                documentId, pair.question(), pair.answer(), fingerprint, status,
                START.plusMinutes(minutesAfterStart)).get(0).get(0);
    }

    private UUID approved(QaPair pair, int minutesAfterStart) throws SQLException {
        return insertEntry(pair, pair.fingerprint(), "processed", minutesAfterStart);
    }

    private UUID approved(QaPair pair) throws SQLException {
        return approved(pair, 0);
    }

    /** An embedding row that's already there, as if embedded on an earlier poll. */
    private void insertEmbedding(String fingerprint) throws SQLException {
        TestDatabase.update("INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "VALUES (?, 'q', 'a', ?::vector, 'm')", fingerprint,
                "[" + String.join(",", Collections.nCopies(Shared.EMBEDDING_DIMENSIONS, "0.5")) + "]");
    }

    private long embeddingCount() throws SQLException {
        return (Long) TestDatabase.query("SELECT count(*) FROM qa_embeddings").get(0).get(0);
    }

    private static List<String> idsOf(UUID... ids) {
        List<String> out = new ArrayList<>();
        for (UUID id : ids) {
            out.add(id.toString());
        }
        return out;
    }

    // -------------- findUnembeddedEntries --------------

    @Test
    void find_returnsEmpty_whenNothingIsApproved() throws SQLException {
        insertEntry(HOURS, HOURS.fingerprint(), "unprocessed", 0);

        assertTrue(activities.findUnembeddedEntries(10).isEmpty());
    }

    @Test
    void find_returnsOnlyApprovedEntries() throws SQLException {
        UUID approved = approved(HOURS);
        insertEntry(SHIPPING, SHIPPING.fingerprint(), "unprocessed", 1);

        assertEquals(idsOf(approved), activities.findUnembeddedEntries(10));
    }

    @Test
    void find_skipsEntriesAlreadyEmbedded() throws SQLException {
        approved(HOURS);
        UUID notYet = approved(SHIPPING, 1);
        insertEmbedding(HOURS.fingerprint());

        assertEquals(idsOf(notYet), activities.findUnembeddedEntries(10));
    }

    @Test
    void find_takesTheOldestFirst_upToTheLimit() throws SQLException {
        approved(HOURS, 30);
        UUID oldest = approved(SHIPPING, 0);
        UUID middle = approved(RETURNS, 10);

        assertEquals(idsOf(oldest, middle), activities.findUnembeddedEntries(2));
    }

    @Test
    void find_isReadOnly_soTheSameEntriesComeBackUntilEmbedded() throws SQLException {
        UUID id = approved(HOURS);

        assertEquals(idsOf(id), activities.findUnembeddedEntries(10));
        assertEquals(idsOf(id), activities.findUnembeddedEntries(10), "nothing is flipped by finding");
        assertEquals("processed", TestDatabase.query(
                "SELECT process_status FROM qa_entries WHERE id = ?", id).get(0).get(0));
    }

    // -------------- embedEntries --------------

    @Test
    void embed_storesEachPairWithItsOwnVectorAndTheModel() throws SQLException {
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1));

        assertEquals(2, activities.embedEntries(ids));

        List<List<Object>> rows = TestDatabase.query("SELECT question, answer, fingerprint, model, "
                + "(embedding::real[])[1], vector_dims(embedding) FROM qa_embeddings ORDER BY question");
        assertEquals(List.of(SHIPPING.question(), SHIPPING.answer(), SHIPPING.fingerprint(), "fake-model",
                0.25f, Shared.EMBEDDING_DIMENSIONS), rows.get(0));
        assertEquals(List.of(HOURS.question(), HOURS.answer(), HOURS.fingerprint(), "fake-model",
                0.5f, Shared.EMBEDDING_DIMENSIONS), rows.get(1));
    }

    @Test
    void embed_callsTheClientOnce_withQuestionAndAnswerTogether() throws SQLException {
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1), approved(RETURNS, 2));

        activities.embedEntries(ids);

        assertEquals(1, clientCalls.size(), "the whole batch goes in one request");
        assertEquals(Set.of(HOURS.embeddingText(), SHIPPING.embeddingText(), RETURNS.embeddingText()),
                Set.copyOf(clientCalls.get(0)));
    }

    @Test
    void embed_returnsZero_withoutCallingTheClient_whenTheEntriesAreGone() {
        assertEquals(0, activities.embedEntries(idsOf(UUID.randomUUID(), UUID.randomUUID())));
        assertTrue(clientCalls.isEmpty(), "an empty request still costs money");
    }

    @Test
    void embed_skipsEntriesDeletedSinceTheyWereFound() throws SQLException {
        UUID kept = approved(HOURS);
        UUID otherDocument = insertDocument("b.eml");
        UUID deleted = (UUID) TestDatabase.query(
                "INSERT INTO qa_entries (document_id, question, answer, fingerprint, process_status) "
                        + "VALUES (?, ?, ?, ?, 'processed') RETURNING id",
                otherDocument, SHIPPING.question(), SHIPPING.answer(), SHIPPING.fingerprint()).get(0).get(0);
        TestDatabase.update("DELETE FROM documents WHERE id = ?", otherDocument); // rejected meanwhile

        assertEquals(1, activities.embedEntries(idsOf(kept, deleted)));
        assertEquals(List.of(HOURS.embeddingText()), clientCalls.get(0));
    }

    @Test
    void embed_doesNotStoreAPairDeletedWhileTheProviderWasWorking() throws SQLException {
        UUID kept = approved(HOURS);
        UUID deleted = approved(SHIPPING, 1);
        clientAnswers = texts -> {
            try {
                TestDatabase.update("DELETE FROM qa_entries WHERE id = ?", deleted); // the Delete button, mid-call
            } catch (SQLException e) {
                throw new IllegalStateException(e);
            }
            return texts.stream().map(EmbeddingActivitiesImplTest::vectorFor).toList();
        };

        assertEquals(1, activities.embedEntries(idsOf(kept, deleted)));

        assertEquals(List.of(List.of(HOURS.question())), TestDatabase.query("SELECT question FROM qa_embeddings"));
    }

    @Test
    void embed_usesTheStoredFingerprint_soTheEntryIsNeverFoundAgain() throws SQLException {
        // A fingerprint saved under older normalizing rules: not what HOURS.fingerprint() computes today
        UUID id = insertEntry(HOURS, "fingerprint-from-older-rules", "processed", 0);

        activities.embedEntries(idsOf(id));

        assertEquals("fingerprint-from-older-rules",
                TestDatabase.query("SELECT fingerprint FROM qa_embeddings").get(0).get(0));
        assertTrue(activities.findUnembeddedEntries(10).isEmpty(), "otherwise it would be paid for every poll");
    }

    @Test
    void embed_sameEntriesTwice_storesNothingNew() throws SQLException {
        // e.g. the commit worked but Temporal never heard back, so it retries
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1));
        activities.embedEntries(ids);

        assertEquals(0, activities.embedEntries(ids));
        assertEquals(2, embeddingCount());
    }

    @Test
    void embed_wrongNumberOfVectors_failsWithoutRetries_andStoresNothing() throws SQLException {
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1));
        clientAnswers = texts -> List.of(vectorFor(texts.get(0)));   // one short

        ApplicationFailure failure = assertThrows(ApplicationFailure.class, () -> activities.embedEntries(ids));

        assertTrue(failure.isNonRetryable());
        assertEquals("BadEmbeddingResponse", failure.getType());
        assertEquals(0, embeddingCount());
    }

    @Test
    void embed_wrongSizeVector_failsWithoutRetries_andStoresNothing() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        clientAnswers = texts -> List.of(filled(3, 0.5f));

        ApplicationFailure failure = assertThrows(ApplicationFailure.class, () -> activities.embedEntries(ids));

        assertTrue(failure.isNonRetryable());
        assertEquals("BadEmbeddingSizes", failure.getType());
        assertEquals(0, embeddingCount());
    }

    @Test
    void embed_clientError_isPassedOnUnchanged_soTemporalCanRetry() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        clientThrows = new RuntimeException("rate limited");

        assertSame(clientThrows, assertThrows(RuntimeException.class, () -> activities.embedEntries(ids)));
        assertEquals(0, embeddingCount());
    }

        @Test
    void embed_clientErrorRetryingCantFix_failsWithoutRetries() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        clientThrows = new AiProviderException("provider returned 401", false, "ProviderAuthFailed");

        ApplicationFailure failure = assertThrows(ApplicationFailure.class, () -> activities.embedEntries(ids));

        assertTrue(failure.isNonRetryable(), "a wrong key fails once per poll, not 5 times");
        assertEquals("ProviderAuthFailed", failure.getType());
        assertEquals(0, embeddingCount());
    }

    @Test
    void embed_retryableClientError_isPassedOnForTemporalToRetry() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        clientThrows = new AiProviderException("provider returned 429", true, "ProviderRateLimited");

        assertSame(clientThrows, assertThrows(AiProviderException.class, () -> activities.embedEntries(ids)));
        assertEquals(0, embeddingCount());
    }

    @Test
    void embed_isAllOrNothing_whenAnInsertFails() throws SQLException {
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1), approved(RETURNS, 2));
        // pgvector refuses NaN, so the shipping insert fails after or before the others
        clientAnswers = texts -> texts.stream()
                .map(t -> t.contains("ship") ? filled(Shared.EMBEDDING_DIMENSIONS, Float.NaN) : vectorFor(t))
                .toList();

        assertThrows(RuntimeException.class, () -> activities.embedEntries(ids));

        assertEquals(0, embeddingCount(), "any rows inserted before the failure must be rolled back");
    }

    // -------------- usage log + daily cap --------------

    private long usageRows() throws SQLException {
        return (Long) TestDatabase.query("SELECT count(*) FROM embedding_usage").get(0).get(0);
    }

    private void insertUsage(long tokens, String age) throws SQLException {
        TestDatabase.update("INSERT INTO embedding_usage (tokens, entries, model, created_at) "
                + "VALUES (?, 10, 'm', now() - ?::interval)", tokens, age);
    }

    @Test
    void embed_recordsWhatEachCallCost() throws SQLException {
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1));
        clientTokens = 42;

        activities.embedEntries(ids);

        assertEquals(List.of(42L, 2, "fake-model"),
                TestDatabase.query("SELECT tokens, entries, model FROM embedding_usage").get(0));
    }

    @Test
    void embed_recordsUsage_evenWhenStoringFails() throws SQLException {
        // The provider already answered (and counted the tokens), so the usage counts even though nothing was stored
        List<String> ids = idsOf(approved(HOURS), approved(SHIPPING, 1));
        clientAnswers = texts -> texts.stream()
                .map(t -> t.contains("ship") ? filled(Shared.EMBEDDING_DIMENSIONS, Float.NaN) : vectorFor(t))
                .toList();

        assertThrows(RuntimeException.class, () -> activities.embedEntries(ids));

        assertEquals(0, embeddingCount());
        assertEquals(1, usageRows());
    }

    @Test
    void embed_recordsNoUsage_whenTheCallFails() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        clientThrows = new RuntimeException("provider down");

        assertThrows(RuntimeException.class, () -> activities.embedEntries(ids));

        assertEquals(0, usageRows(), "a failed call costs nothing, so nothing is recorded");
    }

    @Test
    void embed_stopsAtTheDailyCap_withoutCallingTheProvider() throws SQLException {
        List<String> ids = idsOf(approved(HOURS));
        insertUsage(Shared.EMBEDDING_TOKENS_PER_DAY, "1 hour");

        ApplicationFailure failure = assertThrows(ApplicationFailure.class, () -> activities.embedEntries(ids));

        assertTrue(failure.isNonRetryable());
        assertEquals("DailyTokenCapReached", failure.getType());
        assertTrue(clientCalls.isEmpty(), "over the cap, nothing is spent");
        assertEquals(0, embeddingCount());
    }

    @Test
    void embed_justUnderTheCap_stillRuns() throws SQLException {
        insertUsage(Shared.EMBEDDING_TOKENS_PER_DAY - 1, "1 hour");

        assertEquals(1, activities.embedEntries(idsOf(approved(HOURS))));
    }

    @Test
    void embed_usageOlderThan24Hours_noLongerCounts() throws SQLException {
        insertUsage(Shared.EMBEDDING_TOKENS_PER_DAY, "25 hours");

        assertEquals(1, activities.embedEntries(idsOf(approved(HOURS))));
    }
}