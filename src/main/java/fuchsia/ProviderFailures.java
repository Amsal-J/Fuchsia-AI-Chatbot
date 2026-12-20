package fuchsia;

/**
 * Sorts an AI provider's failure into retryable or not, the same way for every provider.
 * A provider's client only has to pull its error message out of the response, and say whether
 * a 429 means "quota used up" (retrying can't help) or just "slow down" (retrying can).
 */
public final class ProviderFailures {

    private ProviderFailures() {}

    /**
     * @param provider       short provider name for messages, e.g. "gemini"
     * @param status         the HTTP status (anything but success)
     * @param message        the provider's own error message ("" if it gave none)
     * @param quotaExhausted true if the provider says this 429 is about quota or billing, not speed
     */
    public static AiProviderException forHttpStatus(String provider, int status, String message,
            boolean quotaExhausted) {
        String what = provider + " returned " + status
                + (message == null || message.isEmpty() ? "" : ": " + message);

        if (status == 401 || status == 403) {
            return new AiProviderException(what, false, "ProviderAuthFailed");      // wrong or stand-in key
        }
        if (status == 429 && quotaExhausted) {
            return new AiProviderException(what, false, "ProviderQuotaExceeded");   // retrying can't add quota
        }
        if (status == 429) {
            return new AiProviderException(what, true, "ProviderRateLimited");      // too fast: back off and retry
        }
        if (status >= 500) {
            return new AiProviderException(what, true, "ProviderServerError");      // provider's side: retry
        }
        return new AiProviderException(what, false, "ProviderBadRequest");         // 400, 404...: our request is wrong
    }

    /** Couldn't reach the provider at all (network, timeout, DNS, interrupted): worth retrying. */
    public static AiProviderException unreachable(String provider, Exception cause) {
        return new AiProviderException("Could not reach " + provider + ": " + cause.getMessage(), true,
                "ProviderUnreachable", cause);
    }

    /** A success response that isn't the shape the provider documents: retrying would just pay for it again. */
    public static AiProviderException badResponse(String provider, String what) {
        return new AiProviderException("Unexpected " + provider + " response: " + what, false, "ProviderBadResponse");
    }
}