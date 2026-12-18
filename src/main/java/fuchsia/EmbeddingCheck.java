package fuchsia;

import java.util.List;

/** Proves the configured embedding provider works: one tiny request. No database, no Temporal. */
public class EmbeddingCheck {
    public static void main(String[] args) {
        EmbeddingClient client = EmbeddingClients.fromConfig();
        try {
            EmbeddingResult result = client.embed(List.of("Question: Is the provider working?\nAnswer: Yes."));
            int size = result.vectors().get(0).length;
            if (size != Shared.EMBEDDING_DIMENSIONS) {
                System.out.printf("UNEXPECTED: %s returned %d numbers, expected %d. Check the model's output size in the config.%n",
                        client.model(), size, Shared.EMBEDDING_DIMENSIONS);
                System.exit(1);
            }
            System.out.printf("OK: %s returned %d numbers, %d tokens used.%n",
                    client.model(), size, result.tokensUsed());
        } catch (AiProviderException e) {
            System.out.println("FAILED (" + e.type() + "): " + e.getMessage());
            System.exit(1);
        }
    }
}