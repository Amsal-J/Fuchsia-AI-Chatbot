package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Function;
import org.junit.jupiter.api.Test;

/** Choosing the text provider from the settings, and failing at startup when something is missing. */
class GenerationClientsTest {

    private static final Function<String, String> NO_ENVIRONMENT = name -> null;

    private static Function<String, String> environment(String name, String value) {
        return asked -> asked.equals(name) ? value : null;
    }

    private static AiSettings generation(String provider, String model) {
        return new AiSettings("none", "", "AI_API_KEY", provider, model);
    }

    @Test
    void providerNone_givesThePlaceholder() {
        assertInstanceOf(UnconfiguredGenerationClient.class,
                GenerationClients.from(generation("none", ""), NO_ENVIRONMENT));
    }

    @Test
    void gemini_withAKey_givesTheGeminiClient_forTheConfiguredModel() {
        GenerationClient client = GenerationClients.from(
                generation("gemini", "gemini-3.5-flash-lite"), environment("AI_API_KEY", "k"));

        assertInstanceOf(GeminiGenerationClient.class, client);
        assertEquals("gemini-3.5-flash-lite", client.model());
    }

    @Test
    void gemini_withoutAKey_failsAtStartup_namingTheVariable() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GenerationClients.from(generation("gemini", "m"), NO_ENVIRONMENT));

        assertTrue(e.getMessage().contains("AI_API_KEY"), e.getMessage());
    }

    @Test
    void gemini_withoutAModel_failsAtStartup() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GenerationClients.from(generation("gemini", ""), environment("AI_API_KEY", "k")));

        assertTrue(e.getMessage().contains("generation.model"), e.getMessage());
    }

    @Test
    void unknownProvider_failsAtStartup_listingTheKnownOnes() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> GenerationClients.from(generation("acme", "m"), NO_ENVIRONMENT));

        assertTrue(e.getMessage().contains("acme"), e.getMessage());
        assertTrue(e.getMessage().contains("gemini"), e.getMessage());
    }
}