package fuchsia;

import java.util.List;

/** Stands in until a provider is configured: every batch fails once per poll, says why, and costs nothing. */
public class UnconfiguredEmbeddingClient implements EmbeddingClient {

    @Override
    public EmbeddingResult embed(List<String> texts) {
        throw new AiProviderException("No AI provider is configured for embeddings yet", false,
                "ProviderNotConfigured");
    }

    @Override
    public String model() {
        return "unconfigured";
    }
}