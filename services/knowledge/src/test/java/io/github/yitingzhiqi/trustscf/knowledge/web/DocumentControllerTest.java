package io.github.yitingzhiqi.trustscf.knowledge.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.yitingzhiqi.trustscf.common.web.GlobalExceptionHandler;
import io.github.yitingzhiqi.trustscf.knowledge.KnowledgeProperties;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.AnchorDispatcher;
import io.github.yitingzhiqi.trustscf.knowledge.anchor.DocumentVerifier;
import io.github.yitingzhiqi.trustscf.knowledge.document.AnchorStatus;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentImportService;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentType;
import io.github.yitingzhiqi.trustscf.knowledge.document.DocumentVersion;
import io.github.yitingzhiqi.trustscf.knowledge.storage.StorageUnavailableException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.unit.DataSize;

/** HTTP mapping only: input checks, status codes and error codes. Storage and anchoring are in KnowledgeIT. */
class DocumentControllerTest {

    private final DocumentImportService documents = mock(DocumentImportService.class);
    private final AnchorDispatcher anchors = mock(AnchorDispatcher.class);
    private final DocumentVerifier verifier = mock(DocumentVerifier.class);
    private final KnowledgeProperties properties = new KnowledgeProperties(DataSize.ofBytes(16),
            new KnowledgeProperties.Ledger("http://ledger", Duration.ofSeconds(1), Duration.ofSeconds(1)),
            new KnowledgeProperties.Storage("http://s3", "us-east-1", "b", "a", "s"),
            new KnowledgeProperties.Anchoring(true, Duration.ofSeconds(1), 1, Duration.ofSeconds(30),
                    Duration.ofSeconds(1), Duration.ofSeconds(1)));
    private final MockMvc mvc = MockMvcBuilders
            .standaloneSetup(new DocumentController(documents, anchors, verifier, properties))
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    private static DocumentVersion version(AnchorStatus status) {
        return new DocumentVersion(1, "contract-1", 1, DocumentType.CONTRACT, "t", "text/markdown", 2, "ab",
                "documents/contract-1/ab", "DOC:contract-1:v1", status, 0, Instant.EPOCH, null, null, Instant.EPOCH,
                null);
    }

    @Test
    void newVersionIs201AndIsHandedToTheLedgerAtOnce() throws Exception {
        when(documents.importVersion(any()))
                .thenReturn(new DocumentImportService.Imported(version(AnchorStatus.PENDING), true));
        when(anchors.dispatch(any())).thenReturn(version(AnchorStatus.SUBMITTED));

        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "合同").param("type", "CONTRACT")
                        .contentType("text/markdown; charset=UTF-8").content("# 合同".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isCreated())
                .andExpect(header().string("Location", "/api/knowledge/documents/contract-1/versions/1"))
                .andExpect(jsonPath("$.anchorStatus").value("SUBMITTED"))
                .andExpect(jsonPath("$.created").value(true));
    }

    @Test
    void replayIs200AndDoesNotAnchorAgain() throws Exception {
        when(documents.importVersion(any()))
                .thenReturn(new DocumentImportService.Imported(version(AnchorStatus.SUBMITTED), false));

        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain").content("x"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.created").value(false));
        verifyNoInteractions(anchors);
    }

    @Test
    void refusesWhatCannotBeImported() throws Exception {
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("application/pdf").content(new byte[] {1}))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value("KNOWLEDGE.UNSUPPORTED_MEDIA_TYPE"));
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain; charset=GBK").content("x"))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain").content(new byte[] {(byte) 0xC3, (byte) 0x28}))
                .andExpect(status().isUnsupportedMediaType());
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain").content("x".repeat(17)))
                .andExpect(status().is(413))
                .andExpect(jsonPath("$.code").value("KNOWLEDGE.DOCUMENT_TOO_LARGE"));
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain").content(new byte[0]))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/api/knowledge/documents/Contract_1/versions").param("title", "t")
                        .contentType("text/plain").content("x"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON.VALIDATION_FAILED"));
        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", " ")
                        .contentType("text/plain").content("x"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(documents, anchors);
    }

    @Test
    void storeOutageIs503() throws Exception {
        when(documents.importVersion(any())).thenThrow(new StorageUnavailableException("down", null));

        mvc.perform(post("/api/knowledge/documents/contract-1/versions").param("title", "t")
                        .contentType("text/plain").content("x"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("KNOWLEDGE.STORAGE_UNAVAILABLE"));
    }
}
