package io.github.yitingzhiqi.trustscf.knowledge.index;

/**
 * A chunk store (Milvus or Elasticsearch) could not be reached or refused a write. The indexer records
 * {@link #errorCode()} and retries the version later; nothing is lost because the original stays in S3.
 */
public class IndexUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String errorCode;

    public IndexUnavailableException(String errorCode, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
    }

    /** E.g. {@code MILVUS_UNAVAILABLE}; stored in {@code index_error}. */
    public String errorCode() {
        return errorCode;
    }
}
