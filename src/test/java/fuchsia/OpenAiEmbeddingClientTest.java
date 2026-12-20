package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The OpenAI client against a fake OpenAI on localhost: no key, no network, no cost. */
class OpenAiEmbeddingClientTest {

    private static final String KEY = "sk-test-SECRET-123";

    private HttpServer server;
    private boolean serverStopped;
    private OpenAiEmbeddingClient client;

    // What the fake server answers next
    private volatile int replyStatus = 200;
    private volatile String replyBody = "";

    // What the fake server last received
    private volatile String lastMethod;
    private volatile String lastAuthorization;
    private volatile String lastContentType;
    private volatile String lastBody;

    @BeforeEach
    void startFakeOpenAi() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);   // port 0 = any free port
        server.createContext("/v1/embeddings", exchange -> {
            lastMethod = exchange.getRequestMethod();
            lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            lastContentType = exchange.getRequestHeaders().getFirst("Content-Type");
            lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);

            byte[] reply = replyBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(replyStatus, reply.length == 0 ? -1 : reply.length);
            if (reply.length > 0) {
                exchange.getResponseBody().write(reply);
            }
            exchange.close();
        });
        server.start();
        URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/embeddings");
        client = new OpenAiEmbeddingClient(KEY, url);
    }

    @AfterEach
    void stopFakeOpenAi() {
        if (!serverStopped) {
            server.stop(0);
        }
    }

    // ---------- helpers ----------

    /** A 200 answer with one item per index given; item i's vector is [i+0.5, i+0.25, i+0.125]. */
    private static String okBody(int... indexes) {
        List<String> items = new ArrayList<>();
        for (int i : indexes) {
            items.add("{\"object\":\"embedding\",\"index\":" + i
                    + ",\"embedding\":[" + (i + 0.5) + "," + (i + 0.25) + "," + (i + 0.125) + "]}");
        }
        return "{\"object\":\"list\",\"data\":[" + String.join(",", items) + "],"
                + "\"model\":\"text-embedding-3-small\",\"usage\":{\"prompt_tokens\":5,\"total_tokens\":5}}";
    }

    /** OpenAI's error shape. */
    private static String errorBody(String type, String code, String message) {
        return "{\"error\":{\"message\":\"" + message + "\",\"type\":\"" + type + "\",\"param\":null,"
                + "\"code\":\"" + code + "\"}}";
    }

    private EmbeddingClientException embedFails(List<String> texts) {
        return assertThrows(EmbeddingClientException.class, () -> client.embed(texts));
    }

    private void assertBadResponse(String body, List<String> texts) {
        replyStatus = 200;
        replyBody = body;
        EmbeddingClientException e = embedFails(texts);
        assertFalse(e.retryable(), "paying again won't fix a broken answer");
        assertEquals("OpenAiBadResponse", e.type());
    }

    // ---------- the request ----------

    @Test
    void sendsAPost_withTheKeyModelAndTexts() throws Exception {
        replyBody = okBody(0, 1);

        client.embed(List.of("Question: a\nAnswer: b", "Question: c\nAnswer: d"));

        assertEquals("POST", lastMethod);
        assertEquals("Bearer " + KEY, lastAuthorization, "note the space after Bearer");
        assertEquals("application/json", lastContentType);
        JsonNode sent = new ObjectMapper().readTree(lastBody);
        assertEquals(Shared.EMBEDDING_MODEL, sent.get("model").asText());
        assertEquals("float", sent.get("encoding_format").asText());
        assertEquals(2, sent.get("input").size(), "the whole batch in ONE request");
        assertEquals("Question: a\nAnswer: b", sent.get("input").get(0).asText());
        assertEquals("Question: c\nAnswer: d", sent.get("input").get(1).asText());
    }

    // ---------- a good answer ----------

    @Test
    void returnsOneVectorPerText_placedByIndex_evenIfTheAnswerIsShuffled() {
        replyBody = okBody(1, 0);   // OpenAI answering out of order

        List<float[]> vectors = client.embed(List.of("first", "second")).vectors();

        assertEquals(2, vectors.size());
        assertArrayEquals(new float[] { 0.5f, 0.25f, 0.125f }, vectors.get(0));
        assertArrayEquals(new float[] { 1.5f, 1.25f, 1.125f }, vectors.get(1));
    }

    @Test
    void readsWhatTheCallCost_fromUsage() {
        replyBody = okBody(0);   // includes "usage": {"total_tokens": 5}

        assertEquals(5, client.embed(List.of("x")).tokensUsed());
    }

    @Test
    void missingUsage_countsAsZero_ratherThanFailing() {
        replyBody = "{\"data\":[{\"index\":0,\"embedding\":[0.5]}]}";

        assertEquals(0, client.embed(List.of("x")).tokensUsed());
    }

    // ---------- error rules (failureFor directly) ----------

    @ParameterizedTest
    @ValueSource(ints = { 401, 403 })
    void wrongKey_isNotRetried(int status) {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(status,
                errorBody("invalid_request_error", "invalid_api_key", "Incorrect API key provided"));

        assertFalse(e.retryable());
        assertEquals("OpenAiAuthFailed", e.type());
        assertTrue(e.getMessage().contains(String.valueOf(status)), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "insufficient_quota", "credit_balance_exhausted",
            "project_spend_limit_exceeded", "organization_usage_limit_exceeded" })
    void billing429_byCode_isNotRetried(String code) {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(429,
                errorBody("insufficient_quota", code, "You exceeded your current quota"));

        assertFalse(e.retryable(), "retrying can't add credits");
        assertEquals("OpenAiOutOfCredits", e.type());
    }

    @Test
    void billing429_byTypeAlone_isNotRetried() {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(429,
                errorBody("insufficient_quota", "", "You exceeded your current quota"));

        assertFalse(e.retryable());
        assertEquals("OpenAiOutOfCredits", e.type());
    }

    @Test
    void ordinaryRateLimit_isRetried() {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(429,
                errorBody("rate_limit_error", "rate_limit_exceeded", "Rate limit reached for requests"));

        assertTrue(e.retryable());
        assertEquals("OpenAiRateLimited", e.type());
    }

    @ParameterizedTest
    @ValueSource(ints = { 500, 502, 503 })
    void openAiServerTrouble_isRetried(int status) {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(status,
                errorBody("server_error", "server_is_overloaded", "The engine is currently overloaded"));

        assertTrue(e.retryable());
        assertEquals("OpenAiServerError", e.type());
    }

    @Test
    void badRequest_isNotRetried_andKeepsOpenAisMessage() {
        EmbeddingClientException e = OpenAiEmbeddingClient.failureFor(400,
                errorBody("invalid_request_error", "context_length_exceeded", "Input too long"));

        assertFalse(e.retryable());
        assertEquals("OpenAiBadRequest", e.type());
        assertTrue(e.getMessage().contains("Input too long"), e.getMessage());
    }

    @Test
    void errorBodyThatIsNotJson_isStillSortedByStatus() {
        // e.g. a proxy's HTML page instead of OpenAI's JSON
        String html = "<html><body>Bad Gateway</body></html>";

        assertEquals("OpenAiServerError", OpenAiEmbeddingClient.failureFor(502, html).type());
        assertEquals("OpenAiAuthFailed", OpenAiEmbeddingClient.failureFor(401, html).type());
    }

    @Test
    void errorStatus_fromTheServer_isThrownByEmbed() {
        replyStatus = 401;
        replyBody = errorBody("invalid_request_error", "invalid_api_key", "Incorrect API key provided");

        EmbeddingClientException e = embedFails(List.of("x"));

        assertFalse(e.retryable());
        assertEquals("OpenAiAuthFailed", e.type());
    }

    // ---------- a 200 that isn't the expected shape ----------

    @Test
    void answerWithNoData_isABadResponse() {
        assertBadResponse("{\"object\":\"list\"}", List.of("x"));
    }

    @Test
    void answerWhereDataIsNotAList_isABadResponse() {
        assertBadResponse("{\"data\":\"nope\"}", List.of("x"));
    }

    @Test
    void answerThatIsNotJson_isABadResponse() {
        assertBadResponse("definitely not json", List.of("x"));
    }

    @Test
    void indexOutsideTheTextsSent_isABadResponse() {
        assertBadResponse(okBody(0, 5), List.of("a", "b"));
    }

    @Test
    void missingVectorForAText_isABadResponse() {
        // 2 texts sent, only 1 vector back: never hand the activity a null
        assertBadResponse(okBody(0), List.of("a", "b"));
    }

    // ---------- network ----------

    @Test
    void openAiUnreachable_isRetried() {
        server.stop(0);   // nothing listening on that port any more
        serverStopped = true;

        EmbeddingClientException e = embedFails(List.of("x"));

        assertTrue(e.retryable(), "a network blip is worth retrying");
        assertEquals("OpenAiUnreachable", e.type());
    }

    // ---------- the key ----------

    @Test
    void theKeyNeverAppearsInAnyErrorMessage() {
        List<String> messages = new ArrayList<>();
        for (int status : new int[] { 400, 401, 403, 429, 500 }) {
            replyStatus = status;
            replyBody = errorBody("some_type", "some_code", "something went wrong");
            messages.add(embedFails(List.of("x")).getMessage());
        }
        replyStatus = 200;
        replyBody = "not json";
        messages.add(embedFails(List.of("x")).getMessage());

        for (String message : messages) {
            assertFalse(message.contains("SECRET"), "key leaked into: " + message);
        }
    }

    @Test
    void fromEnvironment_withoutAKey_failsAtStartup_namingTheVariable() {
        // Skipped if this terminal happens to have the key loaded (e.g. after sourcing .env.openai)
        Assumptions.assumeTrue(System.getenv(OpenAiEmbeddingClient.KEY_VARIABLE) == null);

        IllegalStateException e = assertThrows(IllegalStateException.class, OpenAiEmbeddingClient::fromEnvironment);
        assertTrue(e.getMessage().contains(OpenAiEmbeddingClient.KEY_VARIABLE), e.getMessage());
    }
}