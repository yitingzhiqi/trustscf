package io.github.yitingzhiqi.trustscf.knowledge.search;

import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentIds;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import java.util.List;

/**
 * Narrows a search to one document type and/or some documents. Both parts are optional. Document ids are
 * checked against {@link DocumentIds#DOC_ID} here, so the stores can put them into their filter expressions.
 *
 * @param docIds empty means every document
 */
public record SearchFilter(DocumentType docType, List<String> docIds) {

    public static final SearchFilter NONE = new SearchFilter(null, List.of());

    /** Upper bound on {@link #docIds()}, so a filter expression stays short. */
    public static final int MAX_DOC_IDS = 20;

    public SearchFilter {
        docIds = docIds == null ? List.of() : List.copyOf(docIds);
        if (docIds.size() > MAX_DOC_IDS) {
            throw new IllegalArgumentException("at most " + MAX_DOC_IDS + " docIds");
        }
        for (String id : docIds) {
            if (!DocumentIds.isValid(id)) {
                throw new IllegalArgumentException("docId must match " + DocumentIds.DOC_ID.pattern());
            }
        }
    }
}
