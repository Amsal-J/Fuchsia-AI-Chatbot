package fuchsia;

import fuchsia.grpc.ListPendingRequest;
import fuchsia.grpc.ListPendingResponse;
import fuchsia.grpc.PendingEntry;
import fuchsia.grpc.ApproveRequest;
import fuchsia.grpc.ApproveResponse;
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

/** The review tab's database work: list unprocessed pairs, approve one, reject a whole email. */
public class ReviewServiceImpl extends ReviewServiceGrpc.ReviewServiceImplBase {

    private static final Logger log = LoggerFactory.getLogger(ReviewServiceImpl.class);

    private static final String LIST_SQL =
            "SELECT e.id, e.document_id, d.filename, e.question, e.answer "
            + "FROM qa_entries e JOIN documents d ON d.id = e.document_id "
            + "WHERE e.process_status = ? "
            + "ORDER BY e.created_at, e.id";

    private static final String APPROVE_SQL =
            "UPDATE qa_entries SET process_status = 'processed' WHERE id = ? AND process_status = 'unprocessed'";

    /** Reject = the whole email goes; ON DELETE CASCADE removes all of its entries with it. */
    private static final String REJECT_SQL =
            "DELETE FROM documents WHERE id = (SELECT document_id FROM qa_entries WHERE id = ?) RETURNING filename";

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
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(REJECT_SQL)) {
            statement.setObject(1, id);
            try (ResultSet results = statement.executeQuery()) {
                if (!results.next()) {
                    notFound(responseObserver, id);
                    return;
                }
                filename = results.getString("filename");
            }
        } catch (SQLException e) {
            fail(responseObserver, "reject " + id, e);
            return;
        }
        log.info("Rejected entry {}: deleted document {} and all its entries", id, filename);
        responseObserver.onNext(RejectResponse.newBuilder()
                .setMessage("Rejected: " + filename + " was removed. Re-upload it once the rules are fixed.").build());
        responseObserver.onCompleted();
    }

    // ---------- helpers ----------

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