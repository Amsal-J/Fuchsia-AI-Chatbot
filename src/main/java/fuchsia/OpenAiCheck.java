package fuchsia;

import java.util.List;

/**
 * Proves the OpenAI key works: one tiny embedding request (~10 tokens, a fraction of a cent).
 * Touches no database and no Temporal. Run it first on demo day.
 */
public class OpenAiCheck {
    public static void main(String[] args) {
        EmbeddingClient client = OpenAiEmbeddingClient.fromEnvironment();
        try {
            EmbeddingResult result = client.embed(List.of("Question: Is the key working?\nAnswer: Yes."));
            int size = result.vectors().get(0).length;
            if (size != Shared.EMBEDDING_DIMENSIONS) {
                System.out.printf("UNEXPECTED: got %d numbers, expected %d. Check EMBEDDING_MODEL.%n",
                        size, Shared.EMBEDDING_DIMENSIONS);
                System.exit(1);
            }
            System.out.printf("OK: %s returned %d numbers, %d tokens used.%n",
                    client.model(), size, result.tokensUsed());
        } catch (EmbeddingClientException e) {
            System.out.println("FAILED (" + e.type() + "): " + e.getMessage());
            System.exit(1);
        }
    }
}