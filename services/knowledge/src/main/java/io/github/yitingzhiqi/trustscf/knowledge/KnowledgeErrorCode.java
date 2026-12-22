package io.github.yitingzhiqi.trustscf.knowledge;

import io.github.yitingzhiqi.trustscf.common.core.error.ErrorCode;

/** Error codes of knowledge. Clients branch on {@link #code()}; never change the meaning of a released code. */
public enum KnowledgeErrorCode implements ErrorCode {

    DOCUMENT_NOT_FOUND(404, "Document not found"),
    VERSION_NOT_FOUND(404, "Document version not found"),
    /** Only UTF-8 Markdown and plain text are imported in T203. */
    UNSUPPORTED_MEDIA_TYPE(415, "Only text/markdown and text/plain in UTF-8 are accepted"),
    DOCUMENT_TOO_LARGE(413, "The document is larger than the configured limit"),
    /** Concurrent imports of different contents kept taking the next version number; retry. */
    VERSION_CONTENDED(409, "Another version of this document was being imported at the same time; retry"),
    STORAGE_UNAVAILABLE(503, "The object store could not be reached; retry later"),
    LEDGER_UNAVAILABLE(503, "The ledger could not be asked; retry later"),
    /** Elasticsearch holds the chunk text: without it a search has nothing to return (T205). */
    SEARCH_UNAVAILABLE(503, "The keyword index could not be reached; retry later"),
    /** The chat model failed; no answer is made up in its place (T206). */
    ANSWER_UNAVAILABLE(503, "The answer model could not be reached; retry later"),
    INDEX_GENERATION_NOT_FOUND(404, "Index generation not found"),
    /** The generation answers searches, or was dropped, so it cannot be dropped or activated (T617). */
    INDEX_GENERATION_STATE(409, "The index generation is not in a state that allows this"),
    /** Switching would lose documents that searches find now (T617). */
    INDEX_GENERATION_BEHIND(409, "The index generation is not complete yet"),
    INDEX_STANDBY_EXISTS(409, "Another index generation is kept as standby; drop it first");

    private final int httpStatus;
    private final String defaultMessage;

    KnowledgeErrorCode(int httpStatus, String defaultMessage) {
        this.httpStatus = httpStatus;
        this.defaultMessage = defaultMessage;
    }

    @Override
    public String code() {
        return "KNOWLEDGE." + name();
    }

    @Override
    public int httpStatus() {
        return httpStatus;
    }

    @Override
    public String defaultMessage() {
        return defaultMessage;
    }
}
