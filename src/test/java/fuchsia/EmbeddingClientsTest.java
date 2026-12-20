package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Choosing the provider from the settings, and failing at startup when something is missing. */
class EmbeddingClientsTest {

    private static final Function<String, String> NO_ENVIRONMENT = name -> null;

    private static Function<String, String> environment(String name, String value) {
        return asked -> asked.equals(name) ? value : null;
    }

    @Test
    void providerNone_givesThePlaceholder_thatFailsWithoutRetries() {
        EmbeddingClient client = EmbeddingClients.from(new AiSettings("none", "", "AI_API_KEY"), NO_ENVIRONMENT);

        AiProviderException e = assertThrows(AiProviderException.class, () -> client.embed(List.of("x")));
        assertFalse(e.retryable());
        assertEquals("ProviderNotConfigured", e.type());
    }

    @Test
    void gemini_withAKey_givesTheGeminiClient_forTheConfiguredModel() {
        EmbeddingClient client = EmbeddingClients.from(
                new AiSettings("gemini", "gemini-embedding-2", "AI_API_KEY"), environment("AI_API_KEY", "k"));

        assertInstanceOf(GeminiEmbeddingClient.class, client);
        assertEquals("gemini-embedding-2", client.model());
    }

    @Test
    void theKeyVariable_comesFromTheSettings() {
        EmbeddingClient client = EmbeddingClients.from(
                new AiSettings("gemini", "m", "OTHER_KEY"), environment("OTHER_KEY", "k"));

        assertInstanceOf(GeminiEmbeddingClient.class, client);
    }

    @Test
    void gemini_withoutAKey_failsAtStartup_namingTheVariable() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> EmbeddingClients.from(new AiSettings("gemini", "m", "AI_API_KEY"), NO_ENVIRONMENT));

        assertTrue(e.getMessage().contains("AI_API_KEY"), e.getMessage());
    }

    @Test
    void gemini_withoutAModel_failsAtStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> EmbeddingClients.from(
                new AiSettings("gemini", "", "AI_API_KEY"), environment("AI_API_KEY", "k")));

        assertTrue(e.getMessage().contains("embedding.model"), e.getMessage());
    }

    @Test
    void unknownProvider_failsAtStartup_listingTheKnownOnes() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> EmbeddingClients.from(new AiSettings("acme", "m", "AI_API_KEY"), NO_ENVIRONMENT));

        assertTrue(e.getMessage().contains("acme"), e.getMessage());
        assertTrue(e.getMessage().contains("gemini"), e.getMessage());
    }
}