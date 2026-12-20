package fuchsia;

/** Stands in until a provider is configured: every reply fails without retries, says why, and costs nothing. */
public class UnconfiguredGenerationClient implements GenerationClient {

    @Override
    public GenerationResult generate(String instructions, String prompt) {
        throw new AiProviderException("No AI provider is configured for text generation yet", false,
                "ProviderNotConfigured");
    }

    @Override
    public String model() {
        return "unconfigured";
    }
}