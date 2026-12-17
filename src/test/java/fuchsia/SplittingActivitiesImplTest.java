package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import io.temporal.failure.ApplicationFailure;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import java.util.Collection;
import java.util.Collections;

/** Workflow 2's activities against a real PostgreSQL, with a fake parser standing in for Stage 3. */
class SplittingActivitiesImplTest {

    private static final QaPair HOURS = new QaPair("What are your hours?", "9 to 5");
    private static final QaPair SHIPPING = new QaPair("Do you ship to Canada?", "Yes, within 5 business days");

    /** What the fake parser returns next, and the bytes it was last given. */
    private List<QaPair> parserReturns = List.of();
    private RuntimeException parserThrows;
    private byte[] parserReceived;

    private SplittingActivitiesImpl activities;

    @BeforeEach
    void setUp() throws SQLException {
        TestDatabase.clear();
        QaParser fakeParser = content -> {
            parserReceived = content;
            if (parserThrows != null) {
                throw parserThrows;
            }
            return parserReturns;
        };
        activities = new SplittingActivitiesImpl(TestDatabase.dataSource(), fakeParser);
    }

    // -------------- helpers --------------

    private static final OffsetDateTime START = OffsetDateTime.parse("2026-12-10T12:00:00Z");

    /** Adds an unscanned document uploaded `minutesAfterStart` minutes after START; returns its id. */
    private UUID insertDocument(String filename, int minutesAfterStart) throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO documents (filename, content, size_bytes, sha256, content_type, uploaded_at) "
                        + "VALUES (?, ?, 5, 'abc', 'message/rfc822', ?) RETURNING id",
                filename, "hello".getBytes(), START.plusMinutes(minutesAfterStart)).get(0).get(0);
    }

    private UUID insertDocument(String filename) throws SQLException {
        return insertDocument(filename, 0);
    }

    private String scanStatusOf(UUID id) throws SQLException {
        return (String) TestDatabase.query("SELECT scan_status FROM documents WHERE id = ?", id).get(0).get(0);
    }

    private long entryCount() throws SQLException {
        return (Long) TestDatabase.query("SELECT count(*) FROM qa_entries").get(0).get(0);
    }

    private static List<String> idsOf(UUID... ids) {
        List<String> out = new ArrayList<>();
        for (UUID id : ids) {
            out.add(id.toString());
        }
        return out;
    }

    // -------------- claimUnscannedDocuments --------------

    @Test
    void claim_returnsEmptyList_whenNothingIsUnscanned() {
        assertTrue(activities.claimUnscannedDocuments(10).isEmpty());
    }

    @Test
    void claim_returnsTheIds_andFlipsThemToScanned() throws SQLException {
        UUID a = insertDocument("a.eml");
        UUID b = insertDocument("b.eml", 1);

        List<String> claimed = activities.claimUnscannedDocuments(10);

        assertEquals(Set.copyOf(idsOf(a, b)), Set.copyOf(claimed));
        assertEquals("scanned", scanStatusOf(a));
        assertEquals("scanned", scanStatusOf(b));
    }

    @Test
    void claim_takesTheOldestFirst_upToTheLimit() throws SQLException {
        UUID newest = insertDocument("newest.eml", 30);
        UUID oldest = insertDocument("oldest.eml", 0);
        UUID middle = insertDocument("middle.eml", 10);

        List<String> claimed = activities.claimUnscannedDocuments(2);

        assertEquals(Set.copyOf(idsOf(oldest, middle)), Set.copyOf(claimed));
        assertEquals("unscanned", scanStatusOf(newest), "over the limit, so left for the next poll");
    }

    @Test
    void claim_neverHandsOutTheSameDocumentTwice() throws SQLException {
        insertDocument("a.eml");

        assertEquals(1, activities.claimUnscannedDocuments(10).size());
        assertTrue(activities.claimUnscannedDocuments(10).isEmpty(), "already scanned, so not claimed again");
    }

    @Test
    void claim_ignoresDocumentsAlreadyScanned() throws SQLException {
        UUID scanned = insertDocument("old.eml");
        TestDatabase.update("UPDATE documents SET scan_status = 'scanned' WHERE id = ?", scanned);
        UUID fresh = insertDocument("new.eml", 1);

        assertEquals(idsOf(fresh), activities.claimUnscannedDocuments(10));
    }

    @Test
    void twoClaimersAtOnce_neverGetTheSameDocument() throws Exception {
        for (int i = 0; i < 20; i++) {
            insertDocument("doc" + i + ".eml", i);
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<List<String>> first = pool.submit(() -> activities.claimUnscannedDocuments(10));
            Future<List<String>> second = pool.submit(() -> activities.claimUnscannedDocuments(10));

            List<String> all = new ArrayList<>(first.get());
            all.addAll(second.get());

            assertEquals(all.size(), new HashSet<>(all).size(), "a document was claimed twice: " + all);
        } finally {
            pool.shutdownNow();
        }
    }

    // -------------- splitDocument --------------

    @Test
    void split_storesEachPairAsUnprocessed_andReturnsHowMany() throws SQLException {
        UUID doc = insertDocument("a.eml");
        parserReturns = List.of(HOURS, SHIPPING);

        int stored = activities.splitDocument(doc.toString());

        assertEquals(2, stored);
        List<List<Object>> rows = TestDatabase.query(
                "SELECT document_id, question, answer, fingerprint, process_status FROM qa_entries ORDER BY question");
        assertEquals(List.of(doc, SHIPPING.question(), SHIPPING.answer(), SHIPPING.fingerprint(), "unprocessed"), rows.get(0));
        assertEquals(List.of(doc, HOURS.question(), HOURS.answer(), HOURS.fingerprint(), "unprocessed"), rows.get(1));
    }

    @Test
    void split_givesTheParserTheExactStoredBytes() throws SQLException {
        UUID doc = insertDocument("a.eml");

        activities.splitDocument(doc.toString());

        assertArrayEquals("hello".getBytes(), parserReceived);
    }

    @Test
    void split_returnsZero_whenTheParserFindsNoPairs() throws SQLException {
        UUID doc = insertDocument("a.eml");
        parserReturns = List.of();

        assertEquals(0, activities.splitDocument(doc.toString()));
        assertEquals(0, entryCount());
    }

    @Test
    void split_skipsPairsAlreadyStoredFromAnotherEmail() throws SQLException {
        parserReturns = List.of(HOURS);
        activities.splitDocument(insertDocument("first.eml").toString());

        // Same question with different capitals/spacing -> same fingerprint -> skipped
        parserReturns = List.of(new QaPair("  WHAT are your hours? ", "9 to 5"), SHIPPING);
        int stored = activities.splitDocument(insertDocument("second.eml").toString());

        assertEquals(1, stored, "only the shipping pair is new");
        assertEquals(2, entryCount());
    }

    @Test
    void split_sameDocumentTwice_storesNothingNew() throws SQLException {
        // e.g. the commit worked but Temporal never heard back, so it retries
        UUID doc = insertDocument("a.eml");
        parserReturns = List.of(HOURS, SHIPPING);
        activities.splitDocument(doc.toString());

        int secondTime = activities.splitDocument(doc.toString());

        assertEquals(0, secondTime);
        assertEquals(2, entryCount());
    }

    @Test
    void split_samePairTwiceInOneEmail_isStoredOnce() throws SQLException {
        UUID doc = insertDocument("a.eml");
        parserReturns = List.of(HOURS, HOURS);

        assertEquals(1, activities.splitDocument(doc.toString()));
        assertEquals(1, entryCount());
    }

    @Test
    void split_skipsPairsTheChatbotAlreadyKnows() throws SQLException {
        // Approved and embedded from an earlier email, whose document was then rejected/deleted:
        // only the embedding is left, so qa_entries has no row to conflict with
        TestDatabase.update("INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "VALUES (?, ?, ?, ?::vector, 'm')", HOURS.fingerprint(), HOURS.question(), HOURS.answer(),
                "[" + String.join(",", Collections.nCopies(Shared.EMBEDDING_DIMENSIONS, "0.5")) + "]");
        parserReturns = List.of(HOURS, SHIPPING);

        int stored = activities.splitDocument(insertDocument("a.eml").toString());

        assertEquals(1, stored, "reviewers never see an already-embedded pair again");
        assertEquals(List.of(List.of(SHIPPING.question())), TestDatabase.query("SELECT question FROM qa_entries"));
    }

    @Test
    void split_returnsZero_whenTheDocumentWasDeletedAfterBeingClaimed() throws SQLException {
        parserReturns = List.of(HOURS);

        assertEquals(0, activities.splitDocument(UUID.randomUUID().toString()));
        assertNull(parserReceived, "the parser should never be called");
        assertEquals(0, entryCount());
    }

    @Test
    void split_unparseableFile_failsWithoutRetries_andStoresNothing() throws SQLException {
        UUID doc = insertDocument("photo.png");
        parserThrows = new IllegalArgumentException("not an email");

        ApplicationFailure failure = assertThrows(ApplicationFailure.class,
                () -> activities.splitDocument(doc.toString()));

        assertTrue(failure.isNonRetryable());
        assertEquals("UnparseableDocument", failure.getType());
        assertTrue(failure.getOriginalMessage().contains("not an email"));
        assertEquals(0, entryCount());
    }

    @Test
    void split_isAllOrNothing_whenAnInsertFailsPartway() throws SQLException {
        UUID doc = insertDocument("a.eml");
        // Postgres refuses the NUL character in text, so the 2nd insert fails after the 1st succeeded
        parserReturns = List.of(HOURS, new QaPair("Broken\u0000question?", "x"), SHIPPING);

        assertThrows(RuntimeException.class, () -> activities.splitDocument(doc.toString()));

        assertEquals(0, entryCount(), "the 1st insert must be rolled back too");
    }
}