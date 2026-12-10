package io.github.yitingzhiqi.trustscf.knowledge.storage;

/** The object store did not answer, or answered with an error other than "no such key". Retry later. */
public class StorageUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public StorageUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
