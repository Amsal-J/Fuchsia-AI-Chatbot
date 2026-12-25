package fuchsia;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Locale;
import java.util.Properties;

/** The non-secret AI settings from ai.properties: which provider and model each job uses. */
public record AiSettings(String embeddingProvider, String embeddingModel, String apiKeyVariable,
        String generationProvider, String generationModel) {

    static final String FILE = "ai.properties";

    /** Embedding-only settings, with generation left unconfigured (keeps older callers and tests working). */
    public AiSettings(String embeddingProvider, String embeddingModel, String apiKeyVariable) {
        this(embeddingProvider, embeddingModel, apiKeyVariable, "none", "");
    }

    /** Reads ai.properties from the classpath. A missing file means nothing is configured. */
    public static AiSettings load() {
        Properties properties = new Properties();
        try (InputStream in = AiSettings.class.getClassLoader().getResourceAsStream(FILE)) {
            if (in != null) {
                properties.load(in);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Could not read " + FILE, e);
        }
        return from(properties);
    }

    /** Package-private so tests can build settings without a file. */
    static AiSettings from(Properties properties) {
        return new AiSettings(
                properties.getProperty("embedding.provider", "none").strip().toLowerCase(Locale.ROOT),
                properties.getProperty("embedding.model", "").strip(),
                properties.getProperty("api-key.variable", "AI_API_KEY").strip(),
                properties.getProperty("generation.provider", "none").strip().toLowerCase(Locale.ROOT),
                properties.getProperty("generation.model", "").strip());
    }
}