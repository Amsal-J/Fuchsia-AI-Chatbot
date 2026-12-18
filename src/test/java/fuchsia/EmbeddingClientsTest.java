package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Until a provider is configured, embedding fails clearly, once, and costs nothing. */
class EmbeddingClientsTest {

    @Test
    void withNoProviderConfigured_embeddingFailsWithoutRetries() {
        EmbeddingClient client = EmbeddingClients.fromConfig();

        AiProviderException e = assertThrows(AiProviderException.class, () -> client.embed(List.of("x")));

        assertFalse(e.retryable(), "no point retrying until a provider is set up");
        assertEquals("ProviderNotConfigured", e.type());
    }

    @Test
    void withNoProviderConfigured_theModelSaysSo() {
        assertEquals("unconfigured", EmbeddingClients.fromConfig().model());
    }
}