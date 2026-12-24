package fuchsia;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.util.Map;

/** Text replies from Google's Gemini API (generateContent). Plain Java: no database, no Temporal. */
public class GeminiGenerationClient implements GenerationClient {

    /** Low = sticks closely to the pairs, little creativity. */
    static final double TEMPERATURE = 0.2;
    /** Room for a short reply plus any thinking the model does first. */
    static final int MAX_OUTPUT_TOKENS = 1024;

    private static final ObjectMapper JSON = new ObjectMapper();

    private final String apiKey;
    private final String model;
    private final URI url;
    private final HttpClient http = ProviderHttp.newClient();

    public GeminiGenerationClient(String apiKey, String model) {
        this(apiKey, model, URI.create(GeminiEmbeddingClient.BASE_URL + model + ":generateContent"));
    }

    /** Package-private: tests point it at a fake server on localhost. */
    GeminiGenerationClient(String apiKey, String model, URI url) {
        this.apiKey = apiKey;
        this.model = model;
        this.url = url;
    }

    @Override
    public GenerationResult generate(String instructions, String prompt) {
        HttpResponse<String> response = ProviderHttp.postJson(http, url, Map.of("x-goog-api-key", apiKey),
                requestBody(instructions, prompt), GeminiEmbeddingClient.PROVIDER);
        if (response.statusCode() != 200) {
            throw GeminiEmbeddingClient.failureFor(response.statusCode(), response.body());
        }
        return parse(response.body());
    }

    @Override
    public String model() {
        return model;
    }

    /** Rules go in systemInstruction, the pairs + question in contents: kept apart on purpose. */
    String requestBody(String instructions, String prompt) {
        ObjectNode root = JSON.createObjectNode();
        root.putObject("systemInstruction").putArray("parts").addObject().put("text", instructions);
        ObjectNode content = root.putArray("contents").addObject();
        content.put("role", "user");
        content.putArray("parts").addObject().put("text", prompt);
        ObjectNode config = root.putObject("generationConfig");
        config.put("temperature", TEMPERATURE);
        config.put("maxOutputTokens", MAX_OUTPUT_TOKENS);
        return root.toString();
    }

    /** Empty text = blocked or cut short; writeReply then sends the support form. */
    static GenerationResult parse(String body) {
        JsonNode root;
        try {
            root = JSON.readTree(body);
        } catch (JsonProcessingException e) {
            throw new AiProviderException("Gemini's response wasn't valid JSON", false, "ProviderBadResponse", e);
        }
        long tokens = root.path("usageMetadata").path("totalTokenCount").asLong(0);

        JsonNode candidates = root.path("candidates");
        if (!candidates.isArray() || candidates.isEmpty()) {
            if (root.path("promptFeedback").has("blockReason")) {
                return new GenerationResult("", tokens); // Gemini refused the prompt
            }
            throw ProviderFailures.badResponse(GeminiEmbeddingClient.PROVIDER, "no candidates");
        }

        JsonNode candidate = candidates.get(0);
        String finish = candidate.path("finishReason").asText("STOP");
        if (!finish.equals("STOP")) {
            return new GenerationResult("", tokens); // cut off or blocked: never show half a reply
        }

        StringBuilder text = new StringBuilder();
        for (JsonNode part : candidate.path("content").path("parts")) {
            if (!part.path("thought").asBoolean(false)) { // skip the model's thinking, if any
                text.append(part.path("text").asText(""));
            }
        }
        return new GenerationResult(text.toString(), tokens);
    }
}