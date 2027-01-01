package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import fuchsia.grpc.FileIngestionServiceGrpc;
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
import io.grpc.ManagedChannel;
import io.grpc.Server;
import io.grpc.Status;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import fuchsia.grpc.ListApprovedRequest;
import fuchsia.grpc.ListApprovedResponse;

/** The review endpoints of the web server, against a fake gRPC ReviewService (no database needed). */
class WebServerReviewTest {

    /** Stands in for ReviewServiceImpl: canned entries, records calls, and can be told to fail. */
    static class FakeReview extends ReviewServiceGrpc.ReviewServiceImplBase {
        final List<String> calls = new CopyOnWriteArrayList<>();
        volatile Status failWith;

        @Override
        public void listPending(ListPendingRequest request, StreamObserver<ListPendingResponse> out) {
            out.onNext(ListPendingResponse.newBuilder()
                    .addEntries(PendingEntry.newBuilder().setId("entry-1").setDocumentId("doc-1")
                            .setFilename("a.eml").setQuestion("What are your hours?").setAnswer("9 to 5"))
                    .build());
            out.onCompleted();
        }

        @Override
        public void listApproved(ListApprovedRequest request, StreamObserver<ListApprovedResponse> out) {
            out.onNext(ListApprovedResponse.newBuilder()
                    .addEntries(PendingEntry.newBuilder().setId("entry-9").setDocumentId("doc-2")
                            .setFilename("b.eml").setQuestion("Do you ship to Canada?").setAnswer("Yes"))
                    .build());
            out.onCompleted();
        }

        @Override
        public void approve(ApproveRequest request, StreamObserver<ApproveResponse> out) {
            calls.add("approve:" + request.getEntryId());
            if (failWith != null) {
                out.onError(failWith.asRuntimeException());
                return;
            }
            out.onNext(ApproveResponse.newBuilder().setMessage("Approved.").build());
            out.onCompleted();
        }

        @Override
        public void reject(RejectRequest request, StreamObserver<RejectResponse> out) {
            calls.add("reject:" + request.getEntryId());
            if (failWith != null) {
                out.onError(failWith.asRuntimeException());
                return;
            }
            out.onNext(RejectResponse.newBuilder().setMessage("Rejected: a.eml was removed.").build());
            out.onCompleted();
        }

        @Override
        public void deleteApproved(DeleteApprovedRequest request, StreamObserver<DeleteApprovedResponse> out) {
            calls.add("delete:" + request.getEntryId());
            if (failWith != null) {
                out.onError(failWith.asRuntimeException());
                return;
            }
            out.onNext(DeleteApprovedResponse.newBuilder().setMessage("Deleted.").build());
            out.onCompleted();
        }
    }

    private final FakeReview fake = new FakeReview();
    private final HttpClient http = HttpClient.newHttpClient();
    private Server grpcServer;
    private ManagedChannel channel;
    private HttpServer webServer;
    private String baseUrl;

