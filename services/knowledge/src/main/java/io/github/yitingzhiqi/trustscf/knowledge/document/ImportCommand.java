package io.github.yitingzhiqi.trustscf.knowledge.document;

import java.util.Objects;

/**
 * One import request, already checked by the web layer: valid document id, supported media type, non-empty
 * UTF-8 content within the size limit, and a title of 1 to 200 characters.
 *
 * @param mediaType {@code text/markdown} or {@code text/plain}, without parameters
 */
public record ImportCommand(String docId, DocumentType type, String title, String mediaType, byte[] content) {

    public static final int MAX_TITLE_LENGTH = 200;

    public ImportCommand {
        if (!DocumentIds.isValid(docId)) {
            throw new IllegalArgumentException("docId must match " + DocumentIds.DOC_ID.pattern());
        }
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(mediaType, "mediaType");
        if (title == null || title.isBlank() || title.length() > MAX_TITLE_LENGTH) {
            throw new IllegalArgumentException("title must be 1 to " + MAX_TITLE_LENGTH + " characters");
        }
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("the document is empty");
        }
    }
}
