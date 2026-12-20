package fuchsia;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Embeddings from Google's Gemini API (batchEmbedContents). Plain Java: no database, no Temporal. */
public class GeminiEmbeddingClient implements EmbeddingClient {

    static final String PROVIDER = "gemini";
    static final String BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models/";

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String QUESTION_PREFIX = "task: question answering | query: ";
    private static final String DOCUMENT_PREFIX = "title: none | text: ";

    private final String apiKey;
    private final String model;
    private final int dimensions;
    private final URI url;
    private final HttpClient http = ProviderHttp.newClient();

    public GeminiEmbeddingClient(String apiKey, String model, int dimensions) {
        this(apiKey, model, dimensions, URI.create(BASE_URL + model + ":batchEmbedContents"));
    }

    /** Package-private: tests point it at a fake server on localhost instead of Google. */
    GeminiEmbeddingClient(String apiKey, String model, int dimensions, URI url) {
        this.apiKey = apiKey;
        this.model = model;
        this.dimensions = dimensions;
        this.url = url;
    }

    /** Stored pairs. */
    @Override
    public EmbeddingResult embed(List<String> texts) {
        List<String> labelled = new ArrayList<>();
        for (String text:texts) {
            labelled.add(text = DOCUMENT_PREFIX + text);
        }
        return send(labelled);
    }

    /** A customer's question. */
    @Override
    public EmbeddingResult embedQuestion(String question) {
        return send(List.of(QUESTION_PREFIX + question));
    }

    public EmbeddingResult send(List<String> texts) {
        HttpResponse<String> response = ProviderHttp.postJson(
                http, url, Map.of("x-goog-api-key", apiKey), requestBody(texts), PROVIDER);
        if (response.statusCode() != 200) {
            throw failureFor(response.statusCode(), response.body());
        }
        return parse(response.body(), texts.size());
    }

    @Override
    public String model() {
        return model;
    }

    /** {"requests": [{"model": "models/<model>", "content": {"parts": [{"text": "..."}]}, "outputDimensionality": 1536}]} */
    String requestBody(List<String> texts) {
        ObjectNode root = JSON.createObjectNode();
        ArrayNode requests = root.putArray("requests");
        for (String text : texts) {
            ObjectNode request = requests.addObject();
            request.put("model", "models/" + model);
            request.putObject("content").putArray("parts").addObject().put("text", text);
            request.put("outputDimensionality", dimensions);
        }
        return root.toString();
    }

    /** {"embeddings": [{"values": [...]}, ...], "usageMetadata": {"promptTokenCount": 42}}, in request order. */
    static EmbeddingResult parse(String body, int expected) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new AiProviderException("Gemini's response wasn't valid JSON", false, "ProviderBadResponse", e);
        }

        JsonNode embeddings = root.get("embeddings");
        if (embeddings == null || !embeddings.isArray()) {
            throw ProviderFailures.badResponse(PROVIDER, "no \"embeddings\" list");
        }
        if (embeddings.size() != expected) {
            throw ProviderFailures.badResponse(PROVIDER, "sent " + expected + " texts, got " + embeddings.size() + " embeddings");
        }

        List<float[]> vectors = new ArrayList<>();
        for (JsonNode item : embeddings) {
            JsonNode values = item.path("values");
            if (!values.isArray() || values.isEmpty()) {
                throw ProviderFailures.badResponse(PROVIDER, "an embedding came back with no values");
            }
            float[] vector = new float[values.size()];
            for (int i = 0; i < values.size(); i++) {
                vector[i] = values.get(i).floatValue();
            }
            vectors.add(vector);
        }

        long tokensUsed = root.path("usageMetadata").path("promptTokenCount").asLong(0);
        return new EmbeddingResult(vectors, tokensUsed);
    }

    /**
     * Google's error shape: {"error": {"code", "message", "status", "details": [...]}}.
     * Two Gemini quirks, translated into the shared rules:
     *  - a wrong key comes back as 400 with reason API_KEY_INVALID, so it's treated as an auth failure
     *  - a 429 whose quota id says "PerDay" won't clear until the daily reset, so it isn't retried
     */
    static AiProviderException failureFor(int status, String body) {
        String message = "";
        boolean badKey = false;
        boolean dailyQuota = false;
        try {
            JsonNode error = JSON.readTree(body).path("error");
            message = error.path("message").asText("");
            for (JsonNode detail : error.path("details")) {
                if ("API_KEY_INVALID".equals(detail.path("reason").asText(""))) {
                    badKey = true;
                }
                for (JsonNode violation : detail.path("violations")) {
                    if (violation.path("quotaId").asText("").contains("PerDay")) {
                        dailyQuota = true;
                    }
                }
            }
        } catch (JsonProcessingException e) {
            // Not JSON (e.g. a proxy's HTML page): the status alone decides
        }
        return ProviderFailures.forHttpStatus(PROVIDER, badKey ? 401 : status, message, dailyQuota);
    }
}