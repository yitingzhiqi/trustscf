package io.github.yitingzhiqi.trustscf.common.ai;

/**
 * A model call failed. The message names the provider and the kind of failure but never contains
 * the prompt, the answer or a credential.
 */
public class ModelClientException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public enum Kind {
        /** No API key configured for the provider; fix the deployment, retrying will not help. */
        NOT_CONFIGURED(false),
        /** The provider rejected the credential (401/403). */
        AUTH(false),
        /** The provider rejected the request (400/404/422), for example an unknown model. */
        BAD_REQUEST(false),
        /** Throttled (429) after the client's own retries. Retry later. */
        RATE_LIMITED(true),
        /** 5xx, timeout or network failure after the client's own retries. Retry later. */
        UNAVAILABLE(true),
        /** The provider answered with something this client cannot use (for example no choices). */
        INVALID_RESPONSE(false);

        private final boolean retryable;

        Kind(boolean retryable) {
            this.retryable = retryable;
        }

        public boolean retryable() {
            return retryable;
        }
    }

    private final Kind kind;
    private final ModelProvider provider;
    private final int statusCode;

    public ModelClientException(Kind kind, ModelProvider provider, int statusCode, String message, Throwable cause) {
        super(provider + " " + kind + (statusCode > 0 ? " (HTTP " + statusCode + ")" : "") + ": " + message, cause);
        this.kind = kind;
        this.provider = provider;
        this.statusCode = statusCode;
    }

    public Kind kind() {
        return kind;
    }

    public ModelProvider provider() {
        return provider;
    }

    /** The HTTP status the provider returned, or 0 when there was none (network failure, timeout). */
    public int statusCode() {
        return statusCode;
    }

    public boolean retryable() {
        return kind.retryable();
    }
}
