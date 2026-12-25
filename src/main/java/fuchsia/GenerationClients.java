package fuchsia;

import java.util.function.Function;

/** The one place that decides which text-generation provider the program uses, from ai.properties. */
public final class GenerationClients {

    private GenerationClients() {}

    /** Builds the configured client. Fails at startup if anything is missing. */
    public static GenerationClient fromConfig() {
        return from(AiSettings.load(), System::getenv);
    }

    /** Package-private so tests can pass their own settings and environment. */
    static GenerationClient from(AiSettings settings, Function<String, String> environment) {
        return switch (settings.generationProvider()) {
            case "none" -> new UnconfiguredGenerationClient();
            case "gemini" -> new GeminiGenerationClient(
                    EmbeddingClients.apiKey(settings, environment), model(settings));
            default -> throw new IllegalStateException("Unknown generation.provider '"
                    + settings.generationProvider() + "' in " + AiSettings.FILE
                    + ". Providers with a client: none, gemini");
        };
    }

    private static String model(AiSettings settings) {
        if (settings.generationModel().isBlank()) {
            throw new IllegalStateException("generation.model is empty in " + AiSettings.FILE);
        }
        return settings.generationModel();
    }
}