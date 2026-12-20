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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The Gemini client against a fake Gemini on localhost: no key, no network, no quota used. */
class GeminiEmbeddingClientTest {

    private static final String KEY = "test-SECRET-key-123";
    private static final String MODEL = "test-embedding-model";

    private HttpServer server;
    private boolean serverStopped;
    private GeminiEmbeddingClient client;

    private volatile int replyStatus = 200;
    private volatile String replyBody = "";

    private volatile String lastMethod;
    private volatile String lastPath;
    private volatile String lastQuery;
    private volatile String lastKeyHeader;
    private volatile String lastBody;

    @BeforeEach
    void startFakeGemini() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            lastMethod = exchange.getRequestMethod();
            lastPath = exchange.getRequestURI().getPath();
            lastQuery = exchange.getRequestURI().getQuery();
            lastKeyHeader = exchange.getRequestHeaders().getFirst("x-goog-api-key");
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
        URI url = URI.create("http://127.0.0.1:" + server.getAddress().getPort()
                + "/v1beta/models/" + MODEL + ":batchEmbedContents");
        client = new GeminiEmbeddingClient(KEY, MODEL, 1536, url);
    }

    @AfterEach
    void stopFakeGemini() {
        if (!serverStopped) {
            server.stop(0);
        }
    }

    // ---------- helpers ----------

    /** A 200 answer with `count` embeddings; embedding i is [i+0.5, i+0.25]; 7 tokens used. */
    private static String okBody(int count) {
        List<String> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add("{\"values\":[" + (i + 0.5) + "," + (i + 0.25) + "]}");
        }
        return "{\"embeddings\":[" + String.join(",", items) + "],\"usageMetadata\":{\"promptTokenCount\":7}}";
    }

    /** Google's error shape. */
    private static String errorBody(int code, String status, String message, String detailsJson) {
        return "{\"error\":{\"code\":" + code + ",\"message\":\"" + message + "\",\"status\":\"" + status
                + "\",\"details\":[" + detailsJson + "]}}";
    }

    private static final String BAD_KEY_DETAILS = "{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
            + "\"reason\":\"API_KEY_INVALID\",\"domain\":\"googleapis.com\"}";

    private static String quotaDetails(String quotaId) {
        return "{\"@type\":\"type.googleapis.com/google.rpc.QuotaFailure\",\"violations\":[{\"quotaId\":\""
                + quotaId + "\"}]}";
    }

    private AiProviderException embedFails(List<String> texts) {
        return assertThrows(AiProviderException.class, () -> client.embed(texts));
    }

    private void assertBadResponse(String body, List<String> texts) {
        replyStatus = 200;
        replyBody = body;
        AiProviderException e = embedFails(texts);
        assertFalse(e.retryable(), "repeating a broken answer just uses quota again");
        assertEquals("ProviderBadResponse", e.type());
    }

    // ---------- the request ----------

    @Test
    void sendsOneBatchRequest_withTheKeyHeaderModelSizeAndTexts() throws Exception {
        replyBody = okBody(2);

        client.embed(List.of("Question: a\nAnswer: b", "Question: c\nAnswer: d"));

        assertEquals("POST", lastMethod);
        assertEquals("/v1beta/models/" + MODEL + ":batchEmbedContents", lastPath);
        assertEquals(KEY, lastKeyHeader);
        assertNull(lastQuery, "the key goes in a header, never in the URL");
        JsonNode requests = new ObjectMapper().readTree(lastBody).get("requests");
        assertEquals(2, requests.size(), "the whole batch in ONE request");
        assertEquals("models/" + MODEL, requests.get(0).get("model").asText());
        assertEquals(1536, requests.get(0).get("outputDimensionality").asInt());
        assertEquals("title: none | text: Question: a\nAnswer: b", requests.get(0).path("content").path("parts").get(0).get("text").asText());
        assertEquals("title: none | text: Question: c\nAnswer: d", requests.get(1).path("content").path("parts").get(0).get("text").asText());
    }

    @Test
    void embedQuestion_sendsOneText_labelledAsAQuestion() throws Exception {
        replyBody = okBody(1);

        EmbeddingResult result = client.embedQuestion("do you ship to Canada?");

        JsonNode requests = new ObjectMapper().readTree(lastBody).get("requests");
        assertEquals(1, requests.size());
        assertEquals("task: question answering | query: do you ship to Canada?",
                requests.get(0).path("content").path("parts").get(0).get("text").asText());
        assertEquals(1, result.vectors().size());
    }

    // ---------- a good answer ----------

    @Test
    void returnsTheVectorsInRequestOrder_andTheTokenCount() {
        replyBody = okBody(2);

        EmbeddingResult result = client.embed(List.of("first", "second"));

        assertArrayEquals(new float[] { 0.5f, 0.25f }, result.vectors().get(0));
        assertArrayEquals(new float[] { 1.5f, 1.25f }, result.vectors().get(1));
        assertEquals(7, result.tokensUsed());
    }

    @Test
    void missingUsage_countsAsZero() {
        replyBody = "{\"embeddings\":[{\"values\":[0.5]}]}";

        assertEquals(0, client.embed(List.of("x")).tokensUsed());
    }

    // ---------- a 200 that isn't the expected shape ----------

    @Test
    void noEmbeddingsList_isABadResponse() {
        assertBadResponse("{}", List.of("x"));
    }

    @Test
    void embeddingsThatAreNotAList_isABadResponse() {
        assertBadResponse("{\"embeddings\":\"nope\"}", List.of("x"));
    }

    @Test
    void notJson_isABadResponse() {
        assertBadResponse("definitely not json", List.of("x"));
    }

    @Test
    void fewerEmbeddingsThanTexts_isABadResponse() {
        assertBadResponse(okBody(1), List.of("a", "b"));
    }

    @Test
    void embeddingWithNoValues_isABadResponse() {
        assertBadResponse("{\"embeddings\":[{\"values\":[]}]}", List.of("x"));
    }

    // ---------- Gemini's errors, translated ----------

    @Test
    void wrongKey_isAnAuthFailure_eventhoughGeminiSays400() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(400,
                errorBody(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.", BAD_KEY_DETAILS));

        assertFalse(e.retryable());
        assertEquals("ProviderAuthFailed", e.type());
    }

    @Test
    void permissionDenied_isAnAuthFailure() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(403,
                errorBody(403, "PERMISSION_DENIED", "Permission denied", ""));

        assertFalse(e.retryable());
        assertEquals("ProviderAuthFailed", e.type());
    }

    @Test
    void dailyQuotaUsedUp_isNotRetried() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(429, errorBody(429, "RESOURCE_EXHAUSTED",
                "You exceeded your current quota", quotaDetails("EmbedContentRequestsPerDayPerProjectPerModel-FreeTier")));

        assertFalse(e.retryable(), "nothing changes until the daily reset");
        assertEquals("ProviderQuotaExceeded", e.type());
    }

    @Test
    void perMinuteLimit_isRetried() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(429, errorBody(429, "RESOURCE_EXHAUSTED",
                "You exceeded your current quota", quotaDetails("EmbedContentRequestsPerMinutePerProjectPerModel-FreeTier")));

        assertTrue(e.retryable());
        assertEquals("ProviderRateLimited", e.type());
    }

    @Test
    void bare429_isRetried() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(429,
                errorBody(429, "RESOURCE_EXHAUSTED", "Resource has been exhausted (e.g. check quota).", ""));

        assertTrue(e.retryable());
        assertEquals("ProviderRateLimited", e.type());
    }

    @ParameterizedTest
    @ValueSource(ints = { 500, 503 })
    void geminiServerTrouble_isRetried(int status) {
        AiProviderException e = GeminiEmbeddingClient.failureFor(status,
                errorBody(status, "UNAVAILABLE", "The model is overloaded", ""));

        assertTrue(e.retryable());
        assertEquals("ProviderServerError", e.type());
    }

    @Test
    void otherBadRequest_isNotRetried_andKeepsGeminisMessage() {
        AiProviderException e = GeminiEmbeddingClient.failureFor(400,
                errorBody(400, "INVALID_ARGUMENT", "Request contains an invalid argument.", ""));

        assertFalse(e.retryable());
        assertEquals("ProviderBadRequest", e.type());
        assertTrue(e.getMessage().contains("invalid argument"), e.getMessage());
    }

    @Test
    void errorBodyThatIsNotJson_isSortedByStatus() {
        String html = "<html><body>Bad Gateway</body></html>";

        assertEquals("ProviderServerError", GeminiEmbeddingClient.failureFor(502, html).type());
        assertEquals("ProviderRateLimited", GeminiEmbeddingClient.failureFor(429, html).type());
    }

    @Test
    void errorFromTheServer_isThrownByEmbed() {
        replyStatus = 400;
        replyBody = errorBody(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.", BAD_KEY_DETAILS);

        assertEquals("ProviderAuthFailed", embedFails(List.of("x")).type());
    }

    // ---------- network and the key ----------

    @Test
    void geminiUnreachable_isRetried() {
        server.stop(0);
        serverStopped = true;

        AiProviderException e = embedFails(List.of("x"));

        assertTrue(e.retryable());
        assertEquals("ProviderUnreachable", e.type());
    }

    @Test
    void theKeyNeverAppearsInAnyErrorMessage() {
        List<String> messages = new ArrayList<>();
        for (int status : new int[] { 400, 403, 429, 500 }) {
            replyStatus = status;
            replyBody = errorBody(status, "SOME_STATUS", "something went wrong", "");
            messages.add(embedFails(List.of("x")).getMessage());
        }
        replyStatus = 200;
        replyBody = "not json";
        messages.add(embedFails(List.of("x")).getMessage());

        for (String message : messages) {
            assertFalse(message.contains("SECRET"), "key leaked into: " + message);
        }
    }
}