    @BeforeEach
    void setUp() throws IOException {
        String name = InProcessServerBuilder.generateName();
        grpcServer = InProcessServerBuilder.forName(name).addService(fake).build().start();
        channel = InProcessChannelBuilder.forName(name).build();
        webServer = WebServer.start("localhost", 0,
                FileIngestionServiceGrpc.newBlockingStub(channel), ReviewServiceGrpc.newBlockingStub(channel));
        baseUrl = "http://localhost:" + webServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        webServer.stop(0);
        channel.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        grpcServer.shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(baseUrl + path))
                .POST(HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofString());
    }

    // ---------- tests ----------

    @Test
    void list_returnsThePendingEntriesAsJson() throws Exception {
        HttpResponse<String> response = get("/api/review");

        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElse("").startsWith("application/json"));
        List<?> entries = new ObjectMapper().readValue(response.body(), List.class);
        assertEquals(List.of(Map.of("id", "entry-1", "documentId", "doc-1", "filename", "a.eml",
                "question", "What are your hours?", "answer", "9 to 5")), entries);
    }

    @Test
    void approveAndReject_areForwardedWithTheEntryId() throws Exception {
        HttpResponse<String> approved = post("/api/review/entry-1/approve");
        HttpResponse<String> rejected = post("/api/review/entry-2/reject");

        assertEquals(200, approved.statusCode());
        assertEquals("Approved.", approved.body());
        assertEquals(200, rejected.statusCode());
        assertEquals("Rejected: a.eml was removed.", rejected.body());
        assertEquals(List.of("approve:entry-1", "reject:entry-2"), fake.calls);
    }

    @Test
    void grpcErrors_becomeMatchingHttpStatuses() throws Exception {
        fake.failWith = Status.NOT_FOUND.withDescription("That entry was already reviewed or no longer exists.");
        HttpResponse<String> notFound = post("/api/review/entry-1/approve");
        assertEquals(404, notFound.statusCode());
        assertEquals("That entry was already reviewed or no longer exists.", notFound.body());

        fake.failWith = Status.INVALID_ARGUMENT.withDescription("Not a valid entry id: x");
        assertEquals(400, post("/api/review/x/approve").statusCode());

        fake.failWith = Status.INTERNAL.withDescription("secret SQL details");
        HttpResponse<String> internal = post("/api/review/entry-1/reject");
        assertEquals(500, internal.statusCode());
        assertFalse(internal.body().contains("SQL"), "server details stay out of the page");
    }

    @Test
    void wrongMethodsAndUnknownActions_areRefused() throws Exception {
        assertEquals(405, post("/api/review").statusCode());
        assertEquals(405, get("/api/review/entry-1/approve").statusCode());
        assertEquals(404, post("/api/review/entry-1/delete").statusCode());
        assertEquals(404, post("/api/review/entry-1").statusCode());
        assertTrue(fake.calls.isEmpty(), "nothing should reach gRPC");
    }

    @Test
    void withoutAReviewService_theEndpointsAnswer503() throws Exception {
        HttpServer bare = WebServer.start("localhost", 0, FileIngestionServiceGrpc.newBlockingStub(channel));
        try {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                    URI.create("http://localhost:" + bare.getAddress().getPort() + "/api/review")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(503, response.statusCode());
        } finally {
            bare.stop(0);
        }
    }

    @Test
    void approved_returnsTheApprovedEntriesAsJson() throws Exception {
        HttpResponse<String> response = get("/api/approved");

        assertEquals(200, response.statusCode());
        List<?> entries = new ObjectMapper().readValue(response.body(), List.class);
        assertEquals(List.of(Map.of("id", "entry-9", "documentId", "doc-2", "filename", "b.eml",
                "question", "Do you ship to Canada?", "answer", "Yes")), entries);
    }

    @Test
    void approved_wrongMethodsAndUnknownActions_areRefused() throws Exception {
        assertEquals(405, post("/api/approved").statusCode());
        assertEquals(405, get("/api/approved/entry-9/delete").statusCode());
        assertEquals(404, post("/api/approved/entry-9/approve").statusCode());
        assertEquals(404, post("/api/approved/entry-9").statusCode());
        assertTrue(fake.calls.isEmpty(), "nothing should reach gRPC");
    }

    @Test
    void deleteApproved_isForwardedWithTheEntryId() throws Exception {
        HttpResponse<String> response = post("/api/approved/entry-9/delete");

        assertEquals(200, response.statusCode());
        assertEquals("Deleted.", response.body());
        assertEquals(List.of("delete:entry-9"), fake.calls);
    }

    @Test
    void deleteApproved_grpcErrors_becomeMatchingHttpStatuses() throws Exception {
        fake.failWith = Status.NOT_FOUND.withDescription("That pair was already deleted or isn't approved.");
        assertEquals(404, post("/api/approved/entry-9/delete").statusCode());

        fake.failWith = Status.INTERNAL.withDescription("secret SQL details");
        HttpResponse<String> internal = post("/api/approved/entry-9/delete");
        assertEquals(500, internal.statusCode());
        assertFalse(internal.body().contains("SQL"), "server details stay out of the page");
    }

    @Test
    void pageHasAllFourTabs() throws Exception {
        String page = get("/").body();

        // Each tab needs its button and its section
        for (String tab : List.of("upload", "review", "approved", "chat")) {
            assertTrue(page.contains("id=\"tab-" + tab + "\""), tab + " button");
            assertTrue(page.contains("id=\"" + tab + "-section\""), tab + " section");
        }

        // The Chatbot tab is empty without these two files
        assertTrue(page.contains("href=\"chat.css\""));
        assertTrue(page.contains("src=\"chat.js\""));
    }
}