package io.github.yitingzhiqi.trustscf.knowledge.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ImportCommandTest {

    private static final byte[] TEXT = {'a'};

    @ParameterizedTest
    @ValueSource(strings = {"", "-lead", "Upper", "with space", "中文", "a_b", "a:b"})
    void rejectsDocumentIdsThatCouldCarryFreeTextOrBreakKeys(String docId) {
        assertThatThrownBy(() -> new ImportCommand(docId, DocumentType.OTHER, "t", "text/plain", TEXT))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void longestDocumentIdStillMakesAValidLedgerKey() {
        String docId = "c".repeat(48);
        assertThat(DocumentIds.isValid(docId)).isTrue();
        assertThat(DocumentIds.isValid(docId + "c")).isFalse();
        assertThat(BusinessKey.of(DocumentIds.anchorKey(docId, Integer.MAX_VALUE)).value())
                .isEqualTo("DOC:" + docId + ":v2147483647");
    }

    @Test
    void rejectsEmptyContentAndBadTitles() {
        assertThatThrownBy(() -> new ImportCommand("c-1", DocumentType.OTHER, "t", "text/plain", new byte[0]))
                .hasMessageContaining("empty");
        assertThatThrownBy(() -> new ImportCommand("c-1", DocumentType.OTHER, " ", "text/plain", TEXT))
                .hasMessageContaining("title");
        assertThatThrownBy(() -> new ImportCommand("c-1", DocumentType.OTHER, "t".repeat(201), "text/plain", TEXT))
                .hasMessageContaining("title");
    }
}
