package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The Gemini text client against a fake Gemini on localhost: no key, no network, no quota used. */
class GeminiGenerationClientTest {

    private static final String KEY = "test-SECRET-key-123";
    private static final String MODEL = "test-text-model";

    private HttpServer server;
    private GeminiGenerationClient client;

    private volatile int replyStatus = 200;
    private volatile String replyBody = "";

    private volatile String lastPath;
    private volatile String lastQuery;
    private volatile String lastKeyHeader;
    private volatile String lastBody;

    @BeforeEach
    void startFakeGemini() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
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
                + "/v1beta/models/" + MODEL + ":generateContent");
        client = new GeminiGenerationClient(KEY, MODEL, url);
    }

    @AfterEach
    void stopFakeGemini() {
        server.stop(0);
    }

    // ---------- helpers ----------

    /** A 200 answer: one candidate with these parts (raw JSON), this finish reason, 42 tokens. */
    private static String okBody(String partsJson, String finishReason) {
        return "{\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[" + partsJson + "]},"
                + "\"finishReason\":\"" + finishReason + "\"}],\"usageMetadata\":{\"totalTokenCount\":42}}";
    }

    private static String textPart(String text) {
        return "{\"text\":\"" + text + "\"}";
    }

    private GenerationResult replyWith(String body) {
        replyStatus = 200;
        replyBody = body;
        return client.generate("rules", "prompt");
    }

    private AiProviderException generateFails() {
        return assertThrows(AiProviderException.class, () -> client.generate("rules", "prompt"));
    }

    // ---------- the request ----------

    @Test
    void sendsTheRulesAndThePromptSeparately_withTheKeyInAHeader() throws Exception {
        replyWith(okBody(textPart("Yes."), "STOP"));
        client.generate("the rules", "the pairs and question");

        assertEquals("/v1beta/models/" + MODEL + ":generateContent", lastPath);
        assertEquals(KEY, lastKeyHeader);
        assertNull(lastQuery, "the key never goes in the URL, where it would end up in logs");

        JsonNode body = new ObjectMapper().readTree(lastBody);
        assertEquals("the rules", body.path("systemInstruction").path("parts").get(0).path("text").asText());
        assertEquals("user", body.path("contents").get(0).path("role").asText());
        assertEquals("the pairs and question", body.path("contents").get(0).path("parts").get(0).path("text").asText());
        assertEquals(GeminiGenerationClient.TEMPERATURE, body.path("generationConfig").path("temperature").asDouble());
        assertEquals(GeminiGenerationClient.MAX_OUTPUT_TOKENS, body.path("generationConfig").path("maxOutputTokens").asInt());
    }

    @Test
    void model_isTheConfiguredOne() {
        assertEquals(MODEL, client.model());
    }

    // ---------- a good answer ----------

    @Test
    void returnsTheText_andTheTotalTokens() {
        GenerationResult result = replyWith(okBody(textPart("Yes, we ship to Canada."), "STOP"));

        assertEquals("Yes, we ship to Canada.", result.text());
        assertEquals(42, result.tokensUsed());
    }

    @Test
    void severalParts_areJoined_andThinkingIsLeftOut() {
        GenerationResult result = replyWith(okBody(
                "{\"text\":\"private reasoning\",\"thought\":true}," + textPart("Yes, ") + "," + textPart("we do."),
                "STOP"));

        assertEquals("Yes, we do.", result.text());
    }

    @Test
    void missingFinishReason_countsAsFinished() {
        GenerationResult result = replyWith("{\"candidates\":[{\"content\":{\"parts\":[" + textPart("Yes.")
                + "]}}],\"usageMetadata\":{\"totalTokenCount\":5}}");

        assertEquals("Yes.", result.text());
    }

    @Test
    void missingUsage_countsAsZero() {
        GenerationResult result = replyWith("{\"candidates\":[{\"content\":{\"parts\":[" + textPart("Yes.")
                + "]},\"finishReason\":\"STOP\"}]}");

        assertEquals(0, result.tokensUsed());
    }

    // ---------- answers the customer must never see ----------

    @Test
    void replyCutOffOrBlocked_comesBackEmpty_butTheTokensStillCount() {
        for (String reason : new String[] { "MAX_TOKENS", "SAFETY", "RECITATION", "OTHER" }) {
            GenerationResult result = replyWith(okBody(textPart("Half a sent"), reason));

            assertEquals("", result.text(), reason + ": never show half a reply");
            assertEquals(42, result.tokensUsed(), reason);
        }
    }

    @Test
    void blockedPrompt_comesBackEmpty() {
        GenerationResult result = replyWith(
                "{\"promptFeedback\":{\"blockReason\":\"SAFETY\"},\"usageMetadata\":{\"totalTokenCount\":9}}");

        assertEquals("", result.text());
        assertEquals(9, result.tokensUsed());
    }

    @Test
    void noCandidates_withoutABlock_isABadResponse() {
        replyStatus = 200;
        replyBody = "{\"usageMetadata\":{\"totalTokenCount\":9}}";

        AiProviderException e = generateFails();
        assertFalse(e.retryable());
        assertEquals("ProviderBadResponse", e.type());
    }

    @Test
    void notJson_isABadResponse() {
        replyStatus = 200;
        replyBody = "<html>oops</html>";

        AiProviderException e = generateFails();
        assertFalse(e.retryable());
        assertEquals("ProviderBadResponse", e.type());
    }

    // ---------- errors ----------

    @Test
    void wrongKey_isAnAuthFailure_andNotRetried() {
        replyStatus = 400;
        replyBody = "{\"error\":{\"code\":400,\"message\":\"API key not valid.\",\"status\":\"INVALID_ARGUMENT\","
                + "\"details\":[{\"@type\":\"type.googleapis.com/google.rpc.ErrorInfo\","
                + "\"reason\":\"API_KEY_INVALID\",\"domain\":\"googleapis.com\"}]}}";

        AiProviderException e = generateFails();
        assertFalse(e.retryable());
        assertEquals("ProviderAuthFailed", e.type());
    }

    @Test
    void geminiServerTrouble_isRetried() {
        replyStatus = 503;
        replyBody = "{\"error\":{\"code\":503,\"message\":\"overloaded\",\"status\":\"UNAVAILABLE\"}}";

        AiProviderException e = generateFails();
        assertTrue(e.retryable());
    }

    @Test
    void theKeyNeverAppearsInAnErrorMessage() {
        replyStatus = 403;
        replyBody = "{\"error\":{\"code\":403,\"message\":\"denied\",\"status\":\"PERMISSION_DENIED\"}}";

        assertFalse(generateFails().getMessage().contains(KEY));
    }
}