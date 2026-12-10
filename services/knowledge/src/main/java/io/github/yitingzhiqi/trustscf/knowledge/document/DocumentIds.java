package io.github.yitingzhiqi.trustscf.knowledge.document;

import java.util.regex.Pattern;

/**
 * Naming rules shared by the API, the S3 keys and the ledger keys. Document ids are generated identifiers
 * such as {@code contract-0001}: they end up on chain, where every consortium member can read them, so they
 * must never carry names or other personal data.
 */
public final class DocumentIds {

    /** Lower-case letters, digits and '-', 1 to 48 characters, starting with a letter or digit. */
    public static final Pattern DOC_ID = Pattern.compile("[a-z0-9][a-z0-9-]{0,47}");

    private DocumentIds() {
    }

    public static boolean isValid(String docId) {
        return docId != null && DOC_ID.matcher(docId).matches();
    }

    /** Ledger business key of one version: {@code DOC:<docId>:v<version>} (P2 plan, docs/retro/p1.md 4). */
    public static String anchorKey(String docId, int version) {
        return "DOC:" + docId + ":v" + version;
    }

    /** Content-addressed S3 key: the same bytes always land on the same key, so a repeated upload is harmless. */
    public static String objectKey(String docId, String contentHash) {
        return "documents/" + docId + "/" + contentHash;
    }
}
