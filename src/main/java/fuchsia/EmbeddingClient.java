package fuchsia;

import java.util.List;

/**
 * Turns texts into vectors. Plain Java: no database, no Temporal.
 * Tests use a fake; the real one comes from EmbeddingClients.fromConfig(), whatever provider is configured.
 */
public interface EmbeddingClient {

    /**
     * @param texts one or more texts, embedded in a single request
     * @return one vector per text, in the SAME order as the input, plus the tokens the request cost
     */
    EmbeddingResult embed(List<String> texts);
    
    String model();
}