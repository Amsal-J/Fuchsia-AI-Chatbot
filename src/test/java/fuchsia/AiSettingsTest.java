package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AiSettingsTest {

    @Test
    void emptySettings_meanNothingConfigured() {
        AiSettings settings = AiSettings.from(new Properties());

        assertEquals("none", settings.embeddingProvider());
        assertEquals("", settings.embeddingModel());
        assertEquals("AI_API_KEY", settings.apiKeyVariable());
    }

    @Test
    void values_areTrimmed_andTheProviderIgnoresCase() {
        Properties properties = new Properties();
        properties.setProperty("embedding.provider", "  Gemini ");
        properties.setProperty("embedding.model", " gemini-embedding-2 ");

        AiSettings settings = AiSettings.from(properties);

        assertEquals("gemini", settings.embeddingProvider());
        assertEquals("gemini-embedding-2", settings.embeddingModel());
    }

    @Test
    void theShippedConfig_namesAProviderWithAClient() {
        assertTrue(Set.of("none", "gemini").contains(AiSettings.load().embeddingProvider()));
    }

    @Test
    void generation_isUnconfiguredByDefault() {
        AiSettings settings = AiSettings.from(new Properties());

        assertEquals("none", settings.generationProvider());
        assertEquals("", settings.generationModel());
        assertEquals("none", new AiSettings("gemini", "m", "AI_API_KEY").generationProvider(),
                "the short constructor leaves generation off");
    }

    @Test
    void generationValues_areTrimmed_andTheProviderIgnoresCase() {
        Properties properties = new Properties();
        properties.setProperty("generation.provider", " GEMINI ");
        properties.setProperty("generation.model", " gemini-3.5-flash-lite ");

        AiSettings settings = AiSettings.from(properties);

        assertEquals("gemini", settings.generationProvider());
        assertEquals("gemini-3.5-flash-lite", settings.generationModel());
    }

    @Test
    void theShippedConfig_namesATextProviderWithAClient() {
        assertTrue(Set.of("none", "gemini").contains(AiSettings.load().generationProvider()));
    }
}