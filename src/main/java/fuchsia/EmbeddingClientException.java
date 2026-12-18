package fuchsia;

/** A failed embedding request, and whether trying again could help. */
public class EmbeddingClientException extends RuntimeException {

    private final boolean retryable;
    private final String type;

    public EmbeddingClientException(String message, boolean retryable, String type) {
        this(message, retryable, type, null);
    }

    public EmbeddingClientException(String message, boolean retryable, String type, Throwable cause) {
        super(message, cause);
        this.retryable = retryable;
        this.type = type;
    }

    /** false = retrying can't fix it (wrong key, no credits, bad request). */
    public boolean retryable() {
        return retryable;
    }

    /** Short name for logs and Temporal, e.g. "OpenAiAuthFailed". */
    public String type() {
        return type;
    }
}