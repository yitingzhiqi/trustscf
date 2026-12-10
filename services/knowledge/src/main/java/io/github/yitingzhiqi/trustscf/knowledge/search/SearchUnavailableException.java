package io.github.yitingzhiqi.trustscf.knowledge.search;

/** Keyword search (which also holds the chunk text) could not be reached, so there is nothing to return. */
public class SearchUnavailableException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public SearchUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
