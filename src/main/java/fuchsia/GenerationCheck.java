package fuchsia;

/** Proves the configured text provider works: one tiny request. No database, no Temporal. */
public class GenerationCheck {
    public static void main(String[] args) {
        GenerationClient client = GenerationClients.fromConfig();
        try {
            GenerationResult result = client.generate("Reply with exactly: OK", "Is the provider working?");
            System.out.printf("OK: %s replied \"%s\", %d tokens used.%n",
                    client.model(), result.text().strip(), result.tokensUsed());
        } catch (AiProviderException e) {
            System.out.println("FAILED (" + e.type() + "): " + e.getMessage());
            System.exit(1);
        }
    }
}