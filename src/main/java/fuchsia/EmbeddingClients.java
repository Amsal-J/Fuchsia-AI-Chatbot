package fuchsia;

/**
 * The one place that decides which embedding provider the program uses.
 * The worker, the check tool and the activities only ever see the EmbeddingClient interface,
 * so changing provider or model never touches them.
 */
public final class EmbeddingClients {

    private EmbeddingClients() {}

    /** Next step: read the provider and model from the config file and build the matching client. */
    public static EmbeddingClient fromConfig() {
        return new UnconfiguredEmbeddingClient();
    }
}