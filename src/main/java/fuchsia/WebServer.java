package fuchsia;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import fuchsia.grpc.FileIngestionServiceGrpc;
import fuchsia.grpc.ListPendingRequest;
import fuchsia.grpc.PendingEntry;
import fuchsia.grpc.ApproveRequest;
import fuchsia.grpc.DeleteApprovedRequest;
import fuchsia.grpc.RejectRequest;
import fuchsia.grpc.ReviewServiceGrpc;
import fuchsia.grpc.UploadFileRequest;
import fuchsia.grpc.UploadFileResponse;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import fuchsia.grpc.ListApprovedRequest;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import io.temporal.client.WorkflowClient;
import io.temporal.client.WorkflowOptions;
import io.temporal.serviceclient.WorkflowServiceStubs;
import java.time.Duration;
import java.util.UUID;
import java.util.function.Function;

/**
 * The client-facing web server. It does two jobs:
 *
 * 1. Serves the upload page (src/main/resources/static/) at http://localhost:8080
 * 2. Receives each file the page sends to POST /api/upload and forwards it to the gRPC server
 *    with the same UploadFile call that FileIngestionClient uses.
 *
 *   browser --HTTP POST /api/upload--> WebServer --gRPC UploadFile--> FileIngestionServer --> folder1
 *
 * 3. Backs the File Review tab: GET /api/review lists pending pairs, and
 *    POST /api/review/{entryId}/approve or /reject act on one, all forwarded to the gRPC ReviewService.
 *
 * Browsers can't speak gRPC directly, so this class is the translator between the two.
 * It never writes to folder1 or touches the database itself; the gRPC server does both.
 * 
 * 4. Backs the chat widget: POST /api/ask runs workflow 4 for one question and returns the reply.
 */
public class WebServer {

    private static final Logger log = LoggerFactory.getLogger(WebServer.class);

    /** Same 50 MB limit as the test client and the page. */
    static final long MAX_FILE_BYTES = FileIngestionClient.MAX_FILE_BYTES;

    private static final String TOO_LARGE = "file is too large (max " + MAX_FILE_BYTES / (1024 * 1024) + " MB).";

    /** How long to wait for the gRPC server to answer one upload. */
    static final long GRPC_DEADLINE_SECONDS = 10;

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final Map<String, String> CONTENT_TYPES = Map.of(
            "html", "text/html; charset=utf-8",
            "css", "text/css; charset=utf-8",
            "js", "text/javascript; charset=utf-8");

