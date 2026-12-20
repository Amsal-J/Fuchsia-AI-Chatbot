package fuchsia;

import java.util.function.Function;

/**
 * The one place that decides which embedding provider the program uses, from ai.properties.
 * Adding a provider = one client class + one line in the switch below.
 */
public final class EmbeddingClients {

    private EmbeddingClients() {}

    /** Builds the configured client. Fails at startup, not on the first poll, if anything is missing. */
    public static EmbeddingClient fromConfig() {
        return from(AiSettings.load(), System::getenv);
    }

    /** Package-private so tests can pass their own settings and environment. */
    static EmbeddingClient from(AiSettings settings, Function<String, String> environment) {
        return switch (settings.embeddingProvider()) {
            case "none" -> new UnconfiguredEmbeddingClient();
            case "gemini" -> new GeminiEmbeddingClient(
                    apiKey(settings, environment), model(settings), Shared.EMBEDDING_DIMENSIONS);
            default -> throw new IllegalStateException("Unknown embedding.provider '" + settings.embeddingProvider()
                    + "' in " + AiSettings.FILE + ". Providers with a client: none, gemini");
        };
    }

    private static String apiKey(AiSettings settings, Function<String, String> environment) {
        String key = environment.apply(settings.apiKeyVariable());
        if (key == null || key.isBlank()) {
            throw new IllegalStateException(settings.apiKeyVariable()
                    + " is missing or blank. Put the provider's key in .env.ai (copy .env.ai.example).");
        }
        return key.strip();
    }

    private static String model(AiSettings settings) {
        if (settings.embeddingModel().isBlank()) {
            throw new IllegalStateException("embedding.model is empty in " + AiSettings.FILE);
        }
        return settings.embeddingModel();
    }
}