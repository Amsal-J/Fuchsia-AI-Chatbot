package fuchsia;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** The retry rules every provider's client shares. */
class ProviderFailuresTest {

    private static AiProviderException status(int status, boolean quotaExhausted) {
        return ProviderFailures.forHttpStatus("someprovider", status, "something went wrong", quotaExhausted);
    }

    @ParameterizedTest
    @ValueSource(ints = { 401, 403 })
    void wrongKey_isNotRetried(int code) {
        AiProviderException e = status(code, false);

        assertFalse(e.retryable());
        assertEquals("ProviderAuthFailed", e.type());
    }

    @Test
    void quotaUsedUp_isNotRetried() {
        AiProviderException e = status(429, true);

        assertFalse(e.retryable(), "retrying can't add quota");
        assertEquals("ProviderQuotaExceeded", e.type());
    }

    @Test
    void ordinaryRateLimit_isRetried() {
        AiProviderException e = status(429, false);

        assertTrue(e.retryable());
        assertEquals("ProviderRateLimited", e.type());
    }

    @ParameterizedTest
    @ValueSource(ints = { 500, 502, 503 })
    void providerServerTrouble_isRetried(int code) {
        AiProviderException e = status(code, false);

        assertTrue(e.retryable());
        assertEquals("ProviderServerError", e.type());
    }

    @Test
    void badRequest_isNotRetried() {
        AiProviderException e = status(400, false);

        assertFalse(e.retryable());
        assertEquals("ProviderBadRequest", e.type());
    }

    @Test
    void message_namesTheProviderStatusAndItsOwnMessage() {
        String message = ProviderFailures.forHttpStatus("someprovider", 400, "Input too long", false).getMessage();

        assertTrue(message.contains("someprovider"), message);
        assertTrue(message.contains("400"), message);
        assertTrue(message.contains("Input too long"), message);
    }

    @Test
    void emptyProviderMessage_stillGivesAReadableMessage() {
        assertEquals("someprovider returned 503",
                ProviderFailures.forHttpStatus("someprovider", 503, "", false).getMessage());
    }

    @Test
    void unreachable_isRetried_andKeepsTheCause() {
        IOException cause = new IOException("Connection refused");
        AiProviderException e = ProviderFailures.unreachable("someprovider", cause);

        assertTrue(e.retryable());
        assertEquals("ProviderUnreachable", e.type());
        assertSame(cause, e.getCause());
    }

    @Test
    void badResponse_isNotRetried() {
        AiProviderException e = ProviderFailures.badResponse("someprovider", "no vectors");

        assertFalse(e.retryable(), "repeating a broken answer just pays for it again");
        assertEquals("ProviderBadResponse", e.type());
    }
}