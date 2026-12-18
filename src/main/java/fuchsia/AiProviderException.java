package fuchsia;

/** A failed request to an AI provider, and whether trying again could help. */
public class AiProviderException extends RuntimeException {

    private final boolean retryable;
    private final String type;

    public AiProviderException(String message, boolean retryable, String type) {
        this(message, retryable, type, null);
    }

    public AiProviderException(String message, boolean retryable, String type, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.type = type;
    }

     /** false = retrying can't fix it (wrong key, quota used up, bad request). */
    public boolean retryable() {
        return retryable;
    }

    /** Short name for logs and Temporal, e.g. "ProviderAuthFailed". */
    public String type() {
        return type;
    }
}