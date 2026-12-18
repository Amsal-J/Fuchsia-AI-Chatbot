package fuchsia;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Calls OpenAI's /v1/embeddings. Plain Java: no database, no Temporal. */
public class OpenAiEmbeddingClient implements EmbeddingClient {

    static final URI OPENAI_URL = URI.create("https://api.openai.com/v1/embeddings");
    static final String KEY_VARIABLE = "OPENAI_API_KEY";

    /** 429 codes that mean billing, not speed: retrying can't fix them. */
    static final Set<String> BILLING_CODES = Set.of(
            "insufficient_quota", "credit_balance_exhausted",
            "project_spend_limit_exceeded", "organization_usage_limit_exceeded");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String apiKey;
    private final URI url;
    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    /** The real client: key from the environment, calls OpenAI. */
    public static OpenAiEmbeddingClient fromEnvironment() {
        String apiKey = System.getenv(KEY_VARIABLE);
 
        if (apiKey == null || apiKey.isBlank()) {
            throw new IllegalStateException(KEY_VARIABLE + " is missing or blank. Check .env.openai to make sure you have a valid api key filled in.");
        }

        OpenAiEmbeddingClient client = new OpenAiEmbeddingClient(apiKey.strip(), OPENAI_URL);
        return client;
    }

    /** Package-private: tests point it at a fake server on localhost instead of OpenAI. */
    OpenAiEmbeddingClient(String apiKey, URI url) {
        this.apiKey = apiKey;
        this.url = url;
    }

    @Override
    public EmbeddingResult embed(List<String> texts) {
        // ---------- 1. build the request ----------
        String body;
        try {
            body = JSON.writeValueAsString(Map.of("model", model(), "input", texts, "encoding_format", "float"));
        } catch (IOException e) {
            throw new IllegalStateException("List of texts could not be turned into a request body.", e);
        }

        HttpRequest request = HttpRequest.newBuilder(url)
                                .header("Authorization", "Bearer " + apiKey)
                                .header("Content-Type", "application/json")
                                .timeout(Duration.ofSeconds(60))
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();

        // ---------- 2. send ----------
        HttpResponse<String> response;
        try {
            response = http.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new EmbeddingClientException("Could not reach OpenAI: " + e.getMessage(), true, "OpenAiUnreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmbeddingClientException("Interrupted while waiting for OpenAI", true, "OpenAiUnreachable", e);
        }

        // ---------- 3. status ----------
        if (response.statusCode() != 200) {
            throw failureFor(response.statusCode(), response.body());
        }

        // ---------- 4. parse ----------
        // OpenAI's answer: {"data": [{"index": 0, "embedding": [0.01, -0.2, ...]}, ...], ...}
        float[][] vectors = new float[texts.size()][];
        long tokensUsed;
        try {
            JsonNode root = JSON.readTree(response.body());
            JsonNode data = root.get("data");
            if (data == null || !data.isArray()) {
                throw badResponse("no \"data\" list in response");
            }

            for (JsonNode item : data) {
                int itemIndex = item.path("index").asInt(-1);
                if (itemIndex < 0 || itemIndex >= vectors.length) {
                    throw badResponse("index " + itemIndex + " doesn't match any of the " + vectors.length + " texts sent");
                }

                JsonNode itemNode = item.path("embedding");
                float[] itemVector = new float[itemNode.size()];
                for (int i = 0; i < itemNode.size(); i++) {
                    itemVector[i] = itemNode.get(i).floatValue();
                }
                vectors[itemIndex] = itemVector;
            }

            // OpenAI's answer also says what it cost: {"usage": {"total_tokens": 42}}. Missing → 0.
            tokensUsed = root.path("usage").path("total_tokens").asLong(0);
        } catch (JsonProcessingException e) {
            throw new EmbeddingClientException("OpenAI's response wasn't valid JSON", false, "OpenAiBadResponse", e);
        }

        for (int i = 0; i < vectors.length; i++) {
            if (vectors[i] == null) {
                throw badResponse("no vector came back for text " + i);
            }
        }
        return new EmbeddingResult(Arrays.asList(vectors), tokensUsed);
    }

    /** A 200 response that isn't the shape OpenAI documents: retrying would just pay for it again. */
    private static EmbeddingClientException badResponse(String what) {
        return new EmbeddingClientException("Unexpected OpenAI response: " + what, false, "OpenAiBadResponse");
    }

    @Override
    public String model() {
        return Shared.EMBEDDING_MODEL;
    }

    /** Turns an error response into an exception that says whether retrying can help. */
    static EmbeddingClientException failureFor(int status, String body) {
        // OpenAI's error shape: {"error": {"message": "...", "type": "...", "code": "..."}}
        String type = "";
        String code = "";
        String message = "";
        try {
            JsonNode error = JSON.readTree(body).path("error");   // path(): never null, even if fields are missing
            type = error.path("type").asText("");
            code = error.path("code").asText("");
            message = error.path("message").asText("");
        } catch (JsonProcessingException e) {
            // Not JSON (e.g. a proxy's HTML error page): keep the empty strings, the status still decides
        }

        String what = "OpenAI returned " + status
                + (code.isEmpty() ? "" : " (" + code + ")")
                + (message.isEmpty() ? "" : ": " + message);

        if (status == 401 || status == 403) {
            return new EmbeddingClientException(what, false, "OpenAiAuthFailed");      // wrong or stand-in key
        }
        if (status == 429 && (BILLING_CODES.contains(type) || BILLING_CODES.contains(code))) {
            return new EmbeddingClientException(what, false, "OpenAiOutOfCredits");    // billing: retrying can't fix it
        }
        if (status == 429) {
            return new EmbeddingClientException(what, true, "OpenAiRateLimited");      // too fast: back off and retry
        }
        if (status >= 500) {
            return new EmbeddingClientException(what, true, "OpenAiServerError");      // OpenAI's side: retry
        }
        return new EmbeddingClientException(what, false, "OpenAiBadRequest");         // 400, 404...: our request is wrong
    }
}