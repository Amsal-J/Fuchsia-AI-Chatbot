package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import fuchsia.grpc.ListPendingRequest;
import fuchsia.grpc.PendingEntry;
import fuchsia.grpc.ApproveRequest;
import fuchsia.grpc.DeleteApprovedRequest;
import fuchsia.grpc.RejectRequest;
import fuchsia.grpc.ReviewServiceGrpc;
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import java.io.IOException;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import fuchsia.grpc.ListApprovedRequest;

/** The review tab's gRPC service against a real PostgreSQL. */
class ReviewServiceImplTest {

    private Server server;
    private ManagedChannel channel;
    private ReviewServiceGrpc.ReviewServiceBlockingStub stub;

    @BeforeEach
    void setUp() throws IOException, SQLException {
        TestDatabase.clear();
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name)
                .addService(new ReviewServiceImpl(TestDatabase.dataSource()))
                .build()
                .start();
        channel = InProcessChannelBuilder.forName(name).build();
        stub = ReviewServiceGrpc.newBlockingStub(channel);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        server.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    // ---------- helpers ----------

    private UUID insertDocument(String filename) throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO documents (filename, content, size_bytes, sha256, content_type) "
                        + "VALUES (?, ?, 5, 'abc', 'message/rfc822') RETURNING id",
                filename, "hello".getBytes()).get(0).get(0);
    }

    private UUID insertEntry(UUID documentId, String question, String answer) throws SQLException {
        return (UUID) TestDatabase.query(
                "INSERT INTO qa_entries (document_id, question, answer, fingerprint) VALUES (?, ?, ?, ?) RETURNING id",
                documentId, question, answer, new QaPair(question, answer).fingerprint()).get(0).get(0);
    }

    private List<PendingEntry> pending() {
        return stub.listPending(ListPendingRequest.getDefaultInstance()).getEntriesList();
    }

    private List<PendingEntry> approved() {
        return stub.listApproved(ListApprovedRequest.getDefaultInstance()).getEntriesList();
    }

    private static List<String> idsOf(List<PendingEntry> entries) {
        return entries.stream().map(PendingEntry::getId).toList();
    }

    private static ApproveRequest approveRequest(Object entryId) {
        return ApproveRequest.newBuilder().setEntryId(entryId.toString()).build();
    }

    private static RejectRequest rejectRequest(Object entryId) {
        return RejectRequest.newBuilder().setEntryId(entryId.toString()).build();
    }

    private static DeleteApprovedRequest deleteRequest(Object entryId) {
        return DeleteApprovedRequest.newBuilder().setEntryId(entryId.toString()).build();
    }

    /** Approves the entry and gives it an embedding, as workflow 3 would. */
    private void approveAndEmbed(UUID entry) throws SQLException {
        stub.approve(approveRequest(entry));
        TestDatabase.update("INSERT INTO qa_embeddings (fingerprint, question, answer, embedding, model) "
                + "SELECT fingerprint, question, answer, ?::vector, 'm' FROM qa_entries WHERE id = ?",
                "[" + String.join(",", Collections.nCopies(Shared.EMBEDDING_DIMENSIONS, "0.5")) + "]", entry);
    }

    private List<Object> embeddedQuestions() throws SQLException {
        return TestDatabase.query("SELECT question FROM qa_embeddings").stream().map(row -> row.get(0)).toList();
    }

    private long count(String table) throws SQLException {
        return (Long) TestDatabase.query("SELECT count(*) FROM " + table).get(0).get(0);
    }

    // ---------- listPending ----------

    @Test
    void listPending_isEmpty_whenThereIsNothingToReview() {
        assertTrue(pending().isEmpty());
    }

    @Test
    void listPending_returnsUnprocessedEntries_withTheirEmailsFilename() throws SQLException {
        UUID doc = insertDocument("refund_20261211T120000000.eml");
        UUID hours = insertEntry(doc, "What are your hours?", "9 to 5");
        UUID shipping = insertEntry(doc, "Do you ship to Canada?", "Yes");

        List<PendingEntry> entries = pending();

        assertEquals(List.of(hours.toString(), shipping.toString()), entries.stream().map(PendingEntry::getId).toList());
        PendingEntry first = entries.get(0);
        assertEquals(doc.toString(), first.getDocumentId());
        assertEquals("refund_20261211T120000000.eml", first.getFilename());
        assertEquals("What are your hours?", first.getQuestion());
        assertEquals("9 to 5", first.getAnswer());
    }

    @Test
    void listPending_leavesOutApprovedEntries() throws SQLException {
        UUID doc = insertDocument("a.eml");
        UUID approved = insertEntry(doc, "What are your hours?", "9 to 5");
        UUID waiting = insertEntry(doc, "Do you ship to Canada?", "Yes");
        TestDatabase.update("UPDATE qa_entries SET process_status = 'processed' WHERE id = ?", approved);

        assertEquals(List.of(waiting.toString()), pending().stream().map(PendingEntry::getId).toList());
    }

    // ---------- listApproved ----------

    @Test
    void listApproved_isEmpty_untilSomethingIsApproved() throws SQLException {
        insertEntry(insertDocument("a.eml"), "What are your hours?", "9 to 5");

        assertTrue(approved().isEmpty());
    }

    @Test
    void approving_movesAnEntryFromPendingToApproved() throws SQLException {
        UUID doc = insertDocument("a.eml");
        UUID hours = insertEntry(doc, "What are your hours?", "9 to 5");
        UUID shipping = insertEntry(doc, "Do you ship to Canada?", "Yes");

        stub.approve(approveRequest(hours));

        assertEquals(List.of(shipping.toString()), idsOf(pending()));
        assertEquals(List.of(hours.toString()), idsOf(approved()));
        PendingEntry entry = approved().get(0);
        assertEquals("a.eml", entry.getFilename());
        assertEquals("What are your hours?", entry.getQuestion());
        assertEquals("9 to 5", entry.getAnswer());
    }

    @Test
    void rejectingAnEmail_alsoRemovesItsApprovedPairs() throws SQLException {
        // Reject deletes the whole document, so its already-approved pairs go with it
        UUID doc = insertDocument("a.eml");
        UUID approvedEarlier = insertEntry(doc, "What are your hours?", "9 to 5");
        UUID stillPending = insertEntry(doc, "Do you ship to Canada?", "Yes");
        stub.approve(approveRequest(approvedEarlier));

        stub.reject(rejectRequest(stillPending));

        assertTrue(approved().isEmpty());
    }

    // ---------- approve ----------

    @Test
    void approve_marksTheEntryProcessed_andItLeavesTheList() throws SQLException {
        UUID entry = insertEntry(insertDocument("a.eml"), "What are your hours?", "9 to 5");

        assertEquals("Approved.", stub.approve(approveRequest(entry)).getMessage());

        assertEquals("processed", TestDatabase.query(
                "SELECT process_status FROM qa_entries WHERE id = ?", entry).get(0).get(0));
        assertTrue(pending().isEmpty());
    }

    @Test
    void approve_twice_isNotFound_theSecondTime() throws SQLException {
        UUID entry = insertEntry(insertDocument("a.eml"), "What are your hours?", "9 to 5");
        stub.approve(approveRequest(entry));

        StatusRuntimeException e = assertThrows(StatusRuntimeException.class, () -> stub.approve(approveRequest(entry)));
        assertEquals(Status.Code.NOT_FOUND, e.getStatus().getCode());
    }

    @Test
    void approve_unknownOrInvalidId_isRejected() {
        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> stub.approve(approveRequest(UUID.randomUUID()))).getStatus().getCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> stub.approve(approveRequest("not-a-uuid"))).getStatus().getCode());
    }

    // ---------- reject ----------

    @Test
    void reject_deletesTheWholeEmail_andEveryPairFromIt() throws SQLException {
        UUID doc = insertDocument("bad-split_20261211T120000000.eml");
        UUID rejected = insertEntry(doc, "What are your hours?", "9 to 5");
        insertEntry(doc, "Do you ship to Canada?", "Yes");

        String message = stub.reject(rejectRequest(rejected)).getMessage();

        assertTrue(message.contains("bad-split_20261211T120000000.eml"), message);
        assertEquals(0, count("documents"));
        assertEquals(0, count("qa_entries"), "the cascade removes the email's other pair too");
    }

    @Test
    void reject_leavesOtherEmailsAlone() throws SQLException {
        UUID rejected = insertEntry(insertDocument("bad.eml"), "What are your hours?", "9 to 5");
        UUID kept = insertEntry(insertDocument("good.eml"), "Do you ship to Canada?", "Yes");

        stub.reject(rejectRequest(rejected));

        assertEquals(List.of(kept.toString()), pending().stream().map(PendingEntry::getId).toList());
    }

    @Test
    void reject_unknownOrInvalidId_isRejected() {
        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> stub.reject(rejectRequest(UUID.randomUUID()))).getStatus().getCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> stub.reject(rejectRequest("not-a-uuid"))).getStatus().getCode());
    }

    @Test
    void reject_alsoDeletesTheEmailsEmbeddings_butNotOtherEmails() throws SQLException {
        UUID bad = insertDocument("bad.eml");
        approveAndEmbed(insertEntry(bad, "What are your hours?", "9 to 5"));
        UUID stillPending = insertEntry(bad, "Do you ship to Canada?", "Yes");
        approveAndEmbed(insertEntry(insertDocument("good.eml"), "How do returns work?", "Within 30 days"));

        stub.reject(rejectRequest(stillPending));

        assertEquals(List.of("How do returns work?"), embeddedQuestions());
    }

    // ---------- deleteApproved ----------

    @Test
    void deleteApproved_removesThePairAndItsEmbedding_andNothingElse() throws SQLException {
        UUID doc = insertDocument("a.eml");
        UUID deleted = insertEntry(doc, "What are your hours?", "9 to 5");
        UUID kept = insertEntry(doc, "Do you ship to Canada?", "Yes");
        approveAndEmbed(deleted);
        approveAndEmbed(kept);

        stub.deleteApproved(deleteRequest(deleted));

        assertEquals(List.of(kept.toString()), idsOf(approved()));
        assertEquals(List.of("Do you ship to Canada?"), embeddedQuestions());
        assertEquals(1, count("documents"), "the email itself stays");
    }

    @Test
    void deleteApproved_worksBeforeThePairIsEmbedded() throws SQLException {
        UUID entry = insertEntry(insertDocument("a.eml"), "What are your hours?", "9 to 5");
        stub.approve(approveRequest(entry));

        stub.deleteApproved(deleteRequest(entry));

        assertTrue(approved().isEmpty());
    }

    @Test
    void deleteApproved_refusesAPendingPair() throws SQLException {
        UUID entry = insertEntry(insertDocument("a.eml"), "What are your hours?", "9 to 5");

        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> stub.deleteApproved(deleteRequest(entry))).getStatus().getCode());
        assertEquals(List.of(entry.toString()), idsOf(pending()));
    }

    @Test
    void deleteApproved_unknownOrInvalidId_isRejected() {
        assertEquals(Status.Code.NOT_FOUND, assertThrows(StatusRuntimeException.class,
                () -> stub.deleteApproved(deleteRequest(UUID.randomUUID()))).getStatus().getCode());
        assertEquals(Status.Code.INVALID_ARGUMENT, assertThrows(StatusRuntimeException.class,
                () -> stub.deleteApproved(deleteRequest("not-a-uuid"))).getStatus().getCode());
    }
}