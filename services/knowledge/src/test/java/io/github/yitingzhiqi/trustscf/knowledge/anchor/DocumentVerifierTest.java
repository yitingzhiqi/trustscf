package io.github.yitingzhiqi.trustscf.knowledge.anchor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.github.yitingzhiqi.trustscf.common.core.error.BusinessException;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeErrorCode;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.document.InMemoryObjectStore;
import io.github.yitingzhiqi.trustscf.ledger.api.BusinessKey;
import io.github.yitingzhiqi.trustscf.ledger.api.Digest;
import io.github.yitingzhiqi.trustscf.ledger.api.LedgerUnavailableException;
import io.github.yitingzhiqi.trustscf.ledger.api.VerifyResult;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class DocumentVerifierTest {

    private static final byte[] ORIGINAL = "original".getBytes(StandardCharsets.UTF_8);
    private static final Digest HASH = Digest.sha256(ORIGINAL);
    private static final DocumentVersion VERSION = new DocumentVersion(1, "contract-1", 1, DocumentType.CONTRACT, "t",
            "text/plain", ORIGINAL.length, HASH.toHex(), "documents/contract-1/" + HASH.toHex(), "DOC:contract-1:v1",
            AnchorStatus.PENDING, 0, Instant.EPOCH, null, null, Instant.EPOCH, null);

    private final InMemoryObjectStore store = new InMemoryObjectStore();
    private final LedgerClient ledger = mock(LedgerClient.class);
    private final DocumentVerifier verifier = new DocumentVerifier(store, ledger);

    @Test
    void asksTheChainAboutTheHashOfTheStoredBytesNotTheRecordedOne() {
        byte[] forged = "forged".getBytes(StandardCharsets.UTF_8);
        store.replace(VERSION.objectKey(), forged);
        when(ledger.verify(BusinessKey.of("DOC:contract-1:v1"), Digest.sha256(forged)))
                .thenReturn(VerifyResult.compare(Digest.sha256(forged), Optional.of(HASH)));

        var result = verifier.verify(VERSION);

        assertThat(result.status()).isEqualTo(DocumentVerifier.Status.MISMATCH);
        assertThat(result.storedHash()).isEqualTo(Digest.sha256(forged).toHex());
        assertThat(result.onChainHash()).isEqualTo(HASH.toHex());
    }

    @Test
    void theLedgerKeyComesFromTheRequestedVersionNotFromTheRow() {
        // Someone edited the row to point at version 2's anchor and put version 2's bytes in place.
        byte[] v2 = "version two".getBytes(StandardCharsets.UTF_8);
        var edited = new DocumentVersion(1, "contract-1", 1, DocumentType.CONTRACT, "t", "text/plain", v2.length,
                Digest.sha256(v2).toHex(), VERSION.objectKey(), "DOC:contract-1:v2", AnchorStatus.SUBMITTED, 1,
                Instant.EPOCH, null, 9L, Instant.EPOCH, null);
        store.replace(VERSION.objectKey(), v2);
        when(ledger.verify(BusinessKey.of("DOC:contract-1:v2"), Digest.sha256(v2)))
                .thenReturn(VerifyResult.compare(Digest.sha256(v2), Optional.of(Digest.sha256(v2))));
        when(ledger.verify(BusinessKey.of("DOC:contract-1:v1"), Digest.sha256(v2)))
                .thenReturn(VerifyResult.compare(Digest.sha256(v2), Optional.of(HASH)));

        assertThat(verifier.verify(edited).status()).isEqualTo(DocumentVerifier.Status.MISMATCH);
    }

    @Test
    void notYetAnchoredIsReportedAsSuch() {
        store.replace(VERSION.objectKey(), ORIGINAL);
        when(ledger.verify(any(), any())).thenReturn(VerifyResult.compare(HASH, Optional.empty()));

        var result = verifier.verify(VERSION);

        assertThat(result.status()).isEqualTo(DocumentVerifier.Status.NOT_ANCHORED);
        assertThat(result.onChainHash()).isNull();
    }

    @Test
    void aMissingOriginalNeedsNoLedgerCall() {
        assertThat(verifier.verify(VERSION).status()).isEqualTo(DocumentVerifier.Status.ORIGINAL_MISSING);
        verifyNoInteractions(ledger);
    }

    @Test
    void outagesAre503NotVerdicts() {
        store.replace(VERSION.objectKey(), ORIGINAL);
        when(ledger.verify(any(), any())).thenThrow(new LedgerUnavailableException("down", null));
        assertThatThrownBy(() -> verifier.verify(VERSION)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(KnowledgeErrorCode.LEDGER_UNAVAILABLE));

        store.setDown(true);
        assertThatThrownBy(() -> verifier.verify(VERSION)).isInstanceOfSatisfying(BusinessException.class,
                e -> assertThat(e.errorCode()).isEqualTo(KnowledgeErrorCode.STORAGE_UNAVAILABLE));
    }
}