        public static void main(String[] args) throws IOException, InterruptedException {
        ManagedChannel channel = ManagedChannelBuilder
                .forAddress(Shared.GRPC_HOST, Shared.GRPC_PORT)
                .usePlaintext()
                .build();
        WorkflowServiceStubs temporal = Shared.connect();
        WorkflowClient workflows = WorkflowClient.newInstance(temporal);

        HttpServer server = start(Shared.WEB_BIND, Shared.WEB_PORT,
                FileIngestionServiceGrpc.newBlockingStub(channel),
                ReviewServiceGrpc.newBlockingStub(channel),
                request -> ask(workflows, request));

        CountDownLatch stopped = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down web server");
            server.stop(1);
            channel.shutdown();
            temporal.shutdown();
            stopped.countDown();
        }));

        stopped.await();
    }

    /** Runs workflow 4 for one question and waits for the reply, like AnswerStarter. */
    static AnswerReply ask(WorkflowClient workflows, AnswerRequest request) {
        AnswerWorkflow workflow = workflows.newWorkflowStub(AnswerWorkflow.class, WorkflowOptions.newBuilder()
                .setWorkflowId(Shared.ANSWER_WORKFLOW_ID_PREFIX + UUID.randomUUID())
                .setTaskQueue(Shared.ANSWER_TASK_QUEUE)
                .setWorkflowExecutionTimeout(Duration.ofMinutes(1))
                .build());
        return workflow.answer(request);
    }

    /**
     * Starts the web server. Pass port 0 to let the operating system pick any free port.
     * The stub decides which gRPC server uploads go to (tests pass an in-process one).
     */
    static HttpServer start(String bindAddress, int port,
                            FileIngestionServiceGrpc.FileIngestionServiceBlockingStub stub) throws IOException {
        return start(bindAddress, port, stub, null);
    }

    /** Same, plus the review endpoints. A null reviewStub makes them answer 503. */
    static HttpServer start(String bindAddress, int port,
                            FileIngestionServiceGrpc.FileIngestionServiceBlockingStub stub,
                            ReviewServiceGrpc.ReviewServiceBlockingStub reviewStub) throws IOException {
        return start(bindAddress, port, stub, reviewStub, null);
    }

    /** Same, plus the chat endpoint. A null asker makes /api/ask answer 503. */
    static HttpServer start(String bindAddress, int port,
                            FileIngestionServiceGrpc.FileIngestionServiceBlockingStub stub,
                            ReviewServiceGrpc.ReviewServiceBlockingStub reviewStub,
                            Function<AnswerRequest, AnswerReply> asker) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(bindAddress, port), 0);
        server.createContext("/api/upload", exchange -> handleUpload(exchange, stub));
        server.createContext("/api/review", exchange -> handleReview(exchange, reviewStub));
        server.createContext("/api/approved", exchange -> handleApproved(exchange, reviewStub));
        server.createContext("/api/ask", exchange -> handleAsk(exchange, asker));
        server.createContext("/", WebServer::handleStatic);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor()); // one thread per request
        server.start();

        log.info("Web UI at http://localhost:{} (forwarding uploads to gRPC {}:{})",
                server.getAddress().getPort(), Shared.GRPC_HOST, Shared.GRPC_PORT);
        return server;
    }

    // ---------- POST /api/upload ----------

    /**
     * Request:  raw file bytes as the body, file name in the X-File-Name header (URI-encoded).
     * Response: 200 on success, otherwise an error status with a short reason as plain text,
     *           which the page shows in red.
     */
    static void handleUpload(HttpExchange exchange,
                             FileIngestionServiceGrpc.FileIngestionServiceBlockingStub stub) throws IOException {
        try {
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Only POST is allowed.");
                return;
            }

            String rawName = exchange.getRequestHeaders().getFirst("X-File-Name");
            if (rawName == null) {
                sendText(exchange, 400, "Missing file name.");
                return;
            }
            String filename;
            try {
                filename = URLDecoder.decode(rawName, StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                sendText(exchange, 400, "Invalid file name.");
                return;
            }

            // Read at most one byte past the limit, so a huge upload can't fill memory.
            byte[] content = exchange.getRequestBody().readNBytes((int) MAX_FILE_BYTES + 1);
            if (content.length > MAX_FILE_BYTES) {
                sendText(exchange, 413, TOO_LARGE);
                return;
            }

            // Filename rules, empty files and duplicates are all checked by the gRPC server,
            // so they live in one place (FileIngestionServiceImpl).
            UploadFileRequest request = UploadFileRequest.newBuilder()
                    .setFilename(filename)
                    .setContent(ByteString.copyFrom(content))
                    .build();

            try {
                UploadFileResponse response = stub
                        .withDeadlineAfter(FileIngestionClient.UPLOAD_DEADLINE_SECONDS, TimeUnit.SECONDS)
                        .uploadFile(request);
                log.info("Forwarded {} ({} bytes) to gRPC: {}", filename, content.length, response.getMessage());
                sendText(exchange, 200, response.getMessage());
            } catch (StatusRuntimeException e) {
                log.warn("gRPC rejected {}: {}", filename, e.getStatus());
                sendGrpcError(exchange, e);
            }
        } catch (RuntimeException e) {
            // Anything unexpected still gets an answer, so the page shows red instead of hanging.
            log.error("Upload failed unexpectedly", e);
            sendText(exchange, 500, "the server could not save the file.");
        } finally {
            exchange.close();
        }
    }

    /** Turns a gRPC error into the matching HTTP status and a reason the user can read. */
    private static void sendGrpcError(HttpExchange exchange, StatusRuntimeException e) throws IOException {
        String description = e.getStatus().getDescription();
        switch (e.getStatus().getCode()) {
            case INVALID_ARGUMENT -> sendText(exchange, 400, description);   // e.g. "File is empty"
            case ALREADY_EXISTS -> sendText(exchange, 409, description);     // "A file named 'x' already exists"
            case RESOURCE_EXHAUSTED -> sendText(exchange, 413, TOO_LARGE);
            case UNAVAILABLE -> sendText(exchange, 503, "the upload service is not running right now.");
            case DEADLINE_EXCEEDED -> sendText(exchange, 504, "the upload timed out.");
            // INTERNAL and anything else: keep server details (paths, exceptions) out of the page.
            default -> sendText(exchange, 500, "the server could not save the file.");
        }
    }

    // ---------- /api/review (File Review tab) ----------

    /**
     * GET  /api/review                    -> 200 JSON [{id, documentId, filename, question, answer}, ...]
     * POST /api/review/{entryId}/approve  -> 200 text message
     * POST /api/review/{entryId}/reject   -> 200 text message (deletes the whole email)
     * Errors come back as plain text with a matching status, like uploads.
     */
    static void handleReview(HttpExchange exchange, ReviewServiceGrpc.ReviewServiceBlockingStub stub) throws IOException {
        try {
            if (stub == null) {
                sendText(exchange, 503, "the review service is not running right now.");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            ReviewServiceGrpc.ReviewServiceBlockingStub timed =
                    stub.withDeadlineAfter(GRPC_DEADLINE_SECONDS, TimeUnit.SECONDS);

            try {
                if (path.equals("/api/review") || path.equals("/api/review/")) {
                    if (!"GET".equals(method)) {
                        sendText(exchange, 405, "Only GET is allowed.");
                        return;
                    }
                    sendEntries(exchange, timed.listPending(ListPendingRequest.getDefaultInstance()).getEntriesList());
                    return;
                }

                // /api/review/{entryId}/{action}
                String[] parts = path.split("/");   // ["", "api", "review", id, action]
                if (parts.length != 5 || !(parts[4].equals("approve") || parts[4].equals("reject"))) {
                    sendText(exchange, 404, "Not found.");
                    return;
                }
                if (!"POST".equals(method)) {
                    sendText(exchange, 405, "Only POST is allowed.");
                    return;
                }
                String entryId = parts[3];
                String message = parts[4].equals("approve")
                        ? timed.approve(ApproveRequest.newBuilder().setEntryId(entryId).build()).getMessage()
                        : timed.reject(RejectRequest.newBuilder().setEntryId(entryId).build()).getMessage();
                log.info("Review {} on {}: {}", parts[4], entryId, message);
                sendText(exchange, 200, message);

            } catch (StatusRuntimeException e) {
                log.warn("gRPC review call failed: {}", e.getStatus());
                String description = e.getStatus().getDescription();
                switch (e.getStatus().getCode()) {
                    case INVALID_ARGUMENT -> sendText(exchange, 400, description);
                    case NOT_FOUND -> sendText(exchange, 404, description);
                    case UNAVAILABLE -> sendText(exchange, 503, "the review service is not running right now.");
                    case DEADLINE_EXCEEDED -> sendText(exchange, 504, "the review service timed out.");
                    default -> sendText(exchange, 500, "the review could not be saved.");
                }
            }
        } catch (RuntimeException e) {
            log.error("Review request failed unexpectedly", e);
            sendText(exchange, 500, "the review could not be saved.");
        } finally {
            exchange.close();
        }
    }

    // ---------- /api/approved (Approved tab) ----------

    /**
     * GET  /api/approved                   -> 200 JSON in the same shape as /api/review
     * POST /api/approved/{entryId}/delete  -> 200 text message (deletes the pair and its embedding)
     */
    static void handleApproved(HttpExchange exchange, ReviewServiceGrpc.ReviewServiceBlockingStub stub) throws IOException {
        try {
            if (stub == null) {
                sendText(exchange, 503, "the review service is not running right now.");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            ReviewServiceGrpc.ReviewServiceBlockingStub timed =
                    stub.withDeadlineAfter(GRPC_DEADLINE_SECONDS, TimeUnit.SECONDS);

            try {
                if (path.equals("/api/approved") || path.equals("/api/approved/")) {
                    if (!"GET".equals(method)) {
                        sendText(exchange, 405, "Only GET is allowed.");
                        return;
                    }
                    sendEntries(exchange, timed.listApproved(ListApprovedRequest.getDefaultInstance()).getEntriesList());
                    return;
                }

                String[] parts = path.split("/");   // ["", "api", "approved", id, "delete"]
                if (parts.length != 5 || !parts[4].equals("delete")) {
                    sendText(exchange, 404, "Not found.");
                    return;
                }
                if (!"POST".equals(method)) {
                    sendText(exchange, 405, "Only POST is allowed.");
                    return;
                }
                String message = timed.deleteApproved(
                        DeleteApprovedRequest.newBuilder().setEntryId(parts[3]).build()).getMessage();
                log.info("Delete approved {}: {}", parts[3], message);
                sendText(exchange, 200, message);

            } catch (StatusRuntimeException e) {
                log.warn("gRPC approved call failed: {}", e.getStatus());
                String description = e.getStatus().getDescription();
                switch (e.getStatus().getCode()) {
                    case INVALID_ARGUMENT -> sendText(exchange, 400, description);
                    case NOT_FOUND -> sendText(exchange, 404, description);
                    case UNAVAILABLE -> sendText(exchange, 503, "the review service is not running right now.");
                    case DEADLINE_EXCEEDED -> sendText(exchange, 504, "the review service timed out.");
                    default -> sendText(exchange, 500, "the approved pairs could not be loaded or changed.");
                }
            }
        } catch (RuntimeException e) {
            log.error("Approved request failed unexpectedly", e);
            sendText(exchange, 500, "the approved pairs could not be loaded or changed.");
        } finally {
            exchange.close();
        }
    }

    /** Both lists go to the page as [{id, documentId, filename, question, answer}, ...]. */
    private static void sendEntries(HttpExchange exchange, List<PendingEntry> entries) throws IOException {
        List<Map<String, String>> json = new ArrayList<>();
        for (PendingEntry entry : entries) {
            Map<String, String> item = new LinkedHashMap<>();
            item.put("id", entry.getId());
            item.put("documentId", entry.getDocumentId());
            item.put("filename", entry.getFilename());
            item.put("question", entry.getQuestion());
            item.put("answer", entry.getAnswer());
            json.add(item);
        }
        send(exchange, 200, "application/json; charset=utf-8", JSON.writeValueAsBytes(json));
    }

    // ---------- POST /api/ask (the chat widget) ----------

    /** Biggest request accepted: a 300-character question fits many times over. */
    static final int MAX_ASK_BYTES = 4096;

    /** Request: {"question": "..."}. Response: {"answered": true/false, "text": "..."}, or 400 with the reason. */
    static void handleAsk(HttpExchange exchange, Function<AnswerRequest, AnswerReply> asker) throws IOException {
        try {
            allowChatOrigin(exchange);
            if ("OPTIONS".equals(exchange.getRequestMethod())) { // the browser's preflight check
                send(exchange, 204, "text/plain; charset=utf-8", new byte[0]);
                return;
            }
            if (!"POST".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Only POST is allowed.");
                return;
            }
            if (asker == null) {
                sendText(exchange, 503, "the chat service is not running right now.");
                return;
            }

            byte[] body = exchange.getRequestBody().readNBytes(MAX_ASK_BYTES + 1);
            if (body.length > MAX_ASK_BYTES) {
                sendText(exchange, 413, "Message is too long.");
                return;
            }

            AnswerRequest request;
            try {
                JsonNode root = JSON.readTree(body);
                JsonNode question = root == null ? null : root.path("question");
                if (question == null || !question.isTextual()) {
                    sendText(exchange, 400, "Missing question.");
                    return;
                }
                request = AnswerRequest.of(question.asText());
            } catch (JsonProcessingException e) {
                sendText(exchange, 400, "Invalid request.");
                return;
            } catch (IllegalArgumentException e) {
                sendText(exchange, 400, e.getMessage()); // blank or too long: shown in the chat
                return;
            }

            AnswerReply reply;
            try {
                reply = asker.apply(request);
            } catch (RuntimeException e) {
                log.warn("Could not reach the answering workflow, sending the support form: {}", e.toString());
                reply = AnswerReply.fallback();
            }

            Map<String, Object> json = new LinkedHashMap<>();
            json.put("answered", reply.answered());
            json.put("text", reply.text());
            send(exchange, 200, "application/json; charset=utf-8", JSON.writeValueAsBytes(json));
        } finally {
            exchange.close();
        }
    }

    /** Lets only the pages in Shared.CHAT_ALLOWED_ORIGINS call /api/ask from another address. */
    private static void allowChatOrigin(HttpExchange exchange) {
        String origin = exchange.getRequestHeaders().getFirst("Origin");
        exchange.getResponseHeaders().add("Vary", "Origin");
        if (origin != null && Shared.CHAT_ALLOWED_ORIGINS.contains(origin)) {
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", origin);
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
        }
    }

    // ---------- GET: the page itself ----------

    static void handleStatic(HttpExchange exchange) throws IOException {
        try {
            if (!"GET".equals(exchange.getRequestMethod())) {
                sendText(exchange, 405, "Only GET is allowed.");
                return;
            }

            String path = exchange.getRequestURI().getPath();
            if (path.equals("/")) {
                path = "/index.html";
            }
            String extension = path.substring(path.lastIndexOf('.') + 1);
            if (path.contains("..") || !CONTENT_TYPES.containsKey(extension)) {
                sendText(exchange, 404, "Not found.");
                return;
            }

            try (InputStream in = WebServer.class.getResourceAsStream("/static" + path)) {
                if (in == null) {
                    sendText(exchange, 404, "Not found.");
                    return;
                }
                send(exchange, 200, CONTENT_TYPES.get(extension), in.readAllBytes());
            }
        } finally {
            exchange.close();
        }
    }

    // ---------- helpers ----------

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        String body = text == null ? "" : text;
        send(exchange, status, "text/plain; charset=utf-8", body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }
}