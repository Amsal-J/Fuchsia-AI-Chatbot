package fuchsia;

import fuchsia.grpc.ListPendingRequest;
import fuchsia.grpc.ListPendingResponse;
import fuchsia.grpc.PendingEntry;
import fuchsia.grpc.ApproveRequest;
import fuchsia.grpc.ApproveResponse;
import fuchsia.grpc.DeleteApprovedRequest;
import fuchsia.grpc.DeleteApprovedResponse;
import fuchsia.grpc.RejectRequest;
import fuchsia.grpc.RejectResponse;
import fuchsia.grpc.ReviewServiceGrpc;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import fuchsia.grpc.ListApprovedRequest;
import fuchsia.grpc.ListApprovedResponse;
import java.util.ArrayList;
import java.util.List;

/** The review and approved tabs' database work: list pairs, approve one, reject a whole email, delete an approved pair. */
public class ReviewServiceImpl extends ReviewServiceGrpc.ReviewServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(ReviewServiceImpl.class);

    private static final String LIST_SQL =
            "SELECT e.id, e.document_id, d.filename, e.question, e.answer "
            + "FROM qa_entries e JOIN documents d ON d.id = e.document_id "
            + "WHERE e.process_status = ? "
            + "ORDER BY e.created_at, e.id";

    private static final String APPROVE_SQL =
            "UPDATE qa_entries SET process_status = 'processed' WHERE id = ? AND process_status = 'unprocessed'";

    /** Reject = the whole email goes; ON DELETE CASCADE removes its entries. Embeddings aren't linked, so they're deleted separately. */
    private static final String REJECT_SQL =
            "DELETE FROM documents WHERE id = (SELECT document_id FROM qa_entries WHERE id = ?) RETURNING filename";

    /** Every fingerprint from the entry's email. FOR UPDATE makes workflow 3 wait, so it can't store one mid-reject. */
    private static final String LOCK_EMAIL_SQL =
            "SELECT fingerprint FROM qa_entries "
            + "WHERE document_id = (SELECT document_id FROM qa_entries WHERE id = ?) FOR UPDATE";

    /** Only approved pairs: pending ones are rejected in the File Review tab instead. */
    private static final String DELETE_APPROVED_SQL =
            "DELETE FROM qa_entries WHERE id = ? AND process_status = 'processed' RETURNING fingerprint";

    private static final String DELETE_EMBEDDINGS_SQL = "DELETE FROM qa_embeddings WHERE fingerprint = ANY(?)";

    private final DataSource dataSource;

    public ReviewServiceImpl(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public void listPending(ListPendingRequest request, StreamObserver<ListPendingResponse> responseObserver) {
        try {
            List<PendingEntry> entries = entriesWithStatus("unprocessed");
            responseObserver.onNext(ListPendingResponse.newBuilder().addAllEntries(entries).build());
            responseObserver.onCompleted();
        } catch (SQLException e) {
            fail(responseObserver, "list pending entries", e);
        }
    }

    @Override
    public void listApproved(ListApprovedRequest request, StreamObserver<ListApprovedResponse> responseObserver) {
        try {
            List<PendingEntry> entries = entriesWithStatus("processed");
            responseObserver.onNext(ListApprovedResponse.newBuilder().addAllEntries(entries).build());
            responseObserver.onCompleted();
        } catch (SQLException e) {
            fail(responseObserver, "list approved entries", e);
        }
    }

    /** Shared by both lists: "unprocessed" = waiting for review, "processed" = approved. */
    private List<PendingEntry> entriesWithStatus(String status) throws SQLException {
        List<PendingEntry> entries = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(LIST_SQL)) {
            statement.setString(1, status);
            try (ResultSet results = statement.executeQuery()) {
                while (results.next()) {
                    entries.add(PendingEntry.newBuilder()
                            .setId(results.getString("id"))
                            .setDocumentId(results.getString("document_id"))
                            .setFilename(results.getString("filename"))
                            .setQuestion(results.getString("question"))
                            .setAnswer(results.getString("answer"))
                            .build());
                }
            }
        }
        return entries;
    }

    @Override
    public void approve(ApproveRequest request, StreamObserver<ApproveResponse> responseObserver) {
        UUID id = parseId(request.getEntryId(), responseObserver);
        if (id == null) {
            return;
        }
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(APPROVE_SQL)) {
            statement.setObject(1, id);
            if (statement.executeUpdate() == 0) {
                notFound(responseObserver, id);
                return;
            }
        } catch (SQLException e) {
            fail(responseObserver, "approve " + id, e);
            return;
        }
        log.info("Approved entry {}", id);
        responseObserver.onNext(ApproveResponse.newBuilder().setMessage("Approved.").build());
        responseObserver.onCompleted();
    }

    @Override
    public void reject(RejectRequest request, StreamObserver<RejectResponse> responseObserver) {
        UUID id = parseId(request.getEntryId(), responseObserver);
        if (id == null) {
            return;
        }
        String filename;
        int embeddings;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false); // all or nothing; closing without a commit undoes everything
            List<String> fingerprints = new ArrayList<>();
            try (PreparedStatement lock = connection.prepareStatement(LOCK_EMAIL_SQL)) {
                lock.setObject(1, id);
                try (ResultSet results = lock.executeQuery()) {
                    while (results.next()) {
                        fingerprints.add(results.getString("fingerprint"));
                    }
                }
            }
            try (PreparedStatement statement = connection.prepareStatement(REJECT_SQL)) {
                statement.setObject(1, id);
                try (ResultSet results = statement.executeQuery()) {
                    if (!results.next()) {
                        notFound(responseObserver, id);
                        return;
                    }
                    filename = results.getString("filename");
                }
            }
            embeddings = deleteEmbeddings(connection, fingerprints);
            connection.commit();
        } catch (SQLException e) {
            fail(responseObserver, "reject " + id, e);
            return;
        }
        log.info("Rejected entry {}: deleted document {}, all its entries and {} embedding(s)", id, filename, embeddings);
        responseObserver.onNext(RejectResponse.newBuilder()
                .setMessage("Rejected: " + filename + " was removed. Re-upload it once the rules are fixed.").build());
        responseObserver.onCompleted();
    }

    @Override
    public void deleteApproved(DeleteApprovedRequest request, StreamObserver<DeleteApprovedResponse> responseObserver) {
        UUID id = parseId(request.getEntryId(), responseObserver);
        if (id == null) {
            return;
        }
        int embeddings;
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false); // both rows go, or neither
            String fingerprint;
            // The entry goes first: workflow 3 checks that it still exists before storing a vector
            try (PreparedStatement statement = connection.prepareStatement(DELETE_APPROVED_SQL)) {
                statement.setObject(1, id);
                try (ResultSet results = statement.executeQuery()) {
                    if (!results.next()) {
                        responseObserver.onError(Status.NOT_FOUND
                                .withDescription("That pair was already deleted or isn't approved.").asRuntimeException());
                        return;
                    }
                    fingerprint = results.getString("fingerprint");
                }
            }
            embeddings = deleteEmbeddings(connection, List.of(fingerprint));
            connection.commit();
        } catch (SQLException e) {
            fail(responseObserver, "delete approved " + id, e);
            return;
        }
        log.info("Deleted approved entry {} and {} embedding(s)", id, embeddings);
        responseObserver.onNext(DeleteApprovedResponse.newBuilder()
                .setMessage("Deleted. The chatbot no longer uses this pair.").build());
        responseObserver.onCompleted();
    }

    // ---------- helpers ----------

    /** Removes the vectors with these fingerprints. Returns how many there were (0 if not embedded yet). */
    private static int deleteEmbeddings(Connection connection, List<String> fingerprints) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(DELETE_EMBEDDINGS_SQL)) {
            statement.setArray(1, connection.createArrayOf("text", fingerprints.toArray()));
            return statement.executeUpdate();
        }
    }

    private static UUID parseId(String raw, StreamObserver<?> responseObserver) {
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            responseObserver.onError(Status.INVALID_ARGUMENT
                    .withDescription("Not a valid entry id: " + raw).asRuntimeException());
            return null;
        }
    }

    private static void notFound(StreamObserver<?> responseObserver, UUID id) {
        responseObserver.onError(Status.NOT_FOUND
                .withDescription("That entry was already reviewed or no longer exists.").asRuntimeException());
    }

    private static void fail(StreamObserver<?> responseObserver, String action, SQLException e) {
        log.error("Could not {}", action, e);
        responseObserver.onError(Status.INTERNAL
                .withDescription("Database error").asRuntimeException());   // no SQL details to the page
    }
}