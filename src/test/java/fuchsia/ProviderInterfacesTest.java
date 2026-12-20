package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** What every provider gets for free, and the placeholder used until text generation is set up. */
class ProviderInterfacesTest {

    @Test
    void embedQuestion_byDefault_isAnOrdinaryEmbedOfThatOneQuestion() {
        List<List<String>> sent = new ArrayList<>();
        EmbeddingResult result = new EmbeddingResult(List.of(new float[] { 0.5f }), 7);
        EmbeddingClient client = new EmbeddingClient() {
            @Override
            public EmbeddingResult embed(List<String> texts) {
                sent.add(texts);
                return result;
            }

            @Override
            public String model() {
                return "fake";
            }
        };

        assertSame(result, client.embedQuestion("Do you ship to Canada?"));
        assertEquals(List.of(List.of("Do you ship to Canada?")), sent);
    }

    @Test
    void unconfiguredGeneration_failsWithoutRetries_andSaysWhatIsMissing() {
        GenerationClient client = new UnconfiguredGenerationClient();

        AiProviderException e = assertThrows(AiProviderException.class, () -> client.generate("rules", "prompt"));
        assertFalse(e.retryable());
        assertEquals("ProviderNotConfigured", e.type());
        assertTrue(e.getMessage().contains("text generation"), e.getMessage());
        assertEquals("unconfigured", client.model());
    }
}