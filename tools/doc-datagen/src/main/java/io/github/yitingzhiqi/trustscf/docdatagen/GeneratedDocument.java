package io.github.yitingzhiqi.trustscf.docdatagen;

import java.util.List;

/**
 * A synthetic document and the facts it states.
 *
 * @param docId knowledge document id, e.g. {@code contract-purchase-0001}
 * @param type knowledge document type: CONTRACT or POLICY
 * @param version 1 for a generated document, 2 for a revision
 * @param markdown the original, UTF-8 Markdown
 */
public record GeneratedDocument(String docId, String type, int version, String title, String markdown,
        List<Fact> facts) {
}
