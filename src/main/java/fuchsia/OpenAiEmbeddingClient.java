package fuchsia;

import java.util.List;

/** The real OpenAI client. Built in Stage 3. */
public class OpenAiEmbeddingClient implements EmbeddingClient {

    @Override
    public List<float[]> embed(List<String> texts) {
        throw new UnsupportedOperationException("OpenAI client not built yet (Stage 3)");
    }

    @Override
    public String model() {
        return Shared.EMBEDDING_MODEL;
    }
}