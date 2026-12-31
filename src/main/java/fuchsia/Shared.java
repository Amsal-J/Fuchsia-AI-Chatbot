package fuchsia;

import io.temporal.serviceclient.WorkflowServiceStubs;
import io.temporal.serviceclient.WorkflowServiceStubsOptions;
import java.util.Set;

public final class Shared {
    // --------------- workflow 1: file ingestion constants ---------------
    public static final String TASK_QUEUE = "FUCHSIA_INGESTION_TASK_QUEUE";
    public static final String WORKFLOW_ID = "fuchsia-ingestion";
    public static final String SOURCE_DIR = "folder1";
    public static final int POLLING_INTERVAL = 60;
    public static final int LOOPS_BEFORE_RESET = 100;

    // --------------- service hosting ports for temporal, the gRPC service,
    //                 and the web server for docker and the dev container ---------------
    public static final String TEMPORAL_ADDRESS = System.getenv().getOrDefault("TEMPORAL_ADDRESS", "localhost:7233");
    public static final int GRPC_PORT = Integer.parseInt(System.getenv().getOrDefault("GRPC_PORT", "50051"));
    public static final String GRPC_HOST = System.getenv().getOrDefault("GRPC_HOST", "localhost");
    public static final int WEB_PORT = Integer.parseInt(System.getenv().getOrDefault("WEB_PORT", "8080"));
    // "localhost" when run directly; Docker sets 0.0.0.0 so the port mapping can
    // reach it.
    public static final String WEB_BIND = System.getenv().getOrDefault("WEB_BIND", "localhost");

    // --------------- workflow 2: splitting the documents into Q/A pairs constants ---------------
    public static final String SPLITTING_TASK_QUEUE = "FUCHSIA_SPLITTER_TASK_QUEUE";
    public static final String SPLITTING_WORKFLOW_ID = "fuchsia-splitter";
    public static final int SPLITTING_BATCH_SIZE = 10;

    // --------------- workflow 3: embedding the Q/A pairs ---------------
    public static final String EMBEDDING_TASK_QUEUE = "FUCHSIA_EMBEDDING_TASK_QUEUE";
    public static final String EMBEDDING_WORKFLOW_ID = "fuchsia-embedder";
    public static final int EMBEDDING_BATCH_SIZE = 10;
    public static final int EMBEDDING_DIMENSIONS = 1536;
    // Most tokens workflow 3 may spend in any 24 hours, whatever the provider. A safety net against runaway usage.
    public static final long EMBEDDING_TOKENS_PER_DAY = 2_000_000;

    public static WorkflowServiceStubs connect() {
        return WorkflowServiceStubs.newServiceStubs(
                WorkflowServiceStubsOptions.newBuilder()
                        .setTarget(TEMPORAL_ADDRESS)
                        .build());
    }

    // --------------- workflow 4: answering customer questions ---------------
    public static final String ANSWER_TASK_QUEUE = "FUCHSIA_ANSWERING_TASK_QUEUE";
    public static final String ANSWER_WORKFLOW_ID_PREFIX = "fuchsia-answer-";
    public static final int MAX_QUESTION_CHARS = 300;
    public static final int RETRIEVAL_LIMIT = 5;
    // Pairs less similar than this are ignored (1.0 = same meaning). A starting guess: tune with real scores.
    public static final double MIN_SIMILARITY = 0.6;
    // Most tokens workflow 4 may spend in any 24 hours. Separate from embedding's cap.
    public static final long ANSWER_TOKENS_PER_DAY = 1_000_000;
    public static final String SUPPORT_FORM_URL = "https://fuchsiashoes.com/pages/contact-us";

    // --------------- Fake FuchsiaShoes Website Clone for demo ---------------
    // Pages allowed to call /api/ask from another address (the saved homepage on :8000)
    public static final Set<String> CHAT_ALLOWED_ORIGINS = Set.of("http://localhost:8000", "http://127.0.0.1:8000");

    private Shared() {
    }
}
